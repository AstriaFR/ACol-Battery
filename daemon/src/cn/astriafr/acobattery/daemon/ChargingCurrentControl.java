package cn.astriafr.acobattery.daemon;

/** Current regulation in protocol mA. Temperature is in tenths of a degree, voltage in cell mV. */
final class ChargingCurrentControl {
    static final int MIN_CURRENT=1000, MAX_CURRENT=15000, FINE_CURRENT_STEP=100;
    static final int INITIAL_SOC_MAX=95;

    enum Handoff {
        NORMAL(95,92,"≤ 2.0 A"), WARM(98,95,"≤ 1.0 A");

        private final int originalPercent,thirdPartyPercent;
        final String currentLabel;
        Handoff(int originalPercent,int thirdPartyPercent,String currentLabel){
            this.originalPercent=originalPercent;
            this.thirdPartyPercent=thirdPartyPercent;
            this.currentLabel=currentLabel;
        }

        static Handoff at(double measured){return measured>=350?WARM:NORMAL;}

        int percent(boolean thirdParty){return thirdParty?thirdPartyPercent:originalPercent;}

        boolean bySoc(boolean connected,double percentage,boolean accelerated,boolean thirdParty){
            // Never take over for one poll when the adapter's exit threshold is already met.
            return connected&&percentage<=100&&(percentage>=percent(thirdParty)||!accelerated&&percentage>INITIAL_SOC_MAX);
        }

        boolean byVoltage(int requested){return requested<=(this==WARM?1000:2000);}
    }
    static final long POLL_MS=1000;
    private static final long MAX_GAP_MS=3*POLL_MS, RISE_STALL_MS=15_000;
    private static final long VOLTAGE_CONTROL_MS=30_000, VOLTAGE_CLAMP_MS=10_000;
    private static final int PRIMARY_START_CURRENT=2000, COLD_START_RISE=400, HIGH_SOC_RISE=200;
    private static final int HOT_CURRENT=2000, COOLING_CURRENT=3000;
    private static final int MAX_STEPS=10;

    // These belong to a physical charge, not to a particular fast-charge protocol.
    private ThermalSession session=new ThermalSession();
    private boolean voltageRaised;
    private long voltageLimitedSince=-1;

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
        final int halfRiseMv,rampEndMv,targetMv,rapidMv,limitMv;
        final Stage stage;
        final boolean raised;

        VoltageLimits(int limitMv,Stage stage){
            this(limitMv,stage,false);
        }

        VoltageLimits(int limitMv,Stage stage,boolean raised){
            this.stage=stage;
            this.raised=raised&&stage==Stage.PRIMARY;
            Stage profile=this.raised?Stage.HIGH_SOC:stage;
            halfRiseMv=limitMv-stage.halfRiseOffset;
            rampEndMv=limitMv-stage.rampEndOffset;
            targetMv=limitMv-profile.targetOffset;
            rapidMv=limitMv-profile.rapidOffset;
            this.limitMv=limitMv;
        }

