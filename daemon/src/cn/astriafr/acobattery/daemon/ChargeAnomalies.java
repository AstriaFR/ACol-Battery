package cn.astriafr.acobattery.daemon;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.regex.Matcher;
import static cn.astriafr.acobattery.daemon.AdvancedChargePolicy.*;

/** Read-only observations at the charge-record cadence. Never changes a vote or the control cadence. */
final class ChargeAnomalies {
    private final Map<String,Set<String>> gates=new HashMap<>();
    private long imbalanceAt=-1,lossAt=-1,stallAt=-1;
    private int stable,beforeMv,beforeMa,request;
    private boolean imbalance,fast,drop,reported,stalled;

    void clear(){
        gates.clear();
        imbalanceAt=-1;imbalance=false;
        resetFlow();
    }
    private void resetFlow(){
        stable=request=0;
        lossAt=stallAt=-1;
        reported=drop=fast=stalled=false;
    }
    static boolean manualPause(){
        for(OplusVotes.Node mode:new OplusVotes.Node[]{OplusVotes.Node.CHG_DISABLE,
                OplusVotes.Node.WIRED_CHARGE_SUSPEND,OplusVotes.Node.PLC}){
            try{if(Boolean.TRUE.equals(OplusVotes.modeEnabled(mode)))return true;}
            catch(IOException|SecurityException ignored){}
        }
        return false;
    }

    static boolean protection(String voter){
        switch(voter){
            case "IBAT_OVER_VOTER":case "PPS_IBAT_ABNOR_VOTER":case "IBUS_OVER_VOTER":
            case "DUAL_CELLS_PROTECTION_VOTER":case "VBUS_ADJ_RETRY_VOTER":
            case "SVOOC_CURR_OCP_VOTER":case "BTB_TEMP_OVER_VOTER":case "CP_OFFLINE_VOTER":
            case "CP_FAULT_VOTER":case "TIMEOUT_VOTER":case "NO_DATA_VOTER":return true;
            default:return voter.contains("OCPB");
        }
    }

    static String readVote(String gate){return BatteryService.read("/proc/oplus-votable/"+gate+"/status");}

    // A generic handoff can reach the recorder before the next scheduled gauge sample.
    static String exitSource(String mode,Function<String,String> read){
        String prefix=mode.endsWith("PPS")?"PPS":mode.endsWith("UFCS")?"UFCS":"VOOC";
        Set<String> sources=new LinkedHashSet<>();
        for(String gate:new String[]{prefix+"_DISABLE",prefix+"_NOT_ALLOW","CHG_DISABLE"}){
            parse(gate,read.apply(gate),sources);
            if(!sources.isEmpty())return sources.iterator().next();
        }
        return "";
    }

    // A blank/malformed read cannot clear a protection. Disabled clients can retain positive values.
    private static Boolean parse(String gate,String raw,Set<String> next){
        if(raw==null||raw.isEmpty())return null;
        String text=raw.replace(", "," "),prefix=gate+":";
        boolean current=gate.endsWith("_CURR")||gate.equals("WIRED_ICL");
        Matcher winner=OplusVotes.EFFECTIVE.matcher(text);
        boolean known=winner.find()&&text.startsWith(prefix,winner.start());
        String effective=known?winner.group(1):"";
        long value=known?Long.parseLong(winner.group(2)):-1;
        Matcher client=OplusVotes.CURRENT_CLIENT.matcher(text);
        while(client.find()){
            if(!text.startsWith(prefix,client.start()))continue;
            known=true;
            String name=client.group(1);
            if(name.equals(effective))effective="";
            if(protection(name)&&"1".equals(client.group(2))&&Integer.parseInt(client.group(3))>=(current?0:1))
                next.add(name);
        }
        if(!known)return null;
        if(protection(effective)&&value>=(current?0:1))next.add(effective);
        return value>0;
    }
    private boolean poll(String gate,String raw,Set<String> rising){
        Set<String> next=new HashSet<>();
        Boolean enabled=parse(gate,raw,next);
        if(enabled==null)return false;
        Set<String> previous=gates.put(gate,next);
        if(previous!=null)for(String name:next)if(!previous.contains(name))rising.add(name);
        return enabled;
    }

