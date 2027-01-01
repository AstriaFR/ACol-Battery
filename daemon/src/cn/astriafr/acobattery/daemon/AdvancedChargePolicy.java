// SPDX-License-Identifier: GPL-2.0-only
package cn.astriafr.acobattery.daemon;

import java.util.ArrayDeque;
import static java.lang.Math.*;

/**
 * Voltage and TFG rules adapted from op13-cvchg 2.5.0 and 2.6.0-beta.1, src/rust/control/.
 * Copyright (C) 2025-2026 aapplle
 * Adapted by AstriaFR for ACol on 2026-12-31 as a deterministic Java policy without I/O.
 */
final class AdvancedChargePolicy {
    static final int PPS=8, AP=14, UFCS=15;
    static final int CURRENT=1,FULL=2,WARM=4,EXTRA=8,TFG=16;
    static final int BASIC=0,PARTIAL=1,COMPLETE=2;

    static int grade(int type,int phy,int mask){
        if(type!=PPS&&type!=UFCS&&type!=AP||type==AP&&phy!=2&&phy!=3||(mask&3)!=3)return BASIC;
        return (mask&WARM)!=0&&(type==PPS||(mask&EXTRA)!=0)?COMPLETE:PARTIAL;
    }

    static String protocol(int type){return type==PPS?"PPS":type==UFCS?"UFCS":type==AP?"AP SVOOC":"普通充电";}
    static String missing(int type,int mask){
        String result="";
        if((mask&CURRENT)==0)result=type==AP?"直控":"Ladder";
        if((mask&FULL)==0)result+=(result.isEmpty()?"":"、")+"Full";
        if(!result.isEmpty())return result;
        if((mask&WARM)==0)result="Warm";
        if(type!=PPS&&(mask&EXTRA)==0)result+=(result.isEmpty()?"":"、")+(type==AP?"首帧":"PDO");
        return result;
    }

    static int clamp(int x,int min,int max){return min(max,max(min,x));}
    static boolean high(int type,double mv){return mv>(type==PPS?5500:6500);}
    static boolean lowBus(int type,double mv){return mv>=3500&&mv<(type==PPS?5500:6000);}
    static int quantize(int type,int ma){
        if(ma<=0)return 0;
        if(type==AP)return ma<300?0:min(12700,ma)/100*100;
        return type==UFCS?ma/50*50:ma;
    }
    static double busCurrent(double raw,int cells,boolean high){
        return cells==1&&high?raw/2:cells==1||cells==2?raw:Double.NaN;
    }

    static final class Limits {
        final int target,warn,stop,maximum,hardRed,failsafe,ladder,stock;
        final boolean pr;
        Limits(int type,int factory,int stock,boolean pr,int reduction,int backoff){
            int base=clamp(factory,4350,4560);
            int sp=max(4300,base-reduction);
            int goal=type==PPS?max(4300,sp-10):sp;
            target=max(4300,goal-backoff);
            int delta=goal-target;
            warn=max(4200,min(sp-60,goal-55)-delta);
            stop=max(warn+1,min(sp-30,goal-20)-delta);
            maximum=target+5;
            hardRed=target+10;
            failsafe=min(4600,sp+(sp<=4540?20:15));
            ladder=clamp(min(goal+15,failsafe-5),4400,4590);
            this.stock=stock;
            this.pr=pr;
        }
        int ladderMode(int type,int temp){
            if(type==AP)return 0;
            if(type==UFCS&&pr&&temp>=200)return 2;
            return target>stock?1:0;
        }
    }

