package cn.astriafr.acobattery.daemon;

/** Current regulation in protocol mA. Temperature is in tenths of a degree, voltage in cell mV. */
final class ChargingCurrentControl {
    static final int MIN_CURRENT=1000, MAX_CURRENT=15000, FINE_CURRENT_STEP=100;
    static final int INITIAL_SOC_MAX=95;

    enum Handoff {
        NORMAL(96,"≤ 2.0 A"), WARM(99,"< 1.0 A");

        final int percent;
        final String currentLabel;
        Handoff(int percent,String currentLabel){this.percent=percent;this.currentLabel=currentLabel;}

        static Handoff at(double measured){return measured>=350?WARM:NORMAL;}

        boolean bySoc(boolean connected,double percentage,boolean accelerated){
            return connected&&percentage<=100&&(accelerated?percentage>=percent:percentage>INITIAL_SOC_MAX);
        }

        boolean byVoltage(int requested){return this==WARM?requested<1000:requested<=2000;}
    }
    static final long POLL_MS=1000;
    private static final long MAX_GAP_MS=3*POLL_MS, COLD_START_HOLD_MS=5000;
    private static final long VOLTAGE_CONTROL_MS=30_000;
    private static final int PRIMARY_START_CURRENT=2000, COLD_START_RISE=400, HIGH_SOC_RISE=200;
    private static final int HOT_CURRENT=2000, COOLING_CURRENT=3000;
    private static final int MAX_STEPS=10;

    // These belong to a physical charge, not to a particular fast-charge protocol.
    private ThermalSession session=new ThermalSession();
    private boolean voltageRaised;
    private long voltageLimitedSince=-1;

    private final Signal battery=new Signal(30,10),shell=new Signal(30,10),voltage=new Signal(5,20);
    private VoltageLimits voltageLimits;
    private long observedAt=-1,lastStepAt=-1,roomSince=-1,holdUntil=-1;
    private int lastDemand,lastOutput;
    private boolean coldStarting,limitedRise,startupRamp,halfStartupRise;

    enum Stage {
        // mV below the adapter limit: startup pair, normal trio, raised trio.
        PRIMARY (150,100, 50,35,20, 40,25,15),
        HIGH_SOC(120, 80, 40,25,15, 30,15,10);

        final int halfRiseOffset,rampEndOffset,targetOffset,rapidOffset,strongOffset;
        final int raisedTargetOffset,raisedRapidOffset,raisedStrongOffset;

        Stage(int halfRise,int rampEnd,int target,int rapid,int strong,int raisedTarget,int raisedRapid,int raisedStrong){
            halfRiseOffset=halfRise;
            rampEndOffset=rampEnd;
            targetOffset=target;
            rapidOffset=rapid;
            strongOffset=strong;
            raisedTargetOffset=raisedTarget;
            raisedRapidOffset=raisedRapid;
            raisedStrongOffset=raisedStrong;
        }

        static Stage fromPercentage(double percentage,int highSocPercent){
            return percentage>=highSocPercent?HIGH_SOC:PRIMARY;
        }
    }

    static final class VoltageLimits {
        final int halfRiseMv,rampEndMv,targetMv,rapidMv,strongMv,pauseMv;
        final Stage stage;
        final boolean raised;

        VoltageLimits(int limitMv,Stage stage){
            this(limitMv,stage,false);
        }

        VoltageLimits(int limitMv,Stage stage,boolean raised){
            this.stage=stage;
            this.raised=raised;
            halfRiseMv=limitMv-stage.halfRiseOffset;
            rampEndMv=limitMv-stage.rampEndOffset;
            targetMv=limitMv-(raised?stage.raisedTargetOffset:stage.targetOffset);
            rapidMv=limitMv-(raised?stage.raisedRapidOffset:stage.rapidOffset);
            strongMv=limitMv-(raised?stage.raisedStrongOffset:stage.strongOffset);
            pauseMv=limitMv;
        }

        boolean shouldPause(Integer cellMv){return cellMv!=null&&cellMv>=pauseMv;}
    }

    void reset(){
        voltageLimitedSince=-1;
        observedAt=lastStepAt=roomSince=holdUntil=-1;
        lastDemand=lastOutput=0;
        coldStarting=startupRamp=halfStartupRise=false;
        battery.clear();
        shell.clear();
        voltage.clear();
    }

    void clearLimitedRise(){
        limitedRise=false;
    }

