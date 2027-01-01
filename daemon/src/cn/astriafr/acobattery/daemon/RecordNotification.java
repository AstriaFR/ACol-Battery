package cn.astriafr.acobattery.daemon;

import android.app.Activity;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import cn.astriafr.acobattery.common.DischargeNotice;
import cn.astriafr.acobattery.common.OperationTimeout;
import cn.astriafr.acobattery.common.ProcessResponse;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Publishes committed screen-on battery samples without polling the hardware. */
final class RecordNotification {
    static final String SETTING="dischargeNotificationEnabled", RUNTIME_KEY="discharge_notification";
    private static final long MIN_INTERVAL_MS=30_000, RECENT_MS=30*60_000;
    private static final long CANCEL_RETRY_MS=2_000;
    private static final long RESTORE_DELAY_MS=350;
    private static final int INVALID_READING=4;
    private static final int INVALID_INTERVAL=1|2|INVALID_READING|8|Core.REBOOT_GAP|Core.DISCHARGE_REBASE;
    private static final String SCREEN_SAMPLE=
        " FROM samples s"
        +" JOIN usage_raw ending ON ending.session=s.session AND ending.x=s.x";
    private static final String SCREEN_DISCHARGE=
        " WHERE s.session=?1 AND s.x<=?2 AND s.rm>=0 AND s.online=0 AND ending.screen_on=1 AND ending.online=0";
    private static final String ELIGIBLE=SCREEN_SAMPLE
        +" JOIN usage_raw starting ON starting.session=s.session AND starting.x=s.x-s.interval_ms"
        +SCREEN_DISCHARGE+" AND s.interval_ms>="+MIN_INTERVAL_MS
        +" AND s.power>=0 AND (s.quality&"+INVALID_INTERVAL+")=0"
        +" AND starting.screen_on=1 AND starting.online=0"
        +" AND (ending.quality&"+DeferredStats.SCREEN_INTERVAL_UNCERTAIN+")=0"
        +" AND ABS(ending.wall-starting.wall-s.interval_ms)<=2000";
    private static final String LAST_SAMPLE=" ORDER BY s.x DESC LIMIT 1";
    private static final String DISCHARGE_SAMPLE=
        "SELECT s.x,s.rm,s.voltage,s.temp,s.wall,s.pct-(SELECT pct_start FROM sessions WHERE id=s.session),s.pct"
        +" FROM samples s WHERE s.session=?1 AND s.x=COALESCE("
        +"(SELECT s.x"+ELIGIBLE+LAST_SAMPLE+"),"
        +"(SELECT s.x"+SCREEN_SAMPLE+SCREEN_DISCHARGE+" AND (s.quality&"+INVALID_READING+")=0"+LAST_SAMPLE+"))";
    private final SQLiteDatabase db;
    private final Context context;
    private final File ownerFile;
    private final Handler events=new Handler(Looper.getMainLooper());
    private final Runnable restoreTask=this::restoreIfMissing;
    private final NotificationProviderClient provider=new NotificationProviderClient();
    private final RetryGate publishRetry=new RetryGate();
    private long publishSession=-1;
    private final ScheduledThreadPoolExecutor worker=new ScheduledThreadPoolExecutor(1,work->{
        Thread thread=new Thread(work,"aco-record-notice");thread.setDaemon(true);return thread;
    });
    private volatile boolean interactive;
    private final java.util.function.BooleanSupplier paused;
    private volatile Request requested;
    // The notification belongs to the app and can outlive this recorder process.
    private volatile boolean noticeMayExist=true;
    private Cancellation cancellation;
    private long shownSession=-1,shownX=-1;
    private boolean restorePending,watcherStarted,publishQueued;
    private NotificationAppWatcher watcher;

    static final class Request {
        final long session,x;
        final boolean charging,highCapacity;
        final String protocol;
        final int handshakeMw;
        Request(RecordTrack track,long x,boolean highCapacity){
            session=track.session;this.x=x;charging=track.state==1;this.highCapacity=highCapacity;
            // Copy the current negotiation before dispatch. The session row holds the historical peak.
            protocol=charging&&track.liveProtocol!=null?track.liveProtocol:"—";
            handshakeMw=charging?track.livePowerMw:0;
        }
        boolean sameSample(Request other){
            return other!=null&&session==other.session&&x==other.x&&charging==other.charging
                &&protocol.equals(other.protocol)&&handshakeMw==other.handshakeMw;
        }
    }

