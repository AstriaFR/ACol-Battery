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
        return control.decide(1000,430,8000,current,owned,restart,stage);
    }

    private static Decision step(ChargingCurrentControl control,long ms,int current,int temp,int mv,boolean owned,boolean restart){
        control.observe(ms,temp,temp,mv,new VoltageLimits(4500,Stage.HIGH_SOC));
        return control.decide(ms,430,5000,current,owned,restart,Stage.HIGH_SOC);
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
        check(step(control,8000,1600,455,4200,true,false).output==1000,"temperature overrides rise");
    }

    public static void main(String[] args){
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
        check(!socRequiresHandoff(true,93)&&!socRequiresHandoff(true,95.99),"early SOC handoff");
        check(socRequiresHandoff(true,96)&&socRequiresHandoff(true,100),"missing SOC handoff");
        check(!socRequiresHandoff(false,96)&&!socRequiresHandoff(true,Double.NaN)
            &&!socRequiresHandoff(true,101),"invalid SOC");
        Decision exact=sample(Stage.HIGH_SOC,2400,380,4550,true,false);
        check(exact.output==2000&&exact.voltageHandoff,"2 A boundary");
        check(sample(Stage.HIGH_SOC,2300,380,4550,true,false).voltageHandoff,"below 2 A");
        check(!sample(Stage.HIGH_SOC,2500,380,4550,true,false).voltageHandoff,"above 2 A");
        check(!sample(Stage.PRIMARY,2400,380,4550,true,false).voltageHandoff,"early stage");
        check(!sample(Stage.HIGH_SOC,2400,445,4300,true,false).voltageHandoff,"thermal limit");
        check(!sample(Stage.HIGH_SOC,1900,380,4300,true,false).voltageHandoff,"low current alone");
        check(!sample(Stage.HIGH_SOC,5000,380,4550,false,false).voltageHandoff,"initial floor");
        check(!sample(Stage.HIGH_SOC,5000,380,4550,true,true).voltageHandoff,"restart floor");
        System.out.println("Charging handoff: SOC, voltage, stage, temperature and startup boundaries passed");
    }
}
