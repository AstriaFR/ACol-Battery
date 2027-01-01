package cn.astriafr.acobattery.daemon;

import java.util.*;

/** Pure JDK rules: core capacity/power/integral math, session recovery, record filtering and battery details. */
public final class CoreRulesTest {
    static void check(boolean value){if(!value)throw new AssertionError();}
    static void equal(Object actual,Object expected){if(!Objects.equals(actual,expected))throw new AssertionError(actual+" != "+expected);}
    static void close(double actual,double expected){if(!Core.finite(actual)||Math.abs(actual-expected)>1e-9)throw new AssertionError(actual+" != "+expected);}
    static void missing(double actual){if(Core.finite(actual))throw new AssertionError("Expected missing data: "+actual);}
    static Core.Reading reading(int cells){
        Core.Reading r=new Core.Reading();r.cellCount=cells;r.current=1000;r.vmin=r.vmax=4000;return r;
    }

    static void dischargeStart(){
        Core.DischargeStart start=new Core.DischargeStart();
        Core.Depletion depletion=new Core.Depletion();
        double[] rm={5000,5000,5080,5090,5080,5085,5075};
        double base=rm[0],loss=0,firstDrop=Double.NaN;
        for(int i=1;i<rm.length;i++){
            if(start.advance(rm[i-1],rm[i],120000,180000))base=rm[i];
            else{
                double used=depletion.consume(rm[i-1],rm[i],120000,180000);
                if(i==4)firstDrop=used;
                loss+=used;
            }
        }
        close(base,5090);close(firstDrop,10);close(loss,base-rm[rm.length-1]);
        start=new Core.DischargeStart();
        if(start.advance(5000,5090,240000,180000)||start.advance(5090,5100,120000,180000))
            throw new AssertionError("Startup baseline crossed a sampling gap");
    }

    static void tailCapacity(){
        Core.TailCapacity estimate=new Core.TailCapacity(1);
        for(int t=0;t<=40000;t+=10000)estimate.sample(t,99,5900,3600,0);
        equal(estimate.mah(),null);
        estimate.sample(50000,100,5950,3600,0);
        estimate.sample(60000,100,5950,3600,0);
        for(int t=70000;t<100000;t+=10000)estimate.sample(t,100,6000,3600,0);
        estimate.sample(99999,100,6000,3600,0);
        equal(estimate.mah(),null);
        estimate.sample(100000,100,6000,3600,0);
        equal(estimate.mah(),6027);
        // The first plateau stays locked even if RM later jumps or SOC changes.
        estimate.sample(110000,100,6100,3600,0);
        estimate.sample(120000,99,6150,0,0);
        equal(estimate.mah(),6041);
        for(int flag:new int[]{1,8,Core.REBOOT_GAP}){
            estimate=new Core.TailCapacity(2);
            for(int t=0;t<=40000;t+=10000)estimate.sample(t,100,6000,1800,(t==20000?flag:0)|Core.UNSCALED_CURRENT);
            equal(estimate.mah(),null);
            estimate.sample(50000,100,6000,1800,Core.UNSCALED_CURRENT);
            equal(estimate.mah(),6027);
            estimate.sample(60000,100,6000,1800,flag|Core.UNSCALED_CURRENT);
            equal(estimate.mah(),6027);
        }
        for(int cells:new int[]{0,1,2}){
            estimate=new Core.TailCapacity(cells);
            for(int t=0;t<=50000;t+=10000)estimate.sample(t,100,6000,Double.NaN,0);
            equal(estimate.mah(),null);
        }
        estimate=new Core.TailCapacity(2);
        for(int t=0;t<=40000;t+=10000)estimate.sample(t,t==20000?99:100,6000,1800,0);
        equal(estimate.mah(),null);
        estimate.sample(50000,100,Double.NaN,1800,0);
        for(int t=60000;t<=90000;t+=10000)estimate.sample(t,100,6000,1800,0);
        equal(estimate.mah(),6027);
    }

