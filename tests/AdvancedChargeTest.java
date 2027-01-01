package cn.astriafr.acobattery.daemon;

import java.nio.ByteBuffer;
import java.nio.file.*;
import java.io.*;
import java.util.Arrays;
import java.util.zip.*;
import org.json.JSONObject;
import static cn.astriafr.acobattery.daemon.AdvancedChargePolicy.*;

public final class AdvancedChargeTest {
    private static int count;
    private static void check(boolean condition,String message){
        count++;
        if(!condition)throw new AssertionError(message);
    }
    private static void matrix(){
        int cases=0;
        for(int type:new int[]{PPS,UFCS,AP})for(int mask=0;mask<(type==PPS?8:16);mask++){
            boolean core=(mask&1)!=0&&(mask&2)!=0;
            boolean complete=(mask&4)!=0&&(type==PPS||(mask&8)!=0);
            int expected=!core?BASIC:complete?COMPLETE:PARTIAL;
            for(int phy:new int[]{2,3})for(int tfg:new int[]{0,TFG})
                check(grade(type,phy,mask|tfg)==expected,"grade "+type+"/"+mask);
            if(type==AP)for(int phy:new int[]{-1,0,1,4})
                check(grade(type,phy,mask)==BASIC,"ADSP/unknown");
            cases++;
        }
        check(cases==40&&grade(13,2,31)==BASIC&&grade(0,3,31)==BASIC,"matrix");
        check(!high(PPS,5500)&&high(PPS,5501)&&!high(AP,6500)&&high(AP,6501)&&!high(UFCS,6500),"VBUS boundary");
        check(quantize(AP,299)==0&&quantize(AP,300)==300&&quantize(AP,399)==300&&quantize(AP,13000)==12700,"AP steps");
        check(quantize(UFCS,999)==950&&quantize(PPS,999)==999,"other steps");
        check(busCurrent(2000,1,true)==1000&&busCurrent(2000,1,false)==2000&&busCurrent(2000,2,true)==2000,"units");
        check(Double.isNaN(busCurrent(2000,0,true)),"cell count unknown");
        String votes="PPS_CURR: DEBUG_FORCE_CLIENT: en=1 v=7500\nPPS_CURR: TFG_VOTER: en=1 v=2300\n";
        check(AdvancedChargeDevice.safety(votes,5000)==5000,"nonzero TFG vote");
        for(String client:new String[]{"BATT_TEMP","BCC","CONNECTOR_TEMP","MAX","TFG","CP_FAULT"}){
            String prefix="PPS_CURR: "+client+"_VOTER: en=1 v=";
            check(AdvancedChargeDevice.safety(prefix+"2300\n",5000)==5000,"nonzero "+client);
            check(AdvancedChargeDevice.safety(prefix+"0\n",5000)==0,"stop "+client);
        }
        check(AdvancedChargeDevice.safety(votes+"PPS_CURR: USBTEMP_VOTER: en=1 v=0\n",5000)==0,"USB stop");
        for(String separator:new String[]{" ",", ",",\t"}){
            String usb="COOL_DOWN: USB_VOTER: en=1"+separator+"v=2";
            check(AccelerationVotes.hasUsbCoolDownVote(usb),"USB cooldown is independent of voter formatting");
            check(!AccelerationVotes.hasUsbCoolDownVote(usb.replace("en=1","en=0"))&&
                !AccelerationVotes.hasUsbCoolDownVote(usb.replace("v=2","v=0")),"ignore inactive cooldown");
            String status="PPS_CURR: BASE_MAX_VOTER: en=1, v=5000\n"+
                "PPS_CURR: MAX_VOTER: en=1"+separator+"v=3000\n"+
                "UFCS_CURR: ADAPTER_IMAX_VOTER: en=1"+separator+"v=1000\n";
            check(AdvancedPps55.ratedVote(status,"PPS_CURR")==3000&&AdvancedPps55.ratedVote(status,"UFCS_CURR")==0,
                "preserve offsets for multiline PPS ratings");
            int imax=AdvancedPps55.vote(status,"UFCS_CURR","ADAPTER_IMAX_VOTER");
            check(imax==1000&&AdvancedPower.placeholder(UFCS,9000,4000,true,80000,65000,imax,false),
                "later UFCS adapter vote participates in power check");
        }
        for(String voter:new String[]{"DUAL_CELLS_PROTECTION_VOTER","PPS_IBAT_ABNOR_VOTER","VBUS_ADJ_RETRY_VOTER",
            "OCPB_OPLUS_STG_VOTER","PR_ADAPTER_LIMIT_VOTER"}){
            boolean pr=voter.startsWith("PR_");
            String node=pr?"UFCS_CURR":"PPS_CURR";
            String prefix=node+": "+voter+": ";
            String[] source={""};
            check(AdvancedChargeDevice.safety(prefix+"en=1, v=5000",6000,source,true)==5000&&voter.equals(source[0]),"cap "+voter);
            check(AdvancedChargeDevice.safety(prefix+"en=0 v=2000",6000)==6000,"inactive "+voter);
            check(AdvancedChargeDevice.safety(prefix+"en=1 v=0",6000)==0,"stop "+voter);
            check(ChargeAnomalies.protection(voter)!=pr,"fault attribution "+voter);
        }
        check(AdvancedChargeDevice.safety("UFCS_CURR: PR_VOTER: en=1 v=1200",6000)==6000,"PR plateau");
        check(AdvancedChargeDevice.safety("UFCS_CURR: PR_ADAPTER_LIMIT_VOTER: en=1 v=3700\n"+
            "UFCS_CURR: BASE_MAX_VOTER: en=1 v=4400",6000)==3700,"UFCS adapter protection wins");
    }
    private static void tfg(){
        Tfg g=new Tfg(10);
        check(g.update(0,new long[]{1,800,10},6000)==6000&&!g.watching,"ignore inherited sample");
        check(g.update(1000,new long[]{1,720,11},6000)==6000&&g.watching,"72");
        check(g.update(2000,new long[]{1,740,12},6000)==6000,"74 stable");
        check(g.update(3000,new long[]{1,750,13},6000)==5550&&g.prediction==780,"75 rising");
        check(g.update(4000,new long[]{1,775,14},6000)==4950,"77.5");
        check(g.update(19000,new long[]{1,775,14},6000)<4950,"15s fresh");
        check(g.update(19001,new long[]{1,775,14},6000)==6000&&!g.watching,"stale");
        check(g.update(20000,new long[]{1,785,15},6000)==910&&g.watching,"78.5 immediate floor");
        check(g.update(21000,new long[]{1,775,16},6000)==910,"hard backoff remains at floor");
        check(g.update(22000,null,6000)==6000&&!g.watching,"read failure");
        check(g.update(23000,new long[]{1,800,16},6000)==6000&&!g.watching,"no duplicate after error");
        for(long[] invalid:new long[][]{{1,800},{0,800,1},{1,1501,2},{1,-401,3},{1,700,0}})
            check(g.update(24000,invalid,6000)==6000&&!g.watching,"invalid TFG");
        g.update(25000,new long[]{1,690,17},6000);
        g.update(27000,new long[]{1,710,18},6000);
        check(g.watching&&g.prediction==740,"predictive entry");
        g.update(28000,new long[]{1,680,19},6000);
        check(!g.watching,"release");
    }
    private static void termination(){
        Termination t=new Termination();
        check(!t.step(0,true,100,4500,4500,1100)&&!t.step(0,true,100,4500,4500,1100),"duplicate");
        check(!t.step(1000,true,100,4500,4500,1100)&&t.step(2000,true,100,4500,4500,1100),"3 hits");
        check(!t.step(3000,true,100,4500,4500,Double.NaN)&&!t.step(4000,true,100,4500,4500,-2),"broken");
        for(int i=0;i<=30;i++)check(t.step(5000+i*1000,true,98,4485,4500,350)==(i==30),"tail "+i);
        check(!t.step(36000,false,98,4485,4500,350)&&!t.step(37000,true,98,4484,4500,350),"CV and voltage");
        t.clear();
        for(int ms=0;ms<=400;ms+=200)check(!t.step(ms,true,100,4500,4500,1000-ms),"subsecond term");
        check(t.hits==1,"gauge jitter cannot count three times");
        check(!t.step(450,true,100,4500,4500,1200)&&t.hits==0,"invalidating frame interrupts dwell");
        Connection c=new Connection();c.done=true;
        check(!c.hold(0,320,95,495).isEmpty()&&c.hold(0,320,94,495).isEmpty(),"resume below 95");
        Connection protectedSession=new Connection();
        protectedSession.done=protectedSession.locked=true;
        check(!protectedSession.hold(0,320,94,495).isEmpty()&&!protectedSession.done&&protectedSession.locked,
            "recharge never clears protection lock");
        check(!c.hold(0,149,60,495).isEmpty()&&!c.hold(0,169,60,495).isEmpty()&&c.hold(0,170,60,495).isEmpty(),"cold hysteresis");
        check(!c.hold(0,495,60,495).isEmpty()&&!c.hold(0,476,60,495).isEmpty()&&c.hold(0,474,60,495).isEmpty(),"hot hysteresis");
    }
    private static void feedback(){
        Feedback f=new Feedback();
        f.update(100,4200,1200);
        f.update(1100,4260,1800);
        check(f.resistance==100&&!f.highR,"first resistance");
        f.update(2100,4200,1200);
        check(f.highR&&f.effective(false)==100,"two resistance hits");
        check(f.busResistance(1,false)==200&&f.busResistance(2,false)==100,"resistance units");
        f=new Feedback();
        for(int n=0;n<=5;n++)f.update(1000*n,4150+30*n,500+300*n);
        check(f.highR&&f.resistance==100,"wide resistance");
        Limits l=new Limits(PPS,4560,4480,false,0,0);
        f.update(9000,l.stop,2800);
        check(f.slow,"slow gauge");
        f.update(10000,l.stop+1,2800);
        check(!f.slow,"gauge recovered");
        Feedback glitch=new Feedback();
        glitch.update(0,4350,753);
        glitch.update(1000,4220,0);
        glitch.update(2000,4350,753);
        check(!glitch.highR&&glitch.resistance==0,"exclude zero-current endpoints");
        for(int i=1;i<=7;i++)f.update(10000+i*1000,i%2==1?4400:4355,i%2==1?3800:2800);
        check(!f.highR&&f.resistance<=80,"clear high resistance after low samples");
        for(int cells:new int[]{1,2}){
            int scale=cells==1?2:1;
            var p=new AdvancedChargePolicy(PPS,l,new Connection(),0);
            p.applied(p.step(0,l.stop-30,90,2000*scale,cells,320,320,410,5000,5000,null,false));
            int brake=p.step(1000,l.stop,90,2000*scale,cells,320,320,410,5000,5000,null,false);
            check(brake==2000-Math.min(200,250/scale),"paced predictive brake "+cells+"S");
        }
        Connection c=new Connection();
        AdvancedChargePolicy a=new AdvancedChargePolicy(PPS,l,c,0);
        for(int i=0;i<6;i++){
            int out=a.step(1000*i,l.target,100,1000,2,320,320,410,5000,5000,null,false);
            check(out>0&&a.term.hits==1&&!c.done,"no duplicate term "+i);
            a.applied(out);
        }
        check(a.step(6000,l.target,100,1000,2,320,320,410,5000,5000,null,false)==0&&c.locked&&!c.done,"stale handoff");
        a=new AdvancedChargePolicy(PPS,l,new Connection(),0);
        for(int i=0;i<3;i++){
            int out=a.step(1000*i,l.target,100,1000-i,2,320,320,410,5000,5000,null,false);
            check(a.connection.done==(i==2),"fresh frames "+i);
            a.applied(out);
        }
    }
    private static void ppsHold(){
        Limits l=new Limits(PPS,4540,4480,false,0,0);
        var g=new AdvancedChargePolicy(PPS,l,new Connection(),0);
        check(g.lead(l.stop,88,2,false)==200&&g.lead(l.warn,88,2,false)==350,"PPS CV margins");
        check(g.lead(l.warn-1,88,2,false)==600&&g.lead(3900,44,2,false)==900,"PPS open margins");
        g.feedback.slow=true;
        check(g.lead(l.warn,88,2,false)==200&&g.lead(l.warn-1,88,2,false)==400,"PPS slow margins");
        for(int type:new int[]{AP,UFCS}){
            var other=new AdvancedChargePolicy(type,l,new Connection(),0);
            check(other.lead(4400,80,1,false)==450&&other.lead(4400,80,2,false)==700,"equivalent lead "+type);
        }
        AdvancedChargePolicy a=new AdvancedChargePolicy(PPS,l,new Connection(),0);
        int first=a.step(0,3900,40,1500,2,300,300,420,5000,5000,null,false);
        check(first==1500,"PPS initial");a.applied(first);
        int raised=a.step(1000,3901,40,1600,2,300,300,420,5000,5000,null,false);
        check(raised==2000,"PPS 500 mA rise");a.applied(raised);
        int held=a.step(2000,3902,40,1850,2,300,300,420,5000,5000,null,false);
        check(held==raised,"PPS hold integrated");a.applied(held);
        int lag=a.step(3000,3903,40,1680,2,300,300,420,5000,5000,null,false);
        check(lag==held&&a.request==held&&"PPS 等待电流".equals(a.source),"84% blocks rise after settle");a.applied(lag);
        int again=a.step(4000,3904,40,1700,2,300,300,420,5000,5000,null,false);
        check(again==held+500,"PPS resumes at exactly 85%");a.applied(again);
        int cut=a.step(5000,3905,40,2300,2,300,300,420,5000,1700,null,false);
        check(cut==1700,"hardware limit wins during PPS hold");a.applied(cut);
        int over=a.step(6000,l.hardRed,40,2300,2,300,300,420,5000,5000,null,false);
        check(over<cut,"overvoltage cut wins during hold");

        for(int cells:new int[]{1,2}){
            int scale=cells==1?2:1;
            var p=new AdvancedChargePolicy(PPS,l,new Connection(),0);
            p.applied(p.step(0,3900,40,5000*scale,cells,300,300,420,6000,6000,null,false));
            for(int i=1;i<=22;i++){
                int ma=p.step(i*1000,3900+i,40,4250*scale-1,cells,300,300,420,6000,6000,null,false);
                check(ma==5000&&p.request==5000,"no timeout below 85% "+cells+"S");
                p.applied(ma);
            }
            int ma=p.step(23000,3923,40,4250*scale,cells,300,300,420,6000,6000,null,false);
            check(ma>5000,"5 A confirmed at 4.25 A "+cells+"S");p.applied(ma);
            ma=p.step(26000,3924,40,3000*scale,cells,300,300,420,6000,3500,null,false);
            check(ma==3500,"protection while waiting for current");p.applied(ma);
            check(p.step(27000,3925,40,3000*scale,cells,300,300,420,6000,6000,null,false)>3500,
                "confirm against reduced write instead of old request");
        }
        for(int type:new int[]{UFCS,AP}){
            var p=new AdvancedChargePolicy(type,new Limits(type,4540,4480,false,0,0),new Connection(),0);
            p.applied(p.step(0,3900,40,5000,2,300,300,420,8000,8000,null,false));
            check(p.step(1000,3901,40,4100,2,300,300,420,8000,8000,null,false)>5000,"non-PPS ramp "+type);
        }

        // The four-second pause applies to fine and coarse increases.
        a=new AdvancedChargePolicy(PPS,new Limits(PPS,4560,4480,true,0,0),new Connection(),0);
        a.applied(a.step(0,4495,50,3800,2,360,360,450,6000,6000,null,false));
        long now=0;
        for(int[] row:new int[][]{{4400,3400},{4399,3900},{4398,4000},{4397,4200}}){
            int ma=a.step(now+=1000,row[0],50,row[1],2,360,360,450,6000,6000,null,false);
            check(ma>0&&ma<=a.applied,"IR drop blocks PPS increases");
            a.applied(ma);
        }
        check(a.step(now+1000,4396,50,4200,2,360,360,450,6000,1700,null,false)==1700,"protection during IR drop");
    }

