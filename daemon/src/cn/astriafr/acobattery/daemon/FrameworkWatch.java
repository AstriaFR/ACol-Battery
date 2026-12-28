package cn.astriafr.acobattery.daemon;

import android.os.IBinder;
import android.os.DeadObjectException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;

/** A surviving root process must not reuse framework proxies after a soft reboot. */
final class FrameworkWatch implements AutoCloseable {
    interface Lookup { IBinder get(String name)throws Exception; }
    private final List<IBinder> services=new ArrayList<>();
    private final Runnable wake;
    private final IBinder.DeathRecipient death=this::lost;
    private volatile boolean failed,closed;
    private String usageError="";
    String usageError(){return usageError;}
    private void optionalUnavailable(String name,String detail){
        if(name.equals("usagestats"))usageError="应用使用统计服务暂不可用："+detail;
    }

    FrameworkWatch(Runnable wake){this.wake=wake;}
    private static IBinder lookup(String name)throws Exception {
        return (IBinder)Class.forName("android.os.ServiceManager")
            .getMethod("checkService",String.class).invoke(null,name);
    }

    // A soft reboot can leave the supervisor alive while system_server is still publishing services.
    // Check before creating the system context. The collector links fresh binders after initialization.
    interface Pause { void sleep(long ms)throws InterruptedException; }
    private static final long READY_RETRY_MS=500,READY_TIMEOUT_MS=10_000,DISPLAY_GRACE_MS=600;
    static void awaitReady()throws Exception {
        awaitReady(FrameworkWatch::lookup,android.os.SystemClock::elapsedRealtime,Thread::sleep);
    }
    static void awaitReady(Lookup lookup,LongSupplier elapsed,Pause pause)throws Exception {
        long deadline=elapsed.getAsLong()+READY_TIMEOUT_MS;
        long displayUntil=0;
        while(true){
            String missing=null;
            for(String name:REQUIRED){
                IBinder binder=lookup.get(name);
                if(binder==null||!binder.isBinderAlive()){missing=name;break;}
            }
            long now=elapsed.getAsLong();
            if(missing!=null){
                if(now>=deadline)throw new IOException("系统服务尚未就绪："+missing);
                pause.sleep(Math.min(READY_RETRY_MS,deadline-now));
                continue;
            }
            // Display is optional. Allow a short startup lag without blocking headless devices.
            if(displayUntil==0)displayUntil=Math.min(deadline,now+DISPLAY_GRACE_MS);
            if(now>=displayUntil)return;
            IBinder display;
            try{display=lookup.get("display");}catch(Exception unavailable){return;}
            if(display!=null&&display.isBinderAlive())return;
            pause.sleep(Math.min(READY_RETRY_MS,displayUntil-now));
        }
    }
    private static final List<String> REQUIRED=java.util.Arrays.asList("activity","package");
    void start()throws Exception {start(FrameworkWatch::lookup);}
    void start(Lookup lookup)throws Exception {
        try {
            for(String name:new String[]{"activity","usagestats","display","power","package"}) {
                boolean optional=!REQUIRED.contains(name);
                IBinder binder;
                try{binder=lookup.get(name);}catch(Exception unavailable){if(optional){optionalUnavailable(name,cause(unavailable).toString());continue;}throw unavailable;}
                if(binder==null||!binder.isBinderAlive()){if(optional){optionalUnavailable(name,"服务尚未就绪");continue;}throw new IOException("系统服务尚未就绪："+name);}
                try{binder.linkToDeath(death,0);services.add(binder);}catch(Exception unavailable){if(!optional)throw unavailable;optionalUnavailable(name,cause(unavailable).toString());}
            }
            if(!healthy())throw new IOException("系统服务正在重启，稍后自动重试。");
        }catch(Exception e){close();throw e;}
    }
    synchronized void lost(){
        if(!closed&&!failed){failed=true;wake.run();}
    }
    synchronized boolean healthy(){
        if(failed||closed)return false;
        for(IBinder binder:services)if(!binder.isBinderAlive()){lost();return false;}
        return !services.isEmpty();
    }
    static Throwable cause(Throwable error){
        for(int i=0;i<16&&error.getCause()!=null&&error.getCause()!=error;i++)error=error.getCause();
        return error;
    }
    void observe(Throwable error){
        for(int i=0;i<16&&error!=null;i++,error=error.getCause())
            if(error instanceof DeadObjectException){lost();return;}
    }
    @Override public synchronized void close(){
        closed=true;
        for(IBinder binder:services)try{binder.unlinkToDeath(death,0);}catch(RuntimeException ignored){}
        services.clear();
    }
}
