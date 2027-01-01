package cn.astriafr.acobattery.common;

import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.Properties;

/** Recoverable runtime replacement. Never copies, modifies or deletes record data. */
public final class RuntimeTransaction {
    public interface Control { void stop()throws Exception; void start()throws Exception; }
    public interface OwnerAlive { boolean alive(String token); }
    interface Access { void set(File file,boolean executable)throws IOException; }
    private final Access access;
    private final File base,runtime,stage,backup,boot,transaction;
    public RuntimeTransaction(File base,File boot){
        this(base,boot,(file,executable)->{
            if(!file.setReadable(false,false)||!file.setWritable(false,false)||!file.setExecutable(false,false)
                ||!file.setReadable(true,true)||!file.setWritable(true,true)||executable&&!file.setExecutable(true,true))throw new IOException("无法设置后台运行文件权限。");
        });
    }
    RuntimeTransaction(File base,File boot,Access access){
        this.access=access;
        this.base=base;this.boot=boot;runtime=new File(base,"runtime");stage=new File(runtime,"update-stage");
        backup=new File(base,"runtime.rollback");transaction=new File(base,"update.transaction");
    }
    private interface Action { void run()throws Exception; }
    private void locked(Action action)throws Exception{
        try(RandomAccessFile file=new RandomAccessFile(new File(base,"update.lock"),"rw")){
            FileLock lock;
            try{lock=file.getChannel().tryLock();}catch(OverlappingFileLockException busy){lock=null;}
            if(lock==null)throw new IOException("另一个初始化流程正在处理运行环境，请稍后重试。");
            try{action.run();}finally{lock.release();}
        }
    }
    private static void copy(File source,File target)throws IOException{
        Files.createDirectories(target.getParentFile().toPath());
        File next=new File(target.getPath()+".next");
        Files.copy(source.toPath(),next.toPath(),StandardCopyOption.REPLACE_EXISTING);
        // Atomic replacement preserves files already mapped by a running JVM.
        Files.move(next.toPath(),target.toPath(),StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
    }
    private static void text(File file,String value)throws IOException{
        File next=new File(file.getPath()+".next");Files.write(next.toPath(),value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.move(next.toPath(),file.toPath(),StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
    }
    private static void optional(File source,File target)throws IOException{if(source.isFile())copy(source,target);}
    private static void restore(File source,File target)throws IOException{if(source.isFile())copy(source,target);else Files.deleteIfExists(target.toPath());}
    private void permissions(File directory,boolean restoring)throws IOException{
        for(String name:RuntimePayload.FILES){
            File file=new File(directory,name);
            if(restoring&&Files.notExists(file.toPath(),LinkOption.NOFOLLOW_LINKS))continue;
            boolean executable=name.endsWith(".sh")||name.endsWith("aco-launcher");
            access.set(file,executable);
        }
    }
    private void cleanBackup(){
        for(String name:RuntimePayload.FILES)try{Files.deleteIfExists(new File(backup,name+".next").toPath());}catch(IOException ignored){}
        for(String name:new String[]{"version","initialized","boot.entry","ready"})try{Files.deleteIfExists(new File(backup,name).toPath());Files.deleteIfExists(new File(backup,name+".next").toPath());}catch(IOException ignored){}
        removeRetiredScript(backup);
        RuntimePayload.discard(backup);
    }
    private static void removeRetiredScript(File directory){
        try{Files.deleteIfExists(new File(directory,"cutoff.sh").toPath());}catch(IOException|SecurityException ignored){}
    }
    private Properties state()throws IOException{
        Properties state=new Properties();try(InputStream in=new FileInputStream(transaction)){state.load(in);}return state;
    }
    private void prepare(String version,String owner,String contentsDigest)throws Exception{
        cleanBackup();if(backup.exists())throw new IOException("无法准备后台恢复目录。");
        Files.createDirectories(new File(backup,"bin").toPath());
        for(String name:RuntimePayload.FILES)optional(new File(runtime,name),new File(backup,name));
        optional(new File(base,"runtime.version"),new File(backup,"version"));
        optional(new File(base,"initialized"),new File(backup,"initialized"));
        text(new File(backup,"ready"),"1");
        Properties state=new Properties();state.setProperty("version",version);state.setProperty("owner",owner);
        if(contentsDigest!=null){
            state.setProperty("contents",contentsDigest);
            state.setProperty("daemon",RuntimePayload.daemonHash(stage));
        }
        state.setProperty("bootEntryUntouched","true");
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();state.store(bytes,"ACol runtime transaction");
        text(transaction,new String(bytes.toByteArray(),java.nio.charset.StandardCharsets.ISO_8859_1));
        Files.deleteIfExists(new File(base,"update.installed").toPath());text(new File(base,"update.pending"),"1");
    }
    private void install(String contentsDigest)throws Exception{
        for(String name:RuntimePayload.FILES)copy(new File(stage,name),new File(runtime,name));
        if(contentsDigest!=null)RuntimePayload.verifyContents(runtime,contentsDigest);
        permissions(runtime,false);text(new File(base,"update.installed"),"1");
    }

    private void removeRetiredVoltageFiles(){
        removeRetiredScript(runtime);
        removeRetiredScript(stage);
        try{DataArchive.removeTree(base,new File(base,"cutoff"));}catch(IOException|SecurityException ignored){}
    }
    private void rollback(Control control)throws Exception{
        if(!transaction.isFile())return;
        if(!new File(backup,"ready").isFile())throw new IOException("缺少完整的后台恢复文件，已保留更新状态。");
        control.stop();
        for(String name:RuntimePayload.FILES)restore(new File(backup,name),new File(runtime,name));
        restore(new File(backup,"version"),new File(base,"runtime.version"));
        restore(new File(backup,"initialized"),new File(base,"initialized"));
        // Older installers touched the boot entry during preparation. Try to
        // restore it without making it a condition of runtime recovery.
        if(!"true".equals(state().getProperty("bootEntryUntouched")))try{
            restore(new File(backup,"boot.entry"),boot);
            if(boot.isFile())access.set(boot,true);
        }catch(IOException|SecurityException ignored){}
        if(new File(runtime,"bin/daemon.dex.jar").isFile())permissions(runtime,true);
        clearPending();
        // Retain the snapshot until restarting the restored recorder succeeds.
        if(new File(runtime,"bin/daemon.dex.jar").isFile())control.start();
        Files.deleteIfExists(transaction.toPath());cleanBackup();
    }
    private void clearPending()throws IOException{
        Files.deleteIfExists(new File(base,"update.pending").toPath());Files.deleteIfExists(new File(base,"update.installed").toPath());
    }
    void apply(String version,String owner,Control control)throws Exception{
        apply(version,owner,control,true);
    }
    void apply(String version,String owner,Control control,boolean startAfterInstall)throws Exception{
        apply(version,owner,control,startAfterInstall,null);
    }
    public void applyVerified(String version,String owner,Control control,String contentsDigest)throws Exception{
        if(contentsDigest==null||!contentsDigest.matches("[0-9a-f]{64}"))throw new IOException("后台更新文件校验值无效。");
        apply(version,owner,control,false,contentsDigest);
    }
    private void apply(String version,String owner,Control control,boolean startAfterInstall,String contentsDigest)throws Exception{
        locked(()->{
            if(transaction.exists())throw new IOException("上次后台更新尚未恢复，请重新打开应用。");
            if(contentsDigest!=null)RuntimePayload.verifyContents(stage,contentsDigest);
            else for(String name:RuntimePayload.FILES)if(!new File(stage,name).isFile()||new File(stage,name).length()==0)
                throw new IOException("待更新的后台文件不完整。");
            try{
                prepare(version,owner,contentsDigest);control.stop();install(contentsDigest);
                if(startAfterInstall)control.start();
            }catch(Exception failure){
                try{
                    // The split update recovers via a separate command with a fresh
                    // deadline. Preserve its journal for that command or boot.
                    if(transaction.isFile()){if(startAfterInstall)rollback(control);}
                    else if(new File(backup,"ready").isFile())cleanBackup();
                }catch(Exception recovery){failure.addSuppressed(recovery);}
                throw failure;
            }
        });
    }
    public void commit(String owner)throws Exception{
        locked(()->{
            if(!transaction.isFile())return;
            Properties state=state();if(!owner.equals(state.getProperty("owner")))throw new IOException("后台更新会话不匹配，已取消提交。");
            if(state.containsKey("contents")){
                if(!new File(base,"update.installed").isFile())throw new IOException("后台更新尚未安装完成。");
                RuntimePayload.verifyContents(runtime,state.getProperty("contents"));
                String digest=RuntimePayload.daemonHash(runtime);
                if(!digest.equals(state.getProperty("daemon")))throw new IOException("后台程序与更新事务不匹配。");
                text(new File(runtime,"daemon.sha256"),digest);
            }
            text(new File(base,"runtime.version"),state.getProperty("version"));text(new File(base,"initialized"),"1");
            clearPending();Files.deleteIfExists(transaction.toPath());cleanBackup();removeRetiredVoltageFiles();RuntimePayload.discard(stage);
        });
    }
    private boolean sameRecorder(File directory,String expected){
        try{return expected.equals(RuntimePayload.daemonHash(directory));}
        catch(IOException unavailable){return false;}
    }
    // A started update may already have migrated records.db (including its WAL).
    // An old marker, or even a successful probe by the new Admin, says nothing
    // about whether the backup recorder understands that database.
    private void deferToSetup(Control control,Properties state,String expected)throws Exception{
        control.stop();
        Files.deleteIfExists(new File(base,"initialized").toPath());
        Files.deleteIfExists(new File(base,"runtime.version").toPath());
        Files.deleteIfExists(new File(runtime,"daemon.sha256").toPath());
        boolean verified=false;
        if(expected.equals(state.getProperty("daemon"))&&state.containsKey("contents")){
            try{RuntimePayload.verifyContents(runtime,state.getProperty("contents"));verified=true;}
            catch(IOException incomplete){/* A partial copy must never be executable at boot. */}
        }
        File live=new File(runtime,RuntimePayload.DAEMON);
        if(!verified&&Files.exists(live.toPath(),LinkOption.NOFOLLOW_LINKS)){
            File held=new File(backup,RuntimePayload.DAEMON+".next");
            Files.createDirectories(held.getParentFile().toPath());
            Files.move(live.toPath(),held.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }
        // Keep the old snapshot offline until the next verified installation.
        clearPending();
        Files.deleteIfExists(transaction.toPath());
    }
    public void recoverVerified(OwnerAlive alive,Control control,String expected)throws Exception{
        if(expected==null||!expected.matches("[0-9a-f]{64}"))throw new IOException("后台恢复程序摘要无效。");
        recover("",alive,control,expected);
    }
    void recover(String owner,OwnerAlive alive,Control control)throws Exception{
        recover(owner,alive,control,null);
    }
    private void recover(String owner,OwnerAlive alive,Control control,String expected)throws Exception{
        locked(()->{
            if(!transaction.isFile())return;
            Properties journal=state();
            String previous=journal.getProperty("owner","");
            if(!owner.equals(previous)&&alive.alive(previous))throw new IOException("后台正在更新，请等待当前初始化完成。");
            String trusted=expected!=null?expected:journal.getProperty("daemon");
            if(trusted!=null&&(!new File(backup,"ready").isFile()||!sameRecorder(backup,trusted))){
                deferToSetup(control,journal,trusted);
                return;
            }
            rollback(control);
        });
    }
    public void discard()throws Exception{locked(()->{clearPending();Files.deleteIfExists(transaction.toPath());cleanBackup();});}
}
