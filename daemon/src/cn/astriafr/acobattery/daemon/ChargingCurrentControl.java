package cn.astriafr.acobattery.daemon;

/** Current regulation in protocol mA. Temperature is in tenths of a degree, voltage in cell mV. */
final class ChargingCurrentControl {
    static final int MIN_CURRENT=1000, MAX_CURRENT=15000, FINE_CURRENT_STEP=100, HIGH_SOC_START_CURRENT=800;
    // Protocol-voltage feedback is finer than the stored configuration and thermal baseline.
    static final int VOLTAGE_CURRENT_STEP=50;

    enum Handoff {
        // Each adapter has an inclusive initial maximum and a separate exit threshold.
        NORMAL(92,95, 88,92,"≤ 1.5 A"), WARM(94,97, 90,94,"≤ 1.1 A");

        private final int originalInitial,originalExit,thirdPartyInitial,thirdPartyExit;
        final String currentLabel;
        Handoff(int originalInitial,int originalExit,int thirdPartyInitial,int thirdPartyExit,String currentLabel){
            this.originalInitial=originalInitial;
            this.originalExit=originalExit;
            this.thirdPartyInitial=thirdPartyInitial;
            this.thirdPartyExit=thirdPartyExit;
            this.currentLabel=currentLabel;
        }

        static Handoff at(double measured){return measured>=350?WARM:NORMAL;}

        int percent(boolean thirdParty){return thirdParty?thirdPartyExit:originalExit;}
        int initialMaxPercent(boolean thirdParty){return thirdParty?thirdPartyInitial:originalInitial;}

        boolean bySoc(boolean connected,double percentage,boolean accelerated,boolean thirdParty){
            return connected&&percentage<=100&&(accelerated
                ?percentage>=percent(thirdParty):percentage>initialMaxPercent(thirdParty));
        }

        boolean byVoltage(int requested){return requested<=(this==WARM?1100:1500);}
    }
    static final long POLL_MS=1000, MAX_GAP_MS=3*POLL_MS;
    private static final long RISE_STALL_MS=20_000;
    private static final long VOLTAGE_CONTROL_MS=30_000, VOLTAGE_CLAMP_MS=10_000;
    private static final int PRIMARY_START_CURRENT=1500, COLD_START_RISE=400, HIGH_SOC_RISE=200;
    private static final int HOT_CURRENT=1500, WARM_CURRENT=2000;
    private static final int PAUSE_DELTA=25, RESUME_DELTA=20, HOT_DELTA=22, WARM_DELTA=18, RELEASE_DELTA=15;
    private static final int PROBE_DELTA_TENTHS=-10;
    private static final long ADVANCED_PROBE_DELAY_MS=30_000;
    private static final long THERMAL_RESET_HOLD_MS=30_000;

    // These belong to a physical charge, not to a particular fast-charge protocol.
    private ThermalSession session=new ThermalSession();
    private boolean voltageRaised;
    private long voltageLimitedSince=-1;
    private StableVoltageControl stable;

    private final Signal battery=new Signal(30,10),shell=new Signal(30,10),voltage=new Signal(5,20);
    private VoltageLimits voltageLimits;
    private long observedAt=-1,lastStepAt=-1,roomSince=-1;
    private long startupIntervalMs=POLL_MS;
    private int lastDemand,lastOutput;
    private long voteSeenAt=-1;
    private int appliedOutput;
    private boolean appliedVoltageTrim;
    private boolean limitedRise,startupRamp,halfStartupRise;
    private enum Startup { OFF, WAITING, RISING }
    private Startup startup=Startup.OFF;
    private long belowSince=-1;
    // Negative when armed. An expired deadline stays latched until a below-limit sample.
    private long clampUntil=-1;
    private int clampMa;

    enum Stage {
        // mV below the adapter limit: startup pair, target, rapid. Raised primary shares the high-SOC control offsets.
        PRIMARY (150,100, 40,25),
        HIGH_SOC(120, 80, 30,15);

        final int halfRiseOffset,rampEndOffset,targetOffset,rapidOffset;

        Stage(int halfRise,int rampEnd,int target,int rapid){
            halfRiseOffset=halfRise;
            rampEndOffset=rampEnd;
            targetOffset=target;
            rapidOffset=rapid;
        }

        static Stage fromPercentage(double percentage,int highSocPercent){
            return percentage>=highSocPercent?HIGH_SOC:PRIMARY;
        }
    }

    static final class VoltageLimits {
        final int halfRiseMv,rampEndMv,targetMv,rapidMv,limitMv,protectionMv;
        final int targetCeilingMv,baseTargetMv;
        final Stage stage;
        final boolean raised;

        VoltageLimits(int limitMv,Stage stage){
            this(limitMv,stage,false);
        }

