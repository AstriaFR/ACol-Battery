package cn.astriafr.acobattery.daemon;

import java.util.function.Consumer;

/** Screen-state rules independent of display subscription and Android services. */
final class ScreenState {
    static final long POLL_MS=5000;
    private static final long OFF_GRACE_MS=60_000;
    private long dischargeQuietAt;
    long quietAt(boolean plugged){
        return plugged?Long.MAX_VALUE:dischargeQuietAt;
    }
    boolean needsPoll(long now,long quietAt){
        // Keep trying until we have actually observed a screen state.
        return !known||now<quietAt;
    }
    // Apply before sleeping, including when a deadline crosses the grace period.
    static long allowedDeadline(long due,long now,long quietAt,long dischargeDue){
        if(quietAt==Long.MAX_VALUE)return due;
        return now>=quietAt||due>=quietAt?dischargeDue:due;
    }
    interface Source { Boolean read()throws Exception; }
    final Core.Sampling sampling;final Source power,display;final Consumer<Throwable> failure;
    boolean known,available;String source="unavailable",error="";long changedAt=-1;
    ScreenState(Core.Sampling sampling,Source power,Source display,Consumer<Throwable> failure){
        this.sampling=sampling;this.power=power;this.display=display;this.failure=failure;
    }
    private Boolean read(Source reader){
        try{return reader.read();}
        catch(Throwable e){failure.accept(e);return null;}
    }
    boolean refresh(long now,boolean initial){
        Boolean on=read(power);
        if(on!=null)return accept(on,now,initial,"power");
        on=read(display);
        if(on!=null)return accept(on,now,initial,"display");
        available=false;error="电源和显示状态暂不可用";return false;
    }
    // Passive wake checks must leave the previous off boundary and its deadline
    // untouched when the screen is still off or the services are unavailable.
    boolean recoverWake(long now){
        if(!known||sampling.interactive)return false;
        Boolean on=read(power);
        if(on!=null)return on&&accept(true,now,false,"power");
        return Boolean.TRUE.equals(read(display))&&accept(true,now,false,"display");
    }
    boolean accept(boolean on,long now,boolean initial,String from){
        boolean first=!known,changed=sampling.interactive!=on;
        known=available=true;source=from;error="";
        if(first||changed){
            changedAt=now;
            // A restart during sleep must not grant another minute of wakeups.
            dischargeQuietAt=on?Long.MAX_VALUE:first?0:now+OFF_GRACE_MS;
        }
        if(initial){sampling.interactive=on;return false;}
        if(sampling.screen(on,now))return true;
        if(first){sampling.screenSample=true;sampling.next=now;return true;}
        return false;
    }
}
