package cn.astriafr.acobattery.daemon;

/** Current regulation in protocol mA. Temperature is in tenths of a degree, voltage in cell mV. */
final class ChargingCurrentControl {
    static final int MIN_CURRENT=1000, MAX_CURRENT=15000, FINE_CURRENT_STEP=100;
    static final int SYSTEM_CHARGE_PERCENT=95, VOLTAGE_HANDOFF_MA=2200;
    static final long POLL_MS=1000;
    private static final long MAX_GAP_MS=3*POLL_MS, COLD_START_HOLD_MS=5*POLL_MS;
    private static final int COLD_START_MIN_CURRENT=2000, COLD_START_RISE=400, HIGH_SOC_RISE=200, FAST_RISE=1000, RISE=400;
    private static final int HOT_CURRENT=1500, COOLING_CURRENT=2500;
    private static final int PROBE_FLOOR=3000, MAX_STEPS=10;

    // These belong to a physical charge, not to a particular fast-charge protocol.
    private ThermalSession session=new ThermalSession();

    private final Signal battery=new Signal(30,10),shell=new Signal(30,10),voltage=new Signal(5,20);
    private VoltageLimits voltageLimits;
    private long observedAt=-1,lastStepAt=-1,roomSince=-1,coldStartHoldUntil=-1,highSocHoldUntil=-1;
    private int lastDemand,lastOutput;
    private boolean coldStarting,limitedRise;

    static final class VoltageLimits {
        final int targetMv,rapidMv,pauseMv;

        VoltageLimits(int limitMv,Stage stage){
            boolean highSoc=stage==Stage.HIGH_SOC;
            pauseMv=limitMv-(highSoc?0:10);
            rapidMv=pauseMv-(highSoc?15:20);
            targetMv=pauseMv-(highSoc?30:40);
        }

        boolean shouldPause(Integer cellMv){return cellMv!=null&&cellMv>=pauseMv;}
    }

    void reset(){
        observedAt=lastStepAt=roomSince=coldStartHoldUntil=highSocHoldUntil=-1;
        lastDemand=lastOutput=0;
        coldStarting=false;
        battery.clear();
        shell.clear();
        voltage.clear();
    }

    void clearLimitedRise(){
        limitedRise=false;
    }

    void observe(long now,Integer batteryTemp,Integer shellTemp,Integer cell,VoltageLimits limits){
        if(observedAt>=0&&(now<observedAt||now-observedAt>MAX_GAP_MS))reset();
        // A different stage/adapter target must earn its own stable voltage headroom before rising.
        if(voltageLimits!=null&&voltageLimits.targetMv!=limits.targetMv)roomSince=-1;
        voltageLimits=limits;
        observedAt=now;
        battery.observe(now,batteryTemp);
        shell.observe(now,shellTemp);
        voltage.observe(now,cell);
        if(cell==null)roomSince=-1;
    }

    void resetConnection(){
        reset();
        clearLimitedRise();
        session=new ThermalSession();
    }

    static boolean shouldPause(double hot,int target){return hot>=target+30;}
    static boolean requiresMinimum(double hot,int target){return hot>=target+20;}
    static boolean canResume(boolean valid,int hot,int target){return valid&&!requiresMinimum(hot,target);}

    void clearThermalSession(){session=new ThermalSession();}

    void resumeThermal(){
        // The first resumed request must still be 1.5 A if the charger took time to renegotiate.
        session.firstFixed=true;
        session.fixed=HOT_CURRENT;
        session.triggered=session.warm=true;
        session.probing=false;
    }

    private enum Band {
        OPEN(0,0,0), HOLD(0,0,0), FIXED(0,0,0),
        HOT(-200,10_000,COOLING_CURRENT), PROBE(-200,10_000,PROBE_FLOOR),
        FORECAST(-100,10_000,PROBE_FLOOR), TRIM(-100,12_000,PROBE_FLOOR), RAISE(100,10_000,0);

        final int step,interval,floor;
        Band(int step,int interval,int floor){this.step=step;this.interval=interval;this.floor=floor;}
    }

    private static final class ThermalSession {
        boolean triggered,probing,warm,firstFixed;
        int fixed,trims,raises;
        double baseline=Double.NaN;
        long sampleAt=-1,bandSince=-1,lastStep=-1;
        Band band=Band.OPEN;