        VoltageLimits(int limitMv,Stage stage,boolean raised){
            this(limitMv,stage,raised,Integer.MAX_VALUE);
        }

        VoltageLimits(int limitMv,Stage stage,boolean raised,int targetCeilingMv){
            this.stage=stage;
            this.raised=raised&&stage==Stage.PRIMARY;
            Stage profile=this.raised?Stage.HIGH_SOC:stage;
            halfRiseMv=limitMv-stage.halfRiseOffset;
            rampEndMv=limitMv-stage.rampEndOffset;
            this.targetCeilingMv=targetCeilingMv;
            baseTargetMv=limitMv-profile.targetOffset;
            targetMv=Math.min(baseTargetMv,targetCeilingMv);
            rapidMv=limitMv-profile.rapidOffset;
            this.limitMv=limitMv;
            protectionMv=limitMv-5;
        }

        VoltageLimits(VoltageLimits requested,int halfRiseMv,int rampEndMv,int targetMv,int rapidMv,int protectionMv){
            stage=requested.stage;
            limitMv=requested.limitMv;
            raised=false;
            this.halfRiseMv=halfRiseMv;
            this.rampEndMv=rampEndMv;
            targetCeilingMv=requested.targetCeilingMv;
            baseTargetMv=targetMv;
            this.targetMv=Math.min(targetMv,targetCeilingMv);
            this.rapidMv=rapidMv;
            this.protectionMv=protectionMv;
        }

        boolean atLimit(double cellMv){return Double.isFinite(cellMv)&&cellMv>=protectionMv;}
    }

    boolean stableMode(){return stable!=null;}

    void setStableMode(boolean enabled){
        if(stableMode()==enabled)return;
        stable=enabled?new StableVoltageControl():null;
        roomSince=voltageLimitedSince=-1;
        voltageRaised=false;
    }

    void reset(){
        resetVoltage();
        battery.clear();
        shell.clear();
        pendingThermal=null;
    }

    void resetVoltage(){
        forgetVote();
        if(stable!=null)stable.reset();
        voltageLimitedSince=-1;
        clampUntil=-1;
        clampMa=0;
        observedAt=lastStepAt=roomSince=-1;
        lastDemand=lastOutput=0;
        voltage.clear();
    }

    void forgetVote(){
        if(stable!=null)stable.interrupt();
        voteSeenAt=-1;
        appliedOutput=0;
        appliedVoltageTrim=false;
        endStartup();
    }

    private void endStartup(){
        // Do not count the cold-start ramp as recovery headroom after the handover.
        if(stable!=null&&startup!=Startup.OFF)roomSince=-1;
        startup=Startup.OFF;
        belowSince=-1;
        startupRamp=halfStartupRise=false;
    }

    private int startCurrent(Stage stage,boolean restarting){
        return restarting||limitedRise?MIN_CURRENT:stage==Stage.HIGH_SOC?HIGH_SOC_START_CURRENT:PRIMARY_START_CURRENT;
    }

    // Raw charge-positive gauge mA, independent of both current display switches.
    private static double confirmationCurrent(double rawMa,int cells){
        if(!Double.isFinite(rawMa)||rawMa<=0)return Double.NaN;
        return cells==2?rawMa:cells==1?rawMa/2:Double.NaN;
    }

    private boolean waitingForCurrent(long now,boolean owned,double ma){
        if(startup==Startup.OFF)return false;
        boolean first=startup==Startup.WAITING;
        int percent=first?75:85; // Both modes use the same current confirmation.

        if(owned&&appliedOutput>0&&ma*100>=appliedOutput*percent){
            belowSince=-1;
            return false;
        }
        if(startup==Startup.RISING){
            if(belowSince<0)belowSince=now;
            if(now-belowSince>=RISE_STALL_MS){
                endStartup();
                roomSince=-1;
                return false;
            }
        }
        return true;
    }

    void clearLimitedRise(){
        limitedRise=false;
    }

    VoltageLimits observe(long now,Integer batteryTemp,Integer shellTemp,Integer cell,VoltageLimits limits){
        return observe(now,batteryTemp,shellTemp,cell,limits,false);
    }

