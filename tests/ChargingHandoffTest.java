package cn.astriafr.acobattery.daemon;

import static cn.astriafr.acobattery.daemon.ChargingCurrentControl.*;

/** Pure control decisions. No charger, driver, Android or device filesystem. */
public final class ChargingHandoffTest {
    private static void check(boolean ok,String what){
        if(!ok)throw new AssertionError(what);
    }

    private static Decision sample(Stage stage,int current,int temp,int mv,boolean owned,boolean restart){
        ChargingCurrentControl control=new ChargingCurrentControl();
        control.observe(1000,temp,temp,mv,new VoltageLimits(4570,stage));
        return control.decide(1000,430,8000,current,owned,restart,stage,5000);
    }

    private static Decision step(ChargingCurrentControl control,long ms,int current,int temp,int mv,boolean owned,boolean restart){
        control.observe(ms,temp,temp,mv,new VoltageLimits(4500,Stage.HIGH_SOC));
        return control.decide(ms,430,5000,current,owned,restart,Stage.HIGH_SOC,5000);
    }

    private static Decision primary(ChargingCurrentControl control,long ms,int current,int mv,boolean owned){
        control.observe(ms,380,380,mv,new VoltageLimits(4570,Stage.PRIMARY));
        return control.decide(ms,430,8000,current,owned,false,Stage.PRIMARY,5000);
    }

    private static void primaryStart(){
        ChargingCurrentControl c=new ChargingCurrentControl();
        check(primary(c,0,1000,4200,false).output==2000,"primary starts at 2 A");
        for(int ms:new int[]{1000,2000,3000,4000,4999})
            check(primary(c,ms,2000,4200,true).output==2000,"primary keeps 2 A for 5 s");
        check(primary(c,5000,2000,4200,true).output==2400,"first 400 mA");
        check(primary(c,5500,2400,4200,true).output==2400,"extra event must not accelerate ramp");
        check(primary(c,6000,2400,4200,true).output==2800,"second 400 mA");
        check(primary(c,7000,2800,4540,true).output==2200,"early rapid limit ends the ramp");
    }

    private static void voltageBands(){
        for(Stage stage:Stage.values()){
            VoltageLimits v=new VoltageLimits(4570,stage);
            check(sample(stage,4000,380,v.targetMv,true,false).output==4000,"hold at target "+stage);
            check(sample(stage,4000,380,v.targetMv+4,true,false).output==3900,"fine trim "+stage);
            check(sample(stage,4000,380,v.rapidMv-1,true,false).output==3600,"pre-rapid trim "+stage);
            check(sample(stage,4000,380,v.rapidMv,true,false).output==3400,"rapid boundary "+stage);
            check(sample(stage,4000,380,v.pauseMv-6,true,false).output==3400,"normal rapid step "+stage);
            check(sample(stage,4000,380,v.pauseMv-5,true,false).output==2800,"strong rapid step "+stage);
        }
        ChargingCurrentControl c=new ChargingCurrentControl();
        for(int second=0;second<6;second++)primary(c,second*1000,4000,4500,true);
        for(int second=6;second<=9;second++){
            long now=second*1000L;
            c.observe(now,380,380,4500,new VoltageLimits(4570,Stage.HIGH_SOC));
            Decision d=c.decide(now,430,8000,4000,true,false,Stage.HIGH_SOC,5000);
            check(d.output==(second<9?4000:4200),"stage transition checks new headroom "+second);
        }
    }

    private static void highSocStart(boolean restart){
        ChargingCurrentControl control=new ChargingCurrentControl();
        Decision first=step(control,0,4800,380,4200,restart,restart);
        check(first.output==1000&&!first.voltageHandoff,"high-SOC start");
        for(int ms:new int[]{1000,2000,3000,4000,4999}){
            Decision held=step(control,ms,1000,380,4200,true,false);
            check(held.output==1000&&held.demand==1000&&!held.voltageHandoff,"5 s hold");
        }
        check(step(control,5000,1000,380,4200,true,false).output==1200,"first 200 mA");
        check(step(control,5999,1200,380,4200,true,false).output==1200,"extra event");
        check(step(control,6000,1200,380,4200,true,false).output==1400,"second 200 mA");
        check(step(control,7000,1400,380,4200,true,false).output==1600,"third 200 mA");
        check(step(control,8000,1600,455,4200,true,false).output==1500,"temperature overrides rise");
    }

    private static Decision tick(ChargingCurrentControl c,long ms,int protocol,int temp,int mv,double batteryMa,boolean success){
        c.observe(ms,380,temp,mv,new VoltageLimits(4570,Stage.PRIMARY));
        Decision plan=c.decide(ms,430,8000,protocol,true,false,Stage.PRIMARY,batteryMa);
        if(success)c.applied(plan);
        return plan;
    }