    void observe(RecordTrack track,Core.Reading r,ChargeEvents events,boolean gap,
                 Function<String,String> read,BooleanSupplier paused){
        if(!r.onlineKnown||!r.online){track.protocolFull.clear();clear();events.endLoss();return;}
        if(gap){imbalanceAt=-1;resetFlow();events.endLoss();}
        cells(r,events);
        if(r.wiredOffline){
            track.protocolFull.clear();gates.clear();resetFlow();events.endLoss();return;
        }
        // Share both protocol gate reads with full detection, including the last poll after fallback.
        Set<String> rising=new LinkedHashSet<>(),active=new HashSet<>(),sampled=new HashSet<>();
        boolean full=track.protocolFull.observe(r,gate->{
            if(gate.endsWith("_DISABLE")){
                String current=gate.substring(0,gate.length()-"_DISABLE".length())+"_CURR";
                if(sampled.add(current))poll(current,read.apply(current),rising);
            }
            sampled.add(gate);
            String text=read.apply(gate);
            poll(gate,text,rising);
            return text;
        },events);
        boolean disabled=poll("CHG_DISABLE",read.apply("CHG_DISABLE"),rising);
        poll("WIRED_ICL",read.apply("WIRED_ICL"),rising);
        sampled.add("CHG_DISABLE");sampled.add("WIRED_ICL");
        gates.keySet().retainAll(sampled);
        for(Set<String> votes:gates.values())active.addAll(votes);
        double soc=Core.validPercentage(r.logSoc)?r.logSoc:r.pct;
        boolean expected=full||r.full||r.chargePaused||r.vendorLogRead&&!r.enabled||track.floating||
            events.tailFallback(soc,r.wiredVbusMv)||
            (r.chargingCurrent()<=50||r.wiredVbusMv<=5500&&fast)&&paused.getAsBoolean();
        if(expected||events.quiet(r.elapsed))rising.remove("CP_OFFLINE_VOTER");
        events.protections(r.elapsed,active,rising);
        if(disabled||expected||soc>=98||Core.cellVoltage(r.fv)&&r.vmax>=r.fv-20||
            !active.isEmpty()||events.quiet(r.elapsed)||
            !Core.validGaugeCurrent(r.current)||r.cellCount<1||r.cellCount>2||
            !(r.wiredVbusMv>=3500&&r.wiredVbusMv<=30000)){
            resetFlow();events.endLoss();return;
        }
        flow(r,events);
    }

    private void cells(Core.Reading r,ChargeEvents events){
        if(r.cellCount!=2||!Core.cellVoltage(r.cell1)||!Core.cellVoltage(r.cell2)){imbalanceAt=-1;return;}
        int first=(int)Math.round(r.cell1),second=(int)Math.round(r.cell2),delta=Math.abs(first-second);
        if(delta<=60)imbalance=false;
        if(delta<100||imbalance){imbalanceAt=-1;return;}
        if(imbalanceAt<0)imbalanceAt=r.elapsed;
        if(r.elapsed-imbalanceAt>=10000){
            events.observation(r.elapsed,"imbalance",first+" / "+second,0,0,delta);
            imbalance=true;
        }
    }

    private void flow(Core.Reading r,ChargeEvents events){
        long now=r.elapsed;
        int mv=(int)Math.round(r.wiredVbusMv),ma=(int)Math.round(r.compensatedCurrent());
        boolean high=high(r.chargingType,mv),low=mv>=4000&&mv<=5500;
        boolean stopped=r.chargingCurrent()<=50,charging=r.chargingCurrent()>=300;
        if(stable>=2&&(stopped||fast&&low||reported&&(!charging||drop&&!high))){
            stallAt=-1;
            if(lossAt<0)lossAt=now;
            if(fast&&low)drop=true;
            else if(!reported)drop=false;
            if(!reported&&now-lossAt>=3000){
                events.loss(now,lossAt,drop,beforeMv,mv,beforeMa,ma);
                reported=true;
            }
            return;
        }
        if(reported){
            String seconds=Long.toString(Math.round((now-lossAt)/1000.0));
            String power=Core.finite(r.power())?" "+Math.round(r.power()*10)/10.0:"";
            events.observation(now,drop?"fast_back":"charge_back",seconds+power,0,0,0);
            events.endLoss();
            resetFlow();
        }
        lossAt=-1;drop=false;
        if(!charging){stable=0;stallAt=-1;return;}
        if(fast!=high)stable=0;
        fast=high;stable++;
        beforeMv=mv;beforeMa=ma;
        // Compare the last applied protocol request with gauge current in the same bus units.
        int actual=(int)Math.round(busCurrent(r.chargingCurrent(),r.cellCount,true));
        int target=high?events.raisedRequest(r.chargingType,actual):0;
        boolean shortfall=target-actual>=500;
        if(target!=request||!shortfall)stallAt=-1;
        request=target;
        if(!shortfall){stalled=false;return;}
        if(stalled)return;
        if(stallAt<0)stallAt=now;
        if(now-stallAt>=20000){
            events.observation(now,"stall",Long.toString((now-stallAt)/1000),target,actual,0);
            stalled=true;
        }
    }
}
