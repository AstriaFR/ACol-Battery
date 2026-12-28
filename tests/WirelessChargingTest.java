package cn.astriafr.acobattery.daemon;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.Comparator;
import org.json.JSONObject;

/** Pure JVM fixtures. All reads and writes stay inside a temporary tree. */
public final class WirelessChargingTest {
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    private final Path root;
    private final WirelessCharging wls;
    private final ChargingHandshake.Live live;
    private static final String PROC="proc/wireless/",CFG="sys/class/oplus_chg/",PS="sys/class/power_supply/";
    private static final String RX=PS+"wls/";
    private boolean ignore;
    private int writes;
    private WirelessChargingTest(Path root){
        this.root=root;
        live=new ChargingHandshake(root).new Live();
        wls=new WirelessCharging(root,(file,value)->{
            writes++;
            if(ignore)return;
            Files.writeString(file,value);
            if(file.endsWith("enable_rx"))vote("WLS_RX_DISABLE","DEBUG_VOTER",1-Integer.parseInt(value));
            else if(file.endsWith("user_sleep_mode")){
                if(Files.exists(status("WLS_QUIET_MODE")))vote("WLS_QUIET_MODE","WLS_QUIET_MODE_VOTER",Integer.parseInt(value));
            }else throw new AssertionError(file);
        });
    }
    private Path put(String path,String s)throws IOException{
        Path p=root.resolve(path);
        Files.createDirectories(p.getParent());
        return Files.writeString(p,s);
    }
    private Path status(String name){return root.resolve("proc/oplus-votable/"+name+"/status");}
    private void vote(String key,String client,int v)throws IOException{
        String mode=key.endsWith("DISABLE")||key.endsWith("MODE")?"Set_any":"Min";
        put("proc/oplus-votable/"+key+"/status",key+": "+client+": en="+(v>0?1:0)+" v="+v+"\n"+
            key+": effective="+client+" type="+mode+" v="+v);
    }
    private JSONObject sample()throws Exception{
        JSONObject r=new JSONObject();
        live.append(r,1200,0,14,false,Double.NaN,java.util.Map.of());
        return r;
    }
    private void denied(String key,String value)throws Exception{
        try{wls.set(key,value);throw new AssertionError("Unexpected success: "+key);}
        catch(IOException expected){}
    }
    private void run()throws Exception{
        put(CFG+"wireless/wireless_type","0");
        put(CFG+"wireless/tx_voltage_now","0");
        check(wls.settings()==null&&sample().length()==0);
        denied("rx","1");
        put(RX+"online","1");put(RX+"scope","Device");
        check(wls.settings()==null&&sample().length()==0);
        put(RX+"scope","System");put(RX+"voltage_now","9000");put(RX+"current_now","1200");
        JSONObject r=sample();
        check(r.getBoolean("wirelessRx")&&!r.has("handshake")&&r.getDouble("wirelessWatts")==10.8);
        put(RX+"voltage_now","9000000");put(RX+"current_now","1200000");
        check(sample().getDouble("wirelessWatts")==10.8);
        put(RX+"current_now","500");check(sample().getDouble("wirelessMa")==0.5);
        put(RX+"current_now","0");check(sample().getDouble("wirelessWatts")==0);
        put(RX+"voltage_now","0");check(!sample().has("wirelessWatts"));
        put(RX+"voltage_now","9000");put(RX+"current_now","1200");
        put(CFG+"common/adapter_power","15000");
        check("无线充电".equals(sample().getString("wirelessProtocol")));
        put(CFG+"common/protocol_type","2");
        check("无线快充".equals(sample().getString("wirelessProtocol")));
        put(CFG+"usb/fast_chg_type","1");
        check("AIRVOOC".equals(sample().getString("wirelessProtocol")));
        put(CFG+"wireless/wls_debug_info","tx_cap_power:15,wls_type=3,quiet_mode=0");
        vote("WLS_NOR_ICL","COOL_DOWN_VOTER",1350);
        vote("WLS_NOR_FCC","USER_VOTER",2200);
        vote("WLS_FCC","COOL_DOWN_VOTER",1500);
        vote("WLS_FASTCHG_DISABLE","CEP_VOTER",0);
        r=sample();
        check("Qi EPP+".equals(r.getString("wirelessProtocol"))&&r.getJSONObject("handshake").getInt("mw")==15000);
        check(r.getInt("batteryCurrentLimit")==2200&&r.getInt("targetInputCurrent")==1350);
        put(CFG+"wireless/wls_debug_info","wls_type=5");
        put(CFG+"common/adapter_power","50000");
        vote("WLS_FCC","FCC_VOTER",2300);
        Files.writeString(status("WLS_FCC"),"\nWLS_FCC: MAX_VOTER: en=1 v=2700",StandardOpenOption.APPEND);
        r=sample();
        check(r.getInt("targetInputCurrent")==2300&&!r.has("batteryCurrentLimit")&&r.getJSONObject("handshake").getInt("mw")==50000);
        vote("WLS_FASTCHG_DISABLE","CEP_VOTER",1);
        check(!sample().has("targetInputCurrent")&&wls.settings().getString("fastReason").equals("CEP_VOTER"));
        Files.writeString(status("WLS_FASTCHG_DISABLE"),"\nWLS_FASTCHG_DISABLE: SKIN_VOTER: en=1 v=1\nWLS_FASTCHG_DISABLE: OLD: en=0 v=1",StandardOpenOption.APPEND);
        check("CEP_VOTER, SKIN_VOTER".equals(wls.settings().getString("fastReason")));
        check(wls.settings().getJSONObject("WLS_FCC").getString("disabledBy").contains("CEP_VOTER, SKIN_VOTER"));
        check(!wls.settings().getJSONObject("WLS_NOR_ICL").has("disabledBy"));
        vote("WLS_NOR_INPUT_DISABLE","USER_VOTER",0);
        check("WLS_NOR_ICL".equals(sample().getString("targetInputCurrentSource")));
        put(CFG+"wireless/status_keep","1");
        check(sample().getBoolean("wirelessHolding")&&!sample().has("handshake")&&!sample().has("wirelessWatts"));
        put(CFG+"wireless/status_keep","0");put(PS+"usb/online","1");put(PS+"usb/voltage_now","9000000");
        put(PS+"usb/current_now","1600000");
        r=sample();
        check(r.getBoolean("wirelessOverlap")&&!r.has("handshake")&&!r.has("usbInputCurrent")&&!r.has("usbInputWatts"));
        put(PROC+"enable_tx","enable");put(PROC+"tx_power","3750");
        check(!sample().has("wirelessTxMw")&&sample().has("usbInputVoltage"));
        put(PROC+"enable_tx","charging");r=sample();
        check(r.getInt("wirelessTxMw")==3750&&!r.has("wirelessRx")&&!r.has("wirelessWatts"));
        put(PS+"usb/online","0");put(PROC+"enable_tx","disable");
        put(PROC+"enable_rx","1");put(PROC+"user_sleep_mode","-1");
        vote("WLS_RX_DISABLE","DEBUG_VOTER",0);
        vote("WLS_QUIET_MODE","WLS_QUIET_MODE_VOTER",0);
        check(wls.settings().getBoolean("rx")&&!wls.settings().getBoolean("quiet"));
        wls.set("quiet","1");check(wls.settings().getBoolean("quiet"));
        wls.set("quiet","0");
        wls.set("rx","0");check(!wls.settings().getBoolean("rx")&&!wls.settings().has("quiet"));
        for(String key:new String[]{"WLS_NOR_ICL","WLS_NOR_FCC","WLS_FCC"})
            check(wls.settings().getJSONObject(key).getString("disabledBy").contains("WLS_RX_DISABLE"));
        wls.set("rx","1");
        check(writes==4);
        denied("tx","1");denied("rx","2");check(writes==4);
        ignore=true;denied("rx","0");ignore=false;
        Files.delete(status("WLS_QUIET_MODE"));
        wls.set("quiet","1");check(wls.settings().getBoolean("quiet"));
        put(PROC+"enable_tx","enable");denied("rx","0");denied("quiet","0");
        put(PROC+"enable_tx","disable");put(RX+"online","0");
        check(!sample().has("wirelessRx")&&!wls.settings().has("quiet"));
        put(PS+"usb/online","1");
        r=sample();
        check(r.has("usbInputVoltage")&&!r.has("wirelessMa")&&r.getDouble("usbInputWatts")==14.4);
        put(PS+"usb/online","0");
        vote("WLS_RX_DISABLE","DEBUG_FORCE_CLIENT",1);
        denied("rx","0");
        check(wls.settings().getString("rxReason").equals("DEBUG_FORCE_CLIENT"));
        String tree="proc/device-tree/soc/coil@2/";
        put(tree+"compatible","vendor,test\0oplus,chg_wls\0");
        Path file=put(tree+"silicon/cool-down-epp","");
        Files.write(file,ByteBuffer.allocate(12).putInt(0).putInt(700).putInt(1000).array());
        put(tree+"silicon/cool-down-bpp","bad");
        JSONObject tables=wls.cooling("silicon");
        check(tables.length()==1&&tables.getJSONArray("epp").getInt(1)==700);
        put(tree+"status","disabled\0");check(wls.cooling("silicon")==null);
        put(PS+"coil/type","Wireless");put(PS+"coil/online","1");
        check(new WirelessCharging(root).receiving());
    }
    public static void main(String[] args)throws Exception{
        Path root=Files.createTempDirectory("acol-wls-");
        try{new WirelessChargingTest(root).run();}
        finally{try(var paths=Files.walk(root)){
            for(Path path:paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new))Files.delete(path);
        }}
        System.out.println("Wireless: discovery, units, tiers, limits, TX, controls and DT passed");
    }
}