    static void chargingIntegral(){
        Core.ChargingIntegral one=new Core.ChargingIntegral(1),two=new Core.ChargingIntegral(2);
        for(Core.ChargingIntegral integral:new Core.ChargingIntegral[]{one,two}){
            integral.sample(0,3600,0);
            integral.sample(1000,1800,0);
            integral.sample(2000,Double.NaN,0);
            integral.sample(3000,1800,0);
            integral.sample(300000,1800,Core.REBOOT_GAP);
            integral.sample(301000,-900,0);
            integral.sample(302000,900,Core.UNCLASSIFIED_CELLS);
            integral.sample(303000,1800,0);
        }
        close(one.value(),.875);close(two.value(),1.75);
        close(one.displayValue(),.875);close(two.displayValue(),1.75);
        Core.ChargingIntegral unscaled=new Core.ChargingIntegral(2);
        unscaled.sample(0,3600,Core.UNSCALED_CURRENT);
        unscaled.sample(1000,1800,Core.UNSCALED_CURRENT);
        unscaled.sample(2000,Double.NaN,0);
        close(unscaled.value(),.75);close(unscaled.displayValue(),1.5);
        unscaled.sample(5000,3600,Core.UNSCALED_CURRENT|Core.REBOOT_GAP);
        unscaled.sample(6000,3600,Core.UNSCALED_CURRENT);
        close(unscaled.displayValue(),3.5);
        Core.ChargingIntegral interrupted=new Core.ChargingIntegral(1);
        interrupted.sample(0,1800,0);interrupted.sample(50000,1800,1);missing(interrupted.value());
        missing(interrupted.displayValue());
        Core.ChargingIntegral mixed=new Core.ChargingIntegral(2);
        mixed.sample(0,3600,0);mixed.sample(1000,3600,Core.UNSCALED_CURRENT);mixed.sample(2000,3600,Core.UNSCALED_CURRENT);
        close(mixed.value(),2.5);close(mixed.displayValue(),4);
        mixed.sample(3000,3600,0);
        close(mixed.displayValue(),mixed.value());
        Core.ChargingIntegral half=new Core.ChargingIntegral(1);
        half.sample(0,3600,Core.HALF_CHARGE_CURRENT);
        half.sample(1000,-1800,Core.HALF_CHARGE_CURRENT);
        half.sample(2000,3600,0);
        close(half.value(),.5);close(half.displayValue(),.5);
        close(Core.sampleCurrent(-1801,1,Core.HALF_CHARGE_CURRENT),-900.5);
        close(Core.sampleCurrent(3600,1,Core.HALF_CHARGE_CURRENT),1800);
        close(Core.sampleCurrent(3600,1,0),3600);
        close(Core.sampleCurrent(3600,2,Core.HALF_CHARGE_CURRENT),7200);
        Core.Reading single=reading(1);
        single.online=true;
        close(single.compensatedCurrent(),-1000);
        single.halfChargeCurrent=true;
        close(single.compensatedCurrent(),-500);close(single.power(),-4);
        single.current=-1001;
        close(single.compensatedCurrent(),500.5);close(single.power(),4.004);
        single.onlineKnown=false;
        close(single.compensatedCurrent(),1001);
        single.onlineKnown=true;single.online=false;single.current=1000;
        close(single.compensatedCurrent(),-1000);
    }

    static void coreMath(){
        dischargeStart();chargingIntegral();tailCapacity();
        close(Core.remainingMah(5040123),5040.123);close(Core.remainingMah(0),0);
        for(long value:new long[]{Long.MIN_VALUE,Integer.MIN_VALUE,-1,Long.MAX_VALUE})missing(Core.remainingMah(value));
        close(Core.levelPercentage(42,50),84);close(Core.levelPercentage(0,100),0);
        missing(Core.levelPercentage(101,100));missing(Core.levelPercentage(-1,100));missing(Core.levelPercentage(0,0));

        Core.Reading unknown=new Core.Reading();unknown.cellCount=0;
        Core.applySystem(unknown,8200,1000000,30);
        close(unknown.displayVoltage(),8200);close(unknown.chargingCurrent(),1000);
        missing(unknown.voltage());missing(unknown.power());missing(unknown.cell1);missing(unknown.cell2);

        Core.Reading known=new Core.Reading();known.cellCount=2;
        Core.applySystem(known,8200,1000000,30);
        close(known.displayVoltage(),4100);close(known.power(),8.2);

        Core.Reading one=reading(1),two=reading(2);
        close(one.compensatedCurrent(),-1000);close(one.power(),-4);
        close(two.compensatedCurrent(),-2000);close(two.power(),-8);
        two.doubleCellCurrent=false;
        close(two.compensatedCurrent(),-1000);close(two.power(),-8);
        two.rm=Double.NaN;two.pct=Double.NaN;close(two.power(),-8);
        two.current=-1000;close(two.power(),8);
        two.vmin=Double.NaN;missing(two.power());
        one.current=Double.NaN;missing(one.power());missing(reading(0).power());

        close(Core.dischargeEnergyMwh(3900,4100,100),400);
        close(Core.averagePower(400,3600000),.4);close(Core.averagePower(400,60000),24);
        close(Core.dischargeEnergyMwh(3900,4100,0),0);
        missing(Core.dischargeEnergyMwh(Double.NaN,4100,100));
        missing(Core.dischargeEnergyMwh(3900,4100,-1));missing(Core.averagePower(400,0));

        Core.Sampling sampling=new Core.Sampling();sampling.expected=sampling.fastMs=1000;
        check(sampling.maxGap()>1500);sampling.fastMs=0;close(sampling.maxGap(),1500);
        Core.Cadence cadence=new Core.Cadence(2000);cadence.configure(500,0);close(cadence.next,0);
        cadence.sampled(0);close(cadence.next,500);check(!cadence.due(499)&&cadence.due(500));
        cadence.sampled(500);cadence.configure(1100,600);close(cadence.next,1600);close(cadence.interval,1100);
    }

