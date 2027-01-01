// SPDX-License-Identifier: GPL-2.0-only
// Power plausibility rules adapted from op13-cvchg 2.6.0-beta.1 power.rs and control/engine.rs.
// Copyright (C) 2025-2026 aapplle. ACol Java adaptation by AstriaFR.
package cn.astriafr.acobattery.daemon;

import static cn.astriafr.acobattery.daemon.AdvancedChargePolicy.*;

/** One high-voltage session. A stale power sample never authorizes a current increase. */
final class AdvancedPower {
    enum State { READY, WAIT, HOLD, RELEASE }
    private int protocol;
    private boolean knownPair,valid;
    private long invalidSince=-1,last=-1;
    private int limit=AdvancedPps55.STOCK;

    void reset(){
        protocol=0;knownPair=false;invalidate();
    }

    // Renegotiation may temporarily zero both nodes. Remember support but discard the old cap.
    void invalidate(){
        valid=false;invalidSince=last=-1;limit=AdvancedPps55.STOCK;
    }

    static boolean placeholder(int type,double mv,int bus,boolean active,int adapter,int cpa,int imax,boolean unlocked){
        if(type!=PPS&&type!=UFCS&&type!=AP||!high(type,mv)||adapter<=0||cpa<=0)return false;
        int reported=Math.min(adapter,type==PPS&&unlocked?55000:cpa);
        if(reported<=10000)return true;
        if(bus<=0)return false;
        long measured=(long)(mv*bus/1000);
        boolean checkCurrent=type==UFCS&&imax>0&&bus>=1500;
        if(active)return reported<=15000&&measured>=25000||checkCurrent&&imax<=1000;
        return measured>=15000&&reported*100L<measured*75||checkCurrent&&imax*100L<bus*70L;
    }

    State read(long now,int type,double mv,int bus,boolean active,String votes,boolean unlocked){
        int imax=type==UFCS?AdvancedPps55.vote(votes,"UFCS_CURR","ADAPTER_IMAX_VOTER"):0;
        return sample(now,type,mv,bus,active,AdvancedPps55.power("adapter_power"),
            AdvancedPps55.power("cpa_power"),imax,unlocked);
    }

    State sample(long now,int type,double mv,int bus,boolean active,int adapter,int cpa,int imax,boolean unlocked){
        if(protocol!=type)reset();
        if(now<last||last>=0&&now-last>3500)invalidate();
        if(!high(type,mv)){invalidate();return State.WAIT;}
        protocol=type;last=now;
        boolean pair=adapter>0&&cpa>0;
        // Some devices never expose the pair. Use the existing device/vote limits on those devices.
        knownPair|=pair;
        if(!knownPair)return State.READY;
        if(pair&&!placeholder(type,mv,bus,active,adapter,cpa,imax,unlocked)){
            limit=AdvancedPps55.adapterLimit(adapter,cpa);
            valid=true;invalidSince=-1;
            return State.READY;
        }
        if(invalidSince<0)invalidSince=now;
        if(now-invalidSince>=3500||active&&!valid){
            valid=false;limit=AdvancedPps55.STOCK;
            return State.RELEASE;
        }
        return active&&valid?State.HOLD:State.WAIT;
    }

    int ppsLimit(){return limit;}
}
