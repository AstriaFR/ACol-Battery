package cn.astriafr.acobattery.common;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import org.json.*;

/** Common filesystem data-safety tests: error log/reset maintenance, database rebuild and backup/restore transfer. */
public final class DataSafetyTest {
    static final DatabaseRebuild.Guard OK=phase->{};
    static final class Crash extends Error{}
    static void check(boolean value,String message){if(!value)throw new AssertionError(message);}
    static void put(Path path,String text)throws Exception{Files.createDirectories(path.getParent());Files.write(path,text.getBytes(StandardCharsets.UTF_8));}
    static String text(Path path)throws Exception{return new String(Files.readAllBytes(path),StandardCharsets.UTF_8);}
    static void write(File file,String text)throws Exception{Files.write(file.toPath(),text.getBytes(StandardCharsets.UTF_8));}
    static String read(File file)throws Exception{return new String(Files.readAllBytes(file.toPath()),StandardCharsets.UTF_8);}

    static void maintenance(Path task)throws Exception{
        ErrorLogStore logs=new ErrorLogStore(task.resolve("logs").toFile());
        logs.append("failure","读取失败","原始错误\n完整报告");logs.append("fallback","初始化降级","回退日志");
        JSONObject first=logs.list(0,1),second=logs.list(first.getInt("next"),1);
        check(first.getJSONArray("items").length()==1&&first.getBoolean("more"),"List must page metadata");
        check(second.getJSONArray("items").length()==1&&!second.getBoolean("more"),"Second page missing");
        String id=first.getJSONArray("items").getJSONObject(0).getString("id");check(!logs.read(id).isEmpty(),"Report detail missing");
        try{logs.read("../../outside");throw new AssertionError("Traversal accepted");}catch(IOException expected){}

        Path root=task.resolve("reset-root");put(root.resolve("runtime/program"),"bin");put(root.resolve("records.db"),"db");put(root.resolve("database-backups/old/records.db"),"bak");
        try{AllDataReset.clear(root.toFile(),Collections.singleton(".."),()->{});throw new AssertionError("Invalid preservation path accepted");}catch(IOException expected){}
        check(Files.exists(root.resolve("records.db")),"Preflight failure changed records");
        try{AllDataReset.clear(root.toFile(),Collections.singleton("runtime"),()->{throw new IOException("interrupted");});throw new AssertionError("Interruption not raised");}catch(IOException expected){}
        check(Files.exists(root.resolve(AllDataReset.PENDING)),"Interrupted cleanup must remain marked");

        Path outside=task.resolve("outside");put(outside.resolve("keep"),"keep");
        try{Files.createSymbolicLink(root.resolve("link"),outside);}catch(IOException|UnsupportedOperationException|SecurityException unavailable){}
        AllDataReset.clear(root.toFile(),Collections.singleton("runtime"),()->{});
        check(Files.exists(root.resolve("runtime/program")),"Runtime was removed");
        check(!Files.exists(root.resolve("records.db"))&&!Files.exists(root.resolve("database-backups"))&&!Files.exists(root.resolve(AllDataReset.PENDING)),"User data or pending marker remains");
        check(Files.exists(outside.resolve("keep")),"Cleanup followed symlink outside root");
    }