    private static void irDrop(){
        check(ChargingThermal.screenLit("1",()->false)&&!ChargingThermal.screenLit("0",()->true),"led_on priority");
        check(ChargingThermal.screenLit(null,()->true)&&!ChargingThermal.screenLit("?",()->false),"screen fallback");
        for(int type:new int[]{PPS,UFCS,AP}){
            Limits l=new Limits(type,4560,4480,true,0,0);
            for(int cells:new int[]{1,2})for(boolean screen:new boolean[]{false,true}){
                var a=new AdvancedChargePolicy(type,l,new Connection(),0);
                int scale=cells==1?2:1;
                a.applied(a.step(0,l.warn,50,3800*scale,cells,360,360,450,8000,8000,null,screen));
                int out=a.step(1000,l.warn-130,50,3400*scale,cells,360,360,450,8000,8000,null,screen);
                int maxFine=type==AP?100:type==UFCS?50:38;
                // On 1S the 350 mA lead bound can independently hold the first drop frame.
                check(screen?a.recoveryCeiling(8000,8000)==8000:a.recoveryCeiling(8000,8000)==out,"IR verification ceiling");
                a.applied(out);
                int next=a.step(2000,l.warn-131,50,3900*scale,cells,360,360,450,8000,8000,null,screen);
                check(screen?Math.max(out-3800,next-out)>maxFine:Math.max(out-3800,next-out)<=maxFine,
                    "IR screen and bus conversion "+type+"/"+cells+"/"+screen+" out="+out+" next="+next);
                a.applied(next);
                check(a.step(3000,l.warn-132,50,3600*scale,cells,360,360,450,8000,1600,null,screen)==1600,"IR preserves protection");
            }
            var conn=new Connection();
            var a=new AdvancedChargePolicy(type,l,conn,0);
            a.applied(a.step(0,l.warn,50,3800,2,360,360,450,8000,8000,null,true));
            a.lowInput(1000,l.warn-130);
            a=new AdvancedChargePolicy(type,l,conn,0);
            a.applied(a.step(2000,l.warn-130,50,3800,2,360,360,450,8000,8000,null,true));
            int out=a.step(3000,l.warn-131,50,3801,2,360,360,450,8000,8000,null,true);
            check(out<=3900&&a.recoveryCeiling(8000,8000)==out,"low rail survives same-protocol recheck");
            a.applied(out);
            a.step(4000,l.warn,50,4000,2,360,360,450,8000,8000,null,false);
            a.step(5000,l.warn-131,50,4001,2,360,360,450,8000,8000,null,false);
            check(a.recoveryCeiling(8000,8000)==8000,"low rail hold expires at 4 s");
        }
    }
    private static void cvEntry(){
        for(int type:new int[]{PPS,UFCS,AP})for(int cells:new int[]{1,2}){
            var l=new Limits(type,4560,4480,false,0,0);
            int scale=cells==1?2:1;
            for(boolean screen:new boolean[]{false,true}){
                var p=new AdvancedChargePolicy(type,l,new Connection(),0);
                int before=p.step(0,l.warn+4,84,4500*scale,cells,360,350,450,6000,6000,null,screen);
                check(!p.cv&&before==4500,"pre-CV baseline");p.applied(before);
                int out=p.step(1000,l.warn+5,85,3000*scale,cells,360,350,450,6000,6000,null,screen);
                check(p.cv&&p.request==4300&&out==4300,"paced CV entry "+type+"/"+cells+" got "+out);
                check(p.applied==4500,"entry leaves previous write intact");p.applied(out);
                out=p.step(2000,l.warn+6,86,2200*scale,cells,360,350,450,6000,6000,null,screen);
                check(p.request==4100&&out==4100,"continue entry trim with the same rate bound");
                p.applied(out);
                for(int i=3;i<=8;i++){
                    out=p.step(i*1000L,l.warn+6,86,3000*scale,cells,360,350,450,6000,6000,null,screen);
                    check(out==Math.max(3000,4500-200*i),"complete entry trim without overshoot");
                    p.applied(out);
                }
                out=p.step(9000,l.warn+6,86,2200*scale,cells,360,350,450,6000,6000,null,screen);
                check(out==(type==PPS?2800:3000),"one entry target, independent PPS tracking");
            }
            for(int raw:new int[]{0,200,3175,4800}){
                var p=new AdvancedChargePolicy(type,l,new Connection(),0);
                p.applied(p.step(0,l.warn-1,84,4500*scale,cells,360,350,450,6000,6000,null,false));
                int out=p.step(1000,l.warn,85,raw*scale,cells,360,350,450,6000,6000,null,false);
                int expected=raw==0?4500:Math.min(4500,Math.max(4300,raw));
                check(p.cv&&p.request==expected&&out==quantize(type,expected),"warning boundary "+type+"/"+raw);
            }
            var low=new AdvancedChargePolicy(type,l,new Connection(),0);
            low.applied(low.step(0,l.warn-2,84,4500*scale,cells,360,350,450,6000,6000,null,false));
            low.step(1000,l.warn-1,85,3000*scale,cells,360,350,450,6000,6000,null,false);
            check(low.cv&&low.request==4500,"SOC crossing below warn preserves voltage request");
            var gentle=new AdvancedChargePolicy(type,l,new Connection(),0);
            gentle.applied(gentle.step(0,l.stop-1,90,4500*scale,cells,360,350,450,6000,6000,null,false));
            check(!gentle.cv,"high SOC startup defers CV");
            int limited=gentle.step(1000,l.stop,90,3000*scale,cells,360,350,450,6000,2400,null,false);
            check(gentle.cv&&gentle.request==4300&&limited==2400,"gentle entry respects driver cap");
            var byVolt=new AdvancedChargePolicy(type,l,new Connection(),0);
            byVolt.applied(byVolt.step(0,l.target-1,80,4500*scale,cells,360,350,450,6000,6000,null,false));
            int out=byVolt.step(1000,l.target,80,3000*scale,cells,360,350,450,6000,6000,null,false);
            check(byVolt.cv&&out==4300,"voltage-triggered entry");
            byVolt.applied(out);
            int lowFrames=type==PPS?31:10;
            for(int i=1;i<=lowFrames;i++){
                int ma=byVolt.step(1000L*(i+1),l.warn+i%2,80,3000*scale,cells,360,350,450,6000,6000,null,false);
                byVolt.applied(ma);
                if(i<lowFrames)check(byVolt.cv,"CV low dwell "+type+"/"+i);
            }
            check(!byVolt.cv&&byVolt.applied>2000,"CV unlock");
            out=byVolt.step(1000L*(lowFrames+2),l.warn+2,85,2000*scale,cells,360,350,450,6000,6000,null,false);
            check(byVolt.cv&&out==byVolt.applied-200,"trim again after CV re-entry");
            var high=new AdvancedChargePolicy(type,l,new Connection(),0);
            high.applied(high.step(0,l.stop,80,4500*scale,cells,360,350,450,6000,6000,null,false));
            out=high.step(1000,l.hardRed,80,3000*scale,cells,360,350,450,6000,6000,null,false);
            check(high.cv&&out>0&&out<3000,"stronger voltage brake wins");
        }
    }
    private static int ppsFrame(AdvancedChargePolicy p,long now,int mv,int ma,int cells,boolean lit,int safe){
        int raw=cells==2?ma:ma*2;
        p.observeBus(now,9500,mv,raw,cells);
        int out=p.step(now,mv,74,raw,cells,403,395,430,6000,safe,null,lit);
        p.applied(out);
        return out;
    }

    private static void ppsCvResponse(){
        var l=new Limits(PPS,4560,4480,false,0,0);
        for(int cells:new int[]{1,2})for(boolean lit:new boolean[]{false,true}){
            var p=new AdvancedChargePolicy(PPS,l,new Connection(),0);
            ppsFrame(p,0,4550,5600,cells,lit,6000);
            int cut=ppsFrame(p,1000,4552,5600,cells,lit,6000);
            check(cut<5600,"first ordinary CV cut");
            check(ppsFrame(p,1500,4552,5599,cells,lit,6000)==cut,"current refresh alone waits");
            check(ppsFrame(p,2499,4554,5598,cells,lit,6000)==cut,"ordinary CV response time");
            int next=ppsFrame(p,2500,4555,5597,cells,lit,6000);
            check(next<cut,"ordinary CV cut after 1500 ms");
            check(ppsFrame(p,2600,4556,5596,cells,lit,6000)<next,"overvoltage bypasses response wait");

            p=new AdvancedChargePolicy(PPS,l,new Connection(),0);
            ppsFrame(p,0,4550,5600,cells,lit,6000);
            check(ppsFrame(p,1000,4513,4889,cells,lit,6000)==5600,"paired drop holds the last PPS write");
            check(ppsFrame(p,2000,4508,4450,cells,lit,6000)==5600,"no second cut while falling");
            check(ppsFrame(p,4000,4499,3980,cells,lit,6000)==5600,"fall window blocks raises too");
            check(ppsFrame(p,5000,4496,3690,cells,lit,6000)==5400,"one bounded hold per fall");
            check(ppsFrame(p,5500,4497,3800,cells,lit,6000)==5300,"half-second follow");
            check(ppsFrame(p,6000,4500,3850,cells,lit,3200)==3200,"driver ceiling overrides paced return");

            p=new AdvancedChargePolicy(PPS,l,new Connection(),0);
            ppsFrame(p,0,4550,5600,cells,lit,6000);
            check(ppsFrame(p,1000,4513,4889,cells,lit,4300)==4300,"driver ceiling overrides fall hold");
            check(ppsFrame(p,1500,4500,4250,cells,lit,6000)==4300,"never restore a previous higher write during hold");
            check(ppsFrame(p,2000,4560,4250,cells,lit,6000)<4300,"strong voltage brake during hold");

            for(int protection=0;protection<3;protection++){
                p=new AdvancedChargePolicy(PPS,l,new Connection(),0);
                ppsFrame(p,0,4550,5600,cells,lit,6000);
                ppsFrame(p,1000,4513,4889,cells,lit,6000);
                int raw=cells==1?9400:4700;
                if(protection==0){
                    p.observeBus(1500,9850,4508,raw,cells);
                    check(p.step(1500,4508,74,raw,cells,403,395,430,6000,6000,null,lit)<=4512,
                        "rail protection during PPS fall");
                }else if(protection==1){
                    check(p.step(1500,4508,74,raw,cells,452,395,430,6000,6000,null,lit)==1500,
                        "thermal ceiling during PPS fall");
                }else{
                    check(p.step(1500,4508,74,raw,cells,403,395,430,6000,6000,new long[]{1,785,1},lit)==910,
                        "TFG during PPS fall");
                }
            }

            p=new AdvancedChargePolicy(PPS,l,new Connection(),0);
            ppsFrame(p,0,4550,5600,cells,lit,6000);
            check(ppsFrame(p,1000,4549,4900,cells,lit,6000)==5400,"current dip alone is rate limited");
            ppsFrame(p,2000,4510,4450,cells,lit,6000);
            check(ppsFrame(p,2500,4522,4480,cells,lit,6000)==5300,"rebound restores paced pre-control");

            p=new AdvancedChargePolicy(PPS,l,new Connection(),0);
            ppsFrame(p,0,4550,5600,cells,lit,6000);
            for(int i=1;i<=58;i++)ppsFrame(p,i*500L,4500+i%2,5000,cells,lit,6000);
            check(p.cv,"many rapid samples cannot unlock CV early");
            ppsFrame(p,29500,4520,5000,cells,lit,6000);
            for(int i=0;i<29;i++)ppsFrame(p,30000+i*1000L,4500+i%2,5000,cells,lit,6000);
            check(p.cv,"target minus 30 mV restarts dwell");
            ppsFrame(p,63000,4501,5000,cells,lit,6000);
            check(p.cv,"poll gap restarts dwell");
        }
        // Two-second dual-cell trace: the same falling current is input to every replay.
        // Check the requests only, without treating them as a new battery measurement.
        var p=new AdvancedChargePolicy(PPS,l,new Connection(),0);
        int[] mv={4550,4544,4546,4555,4545,4513,4460,4432,4447,4448,4451,4455,4462,4472,4488,4500,4500,4515,4524,4539,4547,4534,4516,4517,4522,4529,4536,4543,4546,4547,4548,4543,4549,4550};
        int[] ma={5784,5609,5620,5795,5448,4889,3432,2892,3465,3487,3594,3699,3862,4156,4445,4717,4625,4881,5136,5418,5498,5271,4616,4634,4674,4906,5050,5124,5174,5158,5145,4980,5033,5111};
        ppsFrame(p,0,4548,5862,2,false,6000);
        for(int i=0;i<mv.length;i++){
            int prior=p.applied;
            int out=ppsFrame(p,2000L*(i+1),mv[i],ma[i],2,false,6000);
            check(p.cv&&out>0,"PPS remains in CV through the transient "+i);
            if(i==0)check(out==5784,"entry still retires excess lead");
            if(i>=5&&i<=7)check(out==prior,"no falling envelope ratchet "+i);
            if(i>=13&&i<=16)check(out>=prior-200,"bounded return to PPS tracking "+i);
        }
    }

    // Relative ms, highest cell mV, measured battery mA, battery temperature (0.1 C), recorded SOC.
    // One delayed update repeats the preceding voltage and current before interpolation.
    private static void ppsCvReplay(){
        int[][] samples={
            {274,4550,5801,403,74},{2274,4544,5609,403,74},{4274,4546,5620,403,74},{6274,4555,5795,403,74},
            {8274,4545,5448,403,74},{10274,4513,4889,402,74},{12314,4460,3432,401,74},{14313,4432,2892,401,74},
            {16370,4447,3465,401,74},{18370,4448,3487,401,74},{20370,4451,3594,400,75},{22370,4455,3699,400,75},
            {24370,4462,3862,400,75},{26370,4472,4156,400,75},{28370,4488,4445,400,75},{30371,4500,4717,401,75},
            {32370,4500,4625,401,75},{34370,4515,4881,401,75},{36396,4524,5136,401,75},{38397,4539,5418,401,75},
            {40397,4547,5498,402,75},{42397,4534,5271,402,76},{44398,4516,4616,401,76},{46397,4517,4634,401,76},
            {48397,4522,4674,401,76},{50505,4529,4906,401,76},{52506,4536,5050,402,76},{54506,4543,5124,402,76},
            {56522,4546,5174,402,76},{58532,4547,5158,402,76},{60531,4548,5145,402,76},{62531,4543,4980,402,77},
            {64531,4549,5033,402,77},{66531,4551,5111,402,77},{68532,4552,5096,402,77},{70532,4553,5089,402,77}
        };
        for(int held:new int[]{-1,5,6})for(boolean lit:new boolean[]{false,true})
        for(int input:new int[]{9250,9500,9650})for(int method=0;method<3;method++){
            int interval=input>=9600?500:1000;
            var p=new AdvancedChargePolicy(PPS,new Limits(PPS,4560,4480,false,0,0),new Connection(),0);
            p.step(0,4548,74,5767,2,402,395,430,6000,6000,null,lit);
            p.applied(5862);
            int idx=0;
            String id="PPS replay "+held+"/"+lit+"/"+input+"/"+method;
            for(int ms=382;ms<=70382;ms+=interval){
                while(samples[idx+1][0]<ms)idx++;
                int[] a=samples[idx],b=samples[idx+1];
                double w=(ms-a[0])/(double)(b[0]-a[0]);
                if(method==0)w=0;
                if(method==1)w=w>0.5?1:0;
                int[] left=idx==held?samples[idx-1]:a,right=idx+1==held?a:b;
                int mv=(int)Math.round(left[1]+w*(right[1]-left[1]));
                int ma=(int)Math.round(left[2]+w*(right[2]-left[2]));
                int t=ms+1726;
                p.observeBus(t,input,mv,ma,2);
                int out=p.step(t,mv,a[4],ma,2,a[3],395,430,6000,6000,null,lit);
                check(p.cv&&out>0&&out<=6000,id+" continuous CV at "+ms);
                check(p.applied-out<=(ms==382?200:interval/5),id+" ordinary drop at "+ms);
                // Only the first write is known. Later measurements never replace controller outputs.
                p.applied(ms==382?5784:out,t);
            }
        }
    }
    private static void currentSlew(){
        for(int type:new int[]{PPS,UFCS,AP})for(int cells:new int[]{1,2}){
            var l=new Limits(type,4560,4480,false,0,0);
            int scale=cells==1?2:1;
            for(int dt:new int[]{500,1000,2100}){
                int floor=5000-Math.min(200,dt/5);
                for(int mv:new int[]{l.target,l.maximum,l.maximum+1}){
                    var p=new AdvancedChargePolicy(type,l,new Connection(),0);
                    p.applied(p.step(0,l.target-1,70,5000*scale,cells,360,350,450,6000,6000,null,true));
                    int ma=p.step(dt,mv,70,3000*scale,cells,360,350,450,6000,6000,null,true);
                    check(mv>l.maximum?ma<3000:ma==floor,"CV and overvoltage boundary "+type+"/"+dt+"/"+mv);
                }
                var p=new AdvancedChargePolicy(type,l,new Connection(),0);
                p.applied(p.step(0,l.target,70,5000*scale,cells,360,350,450,6000,6000,null,true));
                int ma=p.step(dt,l.maximum,70,3000*scale,cells,360,350,450,6000,6000,null,true);
                check(ma==floor,"ordinary CV regulation "+type+"/"+dt);
            }
            for(int limit=0;limit<6;limit++){
                var c=new Connection();
                var p=new AdvancedChargePolicy(type,l,c,0);
                p.applied(p.step(0,l.target,70,5000*scale,cells,360,350,450,6000,6000,null,false));
                if(limit==0)c.cap=2100;
                if(limit==1)p.observeBus(100,9900,l.maximum,3000*scale,cells);
                int ma=p.step(100,l.maximum,70,3000*scale,cells,limit==2?472:360,350,450,
                    limit==3?2400:6000,limit==4?1800:6000,limit==5?new long[]{1,785,1}:null,false);
                int expected=new int[]{2100,2880,1500,2400,1800,910}[limit];
                check(ma==quantize(type,expected),"protection bypasses pacing "+type+"/"+limit+" got "+ma);
            }
            var p=new AdvancedChargePolicy(type,l,new Connection(),0);
            p.applied(p.step(0,l.target-1,70,5000*scale,cells,360,350,450,6000,6000,null,false));
            for(int t=100;t<=2000;t+=100){
                int ma=p.step(t,l.target,70,3000*scale,cells,360,350,450,6000,6000,null,false);
                check(ma>=5000-t/5&&ma<=p.applied,"short-poll rate "+type+"/"+t);
                p.applied(ma);
            }
            check(p.applied==4600,"short polls retain fractional time "+type);
            int lift=p.step(3000,l.target,70,4800*scale,cells,360,350,450,6000,6000,null,false);
            check(lift==4600,"measured recovery cancels remaining CV entry cut");
            p.applied(lift);
            int next=p.step(4000,l.target,70,4300*scale,cells,360,350,450,6000,6000,null,false);
            check(next==(type==PPS?4500:4600),"completed entry does not chase lower current");
        }
    }
    private static void voltage(){
        cvEntry();
        ppsCvResponse();
        ppsCvReplay();
        currentSlew();
        irDrop();
        feedback();
        ppsHold();
        check(coarseStep(UFCS,4100,4540,4480,40,false,false,false)==500,"UFCS cold coarse");
        check(coarseStep(AP,4100,4540,4480,40,false,false,false)==500,"AP cold coarse");
        check(coarseStep(PPS,4100,4530,4480,40,false,false,false)==500,"PPS far coarse");
        check(coarseStep(PPS,4310,4530,4480,40,false,false,false)==100,"PPS near coarse");
        check(coarseStep(PPS,4100,4530,4480,75,false,false,false)==100,"PPS 75% coarse");
        check(coarseStep(PPS,4100,4530,4480,40,true,false,false)==100,"PPS slow gauge");
        check(coarseStep(PPS,4100,4530,4480,40,false,true,false)==100,"PPS cool");
        check(coarseStep(PPS,4100,4530,4480,40,false,false,true)==100,"PPS high resistance");
        check(coarseStep(PPS,4100,4530,4480,85,false,false,false)==100,"PPS high SOC");
        check(coarseStep(PPS,4100,4530,4480,85,true,true,true)==100,"PPS combined limits");
        check(coarseStep(PPS,4480,4530,4480,85,false,false,false)==0,"PPS warning stops coarse rise");
        check(coarseStep(UFCS,4450,4540,4480,40,false,false,false)==250,"UFCS near coarse");
        check(coarseStep(UFCS,4100,4540,4480,40,false,true,false)==150,"cool coarse limit");
        check(coarseStep(UFCS,4100,4540,4480,85,false,false,false)==100,"high SOC coarse limit");
        Limits p=new Limits(PPS,4570,4480,true,0,0),u=new Limits(UFCS,4570,4480,true,0,0);
        check(p.target==4550&&p.maximum==4555&&p.hardRed==4560&&p.ladder==4565&&p.failsafe==4575,"PPS calibration");
        check(u.target==4560&&u.warn==4500&&u.stop==4530&&u.ladder==4570,"UFCS calibration");
        check(p.ladderMode(PPS,300)==1&&u.ladderMode(UFCS,199)==1&&u.ladderMode(UFCS,200)==2&&u.ladderMode(AP,300)==0,"ladder");
        AdvancedChargePolicy restart=new AdvancedChargePolicy(UFCS,u,new Connection(),0);
        restart.afterTimerReset(7900);
        check(restart.step(0,4150,52,2000,2,300,300,420,8000,8000,null,false)==2500,"restart target reclamped to bus+500");
        AdvancedChargePolicy guarded=new AdvancedChargePolicy(UFCS,u,new Connection(),0);
        guarded.afterTimerReset(7900);
        check(guarded.step(0,4150,52,2000,2,300,300,420,8000,2300,null,false)==2300,"restart safety cap wins");
        Limits low=new Limits(PPS,4450,4430,false,20,20);
        check(low.target==4400&&low.ladderMode(PPS,250)==0&&low.maximum<low.hardRed,"backoff");
        for(int type:new int[]{AP,UFCS,PPS})for(int temp:new int[]{300,400}){
            Connection c=new Connection();
            AdvancedChargePolicy a=new AdvancedChargePolicy(type,u,c,0);
            int first=a.step(1000,4200,90,3500,2,temp,temp,420,5000,5000,null,false);
            check(first==3500&&!a.cv,"gentle initial");a.applied(first);
            int cv=a.step(2000,u.stop,90,3500,2,temp,temp,420,5000,3450,null,false);
            check(a.cv&&cv<=3450,"CV and safety");a.applied(cv);
            check(!a.drop(2100,5000,temp,89)&&!a.drop(3600,5000,temp,89)&&!a.drop(5500,5000,temp,89)&&
                a.drop(5600,5000,temp,89)&&c.drops==1,"drop");
            check(!a.drop(6000,9000,temp,89)&&!c.done,"not full");
            c.drops=3;check(!c.hold(7000,temp,89,495).isEmpty()&&c.hold(307000,temp,89,495).isEmpty(),"decay");
            a=new AdvancedChargePolicy(type,u,c,0);
            for(int i=1;i<=3;i++){
                int out=a.step(1000*i,u.failsafe,85,3200+i,2,temp,temp,420,5000,5000,null,false);
                if(i<3){check(out>0&&out<3200,"failsafe cut");a.applied(out);}
                else check(c.paused&&out==0&&c.backoff()==20,"failsafe pause");
            }
            check(!c.recover(4000,4300,0,u)&&!c.recover(6500,4300,0,u)&&
                !c.recover(8999,4300,0,u)&&c.recover(9000,4300,0,u),"calm");
            c.trip(5000);check(c.recover(10000,4100,0,u)&&c.locked,"breaker");
        }
    }
    private static void lowCurrentFallback(){
        for(int type:new int[]{PPS,UFCS,AP})for(int ma:new int[]{600,1400})for(double soc:new double[]{94.9,95,100}){
            var c=new Connection();
            var p=new AdvancedChargePolicy(type,new Limits(type,4570,4480,true,0,0),c,0);
            int threshold=type==PPS?5500:6000;
            check(!p.drop(0,5000,330,soc)&&!p.drop(2000,5000,330,soc)&&!p.drop(4000,5000,330,soc),"no pre-arm drop");
            p.applied(ma);p.cv=true;
            check(!p.drop(5000,5000,330,soc)&&!p.drop(7000,threshold,330,soc)&&!p.drop(8500,5000,330,soc),
                "brief dip and threshold equality reset debounce");
            check(!p.drop(10500,0,330,soc)&&!p.drop(12000,5000,330,soc)&&!p.drop(16000,5000,330,soc),
                "invalid VBUS and sample gap cannot confirm a drop");
            check(!p.drop(17500,5000,330,soc)&&!p.drop(19499,threshold-1,330,soc)&&
                p.drop(19500,threshold-1,330,soc),"3.5 second low-current drop");
            if(soc>=95){
                check(c.done&&c.tail&&c.drops==0&&c.completed(95)&&!c.locked,"high SOC handover preserves drop budget");
                check(!c.completed(94)&&!c.tail,"tail reopens below 95 percent");
            }else check(!c.done&&c.drops==1&&c.dropAt==19500&&c.dropTemp==330&&c.dropSoc==soc,"low SOC drop accounting");
        }
    }

