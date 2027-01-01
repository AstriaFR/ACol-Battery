package cn.astriafr.acobattery.daemon;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.regex.Matcher;
import org.json.JSONException;
import org.json.JSONObject;

/** Read-only charging data. Measured IBUS and forced votes never determine handshake power. */
final class ChargingHandshake {
    static final ChargingHandshake SYSTEM=new ChargingHandshake(Paths.get("/"));
    private final Path root,supplies;
    final WirelessCharging wls;

    ChargingHandshake(Path root){
        this.root=root;
        wls=new WirelessCharging(root);
        supplies=root.resolve("sys/class/power_supply");
    }

    private String read(String path){return BatteryService.read(root.resolve(path).toString());}
    private int number(String path){
        Integer value=BatteryService.integer(read(path));
        return value==null?-1:value;
    }

    private static JSONObject power(int mw,String source)throws JSONException{
        if(mw<100||mw>300000)return null;
        return new JSONObject().put("mw",mw).put("source",source);
    }

    private static JSONObject pair(int mv,int ma,String source)throws JSONException{
        if(mv<3300||mv>50000||ma<10||ma>15000)return null;
        JSONObject value=power((int)((long)mv*ma/1000),source);
        return value==null?null:value.put("mv",mv).put("ma",ma);
    }

    private int targetVoltage(boolean pps){
        String battery=read("sys/class/oplus_chg/battery/battery_type");
        String node=pps?"oplus,pps_charge":"oplus,ufcs_charge";
        for(String mount:new String[]{"proc/device-tree/soc","sys/firmware/devicetree/base/soc"}){
            Path dir=root.resolve(mount).resolve(node);
            if(battery.matches("[a-zA-Z0-9_-]+")&&Files.isDirectory(dir.resolve(battery)))dir=dir.resolve(battery);
            try(DataInputStream in=new DataInputStream(Files.newInputStream(dir.resolve("oplus,target_vbus_mv")))){
                int mv=in.readInt();
                if(in.read()==-1&&mv>=5000&&mv<=50000)return mv;
            }catch(IOException|SecurityException ignored){}
        }
        return 0;
    }

    private JSONObject programmable(boolean pps,int cpa,boolean includePair)throws JSONException{
        int active=number("sys/class/oplus_chg/battery/ppschg_ing");
        int watts=number("sys/class/oplus_chg/battery/ppschg_power");
        // ppschg_power covers both protocols in W. CPA reports mW and can retain an old value.
        if(active==0||watts==0||watts>300)return null;
        // The log and protocol nodes can change between reads during renegotiation.
        if(active>0&&(pps?active!=1&&active!=2:active!=3&&active!=4))return null;
        if(active<0&&watts<0)return null;
        JSONObject value=power(watts>0?watts*1000:cpa,"profile");
        if(value==null||!includePair)return value;
        String votes=read("proc/oplus-votable/"+(pps?"PPS_CURR":"UFCS_CURR")+"/status");
        Matcher voter=OplusVotes.CURRENT_CLIENT.matcher(votes);
        int base=0,limit=Integer.MAX_VALUE;
        while(voter.find()){
            if(!"1".equals(voter.group(2)))continue;
            String name=voter.group(1);
            int current=Integer.parseInt(voter.group(3));
            if("BASE_MAX_VOTER".equals(name))base=current;
            if(!pps&&("CABLE_MAX_VOTER".equals(name)||"ADAPTER_IMAX_VOTER".equals(name)))
                limit=Math.min(limit,current);
        }
        // BASE_MAX can survive unplug. Show the pair only if the live protocol power agrees.
        if(base<=0)return value;
        int mv=targetVoltage(pps),ma=Math.min(base,limit);
        JSONObject profile=pair(mv,ma,"profile");
        if(profile!=null&&profile.getInt("mw")/1000==value.getInt("mw")/1000)
            value.put("mv",mv).put("ma",ma);
        return value;
    }

    private JSONObject contract(int type,double busMv)throws JSONException{
        File[] ports=supplies.toFile().listFiles((dir,name)->
            name.startsWith("ucsi-source-psy-")||name.startsWith("tcpm-source-psy-"));
        if(ports==null)return null;
        JSONObject result=null;
        for(File port:ports){
            String path="sys/class/power_supply/"+port.getName()+"/";
            int online=number(path+"online");
            if(online!=1&&online!=2)continue;
            String usb=read(path+"usb_type");
            boolean tcpm=port.getName().startsWith("tcpm-");
            int mv=number(path+"voltage_now")/1000;
            int ma=number(path+"current_now")/1000;
            // UCSI exposes a fixed PDO and RDO operating current, not a PPS request.
            if(type==8||(type==0&&usb.contains("[PD_PPS]"))){
                if(!tcpm||online!=2||!usb.contains("[PD_PPS]"))continue;
            }else if(type==5||(type==0&&usb.contains("[C]"))){
                if(!usb.contains("[C]")||mv!=5000)continue;
                if(!tcpm)ma=number(path+"current_max")/1000;
                if(ma!=1500&&ma!=3000)continue;
            }else if(!usb.contains("[PD]")||online!=1||mv<5000||mv%50!=0)continue;
            if(ma>5000||ma%10!=0||(busMv>0&&Math.abs(busMv-mv)>mv*0.12))continue;
            JSONObject candidate=pair(mv,ma,"contract");
            if(candidate==null)continue;
            if(result!=null)return null; // Multiple possible sinks, no trustworthy port mapping.
            result=candidate;
        }
        return result;
    }

