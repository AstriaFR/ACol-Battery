package cn.astriafr.acobattery.daemon;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import cn.astriafr.acobattery.daemon.ChargingCurrentControl.Adjustment;
import static cn.astriafr.acobattery.daemon.AdvancedChargePolicy.*;

/** Control writes run under the vote lock. Only the recorder drains the queue and touches SQLite. */
final class ChargeEvents {
    static final int UNKNOWN=Integer.MIN_VALUE;
    static final class Event {
        final long at;
        final String kind,mode,reason;
        final int fromMa,toMa,mv,battery,skin;
        Event(long at,String kind,String mode,String reason,int fromMa,int toMa,int mv,int battery,int skin){
            this.at=at;this.kind=kind;this.mode=mode;
            this.reason=reason==null?"":reason.substring(0,Math.min(160,reason.length()));
            this.fromMa=fromMa;this.toMa=toMa;this.mv=mv;this.battery=battery;this.skin=skin;
        }
    }

    private final ArrayDeque<Event> pending=new ArrayDeque<>();
    private int applied,limitMa,railType,protocolType;
    private int lastProtocol;
    private String lastName="";
    private long resetAt=-1;
    private volatile String mode="";
    private String limiter="";
    private boolean cv,pro;
    // The control loop may run many times between two recording samples.
    private final Set<String> protections=new HashSet<>();
    private long quietUntil=-1,dropExitUntil=-1,vendorExitUntil=-1,pumpExitUntil=-1;
    private boolean observedLoss,raised;

    synchronized void protections(long now,Set<String> active,Set<String> rising){
        protections.retainAll(active);
        for(String source:rising){
            if(!protections.add(source)||source.equals(limiter))continue;
            if(now<=pumpExitUntil&&("CP_FAULT_VOTER".equals(source)||"CP_OFFLINE_VOTER".equals(source)))continue;
            if(now<=vendorExitUntil){
                // Enrich a simultaneous handoff without writing a second event.
                synchronized(pending){
                    Event last=pending.peekLast();
                    if(last!=null&&"exit".equals(last.kind)&&vendorExit(last.reason)){
                        pending.removeLast();
                        add(last.at,"exit",last.mode,"厂商保护 · "+source,last.fromMa,0,last.mv,last.battery,last.skin);
                    }
                }
                vendorExitUntil=-1;
            }else observation(now,"fault",source,0,0,0);
        }
    }
    private static boolean vendorExit(String reason){
        return reason.startsWith("厂商保护生效")||reason.startsWith("厂商限制当前快充协议");
    }
    private static boolean dropExit(String reason){
        return reason.contains("掉压")||reason.startsWith("5 V 输入")||reason.startsWith("电压回落，等待快充恢复")
            ||reason.equals("等待快充升压")||reason.equals("输入电压回落");
    }
    synchronized boolean quiet(long now){return resetAt>=0||now<=quietUntil;}
    synchronized boolean tailFallback(double soc,double mv){
        return pro&&soc>=95&&Core.validPercentage(soc)&&lowBus(protocolType,mv);
    }
    synchronized int raisedRequest(int type,int actual){
        // UFCS and AP in advanced mode already verify stalls through AdvancedHandshake.
        if(!raised||type!=protocolType||pro&&type!=PPS||cv||!limiter.isEmpty()||railType!=0)return 0;
        if(actual*100>=applied*85)raised=false;
        return raised?applied:0;
    }
    synchronized void endLoss(){
        if(observedLoss)dropExitUntil=-1;
        observedLoss=false;
    }
    void observation(long now,String kind,String reason,int from,int to,int mv){
        add(now,kind,"",reason,from,to,mv,UNKNOWN,UNKNOWN);
    }
    synchronized void loss(long now,long started,boolean drop,int beforeMv,int afterMv,int beforeMa,int afterMa){
        observedLoss=true;
        if(started>dropExitUntil&&started>vendorExitUntil)
            observation(now,drop?"drop":"interruption",Integer.toString(beforeMv),beforeMa,afterMa,afterMv);
    }