    VoltageLimits observe(long now,Integer batteryTemp,Integer shellTemp,Integer cell,VoltageLimits limits){
        if(observedAt>=0&&(now<observedAt||now-observedAt>MAX_GAP_MS)){
            // Signal.observe discards stale trends. A delayed poll cannot shorten a live hold.
            if(now<observedAt||now>=holdUntil)reset();
            else roomSince=-1;
        }
        if(voltageRaised&&!limits.raised)limits=new VoltageLimits(limits.pauseMv,limits.stage,true);
        // A different stage/adapter target must earn its own stable voltage headroom before rising.
        if(voltageLimits!=null&&voltageLimits.targetMv!=limits.targetMv)roomSince=-1;
        if(voltageLimits!=null&&voltageLimits.halfRiseMv!=limits.halfRiseMv)halfStartupRise=false;
        voltageLimits=limits;
        observedAt=now;
        battery.observe(now,batteryTemp);
        shell.observe(now,shellTemp);
        voltage.observe(now,cell);
        if(cell==null)roomSince=voltageLimitedSince=-1;
        return limits;
    }

    VoltageLimits activeLimits(){return voltageLimits;}

    void resetConnection(){
        reset();
        voltageRaised=false;
        clearLimitedRise();
        session=new ThermalSession();
    }

    static boolean shouldPause(double hot,int target){return hot>=target+30;}
    static boolean requiresMinimum(double hot,int target){return hot>=target+25;}
    static boolean canResume(boolean valid,int hot,int target){return valid&&!requiresMinimum(hot,target);}

    void clearThermalSession(){
        // Toggling extra temperature control must not grant another set of per-charge steps.
        ThermalSession previous=session;
        session=new ThermalSession();
        session.trims=previous.trims;
        session.raises=previous.raises;
        session.triggered=previous.triggered;
        session.pendingProbe=previous.pendingProbe;
        session.probing=previous.probing;
        if(previous.probing)session.baseline=previous.baseline;
        session.warm=previous.warm;
    }

    void resumeThermal(){
        // The first resumed request must still be 2 A if the charger took time to renegotiate.
        session.firstFixed=true;
        session.fixed=HOT_CURRENT;
        session.triggered=session.warm=true;
    }

    private enum Band {
        OPEN(0,0), HOLD(0,0), FIXED(0,0),
        HOT(-100,8_000), PROBE(-200,6_000),
        FORECAST(-100,12_000), TRIM(-100,8_000), RAISE(100,8_000);

        final int step,interval;
        Band(int step,int interval){this.step=step;this.interval=interval;}

        int floor(int maximum){return this==HOT||maximum<=4000?3000:4000;}
    }

    private static final class ThermalSession {
        boolean triggered,probing,pendingProbe,warm,firstFixed;
        int fixed,trims,raises;
        double baseline=Double.NaN;
        long sampleAt=-1,bandSince=-1,lastStep=-1;
        Band band=Band.OPEN;

        Band select(long now,double raw,double forecast,double ma){
            // Until the crossing keep only a recent charge-current sample; freeze it at the crossing.
            boolean valid=ma>0&&Double.isFinite(ma);
            if(!triggered){
                if(sampleAt<0||now<sampleAt||now-sampleAt>MAX_GAP_MS)baseline=Double.NaN;
                if(pendingProbe||forecast>=-10){triggered=probing=true;pendingProbe=false;}
                else if(valid){baseline=ma;sampleAt=now;}
            }
            if(probing&&valid){
                if(Double.isNaN(baseline))baseline=ma;
                else if(ma<=baseline*0.90)probing=false;
            }
            // Fixed limits override the output, but only a measured drop can end a running probe.
            if(raw>=25)fixed=HOT_CURRENT;
            else if(fixed==HOT_CURRENT&&!firstFixed&&raw<=15)fixed=COOLING_CURRENT;
            else if(fixed==COOLING_CURRENT&&!probing&&forecast<0&&raises<MAX_STEPS)fixed=0;
            if(fixed!=0)return Band.FIXED;
            if(raw>=15)return Band.HOT;
            if(probing)return Band.PROBE;
            if(forecast>=10)return Band.FORECAST;
            if(forecast>=0&&trims<MAX_STEPS)return Band.TRIM;
            if(raises<MAX_STEPS&&warm&&forecast<0)return Band.RAISE;
            return triggered?Band.HOLD:Band.OPEN;
        }

        Band update(long now,double raw,double forecast,double ma,boolean startup){
            Band next;
            if(forecast>=5)warm=true;
            if(startup){
                if(!triggered){
                    // Remember even a brief crossing. The startup hold is not a useful baseline.
                    if(forecast>=-10)pendingProbe=true;
                    sampleAt=-1;
                }
                // Even during startup, retain real temperature reductions and
                // stop increasing when the forecast reaches the first trim band.
                next=raw>=15?Band.HOT:forecast>=0?Band.HOLD:Band.OPEN;
            }else next=select(now,raw,forecast,ma);
            if(band!=next||bandSince<0||now<bandSince){band=next;bandSince=now;}
            if(band.interval>0&&now-Math.max(bandSince,lastStep)<band.interval)return Band.HOLD;
            return band;
        }
    }

