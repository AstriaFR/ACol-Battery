package cn.astriafr.acobattery.daemon;

/** Current regulation in protocol mA. Temperature is in tenths of a degree, voltage in cell mV. */
final class ChargingCurrentControl {
    static final int MIN_CURRENT=1000, MAX_CURRENT=15000, FINE_CURRENT_STEP=100;
    static final int SYSTEM_CHARGE_PERCENT=96, VOLTAGE_HANDOFF_MA=2000;
    static final long POLL_MS=1000;
    private static final long MAX_GAP_MS=3*POLL_MS, COLD_START_HOLD_MS=5*POLL_MS;
    private static final int COLD_START_MIN_CURRENT=2000, COLD_START_RISE=500, HIGH_SOC_RISE=200, FAST_RISE=1000, RISE=400;
    private static final int THERMAL_FAST_RISE=400, THERMAL_RISE=200, THERMAL_STEP=100, THERMAL_RAPID_DROP=-400;
    private static final int TEMPERATURE_BAND=10;

    private final Signal battery=new Signal(30,10),shell=new Signal(30,10),voltage=new Signal(5,20);
    private VoltageLimits voltageLimits;
    private long observedAt=-1,lastStepAt=-1,roomSince=-1,coldStartHoldUntil=-1,highSocHoldUntil=-1;
    private int lastDemand,lastOutput;
    private boolean coldStarting,limitedRise;

    static final class VoltageLimits {
        final int targetMv,rapidMv,pauseMv;

        VoltageLimits(int limitMv,Stage stage){
            pauseMv=limitMv-(stage==Stage.HIGH_SOC?0:10);
            rapidMv=pauseMv-15;
            targetMv=pauseMv-30;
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
        voltageLimits=limits;
        observedAt=now;
        battery.observe(now,batteryTemp);
        shell.observe(now,shellTemp);
        voltage.observe(now,cell);
        if(batteryTemp==null||shellTemp==null||cell==null)roomSince=-1;
    }

    static boolean requiresMinimum(double hot,int target){return hot>=target+20;}

    private int thermalChange(int target){
        double measured=Math.max(battery.raw,shell.raw);
        double forecast=Math.max(battery.forecast(),shell.forecast());
        if(requiresMinimum(measured,target))return -MAX_CURRENT;
        if(measured>=target+12)return THERMAL_RAPID_DROP;
        if(forecast>=target+7)return -THERMAL_RISE;
        if(forecast>target+3)return -THERMAL_STEP;
        if(!battery.known()||!shell.known()||forecast>=target-2)return 0;
        if(forecast>=target-TEMPERATURE_BAND)return THERMAL_STEP;
        return forecast>=target-15?THERMAL_RISE:THERMAL_FAST_RISE;
    }

    private int voltageChange(){
        if(!voltage.known())return 0;
        int rapidMv=voltageLimits.rapidMv,targetMv=voltageLimits.targetMv;
        if(voltage.raw>rapidMv)return voltage.raw>=rapidMv+10?-1200:-600;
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

        Decision(int demand,int output,String status,boolean voltageHandoff){
            this.demand=demand;
            this.output=output;
            this.status=status;
            this.voltageHandoff=voltageHandoff;
        }
    }

    /** Computes the current from the selected ceiling and the temperature/voltage feedback. */
    Decision decide(long now,int target,int maximum,int effective,boolean owned,boolean restarting,Stage stage){
        boolean highSoc=stage==Stage.HIGH_SOC;
        if(!highSoc)highSocHoldUntil=-1;
        else if(restarting||!owned)highSocHoldUntil=now+COLD_START_HOLD_MS;
        boolean holdingHighSoc=now<highSocHoldUntil;
        if(restarting)limitedRise=true;
        boolean limitRise=highSoc||limitedRise;
        int thermal=thermalChange(target),cell=voltageChange();
        int change=Math.min(thermal,cell);
        int riseLimit=limitRise?HIGH_SOC_RISE:COLD_START_RISE;
        int riseStep=change>0&&limitRise?Math.min(change,HIGH_SOC_RISE):change;
        int reference=Math.max(MIN_CURRENT,roundDown(Math.min(effective,maximum)));
        if(restarting||limitRise&&!owned)reference=MIN_CURRENT;
        boolean coolRoom=thermal==THERMAL_FAST_RISE&&cell==FAST_RISE;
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
            coldStarting||coolRoom||thermal<THERMAL_RAPID_DROP||cell<=-600?POLL_MS:6*POLL_MS;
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
            if(due||change==-MAX_CURRENT)demand=Math.max(MIN_CURRENT,demand+change);
        }else if(change==0)demand=Math.min(demand,reference);
        else if(canRise)demand=Math.min(maximum,Math.max(demand,reference+riseStep));

        int output=demand;
        if(output>reference&&!holdingColdStart){
            if(coldStarting)output=coldStepDue?Math.min(output,reference+riseLimit):reference;
            else output=canRise?Math.min(output,reference+riseStep):reference;
        }
        if(output>=maximum){coldStarting=false;limitedRise=false;}
        if(!holdingHighSoc&&(change<=0||output>=maximum))highSocHoldUntil=-1;
        if(output!=lastOutput)lastStepAt=now;
        lastDemand=demand;
        lastOutput=output;
        String status;
        boolean voltageLimited=change<=0&&cell<thermal;
        if(change<=0)status=voltageLimited?"电压限流":"温控限流";
        else if(output<maximum)status="逐步回升";
        else status="快充接管";
        // A high-SOC start or restart begins at MIN_CURRENT regardless of voltage.
        boolean handoff=highSoc&&owned&&!holdingHighSoc&&voltageLimited&&output<=VOLTAGE_HANDOFF_MA;
        return new Decision(demand,output,status,handoff);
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
