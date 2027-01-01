// SPDX-License-Identifier: GPL-2.0-only
// Adapted from op13-cvchg 2.5.0 and 2.6.0-beta.1 control/{pid,engine,proto}.rs.
// Copyright (C) 2025-2026 aapplle. Adapted by AstriaFR for ACol on 2026-12-31.
package cn.astriafr.acobattery.daemon;

import static java.lang.Math.*;
import static cn.astriafr.acobattery.daemon.AdvancedChargePolicy.*;

/** One per protocol and cable connection. Retain trip history and settling deadlines across handoff. */
final class AdvancedBusGuard {
    private static final int WARN=9780,CUT=9850,RECOVER=9660;
    private static final int OPEN=Integer.MAX_VALUE;
    private long goodAt=-1,spikeAt=-1,lastCut=-1,lastTrip=-1;
    private int goodCell,goodBus,spikeBase,tripBase,stable;
    private double spike,input;
    private boolean locked,near,warning;
    private int tripCap=OPEN,cpCap=OPEN;
    private long calmUntil;
    boolean cut,tripped;

    void begin(){
        goodAt=spikeAt=lastCut=-1;stable=0;
        near=warning=cut=tripped=false;
        cpCap=OPEN;input=Double.NaN;
        clearFloor();
    }

    private static boolean rail(double mv){return mv>=6500&&mv<10400;}
    boolean armed(){return spikeAt>=0;}
    boolean inWindow(long now){return armed()&&now>=spikeAt&&now-spikeAt<=4500;}
    boolean holdRaise(){return warning||armed()||tripped;}
    boolean fast(){return near||armed()||floorAt>=0;}
    boolean calming(long now){return now<calmUntil;}
    void settle(long now,long duration){
        calmUntil=max(calmUntil,now+duration);
        stable=0;
        clearFloor();
    }
    boolean recoveringBlocked(){return armed()||tripped||rail(input)&&input>=RECOVER;}
    int ceiling(){return min(cpCap,tripCap);}
    int tripLimit(){return tripCap;}
    int tripBase(){return tripBase;}

    // Observe before low-voltage and discharging frames release the active controller.
    void observe(long now,int type,double mv,int cell,int bus,int applied){
        input=mv;cut=tripped=false;
        boolean loaded=rail(mv)&&bus>=500;
        near=loaded&&mv>=9600;
        warning=loaded&&mv>=WARN;
        if(!loaded||mv>=RECOVER)stable=0;
        if(!Double.isFinite(mv)||mv<0||mv>12500){goodAt=spikeAt=-1;clearFloor();return;}
        if(armed()){
            boolean low=bus<=max(300,goodBus/4);
            if(!inWindow(now))spikeAt=-1;
            else if(mv<5500||low&&(mv<spike-500||cell<=goodCell-150)){
                int base=applied>0?min(spikeBase,applied):spikeBase;
                tripBase=base;
                tripCap=min(tripCap,min(base,max(910,base*85/100)));
                locked|=lastTrip>=0&&now>=lastTrip&&now-lastTrip<=120000;
                lastTrip=now;spikeAt=goodAt=-1;stable=0;
                tripped=true;settle(now,4500);return;
            }else if(loaded&&!low&&mv<10300&&cell>=goodCell-100)spikeAt=-1;
        }
        if(!armed()&&goodAt>=0&&now>=goodAt&&now-goodAt<=3000&&goodBus>=1500&&
           mv>=10450&&mv<=12500){
            spikeAt=now;spike=mv;
            spikeBase=applied>0?min(goodBus,applied):goodBus;
        }
        if(!armed()&&loaded){
            goodAt=now;goodCell=cell;goodBus=bus;
        }
        if(warning&&mv>=CUT&&(lastCut<0||now-lastCut>=1000)){
            int base=applied>0?min(bus,applied):bus;
            int step=type==UFCS?50:100;
            int reduced=max(910,min(base-step,base*96/100));
            cpCap=min(cpCap,min(base,reduced));
            lastCut=now;cut=true;stable=0;
            settle(now,4500);
        }
        if(holdRaise()||!nearFloor(cell)||lastFloor>=0&&anchor-mv>=30)clearFloor();
    }

    void recover(boolean eligible){
        if(ceiling()==OPEN||!eligible||!rail(input)||recoveringBlocked()){
            stable=0;return;
        }
        if(++stable<3)return;
        stable=0;
        if(cpCap!=OPEN)cpCap=cpCap>=15000?OPEN:cpCap+100;
        if(!locked&&tripCap!=OPEN)tripCap=tripCap>=15000?OPEN:tripCap+100;
    }

    private long floorAt=-1,lastFloor=-1;
    private double anchor;
    void clearFloor(){floorAt=lastFloor=-1;}
    // Covers the two PPS minimum-VBUS branches (2 * Vcell and 2 * Vcell + 100 mV).
    private boolean nearFloor(int cell){return rail(input)&&input<=2*cell+160;}
    int stallFloor(int cell,int bus,int cells){
        return bus>300&&nearFloor(cell)?max(300,bus-(cells==1?100:200)):0;
    }

    private boolean trackFloor(long now,int cell,int bus,int cells,int target,boolean eligible){
        int scale=cells==1?2:1;
        if(!eligible||holdRaise()||calming(now)||!nearFloor(cell)||bus-target<=200/scale){
            clearFloor();return false;
        }
        if(lastFloor<0||now<lastFloor||now-lastFloor>1500||anchor-input>=30){
            floorAt=now;anchor=input;
        }
        lastFloor=now;anchor=max(anchor,input);
        return floorAt>=0&&now-floorAt>=1500;
    }

    // One bounded alignment per continuous stall. Never command VBUS directly.
    int floorTarget(long now,int cell,int bus,int cells,int target,boolean eligible){
        if(!trackFloor(now,cell,bus,cells,target,eligible))return target;
        floorAt=-1;
        return max(target,bus-(cells==1?50:100));
    }
}
