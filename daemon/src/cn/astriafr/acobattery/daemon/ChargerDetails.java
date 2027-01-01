// SPDX-License-Identifier: GPL-2.0-only
package cn.astriafr.acobattery.daemon;

import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.FileDescriptor;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;
import static cn.astriafr.acobattery.daemon.AdvancedChargePolicy.PPS;
import static cn.astriafr.acobattery.daemon.AdvancedChargePolicy.UFCS;
import static cn.astriafr.acobattery.daemon.BatteryService.*;

/**
 * Read-only diagnostics for the visible More page. Driver fields and impedance filtering
 * adapted from op13-cvchg 2.6.0-beta.1 adv_info.rs, aapplle, ACol adaptation 2027-01-01.
 */
final class ChargerDetails implements AutoCloseable {
    private static final Pattern FIELD=Pattern.compile("\\b(session|adapter_t|adapter_id|power|curr_max|vol_max|iin|r_mohm)\\s*[:=]\\s*([\\w.\\-]+)");
    private static final Pattern ID=Pattern.compile("0[xX][0-9a-fA-F]{1,8}|[0-9]{1,10}");
    private static final Pattern TYPE=Pattern.compile("[a-zA-Z0-9_+.-]{1,32}");
    // Only capability flags survive a subscription; never retain charger readings.
    static final class Capabilities {
        volatile boolean adapterLog,powerLog,emark,input;
        volatile Boolean logType;
        volatile Boolean ufcsAdapter,ufcsCable,ppsCable;
    }
    private final Capabilities capabilities;
    ChargerDetails(){this(new Capabilities());}
    ChargerDetails(Capabilities capabilities){this.capabilities=capabilities;}
    private String session="",adapter="",id="";
    private int powerMw,voltage,current,used,position;
    private final int[] input=new int[32];
    private FileDescriptor cursor;
    private byte[] buffer;
    private boolean attempted,caughtUp,online;
    private long boundary,afterMs;
    private int previousType;

    private void reset(){
        session=adapter=id="";
        powerMw=voltage=current=used=position=0;
    }
    private static String field(String line,String key){
        Matcher m=FIELD.matcher(line);
        while(m.find())if(key.equals(m.group(1)))return m.group(2);
        return "";
    }
    private static int positive(String text,int max){
        Integer value=integer(text);
        return value!=null&&value>0&&value<=max?value:0;
    }
    private static String adapterId(String raw){
        if(raw==null||!ID.matcher(raw).matches())return "";
        long n=raw.regionMatches(true,0,"0x",0,2)?Long.parseLong(raw.substring(2),16):Long.parseLong(raw);
        return n>0&&n<0xffffffffL?"0x"+Long.toHexString(n).toUpperCase(Locale.ROOT):"";
    }

    void accept(String line){
        if(line.contains("PD_SOURCECAP_DONE")){
            reset();
        }else if(line.contains("oplus_chg_track_stats_emit_adapter")&&line.contains("adapter_stat")){
            if(line.contains("power_mode:wireless"))return;
            capabilities.adapterLog=true;
            if(!field(line,"power").isEmpty())capabilities.powerLog=true;
            String next=field(line,"session");
            if(!next.isEmpty()){
                if(!session.isEmpty()&&!session.equals(next))reset();
                session=next;
            }
            String type=field(line,"adapter_t");
            if(TYPE.matcher(type).matches()&&!type.startsWith("unknow"))adapter=type;
            String key=adapterId(field(line,"adapter_id"));
            if(!key.isEmpty()||!adapter.startsWith("ufcs"))id=key;
            powerMw=positive(field(line,"power"),300000);
        }else if(line.contains("oplus_ufcs_set_adapter_id")){
            if(!field(line,"adapter_id").isEmpty())capabilities.adapterLog=true;
            String raw=field(line,"adapter_id");
            if("0".equals(raw)||"0x0".equals(raw)){
                if(adapter.isEmpty()||adapter.startsWith("ufcs"))reset();
            }else if(!raw.isEmpty()&&(adapter.isEmpty()||adapter.startsWith("ufcs")||adapter.equals("dcp")))
                id=adapterId(raw);
        }else if(line.contains("emark:")&&line.contains("cable_type=")){
            if(!field(line,"curr_max").isEmpty()||!field(line,"vol_max").isEmpty())capabilities.emark=true;
            current=positive(field(line,"curr_max").replaceFirst("(?i)ma$",""),30000);
            voltage=positive(field(line,"vol_max").replaceFirst("(?i)mv$",""),50000);
        }else if(line.contains("r_mohm")&&!line.contains("mos_node")&&
                (line.contains("input_node_impedance")||line.contains("pps_input_node")||
                 line.contains("ufcs_input_node")||line.contains("input_node:"))){
            if(!field(line,"r_mohm").isEmpty())capabilities.input=true;
            int r=positive(field(line,"r_mohm"),400);
            if(r>0&&positive(field(line,"iin"),30000)>=1800){
                input[position]=r;
                position=(position+1)%input.length;
                used=Math.min(used+1,input.length);
            }
        }
    }