    // Budgets are charged only after the corresponding protocol write succeeded.
    void applied(Decision plan,long appliedAt){
        // Only count successful voltage-controlled intervals. The raised profile lasts until unplug.
        if(voltageLimits.raised)voltageRaised=true;
        if(voltageRaised||!plan.voltageLimited||!voltage.known())voltageLimitedSince=-1;
        else if(voltageLimitedSince<0)voltageLimitedSince=appliedAt;
        if(plan.startHold)holdUntil=appliedAt+COLD_START_HOLD_MS;
        if(plan.appliedBand==Band.FIXED)session.firstFixed=false;
        if(plan.appliedBand==null||plan.appliedBand.interval==0)return;
        session.lastStep=appliedAt;
        if(plan.appliedBand==Band.TRIM)session.trims++;
        if(plan.appliedBand==Band.RAISE)session.raises++;
    }

    private enum VoltageBand {
        FAST_RISE(FINE_CURRENT_STEP,1,1000), RISE(FINE_CURRENT_STEP,2,400), FINE_RISE(FINE_CURRENT_STEP,6,FINE_CURRENT_STEP),
        HOLD(0,6,0), FINE_TRIM(-FINE_CURRENT_STEP,6,0), TRIM(-FINE_CURRENT_STEP,1,0),
        RAPID(-600,1,0), STRONG(-1200,1,0);

        final int step,fixedRecoveryLimit;
        final long interval;

        // Recovery between fixed thermal setpoints has its own voltage-dependent ceiling.
        VoltageBand(int step,int polls,int fixedRecoveryLimit){
            this.step=step;
            this.interval=polls*POLL_MS;
            this.fixedRecoveryLimit=fixedRecoveryLimit;
        }
    }