    private void add(long now,String kind,String mode,String reason,int from,int to,int mv,int batt,int skin){
        synchronized(pending){
            if(pending.size()==64)pending.removeFirst();
            pending.addLast(new Event(now,kind,mode,reason,from,to,mv,batt,skin));
        }
    }
    List<Event> drain(){return drain(null);}
    List<Event> drain(Function<String,String> read){
        List<Event> copy;
        synchronized(pending){
            if(pending.isEmpty())return Collections.emptyList();
            copy=new ArrayList<>(pending);
            pending.clear();
        }
        // Never perform procfs I/O while holding a control or event lock.
        if(read!=null)for(int i=0;i<copy.size();i++){
            Event event=copy.get(i);
            if(!"exit".equals(event.kind)||!vendorExit(event.reason))continue;
            String source=ChargeAnomalies.exitSource(event.mode,read);
            if(source.isEmpty())continue;
            synchronized(this){protections.add(source);vendorExitUntil=-1;}
            copy.set(i,new Event(event.at,event.kind,event.mode,"厂商保护 · "+source,
                event.fromMa,0,event.mv,event.battery,event.skin));
        }
        return copy;
    }

    boolean limiting(String source,int ceiling){return !source.isEmpty()&&source.equals(limiter)&&limitMa==ceiling;}

    void warm(long now,String label,double temperature){
        int batt=Core.batteryTemperature(temperature)?(int)Math.round(temperature*10):UNKNOWN;
        boolean hot="HOT".equals(label);
        add(now,hot?"hot":"warm",hot?"全局":label,"",0,0,0,batt,UNKNOWN);
    }

    // OPLUS reports Trickle after reaching the float threshold outside fast charging and FFC.
    // The FV_MIN vote itself can already be present at plug-in.
    void observeFloat(RecordTrack track,Core.Reading r,Supplier<String> phase,Supplier<Integer> fvMin){
        if(track.game||track.state!=1||track.session<=0||!r.onlineKnown)return;
        if(!r.online||r.full||r.vendorLogRead&&!r.enabled||!mode.isEmpty()){
            exitFloat(track,r.elapsed);
            return;
        }
        String state=phase.get();
        if(track.floating){
            // Empty and Unknown readings are not evidence of a phase transition.
            if("None".equalsIgnoreCase(state)||"Fast".equalsIgnoreCase(state)||
                "Standard".equalsIgnoreCase(state)||"Adaptive".equalsIgnoreCase(state)||
                "Long Life".equalsIgnoreCase(state)||"Bypass".equalsIgnoreCase(state))
                exitFloat(track,r.elapsed);
            return;
        }
        if(!"Trickle".equalsIgnoreCase(state))return;
        Integer mv=fvMin.get();
        if(mv==null||!Core.cellVoltage(mv))return;
        add(r.elapsed,"float","","FV_MIN",0,0,mv,UNKNOWN,UNKNOWN);
        track.floating=true;
    }

    void exitFloat(RecordTrack track,long now){
        if(!track.floating)return;
        add(now,"float_exit","","",0,0,0,UNKNOWN,UNKNOWN);
        track.floating=false;
    }

    /** Per-record observation of the driver's published votes. No hook counters or battery-full flags. */
    static final class ProtocolFull {
        private int type;
        private String disable,notAllow;

        void clear(){type=0;disable=notAllow=null;}