    VoltageLimits observe(long now,Integer batteryTemp,Integer shellTemp,Integer cell,VoltageLimits limits,boolean thirdParty){
        if(observedAt>=0&&(now<observedAt||now-observedAt>MAX_GAP_MS)){
            if(stable!=null)stable.interrupt();
            // Signal.observe discards stale trends. A gap must not bypass current confirmation.
            if(now<observedAt||startup==Startup.OFF&&clampUntil<0)reset();
            else roomSince=voltageLimitedSince=-1;
        }
        if(limits.stage==Stage.HIGH_SOC)voltageLimitedSince=-1;
        if(stable!=null)limits=stable.observe(voltageLimits,limits,cell!=null);
        else if(voltageRaised&&limits.stage==Stage.PRIMARY&&!limits.raised)limits=new VoltageLimits(limits.limitMv,limits.stage,true,limits.targetCeilingMv);
        // A different stage/adapter target must earn its own stable voltage headroom before rising.
        if(voltageLimits!=null&&voltageLimits.targetMv!=limits.targetMv)roomSince=-1;
        if(voltageLimits!=null&&voltageLimits.halfRiseMv!=limits.halfRiseMv)halfStartupRise=false;
        voltageLimits=limits;
        // Slow only cold-start increases. Keep sampling and protection decisions at their normal cadence.
        startupIntervalMs=thirdParty?2*POLL_MS:POLL_MS;
        observedAt=now;
        battery.observe(now,batteryTemp);
        shell.observe(now,shellTemp);
        voltage.observe(now,cell);
        if(cell==null)roomSince=voltageLimitedSince=-1;
        return limits;
    }

    VoltageLimits activeLimits(){return voltageLimits;}
    long clampDeadline(){return clampUntil;}

    void resetConnection(){
        reset();
        if(stable!=null)stable.resetConnection();
        voltageRaised=false;
        clearLimitedRise();
        session=new ThermalSession();
    }

    static boolean shouldPause(double hot,int target){return hot>=target+PAUSE_DELTA;}
    static boolean requiresMinimum(double hot,int target){return hot>=target+WARM_DELTA;}
    static boolean canResume(boolean valid,int hot,int target){return valid&&hot<=target+RESUME_DELTA;}

    void clearThermalSession(){
        session.limit=session.reference=session.fixed=0;
        session.firstFixed=session.resuming=session.derated=false;
        session.band=Band.OPEN;
        session.bandSince=-1;
        pendingThermal=null;
    }

    void resumeThermal(){
        // Renegotiation can outlast the cooling interval. Keep the first successful vote capped.
        session.firstFixed=session.resuming=true;
        session.fixed=HOT_CURRENT;
        session.triggered=session.warm=true;
        session.pendingProbe=false;
    }

    int handshakeCeiling(int maximum,int hot,int target){
        int cap=session.limit>0?Math.min(maximum,session.limit):maximum;
        int fixed=session.fixedLimit((double)hot-target);
        return fixed>0?Math.min(cap,fixed):cap;
    }

    private enum Band {
        OPEN(0,0), HOLD(0,0), FIXED(0,0),
        PROBE(-200,6_000), HIGH(-100,6_000), MEDIUM(-100,8_000),
        FORECAST(-100,12_000), TRIM(-100,8_000), RAISE(100,12_000);

        final int step,interval;
        Band(int step,int interval){this.step=step;this.interval=interval;}
    }

    private static int thermalFloor(double raw,double forecast,int maximum){
        int floor=raw<10?3500:forecast>=15?2500:3000;
        return Math.min(maximum,floor);
    }

    private static final class ThermalSession {
        boolean triggered,probing,pendingProbe,warm,firstFixed,resuming,derated;
        // Protocol mA before the voltage clamp. Zero means no active thermal ceiling.
        int limit,reference,fixed,trims,raises,trimBudget=-1;
        double baseline=Double.NaN;
        long sampleAt=-1,bandSince=-1,lastStep=-1,advancedStart=-1,lastReduction=-1;
        Band band=Band.OPEN;

        void observeCurrent(long now,double forecast,double ma){
            boolean valid=ma>0&&Double.isFinite(ma);
            if(!triggered){
                if(sampleAt<0||now<sampleAt||now-sampleAt>MAX_GAP_MS)baseline=Double.NaN;
                if(pendingProbe||forecast>=PROBE_DELTA_TENTHS){triggered=probing=true;pendingProbe=false;}
                else if(valid){baseline=ma;sampleAt=now;}
            }
            if(probing&&valid){
                if(Double.isNaN(baseline))baseline=ma;
                else if(ma<=baseline*0.90)probing=false;
            }
        }

        int fixedLimit(double raw){
            if(resuming||raw>=HOT_DELTA)return HOT_CURRENT;
            if(raw>=WARM_DELTA||fixed!=0&&raw>RELEASE_DELTA)return WARM_CURRENT;
            return 0;
        }

        Band select(double raw,double forecast,int maximum,int operating){
            if(!firstFixed&&raw<=RELEASE_DELTA)resuming=false;
            fixed=fixedLimit(raw);
            if(fixed!=0)return Band.FIXED;
            if(trimBudget<0&&forecast>=-5&&forecast<5)trimBudget=(operating+500)/1000;
            if(probing)return Band.PROBE;
            if(forecast>=15)return Band.HIGH;
            if(forecast>=10)return Band.MEDIUM;
            if(forecast>=5)return Band.FORECAST;
            if(warm&&forecast<0){
                int raiseBudget=(int)Math.round(maximum*1.2/1000);
                return raises<raiseBudget?Band.RAISE:Band.HOLD;
            }
            if(forecast>=-5&&trims<trimBudget)return Band.TRIM;
            return triggered?Band.HOLD:Band.OPEN;
        }