    static void databaseRebuild(File root)throws Exception{
        // External export + cancel + stale-file rejection + interrupted commit recovery.
        File dir=new File(root,"external");check(dir.mkdir(),"Cannot create external test directory");
        File extDb=new File(dir,"records.db"),extWal=new File(dir,"records.db-wal");write(extDb,"original-db");write(extWal,"original-wal");
        String token=UUID.randomUUID().toString();JSONObject prepared=DatabaseRebuild.prepareExternal(dir,"records.db",token,()->{},OK);
        File zip=new File(dir,"rebuild-export-"+token+".zip");check(prepared.getLong("size")==zip.length(),"Archive size mismatch");
        try(ZipFile archive=new ZipFile(zip)){check(archive.getEntry("records.db")!=null&&archive.getEntry("records.db-wal")!=null,"Archive missing database files");}
        DatabaseRebuild.cancelExternal(dir,token);check(!zip.exists()&&extDb.exists()&&extWal.exists(),"Cancel lost original database");

        token=UUID.randomUUID().toString();DatabaseRebuild.prepareExternal(dir,"records.db",token,()->{},OK);write(extDb,"changed-db");
        try{DatabaseRebuild.commitExternal(dir,"records.db",token,()->{},OK);throw new AssertionError("Changed database accepted");}catch(IOException expected){}
        check(read(extDb).equals("changed-db")&&extWal.exists(),"Rejected commit modified database");DatabaseRebuild.cancelExternal(dir,token);

        token=UUID.randomUUID().toString();DatabaseRebuild.prepareExternal(dir,"records.db",token,()->{},OK);
        try{DatabaseRebuild.commitExternal(dir,"records.db",token,()->{},phase->{if(phase.equals("reset:records.db-wal"))throw new Crash();});throw new AssertionError();}catch(Crash expected){}
        try{DatabaseRebuild.checkPending(dir);throw new AssertionError("Interrupted reset did not block startup");}catch(IOException expected){}
        String retry=UUID.randomUUID().toString();DatabaseRebuild.prepareExternal(dir,"records.db",retry,()->{},OK);
        check(read(extDb).equals("changed-db")&&read(extWal).equals("original-wal"),"Interrupted reset did not recover originals");
        DatabaseRebuild.commitExternal(dir,"records.db",retry,()->{},OK);
        check(!extDb.exists()&&!extWal.exists()&&!new File(dir,"rebuild-export-"+retry+".zip").exists(),"Successful reset retained live files");

        // Internal rebuild + failure safety + crash retry + directory/traversal guards.
        File db=new File(root,"records.db"),wal=new File(root,"records.db-wal"),settings=new File(root,"ui-preferences.json");
        write(db,"database-original");write(wal,"wal-original");write(settings,"settings-original");int[] stopped={0};
        File backup=DatabaseRebuild.rebuild(root,"records.db",()->stopped[0]++,OK);
        check(stopped[0]==1&&!db.exists()&&!wal.exists()&&read(new File(backup,"records.db")).equals("database-original")&&read(settings).equals("settings-original"),"Rebuild contract failed");
        DatabaseRebuild.checkPending(root);

        write(db,"second-db");write(wal,"second-wal");
        try{DatabaseRebuild.rebuild(root,"records.db",()->{},phase->{if(phase.equals("copy"))throw new IOException("disk full");});throw new AssertionError();}catch(IOException expected){}
        check(read(db).equals("second-db")&&!new File(root,DatabaseRebuild.PENDING).exists(),"Failed backup modified originals or set pending");
        try{DatabaseRebuild.rebuild(root,"records.db",()->{},phase->{if(phase.equals("reset:records.db-wal"))throw new Crash();});throw new AssertionError();}catch(Crash expected){}
        try{DatabaseRebuild.checkPending(root);throw new AssertionError();}catch(IOException expected){}
        File recovered=DatabaseRebuild.rebuild(root,"records.db",()->{},OK);
        check(read(new File(recovered,"records.db")).equals("second-db")&&read(new File(recovered,"records.db-wal")).equals("second-wal")&&!new File(root,DatabaseRebuild.PENDING).exists(),"Retry did not restore coherent backup");

        check(db.mkdir(),"Cannot create test database directory");File dirBackup=DatabaseRebuild.rebuild(root,"records.db",()->{},OK);
        check(!db.exists()&&new File(dirBackup,"records.db").isDirectory(),"Empty invalid DB directory not backed up safely");
        check(db.mkdir(),"Cannot create nonempty DB directory");write(new File(db,"keep"),"do not remove");
        try{DatabaseRebuild.rebuild(root,"records.db",()->{},OK);throw new AssertionError("Nonempty directory deleted");}catch(IOException expected){}
        check(read(new File(db,"keep")).equals("do not remove"),"Nonempty directory modified");
        Files.delete(new File(db,"keep").toPath());Files.delete(db.toPath());write(db,"live-original");
        StartupFailure.write(new File(root,DatabaseRebuild.PENDING),new JSONObject().put("backup","../outside").toString());
        try{DatabaseRebuild.rebuild(root,"records.db",()->{},OK);throw new AssertionError("Traversal backup accepted");}catch(IOException expected){}
        check(read(db).equals("live-original"),"Invalid recovery state touched live data");
    }