    JSONObject wired(int type,double busMv)throws JSONException{
        return wired(type,busMv,true);
    }

    // A nominal USB/QC constant without a confirmed negotiation must not win a record.
    // Keep optional reads out of the game sampling hot path and skip DT/vote decoding.
    int recordPower(int type,double busMv){
        if(type<5||type>15||(type>=10&&type<=12))return 0;
        if(!(busMv>0))busMv=number("sys/class/power_supply/usb/voltage_now")/1000.0;
        if(!(busMv>=3300&&busMv<=50000))return 0;
        try{
            JSONObject result=wired(type,busMv,false);
            return result==null?0:result.optInt("mw");
        }catch(JSONException|SecurityException unavailable){return 0;}
    }

    private JSONObject wired(int type,double busMv,boolean includePair)throws JSONException{
        if(type==0)return contract(type,busMv);
        if(type<1||type>15)return null;
        if(type>=5&&type<=9){
            JSONObject pd=contract(type,busMv);
            if(pd!=null)return pd;
            if(!includePair&&type!=8)return null;
        }
        int cpa=number("sys/class/oplus_chg/common/cpa_power");
        if(type==8||type==15){
            if(busMv>0&&busMv<5400)return null;
            return programmable(type==8,cpa,includePair);
        }
        if(type==13||type==14){
            // VOOC SID gives a power tier, not a voltage/current pair.
            if(type==14&&busMv>0&&busMv<5400)return null;
            return power(cpa<0?number("sys/class/oplus_chg/common/adapter_power"):cpa,"profile");
        }
        // For legacy USB, PD and QC the vendor may publish a nominal constant by type.
        // Suppress the 9 V reference during a 5 V fallback.
        if((type==6||type==7||type==11||type==12)&&!(busMv>=8000&&busMv<=10000))return null;
        int nominal=cpa<0?number("sys/class/oplus_chg/common/adapter_power"):cpa;
        return power(nominal,"reference");
    }

    JSONObject wireless()throws JSONException{
        WirelessCharging.Link link=wls.recordLink(false);
        return link!=null&&link.receiving()?wls.tier():null;
    }

    // Use a pair from one provider. A negotiated current or input limit is not a measurement.
    private double usbMeasurements(JSONObject reading,double mv,Map<String,String> log)throws JSONException{
        double ma=number("sys/class/power_supply/usb/current_now")/1000.0;
        if(!validUsbPair(mv,ma)){
            if(!"1".equals(log.get("wired_online")))return mv;
            double loggedMv=BatteryService.num(log.get("wired_vbus_mv"));
            ma=BatteryService.num(log.get("wired_ibus_ma"));
            if(!validUsbPair(loggedMv,ma))return mv;
            // During renegotiation the log can still describe the previous voltage band.
            if(mv>0&&(mv<=5400)!=(loggedMv<=5400))return mv;
            mv=loggedMv;
            reading.put("usbInputFromLog",true);
        }
        reading.put("usbInputCurrent",ma).put("usbInputWatts",mv*ma/1000000.0);
        return mv;
    }

    private static boolean validUsbPair(double mv,double ma){
        return mv>=2500&&mv<=50000&&ma>=0&&ma<=15000;
    }

    // One cache per visible stream. Only the existing live log and connection signals
    // are needed to invalidate it. Never reuse record peaks or cache live current limits.
    final class Live {
        private long since=-1,next;
        private int previousType,previousBand;
        private boolean previousBlocked;
        private JSONObject result;
        private String protocol;
        private double inputMv;

        void reset(){
            since=-1;
            next=0;
            result=null;
            protocol=null;
        }

        // Return whether this sample has an unambiguous wired input.
        boolean append(JSONObject reading,long now,long chargeStart,Integer type,boolean blocked,
                    double loggedMv,Map<String,String> detailLog)throws JSONException{
            boolean details=detailLog!=null;
            Boolean usb=PowerInputs.parseOnline(read("sys/class/power_supply/usb/online"));
            if(wls.append(reading,usb,blocked,details)||!Boolean.TRUE.equals(usb)){reset();return false;}
            int key=type==null?-1:type;
            double mv=details?number("sys/class/power_supply/usb/voltage_now")/1000.0:loggedMv;
            if(details&&!blocked)mv=usbMeasurements(reading,mv,detailLog);
            boolean legacy=key==6||key==7||key==11||key==12;
            int band=!(mv>0)?0:mv<5400?1:legacy&&mv>=8000&&mv<=10000?3:2;
            if(since<0)since=chargeStart>=0&&chargeStart<=now?chargeStart:now;
            if(now>=next||key!=previousType||band!=previousBand||blocked!=previousBlocked){
                inputMv=!details?number("sys/class/power_supply/usb/voltage_now")/1000.0:mv;
                protocol=type!=null?BatteryService.chargingProtocolName(type):null;
                result=blocked?null:wired(type==null?0:type,inputMv);
                previousType=key;
                previousBand=band;
                previousBlocked=blocked;
                next=now+RecordTrack.summaryInterval(now-since);
            }
            double voltage=details?mv:inputMv;
            if(voltage>0)reading.put("usbInputVoltage",voltage);
            if(protocol!=null){
                reading.put("chargingProtocol",protocol);
                if(details)BatteryService.addInputLimits(reading,type,voltage);
            }
            if(result!=null)reading.put("handshake",result);
            return !blocked;
        }
    }
}
