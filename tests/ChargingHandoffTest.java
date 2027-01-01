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

    private static Decision startupTick(ChargingCurrentControl c,long now,Stage stage,int cells,int current,
                                        double rawMa,int mv,boolean owned,boolean thermal){
        c.observe(now,380,380,mv,new VoltageLimits(4570,stage));
        Decision d=c.decide(now,430,8000,current,owned,false,stage,rawMa,thermal,Handoff.WARM,cells);
        if(!d.voltageHandoff)c.applied(d,now);
        return d;
    }

    private static void primaryStart(){
        ChargingCurrentControl c=new ChargingCurrentControl();
        check(primary(c,0,1000,4200,false).output==1500,"primary starts at 1.5 A");
        check(primary(c,1000,1500,4200,true).output==1900,"first 400 mA without fixed hold");
        check(primary(c,1500,1900,4200,true).output==1900,"extra event must not accelerate ramp");
        check(primary(c,2000,1900,4200,true).output==2300,"second 400 mA");
        check(primary(c,3000,2300,4545,true).output==1900,"early rapid limit ends the ramp");
    }

    private static void startupConfirmation(){
        for(Stage stage:Stage.values())for(int cells:new int[]{1,2})for(boolean thermal:new boolean[]{true,false}){
            ChargingCurrentControl c=new ChargingCurrentControl();
            int start=stage==Stage.PRIMARY?1500:800;
            int step=stage==Stage.PRIMARY?400:200;
            int scale=cells==1?2:1;
            int first=start*75/100*scale;
            int second=(start+step)*85/100*scale;
            check(startupTick(c,0,stage,cells,5000,12000,4200,false,thermal).output==start,"ignore pre-write reading");
            for(int s=1;s<=20;s++){
                double ma=s==1?Double.NaN:s==2?-first:s==3?Double.POSITIVE_INFINITY:first-1;
                Decision d=startupTick(c,s*1000L,stage,cells,start,ma,4200,true,thermal);
                check(d.output==start&&d.demand==start&&!d.voltageHandoff,"75% unconfirmed "+stage+" "+cells+" "+s);
            }
            int up=start+step;
            check(startupTick(c,21000,stage,cells,start,first,4200,true,thermal).output==up,"exactly 75%");
            for(int s=22;s<41;s++)
                check(startupTick(c,s*1000L,stage,cells,up,second-1,4200,true,thermal).output==up,"under 85%");
            check(startupTick(c,41000,stage,cells,up,second,4200,true,thermal).output==up+step,"85% on deadline resets stall");
            up+=step;
            for(int s=42;s<61;s++)
                check(startupTick(c,s*1000L,stage,cells,up,0,4200,true,thermal).output==up,"fresh 20 s window");
            Decision transfer=startupTick(c,61000,stage,cells,up,0,4200,true,thermal);
            check(!transfer.voltageHandoff&&transfer.output==up,"timeout transfers to voltage, not system");
            for(int s=62;s<=64;s++){
                Decision d=startupTick(c,s*1000L,stage,cells,up,0,4200,true,thermal);
                check(d.output==up+(s==64?100:0),"voltage rise cadence after stall "+s);
            }
            c.resetConnection();
            startupTick(c,0,stage,cells,5000,0,4200,false,thermal);
            check(startupTick(c,1000,stage,cells,start,0,4545,true,thermal).output<=start,"voltage overrides current wait");
            c.resetConnection();
            int boundary=new VoltageLimits(4570,stage).rampEndMv;
            startupTick(c,0,stage,cells,5000,0,boundary-1,false,thermal);
            startupTick(c,1000,stage,cells,start,0,boundary-1,true,thermal);
            startupTick(c,2000,stage,cells,start,0,boundary-1,true,thermal);
            Decision atBoundary=startupTick(c,3000,stage,cells,start,0,boundary,true,thermal);
            check(atBoundary.output==start+50&&!atBoundary.voltageHandoff,"voltage takes over at ramp end without 75%");
        }
        ChargingCurrentControl c=new ChargingCurrentControl();
        primary(c,0,5000,4100,false);
        check(startupTick(c,1000,Stage.PRIMARY,0,1500,5000,4100,true,true).output==1500,"unknown cell count cannot qualify");
        check(startupTick(c,2000,Stage.PRIMARY,2,1500,1125,4100,true,true).output==1900,"first rise");
        // A sample can confirm the new target before another step is due.
        check(startupTick(c,2500,Stage.PRIMARY,2,1900,1615,4100,true,true).output==1900,"early 85% clears timer");
        for(int s=3;s<=22;s++)
            check(startupTick(c,s*1000L,Stage.PRIMARY,2,1900,1614,4100,true,true).output==1900,"continuous shortfall only");
        check(startupTick(c,23000,Stage.PRIMARY,2,1900,1615,4100,true,true).output==2300,"recovered before handover");
        c.resetConnection();
        primary(c,0,5000,4310,false);
        check(startupTick(c,1000,Stage.HIGH_SOC,2,1500,1124,4310,true,true).output==1500,"stage change preserves vote");
        check(startupTick(c,2000,Stage.HIGH_SOC,2,1500,1125,4310,true,true).output==1700,"stage change uses latest step");
        c.resetConnection();
        primary(c,0,5000,4200,false);
        int reduced=primary(c,1000,1500,4545,true).output;
        check(reduced==1100,"voltage protection during startup");
        check(primary(c,4000,reduced,4200,true).output==reduced,"no early rebound after reduction");
        c.resetConnection();
        primary(c,0,5000,4200,false);
        check(thermal(c,1000,1500,450,1000)==1500,"thermal protection during confirmation");
        check(thermal(c,2000,1500,440,1000)==1500,"fixed recovery cannot bypass 75%");
        c.resetConnection();
        c.observe(0,380,380,4200,new VoltageLimits(4570,Stage.PRIMARY));
        check(c.decide(0,430,1400,5000,false,false,Stage.PRIMARY,1000).output==1400,"user ceiling");
    }

    private static void adapterStartupCadence(){
        for(boolean thirdParty:new boolean[]{false,true})for(Stage stage:Stage.values())
        for(boolean halfStep:new boolean[]{false,true})for(boolean thermal:new boolean[]{false,true}){
            ChargingCurrentControl c=new ChargingCurrentControl();
            VoltageLimits limits=new VoltageLimits(4500,stage);
            int interval=thirdParty?2000:1000;
            int start=stage==Stage.PRIMARY?1500:800;
            int increment=(stage==Stage.PRIMARY?400:200)/(halfStep?2:1);
            int current=5000;
            for(int ms:new int[]{0,500,999,1000,1999,2000,2500,2999,3000,3999,4000}){
                c.observe(ms,380,380,halfStep?limits.halfRiseMv:4100,limits,thirdParty);
                Decision d=c.decide(ms,430,8000,current,ms>0,false,stage,current,thermal);
                int expected=start+ms/interval*increment;
                check(d.output==expected&&d.demand==expected,"startup cadence "+thirdParty+" "+stage+" "+ms);
                c.applied(d,ms);
                current=d.output;
            }
        }
        ChargingCurrentControl c=new ChargingCurrentControl();
        VoltageLimits limits=new VoltageLimits(4500,Stage.PRIMARY);
        int current=5000;
        for(int s=0;s<=4;s++){
            c.observe(s*1000L,380,380,4100,limits,true);
            double measured=s==2?1124:current;
            Decision d=c.decide(s*1000L,430,8000,current,s>0,false,Stage.PRIMARY,measured);
            check(d.output==(s<3?1500:1900),"late confirmation resets cadence "+s);
            c.applied(d,s*1000L);
            current=d.output;
        }
        c.observe(4100,380,380,4480,limits,true);
        check(c.decide(4100,430,8000,current,true,false,Stage.PRIMARY,current).output==1500,
            "third party must not delay rapid voltage reduction");
        c.resetConnection();
        current=5000;
        for(int s=0;s<=2;s++){
            c.observe(s*1000L,s==0?450:445,380,4100,limits,true);
            Decision d=c.decide(s*1000L,430,8000,current,s>0,false,Stage.PRIMARY,current);
            check(d.output==(s<2?1500:1900),"thermal ceiling respects third-party startup interval "+s);
            c.applied(d,s*1000L);
            current=d.output;
        }
    }

    private static void startupHalfRise(){
        for(int limit:new int[]{4450,4570})for(Stage stage:Stage.values()){
            ChargingCurrentControl c=new ChargingCurrentControl();
            VoltageLimits limits=new VoltageLimits(limit,stage);
            int threshold=limit-(stage==Stage.PRIMARY?150:120);
            int step=stage==Stage.PRIMARY?400:200;
            int start=stage==Stage.PRIMARY?1500:800;
            int current=5000;
            for(int s=0;s<=8;s++){
                int mv=s==6?threshold:s==7?threshold+1:threshold-1;
                long ms=s*1000L;
                c.observe(ms,380,380,mv,limits);
                Decision d=c.decide(ms,430,8000,current,s>0,false,stage,current);
                int expected=start+Math.min(s,5)*step+Math.max(0,s-5)*step/2;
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
            Decision d=startupTick(c,s*1000L,Stage.PRIMARY,2,1500,s<5?1124:1125,s==2?4440:4419,s>0,true);
            check(d.output==(s<5?1500:1700),"primary crossing while waiting for confirmation");
        }
        c.observe(6000,380,380,4440,new VoltageLimits(4570,Stage.HIGH_SOC));
        Decision late=c.decide(6000,430,8000,1700,true,false,Stage.HIGH_SOC,1700);
        check(late.output==1900,"late stage uses its own threshold");
        c.resetConnection();
        primary(c,0,2000,4419,false);
        check(primary(c,1000,1500,4419,true).output==1900,"new connection starts below threshold");
    }

    private static void startupRampEnd(){
        for(Stage stage:Stage.values())for(int offset:new int[]{-1,0,1}){
            ChargingCurrentControl c=new ChargingCurrentControl();
            VoltageLimits limits=new VoltageLimits(4570,stage);
            int mv=limits.rampEndMv+offset;
            int start=stage==Stage.PRIMARY?1500:800;
            int halfStep=stage==Stage.PRIMARY?200:100;
            int current=5000;
            for(int s=0;s<=6;s++){
                long now=s*1000L;
                c.observe(now,380,380,mv,limits);
                Decision d=c.decide(now,430,8000,current,s>0,false,stage,current);
                int increase=offset<0?s*halfStep:(s<3?0:50*(s-2));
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
            check(sample(stage,4000,380,v.targetMv+4,true,false).output==3950,"fine trim "+stage);
            check(sample(stage,4000,380,v.rapidMv-1,true,false).output==3900,"pre-rapid trim "+stage);
            check(sample(stage,4000,380,v.rapidMv,true,false).output==3600,"rapid boundary "+stage);
            for(int mv=v.rapidMv+1;mv<v.protectionMv;mv++)
                check(sample(stage,4000,380,mv,true,false).output==3600,"rapid until clamp "+stage+" "+mv);
            check(!v.atLimit(v.limitMv-6)&&v.atLimit(v.limitMv-5),"clamp boundary "+stage);
        }
        ChargingCurrentControl c=new ChargingCurrentControl();
        for(int second=0;second<6;second++)primary(c,second*1000,4000,4500,true);
        for(int second=6;second<=9;second++){
            long now=second*1000L;
            c.observe(now,380,380,4500,new VoltageLimits(4570,Stage.HIGH_SOC));
            Decision d=c.decide(now,430,8000,4000,true,false,Stage.HIGH_SOC,5000);
            check(d.output==(second<9?4000:4050),"stage transition checks new headroom "+second);
        }
    }

    private static void voltageClamp(){
        for(Stage stage:Stage.values())for(int cells:new int[]{1,2})for(boolean thermal:new boolean[]{true,false}){
            ChargingCurrentControl c=new ChargingCurrentControl();
            int scale=cells==1?2:1;
            c.observe(0,380,380,4565,new VoltageLimits(4570,stage));
            Decision first=c.decide(0,430,8000,6000,true,false,stage,4567*scale,thermal,Handoff.WARM,cells);
            check(first.output==3653&&first.demand==3653&&!first.voltageHandoff,"exact 80% rounded down to mA");
            check(c.clampDeadline()<0,"timer starts on successful application");
            c.applied(first,250);
            check(c.clampDeadline()==10250,"write-relative 10 seconds");
            for(int ms:new int[]{500,2000,6000,9000,10249}){
                int mv=ms==2000?4200:4571;
                double ma=ms==6000?Double.NaN:ms==9000?10000:1600;
                Decision held=startupTick(c,ms,stage,cells,3653,ma,mv,true,thermal);
                check(held.output==3653&&!held.voltageHandoff&&c.clampDeadline()==10250,"no repeated 80% or extension");
            }
            Decision released=startupTick(c,10250,stage,cells,3653,2000*scale,4570,true,thermal);
            check(released.output==3250&&!released.voltageHandoff,"rapid feedback resumes at expiry");
            check(startupTick(c,11250,stage,cells,3000,2000*scale,4571,true,thermal).output==2600,"no repeat while high");
            startupTick(c,12250,stage,cells,2400,2000*scale,4564,true,thermal);
            Decision rearmed=startupTick(c,13250,stage,cells,1800,2000*scale,4570,true,thermal);
            check(rearmed.output==1600&&!rearmed.voltageHandoff&&c.clampDeadline()==23250,"new crossing re-arms");
            c.resetConnection();
            check(c.clampDeadline()<0,"unplug clears clamp");
        }
        ChargingCurrentControl c=new ChargingCurrentControl();
        check(startupTick(c,0,Stage.PRIMARY,2,2200,5000,4571,true,true).output==2200,"never raise the previous limit");
        check(startupTick(c,1000,Stage.HIGH_SOC,2,2200,1000,4570,true,true).output==2200,"stage change keeps original cap");
        check(thermalClampTick(c,2000,2200,450).output==2000,"stricter thermal ceiling wins");
        check(thermalClampTick(c,3000,2000,440).output==2000,"no rebound in clamp window");
        c.resetConnection();
        check(startupTick(c,0,Stage.HIGH_SOC,2,4000,1500,4570,true,true).output==1200,"tail clamp");
        check(!startupTick(c,9999,Stage.HIGH_SOC,2,1200,1500,4570,true,true).voltageHandoff,"tail threshold deferred");
        check(startupTick(c,10000,Stage.HIGH_SOC,2,1200,1500,4570,true,true).voltageHandoff,"tail threshold restored");
        for(double ma:new double[]{Double.NaN,Double.POSITIVE_INFINITY,-4000,0,1249}){
            c.resetConnection();
            Decision invalid=startupTick(c,0,Stage.PRIMARY,2,5000,ma,4570,true,true);
            check(invalid.voltageHandoff&&invalid.output==0&&c.clampDeadline()<0,"do not round up or force an invalid current");
        }
        c.resetConnection();
        check(startupTick(c,0,Stage.PRIMARY,2,5000,1250,4570,true,true).output==1000,"exact 1 A accepted");
        c.resetConnection();
        primary(c,0,5000,4100,false);
        check(startupTick(c,1000,Stage.PRIMARY,2,1500,1800,4570,true,true).output==1440,"clamp interrupts cold start");
        for(int s=2;s<=14;s++){
            Decision d=startupTick(c,s*1000L,Stage.PRIMARY,2,1440,2000,4100,true,true);
            if(s<11)check(d.output==1440,"falling voltage must not shorten the clamp");
            else check(d.output==(s<14?1400:1500),"normal voltage cadence, no new cold start");
        }
    }

    private static Decision thermalClampTick(ChargingCurrentControl c,long now,int current,int temp){
        c.observe(now,temp,temp,4570,new VoltageLimits(4570,Stage.HIGH_SOC));
        Decision plan=c.decide(now,430,8000,current,true,false,Stage.HIGH_SOC,current);
        check(!plan.voltageHandoff,"no premature voltage handoff");
        c.applied(plan,now);
        return plan;
    }

    private static void checkFeedback(VoltageLimits limits,int mv,int firstSecond,int interval,int step){
        checkFeedback(limits,mv,firstSecond,interval,step,false,380);
    }

    private static void checkFeedback(VoltageLimits limits,int mv,int firstSecond,int interval,int step,boolean stable,int temp){
        ChargingCurrentControl c=new ChargingCurrentControl();
        c.setStableMode(stable);
        int current=5050,expected=current;
        for(int ms=0;ms<=12000;ms+=500){
            c.observe(ms,temp,temp,mv,limits);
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
            checkFeedback(v,v.rampEndMv,3,1,50);
            checkFeedback(v,v.targetMv-16,3,1,50);
            checkFeedback(v,v.targetMv-15,3,3,50);
            checkFeedback(v,v.targetMv+9,0,3,-50);
            if(v.targetMv+10<v.rapidMv)checkFeedback(v,v.targetMv+10,0,1,-100);
            // No thermal ceiling at 41.6 C, but not enough headroom for a fast rise.
            checkFeedback(v,v.rampEndMv-1,3,3,50,false,416);
        }
        for(Stage stage:Stage.values()){
            VoltageLimits v=new VoltageLimits(4570,stage);
            checkFeedback(v,4400,3,1,50,true,380);
            checkFeedback(v,4400,3,3,50,true,416);
            checkFeedback(v,4490,4,4,50,true,380);
            checkFeedback(v,4504,0,3,-50,true,380);
            checkFeedback(v,4510,0,1,-100,true,380);
        }
        // At an off-grid driver vote, neither rounding nor a pending trim may
        // produce a premature system handoff. The actual 50 mA trim can cross it.
        for(boolean stable:new boolean[]{false,true})for(int temp:new int[]{340,350}){
            int threshold=temp==340?1500:1100;
            int mv=stable?4504:4544;
            for(int offset:new int[]{99,100}){
                ChargingCurrentControl c=new ChargingCurrentControl();
                c.setStableMode(stable);
                c.observe(0,temp,temp,mv,new VoltageLimits(4570,Stage.HIGH_SOC));
                Decision d=c.decide(0,430,8000,threshold+offset,true,false,Stage.HIGH_SOC,5000);
                check(d.output==threshold+(offset==99?0:50)&&d.voltageHandoff==(offset==99),
                    "50 mA handoff "+stable+" "+temp+" "+offset);
            }
        }
    }

    private static Decision voltageTick(ChargingCurrentControl c,long ms,Stage stage,int mv,int temp){
        c.observe(ms,temp,temp,mv,new VoltageLimits(4570,stage));
        Decision plan=c.decide(ms,430,8000,5000,true,false,stage,5000);
        check(!plan.voltageHandoff,"unexpected handoff");
        c.applied(plan,ms);
        return plan;
    }

    private static void stableReductions(){
        int[][] cuts={{9,50},{10,100},{19,100},{20,400},{25,400},{34,400},{35,1000},{54,1000},{59,1000}};
        for(Stage stage:Stage.values()){
            ChargingCurrentControl c=new ChargingCurrentControl();
            c.setStableMode(true);
            for(int[] cut:cuts){
                c.resetConnection();
                int mv=4500+cut[0],expected=6000-cut[1];
                Decision d=startupTick(c,0,stage,2,6000,6000,mv,true,false);
                check(d.output==expected&&c.clampDeadline()<0,"stable cut "+stage+" "+mv);
                check(startupTick(c,999,stage,2,expected,expected,mv,true,false).output==expected,
                    "extra events do not multiply cuts");
            }
            check(StableVoltageControl.band(c.activeLimits(),4508,4528).step==-100,"prediction alone cannot trigger large cuts");
            c.resetConnection();
            check(startupTick(c,0,stage,2,6000,5000,4560,true,false).output==4000&&c.clampDeadline()==10000,
                "stable protection exactly 10 mV before limit");
            check(startupTick(c,9999,stage,2,4000,4000,4560,true,false).output==4000,"single 80% cut");
            check(startupTick(c,10000,stage,2,4000,4000,4560,true,false).output==3000,"resume fast cut after clamp");
            c.resetConnection();
            int start=stage==Stage.PRIMARY?1500:800;
            Decision initialClamp=startupTick(c,0,stage,2,6000,5000,4560,false,false);
            check(stage==Stage.PRIMARY?initialClamp.output==start:initialClamp.voltageHandoff,"clamp respects initial ceiling and 1 A protection floor");
            check(!c.activeLimits().atLimit(4559)&&c.activeLimits().atLimit(4560),"stable protection threshold");
        }
    }

    private static void stableStartup(){
        for(Stage stage:Stage.values())for(boolean third:new boolean[]{false,true}){
            ChargingCurrentControl c=new ChargingCurrentControl();
            c.setStableMode(true);
            int start=stage==Stage.PRIMARY?1500:800;
            int rise=stage==Stage.PRIMARY?200:100;
            int end=stage==Stage.PRIMARY?4450:4470;
            int current=5000;
            for(int s=0;s<=9;s++){
                int mv=s<4?end-1:s==4?end:end-5;
                long now=s*1000L;
                c.observe(now,380,380,mv,new VoltageLimits(4570,stage),third);
                Decision d=c.decide(now,430,8000,current,s!=0,false,stage,current,false);
                int expected=start+Math.min(s,3)/(third?2:1)*rise+(s<7?0:(s-6)*50);
                check(d.output==expected,"stable startup handover "+stage+" third="+third+" t="+s+" got "+d.output);
                c.applied(d,now);
                current=d.output;
            }
        }
        ChargingCurrentControl c=new ChargingCurrentControl();
        c.setStableMode(true);
        primary(c,0,5000,4100,false);
        check(startupTick(c,1000,Stage.PRIMARY,2,1500,1124,4100,true,false).output==1500,"below 75% gate");
        check(startupTick(c,2000,Stage.PRIMARY,2,1500,1125,4100,true,false).output==1900,"75% confirmed");
        check(startupTick(c,3000,Stage.PRIMARY,2,1900,1614,4100,true,false).output==1900,"below 85% gate");
        check(startupTick(c,4000,Stage.PRIMARY,2,1900,1600,4535,true,false).output==1000,
            "a rapid cut preempts current confirmation");
        for(Stage stage:Stage.values())for(int cells:new int[]{1,2}){
            c.resetConnection();
            int start=stage==Stage.PRIMARY?1500:800,step=stage==Stage.PRIMARY?400:200,scale=cells==1?2:1;
            int first=start*75/100*scale,second=(start+step)*85/100*scale;
            startupTick(c,0,stage,cells,5000,0,4100,false,true);
            for(int s=1;s<=21;s++)
                check(startupTick(c,s*1000L,stage,cells,start,first-1,4100,true,true).output==start,"stable start has no timeout");
            check(startupTick(c,22000,stage,cells,start,first,4100,true,true).output==start+step,"stable start threshold");
            for(int s=23;s<42;s++)
                check(startupTick(c,s*1000L,stage,cells,start+step,second-1,4100,true,true).output==start+step,"stable rise below threshold");
            check(startupTick(c,42000,stage,cells,start+step,second,4100,true,true).output==start+2*step,"85% on deadline");
        }
    }

    private static void stableHighSocInitial(){
        ChargingCurrentControl c=new ChargingCurrentControl();
        c.setStableMode(true);
        check(startupTick(c,0,Stage.HIGH_SOC,2,5000,0,4515,false,false).output==800
            &&c.activeLimits().targetMv==4515&&c.activeLimits().rapidMv==4535,"fresh high SOC skips first tier");
        for(int s=1;s<21;s++)voltageTick(c,s*1000L,Stage.HIGH_SOC,4515,380);
        check(c.activeLimits().targetMv==4515,"high SOC still needs full 20 s voltage-controlled window");
        voltageTick(c,21000,Stage.HIGH_SOC,4515,380);
        check(c.activeLimits().targetMv==4530,"high SOC advances only after 20 s");
        c.resetConnection();
        startupTick(c,0,Stage.PRIMARY,2,5000,0,4100,false,false);
        startupTick(c,1000,Stage.HIGH_SOC,2,1500,1500,4100,true,false);
        check(c.activeLimits().targetMv==4500,"continuous crossing retains first tier");
        c.resetConnection();
        startupTick(c,0,Stage.HIGH_SOC,2,5000,0,4100,false,false);
        check(c.activeLimits().targetMv==4515,"new connection permits skip again");
    }

    private static void stableVoltageControl(){
        ChargingCurrentControl c=new ChargingCurrentControl();
        check(!c.stableMode(),"existing installs keep normal regulation");
        c.setStableMode(true);
        for(int s=0;s<30;s++)voltageTick(c,s*1000L,Stage.PRIMARY,4500,380);
        VoltageLimits first=c.activeLimits();
        check(first.targetMv==4500&&first.rapidMv==4520&&first.rampEndMv==4450&&first.halfRiseMv==4400,
            "stable primary margins and full initial window");
        check(voltageTick(c,30000,Stage.PRIMARY,4500,380).output==5000&&c.activeLimits().targetMv==4515,
            "first step only adjusts the target");
        for(int s=31;s<=45;s++)voltageTick(c,s*1000L,Stage.PRIMARY,4515,380);
        for(int s=46;s<66;s++)voltageTick(c,s*1000L,Stage.HIGH_SOC,4515,380);
        VoltageLimits high=c.activeLimits();
        check(high.targetMv==4515&&high.rapidMv==4535&&high.rampEndMv==4470&&high.halfRiseMv==4430,
            "stage switch carries margin but requires fresh stability");
        voltageTick(c,66000,Stage.HIGH_SOC,4515,380);
        check(c.activeLimits().targetMv==4530,"high SOC can advance");
        for(int s=67;s<=280;s++){
            int prior=c.activeLimits().targetMv;
            voltageTick(c,s*1000L,Stage.HIGH_SOC,prior,380);
            int delta=c.activeLimits().targetMv-prior;
            check(delta==0||delta==15,"no skipped steps");
        }
        check(c.activeLimits().targetMv==4530&&c.activeLimits().rapidMv==4545,"stable upper bound");
        voltageTick(c,281000,Stage.PRIMARY,4530,380);
        check(c.activeLimits().targetMv==4530,"both stages use the same minimum margin");
        voltageTick(c,282000,Stage.PRIMARY,4570,380);
        check(c.clampDeadline()==292000&&c.activeLimits().targetMv==4500,"clamp removes earned steps");
        c.setStableMode(false);
        voltageTick(c,283000,Stage.PRIMARY,4500,380);
        check(c.activeLimits().targetMv==4530&&c.clampDeadline()==292000,"toggle cannot clear protection");

        c.resetConnection();
        c.setStableMode(true);
        for(int s=0;s<=25;s++)voltageTick(c,s*1000L,Stage.PRIMARY,4500,380);
        for(int s=30;s<=55;s++)voltageTick(c,s*1000L,Stage.PRIMARY,4500,380);
        check(c.activeLimits().targetMv==4500,"missing samples interrupt stability");
        voltageTick(c,56000,Stage.PRIMARY,4520,380);
        for(int s=57;s<=84;s++)voltageTick(c,s*1000L,Stage.PRIMARY,4500,380);
        check(c.activeLimits().targetMv==4500,"rapid reduction interrupts stability");
        for(Stage stage:Stage.values()){
            c.resetConnection();
            int previous=4500,applied=5000;
            for(int s=0;s<=100;s++){
                // Each new interval starts only while voltage is the dominant limit.
                int measured=s==0?4500:c.activeLimits().targetMv;
                applied=startupTick(c,s*1000L,stage,2,applied,applied,measured,true,true).output;
                VoltageLimits v=c.activeLimits();
                int target=s<30?4500:s<50?4515:4530;
                check(v.targetMv==target,"stable timing "+stage+" at "+s+" got "+v.targetMv);
                if(previous!=target||s==0){
                    int index=(target-4500)/15;
                    int rapid=4570-new int[]{50,35,25}[index];
                    int strong=4570-new int[]{35,25,15}[index];
                    for(int mv=target+10;mv<4560;mv++){
                        int cut=mv>=strong?1000:mv>=rapid?400:100;
                        check(StableVoltageControl.band(v,mv,mv).step==-cut,"stable cut "+target+" / "+mv);
                    }
                    check(!v.atLimit(4559)&&v.atLimit(4560),"fixed protection "+target);
                }
                previous=target;
            }
        }
        c.resetConnection();
        for(int s=0;s<=80;s++)voltageTick(c,s*1000L,Stage.PRIMARY,4500,380);
        check(c.activeLimits().targetMv==4515,"no extra raise while the cell has not caught up");

        // Normal voltage corrections must count even when the request changes and the
        // measured or forecast voltage is outside the old narrow hold band.
        for(Stage stage:Stage.values()){
            c.resetConnection();
            int current=8000,changes=0;
            for(int s=0;s<=70;s++){
                int target=s==0?4500:c.activeLimits().targetMv;
                int mv=target+(s%3==0?5:s%3==1?4:2);
                Decision d=startupTick(c,s*1000L,stage,2,current,current,mv,true,false);
                if(d.output!=current)changes++;
                current=d.output;
                int expected=s<30?4500:s<50?4515:4530;
                check(c.activeLimits().targetMv==expected,"voltage correction counts "+stage+" t="+s);
            }
            check(changes>0,"test must exercise real current adjustments");
        }
        c.resetConnection();
        VoltageLimits next=c.observe(0,380,380,4430,new VoltageLimits(4500,Stage.HIGH_SOC),true);
        check(next.targetMv==4430&&next.rapidMv==4450,"new adapter starts from full margin");
    }

    private static void sustainedVoltageControl(){
        for(Stage stage:Stage.values()){
            ChargingCurrentControl c=new ChargingCurrentControl();
            boolean primary=stage==Stage.PRIMARY;
            int target=primary?4530:4540;
            for(int s=0;s<30;s++)voltageTick(c,s*1000L,stage,target,380);
            voltageTick(c,29999,stage,target,380);
            check(c.activeLimits().targetMv==target,"no early raise "+stage);
            voltageTick(c,30000,stage,target,380);
            VoltageLimits raised=c.activeLimits();
            check(raised.raised==primary&&raised.targetMv==4540&&raised.rapidMv==4555,"raised thresholds "+stage);
            check(raised.halfRiseMv==(primary?4420:4450)&&raised.rampEndMv==(primary?4470:4490)
                &&!raised.atLimit(4564)&&raised.atLimit(4565),"startup and clamp unchanged "+stage);
            int before=0;
            for(long ms=31000;ms<=63000;ms+=1000)before=voltageTick(c,ms,stage,raised.targetMv,380).output;
            check(c.activeLimits().targetMv==4540&&c.activeLimits().raised==primary,"raise once "+stage);
            Decision rapid=voltageTick(c,64000,stage,raised.rapidMv,380);
            check(rapid.output==before-400,"raised rapid "+stage+" output="+rapid.output);
            Decision nearLimit=voltageTick(c,65000,stage,raised.protectionMv-1,380);
            check(nearLimit.output==rapid.output-400,"raised rapid until clamp "+stage+" output="+nearLimit.output);
            Stage other=primary?Stage.HIGH_SOC:Stage.PRIMARY;
            voltageTick(c,66000,other,4200,380);
            check(c.activeLimits().targetMv==(primary?4540:4530)&&c.activeLimits().rapidMv==(primary?4555:4545),"after stage change "+stage);
            c.reset();
            VoltageLimits resumed=c.observe(67000,380,380,4200,new VoltageLimits(4500,other));
            check(resumed.targetMv==(primary?4470:4460),"raised through pause, relative to current limit");
            c.resetConnection();
            voltageTick(c,68000,other,4200,380);
            check(!c.activeLimits().raised,"unplug clears raise");
        }

        ChargingCurrentControl c=new ChargingCurrentControl();
        for(int s=0;s<30;s++)voltageTick(c,s*1000L,Stage.PRIMARY,4530,380);
        voltageTick(c,30000,Stage.PRIMARY,4530,450);
        check(!c.activeLimits().raised,"thermal control interrupts timer");
        c.resetConnection();
        for(int s=0;s<30;s++)voltageTick(c,s*1000L,Stage.PRIMARY,4530,380);
        Decision hot=voltageTick(c,30000,Stage.PRIMARY,4536,450);
        check(hot.output==2000&&!c.activeLimits().raised,"thermal override beats a simultaneous voltage reduction");
        c.resetConnection();
        for(int s=0;s<25;s++)voltageTick(c,s*1000L,Stage.PRIMARY,4530,380);
        for(int s=25;s<30;s++)voltageTick(c,s*1000L,Stage.PRIMARY,4200,380);
        for(int s=30;s<60;s++)voltageTick(c,s*1000L,Stage.PRIMARY,4530,380);
        check(!c.activeLimits().raised,"voltage intervals do not accumulate across a rise");
        voltageTick(c,60000,Stage.PRIMARY,4530,380);
        check(c.activeLimits().raised,"fresh interval after a rise");
        c.resetConnection();
        for(int s=0;s<30;s++)voltageTick(c,s*1000L,Stage.PRIMARY,4530,380);
        voltageTick(c,33000,Stage.PRIMARY,4530,380);
        check(!c.activeLimits().raised,"sampling gap interrupts timer");
        for(int s=34;s<63;s++)voltageTick(c,s*1000L,Stage.PRIMARY,4530,380);
        check(!c.activeLimits().raised,"new interval must be complete");
        voltageTick(c,63000,Stage.PRIMARY,4530,380);
        check(c.activeLimits().raised,"fresh continuous interval after gap");
    }

    private static void risingHandoff(){
        ChargingCurrentControl c=new ChargingCurrentControl();
        step(c,0,5000,340,4200,false,false);
        Decision rise=step(c,1000,800,340,4200,true,false);
        check(rise.output==1000&&!rise.voltageHandoff,"cold rise below 2 A");
        check(!step(c,1100,1000,340,4470,true,false).voltageHandoff,"hold after cold rise");
        check(!step(c,1999,1000,340,4485,true,false).voltageHandoff,"rapid trim not due yet");
        check(step(c,2000,1000,340,4485,true,false).voltageHandoff,"first due trim counts");

        c.resetConnection();
        for(int s=0;s<3;s++)
            check(!step(c,s*1000,1500,340,4440,true,false).voltageHandoff,"voltage headroom wait");
        Decision up=step(c,3000,1500,340,4440,true,false);
        check(up.output==1550&&!up.voltageHandoff,"normal voltage rise below 2 A");
        check(!step(c,3100,1550,340,4470,true,false).voltageHandoff,"hold after regular rise");
        check(!step(c,3200,1550,340,4475,true,false).voltageHandoff,"fine trim not due yet");

        c.resetConnection();
        Decision reduced=step(c,0,1900,380,4485,true,false);
        check(reduced.output==1500&&!reduced.voltageHandoff,"warm trim above 1 A");
        Decision recovering=step(c,1000,1500,380,4400,true,false);
        check(recovering.output==1500&&!recovering.voltageHandoff,"waiting to recover after warm trim");
        check(!step(c,1100,1500,340,4470,true,false).voltageHandoff,"rise invalidates earlier trim on cooling");
    }

    private static void highSocStart(boolean restart){
        ChargingCurrentControl control=new ChargingCurrentControl();
        Decision first=step(control,0,4800,380,4200,restart,restart);
        int start=restart?1000:800;
        check(first.output==start&&!first.voltageHandoff,"high-SOC start");
        check(step(control,1000,start,380,4200,true,false).output==start+200,"first 200 mA");
        check(step(control,1999,start+200,380,4200,true,false).output==start+200,"extra event");
        check(step(control,2000,start+200,380,4200,true,false).output==start+400,"second 200 mA");
        check(step(control,3000,start+400,380,4200,true,false).output==start+600,"third 200 mA");
        check(step(control,4000,start+600,450,4200,true,false).output<=2000,"temperature caps rise");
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
            int start=stage==Stage.PRIMARY?1500:800;
            int step=stage==Stage.PRIMARY?400:200;
            int current=5000;
            for(int ms:new int[]{0,1000,1999,2000,3000,4000,5000,6000}){
                int temperature=ms==0?450:445;
                c.observe(ms,temperature,temperature,4200,limits);
                Decision d=c.decide(ms,430,8000,current,ms>0,false,stage,current);
                int expected=Math.min(2500,start+ms/1000*step);
                check(d.output==expected&&d.demand==expected&&!d.voltageHandoff,
                    "hot first takeover "+stage+" "+ms+" output="+d.output);
                c.applied(d,ms==0?250:ms);
                current=d.output;
            }
        }
        ChargingCurrentControl c=new ChargingCurrentControl();
        c.resumeThermal();
        check(step(c,0,5000,440,4200,false,false).output==1500,"first resumed vote at 1.5 A");
        check(step(c,1000,1500,440,4200,true,false).output==3000,"resume at current band floor");
    }

    private static void fixedAndPause(){
        for(int target:new int[]{380,430,450,470}){
            check(!shouldPause(target+24,target)&&shouldPause(target+25,target),"relative pause");
            check(!canResume(true,target+21,target)&&canResume(true,target+20,target)&&
                !canResume(false,target+20,target),"inclusive resume requires both readings");
            check(!requiresMinimum(target+17,target)&&requiresMinimum(target+18,target),"first fixed threshold");
        }
        ChargingCurrentControl c=new ChargingCurrentControl();
        check(thermal(c,0,6000,447,6000)==6000,"below +1.8");
        check(thermal(c,1000,6000,448,6000)==2000,"measured +1.8");
        check(thermal(c,2000,2000,451,Double.NaN)==2000,"below +2.2");
        check(thermal(c,3000,2000,452,Double.NaN)==1500,"measured +2.2");
        check(thermal(c,4000,1500,454,Double.NaN)==1500,"below pause");
        check(thermal(c,5000,1500,451,Double.NaN)==2000,"unpaused +2.1");
        check(thermal(c,6000,2000,446,Double.NaN)==2000,"hold until +1.5");
        check(thermal(c,7000,2000,445,Double.NaN)==2500,"+1.5 floor");
        check(thermal(c,11000,2500,444,Double.NaN)==3000,"+1.4 floor");
        check(thermal(c,15000,3000,439,Double.NaN)==3500,"below +1 floor");
        check(thermal(c,19000,3500,429,5401)==3500,"fixed output is not a measured drop");
        check(thermal(c,31000,3500,429,5401)==3500,"unresolved probe prevents recovery");
        check(thermal(c,32000,3500,429,5400)==3500,"10% drop ends probe");
        check(thermal(c,43999,3500,429,5400)==3500,"recovery waits 12 s");
        check(thermal(c,44000,3500,429,5400)==3600,"paced recovery from floor");
        c.resetConnection();
        c.resumeThermal();
        check(thermal(c,0,5000,450,1800)==1500,"resume at +2");
        check(thermal(c,1000,1500,446,1800)==1500,"post-pause latch");
        check(thermal(c,2000,1500,445,1800)==2500,"resume at +1.5 floor");
        c.resetConnection();
        c.resumeThermal();
        check(step(c,0,5000,442,4200,false,true).output==1000,"combined recovery respects voltage restart");
        check(step(c,1000,1000,442,4200,true,false).output==1200,"confirmed voltage restart uses slow rise");
        c.resetConnection();
        c.resumeThermal();
        c.reset();
        check(tick(c,33000,5000,440,4100,1800,false).output==1500,"attempted resume");
        check(thermal(c,34000,5000,440,1800)==1500,"first successful request on resume");
        check(thermal(c,35000,1500,440,1800)==3000,"cool enough for second stage");
        check(tick(c,36000,3000,450,4550,1800,true).output<=2000,"fixed stage competes with voltage");
        c.resetConnection();
        check(tick(c,37000,1200,450,4550,1500,true).output<=1200,"never raise voltage-limited current");
    }

    private static int limited(ChargingCurrentControl c,long now,int maximum,int current,int temp,double gauge){
        c.observe(now,temp,380,4100,new VoltageLimits(4570,Stage.PRIMARY));
        Decision d=c.decide(now,430,maximum,current,true,false,Stage.PRIMARY,gauge);
        c.applied(d,now);
        return d.output;
    }

    private static void probeAndFloors(){
        ChargingCurrentControl c=new ChargingCurrentControl();
        for(int s=0;s<20;s++)
            check(tick(c,s*1000L,5000,419,4100,5000,true).thermalLimit()==0,"no probe below -1");
        c.resetConnection();
        thermal(c,0,5000,419,7000);
        thermal(c,500,5000,419,5000);
        check(thermal(c,1000,5000,420,4501)==5000,"no immediate probe step");
        check(thermal(c,6999,5000,420,4501)==5000,"probe waits 6 s");
        check(thermal(c,7000,5000,420,4501)==4800,"recent baseline, not peak");
        c.reset();
        check(thermal(c,13000,4800,420,4500)==4800,"10% drop ends probe");
        check(thermal(c,19000,4800,420,6000)==4800,"no second probe");
        c.reset();
        check(thermal(c,20000,4800,425,6000)==4800,"-0.5 starts trim");
        check(thermal(c,28000,4800,425,6000)==4700,"-0.5 trims");
        check(thermal(c,36000,4700,430,6000)==4600,"zero shares trim interval");
        check(thermal(c,44000,4600,429,6000)==4500,"zero does not enable recovery");
        check(thermal(c,52000,4500,433,6000)==4400,"+0.3 arms recovery");
        check(thermal(c,56000,4400,429,6000)==4400,"negative after warm");
        check(thermal(c,67999,4400,429,6000)==4400,"12s wait at -0.1");
        check(thermal(c,68000,4400,429,6000)==4500,"recovery overrides trim");
        for(int max:new int[]{2900,3000,3400,3500,3600,8000}){
            for(int t:new int[]{420,435,440,445}){
                int floor=Math.min(max,t==445?2500:t==440?3000:3500);
                int interval=t==445||t==420?6000:t==440?8000:12000;
                int initial=Math.min(max,floor+100);
                c.resetConnection();
                limited(c,0,max,initial,t,5000);
                int start=t==420?0:1000;
                if(start>0)limited(c,start,max,initial,t,4500);
                check(limited(c,start+interval-1,max,initial,t,4501)==initial,"wait "+max+" at "+t);
                check(limited(c,start+interval,max,initial,t,4501)==floor,"step "+max+" at "+t);
                check(limited(c,start+2*interval,max,floor,t,4501)==floor,"floor "+max+" at "+t);
                check(limited(c,start+3*interval,max,floor-100,t,4501)==floor-100,"floor cannot force rise "+max);
            }
        }
    }

    private static void probeFloorRecovery(){
        for(int initial:new int[]{3400,3500,3700}){
            ChargingCurrentControl c=new ChargingCurrentControl();
            int floor=Math.min(initial,3500);
            int current=initial;
            for(int s=0;s<=25;s++){
                current=thermal(c,s*1000L,current,425,current);
                check(current==(s<6?initial:floor),"probe lower bound "+initial+" at "+s);
            }
            // A reached floor is neither a 10% gauge response nor a new rise condition.
            for(int s=26;s<=50;s++)
                check(thermal(c,s*1000L,current,410,current)==floor,"no probe-only rise "+initial);
            check(thermal(c,51000,current,435,initial*0.9)==floor,"10% drop");
            c.reset();
            check(thermal(c,52000,current,424,initial)==floor,"warm then cool");
            check(thermal(c,64000,current,424,initial)==floor+100,"normal recovery after probe");
        }
        ChargingCurrentControl c=new ChargingCurrentControl();
        thermal(c,0,4200,425,4200);
        check(tick(c,6000,4200,425,4100,4200,false).output==4000,"attempted floor write");
        c.reset();
        check(thermal(c,7000,4200,425,4200)==4000,"failed write cannot end the probe");
    }

    private static void boundedSteps(){
        ChargingCurrentControl c=new ChargingCurrentControl();
        thermal(c,0,6000,433,5000);
        thermal(c,1000,6000,433,4500);
        check(thermal(c,8999,6000,433,4500)==6000,"forecast +0.3 waits 8s");
        check(tick(c,9000,6000,433,4100,4500,false).output==5900,"failed write not counted");
        c.reset(); // same failure cleanup as the daemon
        Decision masked=tick(c,9001,6000,433,4549,4500,true);
        check(masked.output==5600&&masked.thermalLimit()==5900,"voltage masks but does not replace trim");
        int value=masked.output;
        for(int i=1;i<6;i++){
            Decision next=tick(c,9001+i*8000L,value,433,4100,4500,true);
            check(next.thermalLimit()==5900-i*100&&next.output<=next.thermalLimit(),"trim "+i);
            value=next.output;
        }
        check(value==5400,"exactly six thermal trims including the masked one");
        check(thermal(c,90000,value,433,4500)==value,"six trims only");
        check(thermal(c,98000,value,430,4500)==value,"zero is now stable");
        check(thermal(c,99000,value,430,4500)==value,"stable after budget");
        check(thermal(c,103000,value,429,4500)==value,"forecast below zero");
        check(thermal(c,114999,value,429,4500)==value,"recovery waits");
        masked=tick(c,115000,value,429,4530,4500,true);
        check(masked.output==value&&masked.thermalLimit()==5500,"voltage target only blocks the output");
        for(int i=1;i<=180;i++){
            Decision next=tick(c,115000+i*1000L,value,429,4100,4500,true);
            check(next.thermalLimit()==Math.min(6400,5500+i/12*100)&&next.output<=next.thermalLimit(),"recovery "+i);
            value=next.output;
        }
        check(value==6400,"ten thermal raises include the masked one");
        check(thermal(c,308000,value,420,4500)==value,"ten rises only, no generic boost");
        c.clearThermalSession();
        thermal(c,310000,value,433,4500);
        check(thermal(c,318000,value,433,4500)==value,"toggle cannot replenish trims");
        thermal(c,320000,value,429,4500);
        check(thermal(c,332000,value,429,4500)==value,"toggle cannot replenish rises");
        c.resetConnection();
        thermal(c,334000,value,433,5000);
        thermal(c,335000,value,433,4500);
        check(thermal(c,343000,value,433,4500)==value-100,"new charge resets budgets");
    }

    private static void sharedTrimWindow(){
        for(int initial:new int[]{5499,5500}){
            ChargingCurrentControl c=new ChargingCurrentControl();
            int budget=initial<5500?5:6;
            int base=initial/100*100;
            thermal(c,0,initial,425,6000);
            thermal(c,1000,base,425,5400);
            for(int i=1;i<=8;i++){
                if(i==3)c.reset();
                int temp=i<=2?425:432;
                Decision d=tick(c,1000+i*8000L,base,temp,4100,5400,true);
                check(d.thermalLimit()==base-Math.min(budget,i)*100,"shared trim count "+initial+" step "+i);
            }
        }
        ChargingCurrentControl c=new ChargingCurrentControl();
        thermal(c,0,3600,420,6000);
        thermal(c,1000,3600,439,5400);
        for(int s=2;s<=15;s++){
            Decision d=tick(c,s*1000L,3600,439,4100,5400,true);
            check(d.thermalLimit()==(s<7?3600:3500),"raw +0.9 overrides the higher forecast floor "+s);
        }
        // A stale pre-crossing sample must not falsely satisfy the 10% drop.
        c.resetConnection();
        thermal(c,0,6000,419,8000);
        thermal(c,4000,6000,420,5000);
        check(thermal(c,10000,6000,420,5000)==5800,"stale gauge baseline discarded");
        check(thermal(c,16000,5800,420,0)==5600,"zero reading cannot end probe");
        check(thermal(c,22000,5600,420,Double.NaN)==5400,"missing reading cannot end probe");
        check(thermal(c,28000,5400,420,4500)==5400,"exact 10% stops first reduction");
    }

    private static void independentThermalLimit(){
        // Same temperatures and measured current. The second run is clamped by voltage.
        ChargingCurrentControl low=new ChargingCurrentControl(),high=new ChargingCurrentControl();
        int a=6000,b=6000;
        for(int s=0;s<=60;s++){
            int temp=s<2?390:s<24?435:s<30?450:s<40?445:400;
            int measured=s<3?6000:5200;
            Decision l=tick(low,s*1000L,a,temp,4100,measured,true);
            Decision h=tick(high,s*1000L,b,temp,4545,measured,true);
            a=l.output;b=h.output;
            check(l.thermalLimit()==h.thermalLimit(),"thermal decisions diverged at "+s);
            if(s==0)check(b==5600,"voltage reduction before probe");
            // The initial warming trend reaches +1.5 before settling into the slower bands.
            if(s==22)check(h.thermalLimit()==5800&&b==1000,"voltage cannot consume thermal headroom "+h.thermalLimit()+" / "+b);
            if(s==24)check(h.thermalLimit()==2000&&a==2000&&b==1000,"independent 2 A");
            if(s==30)check(h.thermalLimit()==2500&&a==2500&&b==1000,"independent 2.5 A");
            if(s==60)check(h.thermalLimit()==3600&&b==1000,"thermal rise behind voltage cap");
        }
        for(int mv:new int[]{4100,4510,4520,4530}){
            ChargingCurrentControl c=new ChargingCurrentControl();
            Decision hot=tick(c,0,6000,450,mv,6000,true);
            Decision cooled=tick(c,1000,hot.output,445,mv,2000,true);
            check(hot.thermalLimit()==2000&&cooled.thermalLimit()==2500,"fixed limits at "+mv);
            check(cooled.output==(mv==4530?2000:2500),"separate voltage hold at "+mv);
        }
        ChargingCurrentControl c=new ChargingCurrentControl();
        tick(c,0,6000,450,4545,6000,true);
        check(tick(c,1000,2000,450,4545,2000,true).output==1600,"voltage still protects");
        for(int ms=1200;ms<=3800;ms+=200){
            Decision d=tick(c,ms,1600,450,4100,1600,true);
            check(d.output==1600&&d.thermalLimit()==2000,"extra event cannot jump back to fixed level");
        }
    }

    private static void thermalCadence(){
        for(int t:new int[]{425,435,440,445,-1}){
            ChargingCurrentControl c=new ChargingCurrentControl();
            int current=6000;
            for(int s=0;s<=40;s++){
                int temp=t==-1?(s/4%2==0?445:444):t;
                Decision d=tick(c,s*1000L,current,temp,4100,s==0||t==425?6000:5400,false);
                c.applied(d,s*1000L+30);
                current=d.output;
                int from=t==425?0:1;
                int interval=t==425||t==445?6:t==435?12:8;
                int expected=6000-Math.max(0,s-from)/interval*(t==425?200:100);
                if(t==-1)check(current<=6000-Math.max(0,s-from)/8*100&&current>=6000-Math.max(0,s-from)/6*100,
                    "changing band preserves time at "+s);
                else check(current==expected,"thermal interval "+t+" at "+s+" actual "+current);
            }
        }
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
                int start=stage==Stage.HIGH_SOC?800:1500;
                // At 4350 mV only the primary stage has reached its half-rise threshold.
                int probeStart=1+(5000-start+199)/200;
                int max=5000-Math.min(3,Math.max(0,s-probeStart)/6)*200;
                check(d.output==Math.min(max,start+s*200)&&!d.voltageHandoff,
                    "startup near target "+stage+" second "+s);
                c.applied(d,s*1000L);
                current=d.output;
            }
        }

        // A single initial crossing survives cooling during startup; compare at full current.
        for(int firstTemp:new int[]{419,420}){
            ChargingCurrentControl brief=new ChargingCurrentControl();
            int requested=5000;
            for(int s=0;s<=20;s++){
                brief.observe(s*1000L,380,s==0?firstTemp:400,4100,new VoltageLimits(4570,Stage.PRIMARY));
                Decision d=brief.decide(s*1000L,430,5000,requested,s>0,false,Stage.PRIMARY,requested);
                if(s>=9)check(d.output==(firstTemp==420&&s>=16?4800:5000),"brief startup crossing "+firstTemp+" at "+s);
                brief.applied(d,s*1000L);
                requested=d.output;
            }
        }
        // Allow a real probe after the ramp instead of counting the startup samples.
        ChargingCurrentControl c=new ChargingCurrentControl();
        int current=1000;
        for(int s=0;s<=35;s++){
            c.observe(s*1000L,425,425,4350,new VoltageLimits(4500,Stage.HIGH_SOC));
            Decision d=c.decide(s*1000L,430,5000,current,s>0,false,Stage.HIGH_SOC,current);
            if(s>=21)check(d.output==(s<28?5000:s<34?4800:4600),"probe after completed ramp "+s);
            c.applied(d,s*1000L);
            current=d.output;
        }
        c.resetConnection();
        step(c,0,1000,425,4350,false,false);
        check(step(c,1000,800,445,4350,true,false).output==800,"hot hold during startup");
        for(int s=2;s<=60;s++){
            Decision d=step(c,s*1000L,800,390,4350,true,false);
            if(d.output>800)break;
            check(s<60,"cooling after a transient hot reading must resume startup");
        }
        c.resetConnection();
        for(int s=0;s<5;s++)step(c,s*1000L,1000,425,4350,s>0,false);
        check(step(c,5000,1000,425,4485,true,false).voltageHandoff,"voltage still takes priority");
    }

    private static void voteDropout(){
        // Same input trace as a continuous charge, except that the effective
        // voter briefly changes while the battery is near the target.
        for(Stage stage:Stage.values()){
            ChargingCurrentControl uninterrupted=new ChargingCurrentControl(),lost=new ChargingCurrentControl();
            VoltageLimits limits=new VoltageLimits(4570,stage);
            int current=6000;
            for(int s=0;s<=180;s++){
                long now=s*1000L;
                int t=s<2?442:s<132?444-Math.min((s-2)/9,14):425;
                uninterrupted.observe(now,t,t,4100,limits);
                lost.observe(now,t,t,4100,limits);
                Decision expected=uninterrupted.decide(now,430,6000,current,true,false,stage,current);
                boolean missing=s==2||s==6;
                Decision actual=lost.decide(now,430,6000,missing?9000:current,!missing,false,stage,current);
                check(actual.output==expected.output&&actual.demand==expected.demand&&
                    actual.thermalLimit()==expected.thermalLimit(),"vote recovery "+stage+" at "+s);
                if(s==2)check(actual.output==6000,"no second cold start");
                if(s==6)check(actual.output==5800,"probe reduction still due during dropout");
                uninterrupted.applied(expected,now);
                lost.applied(actual,now);
                current=actual.output;
            }
        }
        ChargingCurrentControl c=new ChargingCurrentControl();
        primary(c,0,6000,4100,true);
        for(int ms:new int[]{1000,2000,3000})
            check(primary(c,ms,8000,4100,false).output==6000,"no increase without vote "+ms);
        check(primary(c,3001,8000,4100,false).output==1500,"rewrites cannot prolong recovery");
        check(primary(c,4000,1500,4100,false).output==1500,"expired recovery honors lower vote");
        check(primary(c,5000,8000,4100,false).output==1500,"expired recovery cannot raise either");
        c.resetConnection();
        primary(c,0,6000,4100,true);
        check(primary(c,1000,3650,4100,false).output==3650,"honor lower driver current");
        check(primary(c,2000,8000,4100,false).output==3650,"never restore stale higher output");
        c.forgetVote();
        check(primary(c,2100,8000,4100,false).output==1500,"intentional release invalidates vote");
        c.resetConnection();
        primary(c,0,6000,4100,true);
        check(primary(c,1000,8000,4545,false).output==5600,"rapid reduction still applies");
        check(step(c,2000,1900,340,4486,false,false).voltageHandoff,"handoff during dropout");
        c.reset();
        check(primary(c,2000,8000,4100,false).output==1500,"protocol switch starts over");
        c.resetConnection();
        primary(c,0,6000,4100,true);
        check(step(c,1000,8000,380,4100,false,true).output==1000,"voltage restart has priority");
        c.resetConnection();
        primary(c,0,6000,4100,true);
        check(step(c,1000,8000,450,4100,false,false).output==2000,"measured heat has priority");
        check(step(c,2000,8000,445,4100,false,false).output==2000,"defer rise until vote returns");
        c.resetConnection();
        primary(c,0,6000,4100,true);
        c.resetConnection();
        check(primary(c,1000,8000,4100,false).output==1500,"new cable session");
        check(primary(c,2000,1500,4100,true).output==1900,"first confirmed rise");
        check(primary(c,3000,1900,4100,false).output==1900,"missing vote blocks rise");
        check(startupTick(c,4000,Stage.PRIMARY,2,1900,1614,4100,true,true).output==1900,"dropout keeps 85% threshold");
        check(primary(c,5000,1900,4100,true).output==2300,"confirmed after dropout");
    }

    private static void temperatureSwitch(){
        ChargingCurrentControl hot=new ChargingCurrentControl();
        VoltageLimits limits=new VoltageLimits(4500,Stage.PRIMARY);
        hot.observe(0,450,450,4100,limits);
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
        voltage.observe(0,null,null,4486,high);
        Decision tail=voltage.decide(0,430,8000,1900,true,false,Stage.HIGH_SOC,1900,false);
        check(tail.output==1500&&tail.voltageHandoff,"off preserves voltage regulation and handoff");
    }

    private static void ppsTargetCeiling(){
        for(Stage stage:Stage.values()){
            VoltageLimits capped=new VoltageLimits(4510,stage,false,4460);
            VoltageLimits plain=new VoltageLimits(4510,stage);
            check(capped.targetMv==4460&&capped.limitMv==4510&&capped.rapidMv==plain.rapidMv
                &&capped.protectionMv==plain.protectionMv&&capped.rampEndMv==plain.rampEndMv,"only target capped");
            check(new VoltageLimits(4460,stage,false,4460).targetMv==4460-stage.targetOffset,"no target increase");
            ChargingCurrentControl c=new ChargingCurrentControl();
            c.observe(0,410,400,4460,capped,true);
            check(!c.voltageNeedsReduction(),"at PPS target");
            c.observe(1000,410,400,4470,capped,true);
            check(c.voltageNeedsReduction(),"PPS feedback uses lowered target");
            check(c.observe(2000,340,340,4460,plain,true).targetMv==plain.targetMv,"uncapped after cooling");
            for(boolean stable:new boolean[]{false,true}){
                c=new ChargingCurrentControl();
                c.setStableMode(stable);
                int ma=4000;
                for(int s=0;s<=55;s++){
                    int mv=s==0?(stable?4440:4460):c.activeLimits().targetMv;
                    c.observe(s*1000L,380,380,mv,capped,true);
                    Decision plan=c.decide(s*1000L,430,6000,ma,true,false,stage,ma);
                    c.applied(plan,s*1000L);
                    ma=plan.output;
                    VoltageLimits live=c.activeLimits();
                    check(live.targetMv==Math.min(4460,live.baseTargetMv),"retain PPS cap across target changes");
                }
                check(c.activeLimits().targetMv==4460,"PPS cap after automatic target raise");
            }
        }
    }

    private static int loggedTick(ChargingCurrentControl c,ChargeEvents events,long now,int current,
                                  int temp,int mv,int measured,boolean owned){
        c.observe(now,380,temp,mv,new VoltageLimits(4570,Stage.PRIMARY));
        Decision plan=c.decide(now,430,8000,current,owned,false,Stage.PRIMARY,measured);
        check(!plan.voltageHandoff,"expected a writable decision");
        events.applied(now,AdvancedChargePolicy.UFCS,false,plan.output,c.applied(plan,now),false,mv,380,temp,"",0);
        return plan.output;
    }

    private static void adjustmentEvents(){
        ChargingCurrentControl c=new ChargingCurrentControl();
        ChargeEvents log=new ChargeEvents();
        int ma=loggedTick(c,log,0,6000,380,4100,6000,false);
        ma=loggedTick(c,log,1000,ma,380,4100,6000,true);
        check(ma==1900&&log.drain().size()==1,"startup is not thermal recovery");
        ma=loggedTick(c,log,2000,ma,380,4545,6000,true);
        loggedTick(c,log,2100,ma,380,4545,6000,true);
        var entries=log.drain();
        check(entries.size()==1&&entries.get(0).kind.equals("voltage")&&entries.get(0).mv==4545&&
            entries.get(0).fromMa==1900&&entries.get(0).toMa==1500,"one applied voltage step");

        for(boolean stable:new boolean[]{false,true}){
            c=new ChargingCurrentControl();log=new ChargeEvents();
            c.setStableMode(stable);
            ma=loggedTick(c,log,0,6000,380,4100,6000,true);
            ma=loggedTick(c,log,1000,ma,380,4570,5000,true);
            loggedTick(c,log,2000,ma,380,4570,3500,true);
            entries=log.drain();
            check(entries.size()==2&&entries.get(1).kind.equals("voltage_clamp")&&entries.get(1).toMa==4000,
                "clamp recorded only at crossing");
        }
        c=new ChargingCurrentControl();log=new ChargeEvents();
        ma=loggedTick(c,log,0,6000,380,4100,6000,true);
        ma=loggedTick(c,log,1000,ma,452,4545,6000,true);
        ma=loggedTick(c,log,2000,ma,451,4100,6000,true);
        entries=log.drain();
        check(entries.size()==3&&entries.get(1).kind.equals("thermal")&&entries.get(2).kind.equals("thermal_rise")&&
            entries.get(2).fromMa==1500&&entries.get(2).toMa==2000,"thermal wins, then fixed recovery");

        for(int finalVoltage:new int[]{4100,4510,4530}){
            c=new ChargingCurrentControl();log=new ChargeEvents();ma=6000;
            for(int s=0;s<=9;s++)ma=loggedTick(c,log,s*1000L,ma,433,4100,s==0?5000:4500,true);
            check(ma==5900,"thermal trim active");
            log.drain();
            // Filtered temperature enters the recovery band at 14 s. At 26 s the
            // voltage forecast can permit, hold or reverse the requested increase.
            for(int s=10;s<=26;s++)
                ma=loggedTick(c,log,s*1000L,ma,429,s==26?finalVoltage:4100,4500,true);
            entries=log.drain();
            if(finalVoltage==4510)check(entries.isEmpty()&&ma==5900,"masked recovery is not an applied increase");
            else if(finalVoltage==4530)check(entries.size()==1&&entries.get(0).kind.equals("voltage")&&ma==5800,
                "only the winning voltage cut is reported");
            else check(entries.size()==1&&entries.get(0).kind.equals("thermal_rise")&&entries.get(0).fromMa==5900&&
                entries.get(0).toMa==6000&&entries.get(0).skin==429,"paced thermal recovery with sensors");
        }
    }

    public static void main(String[] args){
        adjustmentEvents();
        ppsTargetCeiling();
        voteDropout();
        independentThermalLimit();
        thermalCadence();
        startupNearTarget();
        temperatureSwitch();
        hotFirstTakeover();
        fixedAndPause();
        probeAndFloors();
        probeFloorRecovery();
        boundedSteps();
        sharedTrimWindow();
        primaryStart();
        startupConfirmation();
        adapterStartupCadence();
        startupHalfRise();
        startupRampEnd();
        voltageBands();
        voltageClamp();
        voltageCadence();
        sustainedVoltageControl();
        stableHighSocInitial();
        stableVoltageControl();
        stableReductions();
        stableStartup();
        risingHandoff();
        highSocStart(false);
        highSocStart(true);
        ChargingCurrentControl limited=new ChargingCurrentControl();
        Decision first=step(limited,0,1000,380,4486,false,false);
        check(first.output==800&&!first.voltageHandoff,"initial current alone must not hand off");
        check(step(limited,1000,800,380,4486,true,false).voltageHandoff,"voltage limit without fixed hold");
        check(sample(Stage.HIGH_SOC,4000,380,4200,true,false).output>=4000,"continuous stage transition");
        check(sample(Stage.PRIMARY,1000,380,4200,false,false).output==1500,"primary stage start");
        for(Handoff rule:Handoff.values())for(boolean third:new boolean[]{false,true}){
            int soc=rule==Handoff.NORMAL?(third?92:95):(third?94:97);
            int initial=rule==Handoff.NORMAL?(third?88:92):(third?90:94);
            check(!rule.bySoc(true,initial-0.01,false,third)&&!rule.bySoc(true,initial,false,third)
                    &&rule.bySoc(true,initial+0.01,false,third)&&rule.bySoc(true,soc,false,third),
                "initial SOC limit "+rule+" "+third);
            for(int pct=initial+1;pct<soc;pct++)
                check(rule.bySoc(true,pct,false,third)&&!rule.bySoc(true,pct,true,third),
                    "only an existing session continues in the gap "+rule+" "+third+" "+pct);
            check(!rule.bySoc(true,soc-0.01,true,third)&&rule.bySoc(true,soc,true,third)&&rule.bySoc(true,100,true,third),
                "active SOC limit "+rule+" "+third);
            check(!rule.bySoc(false,99,true,third)&&!rule.bySoc(true,Double.NaN,true,third)&&!rule.bySoc(true,101,false,third),
                "invalid SOC");
        }
        check(Handoff.at(350)==Handoff.WARM&&Handoff.at(349)==Handoff.NORMAL,"35 C boundary");
        check(!Handoff.at(350).bySoc(true,94,false,false)&&Handoff.at(349).bySoc(true,94,false,false),"initial original on cooling");
        check(!Handoff.at(350).bySoc(true,90,false,true)&&Handoff.at(349).bySoc(true,90,false,true),"initial third party on cooling");
        check(!Handoff.at(350).bySoc(true,95,true,false)&&Handoff.at(349).bySoc(true,95,true,false),"original on cooling");
        check(!Handoff.at(350).bySoc(true,92,true,true)&&Handoff.at(349).bySoc(true,92,true,true),"third party on cooling");
        Decision exact=sample(Stage.HIGH_SOC,1900,349,4556,true,false);
        check(exact.output==1500&&exact.voltageHandoff,"1.5 A boundary");
        check(sample(Stage.HIGH_SOC,1800,349,4556,true,false).voltageHandoff,"below 1.5 A");
        check(!sample(Stage.HIGH_SOC,2000,349,4556,true,false).voltageHandoff,"above 1.5 A");
        check(!sample(Stage.HIGH_SOC,1900,350,4556,true,false).voltageHandoff,"35 C delays handoff");
        Decision warm=sample(Stage.HIGH_SOC,1500,350,4556,true,false);
        check(warm.output==1100&&warm.voltageHandoff,"warm handoff includes exactly 1.1 A");
        check(!sample(Stage.HIGH_SOC,1600,350,4556,true,false).voltageHandoff,"above 1.1 A stays under control");
        Decision under=sample(Stage.HIGH_SOC,1300,350,4556,true,false);
        check(under.output==1000&&under.voltageHandoff,"below 1 A before safe driver clamp");
        check(!sample(Stage.PRIMARY,1500,349,4556,true,false).voltageHandoff,"early stage");
        check(!sample(Stage.HIGH_SOC,2400,450,4300,true,false).voltageHandoff,"thermal limit");
        check(!sample(Stage.HIGH_SOC,1900,349,4300,true,false).voltageHandoff,"low current alone");
        check(!sample(Stage.HIGH_SOC,5000,349,4556,false,false).voltageHandoff,"initial floor");
        check(!sample(Stage.HIGH_SOC,5000,349,4556,true,true).voltageHandoff,"restart floor");
        for(boolean enabled:new boolean[]{false,true})for(boolean shell:new boolean[]{false,true}){
            ChargingCurrentControl c=new ChargingCurrentControl();
            VoltageLimits v=new VoltageLimits(4570,Stage.HIGH_SOC);
            c.observe(0,shell?340:350,shell?350:340,4556,v);
            Decision hot=c.decide(0,430,8000,1900,true,false,Stage.HIGH_SOC,500,enabled);
            check(hot.output==1500&&!hot.voltageHandoff,"either sensor delays, not measured current or toggle");
            c.applied(hot,0);
            c.observe(100,349,349,4556,v);
            check(c.decide(100,430,8000,1500,true,false,Stage.HIGH_SOC,500,enabled).voltageHandoff,
                "cooling re-evaluates voltage limit immediately");
        }
        System.out.println("Charging: relative pause, thermal steps, budgets, handoff and startup passed");
    }
}