    private static void voltageRestart(){
        String boot="12345678-1234-1234-1234-123456789012",owner="0123456789abcdef0123456789abcdef";
        Limits limits=new Limits(PPS,4550,4480,false,15,0);
        for(int mv:new int[]{4300,4470}){
            var gap=new Connection();
            gap.trip(5000);
            check(!gap.recover(0,mv,0,limits)&&!gap.recover(6000,mv,0)&&!gap.recover(41000,mv,0),
                "unobserved time never counts towards recovery");
            int duration=mv==4300?5000:30000;
            for(int elapsed=1000;elapsed<duration;elapsed+=1000)
                check(!gap.recover(41000+elapsed,mv,0),"require the full voltage dwell");
            check(gap.recover(41000+duration,mv,0)&&gap.locked==(duration==30000),"recovery vs handoff");
        }
        Connection a=new Connection();
        a.trip(5000);
        a.heatedDuringPause=true;
        check(!a.recover(1000,4300,0,limits),"first calm frame");
        String saved=a.voltageState(boot,owner);
        Connection resumed=new Connection();
        resumed.restoreVoltage(saved,boot,owner);
        check(resumed.paused&&resumed.heatedDuringPause&&resumed.cap==4000&&resumed.backoff()==20,
            "voltage pause restored independently of thermal ownership");
        check(!resumed.recover(60000,4300,0)&&!resumed.recover(64999,4300,0),"offline gap does not count");
        check(!resumed.recover(65000,null,0)&&!resumed.recover(66000,4300,0),"missing reading restarts dwell");
        check(!resumed.recover(69000,4300,0)&&resumed.recover(71000,4300,0)&&!resumed.locked,"first voltage recovery");
        check(resumed.apInitCap(9000,350,450)==4000&&resumed.apInitCap(3150,350,450)==3100,
            "AP first frame respects earlier voltage trip and lower OEM limits");
        check(resumed.apInitCap(9000,472,450)==1500,"AP thermal ceiling also applies after voltage trip");
        Connection again=new Connection();
        again.restoreVoltage(resumed.voltageState(boot,owner),boot,owner);
        check(!again.paused&&again.trips==1&&again.cap==4000&&again.backoff()==20,"keep backoff after restart");
        again.trip(3000);
        check(again.recover(72000,4100,0,limits)&&again.locked,"second trip after restart locks out");
        Connection held=new Connection();
        held.restoreVoltage(again.voltageState(boot,owner),boot,owner);
        check(held.locked&&held.trips==2&&held.cap==2400,"lockout persists");
        Connection fresh=new Connection();
        fresh.restoreVoltage(saved,"other",owner);
        fresh.restoreVoltage(saved,boot,"other");
        fresh.restoreVoltage(saved.replace(":4000:",":0:"),boot,owner);
        check(!fresh.paused&&!fresh.locked&&fresh.trips==0,"reject stale or invalid records");
    }
    private static AdvancedHandshake verifying(int type){
        AdvancedHandshake h=new AdvancedHandshake();
        for(int sec=0;sec<160;sec++)h.due(sec*1000,type,8500,7900,7400,9000,true);
        for(int sec=160;sec<=162;sec++)h.due(sec*1000,type,8500,7900,5200,8950,true);
        check(h.finishExit(164000,type,5000,10,true)&&h.resumed(167000,type,type,7800,11),"recovery setup");
        return h;
    }
    private static void verificationBounds(int type){
        for(int cap:new int[]{6000,9000,12000}){
            int floor=cap==6000?4500:cap==9000?4950:5800;
            for(int peak:new int[]{3500,floor-1,floor}){
                var h=new AdvancedHandshake();
                for(int sec=0;sec<=20;sec++)h.due(sec*1000L,type,cap,peak,peak,9000,true);
                check(h.due(10800000,type,cap,peak,peak,9000,true),"3h reset still available");
                check(h.finishExit(10802000,type,5000,10,true)&&h.resumed(10804000,type,type,8000,11),"3h resume");
                check((h.stage==AdvancedHandshake.Stage.VERIFY)==(peak>=floor),"verify floor "+cap+"/"+peak);
                check(h.priorTarget()==peak,"skip verification retains restart bound");
            }
        }
        var h=verifying(type);
        check(h.startupGrace(167000)&&h.startupGrace(174999)&&!h.startupGrace(175000),"8s startup grace");
        check(h.responsive(169000,6660,8500,7900,false)&&!h.startupGrace(169000),"no grace after recovery");
        check(!h.holdInterruption(170000,false,false)&&h.stage==AdvancedHandshake.Stage.NORMAL,"bus loss after recovery cancels");
        for(boolean discharging:new boolean[]{false,true}){
            h=verifying(type);
            check(!h.holdInterruption(168000,true,false)&&h.stage==AdvancedHandshake.Stage.VERIFY,"normal startup");
            check(h.holdInterruption(174999,discharging,discharging)&&h.stage==AdvancedHandshake.Stage.VERIFY,
                "transient low voltage or discharge held for startup");
            check(!h.holdInterruption(175000,discharging,discharging)&&h.stage==AdvancedHandshake.Stage.NORMAL,
                "sustained interruption cancels verification at grace boundary");
        }
        h=verifying(type);
        check(h.holdInterruption(174999,false,true)&&!h.responsive(207000,4000,8500,7900,false),
            "startup gap cannot extend 40s deadline");
        var startup=new AdvancedChargePolicy(type,new Limits(type,4560,4480,true,0,0),new Connection(),0);
        startup.afterTimerReset(7900);
        startup.applied(startup.step(168000,3800,48,5200,2,350,350,450,8500,8500,null,false));
        startup.pauseStartup();
        int restarted=startup.step(174500,3800,48,2400,2,350,350,450,8500,8500,null,false);
        check(restarted==2900&&!startup.connection.locked,"fresh ceiling after startup gap");
        for(int input:new int[]{9779,9780,10399,10400,11000,18000}){
            h=verifying(type);
            var guard=new AdvancedBusGuard();
            guard.observe(168000,type,input,4100,5100,5500);
            check(h.responsive(168000,5100,8500,5500,guard.holdRaise()),"VBUS guard");
            check((h.stage==AdvancedHandshake.Stage.NORMAL)==(input>=9780&&input<10400),"11V band "+input);
        }
        h=verifying(type);
        var guard=new AdvancedBusGuard();
        guard.observe(168000,type,9780,4100,5100,7900);
        check(h.responsive(168000,5100,8500,7900,guard.holdRaise())&&h.stage==AdvancedHandshake.Stage.VERIFY,"headroom with sufficient request");
        guard.observe(169000,type,10500,4100,4000,5500);
        check(h.responsive(169000,4000,8500,5500,guard.holdRaise())&&h.stage==AdvancedHandshake.Stage.NORMAL,"spike following live rail");
        h=verifying(type);
        guard.begin();
        guard.observe(168000,type,9000,4100,5100,7900);
        guard.observe(172000,type,10500,4100,4000,5500);
        check(h.responsive(168000,5100,8500,7900,false)&&h.responsive(172000,4000,8500,5500,guard.holdRaise())&&
            h.stage==AdvancedHandshake.Stage.VERIFY,"stale rail cannot arm spike");
    }
    private static AdvancedHandshake loadBaseline(int type){
        var h=new AdvancedHandshake();
        for(int sec=0;sec<160;sec++)h.due(sec*1000,type,8000,8000,8000,9000,true);
        return h;
    }
    private static void inputWindow(int type){
        var h=loadBaseline(type);
        for(int sec=160;sec<164;sec++)
            check(!h.due(sec*1000,type,8000,8000,6500,8981,true),"19 mV short dip deferred");
        check(!h.due(164000,type,8000,8000,8000,9000,true),"recovery cancels pending reset");
        for(int dt:new int[]{0,1000,2000,3200,4200})
            check(!h.due(165000+dt,type,8000,8000,6500,9019,true),"new dip gets its own window");
        check(h.due(170000,type,8000,8000,6500,9019,true),"steady input permits reset after 5 seconds");

        h=loadBaseline(type);
        check(!h.due(160000,type,8000,8000,6500,9000,true)&&
              !h.due(161000,type,8000,8000,6500,9012,true)&&
              !h.due(162000,type,8000,8000,6500,8993,true)&&
               h.due(163000,type,8000,8000,6500,8992,true),"full 20 mV span ends deferral");

        h=loadBaseline(type);
        check(!h.due(160000,type,8000,8000,6500,9000,true)&&
              !h.due(160500,type,8000,8000,6500,9025,true)&&
              !h.due(161000,type,8000,8000,6500,9000,true)&&
               h.due(162000,type,8000,8000,6500,9000,true),"fast frame records excursion without adding a hit");

        for(boolean blocked:new boolean[]{false,true}){
            h=loadBaseline(type);
            check(!h.due(160000,type,8000,8000,6500,8960,true)&&
                  !h.due(161000,type,8000,8000,6500,8960,true)&&
                  !h.due(161500,type,8000,8000,blocked?6500:8000,8960,!blocked)&&
                  !h.due(162000,type,8000,8000,6500,9000,true),"fast recovery or protection breaks previous run");
            check(!h.due(163000,type,8000,8000,6500,9000,true)&&
                   h.due(164000,type,8000,8000,6500,9000,true),"three new hits after interruption");
        }
        h=loadBaseline(type);
        for(int t=160000;t<163000;t+=500)
            check(!h.due(t,type,8000,8000,6500,8960,true,160000),"held throttle sample");
        check(!h.due(163000,type,8000,8000,6499,8960,true,163000)&&
               h.due(164000,type,8000,8000,6498,8960,true,164000),"separate throttle samples");
        h=verifying(type);
        check(h.responsive(168000,7000,8500,7900,false),"recovery for fast polling");
        for(int t=168500;t<171000;t+=500)
            check(h.responsive(t,6300,8500,7900,false,false,168500),"held low sample is one relapse");
        check(h.responsive(171000,6299,8500,7900,false,false,171000)&&
              h.responsive(171500,6298,8500,7900,false,false,171500)&&
             !h.responsive(172000,6297,8500,7900,false,false,172000),"three spaced relapse samples");
    }
    private static void slowRecovery(int type){
        var h=verifying(type);
        for(int sec=168;sec<=214;sec++){
            int target=3500+(sec-168)*50;
            check(h.responsive(sec*1000L,target-250,8500,target,false,true)&&
                h.stage==AdvancedHandshake.Stage.VERIFY,"tracking a slow ramp pauses timeout");
        }
        check(h.responsive(215000,6660,8500,6600,false,true)&&h.recovered(),"late recovery within active time");
        check(h.responsive(275000,6660,8500,7000,false,true)&&h.stage==AdvancedHandshake.Stage.NORMAL,"hold follows late recovery");
        h=verifying(type);
        for(int sec=168;sec<347;sec++)check(h.responsive(sec*1000L,5000,8500,5100,false,true)&&
            h.stage==AdvancedHandshake.Stage.VERIFY,"slow recovery remains pending below total timeout");
        check(h.responsive(347000,5000,8500,5100,false,true)&&h.stage==AdvancedHandshake.Stage.NORMAL,
            "180 seconds cancels comparison without latching");
        for(int mode=0;mode<3;mode++){
            h=verifying(type);
            int request=mode==2?6660:5000,bus=request-(mode==0?251:100);
            for(int sec=168;sec<207;sec++)check(h.responsive(sec*1000L,bus,8500,request,false,mode!=1),"normal timeout pending");
            check(!h.responsive(207000,bus,8500,request,false,mode!=1),"lag, normal ramp or target reached cannot pause");
        }
        h=verifying(type);
        check(h.responsive(186000,3500,8500,5000,false,false),"consume recovery time");
        for(int sec=187;sec<=211;sec++)check(h.responsive(sec*1000L,5000,8500,5100,false,true),"partial pause");
        check(h.responsive(231999,3000,8500,5100,false,true)&&!h.responsive(232000,3000,8500,5100,false,true),
            "remaining time resumes without resetting");
        h=verifying(type);
        check(h.responsive(168000,5100,5500,5100,false,true)&&h.stage==AdvancedHandshake.Stage.NORMAL,
            "independent current ceiling cancels even during slow ramp");
        var p=new AdvancedChargePolicy(type,new Limits(type,4570,4480,true,0,0),new Connection(),0);
        p.step(0,4100,45,3500,2,300,300,450,8500,8500,null,false);
        check(!p.slowRamp,"normal coarse ramp");
        p.applied(3500);
        p.step(1000,4102,45,3510,2,210,300,450,8500,8500,null,false);
        check(p.slowRamp,"cool slow ramp");
    }