        private static boolean full(String voter){
            return "CHG_FULL_VOTER".equals(voter)||"CHG_FULL_COOL_VOTER".equals(voter)||
                "CHG_FULL_WARM_VOTER".equals(voter)||"WARM_FULL_VOTER".equals(voter);
        }
        // null means unreadable, empty means a known clear gate. A disabled client can retain v=1.
        static String marker(String gate,String text){
            if(text==null||text.isEmpty())return null;
            String prefix=gate+":";
            text=text.replace(", "," ");
            Matcher client=OplusVotes.CURRENT_CLIENT.matcher(text);
            boolean known=false;
            while(client.find()){
                if(!text.startsWith(prefix,client.start())||!full(client.group(1)))continue;
                known=true;
                if("1".equals(client.group(2))&&Integer.parseInt(client.group(3))>0)return client.group(1);
            }
            Matcher effective=OplusVotes.EFFECTIVE.matcher(text);
            if(effective.find()&&text.startsWith(prefix,effective.start())){
                if(!known&&full(effective.group(1))&&Long.parseLong(effective.group(2))>0)return effective.group(1);
                return "";
            }
            return known?"":null;
        }
        private static boolean set(String value){return value!=null&&!value.isEmpty();}
        private void poll(long now,Function<String,String> read,ChargeEvents events){
            String label=type==PPS?"PPS":type==UFCS?"UFCS":type==AP?"SVOOC":"VOOC";
            String prefix=type==AP?"VOOC":label;
            String d=prefix+"_DISABLE",n=prefix+"_NOT_ALLOW";
            String nextD=marker(d,read.apply(d)),nextN=marker(n,read.apply(n));
            // Full votes can survive unplug. Require a clear observation in this protocol first.
            if(!set(disable)&&!set(notAllow)){
                String rising="".equals(disable)&&set(nextD)?nextD:"".equals(notAllow)&&set(nextN)?nextN:null;
                if(rising!=null)events.add(now,"protocol_full",label,rising,0,0,0,UNKNOWN,UNKNOWN);
            }
            if(nextD!=null)disable=nextD;
            if(nextN!=null)notAllow=nextN;
        }
        boolean observe(Core.Reading r,Function<String,String> read,ChargeEvents events){
            if(!r.onlineKnown||!r.online||r.wiredOffline){clear();return false;}
            int next=r.chargingType;
            if(next!=PPS&&next!=UFCS&&next!=AP&&next!=13)next=0;
            // The protocol can drop to ordinary charging in the same interval as the vote.
            if(type!=0)poll(r.elapsed,read,events);
            boolean marked=set(disable)||set(notAllow);
            if(type==next)return marked;
            clear();
            type=next;
            if(type!=0)poll(r.elapsed,read,events);
            return marked||set(disable)||set(notAllow);
        }
    }

    void applied(long now,int type,boolean advanced,int ma,boolean reduced,boolean constantVoltage,
                 int cell,int batt,int skin,String source,int ceiling){
        applied(now,type,advanced,ma,reduced?Adjustment.THERMAL_DROP:Adjustment.NONE,constantVoltage,cell,batt,skin,source,ceiling);
    }

    // Record the winning constraint only after the corresponding request was applied.
    synchronized void applied(long now,int type,boolean advanced,int ma,Adjustment adjustment,boolean constantVoltage,
                 int cell,int batt,int skin,String source,int ceiling){
        if(mode.isEmpty()||type!=protocolType||advanced!=pro){
            if(!mode.isEmpty())exit(now,"切换控制模式或协议");
            protocolType=type;pro=advanced;
            String name=type==AP&&!advanced?"SVOOC":protocol(type);
            mode=(advanced?"进阶 · ":"基础 · ")+name;
            String change=lastProtocol!=0&&lastProtocol!=type?lastName+" → "+name:"";
            add(now,"start",mode,change,0,ma,cell,batt,skin);
            lastProtocol=type;lastName=name;
        }
        if(constantVoltage&&!cv)add(now,"cv",mode,"",applied,ma,cell,batt,skin);
        cv=constantVoltage;
        if(applied!=ma)raised=applied>0&&ma>applied;
        if(applied>ma){
            if(adjustment==Adjustment.THERMAL_DROP)add(now,"thermal",mode,"",applied,ma,0,batt,skin);
            else if(adjustment==Adjustment.VOLTAGE_DROP||adjustment==Adjustment.VOLTAGE_CLAMP)
                add(now,adjustment==Adjustment.VOLTAGE_CLAMP?"voltage_clamp":"voltage",mode,"",applied,ma,cell,batt,skin);
        }else if(adjustment==Adjustment.THERMAL_RISE&&applied>0&&ma>applied)
            add(now,"thermal_rise",mode,"",applied,ma,0,batt,skin);
        if(!source.isEmpty()&&(!source.equals(limiter)||ceiling!=limitMa&&!"TFG".equals(source))&&
            (!ChargeAnomalies.protection(source)||protections.add(source)||source.equals(limiter)))
            add(now,"TFG".equals(source)?"tfg":"limit",mode,source,applied,ceiling,0,batt,skin);
        limiter=source;limitMa=ceiling;applied=ma;
    }

