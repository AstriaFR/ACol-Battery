package cn.astriafr.acobattery.daemon;

import android.content.Context;
import android.os.PowerManager;
import android.os.SystemClock;
import java.io.IOException;
import java.util.function.LongSupplier;
import org.json.JSONException;
import org.json.JSONObject;

/** One bounded suspend blocker per dispatch. Only the sampler acquires and releases. */
final class SamplerWakeLock {
    interface Backend {
        default void prepare() throws IOException {}
        void acquire(long timeoutMs) throws IOException;
        void release() throws IOException;
    }
    private static final class Kernel implements Backend {
        final boolean probe;
        Kernel(boolean probe){this.probe=probe;}
        public void acquire(long timeoutMs)throws IOException{
            int error=Main.kernelHold(timeoutMs,probe);
            if(error!=0)throw new IOException("wake_lock/wake_unlock errno="+error);
        }
        public void release()throws IOException{
            int error=Main.kernelRelease();
            if(error!=0)throw new IOException("wake_unlock errno="+error);
        }
    }
    private static final class Android implements Backend {
        final Context context;
        PowerManager.WakeLock lock;
        Android(Context context){this.context=context;}
        public void prepare()throws IOException{
            if(lock!=null)return;
            PowerManager manager=context.getSystemService(PowerManager.class);
            if(manager==null)throw new IOException("PowerManager unavailable");
            PowerManager.WakeLock next=manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"AColBattery:Sampler");
            next.setReferenceCounted(false);
            lock=next;
        }
        public void acquire(long timeoutMs)throws IOException{
            try{
                lock.acquire(timeoutMs);
                if(!lock.isHeld())throw new IOException("PARTIAL_WAKE_LOCK not held");
            }catch(IOException|RuntimeException|LinkageError error){
                try{release();}catch(RuntimeException|LinkageError ignored){}
                lock=null;
                throw error;
            }
        }
        public void release(){
            if(lock!=null&&lock.isHeld())lock.release();
        }
    }

    private final Backend kernel,android;
    private final LongSupplier clock;
    private final RetryGate retry=new RetryGate();
    private Backend preferred,held;
    private boolean kernelReleaseFailed,androidReleaseFailed;
    private volatile String state="pending",kernelError="",androidError="";

    SamplerWakeLock(Context context,boolean probe){
        this(new Kernel(probe),new Android(context),SystemClock::elapsedRealtime);
    }
    SamplerWakeLock(Backend kernel,Backend android,LongSupplier clock){
        this.kernel=kernel;this.android=android;this.clock=clock;preferred=kernel;
    }
    private Backend other(Backend source){return source==kernel?android:kernel;}
    private void failure(Backend source,Throwable error){
        if(source==kernel)kernelError="kernel: "+error+"\n";
        else androidError="PowerManager: "+error+"\n";
    }
    void acquire(long quietAt,boolean interactive){
        long now=clock.getAsLong();
        if(held!=null||now>=quietAt||!retry.ready(now,interactive))return;
        long deadline=Math.min(now+10_000,quietAt);
        Backend source=preferred;
        for(int i=0;i<2;i++){
            if(clock.getAsLong()>=deadline)return;
            if(source==kernel?kernelReleaseFailed:androidReleaseFailed){
                source=other(source);
                continue;
            }
            try{
                source.prepare();
                long remaining=deadline-clock.getAsLong();
                if(remaining<=0)return;
                source.acquire(remaining);
                held=preferred=source;
                retry.reset();
                if(source==kernel)kernelError="";else androidError="";
                state=source==kernel?"kernel":"android";
                return;
            }catch(IOException|RuntimeException|LinkageError error){
                failure(source,error);
                source=other(source);
            }
        }
        state="unavailable";
        // No retry timer. Try again only on a later eligible sampling event.
        retry.failed(clock.getAsLong(),1000L<<retry.failures());
    }
    void release(){
        Backend source=held;
        if(source==null)return;
        held=null;
        try{source.release();}
        catch(IOException|RuntimeException|LinkageError error){
            failure(source,error);
            // Never keep extending a timed lock we cannot explicitly release.
            if(source==kernel)kernelReleaseFailed=true;else androidReleaseFailed=true;
            preferred=other(source);
            state=kernelReleaseFailed&&androidReleaseFailed?"unavailable":"pending";
        }
    }
    void report(JSONObject out,String key,int flags)throws JSONException{
        String backend=state;
        boolean available="kernel".equals(backend)||"android".equals(backend);
        out.put(key,available?flags|4:flags&~4).put("wakeLockBackend",backend);
    }
    String diagnostics(){return kernelError+androidError;}
}