    static final String[] RETIRED={"root/daemon.log","root/daemon.previous.log","app/files/initialization-error.txt","app/files/initialization-fallback.txt","root/cutoff/cutoff-pending","root/gauge-update.state","root/gauge-update.state.next"};
    static void altered(File from,File to,String entryName,byte[] replacement)throws Exception{
        try(ZipFile source=new ZipFile(from);ZipOutputStream out=new ZipOutputStream(new FileOutputStream(to))){
            Enumeration<? extends ZipEntry> files=source.entries();
            while(files.hasMoreElements()){
                ZipEntry file=files.nextElement();out.putNextEntry(new ZipEntry(file.getName()));
                if(file.getName().equals(entryName))out.write(replacement);
                else try(InputStream in=source.getInputStream(file)){byte[] b=new byte[8192];int n;while((n=in.read(b))!=-1)out.write(b,0,n);}
                out.closeEntry();
            }
        }
    }
    static final String OLD_DAY="app_webview/Default/IndexedDB/day.bin";
    static void legacyArchive(File from,File to)throws Exception{
        try(ZipFile source=new ZipFile(from);ZipOutputStream out=new ZipOutputStream(new FileOutputStream(to))){
            JSONObject meta;try(InputStream in=source.getInputStream(source.getEntry("manifest.json"))){ByteArrayOutputStream b=new ByteArrayOutputStream();byte[] buffer=new byte[8192];int n;while((n=in.read(buffer))!=-1)b.write(buffer,0,n);meta=new JSONObject(b.toString("UTF-8"));}
            Enumeration<? extends ZipEntry> files=source.entries();
            while(files.hasMoreElements()){
                ZipEntry file=files.nextElement();if(file.getName().equals("manifest.json"))continue;
                if(file.getName().startsWith("app/databases/acol-front.db")){
                    meta.getJSONObject("entries").remove(file.getName());
                    meta.put("bytes",meta.getLong("bytes")-file.getSize());
                    continue;
                }
                out.putNextEntry(new ZipEntry(file.getName()));try(InputStream in=source.getInputStream(file)){byte[] b=new byte[8192];int n;while((n=in.read(b))!=-1)out.write(b,0,n);}out.closeEntry();
            }
            byte[] log="old diagnostic".getBytes(StandardCharsets.UTF_8);String hash=DataArchive.hex(java.security.MessageDigest.getInstance("SHA-256").digest(log));
            for(String name:RETIRED){out.putNextEntry(new ZipEntry(name));out.write(log);out.closeEntry();meta.getJSONObject("entries").put(name,new JSONObject().put("size",log.length).put("sha256",hash));meta.put("bytes",meta.getLong("bytes")+log.length);}
            byte[] day="逐小时使用时间".getBytes(StandardCharsets.UTF_8);
            out.putNextEntry(new ZipEntry("app/"+OLD_DAY));out.write(day);out.closeEntry();
            meta.getJSONObject("entries").put("app/"+OLD_DAY,new JSONObject().put("size",day.length)
                .put("sha256",DataArchive.hex(java.security.MessageDigest.getInstance("SHA-256").digest(day))));
            meta.put("bytes",meta.getLong("bytes")+day.length);
            out.putNextEntry(new ZipEntry("manifest.json"));out.write(meta.toString().getBytes(StandardCharsets.UTF_8));out.closeEntry();
        }
    }

    static void webViewRetirement(Path test)throws Exception{
        Path live=test.resolve("live"),copy=test.resolve("copy");
        check(!WebViewProfile.needsImport(live.toFile())&&!Files.exists(live),"Created blank WebView profile");
        put(live.resolve("app_webview/BrowserMetrics-spare.pma"),"spare");
        check(!WebViewProfile.needsImport(live.toFile()),"Opened Chromium for an empty profile");
        String[] old={OLD_DAY,"app_webview/Default/Local Storage/log","no_backup/.webview/spare",
            "cache/WebView/cache","shared_prefs/WebViewChromiumPrefs.xml","databases/webview.db-wal"};
        String[] keep={"databases/acol-front.db","databases/acol-front.db-wal","databases/acol-front.db-shm",
            "shared_prefs/display.xml","files/error-logs/report.txt","files/app_webview/note"};
        for(String name:old)put(live.resolve(name),"old");
        check(WebViewProfile.needsImport(live.toFile()),"Ignored old browser data");
        for(String name:keep)put(live.resolve(name),"keep");
        put(live.resolve("no_backup/acol-transfer.pending"),"pending");
        DataArchive.snapshotApp(live.toFile(),copy.toFile(),()->{});
        for(String name:old)check(!Files.exists(copy.resolve(name)),"Copied legacy state: "+name);
        for(String name:keep)check(text(copy.resolve(name)).equals("keep"),"Missing native data: "+name);
        try{WebViewProfile.retire(live.toFile(),()->{throw new IOException("verification failed");});
            throw new AssertionError("Bypassed migration verification");}catch(IOException expected){}
        for(String name:old)check(Files.exists(live.resolve(name)),"Deleted unverified data: "+name);
        WebViewProfile.retire(live.toFile(),()->{});
        WebViewProfile.retire(live.toFile(),()->{throw new AssertionError("Repeated cleanup");});
        check(!Files.exists(live.resolve("app_webview")),"Profile directory remains");
        for(String name:old)check(!Files.exists(live.resolve(name)),"Legacy file remains: "+name);
        for(String name:keep)check(text(live.resolve(name)).equals("keep"),"Removed unrelated data: "+name);
        check(text(live.resolve("no_backup/acol-transfer.pending")).equals("pending"),"Lost transfer marker");
    }