    private int median(){
        int[] sorted=Arrays.copyOf(input,used);
        Arrays.sort(sorted);
        return (sorted[(used-1)/2]+sorted[used/2]+1)/2;
    }

    // /dev/kmsg provides monotonic microseconds. Keep only OPLUS_CHG records from this plug.
    void message(byte[] data,int size){
        if(size<12||data[0]<'0'||data[0]>'7'||data[1]!=',')return;
        int i=2;
        while(i<size&&data[i]!=',')i++;
        long us=0;
        for(i++;i<size&&data[i]!=',';i++){
            if(data[i]<'0'||data[i]>'9')return;
            us=us*10+data[i]-'0';
        }
        if(us/1000<afterMs)return;
        for(;i<=size-10;i++){
            if(data[i]=='O'&&data[i+1]=='P'&&data[i+2]=='L'&&data[i+3]=='U'&&data[i+4]=='S'&&
                data[i+5]=='_'&&data[i+6]=='C'&&data[i+7]=='H'&&data[i+8]=='G'&&data[i+9]=='['){
                accept(new String(data,i,size-i,StandardCharsets.US_ASCII));
                return;
            }
        }
    }

    private void poll(){
        try{
            if(!attempted){
                attempted=true;
                cursor=Os.open("/dev/kmsg",OsConstants.O_RDONLY|OsConstants.O_NONBLOCK|OsConstants.O_CLOEXEC,0);
                if(afterMs<=0)Os.lseek(cursor,0,OsConstants.SEEK_END);
                buffer=new byte[8192];
            }
            if(cursor==null)return;
            long start=System.nanoTime();
            for(int count=0;count<8192&&System.nanoTime()-start<25_000_000L;count++){
                int size=Os.read(cursor,buffer,0,buffer.length);
                if(size<=0)break;
                message(buffer,size);
            }
            caughtUp=false;
        }catch(ErrnoException e){
            if(e.errno==OsConstants.EAGAIN)caughtUp=true;
            else if(e.errno==OsConstants.EPIPE){reset();caughtUp=false;}
            else close();
        }catch(InterruptedIOException|SecurityException e){close();}
    }
    @Override public void close(){
        if(cursor!=null)try{Os.close(cursor);}catch(ErrnoException ignored){}
        cursor=null;buffer=null;caughtUp=false;
    }

    void transition(boolean wired,int type,long plug,long now){
        if(!wired||!online||plug!=boundary){
            close();reset();attempted=false;
            boundary=plug;
            if(!wired)afterMs=now;
            else if(plug>0)afterMs=Math.max(afterMs,plug);
            // Without a known plug uptime, accept only new messages. Elapsed charge age
            // includes suspend and cannot reconstruct a monotonic kernel-log boundary.
            else afterMs=Math.max(afterMs,now);
        }else if(previousType>0&&type!=previousType){
            // The existing cursor may already contain the handshake for the new protocol.
            reset();
        }
        online=wired;previousType=type;
    }

    JSONObject sample(Map<String,String> log,long plug)throws JSONException{
        Boolean usb=PowerInputs.parseOnline(read(PS+"usb/online"));
        Boolean vendor=PowerInputs.parseOnline(log.get("wired_online"));
        boolean wired=!Boolean.FALSE.equals(vendor)&&!Boolean.FALSE.equals(usb)&&
            (Boolean.TRUE.equals(usb)||Boolean.TRUE.equals(vendor));
        int type=positive(log.get("charge_type"),15);
        transition(wired,type,plug,SystemClock.uptimeMillis());
        if(wired)poll();
        return values(log,BatteryService::read,caughtUp,p->new File(p).exists());
    }

    private static boolean hasVote(String status,String protocol,String name){
        Matcher m=OplusVotes.CURRENT_CLIENT.matcher(status);
        while(m.find())if(status.startsWith(protocol+":",m.start())&&(name==null||name.equals(m.group(1))))return true;
        return false;
    }

    JSONObject values(Map<String,String> log,Function<String,String> reader,boolean useLog)throws JSONException{
        return values(log,reader,useLog,p->false);
    }

