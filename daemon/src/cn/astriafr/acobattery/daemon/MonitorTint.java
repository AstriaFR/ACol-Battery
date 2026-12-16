package cn.astriafr.acobattery.daemon;

import android.os.IBinder;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The root overlay has no Activity window. Read the same SystemUI tint used by the clock. */
final class MonitorTint implements AutoCloseable {
    private static final Pattern TINT=Pattern.compile("(?m)^[ \\t]*mIconTint[ \\t]*[:=][ \\t]*(?:0x|#)([0-9a-fA-F]{7,8})[ \\t]*$");
    private static final Pattern AREAS=Pattern.compile("(?m)^[ \\t]*mTintAreas[ \\t]*[:=][ \\t]*\\[([^\\r\\n]*)\\][ \\t]*$");
    private static final Pattern RECT=Pattern.compile("Rect\\((-?\\d+),\\s*(-?\\d+)\\s*-\\s*(-?\\d+),\\s*(-?\\d+)\\)");
    private static final int REFRESH_MS=500;

    // Same majority-of-width and top-edge rule as DarkIconDispatcher.isInArea.
    static Boolean statusBlack(String dump,int left,int width){
        Matcher tint=TINT.matcher(dump),areas=AREAS.matcher(dump);
        if(!tint.find()||!areas.find()||width<=0)return null;
        String hex=tint.group(1),bounds=areas.group(1).trim();
        if(tint.find()||areas.find())return null;
        int color=(int)Long.parseLong(hex,16);
        if((color>>>24)==0)return null;
        boolean applies=bounds.isEmpty();
        if(!applies)try{
            for(String rect:bounds.split("(?<=\\)),\\s*",-1)){
                Matcher m=RECT.matcher(rect.trim());
                if(!m.matches())return null;
                int x=Integer.parseInt(m.group(1)),y=Integer.parseInt(m.group(2));
                int right=Integer.parseInt(m.group(3)),bottom=Integer.parseInt(m.group(4));
                if(right<=x||bottom<=y)return null;
                long overlap=Math.min((long)left+width,right)-Math.max(left,x);
                if(y<=0&&overlap*2>width)applies=true;
            }
        }catch(NumberFormatException invalid){return null;}
        // SystemUI uses white outside all tinted regions. Ignore alpha and mContrastTint.
        return applies&&299*((color>>16)&255)+587*((color>>8)&255)+114*(color&255)<128000;
    }

    interface Source { Boolean read(int left,int width)throws Exception; }
    static final class SystemBar implements Source {
        private IBinder activity;
        public Boolean read(int left,int width)throws Exception{
            if(activity==null||!activity.isBinderAlive())
                activity=(IBinder)Class.forName("android.os.ServiceManager").getMethod("checkService",String.class).invoke(null,"activity");
            if(activity==null)return null;
            String result=BinderSnapshot.read(activity,"SystemUI",150,16384,Thread.currentThread()::isInterrupted,
                "service","com.android.systemui/.SystemUIService","DarkIconDispatcherImpl");
            return statusBlack(result,left,width);
        }
    }

    private final ScheduledThreadPoolExecutor worker=new ScheduledThreadPoolExecutor(1,r->{
        Thread t=new Thread(r,"aco-monitor-tint");t.setDaemon(true);t.setPriority(Thread.MIN_PRIORITY);return t;
    });
    private final Source bar;
    private final BooleanSupplier themeBlack;
    private final Runnable redraw;
    private ScheduledFuture<?> task;
    private int generation,left,width;
    private boolean black;

    MonitorTint(Source bar,BooleanSupplier themeBlack,Runnable redraw){
        this.bar=bar;this.themeBlack=themeBlack;this.redraw=redraw;
        worker.setRemoveOnCancelPolicy(true);
        worker.setKeepAliveTime(10,TimeUnit.SECONDS);
        worker.allowCoreThreadTimeOut(true);
    }

    synchronized boolean blackText(MonitorAppearance appearance,int x,int w){
        if(!appearance.followSystem||worker.isShutdown()){stop();return appearance.blackText;}
        if(task==null||left!=x||width!=w){
            stop();
            left=x;width=w;
            black=themeBlack.getAsBoolean();
            int token=generation;
            task=worker.scheduleWithFixedDelay(new Runnable(){
                int misses,skip;
                @Override public void run(){
                    Boolean value=null;
                    if(skip>0)skip--;
                    else{
                        try{value=bar.read(x,w);}catch(Exception ignored){}
                        // Unsupported ROMs: back off only the SystemUI query, never the live theme check.
                        if(value!=null)misses=0;
                        else if(++misses>=3)skip=7;
                    }
                    boolean next=value!=null?value:themeBlack.getAsBoolean();
                    synchronized(MonitorTint.this){
                        if(token!=generation||black==next)return;
                        black=next;
                    }
                    redraw.run();
                }
            },0,REFRESH_MS,TimeUnit.MILLISECONDS);
        }
        return black;
    }

    synchronized void stop(){
        if(task!=null){generation++;task.cancel(false);task=null;}
    }
    @Override public synchronized void close(){stop();worker.shutdownNow();}
}
