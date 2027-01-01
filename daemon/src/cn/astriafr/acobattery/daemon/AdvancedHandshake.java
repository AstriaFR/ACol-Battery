// SPDX-License-Identifier: GPL-2.0-only
// Recovery timing adapted from op13-cvchg 2.6.0-beta.1 control/{engine,thresholds}.rs
// Copyright (C) 2025-2026 aapplle. ACol Java adaptation by AstriaFR.
package cn.astriafr.acobattery.daemon;

import java.util.ArrayDeque;
import java.util.Map;
import static cn.astriafr.acobattery.daemon.AdvancedChargePolicy.*;

/** Tick-driven. Never sleeps while holding the parameter lock. */
final class AdvancedHandshake {
    enum Stage { NORMAL, EXIT, WAIT, VERIFY, FAILED }
    Stage stage=Stage.NORMAL;
    private final ArrayDeque<long[]> samples=new ArrayDeque<>();
    private static final long STARTUP_MS=8000,RECOVERY_MS=40000,STABLE_MS=60000,FIRST_FRAME_MS=3500;
    private static final long MAX_RECOVERY_MS=180000;
    private static final int TRACK_MARGIN_MA=250;
    private static final long HIT_INTERVAL_MS=800;
    private static final long STABLE_INPUT_WAIT_MS=5000;
    private static final int STABLE_INPUT_SPAN_MV=20;
    private long firstHitAt,lastHitFrame=-1,relapseFrame=-1;
    private double minInput=Double.NaN,maxInput=Double.NaN;
    private long verifyStart=-1,verifyLast,remaining;
    private int peak,hits,previous,recoveryTarget,priorTarget,relapseHits;
    private long recoveredAt=-1;
    private long start=-1,last=-1,deadline,grace,seen;
    private long apInactiveSince=-1,apExitSince=-1,apInitUntil=-1;
    private boolean apKeep;
    static final class FirstFrame {
        private long end=-1;
        private boolean closed;
        boolean opportunity(long now,int type,double mv,int cell,int warn,int temp,int warm){
            if(closed||type!=AP)return false;
            if(end<0)end=now+FIRST_FRAME_MS;
            if(now>=end||!(mv>=4500&&mv<=6500)||cell>=warn||temp>=warm)closed=true;
            return !closed;
        }
    }
    boolean inProgress(){return stage==Stage.EXIT||stage==Stage.WAIT;}
    boolean apInitWindow(long now){return stage==Stage.WAIT&&now<apInitUntil;}

    void beginApExit(boolean keep){
        apKeep=keep;
        apInactiveSince=apExitSince=-1;
    }

    // Some drivers retain charge_type 14 until the VOOC keep-alive expires.
    boolean apExited(long now,int reported,double input,Map<String,String> log){
        if(stage!=Stage.EXIT)return false;
        String keep=log.get("vooc_online_keep");
        apKeep|="1".equals(keep);
        if(reported<0||!"1".equals(log.get("wired_online"))||!(input>0&&input<6000)){
            apInactiveSince=apExitSince=-1;
            return false;
        }
        if(reported==AP){
            if(!"0".equals(log.get("vooc_started"))||!"0".equals(log.get("vooc_charging"))){
                apInactiveSince=apExitSince=-1;
                return false;
            }
            if(apInactiveSince<0)apInactiveSince=now;
            if(!(apKeep&&"0".equals(keep))&&now-apInactiveSince<3500){
                apExitSince=-1;
                return false;
            }
        }else apInactiveSince=-1;
        // Sample ap_seen only after old-session tail callbacks have settled.
        if(apExitSince<0)apExitSince=now;
        return now-apExitSince>=500&&now<=deadline;
    }

    private void observeInput(double inputMv){
        minInput=Math.min(minInput,inputMv);
        maxInput=Math.max(maxInput,inputMv);
    }

    boolean due(long now,int type,int cap,int target,int bus,double inputMv,boolean eligible){
        return due(now,type,cap,target,bus,inputMv,eligible,now);
    }

    private boolean throttled(int floor,int target,int bus){
        return bus-previous<150&&target>=floor&&peak>=floor&&bus>=2000&&
            target-bus>=1000&&peak-bus>=clamp(peak*12/100,900,1200);
    }