        Band select(long now,double raw,double forecast,double ma){
            // Until the crossing keep only a recent charge-current sample; freeze it at the crossing.
            boolean valid=ma>0&&Double.isFinite(ma);
            if(!triggered){
                if(sampleAt<0||now<sampleAt||now-sampleAt>MAX_GAP_MS)baseline=Double.NaN;
                if(forecast>=-5)triggered=probing=true;
                else if(valid){baseline=ma;sampleAt=now;}
            }
            if(probing&&valid){
                if(Double.isNaN(baseline))baseline=ma;
                else if(ma<=baseline*0.90)probing=false;
            }
            if(forecast>=5)warm=true;
            // A fixed 1.5 A intervention supersedes the 3 A probe even if the gauge dropped out.
            if(raw>=20){fixed=HOT_CURRENT;probing=false;}
            else if(fixed==HOT_CURRENT&&!firstFixed&&raw<=15)fixed=COOLING_CURRENT;
            else if(fixed==COOLING_CURRENT&&forecast< -5)fixed=0;
            if(fixed!=0)return Band.FIXED;
            if(raw>=15)return Band.HOT;
            if(probing)return Band.PROBE;
            if(forecast>=10)return Band.FORECAST;
            if(forecast>=5&&trims<MAX_STEPS)return Band.TRIM;
            if(forecast<0&&warm&&raises<MAX_STEPS)return Band.RAISE;
            return triggered?Band.HOLD:Band.OPEN;
        }

        Band update(long now,double raw,double forecast,double ma){
            Band next=select(now,raw,forecast,ma);
            if(band!=next||bandSince<0||now<bandSince){band=next;bandSince=now;}
            if(band.interval>0&&now-Math.max(bandSince,lastStep)<band.interval)return Band.HOLD;
            return band;
        }
    }

    // Budgets are charged only after the corresponding protocol write succeeded.
    void applied(Decision plan){
        if(plan.appliedBand==Band.FIXED)session.firstFixed=false;
        if(plan.appliedBand==null||plan.appliedBand.interval==0)return;
        session.lastStep=plan.at;
        if(plan.appliedBand==Band.TRIM)session.trims++;
        if(plan.appliedBand==Band.RAISE)session.raises++;
    }

    private int voltageChange(){
        if(!voltage.known())return 0;
        int rapidMv=voltageLimits.rapidMv,targetMv=voltageLimits.targetMv;
        // Measured voltage triggers fast reduction at the boundary; the stronger step
        // stays 5 mV below the actual stage pause, independent of the rapid threshold.
        if(voltage.raw>=rapidMv)return voltage.raw>=voltageLimits.pauseMv-5?-1200:-600;
        double predicted=voltage.forecast();
        if(predicted>=targetMv+10)return -400;
        if(predicted>=targetMv+4)return -FINE_CURRENT_STEP;
        if(predicted>=targetMv-4)return 0;
        if(predicted>=targetMv-15)return FINE_CURRENT_STEP;
        return predicted>=targetMv-50?RISE:FAST_RISE;
    }

    boolean voltageNeedsReduction(){return voltageChange()<0;}

    static boolean socRequiresHandoff(boolean connected,double percentage){
        return connected && percentage>=SYSTEM_CHARGE_PERCENT && percentage<=100;
    }

    enum Stage {
        PRIMARY, HIGH_SOC;

        static Stage fromPercentage(double percentage,int highSocPercent){
            return percentage>=highSocPercent?HIGH_SOC:PRIMARY;
        }
    }

    static final class Decision {
        final int demand,output;
        final String status;
        final boolean voltageHandoff;