    private static void negotiation(){
        slowRecovery(UFCS);slowRecovery(AP);
        var offline=java.util.Map.of("wired_online","1","vooc_started","0","vooc_charging","0","vooc_online_keep","0");
        var held=new AdvancedHandshake();
        check(!held.due(0,AP,8500,7400,7400,9000,true)&&held.due(10800000,AP,8500,7400,7400,9000,true),"AP exit setup");
        held.beginApExit(true);
        check(!held.apExited(10800100,-1,5000,offline)&&!held.apExited(10800600,AP,5000,offline)
            &&!held.apExited(10801099,AP,5000,offline)&&held.apExited(10801100,AP,5000,offline),
            "missing protocol and old AP callbacks cannot confirm exit");
        held.beginApExit(false);
        check(!held.apExited(10801200,AP,5000,offline)&&!held.apExited(10804699,AP,5000,offline)
            &&!held.apExited(10804700,AP,5000,offline)&&held.apExited(10805200,AP,5000,offline),
            "held protocol waits for low rail and settle");
        check(held.finishExit(10805200,AP,5000,22,true)&&held.apInitWindow(10808699)
            &&!held.apInitWindow(10808700),"bounded AP restart frame");
        var interrupted=new AdvancedHandshake();
        interrupted.due(0,AP,8500,7400,7400,9000,true);
        check(interrupted.due(10800000,AP,8500,7400,7400,9000,true),"interrupted AP exit setup");
        interrupted.beginApExit(false);
        check(!interrupted.apExited(10801200,AP,5000,offline)&&!interrupted.apExited(10804700,AP,5000,offline)
            &&!interrupted.apExited(10804800,AP,7800,offline)&&!interrupted.apExited(10805400,AP,5000,offline)
            &&!interrupted.apExited(10805900,AP,5000,offline),"high rail restarts exit confirmation");
        boolean exited=interrupted.apExited(10808000,AP,5000,offline);
        check(!exited&&!interrupted.finishExit(10808000,AP,5000,22,exited)
            &&interrupted.stage==AdvancedHandshake.Stage.FAILED,"interrupted exit respects original deadline");
        AdvancedHandshake.FirstFrame f=new AdvancedHandshake.FirstFrame();
        check(!f.opportunity(0,UFCS,5000,4000,4500,350,440),"not AP");
        check(f.opportunity(100,AP,5000,4000,4500,350,440),"known AP low bus");
        check(!f.opportunity(3600,AP,5000,4000,4500,350,440),"first frame timeout");
        f=new AdvancedHandshake.FirstFrame();
        check(!f.opportunity(0,AP,8000,4000,4500,350,440)&&!f.opportunity(1,AP,5000,4000,4500,350,440),"no retry after boost");
        check(!new AdvancedHandshake.FirstFrame().opportunity(100,AP,5000,4500,4500,350,440),"near target");
        check(!new AdvancedHandshake.FirstFrame().opportunity(100,AP,5000,4000,4500,440,440),"warm");
        for(int type:new int[]{AP,UFCS}){
            inputWindow(type);
            verificationBounds(type);
            AdvancedHandshake h=new AdvancedHandshake();
            for(int sec=0;sec<160;sec++)check(!h.due(sec*1000,type,8500,7900,7400,9000,true),"normal charge");
            check(!h.due(160000,type,8500,7900,5200,8980,true)&&!h.due(161000,type,8500,7900,5200,8980,true)&&
                h.due(162000,type,8500,7900,5200,8980,true),"20 mV step on first hit, normal three hits");
            if(type==AP){
                check(!h.finishExit(163000,type,8000,10,true),"exit still high");
                check(!h.finishExit(163000,type,5000,10,false),"exit still AP");
            }
            check(!h.finishExit(163000,type,8000,10,false)&&h.finishExit(164000,type,5000,10,true),"exit");
            if(type==AP)check(!h.resumed(165000,type,type,7000,11)&&!h.resumed(166000,type,type,7100,10),"AP evidence");
            check(h.resumed(167000,type,type,7800,11)&&h.priorTarget()==7900,"resume negotiation");
            var policy=new AdvancedChargePolicy(type,new Limits(type,4560,4480,true,0,0),new Connection(),0);
            policy.afterTimerReset(h.priorTarget());
            int ma=policy.step(168000,3800,48,3850,2,360,350,450,8500,8500,null,false);
            check(ma<=4350&&policy.recoveryCeiling(8500,8500)>=6660,"startup request is not an independent cap");
            check(h.responsive(179000,3850,8500,7900,false)&&h.stage==AdvancedHandshake.Stage.VERIFY,"cold restart not prematurely failed");
            check(h.responsive(195000,6660,8500,7900,false)&&h.stage==AdvancedHandshake.Stage.VERIFY,"one recovery sample is insufficient");
            check(h.responsive(196000,6659,8500,7900,false)&&h.responsive(197000,6659,8500,7900,false),"two dips tolerated");
            for(int sec=198;sec<255;sec++)check(h.responsive(sec*1000,6700,8500,7900,false)&&h.stage==AdvancedHandshake.Stage.VERIFY,"hold recovery");
            check(h.responsive(255000,6660,8500,7900,false)&&h.stage==AdvancedHandshake.Stage.NORMAL,"stable for 60 seconds");
            var failed=verifying(type);
            check(failed.responsive(206999,3850,8500,7900,false)&&!failed.responsive(207000,3850,8500,7900,false)&&failed.stage==AdvancedHandshake.Stage.FAILED,"40 second timeout");
            var relapse=verifying(type);
            check(relapse.responsive(168000,6660,8500,7900,false),"first recovery");
            int tick=168000;
            for(int bus:new int[]{3600,3600,6660,3600,3600})check(relapse.responsive(tick+=1000,bus,8500,7900,false),"relapse debounce");
            check(!relapse.responsive(174000,3600,8500,7900,false)&&relapse.stage==AdvancedHandshake.Stage.FAILED,"three consecutive dips");
            for(boolean recovered:new boolean[]{false,true}){
                var limited=verifying(type);
                if(recovered)limited.responsive(168000,6700,8500,7900,false);
                policy=new AdvancedChargePolicy(type,new Limits(type,4560,4480,true,0,0),new Connection(),0);
                policy.afterTimerReset(limited.priorTarget());
                ma=policy.step(169000,3800,48,4950,2,360,350,450,8500,5000,null,false);
                check(ma==5000&&policy.recoveryCeiling(8500,5000)==5000,"active protection cap");
                check(limited.responsive(169000,4950,policy.recoveryCeiling(8500,5000),7900,false)&&
                    limited.stage==AdvancedHandshake.Stage.NORMAL&&limited.responsive(207000,4950,8500,7900,false),"cancel when limited");
            }
            // Driver limits, including a new cap before the next control step, can cancel verification.
            check(policy.recoveryCeiling(4300,8500)==4300,"cap changed during step");
            var limitedConnection=new Connection();
            limitedConnection.cap=4500;
            var backoff=new AdvancedChargePolicy(type,policy.limits,limitedConnection,0);
            backoff.step(168000,3800,48,6500,2,360,350,450,8500,8500,null,false);
            check(backoff.recoveryCeiling(8500,8500)==4500,"recovery respects connection backoff");
            var voltageLimited=new AdvancedChargePolicy(type,policy.limits,new Connection(),0);
            voltageLimited.step(168000,policy.limits.stop,48,6500,2,360,350,450,8500,8500,null,false);
            check(voltageLimited.recoveryCeiling(8500,8500)==0,"voltage brake cancels verification");
            AdvancedHandshake late=new AdvancedHandshake();
            late.stage=AdvancedHandshake.Stage.WAIT;
            check(!late.resumed(20000,type,type,9000,11)&&late.stage==AdvancedHandshake.Stage.FAILED,"timeout");
        }
    }
    private static int charge(AdvancedChargePolicy p,long t,int input,int cell,int raw){
        p.observeBus(t,input,cell,raw,2);
        int ma=p.step(t,cell,55,raw,2,360,350,450,8000,8000,null,false);
        p.applied(ma);
        return ma;
    }
    private static void busProtection(){
        for(int type:new int[]{PPS,UFCS,AP}){
            for(int poll:new int[]{500,1000}){
                var lag=new AdvancedChargePolicy(type,new Limits(type,4560,4480,false,0,0),new Connection(),0);
                charge(lag,0,9000,4100,5000);
                charge(lag,1000,9850,4101,5000);
                int stable=0;
                for(int t=1000+poll;t<=18000;t+=poll){
                    int sample=t/(2*poll);
                    charge(lag,t,poll==500?9620:9450,4102+sample,4700+sample);
                    if(t>=5500&&t%(2*poll)==0)stable++;
                    check(lag.rail.ceiling()==4800+stable/3*100,"held frame preserves stable count "+type+"/"+t);
                }
            }
            var c=new Connection();
            var p=new AdvancedChargePolicy(type,new Limits(type,4560,4480,false,0,0),c,0);
            check(charge(p,0,9000,4100,5000)==5000,"initial current "+type);
            check(charge(p,1000,9780,4101,5000)==5000&&p.rail.fast()&&!p.allowsTimerReset(1000),"freeze "+type);
            check(charge(p,2000,9850,4102,5000)==4800&&p.rail.cut,"first CP brake "+type);
            check(charge(p,2500,9900,4102,4800)==4800&&!p.rail.cut,"no double step");
            check(charge(p,3000,9900,4103,4800)==quantize(type,4608),"second CP brake");
            int cut=p.rail.ceiling();
            for(int s=4;s<9;s++)charge(p,s*1000,9660,4100+s,4500);
            check(p.rail.ceiling()==cut,"recovery hysteresis");
            for(int s=9;s<12;s++)charge(p,s*1000,9500,4100+s,4500);
            check(p.rail.ceiling()==cut+100&&!p.rail.fast(),"three stable samples");
            var rail=c.guard(type);
            rail.begin();
            rail.observe(13000,type,9000,4150,5500,6000);
            rail.observe(14000,type,10990,4150,4800,6000);
            check(rail.armed()&&rail.fast()&&!rail.tripped,"spike alone");
            rail.observe(14500,type,5400,4140,5000,6000);
            check(rail.tripped&&rail.tripLimit()==4675,"85% of prior load");
            p=new AdvancedChargePolicy(type,p.limits,c,0);
            check(charge(p,15000,9000,4100,5000)==quantize(type,4675)&&
                !p.allowsTimerReset(15000),"revalidation respects backoff");
            rail.observe(16000,type,10450,4100,4500,4500);
            rail.observe(16500,type,9900,4090,900,4500);
            check(rail.tripped&&rail.tripLimit()==3825,"second trip uses lower command");
            rail.begin();
            for(int i=0;i<15;i++){rail.observe(18000+i*1000,type,9000,4100,3500,3800);rail.recover(true);}
            check(rail.tripLimit()==3825,"second trip locks through handoff");
            check(c.guard(type==PPS?AP:PPS).ceiling()==Integer.MAX_VALUE&&
                new Connection().guard(type).ceiling()==Integer.MAX_VALUE,"separate protocol and cable");
        }
        var g=new AdvancedBusGuard();
        for(int mv:new int[]{5000,20000,12501,6499,9599}){
            g.observe(1000,PPS,mv,4100,5000,5000);
            check(!g.fast()&&!g.holdRaise()&&g.ceiling()==Integer.MAX_VALUE,"out of range "+mv);
        }
        g.observe(1100,PPS,9600,4100,5000,5000);
        check(g.fast()&&!g.holdRaise(),"early fast sampling");
        g.observe(1200,PPS,9950,4100,499,5000);
        check(!g.fast()&&!g.cut,"low current");
        for(int[] v:new int[][]{{3001,1000,11000,5000},{1000,4501,11000,5000},
                {1000,500,20000,5000},{1000,500,10449,5000},{1000,500,11000,10800}}){
            g.begin();g.observe(0,UFCS,9000,4100,5000,5000);
            g.observe(v[0],UFCS,v[2],4100,5000,5000);
            g.observe(v[0]+v[1],UFCS,v[3],4100,100,5000);
            check(g.tripLimit()==Integer.MAX_VALUE,"false trip "+Arrays.toString(v));
        }
        var p=new AdvancedChargePolicy(PPS,new Limits(PPS,4560,4480,false,0,0),new Connection(),0);
        p.observeBus(0,9000,4100,10000,1);
        p.observeBus(1000,10600,4100,10000,1);
        p.observeBus(1500,5000,4100,Double.NaN,0);
        check(p.rail.tripLimit()==4250,"single cell and unavailable gauge on collapse");
        var detached=new Connection();
        detached.observeRail(0,UFCS,9000,4100,6000,2,5000);
        detached.observeRail(1000,UFCS,10900,4100,-1,2,5000);
        check(detached.watchingSpike(5500),"spike survives loss of protocol");
        detached.observeReleased(5500,5000,4100,Double.NaN,0);
        check(!detached.watchingSpike(5500)&&detached.guard(UFCS).tripLimit()==4250,
            "released controller uses pre-spike command");
        detached.observeRail(6000,UFCS,9000,4100,6000,2,4000);
        detached.observeRail(7000,UFCS,10900,4100,4000,2,4000);
        detached.observeReleased(11501,5000,4100,-1,2);
        check(!detached.watchingSpike(11501)&&detached.guard(UFCS).tripLimit()==4250,
            "late collapse ignored");
        var q=new AdvancedChargePolicy(UFCS,new Limits(UFCS,4560,4480,false,0,0),new Connection(),0);
        charge(q,0,9600,4100,6000);
        check(charge(q,500,9850,4100,6000)==5750&&q.rail.cut,"fast sample can brake immediately");
        check(charge(q,1000,9850,4100,5750)==5750&&!q.rail.cut,"no early second cut");
        q.observeBus(1500,10900,4100,-1,2);
        q.pauseStartup();
        q.observeBus(2000,10800,3950,-1,2);
        check(q.rail.tripped&&q.rail.tripLimit()==4887,"cell collapse during startup pause");
    }
    private static void voltageJitter(){
        for(int type:new int[]{PPS,UFCS,AP})for(int cells:new int[]{1,2}){
            Limits l=new Limits(type,4560,4480,false,0,0);
            int raw=cells==1?9000:4500;
            var p=new AdvancedChargePolicy(type,l,new Connection(),0);
            p.applied(p.step(0,l.target,88,raw,cells,340,340,450,6000,6000,null,false));
            int first=p.step(1000,l.target+1,88,raw,cells,340,340,450,6000,6000,null,false);
            check(first<4500,"fresh +1 mV continues to reduce");
            p.applied(first);
            int held=p.step(4500,l.target+1,88,raw,cells,340,340,450,6000,6000,null,false);
            check(held==first,"held +1 mV skips 3.5 s fallback "+type+"/"+cells);
            p.applied(held);
            int fresh=p.step(5000,l.target+1,88,raw+1,cells,340,340,450,6000,6000,null,false);
            check(fresh<held,"new frame cuts immediately after skipped jitter");
            p.applied(fresh);
            int safety=p.step(5100,l.target+1,88,raw+1,cells,340,340,450,6000,600,null,false);
            check(safety==600,"lower manufacturer protection wins during jitter");
            int tfg=p.step(5200,l.target+1,88,raw+1,cells,340,340,450,6000,6000,new long[]{1,785,1},false);
            check(tfg==quantize(type,910),"TFG wins during jitter");

            p=new AdvancedChargePolicy(type,l,new Connection(),0);
            p.applied(p.step(0,l.target,88,raw,cells,340,340,450,6000,6000,null,false));
            first=p.step(1000,l.target+2,88,raw,cells,340,340,450,6000,6000,null,false);
            p.applied(first);
            int repeat=p.step(4500,l.target+2,88,raw,cells,340,340,450,6000,6000,null,false);
            check(repeat<first,"held +2 mV retains bounded repeat cut");
            p.applied(repeat);
            int red=p.step(4510,l.hardRed,88,raw,cells,340,340,450,6000,6000,null,false);
            check(red<repeat,"higher protection level bypasses cut gate");
            p.applied(red);
            check(p.step(4520,Math.min(4610,l.failsafe+25),88,raw,cells,340,340,450,6000,6000,null,false)==0&&
                p.connection.paused,"instant overvoltage protection remains");

            p=new AdvancedChargePolicy(type,l,new Connection(),0);
            p.applied(p.step(0,l.target,88,raw,cells,340,340,450,6000,6000,null,false));
            for(int i=1;i<=20;i++)
                p.applied(p.step(i*1000,l.target+1,88,raw+i%2,cells,340,340,450,6000,6000,null,false));
            int accumulated=p.applied;
            check(p.step(23500,l.target+1,88,raw,cells,340,340,450,6000,6000,null,false)<accumulated,
                "accumulated +1 mV retains bounded repeat cut");
            check(p.step(26000,l.target+1,88,raw,cells,340,340,450,6000,6000,null,false)==0&&p.connection.locked,
                "gauge stale handoff remains");
        }
    }

    private static void continuousCv(){
        for(int type:new int[]{PPS,UFCS,AP}){
            Limits l=new Limits(type,4560,4480,false,0,0);
            var p=new AdvancedChargePolicy(type,l,new Connection(),0);
            charge(p,0,9100,4300,4000);
            int first=charge(p,1000,9100,l.hardRed,4000);
            check(charge(p,4499,9100,l.hardRed,4000)==first,"repeat inside fallback window");
            check(charge(p,4500,9100,l.hardRed,4000)<first,"bounded emergency fallback");
            check(charge(p,4510,9100,Math.min(4610,l.failsafe+25),4000)==0&&p.connection.paused,
                "instant overvoltage bypasses pacing");
            p=new AdvancedChargePolicy(type,l,new Connection(),0);
            charge(p,0,9100,4300,4000);
            charge(p,1000,9100,l.failsafe,4000);
            check(charge(p,7000,9100,l.failsafe,4000)==0&&p.connection.paused,"stale high voltage stays protected");
        }
        for(int type:new int[]{PPS,UFCS,AP})for(int cells:new int[]{1,2}){
            int scale=cells==1?2:1;
            Limits l=new Limits(type,4560,4480,true,0,0);
            var c=new Connection();
            var p=new AdvancedChargePolicy(type,l,c,0);
            p.applied(p.step(0,l.target,88,3000*scale,cells,350,350,450,6000,6000,null,false));
            int held=p.step(1000,l.target-70,88,2400*scale,cells,350,350,450,6000,6000,null,false);
            check(p.cv&&held<=3000&&p.rail.calming(4999)&&!p.rail.calming(5000),"4s IR window "+type);
            p.applied(held);
            int calm=p.step(4900,l.target-71,88,held*scale,cells,350,350,450,6000,6000,null,false);
            check(calm==held&&!p.allowsTimerReset(4900),"no early rise");
            p.applied(calm);
            int rise=p.step(5000,l.target-72,88,held*scale,cells,350,350,450,6000,6000,null,false);
            check(rise>held&&rise<=held+100&&p.cv,"CV recovery above 85% SOC "+type+"/"+cells);
            p.applied(rise);
            int cut=p.step(6000,l.hardRed,88,rise*scale,cells,350,350,450,6000,6000,null,false);
            check(cut<rise&&cut>0,"hard red immediate");
            p.applied(cut);
            for(int t=6200;t<9400;t+=200){
                int repeat=p.step(t,l.hardRed,88,rise*scale,cells,350,350,450,6000,6000,null,false);
                check(repeat==cut,"duplicate hard red "+type+" at "+t);
                p.applied(repeat);
            }
            int after=p.step(9500,l.warn+5,88,cut*scale,cells,350,350,450,6000,6000,null,false);
            check(after==cut&&!p.allowsTimerReset(10499),"4.5s post-cut");
            p.applied(after);
            after=p.step(10500,l.warn+4,88,cut*scale,cells,350,350,450,6000,6000,null,false);
            check(after>cut&&p.cv,"soft ceiling lifts inside warning zone "+type);
            p.applied(after);
            int safe=p.step(10700,l.warn+5,88,after*scale,cells,350,350,450,6000,700,null,false);
            check(safe==700,"new protection on fast sample");
            p.applied(safe);
            for(int k=0;k<12;k++){
                int ma=p.step(12000+k*1000,l.target-15+k%2,98,300*scale,cells,350,350,450,6000,6000,null,false);
                check(ma<=safe,"no upward regulation in final trickle");
                p.applied(ma);safe=ma;
            }
            p=new AdvancedChargePolicy(type,l,new Connection(),0);
            p.applied(p.step(0,l.target,80,4500*scale,cells,340,340,450,6000,6000,null,false));
            int mild=p.step(1000,l.target+1,80,4500*scale,cells,340,340,450,6000,6000,null,false);
            check(mild<4500,"mild cut");p.applied(mild);
            check(p.step(2000,l.target+1,80,4500*scale,cells,340,340,450,6000,6000,null,false)==mild,"no repeated mild cut");
            int red=p.step(2100,l.hardRed,80,4500*scale,cells,340,340,450,6000,6000,null,false);
            check(red<mild,"emergency overrides pacing");p.applied(red);
            int fs=p.step(2200,l.failsafe,80,4500*scale,cells,340,340,450,6000,6000,null,false);
            check(fs<red&&fs>910,"graded first cut");p.applied(fs);
            for(int t=2400;t<=5000;t+=200){
                int duplicate=p.step(t,l.failsafe,80,4500*scale,cells,340,340,450,6000,6000,null,false);
                check(duplicate==fs&&!p.connection.paused,"frozen failsafe "+t);
                p.applied(duplicate);
            }
            int next=p.step(5200,l.failsafe+1,80,4500*scale,cells,340,340,450,6000,6000,null,false);
            check(next>0&&next<=910,"second cut");p.applied(next);
            check(p.step(5700,l.failsafe,80,4500*scale,cells,340,340,450,6000,6000,null,false)==0&&
                p.connection.paused&&p.connection.trips==1,"pause on third qualified observation");
            p=new AdvancedChargePolicy(type,l,new Connection(),0);
            p.applied(p.step(0,4100,45,4500*scale,cells,340,340,450,6000,6000,null,false));
            int hard=p.step(200,4100,45,4500*scale,cells,340,340,450,6000,6000,new long[]{1,785,1},false);
            check(hard==quantize(type,910),"T_FG emergency between ticks");p.applied(hard);
            check(p.step(400,4100,45,4500*scale,cells,340,340,450,6000,600,new long[]{1,786,2},false)==600,"lower safety cap wins");
        }
        // High-SOC PPS replay. Measured mA are inputs, independent of the issued requests.
        int[] ma={1599,1166,1086,954,846,692,520,650,637,717};
        int[] mv={4548,4525,4520,4507,4504,4492,4481,4486,4485,4488};
        int[] rail={9144,9144,9052,9052,9000,9000,9000,9014,9014,9006};
        var p=new AdvancedChargePolicy(PPS,new Limits(PPS,4560,4480,false,0,0),new Connection(),0);
        int[] out=new int[ma.length];
        for(int i=0;i<ma.length;i++){
            p.observeBus(i*2000,rail[i],mv[i],ma[i],2);
            out[i]=p.step(i*2000,mv[i],88,ma[i],2,356,345,430,6000,6000,null,false);
            check(p.cv&&out[i]>0,"continuous PPS CV");
            if(i>=1&&i<=4)check(out[i]==ma[i]+350,"PPS warning margin "+i);
            p.applied(out[i]);
        }
        check(out[5]>out[4]&&out[7]>out[6]&&out[9]>out[7],"recover from repeated PPS dips");
    }