    JSONObject values(Map<String,String> log,Function<String,String> reader,boolean useLog,Predicate<String> exists)throws JSONException{
        JSONObject out=new JSONObject(), available=new JSONObject();
        String resistancePath=PS+"battery/resistance";
        String resistanceRaw=reader.apply(resistancePath);
        Integer resistance=integer(resistanceRaw);
        if(exists.test(resistancePath)||!resistanceRaw.isEmpty())available.put("batteryResistanceRaw",true);
        if(resistance!=null&&resistance>=0&&resistance<Integer.MAX_VALUE)out.put("batteryResistanceRaw",resistance);
        // Live driver readings are useful regardless of cable state; session logs are not.
        useLog=online&&useLog;
        int type=previousType;
        String name=useLog?adapter:"";
        boolean vooc=type==13||type==14||type==0&&name.contains("vooc");
        boolean ufcs=type==UFCS||type==0&&name.startsWith("ufcs");
        boolean pps=type==PPS||type==0&&name.equals("pps");
        String identifier=useLog?id:"";
        // battery_log retains VOOC identifiers across unrelated power contracts.
        if(identifier.isEmpty()&&vooc)identifier=adapterId(log.get("adapter_id"));
        if(!name.isEmpty())out.put("adapterType",name);
        else if(type>0)out.put("chargeType",chargingProtocolName(type));
        if(!identifier.isEmpty())out.put("adapterId",identifier);
        String powerPath="/sys/class/oplus_chg/common/adapter_power", alternate="/sys/devices/virtual/oplus_chg/common/adapter_power";
        String power=reader.apply(powerPath), fallback=reader.apply(alternate);
        int mw=positive(power,300000);
        if(mw==0)mw=positive(fallback,300000);
        if(exists.test(powerPath)||exists.test(alternate)||!power.isEmpty()||!fallback.isEmpty())available.put("adapterMw",true);
        if(mw>=1000)out.put("adapterMw",mw);
        else if(useLog&&powerMw>=1000)out.put("reportedMw",powerMw);
        else if(Integer.valueOf(0).equals(integer(power))||Integer.valueOf(0).equals(integer(fallback)))out.put("adapterMw",0);

        String ufcsPath="/proc/oplus-votable/UFCS_CURR/status", ppsPath="/proc/oplus-votable/PPS_CURR/status";
        String ufcsStatus=reader.apply(ufcsPath).replace(", v="," v=");
        String ppsStatus=reader.apply(ppsPath).replace(", v="," v=");
        boolean ufcsInterface=exists.test(ufcsPath)||!ufcsStatus.isEmpty();
        boolean ppsInterface=exists.test(ppsPath)||!ppsStatus.isEmpty();
        boolean logInterface=exists.test("/dev/kmsg");
        boolean logNodes=exists.test(BAT+"battery_log_head")&&exists.test(BAT+"battery_log_content");
        boolean currentLogType=log.containsKey("charge_type")||log.containsKey("adapter_id");
        if(!log.isEmpty())capabilities.logType=currentLogType;
        else if(logNodes&&capabilities.logType==null){
            String header=reader.apply(BAT+"battery_log_head");
            if(!header.isEmpty())capabilities.logType=Arrays.stream(header.split(","))
                .map(String::trim).anyMatch(key->key.equals("charge_type")||key.equals("adapter_id"));
        }
        if(currentLogType||logNodes&&!Boolean.FALSE.equals(capabilities.logType)||logInterface&&capabilities.adapterLog)available.put("adapterType",true);
        if(logInterface&&capabilities.powerLog)available.put("adapterMw",true);
        if(logInterface&&capabilities.emark)available.put("emark",true);
        if(logInterface&&capabilities.input)available.put("inputMohm",true);
        // A valid status listing can establish that a particular voter does not exist.
        // On read failure retain previously detected support (not the old numerical vote).
        if(hasVote(ufcsStatus,"UFCS_CURR",null)){
            capabilities.ufcsAdapter=hasVote(ufcsStatus,"UFCS_CURR","ADAPTER_IMAX_VOTER");
            capabilities.ufcsCable=hasVote(ufcsStatus,"UFCS_CURR","CABLE_MAX_VOTER");
        }
        if(hasVote(ppsStatus,"PPS_CURR",null))capabilities.ppsCable=hasVote(ppsStatus,"PPS_CURR","CABLE_MAX_VOTER");
        if(ufcsInterface&&!Boolean.FALSE.equals(capabilities.ufcsAdapter))available.put("adapterLimitMa",true);
        if(ufcsInterface&&!Boolean.FALSE.equals(capabilities.ufcsCable)||ppsInterface&&!Boolean.FALSE.equals(capabilities.ppsCable))available.put("cableLimitMa",true);
        if(ufcs||pps){
            String protocol=ufcs?"UFCS_CURR":"PPS_CURR";
            String status=ufcs?ufcsStatus:ppsStatus;
            int limit=ufcs?AdvancedPps55.vote(status,protocol,"ADAPTER_IMAX_VOTER"):0;
            int cable=AdvancedPps55.vote(status,protocol,"CABLE_MAX_VOTER");
            if(limit>0)out.put("adapterLimitMa",limit);
            if(cable>0)out.put("cableLimitMa",cable);
        }
        if(useLog){
            if(voltage>=3300)out.put("emarkMv",voltage);
            if(current>=100)out.put("emarkMa",current);
            if(used>0)out.put("inputMohm",median());
        }
        if(available.length()>0)out.put("available",available);
        return out;
    }
}