        ThermalPlan update(long now,double raw,double forecast,double ma,boolean startup,int maximum,int effective){
            return update(now,raw,forecast,ma,startup,maximum,effective,false);
        }

        ThermalPlan update(long now,double raw,double forecast,double ma,boolean startup,int maximum,int effective,
                           boolean deferProbe){
            Band next;
            boolean wasProbing=probing;
            int operating=Math.min(maximum,Math.max(HIGH_SOC_START_CURRENT,effective));
            if(forecast>=3)warm=true;
            if(startup){
                if(!triggered){
                    // Remember even a brief crossing. Startup readings are not a useful baseline.
                    if(forecast>=PROBE_DELTA_TENTHS)pendingProbe=true;
                    sampleAt=-1;
                }
                next=forecast>=0?Band.HOLD:Band.OPEN;
            }else{
                if(deferProbe){
                    // A low ramp sample must not become the 10% reference or latch a probe.
                    baseline=Double.NaN;
                    sampleAt=-1;
                }else observeCurrent(now,forecast,ma);
                next=select(raw,forecast,maximum,operating);
            }
            // Switching between reduction rates must not keep postponing the next step.
            boolean continuingTrim=band.step<0&&next.step<0&&wasProbing==probing;
            if(bandSince<0||now<bandSince||band!=next&&!continuingTrim)bandSince=now;
            band=next;
            int point=roundDown(operating);
            if(next==Band.OPEN){
                reference=startup||deferProbe?0:Math.min(maximum,Math.max(reference,point));
                return ThermalPlan.OPEN;
            }
            if(next==Band.FIXED)return new ThermalPlan(Math.min(maximum,fixed),next,now);
            int floor=thermalFloor(raw,forecast,maximum);
            // The floor bounds only thermal derating. Voltage and driver votes can remain lower.
            int base=Math.min(maximum,limit>0?limit:Math.max(reference,point));
            if(deferProbe&&!derated)base=Math.max(floor,base);
            if(derated&&base<floor)return new ThermalPlan(floor,Band.HOLD,now);
            if(now-Math.max(bandSince,lastStep)>=next.interval){
                if(next.step<0&&base>floor)
                    return new ThermalPlan(Math.max(floor,base+next.step),next,now);
                if(next==Band.RAISE&&(!deferProbe||derated)&&base+next.step<=maximum)
                    return new ThermalPlan(base+next.step,next,now);
            }
            // Before the first actual trim, a neutral band must not pin the startup current.
            if(deferProbe&&!derated&&forecast<5)return ThermalPlan.OPEN;
            return new ThermalPlan(base,Band.HOLD,now);
        }
    }

    private static final class ThermalPlan {
        static final ThermalPlan OPEN=new ThermalPlan(0,Band.OPEN,0);
        final int limit;
        final Band band;
        final long at;
        ThermalPlan(int limit,Band band,long at){this.limit=limit;this.band=band;this.at=at;}
    }

    enum Adjustment { NONE, THERMAL_DROP, THERMAL_RISE, VOLTAGE_DROP, VOLTAGE_CLAMP }

    // Commit the thermal decision once after a successful protocol application,
    // even if a lower voltage request masked this step at the driver.
    Adjustment applied(Decision plan,long appliedAt){
        // The first verified write starts the window. Rewrites during a dropout
        // cannot extend it without a matching vote on a later poll.
        if(voteSeenAt<0)voteSeenAt=appliedAt;
        if(plan.clamped){
            if(clampUntil<0)clampUntil=appliedAt+VOLTAGE_CLAMP_MS;
            clampMa=plan.output;
        }
        if(startup!=Startup.OFF&&!plan.initial&&plan.output>appliedOutput){
            // Each successfully applied increase starts a new confirmation window.
            startup=Startup.RISING;
            belowSince=appliedAt;
        }
        // Both profiles use the applied decision rather than exact target error or unchanged current.
        boolean voltageControlled=plan.voltageLimited()&&voltage.known();
        if(stable!=null){
            VoltageLimits updated=stable.applied(voltageLimits,appliedAt,voltage.raw,voltageControlled&&!plan.initial,plan.clamped);
            if(updated.targetMv!=voltageLimits.targetMv)roomSince=-1;
            voltageLimits=updated;
        }
        boolean reduced=plan.output<appliedOutput&&plan.output==plan.thermalLimit()&&
           (plan.thermal.band.step<0||plan.thermal.band==Band.FIXED);
        if(reduced)session.lastReduction=appliedAt;
        Adjustment adjustment=Adjustment.NONE;
        if(reduced)adjustment=Adjustment.THERMAL_DROP;
        else if(plan.voltageCut&&plan.output<appliedOutput)
            adjustment=plan.clamped?Adjustment.VOLTAGE_CLAMP:Adjustment.VOLTAGE_DROP;
        // An increased ceiling only raises the request if the old ceiling was binding.
        else if(!plan.initial&&!plan.clamped&&session.limit>0&&appliedOutput==session.limit&&
                plan.output>appliedOutput&&plan.thermalLimit()>session.limit&&
                (plan.thermal.band==Band.RAISE||session.derated))
            adjustment=Adjustment.THERMAL_RISE;
        appliedOutput=plan.output;
        appliedVoltageTrim=plan.voltageAction==VoltageAction.TRIMMED;
        // Only count successful voltage-controlled intervals. The raised profile lasts until unplug.
        if(voltageLimits.raised)voltageRaised=true;
        if(stable!=null||voltageLimits.stage!=Stage.PRIMARY||voltageRaised||!voltageControlled)voltageLimitedSince=-1;
        else if(voltageLimitedSince<0)voltageLimitedSince=appliedAt;
        commitThermal(plan.thermal);
        return adjustment;
    }