    boolean due(long now,int type,int cap,int target,int bus,double inputMv,boolean eligible,long frame){
        if(stage!=Stage.NORMAL||type==PPS)return false;
        if(start<0)start=now;
        int floor=clamp(cap*55/100,4500,5800);
        if(bus<2000)grace=now+15000;
        if(last>=0&&now-last<HIT_INTERVAL_MS){
            // Fast frames may break a run immediately, but never add hits.
            if(hits>0&&(!eligible||!throttled(floor,target,bus))){
                hits=0;
                minInput=maxInput=inputMv;
            }else if(hits>0)observeInput(inputMv);
            return false;
        }
        if(last>=0&&now-last>3000){samples.clear();hits=0;grace=now+15000;}
        last=now;
        samples.addLast(new long[]{now,bus});
        if(now-samples.getFirst()[0]>=20000){
            int min=Integer.MAX_VALUE;
            for(long[] sample:samples)min=Math.min(min,(int)sample[1]);
            peak=Math.max(peak,min);
            while(!samples.isEmpty()&&samples.getFirst()[0]<=now-20000)samples.removeFirst();
        }
        boolean hit=eligible&&now-start>=153000&&now>=grace&&throttled(floor,target,bus);
        previous=bus;
        if(!hit)hits=0;
        else if(frame!=lastHitFrame){
            if(hits++==0)firstHitAt=now;
            lastHitFrame=frame;
        }
        // Keep the preceding sample so a voltage step at the onset of the dip is visible.
        if(hits==0)minInput=maxInput=inputMv;
        else observeInput(inputMv);
        // Stable VBUS can also accompany real throttling. Never extend the window on a new hit.
        boolean waitForLoad=hits>=3&&high(type,minInput)&&maxInput-minInput<STABLE_INPUT_SPAN_MV&&
            now-firstHitAt<STABLE_INPUT_WAIT_MS;
        if(!eligible||!periodic(now)&&(hits<3||waitForLoad))return false;
        stage=Stage.EXIT;deadline=now+(type==AP?8000:2000);
        // A periodic reset can be due even without a sufficiently high sustained peak.
        recoveryTarget=peak>=floor?peak*90/100:0;
        priorTarget=target;
        return true;
    }
    boolean finishExit(long now,int type,double vbus,long apSeen,boolean exit){
        if(stage!=Stage.EXIT)return false;
        if(type==AP&&(!exit||!(vbus>0&&vbus<6000))){
            if(now>=deadline)stage=Stage.FAILED;
            return false;
        }
        if(type==UFCS&&now<deadline)return false;
        stage=Stage.WAIT;deadline=now+12000;seen=apSeen;
        apInitUntil=type==AP?now+FIRST_FRAME_MS:-1;
        return true;
    }
    boolean resumed(long now,int type,int reported,double vbus,long apSeen){
        if(stage!=Stage.WAIT)return false;
        if(now>=deadline){stage=Stage.FAILED;return false;}
        if(type!=reported||!(type==AP?vbus>7000&&apSeen>seen:vbus>6500))return false;
        if(recoveryTarget==0){
            finishVerification(now);
            return true;
        }
        stage=Stage.VERIFY;verifyStart=verifyLast=now;remaining=RECOVERY_MS;
        recoveredAt=relapseFrame=-1;relapseHits=0;
        return true;
    }
    int priorTarget(){return priorTarget;}
    int sustainedPeak(){return peak;}
    boolean recovered(){return stage==Stage.VERIFY&&recoveredAt>=0;}
    boolean periodic(long now){return start>=0&&now-start>=10800000;}

    boolean startupGrace(long now){
        return stage==Stage.VERIFY&&recoveredAt<0&&now>=verifyStart&&now-verifyStart<STARTUP_MS;
    }

    boolean holdInterruption(long now,boolean highVoltage,boolean discharging){
        if(stage!=Stage.VERIFY||highVoltage&&!discharging)return false;
        if(startupGrace(now))return true;
        // Outside startup a low rail/discharge invalidates the comparison, not the charger.
        finishVerification(now);
        return false;
    }

    private void finishVerification(long now){
        stage=Stage.NORMAL;
        hits=peak=previous=0;
        samples.clear();
        start=now;last=-1;grace=0;
    }

    boolean responsive(long now,int bus,int ceiling,int request,boolean busLimited){
        return responsive(now,bus,ceiling,request,busLimited,false);
    }

    boolean responsive(long now,int bus,int ceiling,int request,boolean busLimited,boolean slowRamp){
        return responsive(now,bus,ceiling,request,busLimited,slowRamp,now);
    }

    boolean responsive(long now,int bus,int ceiling,int request,boolean busLimited,boolean slowRamp,long frame){
        if(stage!=Stage.VERIFY)return stage!=Stage.FAILED;
        boolean held=busLimited&&request<recoveryTarget;
        if(ceiling<recoveryTarget||held){
            // The controller itself prevents a meaningful comparison with the old peak.
            finishVerification(now);
        }else if(recoveredAt<0){
            long elapsed=Math.max(0,now-verifyLast);
            verifyLast=Math.max(verifyLast,now);
            // Only a live, tracking ramp earns time. Startup and gaps consume the normal budget.
            boolean tracking=slowRamp&&elapsed<=3000&&request>0&&request<recoveryTarget&&
                bus>0&&bus>=request-TRACK_MARGIN_MA;
            if(!tracking)remaining-=elapsed;
            if(remaining>=0&&bus>=recoveryTarget)recoveredAt=now;
            else if(remaining<=0)stage=Stage.FAILED;
            else if(now-verifyStart>=MAX_RECOVERY_MS)finishVerification(now);
        }else if(bus>=recoveryTarget){
            relapseHits=0;
            if(now-recoveredAt>=STABLE_MS)finishVerification(now);
        }else if(relapseHits==0||frame-relapseFrame>=HIT_INTERVAL_MS){
            relapseFrame=frame;
            if(++relapseHits>=3)stage=Stage.FAILED;
        }
        return stage!=Stage.FAILED;
    }
}