    static boolean resume(String saved,String boot,String kind,boolean wasFast,boolean online,boolean fast,long end,long now){
        return Core.resumeSession(saved,boot,kind,wasFast,online,fast,1000,end,now);
    }

    static void sessionRecovery(){
        Core.Sampling longSleep=new Core.Sampling();longSleep.restoreExpected(120*60000L);
        check(longSleep.expected==120*60000L&&longSleep.maxGap()==180*60000L);
        close(new Core.Depletion().consume(5000,4900,100*60000L,longSleep.maxGap()),100);
        check(!Core.finite(new Core.Depletion().consume(5000,4900,181*60000L,longSleep.maxGap())));
        longSleep.restoreExpected(Long.MAX_VALUE);check(longSleep.expected==120*60000L);
        longSleep.restoreExpected(-1);check(longSleep.expected==1000);

        check(Core.sameBoot("boot-a","boot-a"));
        check(!Core.sameBoot("boot-a","boot-b")&&!Core.sameBoot("1","boot-a")&&!Core.sameBoot("",""));

        check(resume("boot-a","boot-a","discharge",false,false,false,2000,3600000));
        check(resume("boot-a","boot-a","charge",false,true,false,2000,2300));
        check(resume("boot-a","boot-a","discharge",true,true,true,2000,2300));
        check(resume("boot-a","boot-b","discharge",false,false,false,2000,500));
        check(resume("boot-a","boot-b","charge",false,true,false,2000,500));
        check(!resume("boot-a","boot-b","charge",false,false,false,2000,500));
        check(!resume("boot-a","boot-b","discharge",true,false,true,2000,500));
        check(!resume("boot-a","boot-a","discharge",false,true,false,2000,2300));
        check(!resume("boot-a","boot-a","charge",false,false,false,2000,2300));
        check(!resume("boot-a","boot-a","discharge",true,false,false,2000,2300));
        check(!resume("boot-a","boot-a","discharge",false,false,true,2000,2300));
        check(!resume("boot-a","boot-a","discharge",false,false,false,2000,1999));
        check(!resume("boot-a","boot-a","discharge",false,false,false,999,2300));
        check(!resume(null,null,"discharge",false,false,false,2000,2300));

        Core.Reading bootReading=new Core.Reading();bootReading.elapsed=500;bootReading.wall=12000;
        long start=Core.rebaseSessionStart(1000,2000,9000,bootReading);
        check(bootReading.elapsed-start==(2000-1000)+(12000-9000));
        check(Core.resumeSession("boot-b","boot-b","discharge",false,false,false,start,500,600));
        bootReading.wall=7000;
        check(bootReading.elapsed-Core.rebaseSessionStart(1000,2000,9000,bootReading)==(2000-1000)+bootReading.elapsed);

        check(Core.resumableStop("service_updated")&&Core.resumableStop("framework_restarted"));
        for(String reason:new String[]{"recording_stopped","app_uninstalled","plugged","unplugged","full_tail_confirmed","fast_stopped"})
            check(!Core.resumableStop(reason));

        Core.Depletion before=new Core.Depletion();close(before.consume(5000,5010,1000),0);
        Core.Depletion after=new Core.Depletion();after.restore(before.checkpoint());
        close(after.consume(5010,5005,1000),0);close(after.consume(5005,4998,1000),2);
        after.restore(Double.NaN);close(after.consume(5000,4999,1000),1);
        after.restore(20);close(after.consume(5000,4999,1000),1);
    }

    static void recordFilter(){
        check(RecordFilter.where(true,30,0,0,0).isEmpty());
        try{RecordFilter.where(false,30,4,0,0);throw new AssertionError();}catch(IllegalArgumentException expected){}
        try{RecordFilter.where(false,30,-1,0,0);throw new AssertionError();}catch(IllegalArgumentException expected){}
    }

