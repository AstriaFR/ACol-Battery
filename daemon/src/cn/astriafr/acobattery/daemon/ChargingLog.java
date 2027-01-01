package cn.astriafr.acobattery.daemon;

import java.util.HashMap;
import java.util.Map;

/** Vendor battery log. Tail data applies only when external power is confirmed. */
final class ChargingLog {
    /** Unknown status must not start another charging session. */
    static Boolean isCharging(Map<String,String> log){
        if("1".equals(log.get("batt_full")))return false;
        String status=log.get("prop_status");
        if("1".equals(status))return true;
        if("2".equals(status)||"3".equals(status)||"4".equals(status))return false;
        String supply=BatteryService.read(BatteryService.PS+"battery/status");
        if("Charging".equals(supply))return true;
        if("Full".equals(supply)||"Discharging".equals(supply)||"Not charging".equals(supply))return false;
        return null;
    }

    interface Reader {String read(String path)throws Exception;}
    private static String read(Reader reader,String path){
        try{String value=reader.read(path);return value==null?"":value;}catch(Exception ignored){return "";}
    }
    static Map<String,String> fields(String[] head,String[] values){
        Map<String,String> result=new HashMap<>();
        if(head.length==values.length)for(int i=0;i<head.length;i++)result.put(head[i].trim(),values[i].trim());
        return result;
    }
    // Control and event thresholds use the gauge SOC. Display and statistics use Reading.pct.
    static double controlSoc(Map<String,String> log){
        double gauge=Core.parse(log.get("batt_soc"));
        if(Core.validPercentage(gauge))return gauge;
        double ui=Core.parse(log.get("ui_soc"));
        return Core.validPercentage(ui)?ui:Double.NaN;
    }
    // IBAT uses the same signed mA convention as BCC, including while discharging.
    static void applyCurrent(Core.Reading r,Map<String,String> log){
        if(Core.finite(r.current))return;
        Integer ma=BatteryService.integer(log.get("ibat_ma"));
        if(ma!=null&&Core.validGaugeCurrent(ma)){
            r.current=ma;
            r.currentSource="ibat_ma";
        }
    }
    static final class Sample {
        private final String[] header;
        private final Map<String,String> data;
        Sample(String[] header,Map<String,String> data){this.header=header;this.data=data;}
        String[] header(){return header;}
        Map<String,String> data(){return data;}
        double temperature(){return Core.parse(data.getOrDefault("batt_temp",""))/10.0;}
        void applyCharging(Core.Reading r){
            r.chargingProtocol=null;r.transientProtocol=false;
            r.chargePaused=false;r.wiredOffline=false;
            r.chargingType=0;r.chargingPowerMw=0;r.wiredVbusMv=r.logSoc=Double.NaN;
            if(!r.onlineKnown||!r.online)return;
            r.logSoc=controlSoc(data);
            Integer type=BatteryService.integer(data.get("charge_type"));
            r.wiredOffline="0".equals(data.get("wired_online"));
            r.chargePaused="0".equals(data.get("mmi_chg"))||"4".equals(data.get("prop_status"));
            if(type!=null&&type>0&&!r.wiredOffline){
                r.chargingProtocol=BatteryService.chargingProtocolName(type);
                if(r.chargingProtocol!=null)r.chargingType=type;
            }
            // The driver can clear charge_type before it reports a sustained 5 V fallback.
            if(!r.wiredOffline&&(type!=null&&type>0||"1".equals(data.get("wired_online"))))
                r.wiredVbusMv=BatteryService.num(data.get("wired_vbus_mv"));
            Core.applyTail(r,Core.parse(data.getOrDefault("fv_mv","")),
                Core.parse(data.getOrDefault("batt_full","")),Core.parse(data.getOrDefault("mmi_chg","")));
        }
    }
    static Sample sample(String[] knownHeader,String directory,Reader reader){
        String[] head=knownHeader==null?read(reader,directory+"battery_log_head").split(",",-1):knownHeader;
        String[] values=read(reader,directory+"battery_log_content").split(",",-1);
        Map<String,String> data=fields(head,values);
        if(knownHeader!=null&&(!data.containsKey("fv_mv")||!data.containsKey("batt_full")||!data.containsKey("mmi_chg"))){
            head=read(reader,directory+"battery_log_head").split(",",-1);data=fields(head,values);
        }
        return new Sample(head,data);
    }
    static String[] apply(Core.Reading r,String[] knownHeader,String directory,Reader reader){
        if(!r.onlineKnown||!r.online)return knownHeader;
        Sample log=sample(knownHeader,directory,reader);
        log.applyCharging(r);
        return log.header();
    }
}