        boolean atLimit(double cellMv){return Double.isFinite(cellMv)&&cellMv>=limitMv;}
    }

    void reset(){
        forgetVote();
        voltageLimitedSince=-1;
        clampUntil=-1;
        clampMa=0;
        observedAt=lastStepAt=roomSince=-1;
        lastDemand=lastOutput=0;
        battery.clear();
        shell.clear();
        voltage.clear();
    }

    void forgetVote(){
        voteSeenAt=-1;
        appliedOutput=0;
        appliedVoltageTrim=false;
        endStartup();
    }

    private void endStartup(){
        startup=Startup.OFF;
        belowSince=-1;
        startupRamp=halfStartupRise=false;
    }

    // Raw charge-positive gauge mA, independent of both current display switches.
    private static double confirmationCurrent(double rawMa,int cells){
        if(!Double.isFinite(rawMa)||rawMa<=0)return Double.NaN;
        return cells==2?rawMa:cells==1?rawMa/2:Double.NaN;
    }

    private boolean waitingForCurrent(long now,boolean owned,double ma){
        if(startup==Startup.OFF)return false;
        int percent=startup==Startup.WAITING?70:80;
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
            // Signal.observe discards stale trends. A gap must not bypass current confirmation.
            if(now<observedAt||startup==Startup.OFF&&clampUntil<0)reset();
            else roomSince=voltageLimitedSince=-1;
        }
        if(limits.stage==Stage.HIGH_SOC)voltageLimitedSince=-1;
        if(voltageRaised&&limits.stage==Stage.PRIMARY&&!limits.raised)limits=new VoltageLimits(limits.limitMv,limits.stage,true);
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
        // Protocol mA before the voltage clamp. Zero means no active thermal ceiling.
        int limit,reference,fixed,trims,raises;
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

        ThermalPlan update(long now,double raw,double forecast,double ma,boolean startup,int maximum,int effective){
            Band next;
            boolean wasProbing=probing;
            if(forecast>=5)warm=true;
            if(startup){
                if(!triggered){
                    // Remember even a brief crossing. Startup readings are not a useful baseline.
                    if(forecast>=-10)pendingProbe=true;
                    sampleAt=-1;
                }
                // Even during startup, retain real temperature reductions and
                // stop increasing when the forecast reaches the first trim band.
                next=raw>=15?Band.HOT:forecast>=0?Band.HOLD:Band.OPEN;
            }else next=select(now,raw,forecast,ma);
            // Switching between reduction rates must not keep postponing the next step.
            boolean continuingTrim=band.step<0&&next.step<0&&!(wasProbing&&!probing);
            if(bandSince<0||now<bandSince||band!=next&&!continuingTrim)bandSince=now;
            band=next;
            // Keep the last unrestricted operating point if voltage cuts the
            // protocol current before temperature control has started.
            int operating=Math.max(MIN_CURRENT,roundDown(Math.min(maximum,effective)));
            if(next==Band.OPEN){
                reference=startup?0:Math.min(maximum,Math.max(reference,operating));
                return ThermalPlan.OPEN;
            }
            if(next==Band.FIXED)return new ThermalPlan(Math.min(maximum,fixed),next,now);
            int base=Math.min(maximum,limit>0?limit:Math.max(reference,operating));
            if(now-Math.max(bandSince,lastStep)>=next.interval){
                if(next.step<0&&base>next.floor(maximum))
                    return new ThermalPlan(Math.max(next.floor(maximum),base+next.step),next,now);
                if(next==Band.RAISE&&base+next.step<=maximum)
                    return new ThermalPlan(base+next.step,next,now);
            }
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

    // Commit the thermal decision once after a successful protocol application,
    // even if a lower voltage request masked this step at the driver.
    void applied(Decision plan,long appliedAt){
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
        appliedOutput=plan.output;
        appliedVoltageTrim=plan.voltageAction==VoltageAction.TRIMMED;
        // Only count successful voltage-controlled intervals. The raised profile lasts until unplug.
        if(voltageLimits.raised)voltageRaised=true;
        if(voltageLimits.stage!=Stage.PRIMARY||voltageRaised||!plan.voltageLimited()||!voltage.known())voltageLimitedSince=-1;
        else if(voltageLimitedSince<0)voltageLimitedSince=appliedAt;
        ThermalPlan thermal=plan.thermal;
        session.limit=thermal.limit;
        if(thermal.band==Band.FIXED)session.firstFixed=false;
        if(thermal.band.interval==0)return;
        session.lastStep=thermal.at;
        if(thermal.band==Band.TRIM)session.trims++;
        if(thermal.band==Band.RAISE)session.raises++;
    }

    private enum VoltageBand {
        FAST_RISE(FINE_CURRENT_STEP,1), RISE(FINE_CURRENT_STEP,2), FINE_RISE(FINE_CURRENT_STEP,6),
        HOLD(0,6), FINE_TRIM(-FINE_CURRENT_STEP,6), TRIM(-FINE_CURRENT_STEP,1),
        RAPID(-600,1);

        final int step;
        final long interval;

        VoltageBand(int step,int polls){
            this.step=step;
            this.interval=polls*POLL_MS;
        }
    }

    private VoltageBand voltageBand(){
        if(!voltage.known())return VoltageBand.HOLD;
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
        private final boolean initial,clamped;
        private final VoltageAction voltageAction;
        private boolean voltageLimited(){return voltageAction!=VoltageAction.NONE;}
        Decision(int demand,int output,String status,boolean voltageHandoff,ThermalPlan thermal,boolean initial,VoltageAction voltageAction,boolean clamped){
            this.clamped=clamped;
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
        if(owned)voteSeenAt=now;
        boolean interrupted=!owned&&!restarting&&appliedOutput>0&&effective>=MIN_CURRENT;
        if(interrupted)effective=Math.min(effective,appliedOutput);
        boolean continuing=owned||interrupted&&voteSeenAt>=0&&now>=voteSeenAt&&now-voteSeenAt<=MAX_GAP_MS;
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
            cap=Math.min(cap,Math.min(maximum,effective));
            if(appliedOutput>0)cap=Math.min(cap,appliedOutput);
            if(thermal.limit>0)cap=Math.min(cap,thermal.limit);
            if(cap<MIN_CURRENT){
                String reason=!Double.isFinite(measuredMa)||effective<=0?"电压保护电流读数无效":"电压保护限流低于 1 A";
                return new Decision(0,0,reason,true,thermal,false,VoltageAction.NONE,false);
            }
            if(cap!=lastOutput)lastStepAt=now;
            lastDemand=lastOutput=cap;
            return new Decision(cap,cap,"电压保护限流",false,thermal,false,VoltageAction.NONE,true);
        }
        // A low startup sample cannot be the baseline for a 10% drop. Keep
        // observing both temperatures, but postpone the probe and its timers.
        if(restarting||!continuing){
            endStartup();
            startupRamp=true;
        }else if(startup!=Startup.OFF&&voltage.known()&&feedback!=VoltageBand.FAST_RISE)endStartup();
        boolean waiting=waitingForCurrent(now,owned,measuredMa);
        if(temperatureControl&&(session.triggered||session.fixed!=0||requiresMinimum(measured,target)||
                forecast>=target&&continuing&&lastOutput>=Band.PROBE.floor(maximum)))startupRamp=false;
        int thermalBase=effective;
        if(startupRamp&&(!continuing||restarting))
            thermalBase=restarting||limitedRise||stage==Stage.HIGH_SOC?MIN_CURRENT:PRIMARY_START_CURRENT;
        ThermalPlan thermal=temperatureControl?session.update(now,measured-target,forecast-target,batteryMa,startupRamp,maximum,thermalBase):ThermalPlan.OPEN;
        boolean initial=restarting||!continuing&&!(thermal.band==Band.FIXED&&session.firstFixed);
        if(initial)startup=Startup.WAITING;
        if(!owned||restarting)voltageLimitedSince=-1;
        boolean cool=startupRamp||!temperatureControl||forecast<target-15;
        Decision plan=regulate(now,maximum,effective,continuing,interrupted,restarting,stage,thermal,cool,feedback,handoff,initial,waiting);
        // Check which limit actually won before switching. Reuse this sample's thermal decision
        // and commit just one current step, even on the boundary poll.
        if(stage==Stage.PRIMARY&&plan.voltageLimited()&&voltageLimitedSince>=0&&now-voltageLimitedSince>=VOLTAGE_CONTROL_MS){
            voltageLimits=new VoltageLimits(voltageLimits.limitMv,stage,true);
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
        int reference=Math.max(MIN_CURRENT,roundDown(Math.min(effective,maximum)));
        if(initialVote){
            int initial=Math.min(maximum,slowStartup?MIN_CURRENT:PRIMARY_START_CURRENT);
            reference=cell<=0||!free?Math.min(reference,initial):initial;
        }else if(holding){
            reference=Math.min(maximum,appliedOutput>0?appliedOutput:reference);
        }
        boolean coolRoom=free&&cool&&feedback==VoltageBand.FAST_RISE;
        int demand=!restarting&&continuing&&lastDemand>0?Math.min(maximum,lastDemand):reference;
        boolean coldStarting=startup!=Startup.OFF&&coolRoom;
        if(cell<=0)roomSince=-1;
        else if(restarting||roomSince<0)roomSince=now;
        long interval=feedback==VoltageBand.FAST_RISE&&!coolRoom?VoltageBand.FINE_RISE.interval:feedback.interval;
        boolean due=restarting||lastStepAt<0||now-lastStepAt>=interval;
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
            // Retain the voltage controller's request before the driver's 1 A floor.
            voltageRequest=due?demand+cell:demand;
            demand=Math.max(MIN_CURRENT,voltageRequest);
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
                    output=thermal.limit;
                }
            }
            voltageLimited=cell<=0&&(output<thermal.limit||voltageRequest<MIN_CURRENT);
            demand=output=Math.min(output,thermal.limit);
        }
        if(interrupted){
            // A missing effective vote is never permission to raise the current.
            demand=output=Math.min(output,roundDown(effective));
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
        return new Decision(demand,output,status,handoff,thermal,initialVote,action,false);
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
