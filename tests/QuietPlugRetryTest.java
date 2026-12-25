package cn.astriafr.acobattery.daemon;

public final class QuietPlugRetryTest {
    static void expect(boolean b){if(!b)throw new AssertionError();}
    static final class Phone implements QuietPlugRetry.Queue {
        Runnable next;long now,delay;int reads,callbacks,signals;boolean online,known=true,eligible=true;
        final QuietPlugRetry probe=new QuietPlugRetry(this,this,()->now,()->eligible,()->signals++);
        public boolean post(Runnable r,long ms){expect(next==null);next=r;delay=ms;callbacks++;return true;}
        public void remove(Runnable r){if(next==r)next=null;}
        void fire(){Runnable r=next;next=null;expect(r!=null);now+=delay;r.run();}
        PowerInputs.Result run(boolean broadcast,boolean active,boolean accel,boolean receiver){
            return probe.check(now,broadcast,active,accel,receiver,()->{
                reads++;return known?new PowerInputs.Result(online,false):PowerInputs.Result.unknown("unknown");
            });
        }
    }
    public static void main(String[] args){
        Phone p=new Phone();
        for(int i=0;i<1000;i++)expect(p.run(false,false,true,true)==null);
        expect(p.reads==0&&p.callbacks==0);
        // Positive kernel hint is independent of a successfully registered receiver.
        p.online=true;expect(p.run(false,true,true,true).online&&p.callbacks==0);
        // Early broadcast, delayed sysfs, retry sees the actual supply.
        p.online=false;p.known=false;expect(!p.run(true,false,true,true).known&&p.delay==250);
        p.fire();p.online=p.known=true;expect(p.signals==1&&p.run(false,false,true,true).online&&p.next==null);
        // A later kernel event can also resolve it immediately and cancel the retry.
        p.online=false;p.run(true,false,true,true);Runnable stale=p.next;
        p.online=true;expect(p.run(false,true,true,true).online&&p.next==null);
        stale.run();expect(p.signals==1);
        // Coalesced hints do not extend the finite retry budget.
        p.online=false;p.run(true,false,true,true);
        int scheduled=p.callbacks;
        for(int i=0;i<30;i++)p.run(false,true,true,true);
        expect(p.callbacks==scheduled);p.fire();p.run(false,false,true,true);expect(p.delay==750);
        p.fire();p.run(false,false,true,true);expect(p.next==null&&p.callbacks==scheduled+1);
        p.run(false,true,true,true);expect(p.next==null);
        // Cancel on unplug; a new connection gets its own budget. No stale callback after cancellation.
        p.probe.clear();p.run(true,false,true,true);stale=p.next;p.probe.clear();stale.run();
        expect(p.next==null&&p.run(false,false,true,true)==null);
        p.run(true,false,true,true);expect(p.next!=null);
        // Handler time pauses during suspend. Don't resurrect stale hints on a later CPU wake.
        int signals=p.signals;p.now+=5000;p.fire();expect(p.signals==signals&&p.run(false,false,true,true)==null);
        p.probe.clear();p.run(true,false,true,true);p.eligible=false;p.fire();expect(p.signals==signals);
        // Existing disabled behavior: if the receiver works, ignore kernel-only events. With no
        // receiver, retain the original one-shot native fallback; neither path schedules retries.
        p.probe.clear();expect(p.run(false,true,false,true)==null);
        expect(p.run(false,true,false,false)!=null&&p.next==null);
        System.out.println("QuietPlugRetryTest OK");
    }
}