    static final class Tfg {
        private final ArrayDeque<long[]> history=new ArrayDeque<>();
        private long seq,last=-1,step;
        int temp,prediction,limit;
        boolean watching;
        Tfg(long baseline){seq=baseline;}
        private void invalidate(){last=-1;watching=false;history.clear();temp=prediction=limit=0;}
        int update(long now,long[] sample,int cap){
            if(sample==null||sample.length!=3||sample[0]!=1||sample[1]<-400||sample[1]>1500||
                sample[2]<=0||cap<=0){invalidate();return cap;}
            if(last>=0&&(now<last||now-last>15000))invalidate();
            if(sample[2]!=seq){
                seq=sample[2];last=now;temp=(int)sample[1];
                history.addLast(new long[]{now,temp});
            }
            if(last<0)return cap;
            while(history.size()>1&&history.peekFirst()[0]<now-10000)history.removeFirst();
            long span=now-history.peekFirst()[0];
            int slope=span<2000?0:clamp((int)((temp-history.peekFirst()[1])*10000/span),-80,160);
            prediction=temp+clamp(slope*3/10,0,30);
            if(!watching){
                if(temp<720&&prediction<740)return cap;
                watching=true;limit=cap;step=now;
            }
            int dt=clamp((int)(now-step),0,5000);
            step=now;
            if(temp>=785)return limit=min(cap,910);
            int rate=temp>=775?-600:temp>=750||prediction>=750?
                -min(450,60+max(0,prediction-750)*12+max(0,slope)*4):
                temp>=740?(slope>0?-60:0):slope<=0?80:0;
            limit=clamp(min(limit,cap)+rate*dt/1000,min(cap,910),cap);
            if(temp<=700&&slope<=0&&limit>=cap)watching=false;
            return watching?limit:cap;
        }
    }

    // A frame advances only when voltage or raw battery current changes.
    static final class Feedback {
        long engaged=-1,changed=-1,anchor=-1,hit=-1,seq;
        int cell,current,dv,di,dt,anchorMv,anchorMa,resistance,lowHits;
        boolean slow,highR,fresh,seenFresh;
        private void sample(int r){
            if(r<15||r>350)return;
            resistance=resistance==0?r:(resistance*3+clamp(r,resistance-35,resistance+35))/4;
            if(highR&&r<=80&&resistance<=80){
                if(++lowHits>=3){highR=false;hit=-1;lowHits=0;}
            }else lowHits=0;
        }
        void update(long now,int mv,int ma){
            fresh=changed>=0&&(cell!=mv||current!=ma);
            seenFresh|=fresh;
            dv=fresh?mv-cell:0;
            di=fresh?ma-current:0;
            if(changed<0)engaged=now;
            else if(!fresh)return;
            seq++;
            dt=changed<0?1000:(int)max(100,min(60000,now-changed));
            if(now-engaged>=6000){
                if(dt>=3500)slow=true;
                else if(dt<=2200)slow=false;
            }
            boolean impulse=fresh&&ma>=200&&current>=200&&mv>=4200&&dt<=2500&&
                abs(di)>=500&&Integer.signum(di)==Integer.signum(dv);
            if(impulse){
                int r=abs(dv)*1000/abs(di);
                sample(r);
                if(r>=100){
                    if(hit>=0&&now-hit<=15000){highR=true;lowHits=0;}
                    hit=now;
                }else if(r<80)hit=-1;
            }
            if(ma<300)anchor=-1;
            else if(anchor<0||di<0||ma<anchorMa||now-anchor>15000){
                anchor=now;anchorMa=ma;anchorMv=mv;
            }else if(ma-anchorMa>=1500&&now-anchor>=2000&&mv>=4250&&mv>anchorMv){
                int r=(mv-anchorMv)*1000/(ma-anchorMa);
                if(!impulse)sample(r); // A single observation cannot count twice toward recovery.
                if(r>=90){highR=true;lowHits=0;}
                anchor=now;anchorMa=ma;anchorMv=mv;
            }
            changed=now;cell=mv;current=ma;
        }
        int effective(boolean cool){return max(resistance,cool||highR?100:45);}
        int busResistance(int cells,boolean cool){return effective(cool)*(cells==1?2:1);}
        int predicted(){return cell+clamp(dv*7/10,0,80);}
    }

    /** Only escalation can skip both the frame and elapsed-time guard. */
    static final class SampleGate {
        private long seq=-1,at=-1;
        boolean accept(long frame,long now,int interval,boolean escalate){
            if(!escalate&&at>=0&&now-at<(frame==seq?3500:interval))return false;
            seq=frame;at=now;
            return true;
        }
    }

    static final class Termination {
        int hits;
        long tail=-1,last=-1;
        void clear(){hits=0;tail=last=-1;}
        boolean step(long frame,boolean cv,double soc,int mv,int target,double bus){
            if(!Double.isFinite(bus)||bus<0||!Core.validPercentage(soc)||!Core.cellVoltage(mv)){
                clear();return false;
            }
            boolean full=soc>=100&&bus<=1100;
            boolean trickle=cv&&soc>=98&&mv>=target-15&&bus<=350;
            if(!full)hits=0;
            if(!trickle)tail=-1;
            if(last>=0&&frame-last<500)return false;
            if(last>=0&&frame-last>3000)clear();
            last=frame;
            if(full)hits++;
            if(trickle&&tail<0)tail=frame;
            return hits>=3||tail>=0&&frame-tail>=30000;
        }
    }