    // Advanced control supplies its own voltage request and commits only after module.apply.
    private ThermalPlan pendingThermal;
    int temperatureCeiling(long now,int batt,int skin,int target,double ma,int maximum,int effective){
        battery.observe(now,batt);
        shell.observe(now,skin);
        if(session.advancedStart<0||now<session.advancedStart)session.advancedStart=now;
        boolean deferProbe=!session.triggered&&!session.pendingProbe&&now-session.advancedStart<ADVANCED_PROBE_DELAY_MS;
        pendingThermal=session.update(now,Math.max(batt,skin)-target,
            Math.max(battery.forecast(),shell.forecast())-target,ma,false,maximum,effective,deferProbe);
        return pendingThermal.limit>0?Math.min(maximum,pendingThermal.limit):maximum;
    }

    void temperatureApplied(){
        if(pendingThermal!=null)commitThermal(pendingThermal);
        pendingThermal=null;
    }

    // Only a successfully applied, thermally limited downward step starts the cooldown.
    void temperatureApplied(boolean reduced,long now){
        if(reduced&&pendingThermal!=null&&(pendingThermal.band.step<0||pendingThermal.band==Band.FIXED))
            session.lastReduction=now;
        temperatureApplied();
    }

    boolean allowsTimerReset(long now){
        return session.lastReduction<0||now-session.lastReduction>=THERMAL_RESET_HOLD_MS;
    }

    private void commitThermal(ThermalPlan thermal){
        session.limit=thermal.limit;
        if(thermal.band==Band.OPEN)session.derated=false;
        if(thermal.band==Band.FIXED||thermal.band.step<0)session.derated=true;
        if(thermal.band==Band.FIXED)session.firstFixed=false;
        if(thermal.band.interval==0)return;
        session.lastStep=thermal.at;
        if(thermal.band==Band.TRIM)session.trims++;
        if(thermal.band==Band.RAISE)session.raises++;
    }

    static final class VoltageBand {
        // A one-second poll carries two quanta in the 100 mA/s bands; no faster wakeups.
        static final VoltageBand FAST_RISE=new VoltageBand(2*VOLTAGE_CURRENT_STEP,1), RISE=new VoltageBand(VOLTAGE_CURRENT_STEP,1),
            FINE_RISE=new VoltageBand(VOLTAGE_CURRENT_STEP,3), HOLD=new VoltageBand(0,3),
            FINE_TRIM=new VoltageBand(-VOLTAGE_CURRENT_STEP,3), TRIM=new VoltageBand(-2*VOLTAGE_CURRENT_STEP,1),
            RAPID=new VoltageBand(-400,1);

        final int step;
        final long interval;

        VoltageBand(int step,int polls){
            this.step=step;
            this.interval=polls*POLL_MS;
        }
    }

    private VoltageBand voltageBand(){
        if(!voltage.known())return VoltageBand.HOLD;
        if(stable!=null)return StableVoltageControl.band(voltageLimits,voltage.raw,voltage.forecast());
        // Measured voltage triggers rapid reduction. Use the forecast for normal feedback.
        if(voltage.raw>=voltageLimits.rapidMv)return VoltageBand.RAPID;
        int targetMv=voltageLimits.targetMv;
        double predicted=voltage.forecast();
        if(predicted>=targetMv+10)return VoltageBand.TRIM;
        if(predicted>=targetMv+4)return VoltageBand.FINE_TRIM;
        if(predicted>=targetMv-4)return VoltageBand.HOLD;
        if(predicted>=targetMv-15)return VoltageBand.FINE_RISE;
        return predicted>=voltageLimits.rampEndMv?VoltageBand.RISE:VoltageBand.FAST_RISE;
    }