    private final class Cancellation implements Runnable {
        private final RetryGate failures=new RetryGate();
        private boolean running;
        private ScheduledFuture<?> retry;

        // Called under the notice lock. No timer survives screen-off in hourly mode.
        void schedule(){
            if(running||worker.isShutdown()||paused.getAsBoolean())return;
            if(retry!=null)retry.cancel(false);
            long at=failures.deadline(interactive);
            retry=at==Long.MAX_VALUE?null:worker.schedule(this,Math.max(0,at-SystemClock.elapsedRealtime()),TimeUnit.MILLISECONDS);
        }

        @Override public void run(){
            synchronized(RecordNotification.this){
                if(cancellation!=this||paused.getAsBoolean())return;
                if(!failures.ready(SystemClock.elapsedRealtime(),interactive)){schedule();return;}
                running=true;
            }
            boolean withdrawn=false;
            try{withdrawn=!noticeMayExist||deliver("--ez","visible","false");}
            catch(Exception failure){
                android.util.Log.w("AColBattery","Record notification cancellation failed",failure);
            }
            if(withdrawn){
                shownSession=shownX=-1;
                noticeMayExist=false;
            }
            synchronized(RecordNotification.this){
                if(cancellation!=this)return;
                running=false;
                if(withdrawn)cancellation=null;
                else{
                    failures.failed(SystemClock.elapsedRealtime(),CANCEL_RETRY_MS*(failures.failures()+1));
                    schedule();
                }
            }
        }
    }

    RecordNotification(Context context,SQLiteDatabase db,File data,java.util.function.BooleanSupplier paused){
        this.paused=paused;
        this.context=context;this.db=db;ownerFile=new File(data,"owner.user");
        worker.setRemoveOnCancelPolicy(true);
    }
    static int invalidChargeQuality(long x){return x==0?INVALID_READING:INVALID_INTERVAL;}

    synchronized void screen(boolean interactive){
        if(this.interactive==interactive)return;
        this.interactive=interactive;
        events.removeCallbacks(restoreTask);
        if(interactive&&restorePending)events.postDelayed(restoreTask,RESTORE_DELAY_MS);
        if(cancellation!=null&&(interactive||cancellation.failures.hourly()))cancellation.schedule();
    }
    synchronized void sample(RecordTrack track,long x,boolean highCapacity){
        long session=track.session;
        Request before=requested;
        if(!interactive){
            if(before==null||before.session!=session)clear();
            return;
        }
        if(worker.isShutdown())return;
        Request next=new Request(track,x,highCapacity);
        if(next.sameSample(before))return;
        discardCancellation();
        requested=next;
        if(!watcherStarted){watcherStarted=true;worker.execute(this::startWatcher);}
        if(!publishQueued){publishQueued=true;worker.execute(this::publishLatest);}
    }
    private void publishLatest(){
        Request latest;
        synchronized(this){publishQueued=false;latest=requested;}
        if(latest!=null)publish(latest,false);
    }
    synchronized void clear(){
        events.removeCallbacks(restoreTask);
        restorePending=false;
        if(requested!=null)discardCancellation();
        requested=null;
        scheduleCancellation(null);
    }
    private synchronized void scheduleCancellation(Request request){
        if(requested!=request||!noticeMayExist||cancellation!=null||worker.isShutdown())return;
        cancellation=new Cancellation();
        worker.execute(cancellation);
    }
    private void discardCancellation(){
        if(cancellation!=null&&cancellation.retry!=null)cancellation.retry.cancel(false);
        cancellation=null;
    }
    private synchronized boolean beginPublish(Request request){
        if(requested!=request||!interactive)return false;
        noticeMayExist=true;
        return true;
    }
    void close(){
        synchronized(this){
            if(worker.isShutdown())return;
            discardCancellation();
            clear();
            worker.execute(()->{if(watcher!=null)watcher.close();});
            worker.shutdown();
        }
        try{if(!worker.awaitTermination(1800,TimeUnit.MILLISECONDS))worker.shutdownNow();}
        catch(InterruptedException interrupted){worker.shutdownNow();Thread.currentThread().interrupt();}
        finally{provider.close();}
    }

    private void startWatcher(){
        try{watcher=new NotificationAppWatcher(context,Integer.parseInt(Owner.read(ownerFile)),this::appBackgrounded);}
        catch(Exception|LinkageError unavailable){
            android.util.Log.w("AColBattery","Record notification lifecycle observer unavailable",unavailable);
        }
    }