    // Protection and re-entry budgets live for one physical connection, including protocol changes.
    static final class Connection {
        final ChargingCurrentControl thermal;
        final ChargeEvents events;
        private final AdvancedBusGuard[] guards=new AdvancedBusGuard[16];
        AdvancedBusGuard guard(int type){
            if(guards[type]==null)guards[type]=new AdvancedBusGuard();
            return guards[type];
        }
        // Keep just the detector across a transient loss of the reported protocol.
        private int spikeType;
        boolean watchingSpike(long now){
            if(spikeType!=0&&!guard(spikeType).inWindow(now))spikeType=0;
            return spikeType!=0;
        }
        void observeRail(long now,int type,double input,int cell,double raw,int cells,int applied){
            AdvancedBusGuard rail=guard(type);
            double bus=busCurrent(raw,cells,true);
            if(!Double.isFinite(bus)&&!(rail.armed()&&input<5500))return;
            rail.observe(now,type,input,cell,(int)bus,applied);
            spikeType=rail.armed()?type:0;
            if(events!=null)events.rail(now,type,input,rail);
        }
        void observeReleased(long now,double input,int cell,double raw,int cells){
            if(watchingSpike(now))observeRail(now,spikeType,input,cell,raw,cells,0);
        }
        Connection(){this(new ChargingCurrentControl());}
        Connection(ChargingCurrentControl thermal){this(thermal,null);}
        Connection(ChargingCurrentControl thermal,ChargeEvents events){this.thermal=thermal;this.events=events;}
        boolean done,tail,cold,hot,paused,locked,retried,heatedDuringPause;
        int pauseWarn,pauseStop;
        int trips,drops,resets,dropTemp,cap=Integer.MAX_VALUE;
        long calm=-1,rest=-1,pauseLast=-1,dropAt;
        double dropSoc;
        int backoff(){return trips==0?0:20;}
        int apInitCap(int allowed,int hot,int target){
            int ceiling=min(allowed,min(cap,guard(AP).ceiling()));
            return quantize(AP,thermal.handshakeCeiling(ceiling,hot,target));
        }
        String completion(){return tail?"5 V 尾充":"已完成充电";}
        boolean completed(double soc){
            if(done&&soc<95)tail=done=false;
            return done;
        }
        String hold(long now,int temp,double soc,int maxTemp){
            if(completed(soc))return completion();
            if(locked)return "保护交回";
            if(drops>0){
                if(dropTemp-temp>=30||soc-dropSoc>=10)drops=0;
                else if(now-dropAt>=300000){drops--;dropAt=now;}
            }
            if(drops>=3)return "连续掉压";
            cold=temp<(cold?170:150);
            hot=temp>=(hot?maxTemp-20:maxTemp);
            return cold?"低温保护":hot?"高温保护":"";
        }
        void trip(int current){
            trips++;paused=true;heatedDuringPause=false;calm=rest=pauseLast=-1;
            cap=min(cap,max(910,current*80/100));
        }