    boolean voltageNeedsReduction(){return voltageBand().step<0;}

    private enum VoltageAction { NONE, HOLD, TRIMMED }

    static final class Decision {
        final int demand,output;
        final String status;
        final boolean voltageHandoff;

        private final ThermalPlan thermal;
        int thermalLimit(){return thermal.limit;}
        private final boolean initial,clamped,voltageCut;
        private final VoltageAction voltageAction;
        private boolean voltageLimited(){return voltageAction!=VoltageAction.NONE;}
        Decision(int demand,int output,String status,boolean voltageHandoff,ThermalPlan thermal,boolean initial,VoltageAction voltageAction,boolean clamped,boolean voltageCut){
            this.clamped=clamped;
            this.voltageCut=voltageCut;
            this.voltageAction=voltageAction;
            this.thermal=thermal;
            this.initial=initial;
            this.demand=demand;
            this.output=output;
            this.status=status;
            this.voltageHandoff=voltageHandoff;
        }
    }

    /** Computes the current from the selected ceiling and the temperature/voltage feedback. */
    Decision decide(long now,int target,int maximum,int effective,boolean owned,boolean restarting,Stage stage,double batteryMa){
        return decide(now,target,maximum,effective,owned,restarting,stage,batteryMa,true);
    }

    Decision decide(long now,int target,int maximum,int effective,boolean owned,boolean restarting,Stage stage,double batteryMa,boolean temperatureControl){
        return decide(now,target,maximum,effective,owned,restarting,stage,batteryMa,temperatureControl,
            Handoff.at(Math.max(battery.raw,shell.raw)),2);
    }

    Decision decide(long now,int target,int maximum,int effective,boolean owned,boolean restarting,Stage stage,double batteryMa,
                    boolean temperatureControl,Handoff handoff,int cells){
        if(stable!=null&&(!owned||restarting))stable.interrupt();
        if(owned)voteSeenAt=now;
        boolean interrupted=!owned&&!restarting&&appliedOutput>0&&effective>=MIN_CURRENT;
        if(interrupted)effective=Math.min(effective,appliedOutput);
        boolean continuing=owned||interrupted&&voteSeenAt>=0&&now>=voteSeenAt&&now-voteSeenAt<=MAX_GAP_MS;
        if(stable!=null&&!continuing&&!restarting&&!limitedRise&&clampUntil<0)voltageLimits=stable.prepareFirst(voltageLimits);
        double measured=Math.max(battery.raw,shell.raw);
        double forecast=Math.max(battery.forecast(),shell.forecast());
        if(temperatureControl&&(!battery.known()||!shell.known()))roomSince=-1;
        VoltageBand feedback=voltageBand();
        boolean atLimit=voltageLimits.atLimit(voltage.raw);
        if(clampUntil>=0&&now>=clampUntil&&voltage.known()&&!atLimit)clampUntil=-1;
        boolean clamping=now<clampUntil||clampUntil<0&&atLimit;
        double measuredMa=confirmationCurrent(batteryMa,cells);
        if(clamping){
            endStartup();
            roomSince=-1;
            ThermalPlan thermal=temperatureControl?
                session.update(now,measured-target,forecast-target,batteryMa,false,maximum,effective):ThermalPlan.OPEN;
            // Sample once per crossing. Never raise a lower live, configured or thermal limit.
            int cap=clampUntil<0?(int)(measuredMa*4/5):clampMa;
            int crossingCap=clampUntil<0&&cap<Math.min(maximum,effective)?cap:0;
            cap=Math.min(cap,Math.min(maximum,effective));
            if(stable!=null&&(!continuing||restarting))
                cap=Math.min(cap,startCurrent(stage,restarting));
            if(appliedOutput>0)cap=Math.min(cap,appliedOutput);
            if(thermal.limit>0)cap=Math.min(cap,thermal.limit);
            if(cap<MIN_CURRENT){
                String reason=!Double.isFinite(measuredMa)||effective<=0?"电压保护电流读数无效":"电压保护限流低于 1 A";
                return new Decision(0,0,reason,true,thermal,false,VoltageAction.NONE,false,false);
            }
            if(cap!=lastOutput)lastStepAt=now;
            lastDemand=lastOutput=cap;
            return new Decision(cap,cap,"电压保护限流",false,thermal,false,VoltageAction.NONE,true,cap==crossingCap);
        }
        // A low startup sample cannot be the baseline for a 10% drop. Keep
        // observing both temperatures, but postpone the probe and its timers.
        if(restarting||!continuing){
            endStartup();
            startupRamp=true;
        }else if(startup!=Startup.OFF&&voltage.known()&&feedback!=VoltageBand.FAST_RISE)endStartup();
        boolean waiting=waitingForCurrent(now,owned,measuredMa);
        if(temperatureControl&&(session.triggered||session.fixed!=0||requiresMinimum(measured,target)||
                forecast>=target&&continuing&&lastOutput>=thermalFloor(measured-target,forecast-target,maximum)))startupRamp=false;
        int thermalBase=effective;
        if(startupRamp&&(!continuing||restarting))
            thermalBase=startCurrent(stage,restarting);
        ThermalPlan thermal=temperatureControl?session.update(now,measured-target,forecast-target,batteryMa,startupRamp,maximum,thermalBase):ThermalPlan.OPEN;
        boolean initial=restarting||!continuing&&!(thermal.band==Band.FIXED&&session.firstFixed);
        if(initial)startup=Startup.WAITING;
        if(!owned||restarting)voltageLimitedSince=-1;
        boolean cool=startupRamp||!temperatureControl||forecast<target-15;
        Decision plan=regulate(now,maximum,effective,continuing,interrupted,restarting,stage,thermal,cool,feedback,handoff,initial,waiting);
        // Check which limit actually won before switching. Reuse this sample's thermal decision
        // and commit just one current step, even on the boundary poll.
        if(stable==null&&stage==Stage.PRIMARY&&plan.voltageLimited()&&voltageLimitedSince>=0&&now-voltageLimitedSince>=VOLTAGE_CONTROL_MS){
            voltageLimits=new VoltageLimits(voltageLimits.limitMv,stage,true,voltageLimits.targetCeilingMv);
            roomSince=-1;
            feedback=voltageBand();
            plan=regulate(now,maximum,effective,continuing,interrupted,restarting,stage,thermal,cool,feedback,handoff,initial,waiting);
        }
        if(plan.output>=maximum)limitedRise=false;
        if(voltage.known()&&feedback!=VoltageBand.FAST_RISE||plan.output>=maximum||
                !initial&&!waiting&&!startupRamp&&plan.thermalLimit()>0&&plan.output>=plan.thermalLimit())endStartup();
        if(initial||plan.output!=lastOutput)lastStepAt=now;
        lastDemand=plan.demand;
        lastOutput=plan.output;
        return plan;
    }