    private synchronized void appBackgrounded(){
        if(requested==null||worker.isShutdown())return;
        restorePending=true;
        if(interactive){
            events.removeCallbacks(restoreTask);
            events.postDelayed(restoreTask,RESTORE_DELAY_MS);
        }
    }

    private synchronized void restoreIfMissing(){
        if(!interactive||!restorePending||requested==null||worker.isShutdown())return;
        worker.execute(()->{
            Request latest;
            synchronized(this){
                if(!interactive||!restorePending||requested==null)return;
                restorePending=false;
                latest=requested;
            }
            if(watcher!=null&&watcher.canRestore())publish(latest,true);
        });
    }

    private void publish(Request request,boolean restore){
        if(requested!=request||!interactive)return;
        if(publishSession!=request.session){publishRetry.reset();publishSession=request.session;}
        if(!publishRetry.ready(SystemClock.elapsedRealtime(),interactive))return;
        try{
            if(request.charging){publishCharge(request,restore);return;}
            long x,wall;
            double rm,voltage,temp,percentChange,pct;
            try(Cursor row=db.rawQuery(DISCHARGE_SAMPLE,
                    new String[]{Long.toString(request.session),Long.toString(request.x)})){
                if(!row.moveToFirst()){
                    if(!restore&&interactive)scheduleCancellation(request);
                    return;
                }
                x=row.getLong(0);rm=row.getDouble(1);voltage=reading(row,2);
                temp=reading(row,3);wall=row.getLong(4);percentChange=reading(row,5);
                pct=reading(row,6);
            }
            if(!restore&&shownSession==request.session&&shownX==x)return;
            double watts=recentPower(request.session,x);
            double wh=RemainingEnergy.wh(rm,voltage,request.highCapacity);
            long minutes=watts>0&&Core.finite(wh)?Math.round(wh/watts*60):-1;
            if(!beginPublish(request))return;
            if(!deliver("--ez","visible","true","--ez","onlyIfMissing",Boolean.toString(restore),"--el","wall",Long.toString(wall),
                "--es","rm",Double.toString(rm),"--es","wh",Double.toString(wh),
                "--es","voltage",Double.toString(voltage/1000),"--es","temp",Double.toString(temp),
                "--es","watts",Double.toString(watts),"--el","minutes",Long.toString(minutes),
                "--es","pct",Double.toString(pct),"--es","percentChange",Double.toString(percentChange),
                "--el","elapsed",Long.toString(x)))return;
            shownSession=request.session;shownX=x;
        }catch(Exception failure){
            publishRetry.failed(SystemClock.elapsedRealtime(),2000);
            android.util.Log.w("AColBattery","Record notification update failed",failure);
        }
    }

    private void publishCharge(Request request,boolean restore)throws Exception{
        long wall;
        boolean dualCell;
        double rm,current,watts,voltage,temp,percentChange,pct,cell1,cell2;
        try(Cursor row=db.rawQuery("SELECT s.wall,s.rm,s.current,s.power,s.voltage,s.temp,t.cell_count,s.quality,s.pct-t.pct_start,s.pct,s.cell1,s.cell2 FROM samples s"
                +" JOIN sessions t ON t.id=s.session WHERE s.session=? AND s.x=? AND s.online=1 AND (s.quality&?)=0",
                new String[]{Long.toString(request.session),Long.toString(request.x),Integer.toString(invalidChargeQuality(request.x))})){
            if(!row.moveToFirst()){
                if(!restore&&interactive)scheduleCancellation(request);
                return;
            }
            wall=row.getLong(0);rm=reading(row,1);
            current=Core.sampleCurrent(reading(row,2),row.getInt(6),row.getInt(7));
            watts=reading(row,3);voltage=reading(row,4);temp=reading(row,5);
            percentChange=reading(row,8);pct=reading(row,9);
            dualCell=row.getInt(6)==2;
            cell1=reading(row,10);cell2=reading(row,11);
        }
        if(!beginPublish(request))return;
        if(!deliver("--ez","visible","true","--ez","charging","true","--ez","onlyIfMissing",Boolean.toString(restore),
                "--el","wall",Long.toString(wall),"--el","elapsed",Long.toString(request.x),
                "--es","protocol",request.protocol,"--el","handshakeMw",Integer.toString(request.handshakeMw),
                "--es","pct",Double.toString(pct),"--es","percentChange",Double.toString(percentChange),
                "--es","rm",Double.toString(rm),"--es","current",Double.toString(current),
                "--ez","dualCell",Boolean.toString(dualCell),
                "--es","cell1Mv",Double.toString(cell1),"--es","cell2Mv",Double.toString(cell2),
                "--es","watts",Double.toString(watts),"--es","voltage",Double.toString(voltage/1000),"--es","temp",Double.toString(temp)))return;
        shownSession=request.session;shownX=request.x;
    }