        // Only a voltage trip owns this record. Elapsed time with no samples cannot count as cooling.
        String voltageState(String boot,String owner){
            if(trips==0)return "";
            return boot+":"+owner+":"+trips+":"+cap+":"+pauseWarn+":"+pauseStop+":"+
                (paused?1:0)+":"+(paused&&heatedDuringPause?1:0)+":"+(locked?1:0);
        }
        void restoreVoltage(String saved,String boot,String owner){
            String[] v=saved.split(":",-1);
            if(v.length!=9||!Core.sameBoot(v[0],boot)||!owner.equals(v[1])||owner.isEmpty())return;
            try{
                int count=Integer.parseInt(v[2]),limit=Integer.parseInt(v[3]);
                int warn=Integer.parseInt(v[4]),stop=Integer.parseInt(v[5]);
                if(count<1||count>2||limit<910||limit>24000||warn<4200||stop<=warn||stop>4560||
                    !v[6].matches("[01]")||!v[7].matches("[01]")||!v[8].matches("[01]"))return;
                trips=count;cap=limit;pauseWarn=warn;pauseStop=stop;
                paused="1".equals(v[6]);heatedDuringPause=paused&&"1".equals(v[7]);
                locked="1".equals(v[8])||!paused&&trips>=2;
                calm=rest=pauseLast=-1;
            }catch(NumberFormatException invalid){/* Ignore an incomplete record. */}
        }
        boolean recover(long now,Integer mv,double current,Limits l){
            pauseWarn=l.warn;pauseStop=l.stop;
            return recover(now,mv,current);
        }
        boolean recover(long now,Integer mv,double current){
            if(mv==null||!Core.cellVoltage(mv)||!Double.isFinite(current)||pauseWarn<=0||pauseStop<=pauseWarn){
                calm=rest=pauseLast=-1;return false;
            }
            if(pauseLast<0||now<pauseLast||now-pauseLast>3000)calm=rest=-1;
            pauseLast=now;
            boolean quiet=current<=50;
            if(!quiet||mv>max(4200,pauseWarn-60))calm=-1;else if(calm<0)calm=now;
            if(!quiet||mv>max(4200,pauseStop-30))rest=-1;else if(rest<0)rest=now;
            boolean handoff=rest>=0&&now-rest>=30000;
            if(mv>=4200&&!handoff&&(calm<0||now-calm<5000))return false;
            paused=false;locked|=handoff||trips>=2;
            return true;
        }
    }

    final int type;
    final Limits limits;
    final Connection connection;
    final Termination term=new Termination();
    final Tfg tfg;
    final AdvancedBusGuard rail;
    private boolean thermalDrop;
    private long decisionTime;
    final Feedback feedback=new Feedback();
    private static final int OPEN=Integer.MAX_VALUE;
    private static final int EXTRA_LEAD_MA=100;
    private static final int PPS_CV_CUT_MS=1500,PPS_CV_EXIT_MS=30000;
    private static final int PPS_FALL_HOLD_MS=4000,NORMAL_CUT_MA_PER_SEC=200;
    private final SampleGate cutGate=new SampleGate();
    private long last=-1,low=-1,lowLast=-1,lastRaise=-1,lastChange=-1;
    private long cvLowSince=-1,fallSince=-1;
    private int cutRemainderMs,normalCut,entryLimit=OPEN;
    private int tripCurrent,hits,level,softCap=OPEN,negativeIntegral,unlock;
    private boolean gentle,settling,waiting,relief,falling;
    private int restartTarget=-1;
    boolean cv,slowRamp;
    int applied,request;
    private int recoveryCeiling=OPEN;
    String source="";
    AdvancedChargePolicy(int type,Limits limits,Connection connection,long baseline){
        this.type=type;this.limits=limits;this.connection=connection;tfg=new Tfg(baseline);
        rail=connection.guard(type);rail.begin();
    }

    void afterTimerReset(int previousTarget){restartTarget=previousTarget;}

    void observeBus(long now,double input,int cell,double raw,int cells){
        connection.observeRail(now,type,input,cell,raw,cells,applied);
        if(rail.tripped||rail.cut)negativeIntegral=0;
    }

    boolean allowsTimerReset(long now){
        return connection.thermal.allowsTimerReset(now)&&!rail.holdRaise()&&!rail.calming(now)&&
            softCap==OPEN&&(rail.ceiling()==OPEN||quantize(type,rail.ceiling())>applied);
    }

    // The guard belongs to this cable and protocol, including short handshake interruptions.
    void lowInput(long now,int mv){
        if(mv<limits.warn)rail.settle(now,4000);
    }

    void pauseStartup(){
        low=lowLast=-1;
        if(!rail.armed())rail.begin();
        if(applied>0)restartTarget=restartTarget>0?min(restartTarget,applied):applied;
        last=lastRaise=lastChange=feedback.changed=feedback.anchor=-1;
        cvLowSince=fallSince=-1;unlock=cutRemainderMs=normalCut=0;entryLimit=OPEN;
        feedback.seenFresh=false;
        applied=request=negativeIntegral=0;
    }