        private final Band appliedBand;
        private final long at;
        Decision(int demand,int output,String status,boolean voltageHandoff,Band appliedBand,long at){
            this.appliedBand=appliedBand;
            this.at=at;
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
        boolean highSoc=stage==Stage.HIGH_SOC;
        double measured=Math.max(battery.raw,shell.raw);
        double forecast=Math.max(battery.forecast(),shell.forecast());
        if(temperatureControl&&(!battery.known()||!shell.known()))roomSince=-1;
        Band band=temperatureControl?session.update(now,measured-target,forecast-target,batteryMa):Band.OPEN;
        int cell=voltageChange();
        boolean fixed=band==Band.FIXED;
        boolean free=band==Band.OPEN;
        // A thermal-only restart has its own fixed stage, not the 1 A voltage-restart sequence.
        if(!highSoc)highSocHoldUntil=-1;
        else if(restarting||!owned&&!fixed)highSocHoldUntil=now+COLD_START_HOLD_MS;
        boolean holdingHighSoc=now<highSocHoldUntil;
        if(restarting)limitedRise=true;
        boolean limitRise=highSoc||limitedRise;
        int change=free?Math.min(RISE,cell):Math.min(0,cell);
        int riseLimit=limitRise?HIGH_SOC_RISE:COLD_START_RISE;
        int riseStep=change>0&&limitRise?Math.min(change,HIGH_SOC_RISE):change;
        int reference=Math.max(MIN_CURRENT,roundDown(Math.min(effective,maximum)));
        if(restarting||limitRise&&!owned&&!fixed)reference=MIN_CURRENT;
        boolean coolRoom=free&&(!temperatureControl||forecast<target-15)&&cell==FAST_RISE;
        boolean startingCold=!owned&&!restarting&&!limitRise&&coolRoom;
        if(startingCold&&reference<COLD_START_MIN_CURRENT){
            reference=Math.min(maximum,COLD_START_MIN_CURRENT);
            coldStartHoldUntil=now+COLD_START_HOLD_MS;
        }
        int demand=!restarting&&owned&&lastDemand>0?Math.min(maximum,lastDemand):reference;
        if((restarting||!owned)&&coolRoom)coldStarting=true;
        if(!coolRoom){
            coldStarting=false;
            coldStartHoldUntil=-1;
        }
        boolean holdingColdStart=coldStarting&&!limitRise&&coldStartHoldUntil>=0&&now<coldStartHoldUntil;
        if(!holdingColdStart)coldStartHoldUntil=-1;
        if(change<=0)roomSince=-1;
        else if(restarting||roomSince<0)roomSince=now;
        boolean highSocRamp=highSocHoldUntil>=0&&change>0;
        long interval=highSocRamp?POLL_MS:limitRise&&coolRoom?2*POLL_MS:
            coldStarting||coolRoom||cell<=-600?POLL_MS:6*POLL_MS;
        boolean due=restarting||lastStepAt<0||now-lastStepAt>=interval;
        boolean canRise=!restarting&&change>0&&due&&now-roomSince>=3*POLL_MS;
        boolean coldStepDue=due&&!holdingColdStart&&(!limitRise||!restarting&&owned);

        if(holdingHighSoc){
            demand=MIN_CURRENT;
        }else if(coldStarting){
            demand=coldStepDue?Math.min(maximum,reference+riseLimit):Math.min(maximum,Math.max(demand,reference));
        }else if(change<0){
            // A low adapter or protection vote can keep actual protocol current below our request.
            // Reduce from the lower operating point, so the first reduction reaches the driver.
            demand=Math.min(demand,reference);
            if(due)demand=Math.max(MIN_CURRENT,demand+change);
        }else if(change==0)demand=Math.min(demand,reference);
        else if(canRise)demand=Math.min(maximum,Math.max(demand,reference+riseStep));

        int output=demand;
        if(output>reference&&!holdingColdStart){
            if(coldStarting)output=coldStepDue?Math.min(output,reference+riseLimit):reference;
            else output=canRise?Math.min(output,reference+riseStep):reference;
        }
        // Voltage, startup and the user ceiling remain independent of the thermal floor.
        int base=Math.min(reference,owned&&lastDemand>0?lastDemand:reference);
        boolean voltageLimited=cell<0||free&&cell==0;
        Band appliedBand=null;
        if(!holdingHighSoc&&!restarting&&!free){
            if(fixed){
                int wanted=Math.min(maximum,session.fixed);
                if(wanted<=base){
                    if(wanted<=output){output=wanted;voltageLimited=false;}
                }else if(cell>0){
                    output=Math.min(wanted,base+cell);
                }
                if(output==wanted)appliedBand=band;
            }else if(band.step<0&&base>band.floor){
                int wanted=Math.max(band.floor,base+band.step);
                if(wanted<output){
                    output=wanted;
                    voltageLimited=false;
                    appliedBand=band;
                }
            }else if(band==Band.RAISE&&cell>=band.step&&base+band.step<=maximum){
                output=base+band.step;
                appliedBand=band;
            }
            demand=output;
        }
        if(output>=maximum){coldStarting=false;limitedRise=false;}
        if(!holdingHighSoc&&(change<=0||output>=maximum))highSocHoldUntil=-1;
        if(output!=lastOutput)lastStepAt=now;
        lastDemand=demand;
        lastOutput=output;
        String status;
        if(voltageLimited)status="电压限流";
        else if(!free&&appliedBand!=Band.RAISE)status="温控限流";
        else if(output<maximum)status="逐步回升";
        else status="快充接管";
        // A high-SOC start or restart begins at MIN_CURRENT regardless of voltage.
        boolean handoff=highSoc&&owned&&!holdingHighSoc&&voltageLimited&&output<=VOLTAGE_HANDOFF_MA;
        return new Decision(demand,output,status,handoff,appliedBand,now);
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
