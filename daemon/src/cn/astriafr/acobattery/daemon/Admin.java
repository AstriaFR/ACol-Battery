package cn.astriafr.acobattery.daemon;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteDatabaseCorruptException;
import android.os.Looper;
import android.net.LocalSocket;
import android.net.Credentials;
import android.system.Os;
import android.system.OsConstants;
import android.system.ErrnoException;
import org.json.*;
import cn.astriafr.acobattery.common.FriendlyError;
import cn.astriafr.acobattery.common.RuntimeTransaction;
import cn.astriafr.acobattery.common.RuntimePayload;
import cn.astriafr.acobattery.common.OperationTimeout;
import cn.astriafr.acobattery.common.StartupFailure;
import cn.astriafr.acobattery.common.DatabaseRebuild;
import cn.astriafr.acobattery.common.AllDataReset;
import java.io.*;
import java.nio.channels.*;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardOpenOption;

public final class Admin {
    static Context context()throws Exception{
        Looper.prepareMainLooper();
        SafeDatabase.initializeForStandaloneProcess();
        Class<?> at=Class.forName("android.app.ActivityThread");
        return (Context)at.getMethod("getSystemContext").invoke(at.getMethod("systemMain").invoke(null));
    }
    static JSONObject status(){return status(OperationTimeout.deadline());}
    static JSONObject status(long deadline){try{return AppBridge.api("status",new JSONArray(),OperationTimeout.remaining(deadline));}catch(Exception e){return null;}}
    static boolean ready(JSONObject status){return status!=null&&status.optBoolean("ok",false)&&status.optBoolean("frameworkHealthy",true)&&status.optBoolean("recorderReady",true);}
    static boolean sameRecorder(JSONObject status,String digest){
        return status!=null&&status.optInt("schemaVersion",-1)==RecordStore.SCHEMA_VERSION
            &&digest.equals(status.optString("daemonSha256",""));
    }
    static void waitStopped()throws Exception{
        waitStopped(OperationTimeout.deadline());
    }
    static void waitStopped(long deadline)throws Exception{
        for(int i=0;i<100;i++){
            OperationTimeout.remaining(deadline);
            try(RandomAccessFile f=new RandomAccessFile(new File(Owner.BASE,"daemon.lock"),"rw")){
                try(FileLock lock=f.getChannel().tryLock()){if(lock!=null){waitSupervisorStopped(deadline);return;}}
            }catch(OverlappingFileLockException ignored){}
            Thread.sleep(Math.min(100,OperationTimeout.remaining(deadline)));
        }
        throw new IOException("后台尚未完成当前记录，请稍后重试。");
    }
    private static void waitSupervisorStopped(long deadline)throws Exception{
        File launcher=new File(Owner.RUNTIME,"bin/aco-launcher");
        if(new File(Owner.BASE,"update.transaction").exists()){
            File staged=new File(Owner.RUNTIME,"update-stage/bin/aco-launcher");
            if(staged.isFile()&&staged.canExecute())launcher=staged;
        }
        if(!launcher.isFile()||!launcher.canExecute())return;
        Process process=new ProcessBuilder(launcher.getPath(),"--wait-stopped").redirectErrorStream(true).start();
        try{
            if(!process.waitFor(OperationTimeout.remaining(deadline),java.util.concurrent.TimeUnit.MILLISECONDS)){
                process.destroy();
                throw new IOException("后台监护进程尚未退出，请稍后重试。");
            }
        }finally{process.destroy();}
    }
    static JSONObject ensure()throws Exception{long deadline=OperationTimeout.deadline();return ensure(status(deadline),deadline);}
    static JSONObject ensure(JSONObject current)throws Exception{return ensure(current,OperationTimeout.deadline());}
    static JSONObject ensure(JSONObject current,long deadline)throws Exception{
        return ensure(current,deadline,null);
    }
    static void ensureDuringRestore(String token)throws Exception{
        long deadline=OperationTimeout.deadline();
        ensure(status(deadline),deadline,token);
    }
    private static JSONObject ensure(JSONObject current,long deadline,String restoreToken)throws Exception{
        DataTransfer.checkPending(restoreToken);
        if(restoreToken==null)DataTransfer.cleanOrphaned();
        if(new File(Owner.BASE,AllDataReset.PENDING).exists())throw new IOException("清除全部数据未完成，请重新打开应用继续清除。");
        String digest=RuntimePayload.daemonHash(Owner.RUNTIME);
        if(current!=null&&current.optBoolean("ok")&&!sameRecorder(current,digest)){
            stopForUpdate(deadline,true,"service_updated");
            current=null;
        }
        if(ready(current)&&sameRecorder(current,digest))return current;
        // A living collector reconnects framework services and resumes its session.
        if(current!=null)for(int i=0;i<100;i++){Thread.sleep(Math.min(100,OperationTimeout.remaining(deadline)));JSONObject next=status(deadline);if(ready(next)&&sameRecorder(next,digest))return next;}
        OperationTimeout.remaining(deadline);
        DatabaseRebuild.checkPending(Owner.BASE);
        // Check the stored schema before launching the verified recorder.
        SafeDatabase.inspectExisting(new File(Owner.BASE,"records.db"));
        String attempt=StartupFailure.begin(Owner.BASE);
        try{
            ProcessBuilder launcher=new ProcessBuilder(new File(Owner.RUNTIME,"bin/aco-launcher").getPath(),new File(Owner.RUNTIME,"service.sh").getPath()).redirectErrorStream(true);
            if(restoreToken!=null)launcher.environment().put(DataTransfer.RESTORE_TOKEN_ENV,restoreToken);
            Process p=launcher.start();
            if(!p.waitFor(OperationTimeout.remaining(deadline),java.util.concurrent.TimeUnit.MILLISECONDS)){p.destroy();throw new IOException("后台启动超时，请重试。");}
            if(p.exitValue()!=0)throw new IOException("后台启动失败。");
            for(int i=0;i<100;i++){
                StartupFailure.check(Owner.BASE,attempt);
                JSONObject next=status(deadline);if(ready(next)&&sameRecorder(next,digest))return next;
                StartupFailure.check(Owner.BASE,attempt);
                Thread.sleep(Math.min(100,OperationTimeout.remaining(deadline)));
            }
            throw new IOException("记录服务未能启动，请重试初始化。");
        }catch(Exception failure){
            // Prefer the actual fatal cause even when the waiting deadline expires.
            StartupFailure.check(Owner.BASE,attempt);throw failure;
        }
    }
    static RuntimeTransaction transaction(){return new RuntimeTransaction(Owner.BASE,Owner.BOOT);}
    static String ownerToken(int pid){
        try{
            String stat=Owner.read(new File("/proc/"+pid+"/stat"));String[] fields=stat.substring(stat.lastIndexOf(')')+2).split(" +");
            return pid+":"+fields[19]+":"+Owner.read(new File("/proc/sys/kernel/random/boot_id")).trim();
        }catch(Exception missing){return "";}
    }
    static boolean ownerAlive(String token){
        try{int end=token.indexOf(':');return end>0&&token.equals(ownerToken(Integer.parseInt(token.substring(0,end))));}catch(Exception invalid){return false;}
    }
    static RuntimeTransaction.Control updateControl(){
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(8);
        return new RuntimeTransaction.Control(){
            public void stop()throws Exception{stopForUpdate(deadline,true,"service_updated");}
            public void start(){}
        };
    }
    static void stopSupervisorForUpdate()throws Exception {
        File file=new File(Owner.BASE,"supervisor.pid");if(!file.exists())return;
        int pid;
        try{pid=Integer.parseInt(Owner.read(file));}catch(NumberFormatException stale){return;}
        if(pid<=1||pid==android.os.Process.myPid())return;
        File command=new File("/proc/"+pid+"/cmdline");if(!command.exists())return;
        boolean supervisor=false;
        for(String argument:Owner.read(command).split("\u0000"))if(argument.equals(new File(Owner.RUNTIME,"service.sh").getPath()))supervisor=true;
        if(!supervisor)return; // A stale PID file must never target an unrelated process.
        try{Os.kill(pid,OsConstants.SIGTERM);}
        catch(ErrnoException exited){if(exited.errno!=OsConstants.ESRCH)throw exited;}
    }
    static void stopForUpdate()throws Exception {
        stopForUpdate(OperationTimeout.deadline());
    }
    static void stopForUpdate(long deadline)throws Exception {
        stopForUpdate(deadline,false,"data_maintenance");
    }
    private static void stopForUpdate(long deadline,boolean boundedSwitch,String reason)throws Exception {
        // Quiesce the launcher as well: an old supervisor may otherwise wake from
        // its retry delay and start the old collector between the lock check and unzip.
        stopSupervisorForUpdate();
        long statusDeadline=boundedSwitch?Math.min(deadline,System.nanoTime()+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(1500)):deadline;
        JSONObject current=status(statusDeadline);
        Exception shutdownFailure=null;
        if(current!=null&&current.optInt("resumeProtocol",0)>=1){
            int remaining=OperationTimeout.remaining(deadline);
            try{
                JSONObject reply=AppBridge.api("shutdown",new JSONArray().put(reason),boundedSwitch?Math.min(3000,remaining):remaining);
                requireShutdownReply(reply);
            }
            catch(Exception stopFailure){
                shutdownFailure=stopFailure;
                if(boundedSwitch)try{terminateRecorder(deadline);}
                catch(Exception fallbackFailure){fallbackFailure.addSuppressed(stopFailure);throw fallbackFailure;}
            }
        }else{
            // Older collectors interpret shutdown as finish/delete. Stop only the
            // authenticated recorder process, leaving its committed active row intact.
            // SQLite WAL rolls back any in-flight transaction on the next open.
            terminateRecorder(deadline);
        }
        awaitShutdown(() -> waitStopped(deadline),shutdownFailure);
        AdvancedChargeModule.recoverStopped();
    }
    @FunctionalInterface
    interface ShutdownWait{void run()throws Exception;}
    static void awaitShutdown(ShutdownWait wait,Exception shutdownFailure)throws Exception{
        // The recorder can release its locks before a shutdown reply arrives.
        try{wait.run();}
        catch(Exception waitFailure){
            if(shutdownFailure!=null&&shutdownFailure!=waitFailure)waitFailure.addSuppressed(shutdownFailure);
            throw waitFailure;
        }
    }
    static void requireShutdownReply(JSONObject reply)throws IOException{
        if(!reply.optBoolean("ok",false))throw new IOException(reply.optString("error","后台未能停止记录。"));
    }
    private static void terminateRecorder(long deadline)throws Exception{
        LocalSocket connected;
        try{connected=AppBridge.connect("status",new JSONArray(),OperationTimeout.remaining(deadline));}
        catch(IOException absent){return;}
        try(LocalSocket socket=connected){
            Credentials peer=socket.getPeerCredentials();int pid=peer.getPid();
            if(peer.getUid()!=0||pid<=1||pid==android.os.Process.myPid())throw new IOException("无法确认旧后台身份，已取消更新。");
            String command;
            try{command=Owner.read(new File("/proc/"+pid+"/cmdline"));}
            catch(java.nio.file.NoSuchFileException exited){return;}
            boolean recorder=false;
            for(String argument:command.split("\u0000"))if(argument.equals(Main.class.getName()))recorder=true;
            if(!recorder)throw new IOException("旧后台进程身份不匹配，已取消更新。");
            try{Os.kill(pid,OsConstants.SIGTERM);}
            catch(ErrnoException exited){if(exited.errno!=OsConstants.ESRCH)throw exited;}
        }
    }
    static void clearAllData(long deadline)throws Exception{
        clearAllData(deadline,"");
    }
    private static JSONObject clearAllData(long deadline,String token)throws Exception{
        if(!Owner.BASE.getCanonicalPath().equals("/data/adb/aco_battery_app")||Files.isSymbolicLink(Owner.BASE.toPath()))throw new IOException("数据目录异常，已取消清除。");
        File clearLock=new File(Owner.BASE,AllDataReset.LOCK);
        try(FileChannel channel=FileChannel.open(clearLock.toPath(),StandardOpenOption.CREATE,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);FileLock clear=channel.tryLock()){
            if(clear==null)throw new IOException("数据清除正在进行，请稍后重试。");
            if(AllDataReset.resumeCompleted(Owner.BASE,token))return new JSONObject().put("ok",true);
            File pending=new File(Owner.BASE,AllDataReset.PENDING);
            boolean resuming=!Files.notExists(pending.toPath(),LinkOption.NOFOLLOW_LINKS);
            try{
                if(DataTransfer.PENDING.exists()||DataTransfer.running())throw new IOException("数据备份或恢复正在进行，请稍后清除数据。");
                if(new File(Owner.BASE,"update.transaction").exists())throw new IOException("后台更新尚未结束，请稍后清除数据。");
                // Preserve active sessions in case hardware restoration aborts the wipe.
                stopForUpdate(deadline,false,"service_updated");
                try(RandomAccessFile file=new RandomAccessFile(new File(Owner.BASE,"daemon.lock"),"rw");FileLock lock=file.getChannel().tryLock()){
                    if(lock==null)throw new IOException("后台仍在使用数据，已取消清除。");
                    OperationTimeout.remaining(deadline);
                    AdvancedChargeModule.recoverStopped();
                    if(!resuming)restoreParametersBeforeClear();
                    OperationTimeout.remaining(deadline);
                    AllDataReset.clear(Owner.BASE,new java.util.HashSet<>(java.util.Arrays.asList("runtime","runtime.version","owner.cert","owner.user","daemon.lock",AllDataReset.LOCK)),()->OperationTimeout.remaining(deadline),token);
                }
                return new JSONObject().put("ok",true);
            }catch(Exception failure){
                if(token.isEmpty()||resuming||!Files.notExists(pending.toPath(),LinkOption.NOFOLLOW_LINKS))throw failure;
                if(AllDataReset.resumeCompleted(Owner.BASE,token))return new JSONObject().put("ok",true);
                return new JSONObject().put("ok",false).put("safeToCancel",true).put("error",FriendlyError.message(failure))
                    .put("diagnostics",StartupFailure.details(failure));
            }
        }
    }
    private static void restoreParametersBeforeClear()throws IOException{
        String boot=Owner.read(new File("/proc/sys/kernel/random/boot_id")).trim();
        GaugeUpdate gaugeUpdate=new GaugeUpdate(Owner.BASE,boot);
        Pd20W pd20w=new Pd20W(Owner.BASE,boot);
        File records=new File(Owner.BASE,"records.db");
        String failed;
        if(Files.notExists(records.toPath(),LinkOption.NOFOLLOW_LINKS)){
            failed=AdvancedRestore.restoreHardwareDefaults(null,pd20w,gaugeUpdate);
        }else{
            if(!Files.isRegularFile(records.toPath(),LinkOption.NOFOLLOW_LINKS))throw new IOException("记录数据库路径异常，无法恢复参数。");
            SafeDatabase.initializeForStandaloneProcess();
            try(SQLiteDatabase db=SQLiteDatabase.openDatabase(records,SafeDatabase.parameters(SQLiteDatabase.OPEN_READWRITE|SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING))){
                boolean hasRuntime;
                try(Cursor row=db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='runtime'",null)){
                    hasRuntime=row.moveToFirst();
                }
                ChargingThermal acceleration=hasRuntime?new ChargingThermal(db,Owner.BASE,boot,()->{},gaugeUpdate):null;
                failed=AdvancedRestore.restoreHardwareDefaults(acceleration,pd20w,gaugeUpdate);
            }catch(SQLiteDatabaseCorruptException damaged){
                // An acceleration owner may have registered a callback that writes to the broken database.
                OplusVotes.pauseOverride=null;
                failed=AdvancedRestore.restoreHardwareDefaults(null,pd20w,gaugeUpdate);
            }
        }
        if(!failed.isEmpty())throw new IOException("部分参数未能恢复，请重试清除。未恢复："+failed);
    }
    // Only used after repeated launcher failures, when the normal collector
    // cannot provide a screen callback. No alarm or suspend blocker.
    private static void waitForRetry()throws Exception{
        long due=android.os.SystemClock.elapsedRealtime()+RetryGate.HOUR;
        Context ctx=context();
        android.os.PowerManager power=ctx.getSystemService(android.os.PowerManager.class);
        Object signal=new Object();
        android.content.BroadcastReceiver screen=new android.content.BroadcastReceiver(){
            @Override public void onReceive(Context context,android.content.Intent intent){
                synchronized(signal){signal.notifyAll();}
            }
        };
        android.os.HandlerThread events=new android.os.HandlerThread("aco-retry-screen");
        events.start();
        try{
            ctx.registerReceiver(screen,new android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_ON),
                null,new android.os.Handler(events.getLooper()),Context.RECEIVER_EXPORTED);
            synchronized(signal){
                for(;;){
                    long remaining=due-android.os.SystemClock.elapsedRealtime();
                    if(remaining<=0&&power.isInteractive())return;
                    signal.wait(Math.max(0,remaining));
                }
            }
        }finally{
            events.quitSafely();
            ctx.unregisterReceiver(screen);
        }
    }
    public static void main(String[] args)throws Exception{
        if(android.os.Process.myUid()!=0)throw new SecurityException("root required");
        String action=args.length==0?"":args[0];
        try{
            if(action.equals("wait-retry"))waitForRetry();
            else if(action.startsWith("transfer-")){System.out.println(DataTransfer.handle(args));}
            else if(action.equals("ensure")){ensure();System.out.println("READY");}
            else if(action.equals("clear-all-data")){
                if(args.length==1){clearAllData(OperationTimeout.deadline());System.out.println(new JSONObject().put("ok",true));}
                else if(args.length==2&&args[1].matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"))System.out.println(clearAllData(OperationTimeout.deadline(),args[1]));
                else throw new IOException("数据清除标识无效。");
            }
            else if(action.equals("prepare-database-export")){
                if(args.length!=2)throw new IOException("数据库备份参数无效。");
                stopForUpdate();
                try(RandomAccessFile file=new RandomAccessFile(new File(Owner.BASE,"daemon.lock"),"rw");FileLock lock=file.getChannel().tryLock()){
                    if(lock==null)throw new IOException("后台仍在使用数据，请稍后重试。");
                    System.out.println(DatabaseRebuild.prepareExternal(Owner.BASE,"records.db",args[1],()->{},DatabaseRebuild.reportProgress(System.out)));
                }
            }
            else if(action.equals("cancel-database-export")){
                if(args.length!=2)throw new IOException("数据库备份参数无效。");DatabaseRebuild.cancelExternal(Owner.BASE,args[1]);System.out.println(new JSONObject().put("ok",true));
            }
            else if(action.equals("rebuild-database-external")){
                if(args.length!=2)throw new IOException("数据库重建参数无效。");
                stopForUpdate();
                try(RandomAccessFile file=new RandomAccessFile(new File(Owner.BASE,"daemon.lock"),"rw");FileLock lock=file.getChannel().tryLock()){
                    if(lock==null)throw new IOException("后台仍在使用数据，请稍后重试。");
                    DatabaseRebuild.commitExternal(Owner.BASE,"records.db",args[1],()->{},DatabaseRebuild.reportProgress(System.out));System.out.println(new JSONObject().put("ok",true));
                }
            }
            else if(action.equals("apply-update")){
                if(args.length!=4||!args[1].matches("[0-9a-f]{64}"))throw new IOException("后台更新参数无效。");
                String owner=ownerToken(Integer.parseInt(args[2]));if(owner.isEmpty())throw new IOException("无法确认后台更新会话。");
                transaction().applyVerified(args[1],owner,updateControl(),args[3]);System.out.println("INSTALLED");
            }else if(action.equals("recover-update")){
                String hash=args.length==2?args[1]:"";
                if("boot".equals(hash))hash=RuntimePayload.daemonHash(new File(Owner.RUNTIME,"update-stage"));
                transaction().recoverVerified(Admin::ownerAlive,updateControl(),hash);System.out.println("RECOVERED");
            }
            else if(action.equals("stop-update")){
                stopForUpdate(OperationTimeout.deadline(),false,"service_updated");
                // The daemon can exit after committing before its reply arrives.
                // The exclusive database lock, not an IPC reply, proves shutdown.
                System.out.println("STOPPED");
            }else if(action.equals("cleanup")){
                Context ctx=context();
                if(Owner.check(ctx)==1){Files.deleteIfExists(new File(Owner.BASE,"cleanup.request").toPath());System.out.println("REINSTALLED");System.exit(0);}
                if(status()!=null)try{AppBridge.api("shutdown",new JSONArray().put("app_uninstalled"));}catch(Exception ignored){}
                waitStopped();Owner.cleanup();System.out.println("CLEANED");
            }else if(action.equals("boot")){
                Context ctx=context();
                int first=Owner.check(ctx);
                if(first<0){System.out.println("UNKNOWN");System.exit(2);}
                if(first==0){
                    Thread.sleep(15000);int second=Owner.check(ctx);
                    if(second!=0){System.out.println("UNKNOWN");System.exit(2);}
                    Owner.markCleanup();waitStopped();Owner.cleanup();System.out.println("CLEANED");
                }else{
                    ensure();System.out.println("READY");
                }
            }
            else throw new IOException("未知初始化操作。");
        }catch(Exception e){System.err.println(FriendlyError.message(e));StartupFailure.print(e,System.err);System.exit(1);}
        System.exit(0);
    }
}