    private static double reading(Cursor row,int column){return row.isNull(column)?Double.NaN:row.getDouble(column);}
    private double recentPower(long session,long end){
        long from=Math.max(0,end-RECENT_MS);
        double wattMillis=0;long millis=0;
        try(Cursor rows=db.rawQuery("SELECT s.x,s.interval_ms,s.power"+ELIGIBLE+" AND s.x>?3",
                new String[]{Long.toString(session),Long.toString(end),Long.toString(from)})){
            while(rows.moveToNext()){
                double watts=rows.getDouble(2);
                if(!Core.includeInPowerAverage(watts,true))continue;
                long duration=Math.min(rows.getLong(1),rows.getLong(0)-from);
                wattMillis+=watts*duration;
                millis+=duration;
            }
        }
        return millis>0?wattMillis/millis:Double.NaN;
    }
    private boolean deliver(String... extras)throws Exception{
        boolean withdrawing="false".equals(extras[2]);
        boolean result=sendNotice(withdrawing,extras);
        if(!withdrawing)publishRetry.reset();
        return result;
    }
    private boolean sendNotice(boolean withdrawing,String[] extras)throws Exception{
        int user=Integer.parseInt(Owner.read(ownerFile));
        if(user<0)throw new IOException("Invalid notification user");
        long sequence=SystemClock.elapsedRealtimeNanos();
        Bundle snapshot=new Bundle();
        snapshot.putLong(DischargeNotice.SEQUENCE,sequence);
        for(int i=0;i<extras.length;i+=3){
            String key=extras[i+1],value=extras[i+2];
            switch(extras[i].charAt(3)){
                case 'z':snapshot.putBoolean(key,Boolean.parseBoolean(value));break;
                case 'l':snapshot.putLong(key,Long.parseLong(value));break;
                default:snapshot.putString(key,value);break;
            }
        }
        Boolean direct=provider.deliver(user,snapshot,interactive);
        if(direct!=null)return direct;
        List<String> command=new ArrayList<>(Arrays.asList("/system/bin/content","call",
            "--uri","content://"+DischargeNotice.AUTHORITY,"--user",Integer.toString(user),"--method",DischargeNotice.ACTION,
            "--extra",DischargeNotice.SEQUENCE+":l:"+sequence));
        for(int i=0;i<extras.length;i+=3){
            char type=extras[i].charAt(3);
            command.add("--extra");command.add(extras[i+1]+":"+(type=='z'?'b':type)+":"+extras[i+2]);
        }
        try{
            String result=run(command,1500);
            if(result.contains("posted=true"))return true;
            if(result.contains("posted=false"))return false;
            throw new IOException(result);
        }
        catch(IOException unavailable){
            List<String> fallback=new ArrayList<>(Arrays.asList("/system/bin/cmd","activity","broadcast"));
            if(!withdrawing)fallback.add("--async");
            fallback.addAll(Arrays.asList("--user",Integer.toString(user),"--receiver-replace-pending",
                "-a",DischargeNotice.ACTION,"-n",Owner.PACKAGE+"/"+DischargeNotice.RECEIVER,
                "--el",DischargeNotice.SEQUENCE,Long.toString(sequence)));
            fallback.addAll(Arrays.asList(extras));
            try{
                String result=run(fallback,800);
                return !withdrawing||result.contains("Broadcast completed: result="+Activity.RESULT_OK);
            }
            catch(IOException failure){failure.addSuppressed(unavailable);throw failure;}
        }
    }
    private static String run(List<String> command,int timeout)throws Exception{
        java.lang.Process process=new ProcessBuilder(command).redirectErrorStream(true).start();
        ProcessResponse result=ProcessResponse.read(process,OperationTimeout.deadline(timeout),2048);
        if(result.code!=0||result.text.contains("Error:"))throw new IOException(result.text);
        return result.text;
    }
}