    static int coarseStep(int type,int mv,int target,int warn,double soc,boolean slow,boolean cool,boolean highR){
        if(mv>=warn)return 0;
        if(type==PPS)return mv<target-220&&soc<75&&!slow&&!cool&&!highR?500:100;
        int step=mv<target-120?500:250;
        if(cool||highR)step=min(step,150);
        if(soc>=85)step=min(step,100);
        return step;
    }

    boolean drop(long now,double vbus,int temp,double soc){
        // applied is set only after a successful high-voltage control write, never by AP pre-arm.
        if(applied<=0||!lowBus(type,vbus)||!Core.validPercentage(soc)){low=lowLast=-1;return false;}
        if(low<0||now<lowLast||now-lowLast>3000)low=now;
        lowLast=now;
        if(now-low<3500)return false;
        low=lowLast=-1;
        if(soc>=95)connection.done=connection.tail=true;
        else{
            connection.drops++;connection.dropAt=now;connection.dropTemp=temp;connection.dropSoc=soc;
        }
        return true;
    }

    private void stage(long now,int mv,double soc){
        if(cv){
            if(soc>=85||mv>=limits.target-30){
                unlock=0;cvLowSince=-1;
                return;
            }
            // A fast PPS poll must not turn a transient voltage dip into a second CV entry.
            if(type==PPS&&(last<0||now<last||now-last>3000)){
                unlock=0;cvLowSince=-1;
            }
            if(!feedback.fresh)return;
            if(cvLowSince<0)cvLowSince=now;
            if(++unlock>=10&&(type!=PPS||now-cvLowSince>=PPS_CV_EXIT_MS)){
                cv=gentle=false;unlock=0;cvLowSince=-1;
            }
        }else{
            if(soc<85)gentle=false;
            else if(last<0&&mv<limits.stop)gentle=true;
            cv=mv>=limits.target||soc>=85&&(!gentle||mv>=limits.stop);
        }
    }

    // All tracking margins are in equivalent bus mA. Startup, electrical limits and
    // the PPS driver's cell-current deadband are independent of this allowance.
    int lead(int mv,double soc,int cells,boolean cool){
        if(type!=PPS)return (cells==1?350:600)+EXTRA_LEAD_MA;
        if(mv>=limits.stop||feedback.slow&&mv>=limits.warn)return 100+EXTRA_LEAD_MA;
        if(mv>=limits.warn)return 250+EXTRA_LEAD_MA;
        if(feedback.slow)return 300+EXTRA_LEAD_MA;
        return (mv>=limits.target-220||soc>=75||cool||feedback.highR?500:800)+EXTRA_LEAD_MA;
    }

    private int envelope(int mv,int bus,int margin,boolean screenOn){
        if(type!=PPS||bus<300)return OPEN;
        if(mv>=limits.warn)return max(500,bus+margin);
        int dv=feedback.dv;
        boolean surge=feedback.fresh&&dv>=12&&mv+dv>=limits.warn;
        boolean trim=screenOn?mv>=limits.warn-60&&surge&&dv>=25:
            mv>=limits.warn-30||dv>=20||surge;
        if(!trim)return OPEN;
        int bound=max(500,bus+min(margin,500+EXTRA_LEAD_MA));
        return applied>bound+100||last<0?bound:OPEN;
    }

    // A falling cell voltage and bus current can be the delayed response to the last cut.
    // Hold the last write once. The shared rate limit also covers drops that skipped this window.
    private int trackPps(long now,int mv,int bus,int cells,int envelope){
        falling=false;
        boolean rebound=feedback.dv>=5&&mv+feedback.dv>=limits.stop;
        if(type!=PPS||!cv||applied<2000||bus<300||mv>limits.target-5||rail.holdRaise()||
            rebound||last<0||now<last||now-last>2500){
            fallSince=-1;
            return envelope;
        }
        if(fallSince<0&&envelope<applied&&feedback.fresh&&feedback.dt<=2500){
            int dt=max(500,feedback.dt);
            if(feedback.dv*1000<=-6*dt&&busCurrent(feedback.di,cells,true)*1000<=-200*dt)
                fallSince=now;
        }
        if(fallSince<0)return envelope;
        if(now-fallSince<PPS_FALL_HOLD_MS){
            falling=true;
            return applied;
        }
        if(mv>=limits.stop||envelope>=applied)fallSince=-1;
        return envelope;
    }