    synchronized void rail(long now,int type,double input,AdvancedBusGuard guard){
        if(guard.tripped||guard.cut)quietUntil=now+12000;
        if(guard.tripped){
            add(now,"trip","进阶 · "+protocol(type),"",guard.tripBase(),guard.tripLimit(),(int)Math.round(input),UNKNOWN,UNKNOWN);
            railType=0;
        }else if(guard.cut&&railType!=type){
            add(now,"bus","进阶 · "+protocol(type),"",0,guard.ceiling(),(int)Math.round(input),UNKNOWN,UNKNOWN);
            railType=type;
        }else if(!guard.holdRaise())railType=0;
    }

    synchronized void reset(long now,int type,int bus,int peak,boolean periodic){
        resetAt=now;
        raised=false;
        add(now,"reset","进阶 · "+protocol(type),periodic?"已满 3 小时":"持续限流",peak,bus,0,UNKNOWN,UNKNOWN);
        applied=limitMa=railType=0;limiter="";cv=false;
    }
    synchronized void resumed(long now,int type,double input){
        quietUntil=now+10000;
        String delay=resetAt>=0&&now>=resetAt?"重协商用时 "+Math.round((now-resetAt)/100.0)/10.0+" 秒":"";
        add(now,"resumed","进阶 · "+protocol(type),delay,0,0,(int)Math.round(input),UNKNOWN,UNKNOWN);
        resetAt=-1;
    }
    void recovered(long now,int type,int peak,int bus){
        add(now,"recovered","进阶 · "+protocol(type),"",peak,bus,0,UNKNOWN,UNKNOWN);
    }
    synchronized void unplug(){
        lastProtocol=0;
        protections.clear();
        quietUntil=dropExitUntil=vendorExitUntil=pumpExitUntil=-1;
        observedLoss=raised=false;
    }
    void exit(long now,String reason){exit(now,reason,null,null,null);}
    synchronized void exit(long now,String reason,Integer cell,Integer batt,Integer skin){
        if(mode.isEmpty())return;
        if(reason==null)reason="";
        String source=reason.substring(reason.lastIndexOf(' ')+1);
        boolean duplicate=false;
        if(resetAt>=0)quietUntil=now+12000;
        if(dropExit(reason)){
            dropExitUntil=now+12000;
            duplicate=observedLoss;
        }else if(reason.equals("副电荷泵保护")){
            quietUntil=pumpExitUntil=now+12000;
            duplicate=protections.contains("CP_FAULT_VOTER")||protections.contains("CP_OFFLINE_VOTER");
        }else if(ChargeAnomalies.protection(source)){
            duplicate=!protections.add(source);
        }else if(vendorExit(reason)){
            duplicate=!protections.isEmpty();
            if(!duplicate)vendorExitUntil=now+12000;
        }else if(reason.contains("保护")||reason.contains("暂停")||reason.contains("系统控流")||
            reason.contains("重协商")||reason.contains("无响应")||reason.contains("已完成")||
            reason.startsWith("5 V 尾充"))quietUntil=now+12000;
        if(!duplicate)add(now,"exit",mode,reason,applied,0,cell==null?0:cell,batt==null?UNKNOWN:batt,skin==null?UNKNOWN:skin);
        raised=false;
        resetAt=-1;
        mode=limiter="";applied=limitMa=railType=protocolType=0;cv=pro=false;
    }
}