    private static void ppsFloor(){
        // PJD110 trace from op13-cvchg 2.5.0. The same observations are replayed with a driver cap.
        for(int safety:new int[]{5000,1000}){
            var p=new AdvancedChargePolicy(PPS,new Limits(PPS,4470,4400,false,0,0),new Connection(),0);
            int peak=0;
            for(int step=-4;step<=15;step++){
                int t=step<0?5000+1000*step:5000+200*step;
                int cell=step<0?new int[]{4445,4450,4460,4423}[4+step]:step<6?4447:step<11?4448:4449;
                int raw=step<0?new int[]{1320,1327,1327,920}[4+step]:step<6?1181:step<11?1179:1214;
                int vbus=step<0?new int[]{8910,8915,8925,8884}[4+step]:step<6?8894:step<11?8898:8896;
                p.observeBus(t,vbus,cell,raw,2);
                int ma=p.step(t,cell,step<0?92:93,raw,2,353,353,450,5000,t>=7000?safety:5000,null,false);
                p.applied(ma);
                if(t>=5000&&t<6200)check(ma==1027&&ma>=raw-200,"paced brake respects minimum-VBUS deadband "+t);
                if(t>=6200&&t<7000)check(ma>1027&&ma<=1127,"one measured CV step after fresh sample");
                if(t>=7000)peak=Math.max(peak,ma);
            }
            check(peak==Math.min(1115,safety),"PJD110 recovery "+peak);
        }
        for(int margin:new int[]{60,100,160,161})for(int cells:new int[]{1,2}){
            var p=new AdvancedChargePolicy(PPS,new Limits(PPS,4560,4480,false,0,0),new Connection(),0);
            int factor=cells==1?2:1;
            int cell=p.limits.target-6; // Within the normal deadband, eligible for floor correction only.
            p.observeBus(0,2*cell+margin,cell,1000*factor,cells);
            p.applied(p.step(0,cell,93,1000*factor,cells,350,350,430,5000,5000,null,false));
            for(int ms:new int[]{1000,2000,2499,2500}){
                p.observeBus(ms,2*cell+margin,cell,1300*factor,cells);
                int out=p.step(ms,cell,93,1300*factor,cells,350,350,430,5000,5000,null,false);
                check(out==(margin<=160&&ms>=2500?1300-100/factor:1000),"floor margin "+margin+"mV "+ms+"ms "+cells+"S "+out);
                p.applied(out);
            }
        }
        var g=new AdvancedBusGuard();
        for(int i=0;i<4;i++){
            g.observe(i*1000,PPS,8950,4450,1200,1000);
            check(g.floorTarget(i*1000,4450,1200,2,1000,true)==1000,"2S deadband is strict");
        }
        for(int i=0;i<6;i++){
            g.observe(i*1000,PPS,8950,4450,1200,1000);
            check(g.floorTarget(i*1000,4450,1200,1,1000,true)==(i==2?1150:1000),"one bounded 1S adjustment");
        }
        g.clearFloor();
        for(int i=0;i<3;i++){
            if(i==2)g.observe(1500,PPS,8920,4450,1200,1000);
            g.observe(i*1000,PPS,8950,4450,1200,1000);
            check(g.floorTarget(i*1000,4450,1200,1,1000,true)==1000,"falling VBUS resets timer");
        }
    }
    private static void thermalCooldown(){
        for(int type:new int[]{UFCS,AP}){
            var c=new Connection();
            var p=new AdvancedChargePolicy(type,new Limits(type,4560,4480,false,0,0),c,0);
            var h=new AdvancedHandshake();
            for(int s=0;s<=198;s++){
                int now=s*1000,raw=s>166?6400:8000;
                int ma=p.step(now,4000+s%2,55,raw,2,s>=160?440:430,350,450,8000,8000,null,false);
                boolean eligible=ma>=p.applied&&p.allowsTimerReset(now);
                if(s==166)check(ma==7800&&p.allowsTimerReset(now),"uncommitted step "+ma);
                boolean due=h.due(now,type,8000,ma,raw,s<196?9000:8970,eligible);
                p.applied(ma);
                if(s==166)check(!p.allowsTimerReset(195999)&&p.allowsTimerReset(196000),"30 s since verified reduction");
                check(due==(s==198),"renegotiation "+type+" at "+s+" output "+ma);
            }
            var q=new AdvancedChargePolicy(type,p.limits,c,0);
            charge(q,200000,9000,4100,5000);
            charge(q,201000,9900,4101,5000);
            check(c.thermal.allowsTimerReset(201000),"non-thermal brake");
            int hot=q.step(202000,4102,55,4700,2,468,350,450,8000,8000,null,false);
            q.applied(hot);
            hot=q.step(203000,4103,55,2000,2,472,350,450,8000,8000,null,false);
            q.applied(hot);
            check(!c.thermal.allowsTimerReset(232999)&&c.thermal.allowsTimerReset(233000),"last reduction wins");
            c.thermal.resetConnection();
            check(c.thermal.allowsTimerReset(204000),"new cable clears cooldown");
        }
    }
    private static void thermalTransitions(){
        var ramp=new ChargingCurrentControl();
        check(ramp.temperatureCeiling(0,440,400,450,1500,9000,1500)==9000,"warm plug does not latch low current");
        ramp.temperatureApplied();
        ramp.resetVoltage();
        check(ramp.temperatureCeiling(29999,440,400,450,5800,9000,5800)==9000,"30 s advanced probe grace");
        ramp.temperatureApplied();
        check(ramp.temperatureCeiling(30000,440,400,450,6000,9000,6000)==6000,"fresh baseline at grace boundary");
        ramp.temperatureApplied();
        check(ramp.temperatureCeiling(35999,440,400,450,6000,9000,6000)==6000,"full six-second probe interval");
        check(ramp.temperatureCeiling(36000,440,400,450,6000,9000,6000)==5800,"first probe decrement");
        ramp.temperatureApplied();
        check(ramp.temperatureCeiling(42000,440,400,450,5400,9000,5800)==5800,"10% measured drop releases probe");
        ramp.resetConnection();
        check(ramp.temperatureCeiling(43000,449,400,450,1400,9000,1400)==9000,"neutral tier does not pin startup");
        ramp.temperatureApplied();
        check(ramp.temperatureCeiling(44000,468,400,450,1400,9000,1400)==2000,"fixed protection during grace");
        ramp.temperatureApplied();
        check(ramp.temperatureCeiling(45000,472,400,450,1400,9000,1400)==1500,"hot protection during grace");
        for(int type:new int[]{PPS,UFCS,AP}){
            Limits limits=new Limits(type,4560,4480,true,0,0);
            Connection c=new Connection();
            AdvancedChargePolicy a=new AdvancedChargePolicy(type,limits,c,0);
            c.thermal.temperatureCeiling(0,440,400,450,1500,9000,1500);
            c.thermal.temperatureApplied();
            int ma=a.step(30000,3850,40,6000,2,440,400,450,9000,6000,6000,null,false);
            check(ma==6000,"initial protocol current "+type);
            check(c.thermal.handshakeCeiling(6000,468,450)==2000&&c.thermal.handshakeCeiling(6000,472,450)==1500,
                "heated negotiation frame "+type);
            a.applied(ma);
            c.thermal.resetVoltage();
            a=new AdvancedChargePolicy(type,limits,c,0);
            ma=a.step(36000,3851,40,6000,2,440,400,450,9000,6000,6000,null,false);
            check(ma==5800,"revalidation preserves first probe "+type);
            a.applied(ma);
            ma=a.step(36200,3851,40,6000,2,440,468,450,9000,6000,6000,null,false);
            check(ma==2000,"skin reaches fixed tier between polls "+type);
            a.applied(ma);
            ma=a.step(36400,3851,40,6000,2,472,440,450,9000,6000,6000,null,false);
            check(ma==1500&&a.recoveryCeiling(6000,6000)==1500&&a.source.equals("温控限流"),
                "battery reaches hot tier between polls "+type);
            a.applied(ma);
            c.thermal.resumeThermal();
            check(c.thermal.handshakeCeiling(6000,430,450)==1500,"restart frame bounded "+type);
            a=new AdvancedChargePolicy(type,limits,c,0);
            ma=a.step(44000,3852,40,5000,2,460,400,450,9000,6000,6000,null,false);
            check(ma==1500,"first resumed request despite cooling "+type);
            a.applied(ma);
            a=new AdvancedChargePolicy(type,limits,c,0);
            ma=a.step(45000,3852,40,5000,2,460,400,450,9000,6000,6000,null,false);
            check(ma==3000,"new policy uses floor after successful resume "+type);
            a.applied(ma);
            ma=a.step(46000,3853,40,3000,2,459,400,450,9000,6000,1200,null,false);
            check(ma<=1200,"hardware vote wins over temperature floor "+type);

            c.thermal.resetConnection();
            a=new AdvancedChargePolicy(type,limits,c,0);
            c.thermal.temperatureCeiling(0,420,400,450,1500,9000,1500);
            c.thermal.temperatureApplied();
            ma=a.step(30000,3850,40,4000,2,453,400,450,9000,6000,6000,null,false);
            check(ma==4000,"unplug clears thermal state "+type);
            a.applied(ma);
            ma=a.step(31000,3851,40,3600,2,453,400,450,9000,6000,6000,null,false);
            a.applied(ma);
            for(int i=0;i<=13;i++){
                a=new AdvancedChargePolicy(type,limits,c,0);
                ma=a.step(35000+i*12000L,3852,40,5500,2,449,400,450,9000,6000,6000,null,false);
                check(ma==4000+Math.min(11,i)*100,"9 A setting, 6 A device, recovery "+type+" step "+i+" got "+ma);
                a.applied(ma);
            }
            check(c.thermal.temperatureCeiling(199000,419,400,420,5500,9000,5100)==5100,
                "basic fallback keeps exhausted recovery budget "+type);
        }
    }