    private static int thermal(ChargingCurrentControl c,long ms,int protocol,int temp,double batteryMa){
        return tick(c,ms,protocol,temp,4100,batteryMa,true).output;
    }

    private static void fixedAndPause(){
        for(int target:new int[]{380,430,450}){
            check(!shouldPause(target+29,target)&&shouldPause(target+30,target),"relative pause");
            check(!canResume(true,target+20,target)&&canResume(true,target+19,target)&&
                !canResume(false,target+19,target),"strict resume with both readings");
        }
        ChargingCurrentControl c=new ChargingCurrentControl();
        check(thermal(c,0,6000,450,6000)==1500,"measured +2");
        check(thermal(c,1000,1500,446,Double.NaN)==1500,"hold until +1.5");
        check(thermal(c,2000,1500,445,Double.NaN)==2500,"second fixed stage");
        c.reset(); // transient protocol loss cannot forget the hold
        check(thermal(c,3000,2500,425,6000)==2500,"-0.5 is not below -0.5");
        check(thermal(c,13000,2500,425,6000)==2500,"no early recovery");
        check(thermal(c,23000,2500,424,6000)==2500,"recovery begins");
        check(thermal(c,33000,2500,424,6000)==2600,"first paced recovery without a probe response");
        c.resetConnection();
        c.resumeThermal();
        check(step(c,0,5000,442,4200,false,true).output==1000,"combined recovery respects voltage restart");
        check(step(c,1000,1000,442,4200,true,false).output==1000,"combined recovery keeps startup hold");
        c.resetConnection();
        c.resumeThermal();
        c.reset();
        check(thermal(c,34000,5000,440,1800)==1500,"first request on resume");
        check(thermal(c,35000,1500,440,1800)==2500,"cool enough for second stage");
        check(tick(c,36000,2500,450,4550,1800,true).output<=1500,"fixed stage competes with voltage");
        c.resetConnection();
        check(tick(c,37000,1200,450,4550,1500,true).output<=1200,"never raise voltage-limited current");
    }

    private static void probeAndFloors(){
        ChargingCurrentControl c=new ChargingCurrentControl();
        thermal(c,0,5000,424,7000);
        thermal(c,500,5000,424,5000);
        check(thermal(c,1000,5000,425,4501)==5000,"no immediate probe step");
        check(thermal(c,10999,5000,425,4501)==5000,"probe waits 10s");
        check(thermal(c,11000,5000,425,4501)==4800,"recent baseline, not peak");
        c.reset();
        check(thermal(c,21000,4800,425,4500)==4800,"10% drop ends probe");
        check(thermal(c,31000,4800,425,6000)==4800,"no second probe");
        check(thermal(c,41000,4800,430,6000)==4800,"target stable");
        check(thermal(c,51000,4800,430,6000)==4800,"target stable again");
        c.resetConnection();
        thermal(c,52000,3100,425,Double.NaN);
        thermal(c,53000,3100,425,4100);
        check(thermal(c,62000,3100,425,4100)==3000,"first positive sample; 3 A floor");
        check(thermal(c,72000,2900,425,4100)==2900,"floor must not raise");
        c.resetConnection();
        thermal(c,73000,2800,445,5000);
        check(thermal(c,82999,2800,445,4500)==2800,"+1.5 waits");
        check(thermal(c,83000,2800,445,4500)==2600,"+1.5 step");
        check(thermal(c,93000,2600,445,4500)==2500,"+1.5 floor");
        check(thermal(c,103000,2300,445,4500)==2300,"+1.5 floor cannot raise");
        c.resetConnection();
        thermal(c,104000,3200,440,5000);
        thermal(c,105000,3200,440,4500);
        check(thermal(c,114999,3200,440,4500)==3200,"forecast +1 waits");
        check(thermal(c,115000,3200,440,4500)==3100,"forecast +1 step");
        check(thermal(c,125000,3100,440,4500)==3000,"forecast +1 floor");
        check(thermal(c,135000,3000,440,4500)==3000,"forecast +1 holds");
    }

