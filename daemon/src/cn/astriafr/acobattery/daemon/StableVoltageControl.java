package cn.astriafr.acobattery.daemon;

import static cn.astriafr.acobattery.daemon.ChargingCurrentControl.*;

/** Stable mode only. All thresholds refer to the highest cell, in mV. */
final class StableVoltageControl {

    private static final int START_MARGIN=70, MIN_MARGIN=40, STEP=15, PROTECTION_MARGIN=10;
    private static final long FIRST_STEP_MS=30_000, NEXT_STEP_MS=20_000;
    private static final VoltageBand SLOW_RISE=new VoltageBand(VOLTAGE_CURRENT_STEP,4);
    private static final VoltageBand TRIM_400=new VoltageBand(-400,1);
    private static final VoltageBand TRIM_1000=new VoltageBand(-1000,1);
    private int margin=START_MARGIN;
    private boolean initialApplication=true;
    private long since=-1,lastApplied=-1;

    void interrupt(){since=lastApplied=-1;}

    void reset(){
        interrupt();
        margin=START_MARGIN;
    }

    void resetConnection(){
        reset();
        initialApplication=true;
    }

    VoltageLimits prepareFirst(VoltageLimits v){
        if(!initialApplication)return v;
        margin=v.stage==Stage.HIGH_SOC?START_MARGIN-STEP:START_MARGIN;
        return limits(v.limitMv,v.stage);
    }

    private VoltageLimits limits(int limit,Stage stage){
        int target=limit-margin;
        return new VoltageLimits(limit,stage,limit-stage.halfRiseOffset-20,limit-stage.rampEndOffset-20,
            target,target+(margin==MIN_MARGIN?15:20),limit-PROTECTION_MARGIN);
    }

    VoltageLimits observe(VoltageLimits previous,VoltageLimits requested,boolean known){
        if(previous==null||previous.limitMv!=requested.limitMv)reset();
        else if(!known||previous.stage!=requested.stage)interrupt();
        return limits(requested.limitMv,requested.stage);
    }

    static VoltageBand band(VoltageLimits v,double raw,double predicted){
        // The 10 s clamp takes precedence. These steps also cover a still-high cell after it expires.
        // For margins 70/55/40 the stronger cut starts at limit minus 35/25/15 mV.
        int margin=v.limitMv-v.targetMv;
        int strongCutMv=v.limitMv-(margin==70?35:margin==55?25:15);
        if(raw>=strongCutMv)return TRIM_1000;
        if(raw>=v.rapidMv)return TRIM_400;
        // Prediction can trim early, but never triggers a large cut on its own.
        if(predicted>=v.targetMv+10)return VoltageBand.TRIM;
        if(predicted>=v.targetMv+4)return VoltageBand.FINE_TRIM;
        if(predicted>=v.targetMv-4)return VoltageBand.HOLD;
        if(predicted>=v.targetMv-20)return SLOW_RISE;
        return predicted>=v.rampEndMv?VoltageBand.RISE:VoltageBand.FAST_RISE;
    }

    // Advancing a target must not itself request a current increase.
    VoltageLimits applied(VoltageLimits v,long now,double raw,boolean voltageControlled,boolean clamped){
        initialApplication=false;
        if(clamped){
            reset();
            return limits(v.limitMv,v.stage);
        }
        if(margin==MIN_MARGIN)return v;
        // Like normal mode, count intervals dominated by voltage hold or reduction.
        // Keep the stable-mode rapid-cut guard and never count missing samples or rises.
        boolean controlled=voltageControlled&&raw<v.rapidMv;
        if(!controlled||lastApplied<0||now<lastApplied||now-lastApplied>MAX_GAP_MS)since=-1;
        lastApplied=now;
        if(!controlled)return v;
        if(since<0)since=now;
        if(now-since<(margin==START_MARGIN?FIRST_STEP_MS:NEXT_STEP_MS))return v;
        margin-=STEP;
        since=now;
        return limits(v.limitMv,v.stage);
    }
}