    private static void settings()throws Exception{
        AdvancedChargeSettings originalMax=AdvancedChargeSettings.DEFAULTS.change("advancedOriginalMaxCurrent","15000",false);
        check(originalMax.original==15000&&AdvancedChargeSettings.restore(originalMax.encode()).original==15000,"advanced OEM limit persists");
        check(AdvancedChargeSettings.parse("advancedOriginalMaxCurrent","15100")==-1&&
            AdvancedChargeSettings.parse("advancedOriginalMaxCurrent","14950")==-1,"advanced OEM range and step");
        check(!ChargingThermal.validOriginalMaxCurrent(15000),"basic OEM limit unchanged");
        check(AdapterVoltage.group(14,"4").maxCurrent(originalMax.original,originalMax.thirdParty)==15000&&AdapterVoltage.group(15,"4").maxCurrent(originalMax.original,originalMax.thirdParty)==15000,"shared OEM group");
        String token="0123456789abcdef0123456789abcdef";
        String route=AppBridge.ROOT+"bin/curve-client charge_advanced ";
        for(String command:new String[]{"check","state","enable "+token,"disable "+token,"reduce "+token+" 5","pps55 "+token+" 1","pps55 "+token+" 0","pps6 "+token+" 1","pps6 "+token+" 0"})
            check(AppBridge.parse(route+command)[1].equals(AdvancedCharging.ACTION),"command "+command);
        for(String command:new String[]{"","enable","enable 1","disable ../","reduce "+token+" 101","pps55 "+token+" 2","pps55 "+token,"pps6 "+token+" 2","pps6 "+token,"check 0","reduce "+token+" 3"}){
            try{AppBridge.parse(route+command);throw new AssertionError("accepted "+command);}
            catch(IllegalArgumentException expected){count++;}
        }
        for(boolean master:new boolean[]{true,false})for(boolean enabled:new boolean[]{true,false}){
            AdvancedCharging config=new AdvancedCharging(new File("build"),null,null,enabled?"1:15:"+token:"",new ChargingCurrentControl());
            JSONObject view=config.page(master,"");
            check(view.getBoolean("master")==master&&view.getBoolean("enabled")==enabled&&!config.owned(),"independent switches");
            if(enabled){
                String old=view.getString("token");
                try{config.configure("disable",old,"",null,v->{throw new IllegalStateException("disk full");});}
                catch(IllegalStateException expected){check(config.enabled()&&config.page(master,"").getString("token").equals(old),"save rollback");}
                config.configure("disable",old,"",null,v->check(v.equals("0:15:"),"keep voltage offset"));
                check(!config.enabled()&&config.configured(),"disabled");
                try{config.change("enable",old,"",null);throw new AssertionError("stale token");}
                catch(IOException expected){count++;}
            }
            config.reset();check(!config.configured(),"reset");
        }
        long[] response={1,15,31,1,2,4540,1,1,0,0,10,0,0};
        int[] request={15,1,2,4540,1,1,0,0};
        check(AdvancedChargeModule.matches(response,request),"UFCS command readback");
        for(int mv=4400;mv<=4575;mv+=5)for(int active:new int[]{0,1}){
            int ma=active*1500,init=(1-active)*4000;
            int[] cmd={AP,active,0,mv,active,0,ma,init};
            long[] actual={1,AP,15,active,0,4570,active,0,ma,init,0,0,0};
            check(AdvancedChargeModule.matches(actual,cmd),"AP idle ladder "+mv);
            for(int i:new int[]{3,4,6,7,8,9,11,12}){
                actual[i]++;
                check(!AdvancedChargeModule.matches(actual,cmd),"AP field must match "+i);
                actual[i]--;
            }
        }
        var mod=new AdvancedChargeModule(null,new File("."));
        mod.type=AP;
        mod.observeApDispatch(0,0);
        mod.apSeen=1;mod.apDispatched=5000;
        mod.observeApDispatch(1000,7900);
        check(mod.apFeedback(1000,7900)==0,"AP callback without a patched level");
        mod.apSeen=2;mod.patched=1;mod.observeApDispatch(2000,7900);
        check(mod.apFeedback(2000,7900)==5000&&mod.apFeedback(2000,8000)==0,"AP feedback bound to previous request");
        check(mod.apFeedback(5000,7900)==5000&&mod.apFeedback(5001,7900)==0,"stale AP dispatch expires");
        mod.apDispatched=7900;mod.observeApDispatch(6000,7900);
        check(mod.apFeedback(6000,7900)==0,"stale level change cannot trigger negotiation");
        mod.apSeen=3;mod.patched=2;mod.observeApDispatch(7000,7900);
        check(mod.apFeedback(7000,7900)==7900,"matching dispatch confirmed");
        mod.mask=15;
        mod.readApStatus("1 1 1 0 0 0 0 0 1 1 0 0 0 0 1 1 0 0",false);
        check(!mod.warmActive&&mod.mask==(CURRENT|FULL|EXTRA),"old AP module has ambiguous warm status");
        for(int layers=0;layers<16;layers++){
            mod.mask=15;
            mod.readApStatus("1 1 1 0 0 0 0 0 "+(layers&1)+" "+(layers>>1&1)+" 0 0 0 0 "+(layers>>2&1)+" 1 0 0 "+(layers>>3&1),false);
            check(mod.warmActive==(layers==15)&&mod.mask==15,"independent AP capture and active "+layers);
        }
        String off="1 1 1 0 0 0 0 0 0 0 0 0 0 0 0 1 0 0 0";
        String both="1 1 1 0 0 0 0 0 1 1 0 0 0 0 1 1 0 0 1";
        for(String single:new String[]{"1 1 1 0 0 0 0 0 1 1 0 0 0 0 0 1 0 0 0",
                                       "1 1 1 0 0 0 0 0 0 0 0 0 0 0 1 1 0 0 1"}){
            var ap=new AdvancedChargeModule(null,new File("."));
            ap.mask=15;
            ap.readApStatus(off,true);
            check(!ap.warmActive&&ap.mask==15,"AP awaits first capture");
            ap.readApStatus(single,true);
            check(!ap.warmActive&&ap.mask==(CURRENT|FULL|EXTRA)&&grade(AP,2,ap.mask)==PARTIAL,"rollback single AP layer");
            ap.mask=15;
            ap.readApStatus(off,false);
            check((ap.mask&WARM)==0,"capability refresh cannot re-enable partial AP warm");
            try{AdvancedChargeModule.verifyApWarmOff(single);throw new AssertionError("partial restore");}
            catch(IOException expected){count++;}
        }
        AdvancedChargeModule.verifyApWarmOff(off);
        var pair=new AdvancedChargeModule(null,new File("."));
        pair.mask=15;
        pair.readApStatus(both,true);
        check(pair.warmActive&&pair.mask==15,"new session accepts verified AP pair");
        pair.readApStatus(off,true);
        check(!pair.warmActive&&(pair.mask&WARM)==0,"loss of both layers after activation");
        check(AdvancedChargeModule.armedMask(null)==0,"no command");
        check(AdvancedChargeModule.armedMask(request)==(CURRENT|FULL|WARM|EXTRA),"UFCS armed");
        check(AdvancedChargeModule.armedMask(new int[]{8,1,0,4540,0,0,0,0})==FULL,"stock ladder");
        check(AdvancedChargeModule.armedMask(new int[]{14,0,0,4540,0,0,0,4000})==EXTRA,"only AP handshake");
        check(AdvancedChargeModule.armedMask(new int[]{14,1,0,4540,1,0,1500,0})==(CURRENT|FULL|WARM),"AP current");
        check(AdvancedChargeModule.armedMask(new int[]{15,0,0,4540,0,0,0,0})==0,"disarmed during negotiation");
        for(int i:new int[]{0,1,2,3,4,5,6,7,8,9,11,12}){
            response[i]++;
            check(!AdvancedChargeModule.matches(response,request),"mismatch "+i);
            response[i]--;
        }
        String clean="1 0 0 0 0 4570 0 0 0 0 2 0 1";
        long[] v=AdvancedChargeModule.parse(clean,13);
        check(AdvancedChargeModule.clean(v,true),"release verification");
        for(int i:new int[]{1,2,3,4,6,7,8,9,11}){
            v[i]=1;check(!AdvancedChargeModule.clean(v,true),"dirty status "+i);v[i]=0;
        }
        try{AdvancedChargeModule.parse("0 0 1",13);throw new AssertionError("short");}
        catch(IOException expected){count++;}
    }
    private static void cells(Path file,int... values)throws IOException{
        Files.createDirectories(file.getParent());
        ByteBuffer b=ByteBuffer.allocate(values.length*4);
        for(int value:values)b.putInt(value);
        Files.write(file,b.array());
    }
    private static void svoocRating(Path root,ChargingCompatibility profile,String key)throws Exception{
        Path sys=Files.createDirectories(root.resolve("module/oplus_chg_v2")).getParent();
        Path common=Files.createDirectories(root.resolve("common"));
        Path virtual=Files.createDirectories(root.resolve("virtual"));
        Path vooc=Files.createDirectories(root.resolve("soc/oplus,vooc"));
        Path current=vooc.resolve("oplus,curr_max_ma");
        Path rating=vooc.resolve("oplus,vooc_power_max_w");
        Path live=common.resolve("device_power");
        Path alias=virtual.resolve("device_power");
        cells(vooc.resolve("oplus,voocphy_support"),3);
        check(AdvancedPps55.devicePower(root,null,common,virtual)==0,"missing SVOOC power");
        check(AdvancedChargeDevice.svoocMaximum(0)==9100,"legacy fallback");
        cells(current,5000);
        var missingPower=new AdvancedChargeDevice(profile,key,new byte[1],"",root,null,sys,false,0);
        check(missingPower.apMax==9100,"unverified VOOC current property is not a power rating");
        cells(rating,80);
        check(AdvancedPps55.devicePower(root,null,common,virtual)==80000,"DT rated watts");
        Files.writeString(alias,"100000");
        check(AdvancedPps55.devicePower(root,null,common,virtual)==100000,"virtual live rating");
        Files.writeString(live,"120000");
        int rated=AdvancedPps55.devicePower(root,null,common,virtual);
        check(rated==120000,"live rating precedes DT and virtual");
        var device=new AdvancedChargeDevice(profile,key,new byte[1],"",root,null,sys,false,rated);
        check(device.issue(AP).isEmpty(),"compatible AP profile");
        check(device.apMax==10900&&device.requestCap(AP,"",15000,false)==10900,"unverified VOOC field does not define the SVOOC rating");
        cells(current,12700);
        device=new AdvancedChargeDevice(profile,key,new byte[1],"",root,null,sys,false,80000);
        check(device.apMax==7200,"unverified VOOC field cannot raise the rated ceiling");
        Files.delete(current);
        device=new AdvancedChargeDevice(profile,key,new byte[1],"",root,null,sys,false,rated);
        check(device.apMax==10900&&device.requestCap(AP,"",9000,false)==9000,"rated power and user ceiling");
        check(device.requestCap(AP,"",15000,false)==10900,"rated power available when no explicit current");
        check(AdvancedChargeDevice.safety("VOOC_CURR: CABLE_MAX_VOTER: en=1 v=4000",device.requestCap(AP,"",15000,false))==4000,"cable protection retained");
        check(AdvancedChargeDevice.safety("VOOC_CURR: CP_FAULT_VOTER: en=1 v=0",device.requestCap(AP,"",15000,false))==0,"fault stop retained");
        check(AdvancedChargeDevice.svoocMaximum(80000)==7200,"80 W rounds down");
        check(AdvancedChargeDevice.svoocMaximum(150000)==12700,"AP wire cap");
        device=new AdvancedChargeDevice(profile,key,new byte[1],"",root,null,sys,false,150000);
        check(device.requestCap(AP,"",15000,false)==12000,"protocol cap retained");
        Files.writeString(live,"300001");
        check(AdvancedPps55.devicePower(root,null,common,virtual)==80000,"invalid live rating falls back to DT");
        cells(vooc.resolve("ABC/oplus,vooc_power_max_w"),67);
        check(AdvancedPps55.devicePower(root,"ABC",common,virtual)==67000,"battery-specific power");
        Files.writeString(vooc.resolve("ABC/status"),"disabled\0");
        check(AdvancedPps55.devicePower(root,"ABC",common,virtual)==80000,"disabled profile ignored");
        Files.delete(rating);
        cells(root.resolve("soc/oplus_chg/oplus,vooc_power_max_w"),65);
        check(AdvancedPps55.devicePower(root,null,common,virtual)==65000,"common DT fallback");
        check(AdvancedChargeDevice.svoocMaximum(300001)==9100,"invalid power uses established fallback");
    }
    private static void pps6(Path root,ChargingCompatibility profile,String key)throws Exception{
        Path sys=Files.createDirectories(root.resolve("module"));
        Files.createDirectory(sys.resolve("oplus_chg_v2"));
        Path rating=root.resolve("soc/oplus,pps_charge/oplus,curr_max_ma");
        String original="1:15:1234567890abcdef1234567890abcdef";
        var config=new AdvancedCharging(root.toFile(),null,null,original,new ChargingCurrentControl());
        var preview=AdvancedCharging.class.getDeclaredField("preview");
        preview.setAccessible(true);
        String token=config.page(true,"").getString("token");
        for(int rated:new int[]{0,3000,4999,5001,6000}){
            if(rated!=0)cells(rating,rated);
            var other=new AdvancedChargeDevice(profile,key,new byte[1],"",root,null,sys,false);
            preview.set(config,other);
            check(!config.page(true,"").has("pps6Supported"),"hide PPS 6 A for "+rated);
            if(rated==0)check(other.requestCap(PPS,"",7000,true)==5000,"fallback is not a rating");
            try{config.change("pps6",token,"1",other);throw new AssertionError("accepted "+rated);}
            catch(IOException expected){count++;}
        }
        cells(rating,5000);
        var d=new AdvancedChargeDevice(profile,key,new byte[1],"",root,null,sys,false);
        preview.set(config,d);
        JSONObject page=config.page(true,"");
        check(page.getBoolean("pps6Supported")&&!page.getBoolean("pps6Enabled")&&!page.has("pps55Supported"),"5 A DT defaults off");
        check(d.requestCap(PPS,"",7000,config.unlock6(PPS,d))==5000,"stock ceiling");
        try{config.configure("pps6",token,"1",d,v->{throw new IllegalStateException("disk full");});}
        catch(IllegalStateException expected){check(!config.unlock6(PPS,d)&&original.equals(config.stored()),"rollback 6 A");}
        config.configure("pps6",token,"1",d,v->check(v.equals(original+":2"),"persist 6 A"));
        try{config.change("pps6",token,"0",null);throw new AssertionError("accepted stale token");}
        catch(IOException expected){count++;}
        var restored=new AdvancedCharging(root.toFile(),null,null,config.stored(),new ChargingCurrentControl());
        preview.set(restored,d);
        boolean active=restored.unlock6(PPS,d);
        check(active&&restored.page(true,"").getBoolean("pps6Enabled")&&!restored.unlock6(UFCS,d)&&!restored.unlock6(AP,d),"only PPS");
        int cap=d.requestCap(PPS,"",7000,active);
        check(cap==6000&&d.requestCap(PPS,"",4700,active)==4700,"6 A maximum respects user limit");
        String[] source={""};
        String all="";
        for(String voter:new String[]{"CABLE_MAX_VOTER","ADAPTER_IMAX_VOTER","BASE_MAX_VOTER"}){
            String prefix="PPS_CURR: "+voter+": en=1, v=";
            all+=prefix+"5000\n";
            check(AdvancedChargeDevice.safety(prefix+"5000",cap,source,false)==5000,"stock "+voter);
            check(AdvancedChargeDevice.safety(prefix+"5000",7000,source,active)==6000,"bound "+voter);
            for(int vote:new int[]{0,3000,4999,5001,5500})
                check(AdvancedChargeDevice.safety(prefix+vote,cap,source,active)==vote&&voter.equals(source[0]),"preserve "+voter+" "+vote);
            check(AdvancedChargeDevice.safety("UFCS_CURR: "+voter+": en=1 v=5000",cap,source,active)==5000,"scope "+voter);
        }
        check(AdvancedChargeDevice.safety(all,cap,source,active)==6000&&source[0].isEmpty(),"all three 5 A votes");
        check(AdvancedChargeDevice.safety(all+"PPS_CURR: IBUS_OVER_VOTER: en=1 v=5000",cap,source,active)==5000,"independent protection");
        check(AdvancedChargeDevice.safety(all+"PPS_CURR: BCC_VOTER: en=1 v=0",cap,source,active)==0,"stop wins");
        check(AdvancedChargeDevice.safety(all+"PPS_CURR: BASE_MAX_VOTER: en=0 v=3000",cap,source,active)==6000,"inactive vote");
        var policy=new AdvancedChargePolicy(PPS,d.limits(PPS,15,0),new Connection(),0);
        int safe=AdvancedChargeDevice.safety(all,cap,source,active),ma=1500;
        for(int i=0;i<18;i++){
            ma=policy.step(i*1000L,3900+i,40,ma,2,300,300,450,7000,cap,safe,null,false);
            check(ma==1500+(i+1)/2*500,"PPS 500 mA steps with 2 s settling at "+i);
            policy.applied(ma);
        }
        check(ma==6000,"PPS ramp reaches 6 A with three 5 A votes");
        int reduced=AdvancedChargeDevice.safety(all+"PPS_CURR: IBAT_OVER_VOTER: en=1 v=4200",cap,source,active);
        check(policy.step(18000,3918,40,ma,2,300,300,450,7000,cap,reduced,null,false)==4200,"live protection during 6 A");
        restored.change("pps6",restored.page(true,"").getString("token"),"0",null);
        check(d.requestCap(PPS,all,7000,restored.unlock6(PPS,d))==5000,"return to 5 A");
        check(original.equals(restored.stored())&&!restored.unlock6(PPS,d),"off restores original settings");
        config.reset();
        check(!config.configured()&&!config.unlock6(PPS,d),"clear all");
    }
    private static void pps55(Path root,ChargingCompatibility profile,String key)throws Exception{
        Path sys=Files.createDirectories(root.resolve("module"));
        Files.createDirectory(sys.resolve("oplus_chg_v2"));
        Path p=root.resolve("soc/oplus,pps_charge");
        Path a=root.resolve("soc/virtual_cp@0"),b=root.resolve("soc/vendor/virtual_cp@1");
        Path[] pps={p};
        cells(p.resolve("oplus,curr_max_ma"),3000);
        cells(p.resolve("oplus,pps_full_normal_sw_vbat"),4550);
        cells(p.resolve("oplus,cp_ic"),11,11,13);
        cells(a.resolve("phandle"),11);cells(a.resolve("oplus,input_curr_max_ma"),2500,500);
        cells(b.resolve("linux,phandle"),13);cells(b.resolve("oplus,input_curr_max_ma"),2000);
        cells(root.resolve("soc/othercp/phandle"),15);
        cells(root.resolve("soc/othercp/oplus,input_curr_max_ma"),12000);
        check(AdvancedPps55.cpMaximum(root,pps)==5000,"sum only distinct referenced PPS paths");
        Files.writeString(b.getParent().resolve("status"),"disabled\0");
        check(AdvancedPps55.cpMaximum(root,pps)==0,"ignore disabled ancestors");
        Files.writeString(b.getParent().resolve("status"),"okay\0");
        cells(p.resolve("oplus,cp_ic"),11,11);
        check(AdvancedPps55.cpMaximum(root,pps)==3000,"deduplicate handles");
        cells(p.resolve("oplus,cp_ic"),11,13);
        String vote="PPS_CURR: MAX_VOTER: en=1 v=3000";
        check(AdvancedPps55.ratedVote(vote,"PPS_CURR")==3000&&AdvancedPps55.ratedVote(vote,"UFCS_CURR")==0,
            "rating scoped to protocol");
        check(AdvancedPps55.target(2,3000,0,5000,67000,0)==6400,"dual cell with VOOC rating");
        check(AdvancedPps55.target(1,0,3000,5000,0,5000)==11400,"single cell with UFCS rating");
        check(AdvancedPps55.target(1,3000,3000,4999,100000,6000)==0,"pump below 5 A");
        check(AdvancedPps55.target(1,3000,3000,5000,66000,4999)==0,"neither rating qualifies");
        for(int value:new int[]{0,2500,3300,4500,5000,6000})
            check(AdvancedPps55.target(2,value,value,6000,100000,6000)==0,"only stock 3 A "+value);
        check(AdvancedPps55.target(1,3000,5000,6000,80000,6000)==0,"conflicting ratings");
        check(AdvancedPps55.target(0,3000,3000,6000,80000,6000)==0,"unknown topology");
        byte[] ko="acol_pps55=1\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        var missing=new AdvancedChargeDevice(profile,key,ko,"",root,null,sys,false);
        check(missing.pps55Target==0,"UFCS fallback default does not prove eligibility");
        cells(root.resolve("soc/oplus,vooc/oplus,vooc_power_max_w"),67);
        var ok=new AdvancedChargeDevice(profile,key,ko,"",root,null,sys,false);
        check(ok.pps55Target==6400&&ok.ppsMax==3000,"eligible device keeps 3 A until verified");
        check(new AdvancedChargeDevice(profile,key,new byte[10],"",root,null,sys,false).pps55Target==0,"older KO");
        String id="1234567890abcdef1234567890abcdef";
        var config=new AdvancedCharging(root.toFile(),null,null,"1:15:"+id,new ChargingCurrentControl());
        var field=AdvancedCharging.class.getDeclaredField("preview");
        field.setAccessible(true);field.set(config,missing);
        check(!config.page(true,"").has("pps55Supported"),"unsupported switch hidden");
        String token=config.page(true,"").getString("token");
        try{config.change("pps55",token,"1",missing);throw new AssertionError("unsupported switch");}
        catch(IOException expected){count++;}
        field.set(config,ok);
        check(config.page(true,"").getBoolean("pps55Supported")&&!config.page(true,"").getBoolean("pps55Enabled"),"old settings default off");
        try{config.configure("pps55",token,"1",ok,v->{throw new IllegalStateException("disk full");});}
        catch(IllegalStateException expected){check(!config.page(true,"").getBoolean("pps55Enabled"),"rollback 5 A");}
        config.configure("pps55",token,"1",ok,v->check(v.equals("1:15:"+id+":1"),"save switch"));
        config=new AdvancedCharging(root.toFile(),null,null,config.stored(),new ChargingCurrentControl());
        field.set(config,ok);
        JSONObject page=config.page(true,"");
        check(page.getBoolean("pps55Enabled")&&!page.getBoolean("pps55Active"),"persisted intent is not a live hook");
        config.change("pps55",page.getString("token"),"0",null);
        check(config.stored().equals("1:15:"+id),"disable preserves settings");
        config.reset();check(!config.configured(),"reset all");

        long[] status={1,1,1,4400,6400,6400,0,1};
        check(AdvancedPps55.verified(status,6400),"verified 2S OCP");
        check(AdvancedPps55.verified(new long[]{1,1,1,7500,11400,11400,0,1},11400),"verified 1S OCP");
        check(AdvancedPps55.verified(new long[]{1,1,0,6400,6400,6400,0,0},6400),"original already adequate");
        for(int i=0;i<8;i++){
            long[] bad=status.clone();bad[i]=i==6?1:0;
            check(!AdvancedPps55.verified(bad,6400),"reject incomplete readback "+i);
        }
        check(!AdvancedPps55.verified(status,11400)&&!AdvancedPps55.verified(null,6400),"topology mismatch or missing readback");
        check(AdvancedPps55.adapterLimit(55000,33000)==5000&&AdvancedPps55.adapterLimit(65000,33000)==5000,"55 W hard limit");
        check(AdvancedPps55.adapterLimit(33000,33000)==3000&&AdvancedPps55.adapterLimit(44000,33000)==4000,"adapter ceiling");
        check(AdvancedPps55.adapterLimit(55000,0)==3000&&AdvancedPps55.adapterLimit(0,33000)==3000,"missing power data");
        check(AdvancedPps55.ceiling(5000,false)==3000&&AdvancedPps55.ceiling(4000,true)==4000,"unverified and user limits");
        check(AdvancedChargeDevice.safety("PPS_CURR: CABLE_MAX_VOTER: en=1 v=3000",5000)==3000,"3 A cable");
        int[] arm={PPS,1,1,4540,0,0,0,6400};
        long[] reply={1,PPS,11,1,1,4540,0,0,0,6400,0,0,0};
        check(AdvancedChargeModule.matches(reply,arm)&&(AdvancedChargeModule.armedMask(arm)&EXTRA)!=0,"PPS auxiliary field");
        reply[9]=0;
        check(!AdvancedChargeModule.matches(reply,arm),"missing OCP echo");
        check(AdvancedChargeDevice.safety("PPS_CURR: IBAT_OVER_VOTER: en=1 v=0",5000)==0,"retain OCP stop");
    }