    private Decision regulate(long now,int maximum,int effective,boolean continuing,boolean interrupted,boolean restarting,
                              Stage stage,ThermalPlan thermal,boolean cool,VoltageBand feedback,Handoff policy,
                              boolean initialVote,boolean waiting){
        // After a confirmed handover, a falling voltage must not restart the cold-start ramp.
        if(stable!=null&&startup==Startup.OFF&&feedback==VoltageBand.FAST_RISE)
            feedback=cool&&thermal.band==Band.OPEN?VoltageBand.RISE:VoltageBand.FINE_RISE;
        boolean coolRoom=thermal.band==Band.OPEN&&cool&&feedback==VoltageBand.FAST_RISE;
        if(feedback==VoltageBand.FAST_RISE&&!coolRoom)feedback=VoltageBand.FINE_RISE;
        int cell=feedback.step;
        Band band=thermal.band;
        boolean highSoc=stage==Stage.HIGH_SOC;
        boolean fixed=band==Band.FIXED;
        boolean free=band==Band.OPEN;
        boolean thermalResume=fixed&&session.firstFixed;
        boolean holding=initialVote||waiting;
        if(restarting)limitedRise=true;
        boolean slowStartup=highSoc||limitedRise;
        if(startup!=Startup.OFF&&voltage.raw>=voltageLimits.halfRiseMv)halfStartupRise=true;
        int startupStep=slowStartup?HIGH_SOC_RISE:COLD_START_RISE;
        if(halfStartupRise)startupStep/=2;
        int reference=Math.max(continuing&&effective>=HIGH_SOC_START_CURRENT&&effective<MIN_CURRENT?HIGH_SOC_START_CURRENT:MIN_CURRENT,voltageRoundDown(Math.min(effective,maximum)));
        if(initialVote){
            int initial=Math.min(maximum,startCurrent(stage,restarting));
            reference=cell<=0||!free?Math.min(reference,initial):initial;
        }else if(holding){
            reference=Math.min(maximum,appliedOutput>0?appliedOutput:reference);
        }
        int demand=!restarting&&continuing&&lastDemand>0?Math.min(maximum,lastDemand):reference;
        boolean coldStarting=startup!=Startup.OFF&&coolRoom;
        if(cell<=0)roomSince=-1;
        else if(restarting||roomSince<0)roomSince=now;
        boolean due=restarting||lastStepAt<0||now-lastStepAt>=feedback.interval;
        boolean canRise=!holding&&cell>0&&due&&now-roomSince>=3*POLL_MS;
        boolean coldStepDue=!holding&&now-lastStepAt>=startupIntervalMs;

        int voltageRequest=demand;
        if(holding&&cell>=0){
            demand=reference;
        }else if(coldStarting&&!holding){
            demand=coldStepDue?Math.min(maximum,reference+startupStep):Math.min(maximum,Math.max(demand,reference));
        }else if(cell<0){
            // A low adapter or protection vote can keep actual protocol current below our request.
            // Reduce from the lower operating point, so the first reduction reaches the driver.
            demand=Math.min(demand,reference);
            // Retain the voltage request before the usual 1 A floor; never raise our lower start vote on a cut.
            voltageRequest=due?demand+cell:demand;
            demand=Math.max(Math.min(MIN_CURRENT,reference),voltageRequest);
        }else if(cell==0)demand=Math.min(demand,reference);
        else if(canRise)demand=Math.min(maximum,Math.max(demand,reference+cell));

        int output=demand;
        if(output>reference){
            if(coldStarting)output=coldStepDue?Math.min(output,reference+startupStep):reference;
            else output=canRise?Math.min(output,reference+cell):reference;
        }
        // A thermal setpoint change can take effect immediately if the previous
        // setpoint was reached. Below it, voltage recovery still uses its own cadence.
        boolean voltageLimited=cell<0||free&&cell==0;
        if(!free){
            if(cell>0&&!holding){
                if(startup!=Startup.OFF){
                    if(coldStepDue)output=Math.min(maximum,reference+startupStep);
                    else output=reference;
                }else if(thermalResume||session.limit>0&&reference>=session.limit){
                    if(stable==null||thermal.limit<=reference)output=thermal.limit;
                }
            }
            voltageLimited=cell<=0&&(output<thermal.limit||voltageRequest<MIN_CURRENT);
            demand=output=Math.min(output,thermal.limit);
        }
        if(interrupted){
            // A missing effective vote is never permission to raise the current.
            demand=output=Math.min(output,voltageRoundDown(effective));
        }
        String status;
        if(voltageLimited)status="电压限流";
        else if(!free&&output==thermal.limit&&band!=Band.RAISE)status="温控限流";
        else if(holding)status="等待电流达标";
        else if(output<maximum)status="逐步回升";
        else status="快充接管";
        // HOLD and a pending trim can still carry the low current of a rise.
        // Only a due reduction, or its unchanged result on cooling, counts for handoff.
        VoltageAction action=voltageLimited?VoltageAction.HOLD:VoltageAction.NONE;
        boolean reducing=cell<0&&due;
        if(voltageLimited&&voltage.known()&&continuing&&!holding&&
                (reducing||appliedVoltageTrim&&output==appliedOutput))action=VoltageAction.TRIMMED;
        boolean handoff=highSoc&&action==VoltageAction.TRIMMED&&policy.byVoltage(reducing?voltageRequest:output);
        if(handoff)status="电压限流 "+policy.currentLabel;
        boolean voltageCut=reducing&&voltageLimited&&!initialVote&&voltage.known()&&output<reference;
        return new Decision(demand,output,status,handoff,thermal,initialVote,action,false,voltageCut);
    }