    static void dataTransfer(Path test,String[] args)throws Exception{
        Path snap=test.resolve("snapshot");put(snap.resolve("root/records.db"),"backup-records");put(snap.resolve("root/error-logs/log.txt"),"后台错误");put(snap.resolve("app/files/error-logs/example.txt"),"完整报告");put(snap.resolve("app/app_webview/Default/IndexedDB/day.bin"),"逐小时使用时间");put(snap.resolve("app/shared_prefs/user.xml"),"theme and choices");
        put(snap.resolve("app/shared_prefs/WebViewChromiumPrefs.xml"),"prefs");
        put(snap.resolve("app/databases/acol-front.db"),"native");
        put(snap.resolve("app/databases/acol-front.db-wal"),"native-wal");
        for(String name:RETIRED)put(snap.resolve(name),"obsolete diagnostic");
        File archive=test.resolve("backup.acoldata").toFile();JSONObject manifest=DataArchive.pack(snap.toFile(),archive,"test",()->{});
        check(DataArchive.inspect(archive,null,()->{}).getLong("bytes")==manifest.getLong("bytes"),"Archive round trip failed");
        JSONObject entries=manifest.getJSONObject("entries");
        check(!entries.has("app/"+OLD_DAY)&&!entries.has("app/shared_prefs/WebViewChromiumPrefs.xml"),"WebView leaked into backup");
        check(entries.has("app/databases/acol-front.db")&&entries.has("app/databases/acol-front.db-wal"),"Native data missing");
        for(String name:RETIRED)check(!manifest.getJSONObject("entries").has(name),"Excluded state included in backup: "+name);

        File legacy=test.resolve("legacy.acoldata").toFile();legacyArchive(archive,legacy);Path legacyOut=test.resolve("legacy-output");DataArchive.inspect(legacy,legacyOut.toFile(),()->{});
        for(String name:RETIRED)check(!Files.exists(legacyOut.resolve(name)),"Excluded state restored from legacy backup: "+name);
        check(text(legacyOut.resolve("root/records.db")).equals("backup-records")&&text(legacyOut.resolve("app/files/error-logs/example.txt")).equals("完整报告"),"Legacy filtering changed valid data");

        File broken=test.resolve("broken.zip").toFile();altered(archive,broken,"root/records.db","modified".getBytes(StandardCharsets.UTF_8));
        try{DataArchive.inspect(broken,null,()->{});throw new AssertionError("Corruption accepted");}catch(IOException expected){}
        for(String forbidden:new String[]{"root/../runtime/service.sh","root/runtime/evil","root/owner.cert","app/shared_prefs/maintenance.xml","app/../files/evil","app/code_cache/evil"})
            try{DataArchive.validName(forbidden);throw new AssertionError("Unsafe archive path accepted: "+forbidden);}catch(IOException expected){}

        Path root=test.resolve("root"),app=test.resolve("app");
        put(root.resolve("records.db"),"original-records");put(root.resolve("runtime/program"),"protected-program");put(root.resolve("recording.disabled"),"old setting");
        put(app.resolve("files/old.txt"),"original-app");put(app.resolve("app_webview/old.bin"),"original-hours");put(app.resolve("no_backup/acol-transfer.pending"),"operation-marker");
        put(root.resolve("gauge-update.state"),"current boot interruption");

        // Interrupted apply rolls back cleanly.
        String token=UUID.randomUUID().toString();Path job=root.resolve("transfer/"+token);Files.createDirectories(job);DataArchive.inspect(archive,job.resolve("incoming").toFile(),()->{});
        DataRestore restore=new DataRestore(root.toFile(),app.toFile(),job.toFile(),token);restore.prepare(()->{});
        int[] steps={0};try{restore.apply(()->{if(++steps[0]==3)throw new IOException("simulated interruption");});throw new AssertionError();}catch(IOException expected){}
        restore.recover();restore.recover();check(text(root.resolve("records.db")).equals("original-records")&&text(app.resolve("app_webview/old.bin")).equals("original-hours"),"Interrupted overwrite did not roll back");restore.clean();

        // Failed trial rollback removes trial WAL/SHM and preserves original pause state, without touching post-rollback WAL.
        String trialToken=UUID.randomUUID().toString();Path trialJob=root.resolve("transfer/"+trialToken);Files.createDirectories(trialJob);DataArchive.inspect(archive,trialJob.resolve("incoming").toFile(),()->{});
        DataRestore trial=new DataRestore(root.toFile(),app.toFile(),trialJob.toFile(),trialToken);trial.prepare(()->{});trial.apply(()->{});
        check(!Files.exists(app.resolve("app_webview")),"Native restore recreated app_webview");
        put(root.resolve("records.db-wal"),"trial WAL");put(root.resolve("records.db-shm"),"trial shared memory");RecordingGate.pause(root.toFile(),"simulated unavailable battery read");
        trial.recover();
        check(text(app.resolve("app_webview/old.bin")).equals("original-hours"),"Rollback lost profile");
        check(text(root.resolve("records.db")).equals("original-records")&&!Files.exists(root.resolve("records.db-wal"))&&!Files.exists(root.resolve("records.db-shm")),"Trial sidecars remained after rollback");
        check(text(root.resolve(RecordingGate.DISABLED)).equals("old setting")&&!Files.exists(root.resolve(RecordingGate.PROBLEM)),"Previous pause state lost");
        put(root.resolve("records.db-wal"),"WAL after original recorder restarted");trial.recover();trial.clean();
        check(text(root.resolve("records.db-wal")).equals("WAL after original recorder restarted"),"Retry removed post-rollback WAL");

        // Committed restore replaces user data while protecting runtime and driver recovery state.
        String token2=UUID.randomUUID().toString();Path job2=root.resolve("transfer/"+token2);Files.createDirectories(job2);DataArchive.inspect(legacy,job2.resolve("incoming").toFile(),()->{});
        DataRestore success=new DataRestore(root.toFile(),app.toFile(),job2.toFile(),token2);success.prepare(()->{});success.apply(()->{});success.commit();success.recover();success.clean();
        check(text(app.resolve(OLD_DAY)).equals("逐小时使用时间"),"Legacy profile unavailable for import");
        check(!Files.exists(app.resolve("databases/acol-front.db"))&&WebViewProfile.needsImport(app.toFile()),"Old backup skipped import");
        check(text(root.resolve("gauge-update.state")).equals("current boot interruption")&&!Files.exists(root.resolve("gauge-update.state.next")),"Restore overwrote current driver recovery state");
        check(text(root.resolve("records.db")).equals("backup-records")&&!Files.exists(root.resolve("recording.disabled"))&&!Files.exists(app.resolve("files/old.txt"))&&text(root.resolve("runtime/program")).equals("protected-program"),"Committed replacement mismatch");

        if(args.length==3){File payload=test.resolve("payload").toFile();payload.mkdir();RuntimePayload.extract(new File(args[1]),payload,args[2]);check(new File(payload,"transfer.sh").isFile(),"Transfer worker missing from payload");RuntimePayload.discard(payload);}
    }

    public static void main(String[] args)throws Exception{
        Path base=args.length>0?Paths.get(args[0]).toAbsolutePath().normalize():Files.createTempDirectory("acol-data-safety-root-");
        Files.createDirectories(base);
        Path task=Files.createTempDirectory(base,"data-safety-");
        check(task.toRealPath().startsWith(base.toRealPath()),"Temporary test directory escaped parent");
        try{
            maintenance(task.resolve("maint"));
            File rebuildDir=task.resolve("rebuild").toFile();check(rebuildDir.mkdir(),"Cannot create rebuild dir");
            databaseRebuild(rebuildDir);
            webViewRetirement(task.resolve("profile"));
            dataTransfer(task.resolve("transfer"),args);
            System.out.println("DataSafety: maintenance/reset, database rebuild and backup/restore transfer passed");
        }finally{
            try(java.util.stream.Stream<Path> paths=Files.walk(task)){for(Path p:(Iterable<Path>)paths.sorted(Comparator.reverseOrder())::iterator){if(!p.toAbsolutePath().normalize().startsWith(task))throw new IOException("Invalid cleanup path");Files.deleteIfExists(p);}}
            if(args.length==0)Files.deleteIfExists(base);
        }
    }
}