    private static Path vote(Path root,String name)throws IOException{
        Path dir=Files.createDirectory(root.resolve(name+"_DISABLE"));
        Files.writeString(dir.resolve("force_val"),"0");
        return Files.writeString(dir.resolve("force_active"),"0");
    }
    private static void isolation(Path root)throws Exception{
        var log=new java.util.ArrayList<Integer>();
        Path mmi=Files.writeString(root.resolve("mmi"),"1");
        Path vooc=vote(root,"VOOC");
        var iso=new AdvancedIsolation(root,mmi,log::add);
        iso.start(AP);
        check(log.equals(Arrays.asList(2))&&OplusVotes.readSwitch(vooc),"AP missing optional nodes");
        iso.endPulse(AP);iso.endIsolation(AP);
        Path ufcs=vote(root,"UFCS"),pps=vote(root,"PPS");
        log.clear();
        iso.start(AP);
        check(log.equals(Arrays.asList(4,12,14))&&OplusVotes.readSwitch(vooc)&&OplusVotes.readSwitch(ufcs)
            &&OplusVotes.readSwitch(pps)&&OplusVotes.readSwitch(mmi),"AP isolate before exit");
        try{iso.endIsolation(AP);throw new AssertionError("early release");}catch(IOException expected){count++;}
        iso.endPulse(AP);
        check(!OplusVotes.readSwitch(vooc)&&OplusVotes.readSwitch(ufcs)&&OplusVotes.readSwitch(pps)&&
            log.get(log.size()-1)==12,"AP competitors stay off through handshake");
        iso.endIsolation(AP);
        check(!OplusVotes.readSwitch(ufcs)&&!OplusVotes.readSwitch(pps)&&
            log.equals(Arrays.asList(4,12,14,12,4,0)),"AP restored");
        log.clear();
        iso.start(UFCS);
        check(OplusVotes.readSwitch(vooc)&&!OplusVotes.readSwitch(mmi)&&!OplusVotes.readSwitch(pps)
            &&log.equals(Arrays.asList(2,3)),"isolate VOOC before MMI");
        iso.endPulse(UFCS);
        check(OplusVotes.readSwitch(mmi)&&OplusVotes.readSwitch(vooc)&&log.get(2)==2,"UFCS wait");
        iso.endIsolation(UFCS);
        check(!OplusVotes.readSwitch(vooc)&&log.get(3)==0,"UFCS restored");
        log.clear();
        Files.writeString(ufcs,"1");
        iso.start(AP);
        Files.writeString(pps.resolveSibling("force_val"),"0");
        iso.endPulse(AP);iso.endIsolation(AP);
        check(log.equals(Arrays.asList(8,10,8,0))&&OplusVotes.readSwitch(ufcs)&&OplusVotes.readSwitch(pps),
            "preserve preexisting and changed votes");
        Files.writeString(vooc,"1");
        log.clear();
        iso.start(UFCS);iso.endPulse(UFCS);iso.endIsolation(UFCS);
        check(log.equals(Arrays.asList(1,0))&&OplusVotes.readSwitch(vooc),"external VOOC force");
        try{iso.start(AP);throw new AssertionError("VOOC already owned");}catch(IOException expected){count++;}
        Files.writeString(vooc,"0");
        Files.writeString(ufcs,"0");
        Files.writeString(pps,"0");
        var interrupted=new AdvancedIsolation(root,mmi,flags->{
            if(flags==12)throw new IOException("simulated journal failure");
            log.add(flags);
        });
        try{interrupted.start(AP);throw new AssertionError("journal failure");}catch(IOException expected){count++;}
        check(log.get(log.size()-1)==4&&OplusVotes.readSwitch(ufcs)&&!OplusVotes.readSwitch(pps)
            &&!OplusVotes.readSwitch(vooc),"only journaled votes written");
        interrupted.endIsolation(AP);
        check(!OplusVotes.readSwitch(ufcs)&&log.get(log.size()-1)==0,"partial setup cleanup");
    }
    private static void device()throws Exception{
        String key="6.6-android15-8-4k";
        check(AdvancedChargeDevice.kmi("6.6.118-android15-8-o-g1524d9b076be-4k",4096).equals(key),"KMI");
        check(AdvancedChargeDevice.kmi("6.6.1-android15-8",16384).endsWith("-16k"),"page");
        check(AdvancedChargeDevice.canLoad("State:\tS\nCapEff:\t0000000000010000\nVm:\t0"),"module permission");
        check(!AdvancedChargeDevice.canLoad("CapEff:\t000000000000ffff"),"no module permission");
        check(!AdvancedChargeDevice.canLoad("CapPrm:\t0000000000010000"),"ineffective permission");
        check(AdvancedChargeDevice.kmi("6.6.1-unknown",4096).isEmpty(),"unknown KMI");
        Path root=Files.createTempDirectory("acol-advanced-");
        try{
            isolation(Files.createDirectory(root.resolve("votes")));
            Path sys=Files.createDirectory(root.resolve("module"));
            check(!AdvancedChargeDevice.moduleIssue(sys,false).isEmpty(),"driver absent");
            Files.createDirectory(sys.resolve("oplus_chg_v2"));
            check(AdvancedChargeDevice.moduleIssue(sys,false).isEmpty(),"driver alone");
            Files.createDirectory(sys.resolve("acol_charge"));
            check(AdvancedChargeDevice.moduleIssue(sys,true).isEmpty(),"own instance");
            String other=AdvancedChargeDevice.moduleIssue(sys,false);
            check(!other.isEmpty()&&!other.contains("CVCHG"),"foreign ACol module");
            Files.createDirectory(sys.resolve("cvchg"));
            for(boolean ours:new boolean[]{true,false})
                check("充电模块冲突，避让CVCHG".equals(AdvancedChargeDevice.moduleIssue(sys,ours)),"resident CVCHG");
            Path vooc=Files.createDirectories(root.resolve("soc/oplus,vooc"));
            Path phy=vooc.resolve("oplus,voocphy_support");
            check(ChargingCompatibility.voocPhy(root)==0,"missing");
            Files.write(phy,new byte[0]);check(ChargingCompatibility.voocPhy(root)==0,"empty");
            for(int n=1;n<=4;n++){
                Files.write(phy,ByteBuffer.allocate(4).putInt(n).array());
                check(ChargingCompatibility.voocPhy(root)==(n==4?0:n),"phy "+n);
            }
            Files.write(phy,new byte[]{0,0,0,3});
            Files.writeString(vooc.resolve("status"),"disabled\0");check(ChargingCompatibility.voocPhy(root)==0,"disabled");
            Path u=Files.createDirectories(root.resolve("soc/oplus,ufcs_charge"));
            Files.write(u.resolve("oplus,ufcs_full_normal_sw_vbat"),ByteBuffer.allocate(4).putInt(4570).array());
            Files.createFile(u.resolve("oplus,support_pr"));
            AdvancedChargeDevice d=new AdvancedChargeDevice(ChargingCompatibility.unavailable("unsupported"),key,null,"missing",root,null,sys,false);
            check(d.pr&&d.factory==4560&&!d.usable()&&d.conflict.isEmpty(),"DT and missing module");
            var ctor=ChargingCompatibility.class.getDeclaredConstructor(String.class,int.class,java.util.EnumSet.class);
            ctor.setAccessible(true);
            var profile=ctor.newInstance("",2,java.util.EnumSet.of(OplusVotes.Node.PPS_CURR,OplusVotes.Node.UFCS_CURR));
            svoocRating(root.resolve("svooc-rating"),ctor.newInstance("",2,java.util.EnumSet.of(OplusVotes.Node.VOOC_CURR)),key);
            pps55(root.resolve("pps55"),profile,key);
            pps6(root.resolve("pps6"),profile,key);
            Path pps=root.resolve("soc/oplus,pps_charge");
            Files.writeString(vooc.resolve("status"),"okay\0");
            for(Path dir:new Path[]{vooc,pps,u}){
                cells(dir.resolve("oplus,curr_max_ma"),4500);
                Files.createDirectories(dir.resolve("ABC"));
            }
            cells(u.resolve("oplus,ufcs_full_normal_sw_vbat"),4400);
            cells(u.resolve("ufcs_charge_oplus_strategy/oplus,temp_range"),0,420,485);
            cells(u.resolve("ufcs_oplus_lcf_strategy/oplus,temp_range"),0,350,435);
            cells(pps.resolve("oplus,pps_full_normal_sw_vbat_third"),4450);
            cells(pps.resolve("oplus,pps_charge_strategy_temp"),0,430,510);
            String curve="pps_charge_third_strategy/strategy_soc_range_high/strategy_temp_normal_high";
            cells(pps.resolve(curve),9000,4370,3000,1,0);
            Files.createDirectories(u.resolve("ABC/ufcs_charge_oplus_strategy"));
            var parent=new AdvancedChargeDevice(profile,key,new byte[1],"",root,"ABC",sys,false,0);
            check(parent.factory==4400&&parent.stock==4370&&parent.overHigh==480&&parent.pr,"profile inherits parent curves");
            check(parent.warm[UFCS]==435&&parent.warm[PPS]==430,"inherit warm thresholds");
            for(int type:new int[]{UFCS,PPS})check(parent.maximum(type,"")==4500,"inherit protocol ceiling");
            check(parent.maximum(AP,"")==9100,"AP uses power fallback, not VOOC field");
            String max="UFCS_CURR: MAX_VOTER: en=1 v=";
            check(parent.maximum(UFCS,max+"3000")==3000,"UFCS live ceiling below DT");
            check(parent.maximum(UFCS,"UFCS_CURR: effective=DEBUG_FORCE_CLIENT type=Min v=5000\n"+max+"7200\n")==7200,
                "UFCS client overrides DT even with forced effective value");
            for(String invalid:new String[]{"UFCS_CURR: MAX_VOTER: en=0 v=3400",max+"0",max+"-22",max+"1499",
                    max+"13701",max+"invalid","PPS_CURR: MAX_VOTER: en=1 v=2700","UFCS_CURR: BASE_MAX_VOTER: en=1 v=2900"})
                check(parent.maximum(UFCS,invalid)==4500,"invalid or unrelated MAX falls back to DT");
            check(parent.maximum(PPS,"PPS_CURR: MAX_VOTER: en=1 v=2500")==4500,"PPS positive MAX unchanged");
            check(parent.maximum(AP,"VOOC_CURR: MAX_VOTER: en=1 v=2500")==9100,"AP rating remains independent of current votes");
            check(AdvancedChargeDevice.safety(max+"0",parent.maximum(UFCS,max+"0"))==0,"UFCS stop vote still stops");
            check(AdvancedChargeDevice.safety("PPS_CURR: MAX_VOTER: en=1 v=0",4500)==0,"PPS stop vote unchanged");
            String guarded=max+"8000\nUFCS_CURR: IBUS_OVER_VOTER: en=1 v=3100\n";
            check(AdvancedChargeDevice.safety(guarded,parent.maximum(UFCS,guarded))==3100,"lower protection vote wins");
            cells(u.resolve("ABC/oplus,curr_max_ma"),4200);
            cells(u.resolve("ABC/oplus,ufcs_full_normal_sw_vbat"),4410);
            cells(u.resolve("ABC/ufcs_charge_oplus_strategy/oplus,temp_range"),0,430,490);
            cells(pps.resolve("ABC/"+curve),9000,4360,3000,1,0);
            cells(pps.resolve("ABC/oplus,curr_max_ma"),0);
            cells(pps.resolve("ABC/oplus,pps_charge_strategy_temp"),0,435,510);
            cells(vooc.resolve("ABC/oplus,curr_max_ma"),6700);
            Files.writeString(vooc.resolve("ABC/status"),"disabled\0");
            var child=new AdvancedChargeDevice(profile,key,new byte[1],"",root,"ABC",sys,false,0);
            check(child.ufcsMax==4200&&child.ppsMax==4500&&child.apMax==9100,"valid child only; AP based on power");
            check(child.factory==4410&&child.stock==4360&&child.overHigh==485&&child.warm[PPS]==435,"child properties");
            var missing=new AdvancedChargeDevice(profile,key,null,"未随包提供模块",root,null,sys,false);
            check(missing.conflict.isEmpty()&&!missing.usable()&&missing.issue(PPS).equals(missing.reason),"check KO first");
            var blocked=new AdvancedChargeDevice(profile,key,new byte[1],"",root,null,sys,false);
            check(!blocked.usable()&&blocked.compatibilityIssue(PPS).isEmpty()&&blocked.compatibilityIssue(UFCS).isEmpty(),"compatible but blocked");
            check(blocked.issue(PPS).equals("充电模块冲突，避让CVCHG")&&!blocked.issue(AP).equals(blocked.conflict),"conflict separate");
            var controller=new AdvancedCharging(root.toFile(),null,null,"",new ChargingCurrentControl());
            var field=AdvancedCharging.class.getDeclaredField("preview");
            field.setAccessible(true);field.set(controller,blocked);
            var preview=controller.page(false,"");
            check(!preview.getBoolean("available")&&preview.getString("issue").isEmpty()&&
                preview.getString("conflict").equals(blocked.conflict),"conflict disables enable only");
            for(int i=0;i<2;i++){
                var row=preview.getJSONArray("protocols").getJSONObject(i);
                check(row.getBoolean("compatible")&&row.getString("reason").equals("兼容"),"preserve compatible protocol");
            }
            var absent=new AdvancedChargeDevice(ChargingCompatibility.unavailable("unsupported"),key,new byte[1],"",root,null,sys,false);
            check(absent.conflict.isEmpty()&&!absent.usable(),"no protocols before conflict");
            File zip=root.resolve("advanced.zip").toFile();
            byte[] b=new byte[128];b[0]=127;b[1]='E';b[2]='L';b[3]='F';b[4]=2;b[5]=1;b[16]=1;b[18]=(byte)183;
            String hash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(b));
            for(boolean corrupt:new boolean[]{false,true}){
                try(ZipOutputStream out=new ZipOutputStream(new FileOutputStream(zip))){
                    out.putNextEntry(new ZipEntry("index"));out.write(("acol_charge 1\n"+key+" "+hash+"\n").getBytes());
                    out.putNextEntry(new ZipEntry(key+".ko"));if(corrupt)b[90]++;out.write(b);
                }
                try{check(Arrays.equals(AdvancedChargeDevice.image(zip,key),b)&&!corrupt,"digest");}
                catch(IOException e){check(corrupt&&e.getMessage().contains("校验"),"mismatched hash");}
                try{AdvancedChargeDevice.image(zip,"6.6-android15-8-16k");throw new AssertionError("wrong kernel");}
                catch(IOException expected){count++;}
            }
        }finally{
            try(var paths=Files.walk(root)){
                for(Path p:paths.sorted(java.util.Comparator.reverseOrder()).toArray(Path[]::new))Files.delete(p);
            }
        }
    }

    private static void floatEvents(){
        var log=new ChargeEvents();
        var t=new RecordTrack(false);
        t.session=1;t.state=1;
        var r=new Core.Reading();
        r.elapsed=3000;r.online=true;r.wiredVbusMv=5000;
        Core.applyTail(r,4510,0,1);
        for(String phase:new String[]{"","Fast","None","Unknown"})
            log.observeFloat(t,r,()->phase,()->{throw new AssertionError("premature FV_MIN read");});
        for(Integer mv:new Integer[]{null,0,9100})
            log.observeFloat(t,r,()->"Trickle",()->mv);
        check(!t.floating&&log.drain().isEmpty(),"ordinary 5 V or invalid FV_MIN is not a float event");
        r.full=true;
        log.observeFloat(t,r,()->"Trickle",()->4530);
        r.full=false;r.online=false;
        log.observeFloat(t,r,()->"Trickle",()->4530);
        r.online=true;r.enabled=false;
        log.observeFloat(t,r,()->"Trickle",()->4530);
        r.enabled=true;
        check(log.drain().isEmpty(),"ignore full, offline and disabled charging");
        log.observeFloat(t,r,()->"Trickle",()->4530);
        var entries=log.drain();
        check(entries.size()==1&&entries.get(0).kind.equals("float")&&entries.get(0).at==3000&&
            entries.get(0).mv==4530&&entries.get(0).mode.isEmpty(),"driver FV_MIN outside takeover");
        for(String phase:new String[]{"Trickle","","Unknown","Trickle"}){
            r.elapsed+=100;
            log.observeFloat(t,r,()->phase,()->{throw new AssertionError("duplicate float request");});
        }
        check(t.floating&&log.drain().isEmpty(),"missing phase preserves float");
        for(String phase:new String[]{"Fast","None","full","disabled","offline"}){
            r.elapsed+=100;
            r.full=phase.equals("full");r.enabled=!phase.equals("disabled");r.online=!phase.equals("offline");
            log.observeFloat(t,r,()->phase,()->4500);
            log.observeFloat(t,r,()->phase,()->4500);
            entries=log.drain();
            check(!t.floating&&entries.size()==1&&entries.get(0).kind.equals("float_exit")&&entries.get(0).at==r.elapsed,
                "single float exit on "+phase);
            r.full=false;r.enabled=r.online=true;r.elapsed+=100;
            log.observeFloat(t,r,()->"Trickle",()->4500);
            check(t.floating&&log.drain().size()==1,"float re-entry");
        }
        t.resetProtocol();t.session=2;
        log.applied(5000,PPS,true,1700,false,true,4480,365,345,"",0);
        r.elapsed=6000;
        log.observeFloat(t,r,()->"Trickle",()->4520);
        check(!t.floating&&log.drain().size()==2,"CV under takeover is separate from float");
        log.exit(7000,"交回");
        r.elapsed=8000;
        log.observeFloat(t,r,()->"Trickle",()->4520);
        entries=log.drain();
        check(entries.size()==2&&entries.get(0).kind.equals("exit")&&entries.get(1).mv==4520,
            "next charge records float after takeover exits");
        log.exitFloat(t,9000);log.exitFloat(t,9000);
        check(!t.floating&&log.drain().size()==1,"tail completion exits once");
    }

    private static void protocolFullEvents(){
        var log=new ChargeEvents();
        var t=new RecordTrack(false);
        var r=new Core.Reading();
        r.online=true;r.full=true;
        var status=new java.util.HashMap<String,String>();
        int[] types={PPS,UFCS,AP,13};
        String[] labels={"PPS","UFCS","SVOOC","VOOC"};
        String[] clients={"CHG_FULL_VOTER","CHG_FULL_WARM_VOTER","WARM_FULL_VOTER","CHG_FULL_COOL_VOTER"};
        for(int i=0;i<types.length;i++){
            t.resetProtocol();status.clear();
            r.chargingType=types[i];
            String name=i<2?labels[i]:"VOOC";
            String gate=name+(i==1||i==3?"_NOT_ALLOW":"_DISABLE");
            String voter=gate+": "+clients[i]+":\t en=";
            status.put(gate,voter+"1 v=1");
            t.protocolFull.observe(r,status::get,log);
            check(log.drain().isEmpty(),"stale full vote on first observation");
            status.put(gate,voter+"0 v=1\n"+gate+": effective=none type=Set_any v=0");
            t.protocolFull.observe(r,status::get,log);
            status.put(gate,voter+"0, v=1");
            t.protocolFull.observe(r,status::get,log);
            status.put(gate,voter+"1 v=0");
            t.protocolFull.observe(r,status::get,log);
            check(log.drain().isEmpty(),"intercepted, disabled and zero votes ignored");
            status.put(gate,voter+"1, v=1\n"+gate+": effective=USER_VOTER type=Set_any v=1");
            r.elapsed=12000;
            if(i==0)r.chargingType=2;
            t.protocolFull.observe(r,status::get,log);
            t.protocolFull.observe(r,status::get,log);
            var entries=log.drain();
            check(entries.size()==1&&entries.get(0).kind.equals("protocol_full")&&entries.get(0).at==12000&&
                entries.get(0).mode.equals(labels[i])&&entries.get(0).reason.equals(clients[i]),"protocol vote "+labels[i]);
        }
        t.resetProtocol();r.chargingType=PPS;
        t.protocolFull.observe(r,g->g+": effective=none type=Min v=-22",log);
        t.protocolFull.observe(r,g->g+": effective=CHG_FULL_VOTER type=Set_any v=1",log);
        t.protocolFull.observe(r,g->"",log);
        t.protocolFull.observe(r,g->g+": effective=CHG_FULL_VOTER type=Set_any v=1",log);
        check(log.drain().size()==1,"two gates and unreadable interval deduplicated");
        t.protocolFull.observe(r,g->g+": effective=none type=Min v=-22",log);
        t.protocolFull.observe(r,g->"CHG_DISABLE: CHG_FULL_VOTER: en=1 v=1",log);
        check(log.drain().isEmpty(),"ignore unrelated global full marker");
        t.protocolFull.observe(r,g->g+": effective=CHG_FULL_VOTER type=Set_any v=1",log);
        check(log.drain().size()==1,"new full after clearing");
    }

    private static final class Monitor {
        final ChargeEvents events=new ChargeEvents();
        final RecordTrack t=new RecordTrack(false);
        final Core.Reading r=new Core.Reading();
        final java.util.Map<String,String> votes=new java.util.HashMap<>();
        boolean paused,gap;
        Monitor(){
            t.session=t.state=1;r.online=r.enabled=r.vendorLogRead=true;
            r.chargingType=PPS;r.vmax=r.vmin=4000;r.fv=4530;r.pct=55;
        }
        void sample(int sec,int mv,int current){
            r.elapsed=sec*1000L;r.wiredVbusMv=mv;r.current=-current;
            t.anomalies.observe(t,r,events,gap,g->votes.getOrDefault(g,g+": effective=none type=Set_any v=0"),()->paused);
            gap=false;
        }
        void start(){sample(0,9000,3000);sample(3,9010,3000);}
        void apply(int sec,int ma,String voter){
            events.applied(sec*1000L,PPS,true,ma,false,false,4000,380,340,voter,ma);
        }
        void expect(String kinds){
            String actual=events.drain().stream().map(e->e.kind).collect(java.util.stream.Collectors.joining(","));
            check(kinds.equals(actual),"expected ["+kinds+"], got ["+actual+"]");
        }
    }

    private static void powerSanity(){
        for(int type:new int[]{PPS,UFCS,AP}){
            check(!AdvancedPower.placeholder(type,5000,4000,false,55000,10000,0,false),"ordinary 5 V power");
            check(AdvancedPower.placeholder(type,9000,0,true,55000,10000,0,false),"10 W placeholder");
            check(AdvancedPower.placeholder(type,10000,2000,false,55000,14999,0,false)&&
                !AdvancedPower.placeholder(type,10000,2000,false,55000,15000,0,false),"startup contradiction boundary");
            check(AdvancedPower.placeholder(type,10000,2500,true,15000,55000,0,false)&&
                !AdvancedPower.placeholder(type,10000,2499,true,15000,55000,0,false),"active contradiction boundary");
            check(!AdvancedPower.placeholder(type,10000,9000,true,100000,45000,0,false),"real mid-session derating");
            check(AdvancedPower.placeholder(type,10000,2000,false,55000,55000,1399,false)==(type==UFCS)&&
                !AdvancedPower.placeholder(type,10000,2000,false,55000,55000,1400,false),"UFCS 70 percent threshold");
            check(AdvancedPower.placeholder(type,10000,1500,true,55000,55000,1000,false)==(type==UFCS)&&
                !AdvancedPower.placeholder(type,10000,1500,true,55000,55000,1001,false),"UFCS active current contradiction");
        }
        check(!AdvancedPower.placeholder(PPS,10000,5000,true,55000,10000,0,true)&&
            AdvancedPower.placeholder(PPS,10000,5000,true,10000,55000,0,true),"verified PPS uses adapter rating");
        String v="UFCS_CURR: ADAPTER_IMAX_VOTER: en=1, v=1000";
        check(AdvancedPps55.vote(v,"UFCS_CURR","ADAPTER_IMAX_VOTER")==1000&&AdvancedChargeDevice.safety(v,8500)==1000,
            "contradictory telemetry never overrides protection");
        var power=new AdvancedPower();
        check(power.sample(0,PPS,9000,3000,false,10000,33000,0,false)==AdvancedPower.State.WAIT&&power.ppsLimit()==3000,
            "placeholder cannot arm unlock");
        check(power.sample(500,PPS,9000,3000,false,55000,33000,0,false)==AdvancedPower.State.READY&&power.ppsLimit()==5000,"valid PPS");
        check(power.sample(1000,PPS,9000,4000,true,10000,33000,0,true)==AdvancedPower.State.HOLD&&
            power.sample(4499,PPS,9000,4000,true,0,0,0,true)==AdvancedPower.State.HOLD&&power.ppsLimit()==5000,"short invalid burst");
        check(power.sample(4500,PPS,9000,4000,true,10000,33000,0,true)==AdvancedPower.State.RELEASE&&
            power.ppsLimit()==3000,"expire after 3.5 seconds");
        check(power.sample(5000,PPS,9000,4000,true,44000,33000,0,true)==AdvancedPower.State.READY&&power.ppsLimit()==4000,
            "fresh valid power replaces held cap");
        power.invalidate();
        check(power.sample(5050,PPS,9000,4000,false,0,0,0,false)==AdvancedPower.State.WAIT&&power.ppsLimit()==3000,
            "renegotiation forgets power but remembers available nodes");
        check(power.sample(5100,UFCS,9000,4000,false,10000,10000,0,false)==AdvancedPower.State.WAIT&&power.ppsLimit()==3000,
            "no reuse across protocols");
        power.reset();
        check(power.sample(5300,AP,9000,4000,false,0,0,0,false)==AdvancedPower.State.READY,"missing optional nodes");
    }

    private static void chargingSoc(){
        var log=java.util.Map.of("batt_soc","41","ui_soc","44","smooth_soc","45");
        check(ChargingThermal.controlSoc(log)==41,"use gauge SOC before UI or smoothed SOC");
        for(String bad:new String[]{"","-1","101","NaN","Infinity","--"})
            check(ChargingThermal.controlSoc(java.util.Map.of("batt_soc",bad,"ui_soc","62"))==62,
                "invalid gauge SOC falls back to UI");
        check(ChargingThermal.controlSoc(java.util.Map.of("ui_soc","83"))==83,"missing gauge SOC");
        check(Double.isNaN(ChargingLog.controlSoc(java.util.Map.of("ui_soc","-1","smooth_soc","81"))),
            "no valid log SOC, use system fallback");
        for(int gauge:new int[]{0,74,75,79,80,84,85,94,95,97,98,100}){
            int ui=gauge<95?100:60;
            var sample=ChargingLog.sample(null,"/",path->path.endsWith("_head")?
                ",batt_soc,ui_soc,charge_type,wired_online,fv_mv,batt_full,mmi_chg":
                ","+gauge+","+ui+",8,1,4530,0,1");
            double soc=ChargingThermal.controlSoc(sample.data());
            check(soc==gauge&&ChargingCurrentControl.Handoff.NORMAL.bySoc(true,soc,true,false)==(gauge>=95),
                "basic handoff uses gauge SOC");
            var m=new Monitor();m.r.pct=ui;sample.applyCharging(m.r);
            check(m.r.logSoc==soc&&m.r.pct==ui,"event SOC matches controller without changing recorded percentage");
            m.start();m.apply(4,600,"");m.expect("start");
            m.sample(6,5000,0);m.sample(9,5000,0);m.expect(gauge>=95?"":"drop");
            var generic=new Monitor();generic.r.pct=ui;sample.applyCharging(generic.r);
            generic.start();generic.sample(6,5000,0);generic.sample(9,5000,0);
            generic.expect(gauge>=98?"":"drop");
            new ChargingLog.Sample(new String[0],java.util.Map.of()).applyCharging(m.r);
            check(Double.isNaN(m.r.logSoc)&&m.r.pct==ui,"missing frame cannot reuse previous SOC");
        }
    }

    private static void anomalyEvents(){
        var tail=new Monitor();tail.start();tail.apply(4,600,"");tail.expect("start");
        tail.r.pct=95;tail.r.chargingType=4;
        tail.sample(6,5000,0);tail.sample(9,5000,0);tail.expect("");
        tail.events.exit(9500,"5 V 尾充 · 厂商控流");
        tail.sample(10,5000,0);tail.expect("exit");
        var m=new Monitor();m.start();
        m.sample(6,5000,0);m.sample(7,9020,3100);m.expect("");
        m.sample(10,5010,0);m.sample(13,5020,500);m.sample(16,5000,600);
        var loss=m.events.drain();
        check(loss.size()==1&&loss.get(0).kind.equals("drop")&&loss.get(0).mv==5020&&
            loss.get(0).reason.equals("9020")&&loss.get(0).fromMa==6200&&loss.get(0).toMa==1000,"drop data");
        m.sample(25,9020,3000);m.sample(28,9020,3000);
        var back=m.events.drain();
        check(back.size()==1&&back.get(0).kind.equals("fast_back")&&back.get(0).reason.equals("15 24.0"),"recovery");
        m.sample(31,9000,-50);m.sample(34,9000,0);m.sample(37,9000,3100);m.expect("interruption,charge_back");
        for(int i=0;i<9;i++){
            m=new Monitor();m.start();
            switch(i){
                case 0:m.r.full=true;break;
                case 1:m.paused=true;break;
                case 2:m.r.enabled=false;break;
                case 3:m.t.floating=true;break;
                case 4:m.gap=true;break;
                case 5:m.r.wiredOffline=true;break;
                case 6:m.r.vmax=m.r.fv;break;
                case 7:m.r.chargePaused=true;break;
                case 8:m.events.reset(4000,UFCS,3000,5000,false);m.expect("reset");break;
            }
            m.sample(6,5000,0);m.sample(12,5000,0);m.sample(15,9000,3000);m.expect("");
        }
        m=new Monitor();m.start();
        m.votes.put("PPS_DISABLE","PPS_DISABLE: CHG_FULL_VOTER: en=1 v=1");
        m.r.chargingType=2;
        m.sample(6,5000,0);m.sample(9,5000,0);m.expect("protocol_full");
        m=new Monitor();m.start();
        m.votes.put("PPS_DISABLE","PPS_DISABLE: CP_OFFLINE_VOTER: en=0 v=1");
        m.sample(6,9000,3000);m.expect("");
        m.votes.put("PPS_DISABLE","PPS_DISABLE: BTB_TEMP_OVER_VOTER: en=1, v=1");
        m.votes.put("WIRED_ICL","WIRED_ICL: BTB_TEMP_OVER_VOTER: en=1 v=1000");
        m.r.chargingType=2;
        m.sample(9,5000,0);m.sample(12,5000,0);m.expect("fault");
        m.votes.put("WIRED_ICL","");m.sample(15,5000,0);
        m.votes.put("WIRED_ICL","WIRED_ICL: BTB_TEMP_OVER_VOTER: en=1 v=1000");
        m.sample(18,5000,0);m.expect("");
        m.votes.clear();m.sample(21,5000,500);
        m.votes.put("WIRED_ICL","WIRED_ICL: BTB_TEMP_OVER_VOTER: en=1 v=1000");m.sample(24,5000,0);m.expect("fault");
        for(boolean first:new boolean[]{true,false}){
            m=new Monitor();m.apply(0,4000,"");m.start();m.expect("start");
            m.votes.put("PPS_CURR","PPS_CURR: IBUS_OVER_VOTER: en=1 v=2000");
            if(first)m.apply(5,2000,"IBUS_OVER_VOTER");
            m.sample(6,9000,1800);m.expect(first?"limit":"fault");
            m.apply(7,2000,"IBUS_OVER_VOTER");m.sample(9,9000,1800);
            m.events.exit(10000,"厂商限流保护 · IBUS_OVER_VOTER");m.expect("");
            m=new Monitor();m.apply(0,4000,"");m.start();m.expect("start");
            if(first)m.events.exit(5000,"持续掉压 · 等待恢复");
            m.sample(6,5000,0);m.sample(9,5000,0);
            if(!first)m.events.exit(10000,"持续掉压 · 等待恢复");
            m.sample(12,9000,3000);m.expect(first?"exit,fast_back":"drop,fast_back");
        }
        m=new Monitor();m.apply(0,4000,"");m.start();m.expect("start");
        m.events.exit(5000,"厂商保护生效");
        m.votes.put("PPS_DISABLE","PPS_DISABLE: effective=NO_DATA_VOTER type=Set_any v=1");
        m.sample(6,9000,0);
        var handoff=m.events.drain();
        check(handoff.size()==1&&handoff.get(0).reason.endsWith("NO_DATA_VOTER"),"enrich existing handoff");
        m=new Monitor();m.apply(0,4000,"");m.start();m.expect("start");
        m.events.exit(5000,"厂商保护生效");
        m.votes.put("PPS_DISABLE","PPS_DISABLE: PPS_IBAT_ABNOR_VOTER: en=1 v=1");
        handoff=m.events.drain(m.votes::get);
        check(handoff.size()==1&&handoff.get(0).reason.endsWith("PPS_IBAT_ABNOR_VOTER"),"handoff before next sample");
        m.sample(6,9000,0);m.sample(9,9000,0);m.expect("");
        m=new Monitor();m.start();m.events.reset(4000,PPS,3000,4000,false);
        m.votes.put("PPS_DISABLE","PPS_DISABLE: CP_OFFLINE_VOTER: en=1 v=1");
        m.sample(6,5000,0);m.sample(9,5000,0);m.events.resumed(10000,PPS,9000);
        m.votes.clear();m.sample(12,9000,3000);m.expect("reset,resumed");
        m=new Monitor();m.r.cell1=4150;m.r.cell2=4050;m.start();
        m.sample(9,9000,3000);m.expect("");
        m.sample(12,9000,3000);m.sample(24,9000,3000);m.expect("imbalance");
        m.r.cell2=4110;m.sample(27,9000,3000);m.r.cell2=4000;
        m.sample(30,9000,3000);m.gap=true;m.sample(41,9000,3000);m.expect("");
        m.sample(51,9000,3000);m.expect("imbalance");
        m=new Monitor();m.apply(0,3000,"");m.start();m.apply(5,4000,"");
        for(int i=6;i<=30;i+=3)m.sample(i,9000,3000);
        m.expect("start,stall");
        m.sample(33,9000,3400);
        for(int i=36;i<=60;i+=3)m.sample(i,9000,2000);
        m.expect("");
        m.apply(61,3800,"");
        for(int i=63;i<=87;i+=3)m.sample(i,9000,2000);
        m.expect("");
        m=new Monitor();m.apply(0,4000,"");m.start();m.expect("start");
        m.events.exit(4000,"5 V 输入，厂商控流");m.expect("exit");
        m.sample(13,5000,500);m.sample(23,5000,500);m.sample(33,9000,3000);
        m.expect("fast_back");
        m=new Monitor();m.apply(0,4000,"");m.start();m.expect("start");
        m.events.exit(4000,"副电荷泵保护");
        m.votes.put("PPS_CURR","PPS_CURR: CP_FAULT_VOTER: en=1 v=0");
        m.sample(6,5000,0);m.sample(9,5000,0);m.expect("exit");
    }

    private static void controlEvents(){
        var log=new ChargeEvents();
        var source=new String[]{""};
        String status="UFCS_CURR: CABLE_MAX_VOTER: en=1 v=6000\nUFCS_CURR: ADAPTER_IMAX_VOTER: en=1 v=4800\n"+
            "UFCS_CURR: BCC_VOTER: en=1 v=2400\nUFCS_CURR: USBTEMP_VOTER: en=0 v=1000\n";
        check(AdvancedChargeDevice.safety(status,8000,source)==4800&&"ADAPTER_IMAX_VOTER".equals(source[0]),"winning OEM vote");
        log.applied(0,UFCS,true,8000,false,false,3900,380,360,"",0);
        for(int i=1;i<=8;i++)log.applied(i*1000,UFCS,true,8000,false,false,3900+i,380,360,"",0);
        log.applied(9000,UFCS,true,7800,true,false,4010,440,390,"",0);
        log.applied(10000,UFCS,true,7700,false,false,4030,440,390,"",0);
        for(int i=11;i<=15;i++)log.applied(i*1000,UFCS,true,4800,false,false,4030,440,390,source[0],4800);
        log.applied(16000,UFCS,true,3000,false,true,4500,440,390,"",0);
        log.applied(17000,UFCS,true,2900,false,true,4501,440,390,"",0);
        var entries=log.drain();
        check(entries.size()==4&&log.drain().isEmpty(),"only transitions, drain once");
        check(entries.get(0).kind.equals("start")&&entries.get(0).toMa==8000,"first applied control");
        var cut=entries.get(1);
        check(cut.kind.equals("thermal")&&cut.fromMa==8000&&cut.toMa==7800&&cut.battery==440&&cut.skin==390,"applied temperature cut");
        check(entries.get(2).kind.equals("limit")&&entries.get(2).reason.equals(source[0]),"OEM source retained");
        check(entries.get(3).kind.equals("cv")&&entries.get(3).fromMa==4800&&entries.get(3).toMa==3000,"single CV entry");
        check(AdvancedChargeDevice.safety(status,4000,source)==4000&&source[0].isEmpty(),"clear obsolete voter");
        log.reset(20000,UFCS,6500,8000,false);
        log.resumed(24700,UFCS,9000);
        log.recovered(28000,UFCS,8000,7680);
        log.exit(29000,"厂商温区限制");
        log.exit(30000,"等待充电协议");
        entries=log.drain();
        check(entries.size()==4&&entries.get(0).kind.equals("reset")&&entries.get(1).mv==9000&&
              entries.get(2).fromMa==8000&&entries.get(2).toMa==7680&&entries.get(3).reason.equals("厂商温区限制"),
              "separate restart and recovery outcomes, no repeat exits");
        var connection=new Connection(new ChargingCurrentControl(),log);
        connection.observeRail(31000,UFCS,9860,4180,5000,2,5000);
        connection.observeRail(32000,UFCS,9900,4180,5000,2,5000);
        connection.observeRail(33000,UFCS,11000,4180,5000,2,5000);
        connection.observeReleased(33500,4900,3950,0,2);
        entries=log.drain();
        check(entries.size()==2&&entries.get(0).kind.equals("bus")&&entries.get(0).mv==9860,"one continuous bus protection");
        check(entries.get(1).kind.equals("trip")&&entries.get(1).fromMa==5000&&entries.get(1).toMa==4250,"trip across release");
        log.applied(34000,PPS,false,3200,false,false,4100,410,ChargeEvents.UNKNOWN,"",0);
        log.applied(36000,PPS,false,3000,true,false,4110,420,ChargeEvents.UNKNOWN,"",0);
        entries=log.drain();
        check(entries.size()==2&&entries.get(0).reason.contains("PPS")&&entries.get(1).skin==ChargeEvents.UNKNOWN,"switch and missing sensor");
    }

    public static void main(String[] args)throws Exception{
        lowCurrentFallback();powerSanity();chargingSoc();
        matrix();tfg();termination();voltage();voltageRestart();negotiation();thermalTransitions();settings();device();
        busProtection();ppsFloor();voltageJitter();continuousCv();thermalCooldown();controlEvents();floatEvents();protocolFullEvents();anomalyEvents();
        System.out.println("Advanced charging: "+count+" assertions passed");
    }
}