    private static int voltageRoundDown(int current){return current/VOLTAGE_CURRENT_STEP*VOLTAGE_CURRENT_STEP;}
    private static int roundDown(int current){return current/FINE_CURRENT_STEP*FINE_CURRENT_STEP;}

    /** Time-based low pass and positive trend. Raw readings always take precedence when hotter/higher. */
    private static final class Signal {
        private final int lookaheadSeconds,maxLead;
        private long at=-1;
        private double raw,filtered,slope;

        Signal(int lookaheadSeconds,int maxLead){this.lookaheadSeconds=lookaheadSeconds;this.maxLead=maxLead;clear();}
        void clear(){at=-1;raw=Double.NEGATIVE_INFINITY;slope=0;}
        boolean known(){return at>=0;}

        void observe(long now,Integer value){
            if(value==null){clear();return;}
            raw=value;
            if(at<0||now<at||now-at>MAX_GAP_MS){
                at=now;filtered=raw;slope=0;
                return;
            }
            if(now-at<700)return; // Extra power events still update the immediate protection input.
            double seconds=(now-at)/1000.0;
            double movement=(raw-filtered)*(-Math.expm1(-seconds/3.0));
            slope+=(movement/seconds-slope)*(-Math.expm1(-seconds/4.5));
            filtered+=movement;
            at=now;
        }

        double forecast(){
            if(!known())return Double.NEGATIVE_INFINITY;
            double lead=Math.min(maxLead,Math.max(0,slope)*lookaheadSeconds);
            return Math.max(raw,filtered)+lead;
        }
    }
}
