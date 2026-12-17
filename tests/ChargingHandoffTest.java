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
        Decision plan=control.decide(ms,430,5000,current,owned,restart,Stage.HIGH_SOC,5000);
        if(!plan.voltageHandoff)control.applied(plan,ms);
        return plan;
    }

    private static Decision primary(ChargingCurrentControl control,long ms,int current,int mv,boolean owned){
        control.observe(ms,380,380,mv,new VoltageLimits(4570,Stage.PRIMARY));
        Decision plan=control.decide(ms,430,8000,current,owned,false,Stage.PRIMARY,5000);
        control.applied(plan,ms);
        return plan;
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

    private static void startupHold(){
        for(Stage stage:Stage.values())for(int initial:new int[]{1000,2000,3200,5000}){
            ChargingCurrentControl c=new ChargingCurrentControl();
            VoltageLimits limits=new VoltageLimits(4570,stage);
            int start=stage==Stage.PRIMARY?2000:1000;
            c.observe(0,380,380,4200,limits);
            Decision first=c.decide(0,430,8000,initial,false,false,stage,1000);
            check(first.output==start&&first.demand==start,"initial vote "+initial+" "+stage);
            c.applied(first,350); // write latency must not consume the hold
            for(int ms:new int[]{1000,1500,2000,3000,4000,5000,5349,5350}){
                c.observe(ms,380,380,ms==1000?4470:4200,limits);
                Decision d=c.decide(ms,430,8000,start,true,false,stage,5000);
                // The 4470 mV sample crossed both stages' half-rise thresholds during the hold.
                int expected=ms<5350?start:start+(stage==Stage.PRIMARY?200:100);
                check(d.output==expected&&d.demand==expected&&!d.voltageHandoff,"write-relative hold "+stage+" "+ms);
                c.applied(d,ms);
            }
        }
        ChargingCurrentControl c=new ChargingCurrentControl();
        primary(c,0,5000,4310,false);
        primary(c,1000,2000,4310,true);
        for(int ms:new int[]{2000,3000,4000,4999,5000}){
            Decision d=step(c,ms,2000,380,4310,true,false);
            check(d.output==(ms<5000?2000:2200),"stage change preserves original hold "+ms);
        }
        c.resetConnection();
        step(c,0,5000,380,4481,false,false);
        check(!step(c,3200,1000,380,4481,true,false).voltageHandoff,"delayed poll during hold");
        check(step(c,5000,1000,380,4481,true,false).voltageHandoff,"handoff after delayed poll");
        c.resetConnection();
        primary(c,0,5000,4200,false);
        int reduced=primary(c,1000,2000,4540,true).output;
        check(reduced==1400,"voltage protection during hold");
        check(primary(c,4000,reduced,4200,true).output==reduced,"no early rebound after reduction");
        c.resetConnection();
        primary(c,0,5000,4200,false);
        check(thermal(c,1000,2000,455,2000)==2000,"thermal protection during hold");
        check(thermal(c,2000,2000,440,2000)==2000,"fixed recovery cannot raise during hold");
        c.resetConnection();
        c.observe(0,380,380,4200,new VoltageLimits(4570,Stage.PRIMARY));
        check(c.decide(0,430,1600,5000,false,false,Stage.PRIMARY,1000).output==1600,"user ceiling");
    }

    private static void startupHalfRise(){
        for(int limit:new int[]{4450,4570})for(Stage stage:Stage.values()){
            ChargingCurrentControl c=new ChargingCurrentControl();
            VoltageLimits limits=new VoltageLimits(limit,stage);
            int threshold=limit-(stage==Stage.PRIMARY?150:120);
            int step=stage==Stage.PRIMARY?400:200;
            int start=stage==Stage.PRIMARY?2000:1000;
            int current=5000;
            for(int s=0;s<=8;s++){
                int mv=s==6?threshold:s==7?threshold+1:threshold-1;
                long ms=s*1000L;
                c.observe(ms,380,380,mv,limits);
                Decision d=c.decide(ms,430,8000,current,s>0,false,stage,current);
                int expected=s<5?start:start+step+(s-5)*step/2;
                check(d.demand==expected&&d.output==expected,"half rise "+limit+" "+stage+" second "+s);
                c.applied(d,ms);
                current=d.output;
            }
            // The tighter voltage band must not restore the full rise before reaching the target.
            int near=limits.rampEndMv;
            for(int s=9;s<=14;s++){
                long ms=s*1000L;
                c.observe(ms,380,380,near,limits);
                Decision d=c.decide(ms,430,8000,current,true,false,stage,current);
                check(d.output-current<=step/2,"startup voltage feedback cap "+stage);
                c.applied(d,ms);
                current=d.output;
            }
        }
        ChargingCurrentControl c=new ChargingCurrentControl();
        for(int s=0;s<=5;s++){
            Decision d=primary(c,s*1000L,2000,4440,s>0);
            check(d.output==(s<5?2000:2200),"primary crossing in hold");
        }
        c.observe(6000,380,380,4440,new VoltageLimits(4570,Stage.HIGH_SOC));
        Decision late=c.decide(6000,430,8000,2200,true,false,Stage.HIGH_SOC,2200);
        check(late.output==2400,"late stage uses its own threshold");
        c.resetConnection();
        for(int s=0;s<=5;s++){
            Decision d=primary(c,s*1000L,2000,4419,s>0);
            check(d.output==(s<5?2000:2400),"new connection starts below threshold");
        }
    }

    private static void startupRampEnd(){
        for(Stage stage:Stage.values())for(int offset:new int[]{-1,0,1}){
            ChargingCurrentControl c=new ChargingCurrentControl();
            VoltageLimits limits=new VoltageLimits(4570,stage);
            int mv=limits.rampEndMv+offset;
            int start=stage==Stage.PRIMARY?2000:1000;
            int halfStep=stage==Stage.PRIMARY?200:100;
            int current=5000;
            for(int s=0;s<=6;s++){
                long now=s*1000L;
                c.observe(now,380,380,mv,limits);
                Decision d=c.decide(now,430,8000,current,s>0,false,stage,current);
                int increase=offset<0?Math.max(0,s-4)*halfStep:(s>=5?100:0);
                check(d.output==start+increase,"ramp end "+stage+" "+mv+" at "+s);
                c.applied(d,now);
                current=d.output;
            }
        }
    }

    private static void voltageBands(){
        for(Stage stage:Stage.values()){
            VoltageLimits v=new VoltageLimits(4570,stage);
            check(sample(stage,4000,380,v.targetMv,true,false).output==4000,"hold at target "+stage);
            check(sample(stage,4000,380,v.targetMv+4,true,false).output==3900,"fine trim "+stage);
            check(sample(stage,4000,380,v.rapidMv-1,true,false).output==3900,"pre-rapid trim "+stage);
            check(sample(stage,4000,380,v.rapidMv,true,false).output==3400,"rapid boundary "+stage);
            check(sample(stage,4000,380,v.strongMv-1,true,false).output==3400,"normal rapid step "+stage);
            check(sample(stage,4000,380,v.strongMv,true,false).output==2800,"strong rapid step "+stage);
            check(sample(stage,4000,380,v.pauseMv-1,true,false).output==2800,"before pause "+stage);
        }
        ChargingCurrentControl c=new ChargingCurrentControl();
        for(int second=0;second<6;second++)primary(c,second*1000,4000,4500,true);
        for(int second=6;second<=9;second++){
            long now=second*1000L;
            c.observe(now,380,380,4500,new VoltageLimits(4570,Stage.HIGH_SOC));
            Decision d=c.decide(now,430,8000,4000,true,false,Stage.HIGH_SOC,5000);
            check(d.output==(second<9?4000:4100),"stage transition checks new headroom "+second);
        }
    }

    private static void checkFeedback(VoltageLimits limits,int mv,int firstSecond,int interval,int step){
        ChargingCurrentControl c=new ChargingCurrentControl();
        int current=5000,expected=current;
        for(int ms=0;ms<=12000;ms+=500){
            c.observe(ms,380,380,mv,limits);
            Decision d=c.decide(ms,430,8000,current,true,false,limits.stage,current);
            if(ms>=firstSecond*1000&&(ms-firstSecond*1000)%(interval*1000)==0)expected+=step;
            check(d.output==expected&&d.demand==expected,"feedback "+limits.stage+" "+mv+" mV at "+ms+" ms: "+d.output);
            c.applied(d,ms);
            current=d.output;
        }
    }

    private static void voltageCadence(){
        for(Stage stage:Stage.values())for(boolean raised:new boolean[]{false,true}){
            VoltageLimits v=new VoltageLimits(4570,stage,raised);
            checkFeedback(v,v.rampEndMv-1,3,1,100);
            checkFeedback(v,v.rampEndMv,3,2,100);
            checkFeedback(v,v.targetMv-16,3,2,100);
            checkFeedback(v,v.targetMv-15,6,6,100);
            checkFeedback(v,v.targetMv+9,0,6,-100);
            if(v.targetMv+10<v.rapidMv)checkFeedback(v,v.targetMv+10,0,1,-100);
        }
    }

    private static Decision voltageTick(ChargingCurrentControl c,long ms,Stage stage,int mv,int temp){
        c.observe(ms,temp,temp,mv,new VoltageLimits(4570,stage));
        Decision plan=c.decide(ms,430,8000,5000,true,false,stage,5000);
        check(!plan.voltageHandoff,"unexpected handoff");
        c.applied(plan,ms);
        return plan;
    }

    private static void sustainedVoltageControl(){
        for(Stage stage:Stage.values()){
            ChargingCurrentControl c=new ChargingCurrentControl();
            boolean primary=stage==Stage.PRIMARY;
            int target=primary?4520:4530;
            for(int s=0;s<30;s++)voltageTick(c,s*1000L,stage,target,380);
            voltageTick(c,29999,stage,target,380);
            check(c.activeLimits().targetMv==target,"no early raise "+stage);
            voltageTick(c,30000,stage,target,380);
            VoltageLimits raised=c.activeLimits();
            check(raised.targetMv==target+10&&raised.rapidMv==(primary?4545:4555)
                &&raised.strongMv==(primary?4555:4560),"raised thresholds "+stage);
            check(raised.halfRiseMv==(primary?4420:4450)&&raised.rampEndMv==(primary?4470:4490)
                &&!raised.shouldPause(4569)&&raised.shouldPause(4570),"startup and pause unchanged "+stage);
            int before=0;
            for(long ms=31000;ms<=63000;ms+=1000)before=voltageTick(c,ms,stage,raised.targetMv,380).output;
            check(c.activeLimits().targetMv==target+10,"raise once "+stage);
            Decision rapid=voltageTick(c,64000,stage,raised.rapidMv,380);
            check(rapid.output==before-600,"raised rapid "+stage+" output="+rapid.output);
            Decision strong=voltageTick(c,65000,stage,raised.strongMv,380);
            check(strong.output==rapid.output-1200,"raised strong "+stage+" output="+strong.output);
            Stage other=primary?Stage.HIGH_SOC:Stage.PRIMARY;
            voltageTick(c,66000,other,4200,380);
            check(c.activeLimits().targetMv==(primary?4540:4530),"raised after stage change "+stage);
            c.reset();
            VoltageLimits resumed=c.observe(67000,380,380,4200,new VoltageLimits(4500,other));
            check(resumed.targetMv==(primary?4470:4460),"raised through pause, relative to current limit");
            c.resetConnection();
            voltageTick(c,68000,other,4200,380);
            check(!c.activeLimits().raised,"unplug clears raise");
        }

        ChargingCurrentControl c=new ChargingCurrentControl();
        for(int s=0;s<30;s++)voltageTick(c,s*1000L,Stage.PRIMARY,4520,380);
        voltageTick(c,30000,Stage.PRIMARY,4520,450);
        check(!c.activeLimits().raised,"thermal control interrupts timer");
        c.resetConnection();
        for(int s=0;s<30;s++)voltageTick(c,s*1000L,Stage.PRIMARY,4520,380);
        Decision hot=voltageTick(c,30000,Stage.PRIMARY,4526,455);
        check(hot.output==2000&&!c.activeLimits().raised,"thermal override beats a simultaneous voltage reduction");
        c.resetConnection();
        for(int s=0;s<25;s++)voltageTick(c,s*1000L,Stage.PRIMARY,4520,380);
        for(int s=25;s<30;s++)voltageTick(c,s*1000L,Stage.PRIMARY,4200,380);
        for(int s=30;s<60;s++)voltageTick(c,s*1000L,Stage.PRIMARY,4520,380);
        check(!c.activeLimits().raised,"voltage intervals do not accumulate across a rise");
        voltageTick(c,60000,Stage.PRIMARY,4520,380);
        check(c.activeLimits().raised,"fresh interval after a rise");
        c.resetConnection();
        for(int s=0;s<30;s++)voltageTick(c,s*1000L,Stage.PRIMARY,4520,380);
        voltageTick(c,33000,Stage.PRIMARY,4520,380);
        check(!c.activeLimits().raised,"sampling gap interrupts timer");
        for(int s=34;s<63;s++)voltageTick(c,s*1000L,Stage.PRIMARY,4520,380);
        check(!c.activeLimits().raised,"new interval must be complete");
        voltageTick(c,63000,Stage.PRIMARY,4520,380);
        check(c.activeLimits().raised,"fresh continuous interval after gap");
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
        check(step(control,8000,1600,455,4200,true,false).output<=2000,"temperature caps rise");
    }

    private static Decision tick(ChargingCurrentControl c,long ms,int protocol,int temp,int mv,double batteryMa,boolean success){
        c.observe(ms,380,temp,mv,new VoltageLimits(4570,Stage.PRIMARY));
        Decision plan=c.decide(ms,430,8000,protocol,true,false,Stage.PRIMARY,batteryMa);
        if(success)c.applied(plan,ms);
        return plan;
    }

    private static int thermal(ChargingCurrentControl c,long ms,int protocol,int temp,double batteryMa){
        return tick(c,ms,protocol,temp,4100,batteryMa,true).output;
    }

    private static void hotFirstTakeover(){
        for(Stage stage:Stage.values()){
            ChargingCurrentControl c=new ChargingCurrentControl();
            VoltageLimits limits=new VoltageLimits(4570,stage);
            int start=stage==Stage.PRIMARY?2000:1000;
            int step=stage==Stage.PRIMARY?400:200;
            int current=5000;
            for(int ms:new int[]{0,1000,2000,3000,4000,5000,5249,5250,5500,6249,6250}){
                int temperature=ms==0?455:445;
                c.observe(ms,temperature,temperature,4200,limits);
                Decision d=c.decide(ms,430,8000,current,ms>0,false,stage,current);
                int expected=start+(ms<5250?0:ms<6250?step:2*step);
                check(d.output==expected&&d.demand==expected&&!d.voltageHandoff,
                    "hot first takeover "+stage+" "+ms+" output="+d.output);
                c.applied(d,ms==0?250:ms);
                current=d.output;
            }
        }
        ChargingCurrentControl c=new ChargingCurrentControl();
        c.resumeThermal();
        check(step(c,0,5000,440,4200,false,false).output==2000,"thermal-only resume remains at 2 A");
        check(step(c,1000,2000,440,4200,true,false).output==3000,"thermal-only second stage");
    }

    private static void fixedAndPause(){
        for(int target:new int[]{380,430,450}){
            check(!shouldPause(target+29,target)&&shouldPause(target+30,target),"relative pause");
            check(!canResume(true,target+25,target)&&canResume(true,target+24,target)&&
                !canResume(false,target+24,target),"strict resume with both readings");
        }
        ChargingCurrentControl c=new ChargingCurrentControl();
        check(thermal(c,0,6000,454,6000)==6000,"below measured +2.5");
        check(thermal(c,1000,6000,455,6000)==2000,"measured +2.5");
        check(thermal(c,2000,2000,446,Double.NaN)==2000,"hold until +1.5");
        check(thermal(c,3000,2000,445,Double.NaN)==3000,"second fixed stage");
        c.reset(); // transient protocol loss cannot forget the hold
        check(thermal(c,4000,3000,430,6000)==3000,"zero is not below zero");
        check(thermal(c,14000,3000,430,6000)==3000,"no early recovery");
        check(thermal(c,15000,3000,429,5401)==3000,"unresolved probe after fixed stage");
        check(thermal(c,23000,3000,429,5401)==3000,"fixed output is not a measured drop");
        check(thermal(c,24000,3000,429,5400)==3000,"10% response enables recovery");
        check(thermal(c,31999,3000,429,5400)==3000,"recovery waits 8 s");
        check(thermal(c,32000,3000,429,5400)==3100,"paced recovery from fixed stage");
        c.resetConnection();
        c.resumeThermal();
        check(step(c,0,5000,442,4200,false,true).output==1000,"combined recovery respects voltage restart");
        check(step(c,1000,1000,442,4200,true,false).output==1000,"combined recovery keeps startup hold");
        c.resetConnection();
        c.resumeThermal();
        c.reset();
        check(thermal(c,34000,5000,440,1800)==2000,"first request on resume");
        check(thermal(c,35000,2000,440,1800)==3000,"cool enough for second stage");
        check(tick(c,36000,3000,455,4550,1800,true).output<=2000,"fixed stage competes with voltage");
        c.resetConnection();
        check(tick(c,37000,1200,455,4550,1500,true).output<=1200,"never raise voltage-limited current");
    }

    private static int limited(ChargingCurrentControl c,long now,int maximum,int current,int temp,double gauge){
        c.observe(now,temp,380,4100,new VoltageLimits(4570,Stage.PRIMARY));
        Decision d=c.decide(now,430,maximum,current,true,false,Stage.PRIMARY,gauge);
        c.applied(d,now);
        return d.output;
    }

    private static void probeAndFloors(){
        ChargingCurrentControl c=new ChargingCurrentControl();
        thermal(c,0,5000,419,7000);
        thermal(c,500,5000,419,5000);
        check(thermal(c,1000,5000,420,4501)==5000,"no immediate probe step");
        check(thermal(c,6999,5000,420,4501)==5000,"probe waits 6 s");
        check(thermal(c,7000,5000,420,4501)==4800,"recent baseline, not peak");
        c.reset();
        check(thermal(c,13000,4800,420,4500)==4800,"10% drop ends probe");
        check(thermal(c,19000,4800,420,6000)==4800,"no second probe");
        c.reset(); // isolate the exact forecast boundary from the upward raw-temperature trend
        check(thermal(c,20000,4800,430,6000)==4800,"zero starts trim");
        check(thermal(c,28000,4800,430,6000)==4700,"zero trims");
        check(thermal(c,36000,4700,420,6000)==4700,"never reached +0.5");
        check(thermal(c,44000,4700,420,6000)==4700,"no rise before warm");
        c.resetConnection();
        thermal(c,0,3100,445,5000);
        check(thermal(c,7999,3100,445,4500)==3100,"+1.5 waits");
        check(thermal(c,8000,3100,445,4500)==3000,"+1.5 step");
        check(thermal(c,16000,3000,445,4500)==3000,"+1.5 floor");
        check(thermal(c,24000,2300,445,4500)==2300,"+1.5 floor cannot raise");
        for(int max:new int[]{3900,4000,4100,8000}){
            int floor=max<=4000?3000:4000;
            c.resetConnection();
            limited(c,0,max,floor+100,440,5000);
            limited(c,1000,max,floor+100,440,4500);
            check(limited(c,12999,max,floor+100,440,4500)==floor+100,"+1 waits "+max);
            check(limited(c,13000,max,floor+100,440,4500)==floor,"+1 step "+max);
            check(limited(c,25000,max,floor,440,4500)==floor,"+1 floor "+max);
            c.resetConnection();
            limited(c,0,max,floor+100,439,5000);
            limited(c,1000,max,floor+100,439,4500);
            check(limited(c,9000,max,floor+100,439,4500)==floor,"trim step "+max);
            check(limited(c,17000,max,floor,439,4500)==floor,"trim floor "+max);
            c.resetConnection();
            limited(c,0,max,floor+100,420,Double.NaN);
            limited(c,1000,max,floor+100,420,5000);
            check(limited(c,6000,max,floor+100,420,5000)==floor,"probe floor "+max);
            check(limited(c,12000,max,floor-100,420,5000)==floor-100,"floor never raises "+max);
        }
    }

    private static void probeFloorRecovery(){
        for(int initial:new int[]{3900,4000,4200}){
            ChargingCurrentControl c=new ChargingCurrentControl();
            int floor=Math.min(initial,4000);
            int current=initial;
            for(int s=0;s<=25;s++){
                current=thermal(c,s*1000L,current,420,current);
                check(current==(s<6?initial:floor),"probe lower bound "+initial+" at "+s);
            }
            // A reached floor is neither a 10% gauge response nor a new rise condition.
            for(int s=26;s<=50;s++)
                check(thermal(c,s*1000L,current,410,current)==floor,"no probe-only rise "+initial);
            check(thermal(c,51000,current,435,initial*0.9)==floor,"10% drop");
            c.reset();
            check(thermal(c,52000,current,429,initial)==floor,"warm then cool");
            check(thermal(c,60000,current,429,initial)==floor+100,"normal recovery after probe");
        }
        ChargingCurrentControl c=new ChargingCurrentControl();
        thermal(c,0,4200,420,4200);
        check(tick(c,6000,4200,420,4100,4200,false).output==4000,"attempted floor write");
        c.reset();
        check(thermal(c,7000,4200,420,4200)==4000,"failed write cannot end the probe");
    }

    private static void boundedSteps(){
        ChargingCurrentControl c=new ChargingCurrentControl();
        thermal(c,0,6000,435,5000);
        thermal(c,1000,6000,435,4500);
        check(thermal(c,8999,6000,435,4500)==6000,"forecast +0.5 waits 8s");
        check(tick(c,9000,6000,435,4100,4500,false).output==5900,"failed write not counted");
        c.reset(); // same failure cleanup as the daemon
        check(tick(c,9001,6000,435,4549,4500,true).output==5400,"voltage suppresses trim");
        int value=5400;
        for(int i=0;i<10;i++){
            c.reset();
            check(thermal(c,10000+i*8000,value,435,4500)==value-100,"trim "+i);
            value-=100;
        }
        check(thermal(c,90000,value,435,4500)==value,"ten trims only");
        check(thermal(c,98000,value,430,4500)==value,"zero is now stable");
        check(thermal(c,99000,value,429,4500)==value,"forecast below zero");
        check(thermal(c,106999,value,429,4500)==value,"recovery waits");
        check(tick(c,107000,value,429,4520,4500,true).output==value,"voltage target blocks recovery");
        for(int i=0;i<10;i++){
            c.reset();
            check(thermal(c,108000+i*8000,value,429,4500)==value+100,"recovery "+i);
            value+=100;
        }
        check(thermal(c,188000,value,420,4500)==value,"ten rises only, no generic boost");
        c.clearThermalSession();
        thermal(c,190000,value,435,4500);
        check(thermal(c,198000,value,435,4500)==value,"toggle cannot replenish trims");
        thermal(c,200000,value,429,4500);
        check(thermal(c,208000,value,429,4500)==value,"toggle cannot replenish rises");
        c.resetConnection();
        thermal(c,210000,value,435,5000);
        thermal(c,211000,value,435,4500);
        check(thermal(c,219000,value,435,4500)==value-100,"new charge resets budgets");
    }

    private static void startupNearTarget(){
        for(Stage stage:Stage.values()){
            ChargingCurrentControl c=new ChargingCurrentControl();
            VoltageLimits limits=new VoltageLimits(4500,stage);
            int current=1000;
            for(int s=0;s<=180;s++){
                int t=425-s/6;
                c.observe(s*1000L,t,t,4350,limits);
                Decision d=c.decide(s*1000L,430,5000,current,s>0,false,stage,current);
                int start=stage==Stage.HIGH_SOC?1000:2000;
                // At 4350 mV only the primary stage has reached its half-rise threshold.
                int probeStart=5+(5000-start)/200;
                int max=5000-Math.min(3,Math.max(0,s-probeStart)/6)*200;
                check(d.output==Math.min(max,start+Math.max(0,s-4)*200)&&!d.voltageHandoff,
                    "startup near target "+stage+" second "+s);
                c.applied(d,s*1000L);
                current=d.output;
            }
        }

        // A single initial crossing survives cooling during startup; compare at full current.
        ChargingCurrentControl brief=new ChargingCurrentControl();
        int requested=5000;
        for(int s=0;s<=20;s++){
            brief.observe(s*1000L,380,s==0?420:400,4100,new VoltageLimits(4570,Stage.PRIMARY));
            Decision d=brief.decide(s*1000L,430,5000,requested,s>0,false,Stage.PRIMARY,requested);
            if(s>=12)check(d.output==(s<19?5000:4800),"brief startup crossing "+s);
            brief.applied(d,s*1000L);
            requested=d.output;
        }
        // Allow a real probe after the ramp instead of counting the startup samples.
        ChargingCurrentControl c=new ChargingCurrentControl();
        int current=1000;
        for(int s=0;s<=35;s++){
            c.observe(s*1000L,425,425,4350,new VoltageLimits(4500,Stage.HIGH_SOC));
            Decision d=c.decide(s*1000L,430,5000,current,s>0,false,Stage.HIGH_SOC,current);
            if(s>=24)check(d.output==(s<31?5000:4800),"probe after completed ramp "+s);
            c.applied(d,s*1000L);
            current=d.output;
        }
        c.resetConnection();
        step(c,0,1000,425,4350,false,false);
        check(step(c,1000,1000,445,4350,true,false).output==1000,"hot hold during startup");
        for(int s=2;s<=60;s++){
            Decision d=step(c,s*1000L,1000,390,4350,true,false);
            if(d.output>1000)break;
            check(s<60,"cooling after a transient hot reading must resume startup");
        }
        c.resetConnection();
        for(int s=0;s<5;s++)step(c,s*1000L,1000,425,4350,s>0,false);
        check(step(c,5000,1000,425,4485,true,false).voltageHandoff,"voltage still takes priority");
    }

    private static void temperatureSwitch(){
        ChargingCurrentControl hot=new ChargingCurrentControl();
        VoltageLimits limits=new VoltageLimits(4500,Stage.PRIMARY);
        hot.observe(0,480,480,4100,limits);
        Decision thermal=hot.decide(0,430,8000,5000,true,false,Stage.PRIMARY,5000,true);
        check(thermal.output==2000,"temperature control still limits when enabled");
        hot.clearThermalSession();
        hot.observe(2000,480,null,4100,limits);
        hot.decide(2000,430,8000,2000,true,false,Stage.PRIMARY,5000,false);
        hot.observe(5000,480,null,4100,limits);
        Decision disabled=hot.decide(5000,430,8000,2000,true,false,Stage.PRIMARY,5000,false);
        check(disabled.output>2000,"off bypasses fixed limit including missing shell sensor");
        ChargingCurrentControl voltage=new ChargingCurrentControl();
        VoltageLimits high=new VoltageLimits(4500,Stage.HIGH_SOC);
        voltage.observe(0,null,null,4481,high);
        Decision tail=voltage.decide(0,430,8000,2600,true,false,Stage.HIGH_SOC,2600,false);
        check(tail.output==2000&&tail.voltageHandoff,"off preserves voltage regulation and handoff");
    }

    public static void main(String[] args){
        startupNearTarget();
        temperatureSwitch();
        hotFirstTakeover();
        fixedAndPause();
        probeAndFloors();
        probeFloorRecovery();
        boundedSteps();
        primaryStart();
        startupHold();
        startupHalfRise();
        startupRampEnd();
        voltageBands();
        voltageCadence();
        sustainedVoltageControl();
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
        for(Handoff rule:Handoff.values()){
            check(!rule.bySoc(true,95,false)&&rule.bySoc(true,95.01,false)&&rule.bySoc(true,96,false),
                "initial SOC limit "+rule);
            int soc=rule==Handoff.NORMAL?96:99;
            check(!rule.bySoc(true,soc-0.01,true)&&rule.bySoc(true,soc,true)&&rule.bySoc(true,100,true),
                "active SOC limit "+rule);
            check(!rule.bySoc(false,99,true)&&!rule.bySoc(true,Double.NaN,true)&&!rule.bySoc(true,101,false),
                "invalid SOC");
        }
        check(Handoff.at(350)==Handoff.WARM&&Handoff.at(349)==Handoff.NORMAL,"35 C boundary");
        check(!Handoff.at(350).bySoc(true,97,true)&&Handoff.at(349).bySoc(true,97,true),"handoff on cooling");
        Decision exact=sample(Stage.HIGH_SOC,2600,349,4550,true,false);
        check(exact.output==2000&&exact.voltageHandoff,"2 A boundary");
        check(sample(Stage.HIGH_SOC,2500,349,4550,true,false).voltageHandoff,"below 2 A");
        check(!sample(Stage.HIGH_SOC,2700,349,4550,true,false).voltageHandoff,"above 2 A");
        check(!sample(Stage.HIGH_SOC,2600,350,4550,true,false).voltageHandoff,"35 C delays handoff");
        Decision warm=sample(Stage.HIGH_SOC,1600,350,4550,true,false);
        check(warm.output==1000&&!warm.voltageHandoff,"exactly 1 A is not below 1 A");
        Decision under=sample(Stage.HIGH_SOC,1500,350,4550,true,false);
        check(under.output==1000&&under.voltageHandoff,"below 1 A before safe driver clamp");
        check(!sample(Stage.PRIMARY,1500,349,4550,true,false).voltageHandoff,"early stage");
        check(!sample(Stage.HIGH_SOC,2400,455,4300,true,false).voltageHandoff,"thermal limit");
        check(!sample(Stage.HIGH_SOC,1900,349,4300,true,false).voltageHandoff,"low current alone");
        check(!sample(Stage.HIGH_SOC,5000,349,4550,false,false).voltageHandoff,"initial floor");
        check(!sample(Stage.HIGH_SOC,5000,349,4550,true,true).voltageHandoff,"restart floor");
        for(boolean enabled:new boolean[]{false,true})for(boolean shell:new boolean[]{false,true}){
            ChargingCurrentControl c=new ChargingCurrentControl();
            VoltageLimits v=new VoltageLimits(4570,Stage.HIGH_SOC);
            c.observe(0,shell?340:350,shell?350:340,4550,v);
            Decision hot=c.decide(0,430,8000,2600,true,false,Stage.HIGH_SOC,500,enabled);
            check(hot.output==2000&&!hot.voltageHandoff,"either sensor delays, not measured current or toggle");
            c.applied(hot,0);
            c.observe(100,349,349,4550,v);
            check(c.decide(100,430,8000,2000,true,false,Stage.HIGH_SOC,500,enabled).voltageHandoff,
                "cooling re-evaluates voltage limit immediately");
        }
        System.out.println("Charging: relative pause, thermal steps, budgets, handoff and startup passed");
    }
}