    // Keep fractional time for the 50/100 mA protocol steps across short or jittery polls.
    // No whole step can be banked, even if an update arrives late.
    private int cutAllowance(long now){
        if(last<0||applied<=0||now<last){
            cutRemainderMs=0;
            return 0;
        }
        int unit=type==AP?100:type==UFCS?50:1;
        int period=1000*unit/NORMAL_CUT_MA_PER_SEC;
        int elapsed=(int)min(1000,now-last)+cutRemainderMs;
        cutRemainderMs=elapsed%period;
        return min(NORMAL_CUT_MA_PER_SEC,elapsed/period*unit);
    }

    private int initial(int mv,double soc,int bus){
        if(cv||mv>=limits.stop)return max(300,bus);
        int floor=gentle?1200:type!=PPS?2000:mv>=limits.target-250||soc>=75?clamp(bus+500,1200,2000):1500;
        if(restartTarget>0)return min(restartTarget,max(2000,bus+500));
        return max(bus,floor);
    }

    private int fineStep(){return type==AP?100:type==UFCS?50:25;}

    // Compute an upper bound from the smaller of measured load and last successful write.
    // A held gauge value may not ratchet it down again on every control tick.
    private int protect(long now,int mv,int bus,int cells,int base,int r,int severity){
        boolean instant=mv>=min(4610,limits.failsafe+25);
        boolean due=cutGate.accept(feedback.seq,now,severity==3?500:450,instant||severity>level);
        level=severity;
        if(!due)return base;
        int load=bus>0?min(base,bus):base;
        int next;
        if(severity==3){
            if(hits++==0)tripCurrent=bus>0?bus:base;
            if(instant||hits>=3)connection.trip(tripCurrent);
            next=hits==1?load-max(load*35/100,45000/r):min(910,load/2);
        }else{
            boolean hard=severity==2;
            int excess=mv-limits.maximum;
            int lower=hard?8:clamp(2+excess/3,2,8);
            int fine=fineStep();
            int cut=clamp((mv-limits.target+(hard?20:10))*1000/r,
                max(fine,load*lower/100),max(fine,load*(hard?20:12)/100));
            next=load-cut;
            if(type==PPS){
                if(bus>550&&(hard||excess>=3))next=min(next,bus-250);
                if(!hard&&excess<=3)next=max(next,rail.stallFloor(mv,bus,cells));
                next=min(next,base-fine);
            }
        }
        next=min(base,max(300,next));
        softCap=min(softCap,next);
        negativeIntegral=0;
        rail.settle(now,4500);
        return next;
    }

    private void recover(long now,int room,int r,int cap,int bus){
        boolean ready=room>0&&bus>0&&!rail.calming(now)&&!rail.recoveringBlocked();
        // A duplicate gauge sample neither advances nor interrupts a healthy recovery.
        if(feedback.fresh||!ready||bus<500)rail.recover(ready&&bus>=500);
        if(!feedback.fresh||!ready||softCap==OPEN)return;
        int lift=feedback.predicted()<limits.warn?clamp(cap*6/100,150,450):clamp(room*1000/r,fineStep(),250);
        softCap=softCap+lift>=cap?OPEN:softCap+lift;
    }

    private int reduce(long now,int mv,int bus,int cells,int base,int r,boolean predictive){
        rail.clearFloor();
        rail.recover(false);
        int excess=mv-limits.target;
        if(excess<=0)excess+=feedback.dv;
        // A held +1 mV frame with little accumulated overvoltage is gauge jitter.
        // Skip it before marking the gate; fresh samples and all higher protection levels still cut.
        if(mv==limits.target+1&&!feedback.fresh&&negativeIntegral<20)return base;
        boolean paced=type==PPS&&cv;
        boolean due=(applied<=0||normalCut>0)&&cutGate.accept(feedback.seq,now,paced?PPS_CV_CUT_MS:200,false);
        // Keep integrating measured excess while waiting for the PPS response.
        if((due||paced)&&feedback.fresh&&mv>limits.target)
            negativeIntegral=min(120,negativeIntegral+max(1,(mv-limits.target)*min(3000,feedback.dt)/1000));
        if(!due)return base;
        int load=excess>=2&&bus>0?min(base,bus):base;
        int fine=fineStep();
        int cut=clamp((excess+negativeIntegral/8)*1000/r,fine,max(fine,load/20));
        int next=load-cut;
        if(type==PPS){
            if(predictive&&bus>=300)next=min(next,max(500,bus-(cells==1?125:250)));
            next=max(next,rail.stallFloor(mv,bus,cells));
        }
        return min(base,max(300,next));
    }

