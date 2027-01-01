package cn.astriafr.acobattery.daemon;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.FileDescriptor;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static cn.astriafr.acobattery.daemon.AdvancedChargePolicy.*;

/** First verified warm range per driver and global HOT per charging record. */
final class ChargeWarmEvents {
    private static final Pattern COMMON=Pattern.compile("temp region = (warm|hot)(?:\\\\n|\\s|$)",Pattern.CASE_INSENSITIVE);
    private static final Pattern PPS_RANGE=Pattern.compile("pps_temp_cur_range\\s*=\\s*(\\d{1,3})\\b");
    private static final Pattern UFCS_RANGE=Pattern.compile("ufcs_temp_cur_range\\s*=\\s*(\\d{1,3})\\b");
    private static final Pattern VOOC_RANGE=Pattern.compile("vooc_temp_cur_range\\[(\\d{1,3})\\]");
    private static final Pattern STATUS=Pattern.compile("the ret: -?\\d+, the temp =-?\\d+, status = (\\d{1,3})\\b");
    private final ChargingTemperatureRegion region=new ChargingTemperatureRegion();
    private final Set<String> recorded=new HashSet<>();
    private FileDescriptor log;
    private byte[] buffer;
    private boolean attempted;
    private int previous;

    void clear(){
        close();
        attempted=false;previous=0;
        recorded.clear();
    }
    void restore(String label){recorded.add(label);}
    private void close(){
        if(log!=null)try{Os.close(log);}catch(ErrnoException ignored){}
        log=null;buffer=null;
    }
    private static boolean matches(Pattern pattern,String line,int warm){
        if(warm<=0)return false;
        Matcher m=pattern.matcher(line);
        return m.find()&&Integer.parseInt(m.group(1))==warm;
    }

    // Neither warm_stat (patch installed) nor a temperature threshold identifies the actual range.
    static String reported(String line,ChargingTemperatureRegion.Layout layout,int type,int previous){
        if(line.contains("OPLUS_CHG[CHG_COMM]")){
            Matcher m=COMMON.matcher(line);
            if(m.find())return "hot".equalsIgnoreCase(m.group(1))?"HOT":"全局";
        }
        if(layout==null)return null;
        if((type==PPS||previous==PPS)&&line.contains("OPLUS_CHG[PPS]")&&
            (matches(PPS_RANGE,line,layout.ppsWarm)||matches(STATUS,line,layout.ppsStatus)))return "PPS";
        if((type==UFCS||previous==UFCS)&&line.contains("OPLUS_CHG[UFCS]")&&
            (matches(UFCS_RANGE,line,layout.ufcsWarm)||matches(STATUS,line,layout.ufcsStatus)))return "UFCS";
        int vooc=type==13||type==AP?type:previous;
        if((vooc==AP||vooc==13)&&line.contains("OPLUS_CHG[VOOC]")&&matches(VOOC_RANGE,line,layout.voocWarm))
            return vooc==AP?"SVOOC":"VOOC";
        return null;
    }

    void mark(String label,Core.Reading r,ChargeEvents events){
        if(label!=null&&recorded.add(label))events.warm(r.elapsed,label,r.temp);
    }
    void observe(Core.Reading r,ChargeEvents events){
        if(!r.onlineKnown||!r.online)return;
        String label=region.currentLabel();
        if("WARM".equals(label))mark("全局",r,events);
        if("HOT".equals(label))mark("HOT",r,events);
        if((r.chargingType==AP||r.chargingType==13)&&region.voocWarm())
            mark(r.chargingType==AP?"SVOOC":"VOOC",r,events);
        readNew(r,events);
        previous=r.chargingType;
    }

    // Private nonblocking cursor, positioned at the end when the record starts. No log history.
    private void readNew(Core.Reading r,ChargeEvents events){
        try{
            if(!attempted){
                attempted=true;
                log=Os.open("/dev/kmsg",OsConstants.O_RDONLY|OsConstants.O_NONBLOCK|OsConstants.O_CLOEXEC,0);
                Os.lseek(log,0,OsConstants.SEEK_END);
                buffer=new byte[8192];
                return;
            }
            if(log==null)return;
            long start=System.nanoTime();
            for(int messages=0;messages<512&&System.nanoTime()-start<5_000_000L;messages++){
                int size=Os.read(log,buffer,0,buffer.length);
                if(size<=0)return;
                // Only kernel facility records containing the driver's tag reach the parser.
                if(size<12||buffer[0]<'0'||buffer[0]>'7'||buffer[1]!=',')continue;
                for(int i=2;i<=size-10;i++){
                    if(buffer[i]!='O'||buffer[i+1]!='P'||buffer[i+2]!='L'||buffer[i+3]!='U'||buffer[i+4]!='S'||
                        buffer[i+5]!='_'||buffer[i+6]!='C'||buffer[i+7]!='H'||buffer[i+8]!='G'||buffer[i+9]!='[')continue;
                    String line=new String(buffer,i,size-i,StandardCharsets.US_ASCII);
                    mark(reported(line,region.layout(),r.chargingType,previous),r,events);
                    break;
                }
            }
            // Do not attach an old transition to the next sample's temperature on busy kernels.
            Os.lseek(log,0,OsConstants.SEEK_END);
        }catch(ErrnoException error){
            if(error.errno!=OsConstants.EAGAIN&&error.errno!=OsConstants.EPIPE)close();
        }catch(InterruptedIOException|SecurityException error){close();}
    }
}