    static void batteryDetailsAndProtocols(){
        String[] reorderedHeader={"","charge_type","batt_qmax","wired_online"};
        equal(ChargingLog.fields(reorderedHeader,new String[]{"","15","6000","1"}).get("charge_type"),"15");
        equal(ChargingLog.fields(reorderedHeader,new String[]{"","15"}).get("charge_type"),null);

        check(BatteryService.chargingProtocolName(0)!=null&&BatteryService.chargingProtocolName(15)!=null);
        equal(BatteryService.chargingProtocolName(-1),null);
        equal(BatteryService.chargingProtocolName(16),null);
        equal(BatteryService.inputCurrentVote(0,9000),null);
        equal(BatteryService.inputCurrentVote(8,5401),OplusVotes.Node.PPS_CURR);
        equal(BatteryService.inputCurrentVote(13,Double.NaN),OplusVotes.Node.VOOC_CURR);
        equal(BatteryService.inputCurrentVote(14,0),OplusVotes.Node.VOOC_CURR);
        equal(BatteryService.inputCurrentVote(15,9000),OplusVotes.Node.UFCS_CURR);
        equal(BatteryService.inputCurrentVote(15,5400),OplusVotes.Node.WIRED_ICL);
        equal(BatteryService.inputCurrentVote(6,9000),OplusVotes.Node.WIRED_ICL);

        equal(BatteryDetails.termVoltage("GAUGE_TERM_VOLTAGE: effective=DEBUG_FORCE_CLIENT type=Max v=3150\nOTHER: v=3000"),3150);
        equal(BatteryDetails.termVoltage("GAUGE_TERM_VOLTAGE: effective=DEEP_COUNT_VOTER type=Max v=3060\r\n"),3060);
        for(String bad:new String[]{"GAUGE_SHUTDOWN_VOLTAGE: effective=DEBUG_FORCE_CLIENT type=Max v=3000","GAUGE_TERM_VOLTAGE: voter=TEST v=3150","GAUGE_TERM_VOLTAGE: effective=TEST type=Max v=-1","GAUGE_TERM_VOLTAGE: effective=TEST type=Max v=999999999999","",null})
            equal(BatteryDetails.termVoltage(bad),null);

        List<int[]> table=Arrays.asList(new int[]{3150,1000,7},new int[]{3000,800,3},new int[]{3060,900,5},new int[]{3350,1200,10});
        equal(BatteryDetails.coefficient(table,3100)[0],3060);
        equal(BatteryDetails.coefficient(table,3500)[0],3350);
        equal(BatteryDetails.coefficient(table,2500),null);
        equal(BatteryDetails.coefficient(table,null),null);

        Double raw=BatteryDetails.rawSoh(99,3150,table);
        equal(BatteryDetails.noCompensation(3150,table),false);
        check(raw!=null&&raw<99&&BatteryDetails.rawFcc(6304,raw,3150,table,6500)<6304);
        equal(BatteryDetails.noCompensation(2999,table),true);
        equal(BatteryDetails.rawSoh(99,2999,table),null);
        equal(BatteryDetails.rawFcc(6304,raw,2999,table,6500),null);

        List<int[]> subThree=Arrays.asList(new int[]{2850,400,2},new int[]{3000,800,3});
        equal(BatteryDetails.noCompensation(2900,subThree),false);
        check(BatteryDetails.rawSoh(99,2900,subThree)!=null&&BatteryDetails.rawFccAbove(6500,99,2900,subThree,6500)!=null);
        equal(BatteryDetails.noCompensation(2800,subThree),true);

        equal(BatteryDetails.noCompensation(3000,Collections.singletonList(new int[]{0,0,0})),true);
        equal(BatteryDetails.noCompensation(2850,Arrays.asList(new int[]{2800,0,0},new int[]{3000,500,3})),true);
        equal(BatteryDetails.noCompensation(3150,Collections.emptyList()),false);
        equal(BatteryDetails.rawSoh(98,3150,Collections.emptyList()),null);
        equal(BatteryDetails.rawFcc(6100,98.0,3150,Collections.emptyList(),6500),null);

        List<int[]> fccOnly=Collections.singletonList(new int[]{2900,300,0});
        equal(BatteryDetails.rawSoh(100,2950,fccOnly),100.0);
        equal(BatteryDetails.rawFcc(6200,100.0,2950,fccOnly,6500),5900);

        check(BatteryDetails.rawFccAbove(6500,99,3000,table,6500)!=null);
        check(BatteryDetails.rawFccAbove(6500,100,3000,table,6500)!=null);
        equal(BatteryDetails.rawFccAbove(6499,99,3000,table,6500),null);
        equal(BatteryDetails.rawFcc(6304,93.0,3150,table,6500),5374);
        equal(BatteryDetails.rawFccAbove(6304,100,3150,table,6500,93),null);
        equal(BatteryDetails.rawFccAbove(6500,100,3150,table,6500,93),5569);
    }

    public static void main(String[] args){
        coreMath();
        sessionRecovery();
        recordFilter();
        batteryDetailsAndProtocols();
        System.out.println("CoreRules: capacity/power/integral math, session recovery, record filters and battery details passed");
    }
}