    private VoltageBand voltageBand(){
        if(!voltage.known())return VoltageBand.HOLD;
        // Measured voltage triggers both rapid reductions. Use the forecast for normal feedback.
        if(voltage.raw>=voltageLimits.strongMv)return VoltageBand.STRONG;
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

    static final class Decision {
        final int demand,output;
        final String status;
        final boolean voltageHandoff;

        private final Band appliedBand;
        private final boolean startHold,voltageLimited;
        Decision(int demand,int output,String status,boolean voltageHandoff,Band appliedBand,boolean startHold,boolean voltageLimited){
            this.voltageLimited=voltageLimited;
            this.appliedBand=appliedBand;
            this.startHold=startHold;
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
        double measured=Math.max(battery.raw,shell.raw);
        double forecast=Math.max(battery.forecast(),shell.forecast());
        if(temperatureControl&&(!battery.known()||!shell.known()))roomSince=-1;
        VoltageBand feedback=voltageBand();
        // A low startup sample cannot be the baseline for a 10% drop. Keep
        // observing both temperatures, but postpone the probe and its timers.
        if(restarting||!owned)startupRamp=true;
        if(temperatureControl&&(session.fixed!=0||requiresMinimum(measured,target)||
                forecast>=target&&owned&&lastOutput>=Band.PROBE.floor(maximum)))startupRamp=false;
        Band band=temperatureControl?session.update(now,measured-target,forecast-target,batteryMa,startupRamp):Band.OPEN;
        if(!owned||restarting)voltageLimitedSince=-1;
        boolean cool=startupRamp||!temperatureControl||forecast<target-15;
        Decision plan=regulate(now,maximum,effective,owned,restarting,stage,band,cool,feedback);
        // Check which limit actually won before switching. Reuse this sample's thermal decision
        // and commit just one current step, even on the boundary poll.
        if(plan.voltageLimited&&voltageLimitedSince>=0&&now-voltageLimitedSince>=VOLTAGE_CONTROL_MS){
            voltageLimits=new VoltageLimits(voltageLimits.pauseMv,stage,true);
            roomSince=-1;
            feedback=voltageBand();
            plan=regulate(now,maximum,effective,owned,restarting,stage,band,cool,feedback);
        }
        if(plan.output>=maximum){coldStarting=false;limitedRise=false;}
        boolean holding=plan.startHold||owned&&now<holdUntil;
        if(!holding&&(feedback.step<=0||plan.output>=maximum)){
            holdUntil=-1;
            startupRamp=halfStartupRise=false;
        }
        if(plan.output!=lastOutput)lastStepAt=now;
        lastDemand=plan.demand;
        lastOutput=plan.output;
        return plan;
    }

    private Decision regulate(long now,int maximum,int effective,boolean owned,boolean restarting,
                              Stage stage,Band band,boolean cool,VoltageBand feedback){
        int cell=feedback.step;
        boolean highSoc=stage==Stage.HIGH_SOC;
        boolean fixed=band==Band.FIXED;
        boolean free=band==Band.OPEN;
        // Only an explicit thermal resume may skip startup. A hot first sample
        // still starts the timer, with the fixed current acting as a ceiling.
        boolean thermalResume=fixed&&session.firstFixed;
        boolean startHold=restarting||!owned&&!thermalResume;
        boolean holding=startHold||owned&&now<holdUntil;
        if(restarting)limitedRise=true;
        boolean slowStartup=highSoc||limitedRise;
        int change=free?cell:Math.min(0,cell);
        // Latch the measured crossing for this stage, including the initial hold.
        if(startHold)halfStartupRise=false;
        if((startHold||holdUntil>=0)&&voltage.raw>=voltageLimits.halfRiseMv)halfStartupRise=true;
        int startupStep=slowStartup?HIGH_SOC_RISE:COLD_START_RISE;
        if(halfStartupRise)startupStep/=2;
        int reference=Math.max(MIN_CURRENT,roundDown(Math.min(effective,maximum)));
        if(startHold){
            int initial=Math.min(maximum,slowStartup?MIN_CURRENT:PRIMARY_START_CURRENT);
            reference=cell<=0||!free?Math.min(reference,initial):initial;
        }else if(holding){
            reference=Math.min(maximum,lastOutput);
        }
        boolean coolRoom=free&&cool&&feedback==VoltageBand.FAST_RISE;
        int demand=!restarting&&owned&&lastDemand>0?Math.min(maximum,lastDemand):reference;
        if(holding)coldStarting=true;
        else if(!coolRoom)coldStarting=false;
        if(change<=0)roomSince=-1;
        else if(restarting||roomSince<0)roomSince=now;
        long interval=feedback==VoltageBand.FAST_RISE&&!coolRoom?VoltageBand.FINE_RISE.interval:feedback.interval;
        boolean due=restarting||lastStepAt<0||now-lastStepAt>=interval;
        boolean canRise=!holding&&change>0&&due&&now-roomSince>=3*POLL_MS;
        boolean coldStepDue=due&&!holding;

        int voltageRequest=demand;
        if(holding&&change>=0){
            demand=reference;
        }else if(coldStarting&&!holding){
            demand=coldStepDue?Math.min(maximum,reference+startupStep):Math.min(maximum,Math.max(demand,reference));
        }else if(change<0){
            // A low adapter or protection vote can keep actual protocol current below our request.
            // Reduce from the lower operating point, so the first reduction reaches the driver.
            demand=Math.min(demand,reference);
            // Retain the voltage controller's request before the driver's 1 A floor.
            voltageRequest=due?demand+change:demand;
            demand=Math.max(MIN_CURRENT,voltageRequest);
        }else if(change==0)demand=Math.min(demand,reference);
        else if(canRise)demand=Math.min(maximum,Math.max(demand,reference+change));

        int output=demand;
        if(output>reference){
            if(coldStarting)output=coldStepDue?Math.min(output,reference+startupStep):reference;
            else output=canRise?Math.min(output,reference+change):reference;
        }
        // Voltage, startup and the user ceiling remain independent of the thermal floor.
        int base=Math.min(reference,owned&&lastDemand>0?lastDemand:reference);
        boolean voltageLimited=cell<0||free&&cell==0;
        Band appliedBand=null;
        if(!free){
            if(fixed){
                int wanted=Math.min(maximum,session.fixed);
                if(wanted<=base){
                    if(wanted<=output){output=wanted;voltageLimited=false;}
                }else if(!holding&&cell>0){
                    if(holdUntil<0)output=Math.min(wanted,base+feedback.fixedRecoveryLimit);
                    else if(now-lastStepAt>=POLL_MS)
                        output=Math.min(wanted,base+Math.min(feedback.fixedRecoveryLimit,startupStep));
                }
                if(output==wanted)appliedBand=band;
            }else if(band.step<0&&base>band.floor(maximum)){
                int wanted=Math.max(band.floor(maximum),base+band.step);
                if(wanted<output){
                    output=wanted;
                    voltageLimited=false;
                    appliedBand=band;
                }
            }else if(!holding&&band==Band.RAISE&&cell>=band.step&&base+band.step<=maximum){
                output=base+band.step;
                appliedBand=band;
            }
            demand=output;
        }
        String status;
        if(voltageLimited)status="电压限流";
        else if(!free&&appliedBand!=Band.RAISE)status="温控限流";
        else if(output<maximum)status="逐步回升";
        else status="快充接管";
        // A high-SOC start or restart begins at MIN_CURRENT regardless of voltage.
        boolean handoff=highSoc&&owned&&!holding&&voltageLimited&&
            Handoff.at(Math.max(battery.raw,shell.raw)).byVoltage(cell<0?voltageRequest:output);
        return new Decision(demand,output,status,handoff,appliedBand,startHold,voltageLimited);
    }

    static int roundDown(int current){return current/FINE_CURRENT_STEP*FINE_CURRENT_STEP;}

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