    private int regulate(long now,int mv,double soc,int bus,int cells,boolean cool,int margin,int envelope,int cap){
        int base=last<0?initial(mv,soc,bus):applied;
        int r=feedback.busResistance(cells,cool);
        int severity=mv>=limits.failsafe?3:mv>=limits.hardRed?2:mv>limits.maximum?1:0;
        if(severity<3)hits=0;
        if(severity>0)return protect(now,mv,bus,cells,base,r,severity);
        level=0;
        int dv=feedback.dv;
        boolean predictive=mv>=limits.stop&&dv>=8&&mv+dv>limits.target;
        if(mv>limits.target||predictive)return reduce(now,mv,bus,cells,base,r,predictive);
        if(feedback.fresh)negativeIntegral=negativeIntegral*3/4;

        int predicted=feedback.predicted();
        int deadband=clamp((type==AP?100:50)*r/1000+6,8,41);
        int room=limits.target-deadband-predicted;
        recover(now,room,r,cap,bus);

        boolean usable=!falling&&last>=0&&bus>0&&feedback.seenFresh&&now-feedback.changed<2500&&
            !rail.holdRaise()&&!rail.calming(now)&&envelope>=base;
        if(type==PPS){
            int aligned=rail.floorTarget(now,mv,bus,cells,base,
                usable&&mv<=limits.target-5&&!(dv>=8&&mv+dv>=limits.target));
            if(aligned>base){relief=true;return aligned;}
        }
        boolean surge=dv>=12&&mv+dv>=limits.target||mv>=limits.warn-60&&dv>=20&&mv+dv>=limits.warn;
        boolean tail=soc>=98&&bus<=350&&mv>=limits.target-15;
        boolean deep=predicted<limits.warn-80&&soc<75&&!cool&&!feedback.highR&&!feedback.slow&&softCap==OPEN;
        int coarse=deep?coarseStep(type,mv,limits.target,limits.warn,soc,false,false,false):0;
        slowRamp=type!=PPS&&coarse<300&&base<cap&&room>0&&!surge&&!tail;
        if(!usable||!feedback.fresh||room<=0||surge||tail||base>=cap||now-lastChange<800)return base;
        if(type==PPS&&!cv&&bus*100L<base*85L){waiting=true;return base;}

        boolean fine=predicted>=limits.stop||soc>=85;
        long dwell=fine?1500:1000;
        if(type==PPS&&!cv&&mv<limits.warn&&envelope==OPEN)dwell=2000;
        if(lastRaise>=0&&now-lastRaise<dwell){settling=true;return base;}

        int budget,step;
        if(deep){
            budget=clamp(room*55/100,15,75);
            step=coarse;
        }else if(fine){
            budget=clamp(room/4,4,12);
            step=100;
        }else{
            budget=clamp(room*30/100,6,20);
            step=type==PPS?100:feedback.highR||cool||feedback.slow||rail.fast()?150:250;
        }
        step=min(step,max(fineStep(),budget*1000/r));
        if(type==PPS||!deep||predicted>=limits.warn-120||soc>=65)step=min(step,bus+margin-base);
        return step>=fineStep()?base+step:base;
    }

    int step(long now,int mv,double soc,double raw,int cells,int batt,int skin,int target,
             int cap,int protection,long[] sample,boolean screenOn){
        return step(now,mv,soc,raw,cells,batt,skin,target,cap,cap,protection,sample,screenOn);
    }

