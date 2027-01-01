package cn.astriafr.acobattery.common;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.*;

/** Pure JDK runtime update tests: payload archive validation/extraction and transactional install/rollback/recovery. */
public final class RuntimeUpdateTest {
    static void check(boolean value,String message){if(!value)throw new AssertionError(message);}
    static void write(File file,String value)throws IOException{Files.createDirectories(file.getParentFile().toPath());Files.write(file.toPath(),value.getBytes("UTF-8"));}
    static String read(File file)throws IOException{return new String(Files.readAllBytes(file.toPath()),"UTF-8");}

    static File archive(Path root,List<String> names,int bytes)throws Exception{
        File file=Files.createTempFile(root,"payload-",".zip").toFile();
        try(ZipOutputStream zip=new ZipOutputStream(new FileOutputStream(file))){
            byte[] data=new byte[bytes];Arrays.fill(data,(byte)37);
            for(String name:names){zip.putNextEntry(new ZipEntry(name));zip.write(data);zip.closeEntry();}
        }
        return file;
    }

    static String hash(File file)throws Exception{
        byte[] digest=MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file.toPath()));
        StringBuilder out=new StringBuilder();for(byte b:digest)out.append(String.format("%02x",b&255));return out.toString();
    }

    static void rejectedPayload(File zip,Path root,String sha)throws Exception{
        File output=Files.createTempDirectory(root,"extract-").toFile();
        try{
            try{RuntimePayload.extract(zip,output,sha);throw new AssertionError("Invalid payload accepted");}
            catch(IOException expected){}
        }finally{RuntimePayload.discard(output);}
        check(!output.exists(),"Partial extraction was not removed");
    }

    static void payloadValidation(String[] args)throws Exception{
        Path root=Files.createTempDirectory("acol-payload-test-");
        try{
            File valid=archive(root,RuntimePayload.FILES,11);File output=Files.createTempDirectory(root,"extract-").toFile();
            RuntimePayload.extract(valid,output,hash(valid));
            check(RuntimePayload.packagedDaemon(new FileInputStream(valid)).equals(RuntimePayload.daemonHash(output)),"APK and deployed JAR must match");
            for(String name:RuntimePayload.FILES){byte[] data=Files.readAllBytes(new File(output,name).toPath());check(data.length==11&&data[0]==37,"Payload bytes changed");}
            RuntimePayload.discard(output);check(!output.exists(),"Extracted cache not removed");
            rejectedPayload(valid,root,"wrong-hash");
            List<String> missing=new ArrayList<>(RuntimePayload.FILES);missing.remove("service.sh");File zip=archive(root,missing,11);rejectedPayload(zip,root,hash(zip));
            List<String> unsafe=new ArrayList<>(RuntimePayload.FILES);unsafe.add("../escaped");zip=archive(root,unsafe,11);rejectedPayload(zip,root,hash(zip));
            check(!root.resolve("escaped").toFile().exists(),"Path traversal escaped extraction");
            unsafe.set(unsafe.size()-1,"/absolute-file");zip=archive(root,unsafe,11);rejectedPayload(zip,root,hash(zip));
            zip=archive(root,RuntimePayload.FILES,0);rejectedPayload(zip,root,hash(zip));
            zip=archive(root,Collections.singletonList("bin/daemon.dex.jar"),8*1024*1024+1);rejectedPayload(zip,root,hash(zip));
            if(args.length==2){
                output=Files.createTempDirectory(root,"real-payload-").toFile();
                RuntimePayload.extract(new File(args[0]),output,args[1]);
                check(RuntimePayload.packagedDaemon(new FileInputStream(args[0])).equals(RuntimePayload.daemonHash(output)),"Real payload JAR mismatch");
                RuntimePayload.discard(output);
            }
        }finally{
            try(java.util.stream.Stream<Path> files=Files.walk(root)){files.sorted(Comparator.reverseOrder()).forEach(path->{try{Files.delete(path);}catch(IOException e){throw new UncheckedIOException(e);}});}
        }
    }

    static final class Crash extends Error{}
    static final class Fixture implements AutoCloseable {
        final File base,runtime,stage,boot;int stops,starts;boolean failStart,crashStart;
        final RuntimeTransaction.Control control=new RuntimeTransaction.Control(){
            public void stop(){stops++;}
            public void start()throws Exception{
                starts++;
                if(crashStart){crashStart=false;throw new Crash();}
                if(failStart){failStart=false;throw new IOException("new recorder rejected");}
            }
        };
        Fixture(boolean previous)throws Exception{
            base=Files.createTempDirectory("acol-runtime-transaction-").toFile();runtime=new File(base,"runtime");stage=new File(runtime,"update-stage");boot=new File(base,"service.d/entry.sh");
            for(String name:RuntimePayload.FILES){if(previous)write(new File(runtime,name),"old:"+name);write(new File(stage,name),"new:"+name);}
            if(previous){write(boot,"old boot");write(new File(base,"runtime.version"),"old-hash");write(new File(base,"initialized"),"old-init");}
            for(String name:new String[]{"records.db","records.db-wal","records.db-shm","owner.cert","owner.user","settings.keep"})write(new File(base,name),"protected:"+name);
        }
        RuntimeTransaction transaction(){return new RuntimeTransaction(base,boot,(file,execute)->{});}
        void old()throws Exception{
            for(String name:RuntimePayload.FILES)check(read(new File(runtime,name)).equals("old:"+name),"Old payload lost: "+name);
            check(read(boot).equals("old boot"),"Boot entry lost");check(read(new File(base,"runtime.version")).equals("old-hash"),"Old version lost");
            protectedData();
        }
        void protectedData()throws Exception{for(String name:new String[]{"records.db","records.db-wal","records.db-shm","owner.cert","owner.user","settings.keep"})check(read(new File(base,name)).equals("protected:"+name),"Protected data changed: "+name);}
        public void close()throws Exception{try(java.util.stream.Stream<Path> files=Files.walk(base.toPath())){for(Path path:(Iterable<Path>)files.sorted(Comparator.reverseOrder())::iterator)Files.delete(path);}}
    }

    static void transactions()throws Exception{
        try(Fixture f=new Fixture(true)){
            File oldScript=new File(f.runtime,"cutoff.sh"),oldState=new File(f.base,"cutoff/cutoff-pending");
            write(oldScript,"legacy script");write(oldState,"legacy token");
            RuntimeTransaction t=f.transaction();t.apply("new-hash","owner-a",f.control);
            check(read(new File(f.base,"runtime.version")).equals("old-hash"),"Version committed before bridge handshake");
            check(new File(f.base,"update.transaction").isFile(),"Missing recovery marker");
            try{t.commit("wrong-owner");throw new AssertionError();}catch(IOException expected){}
            t.commit("owner-a");check(read(new File(f.base,"runtime.version")).equals("new-hash"),"Commit failed");
            check(read(f.boot).equals("old boot"),"Runtime update must leave existing boot entry alone");
            check(!oldScript.exists()&&!oldState.getParentFile().exists(),"Committed upgrade must retire legacy script/state");
            check(!new File(f.base,"update.transaction").exists()&&!f.stage.exists(),"Committed recovery state left active");f.protectedData();
        }
        try(Fixture f=new Fixture(true)){
            f.failStart=true;try{f.transaction().apply("new","owner-a",f.control);throw new AssertionError();}catch(IOException expected){}
            f.old();check(f.starts==2&&f.stops==2,"Old recorder was not restarted");check(!new File(f.base,"update.transaction").exists(),"Rollback remained pending");
        }
        try(Fixture f=new Fixture(true)){
            RuntimeTransaction t=f.transaction();int[] attempts={0};
            RuntimeTransaction.Control expired=new RuntimeTransaction.Control(){
                public void stop()throws IOException{attempts[0]++;throw new IOException("stop deadline expired");}
                public void start(){throw new AssertionError("Expired update tried to start a recorder");}
            };
            try{t.apply("new","owner-a",expired,false);throw new AssertionError();}catch(IOException expected){}
            check(attempts[0]==1&&new File(f.base,"update.transaction").isFile(),"Recovery must retain journal for fresh deadline");
            t.recover("",token->false,f.control);f.old();
            check(f.stops==1&&f.starts==1&&!new File(f.base,"update.transaction").exists(),"Independent recovery did not finish");
        }
        try(Fixture f=new Fixture(true)){
            f.crashStart=true;try{f.transaction().apply("new","owner-a",f.control);throw new AssertionError();}catch(Crash expected){}
            int stopped=f.stops;
            try{f.transaction().recover("other",token->true,f.control);throw new AssertionError();}catch(IOException expected){}
            check(f.stops==stopped,"Active updater was interrupted");
            f.transaction().recover("other",token->false,f.control);f.old();
        }
        try(Fixture f=new Fixture(true)){
            File added=new File(f.runtime,"transfer.sh");Files.delete(added.toPath());
            RuntimeTransaction t=new RuntimeTransaction(f.base,f.boot,(file,execute)->{if(!file.isFile())throw new IOException("Cannot set permissions on missing file");});
            f.crashStart=true;try{t.apply("new","owner-a",f.control);throw new AssertionError();}catch(Crash expected){}
            check(added.isFile(),"Upgrade did not install added script");
            t.recover("",token->false,f.control);
            check(!added.exists()&&f.starts==2,"Recovery did not restore older file set and restart it");
            for(String name:RuntimePayload.FILES)if(!name.equals("transfer.sh"))check(read(new File(f.runtime,name)).equals("old:"+name),"Recovery lost "+name);
            for(String marker:new String[]{"update.pending","update.installed","update.transaction","runtime.rollback"})check(!new File(f.base,marker).exists(),"Recovery left "+marker);
            f.protectedData();
        }
        try(Fixture f=new Fixture(true)){
            boolean[] injected={false};
            RuntimeTransaction t=new RuntimeTransaction(f.base,f.boot,(file,execute)->{
                if(file.getPath().equals(new File(f.runtime,"bin/libcurvewait.so").getPath())&&!injected[0]){injected[0]=true;throw new IOException("permission denied");}
            });
            try{t.apply("new","owner-a",f.control);throw new AssertionError();}catch(IOException expected){}
            f.old();
        }
        try(Fixture f=new Fixture(true)){
            f.crashStart=true;try{f.transaction().apply("new","owner-a",f.control);}catch(Crash expected){}
            f.failStart=true;try{f.transaction().recover("",token->false,f.control);throw new AssertionError();}catch(IOException expected){}
            check(new File(f.base,"update.transaction").isFile(),"Failed recovery discarded its snapshot");
            f.transaction().recover("",token->false,f.control);f.old();
        }
        try(Fixture f=new Fixture(false)){
            f.failStart=true;try{f.transaction().apply("new","owner-a",f.control);throw new AssertionError();}catch(IOException expected){}
            check(!f.boot.exists()&&!new File(f.base,"runtime.version").exists()&&!new File(f.runtime,"bin/daemon.dex.jar").exists(),"First-install failure left artifacts");f.protectedData();
        }
        try(Fixture f=new Fixture(true)){
            Files.delete(new File(f.stage,"transfer.sh").toPath());
            try{f.transaction().apply("new","owner-a",f.control);throw new AssertionError();}catch(IOException expected){}
            check(f.stops==0,"Invalid payload stopped old recorder");f.old();
        }
        try(Fixture f=new Fixture(true);RandomAccessFile lock=new RandomAccessFile(new File(f.base,"update.lock"),"rw");java.nio.channels.FileLock held=lock.getChannel().lock()){
            try{f.transaction().apply("new","owner-a",f.control);throw new AssertionError();}catch(IOException expected){}
            check(f.stops==0,"Concurrent updater bypassed lock");f.old();
        }
        try(Fixture f=new Fixture(false)){
            write(f.boot.getParentFile(),"blocks creating service.d");
            RuntimeTransaction t=f.transaction();t.apply("new","owner-a",f.control);t.commit("owner-a");
            check(f.starts==1&&read(new File(f.runtime,"service.sh")).equals("new:service.sh"),"Unusable boot directory blocked recorder start");f.protectedData();
        }
        try(Fixture f=new Fixture(true)){
            RuntimeTransaction t=new RuntimeTransaction(f.base,f.boot,(file,execute)->{if(file.getName().equals("libcurvewait.so"))throw new Crash();});
            try{t.apply("new","owner-a",f.control);throw new AssertionError();}catch(Crash expected){}
            check(new File(f.base,"update.pending").isFile()&&!new File(f.base,"update.installed").exists(),"Partial install exposed as installed");
            f.transaction().recover("",token->false,f.control);f.old();
        }
    }

    static void verifiedRecovery()throws Exception{
        try(Fixture f=new Fixture(true)){
            RuntimeTransaction t=f.transaction();
            File zip=archive(f.base.toPath(),RuntimePayload.FILES,49);
            String version=hash(zip),contents=RuntimePayload.extract(zip,f.stage,version);
            String trusted=RuntimePayload.daemonHash(f.stage);
            // Both markers claim success even though the live JAR is from an older release.
            write(new File(f.base,"runtime.version"),version);write(new File(f.runtime,"daemon.sha256"),trusted);
            check(!trusted.equals(RuntimePayload.daemonHash(f.runtime)),"Test requires mixed installation");
            t.applyVerified(version,"updater",f.control,contents);
            try{t.recoverVerified(token->true,f.control,trusted);throw new AssertionError("Live updater interrupted");}
            catch(IOException expected){}
            check(f.stops==1,"Recovery bypassed owner check");
            t.recoverVerified(token->false,f.control,trusted);
            check(f.starts==0&&!new File(f.base,"initialized").exists(),"Older recorder must not restart after migration");
            check(trusted.equals(RuntimePayload.daemonHash(f.runtime)),"Verified new runtime replaced by stale backup");
            check(!new File(f.base,"runtime.version").exists(),"Uncommitted image marked ready");
            f.protectedData();
            t.applyVerified(version,"retry",f.control,contents);
            write(new File(f.runtime,RuntimePayload.DAEMON),"unexpected replacement");
            try{t.commit("retry");throw new AssertionError("Commit accepted changed daemon");}catch(IOException expected){}
            t.recoverVerified(token->false,f.control,trusted);
            check(trusted.equals(RuntimePayload.daemonHash(f.runtime)),"Same-image recovery failed");
            t.applyVerified(version,"final",f.control,contents);t.commit("final");
            check(read(new File(f.runtime,"daemon.sha256")).equals(trusted)&&read(new File(f.base,"runtime.version")).equals(version),"Missing committed hashes");
            f.protectedData();
        }
        try(Fixture f=new Fixture(true)){
            RuntimeTransaction t=f.transaction();
            // Legacy journal lacks digest fields, has a stale backup and an incomplete live image.
            t.apply("old-hash","legacy",f.control,false);
            write(new File(f.runtime,RuntimePayload.DAEMON),"old-version-16");
            write(new File(f.stage,RuntimePayload.DAEMON),"old-version-16");
            t.recoverVerified(token->false,f.control,"a".repeat(64));
            check(f.starts==0&&!new File(f.runtime,RuntimePayload.DAEMON).exists(),"Legacy recorder remains executable");
            for(String name:new String[]{"initialized","runtime.version","update.pending","update.installed","update.transaction"})
                check(!new File(f.base,name).exists(),"Stale state: "+name);
            f.protectedData();
            File zip=archive(f.base.toPath(),RuntimePayload.FILES,70);
            String version=hash(zip),contents=RuntimePayload.extract(zip,f.stage,version);
            t.applyVerified(version,"retry",f.control,contents);t.commit("retry");
            check(RuntimePayload.daemonHash(f.runtime).equals(RuntimePayload.packagedDaemon(new FileInputStream(zip))),"Legacy journal blocked repair");
            f.protectedData();
        }
    }
    static void sqliteRecovery()throws Exception{
        try{Class.forName("org.sqlite.JDBC");}catch(ClassNotFoundException unavailable){return;}
        try(Fixture f=new Fixture(true)){
            // Replace only this test's sentinels with an isolated WAL-mode database.
            for(String name:new String[]{"records.db","records.db-wal","records.db-shm"})Files.delete(f.base.toPath().resolve(name));
            String url="jdbc:sqlite:"+new File(f.base,"records.db");
            try(var db=java.sql.DriverManager.getConnection(url);var sql=db.createStatement()){
                sql.execute("PRAGMA journal_mode=WAL");sql.execute("PRAGMA wal_autocheckpoint=0");
                sql.execute("PRAGMA user_version=16");
                sql.execute("CREATE TABLE sessions(id INTEGER PRIMARY KEY, active INTEGER)");
                sql.execute("INSERT INTO sessions VALUES(1,1)");
                sql.execute("PRAGMA wal_checkpoint(TRUNCATE)");
                RuntimeTransaction t=f.transaction();
                File zip=archive(f.base.toPath(),RuntimePayload.FILES,57);
                String version=hash(zip),contents=RuntimePayload.extract(zip,f.stage,version);
                t.applyVerified(version,"first",f.control,contents);
                sql.execute("PRAGMA user_version=17");
                sql.execute("CREATE TABLE charge_events(session INTEGER, kind TEXT)");
                sql.execute("INSERT INTO charge_events VALUES(1,'warm')");
                Path wal=f.base.toPath().resolve("records.db-wal");
                byte[] original=Files.readAllBytes(wal);
                t.recoverVerified(token->false,f.control,RuntimePayload.daemonHash(f.stage));
                t.applyVerified(version,"second",f.control,contents);t.commit("second");
                check(f.starts==0&&original.length>0&&Arrays.equals(original,Files.readAllBytes(wal)),"Migration WAL changed during repair");
            }
            try(var db=java.sql.DriverManager.getConnection(url);var sql=db.createStatement()){
                try(var row=sql.executeQuery("PRAGMA user_version")){check(row.next()&&row.getInt(1)==17,"Database downgraded");}
                try(var row=sql.executeQuery("SELECT active,kind FROM sessions JOIN charge_events ON sessions.id=charge_events.session")){
                    check(row.next()&&row.getInt(1)==1&&row.getString(2).equals("warm"),"Active session or event lost");
                }
                try(var row=sql.executeQuery("PRAGMA integrity_check")){check(row.next()&&row.getString(1).equals("ok"),"Damaged database");}
            }
            System.out.println("SQLite: schema 17, WAL, active session, events and integrity preserved");
        }
    }
    public static void main(String[] args)throws Exception{
        payloadValidation(args);
        transactions();
        verifiedRecovery();
        sqliteRecovery();
        System.out.println("RuntimeUpdate: payload validation, extraction guards and transactional install/rollback passed");
    }
}
