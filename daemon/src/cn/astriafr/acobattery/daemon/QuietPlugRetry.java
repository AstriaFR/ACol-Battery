package cn.astriafr.acobattery.daemon;

import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** One short verification window per burst of explicit plug hints. Calls are under the collector mutex. */
final class QuietPlugRetry {
    interface Queue {
        boolean post(Runnable action,long delay);
        void remove(Runnable action);
    }
    private static final long WINDOW=2500;
    private final Object mutex;private final Queue queue;private final LongSupplier clock;
    private final BooleanSupplier eligible;private final Runnable notifyCollector;
    private long lastHint=-1,expires=-1;
    private int attempts;private Runnable pending;private boolean ready;
    QuietPlugRetry(Object mutex,Queue queue,LongSupplier clock,BooleanSupplier eligible,Runnable notifyCollector){
        this.mutex=mutex;this.queue=queue;this.clock=clock;this.eligible=eligible;this.notifyCollector=notifyCollector;
    }
    PowerInputs.Result check(long now,boolean broadcast,boolean active,boolean acceleration,boolean receiver,Supplier<PowerInputs.Result> read){
        boolean hint=broadcast||active&&(acceleration||!receiver);
        boolean retry=take(now);
        if(!hint&&!(acceleration&&retry))return null;
        if(acceleration&&hint)hint(now);
        PowerInputs.Result input=read.get();
        if(input.known&&input.online)clear();
        else if(acceleration)miss(now);
        return input;
    }
    private void hint(long now){
        if(lastHint<0||now-lastHint>WINDOW){clear();expires=now+WINDOW;}
        lastHint=now;
    }
    private void miss(long now){
        if(now>=expires||pending!=null||ready||attempts>=2)return;
        long delay=attempts==0?250:750;
        if(now+delay>expires)return;
        Runnable action=new Runnable(){public void run(){
            synchronized(mutex){
                if(pending!=this)return;
                pending=null;
                if(clock.getAsLong()>expires||!eligible.getAsBoolean())return;
                ready=true;notifyCollector.run();
            }
        }};
        pending=action;attempts++;
        if(!queue.post(action,delay))pending=null;
    }
    private boolean take(long now){
        boolean value=ready&&now<=expires;
        ready=false;return value;
    }
    void clear(){
        if(pending!=null)queue.remove(pending);
        pending=null;ready=false;attempts=0;lastHint=expires=-1;
    }
}