    int step(long now,int mv,double soc,double raw,int cells,int batt,int skin,int target,
             int maximum,int cap,int protection,long[] sample,boolean screenOn){
        decisionTime=now;
        thermalDrop=settling=waiting=relief=slowRamp=false;
        double measured=busCurrent(raw,cells,true);
        if(!Double.isFinite(measured)||measured<0||!Core.validPercentage(soc)||!Core.cellVoltage(mv)||
            maximum<=0||cap<=0||protection<=0)return 0;
        int bus=(int)measured;
        feedback.update(now,mv,(int)raw);
        if(now-feedback.changed>=6000){
            if(mv>=limits.failsafe)connection.trip(tripCurrent);
            source="采样停滞";connection.locked=true;return 0;
        }
        if(!screenOn&&mv<limits.warn&&feedback.dv<=-60&&busCurrent(feedback.di,cells,true)<=-400)
            rail.settle(now,4000);

        boolean wasCv=cv;
        stage(now,mv,soc);
        if(mv>limits.maximum)term.clear();
        else if(term.step(feedback.changed,cv,soc,mv,limits.target,measured)){
            connection.done=true;return 0;
        }
        boolean cool=batt<=220;
        int margin=lead(mv,soc,cells,cool);
        int envelope=envelope(mv,bus,margin,screenOn);
        envelope=trackPps(now,mv,bus,cells,envelope);
        normalCut=cutAllowance(now);
        int voltage=regulate(now,mv,soc,bus,cells,cool,margin,envelope,cap);
        // A large entry correction can take several writes. Never chase a lower load
        // with this one-off target, or keep it after the voltage leaves the warning band.
        if(!wasCv&&cv&&last>=0){
            voltage=min(voltage,applied);
            entryLimit=max(300,bus);
        }
        if(entryLimit!=OPEN){
            entryLimit=max(entryLimit,bus);
            if(!cv||falling||mv<limits.warn||mv>limits.maximum||bus<=0||entryLimit>=applied)
                entryLimit=OPEN;
            else voltage=min(voltage,entryLimit);
        }
        // Pace ordinary voltage, CV entry and PPS tracking together. All external and
        // safety ceilings are applied below, even on a poll shorter than one current step.
        if(last>=0&&applied>0&&mv<=limits.maximum){
            int floor=applied-normalCut;
            voltage=max(voltage,floor);
            envelope=max(envelope,floor);
        }
        if(rail.holdRaise())voltage=min(voltage,applied>0?applied:bus);
        last=now;
        request=min(cap,voltage);

        // Every path, including fast frames, floor alignment and recovery, uses the same limits.
        int tfgCap=tfg.update(now,sample,cap);
        int operating=applied>0?applied:bus>0?bus:request;
        int thermalCap=connection.thermal.temperatureCeiling(now,batt,skin,target,raw,maximum,min(cap,operating));
        int nonThermal=min(rail.ceiling(),min(min(softCap,tfgCap),min(connection.cap,protection)));
        int ceiling=min(nonThermal,thermalCap);
        int uncooled=min(envelope,min(request,nonThermal));
        int limited=min(uncooled,thermalCap);
        thermalDrop=quantize(type,limited)<min(applied,quantize(type,uncooled));
        boolean raiseBlocked=rail.calming(now)||mv>=limits.warn||rail.holdRaise();
        recoveryCeiling=cv||mv>=limits.stop||rail.cut||rail.tripped?0:quantize(type,min(ceiling,raiseBlocked?request:cap));
        source=limited==protection&&limited<request?"厂商保护":
            limited==tfgCap&&limited<request?"TFG_PROTECT":
            limited==thermalCap&&limited<request?"温控限流":
            limited==envelope&&limited<request?"PPS 电压预控":
            limited==softCap||mv>limits.maximum?"电压保护":
            limited==rail.tripLimit()?"硬断降流":rail.holdRaise()||limited==rail.ceiling()?"母线电压保护":
            falling?"PPS 等待回落稳定":
            relief&&limited>applied?"PPS 尾段校正":waiting?"PPS 等待电流":
            rail.calming(now)?"等待电压稳定":settling&&type==PPS?"PPS 步进等待":
            cv?"恒压调节":gentle?"柔和升流":"电压调节";
        return connection.paused?0:quantize(type,limited);
    }

    int recoveryCeiling(int cap,int protection){
        // A newly lowered external limit also applies between control steps.
        return min(recoveryCeiling,quantize(type,min(cap,protection)));
    }

    boolean thermalReduction(int ma){return thermalDrop&&ma<applied;}
    void applied(int ma){applied(ma,decisionTime);}
    void applied(int ma,long now){
        if(ma!=applied){
            lastRaise=applied>0&&ma>applied?now:-1;
            lastChange=now;
        }
        connection.thermal.temperatureApplied(thermalReduction(ma),now);
        applied=ma;thermalDrop=false;
    }
}