    private static void boundedSteps(){
        ChargingCurrentControl c=new ChargingCurrentControl();
        thermal(c,0,6000,435,5000);
        thermal(c,1000,6000,435,4500);
        check(thermal(c,12999,6000,435,4500)==6000,"forecast +0.5 waits 12s");
        check(tick(c,13000,6000,435,4100,4500,false).output==5900,"failed write not counted");
        c.reset(); // same failure cleanup as the daemon
        check(tick(c,13001,6000,435,4550,4500,true).output==5400,"voltage suppresses trim");
        int value=5400;
        for(int i=0;i<10;i++){
            c.reset();
            check(thermal(c,14000+i*12000,value,435,4500)==value-100,"trim "+i);
            value-=100;
        }
        check(thermal(c,134000,value,435,4500)==value,"ten trims only");
        check(thermal(c,146000,value,430,4500)==value,"zero is stable");
        check(thermal(c,147000,value,429,4500)==value,"forecast below zero");
        check(thermal(c,156999,value,429,4500)==value,"recovery waits");
        check(tick(c,157000,value,429,4520,4500,true).output==value,"voltage target blocks recovery");
        for(int i=0;i<10;i++){
            c.reset();
            check(thermal(c,158000+i*10000,value,429,4500)==value+100,"recovery "+i);
            value+=100;
        }
        check(thermal(c,258000,value,420,4500)==value,"ten rises only, no generic boost");
        c.resetConnection();
        thermal(c,260000,value,435,5000);
        thermal(c,261000,value,435,4500);
        check(thermal(c,273000,value,435,4500)==value-100,"new charge resets budgets");
    }

    private static void temperatureSwitch(){
        ChargingCurrentControl hot=new ChargingCurrentControl();
        VoltageLimits limits=new VoltageLimits(4500,Stage.PRIMARY);
        hot.observe(0,480,480,4100,limits);
        Decision thermal=hot.decide(0,430,8000,5000,true,false,Stage.PRIMARY,5000,true);
        check(thermal.output==1500,"temperature control still limits when enabled");
        hot.clearThermalSession();
        hot.observe(2000,480,null,4100,limits);
        hot.decide(2000,430,8000,1500,true,false,Stage.PRIMARY,5000,false);
        hot.observe(5000,480,null,4100,limits);
        Decision disabled=hot.decide(5000,430,8000,1500,true,false,Stage.PRIMARY,5000,false);
        check(disabled.output>1500,"off bypasses fixed limit including missing shell sensor");
        ChargingCurrentControl voltage=new ChargingCurrentControl();
        VoltageLimits high=new VoltageLimits(4500,Stage.HIGH_SOC);
        voltage.observe(0,null,null,4481,high);
        Decision tail=voltage.decide(0,430,8000,2600,true,false,Stage.HIGH_SOC,2600,false);
        check(tail.output<=2200&&tail.voltageHandoff,"off preserves voltage regulation and handoff");
    }

    public static void main(String[] args){
        temperatureSwitch();
        fixedAndPause();
        probeAndFloors();
        boundedSteps();
        primaryStart();
        voltageBands();
        highSocStart(false);
        highSocStart(true);
        ChargingCurrentControl limited=new ChargingCurrentControl();
        for(int ms=0;ms<5000;ms+=1000){
            Decision held=step(limited,ms,1000,380,4481,ms>0,false);
            check(held.output==1000&&!held.voltageHandoff,"initial current alone must not hand off");
        }
        check(step(limited,5000,1000,380,4481,true,false).voltageHandoff,"voltage limit after hold");
        check(sample(Stage.HIGH_SOC,4000,380,4200,true,false).output>=4000,"continuous stage transition");
        check(sample(Stage.PRIMARY,1000,380,4200,false,false).output==2000,"primary stage unchanged");
        check(!socRequiresHandoff(true,93)&&!socRequiresHandoff(true,94.99),"early SOC handoff");
        check(socRequiresHandoff(true,95)&&socRequiresHandoff(true,100),"missing SOC handoff");
        check(!socRequiresHandoff(false,95)&&!socRequiresHandoff(true,Double.NaN)
            &&!socRequiresHandoff(true,101),"invalid SOC");
        Decision exact=sample(Stage.HIGH_SOC,2600,380,4550,true,false);
        check(exact.output==2200&&exact.voltageHandoff,"2.2 A boundary");
        check(sample(Stage.HIGH_SOC,2500,380,4550,true,false).voltageHandoff,"below 2.2 A");
        check(!sample(Stage.HIGH_SOC,2700,380,4550,true,false).voltageHandoff,"above 2.2 A");
        check(!sample(Stage.PRIMARY,2400,380,4550,true,false).voltageHandoff,"early stage");
        check(!sample(Stage.HIGH_SOC,2400,445,4300,true,false).voltageHandoff,"thermal limit");
        check(!sample(Stage.HIGH_SOC,1900,380,4300,true,false).voltageHandoff,"low current alone");
        check(!sample(Stage.HIGH_SOC,5000,380,4550,false,false).voltageHandoff,"initial floor");
        check(!sample(Stage.HIGH_SOC,5000,380,4550,true,true).voltageHandoff,"restart floor");
        System.out.println("Charging: relative pause, thermal steps, budgets, handoff and startup passed");
    }
}
