package cn.astriafr.acobattery.daemon;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Keep receiver measurements, transmitter state and charge policy separate. */
final class WirelessCharging {
    static final String ACTION="set_wireless";
    private static final String RX="WLS_RX_DISABLE", QUIET="WLS_QUIET_MODE", FAST_OFF="WLS_FASTCHG_DISABLE";
    private static final OplusVotes.Node[] CURRENTS={OplusVotes.Node.WLS_NOR_ICL,OplusVotes.Node.WLS_NOR_FCC,OplusVotes.Node.WLS_FCC};
    private static final String[] MODES={"bpp","epp","epp-plus","airvooc","airsvooc"};
    private static final String[] TYPES={"无线充电","Qi BPP","Qi EPP","Qi EPP+","AIRVOOC","AIRSUPERVOOC","无线快充 PD_65W"};
    private static final Pattern TYPE=Pattern.compile("(?:^|,)\\s*wls_type=(\\d{1,2})(?:,|$)");
    private final Path root,psy,proc,oplus;
    private final OplusVotes.Writer writer;
    WirelessCharging(Path root){this(root,OplusVotes::write);}
    WirelessCharging(Path root,OplusVotes.Writer writer){
        this.root=root;this.writer=writer;
        psy=root.resolve("sys/class/power_supply");
        proc=root.resolve("proc/wireless");
        oplus=root.resolve("sys/class/oplus_chg");
    }
    private static String read(Path file){return BatteryService.read(file.toString());}
    private static int number(Path file){
        Integer n=BatteryService.integer(read(file));
        return n==null?-1:n;
    }

    // Probe the usual names directly. Cache the less common type=Wireless paths.
    private final List<Path> extra=new ArrayList<>();
    private long rescan;
    private synchronized Path supply(boolean active){
        long now=System.nanoTime();
        if(rescan==0||now>=rescan){
            extra.clear();
            File[] files=psy.toFile().listFiles();
            if(files!=null)for(File f:files){
                if(PowerInputs.wireless(f.getName(),""))continue;
                if(PowerInputs.wireless(f.getName(),read(f.toPath().resolve("type"))))extra.add(f.toPath());
            }
            rescan=now+30000000000L;
        }
        List<Path> paths=new ArrayList<>(Arrays.asList(psy.resolve("wireless"),psy.resolve("wls")));
        paths.addAll(extra);
        Path selected=null;
        for(Path path:paths){
            if(!Files.isDirectory(path)||"Device".equalsIgnoreCase(read(path.resolve("scope"))))continue;
            Boolean online=PowerInputs.parseOnline(read(path.resolve("online")));
            if(online==null||active&&!online)continue;
            if(!active)return path;
            if(selected!=null){
                try{if(!Files.isSameFile(selected,path))return null;}
                catch(IOException ignored){return null;}
            }
            selected=path;
        }
        return selected;
    }

    private static final class Vote {
        int value=-1;
        String winner="";
        final Set<String> active=new LinkedHashSet<>();
        boolean valid;
        Vote(String status){
            Matcher effective=OplusVotes.EFFECTIVE.matcher(status);
            if(!effective.find())return;
            winner=effective.group(1);
            Integer n=BatteryService.integer(effective.group(2));
            if(n==null)return;
            valid=true;
            if(n>=0)value=n;
            Matcher client=OplusVotes.CURRENT_CLIENT.matcher(status);
            while(client.find())if("1".equals(client.group(2)))active.add(client.group(1));
        }
        String sources(){
            if(value!=1)return "";
            if("DEBUG_FORCE_CLIENT".equals(winner))return winner;
            return active.isEmpty()?winner:String.join(", ",active);
        }
    }
    private Path status(String name){return root.resolve("proc/oplus-votable").resolve(name).resolve("status");}
    private Vote vote(String name){return new Vote(read(status(name)));}
    private String tx(){
        Path file=proc.resolve("enable_tx");
        return Files.notExists(file)?"disable":read(file);
    }
    private static boolean transmitting(String tx){return "charging".equals(tx)||"enable".equals(tx);}
    private boolean holding(Path path){
        return number(oplus.resolve("wireless/status_keep"))>0||number(path.resolve("present"))==0;
    }
    private int type(){
        Matcher m=TYPE.matcher(read(oplus.resolve("wireless/wls_debug_info")));
        if(m.find())return Integer.parseInt(m.group(1));
        // usb/fast_chg_type is also populated by the WLS topic on these devices.
        int subtype=number(oplus.resolve("usb/fast_chg_type"));
        if(subtype==1)return 4;
        if(subtype==2)return 5;
        return 0;
    }
    private boolean fastHint(){
        int icon=number(oplus.resolve("common/protocol_type"));
        return icon==1||icon==2||number(oplus.resolve("battery/fast_charge"))==1;
    }
    int tierMw(){
        int mw=number(oplus.resolve("common/adapter_power"));
        return mw>=100&&mw<=300000?mw:0;
    }
    JSONObject tier()throws JSONException{
        int mw=tierMw();
        return mw>0?new JSONObject().put("source","wireless").put("mw",mw):null;
    }

    static final class Link {
        static final Link HOLD=new Link(-1,"无线连接保持"), OVERLAP=new Link(-1,"有线 / 无线接入"), TX=new Link(-1,"—");
        final int type;
        final String protocol;
        private Link(int type,String protocol){this.type=type;this.protocol=protocol;}
        boolean receiving(){return type>=0;}
    }

    // Some receivers publish the tier before the actual protocol name.
    static boolean moreSpecific(String next,String previous){
        if(!TYPES[0].equals(previous)&&!"无线快充".equals(previous))return false;
        for(int i=1;i<TYPES.length;i++)if(TYPES[i].equals(next))return true;
        return false;
    }

    // A null link leaves the wired path in charge. Transitional states are live-only.
    private Link link(Path path,boolean usb){
        boolean keep=holding(path);
        if(keep)return usb?null:Link.HOLD;
        int type=type();
        if(type==7)return usb?null:Link.TX;
        if(usb)return number(path.resolve("voltage_now"))>0&&number(path.resolve("current_now"))>0
            ?Link.OVERLAP:null;
        return new Link(type,type>0&&type<TYPES.length?TYPES[type]:fastHint()?"无线快充":TYPES[0]);
    }

    Link recordLink(boolean wiredOffline){
        Path path=supply(true);
        if(path==null)return null;
        boolean usb=!wiredOffline&&Boolean.TRUE.equals(PowerInputs.parseOnline(read(psy.resolve("usb/online"))));
        if(transmitting(tx()))return usb?null:Link.TX;
        return link(path,usb);
    }

    // A true return consumes the adapter stream. Never recycle a USB cache for RX.
    boolean append(JSONObject r,Boolean usb,boolean wiredOffline,boolean details)throws JSONException{
        String tx=tx();
        if(transmitting(tx)){
            if(details){
                r.put("wirelessTx",tx);
                int mw="charging".equals(tx)?number(proc.resolve("tx_power")):0;
                if(mw>0&&mw<=300000)r.put("wirelessTxMw",mw);
            }
            return false;
        }
        Path path=supply(true);
        if(path==null)return false;
        Link link=link(path,Boolean.TRUE.equals(usb)&&!wiredOffline);
        if(link==null)return false;
        if(link==Link.OVERLAP){
            r.put("wirelessOverlap",true);
            return true;
        }
        if(link==Link.HOLD){
            r.put("wirelessRx",true).put("wirelessHolding",true);
            return true;
        }
        if(link==Link.TX){
            if(details)r.put("wirelessTx","enable");
            return true;
        }
        r.put("wirelessRx",true);
        r.put("chargingProtocol",link.protocol).put("wirelessProtocol",link.protocol);
        r.put("handshake",tier());
        if(details){
            measurements(r,path);
            limits(r,link.type);
        }
        return true;
    }

    private static void measurements(JSONObject r,Path path)throws JSONException{
        int v=number(path.resolve("voltage_now")),i=number(path.resolve("current_now"));
        // GKI returns mV/mA directly. Other providers follow the power_supply micro units.
        // Use the voltage of this same supply for both conversions even at very low IOUT.
        int scale=v>=2500&&v<=50000?1:v>=2500000&&v<=50000000?1000:0;
        if(scale==0)return;
        double mv=v/(double)scale,ma=i/(double)scale;
        r.put("wirelessMv",mv);
        if(i<0||ma>15000)return;
        r.put("wirelessMa",ma).put("wirelessWatts",mv*ma/1000000.0);
    }
    private void limits(JSONObject r,int type)throws JSONException{
        Vote fast=vote("WLS_FCC"),input=vote("WLS_NOR_ICL");
        boolean normal=type>=1&&type<=3;
        boolean fastVotes=fast.active.contains("MAX_VOTER")&&fast.active.contains("FCC_VOTER")&&!fast.active.contains("EXIT_VOTER");
        boolean fastActive=!normal&&fastVotes&&fast.value>0&&vote(FAST_OFF).value==0;
        if(fastActive){
            r.put("targetInputCurrent",fast.value).put("targetInputCurrentSource","WLS_FCC");
        }else if(normal||input.value>0&&vote("WLS_NOR_INPUT_DISABLE").value==0&&
            (!fastVotes||vote(FAST_OFF).value==1)){
            if(input.value>=0)r.put("targetInputCurrent",input.value).put("targetInputCurrentSource","WLS_NOR_ICL");
            Vote battery=vote("WLS_NOR_FCC");
            if(battery.value>=0)r.put("batteryCurrentLimit",battery.value);
        }
    }

    private boolean supported(){
        // configfs creates its wireless directory even without RX hardware.
        return supply(false)!=null||Files.isReadable(proc.resolve("enable_rx"))&&vote(RX).valid;
    }
    private boolean quietCapable(){
        Path path=supply(true);
        if(path==null||holding(path)||Boolean.TRUE.equals(PowerInputs.parseOnline(read(psy.resolve("usb/online")))))return false;
        int type=type();
        return type>=4&&type<=6;
    }
    private static boolean bit(int v){return v==0||v==1;}
    private static boolean editable(Path control,Vote vote){
        return vote.valid&&bit(vote.value)&&!"DEBUG_FORCE_CLIENT".equals(vote.winner)&&Files.isWritable(control);
    }
    synchronized void applyCurrent(OplusVotes.Node node,Integer value,OplusVotes.Writer write)throws IOException{
        if(!node.wirelessCurrent()||value!=null&&!supported())throw new IOException("无线充电接口不可用。");
        OplusVotes.applyOverride(status(node.name()).getParent(),value,write);
    }
    synchronized JSONObject settings()throws JSONException{
        if(!supported())return null;
        JSONObject out=new JSONObject();
        Vote rx=vote(RX),quiet=vote(QUIET),off=vote(FAST_OFF);
        for(OplusVotes.Node node:CURRENTS){
            String key=node.name();
            Vote vote=vote(key);
            if(!vote.valid)continue;
            JSONObject data=new JSONObject().put("max",node.maximum);
            if(vote.value>=0)data.put("ma",vote.value).put("effective",vote.value);
            OplusVotes.describeForce(node,status(key).getParent(),data);
            if(!"none".equals(vote.winner))data.put("source",vote.winner);
            String gate="WLS_FCC".equals(key)?FAST_OFF:"WLS_NOR_ICL".equals(key)?"WLS_NOR_INPUT_DISABLE":"WLS_NOR_OUT_DISABLE";
            Vote block=rx.value==1?rx:FAST_OFF.equals(gate)?off:vote(gate);
            if(block.value==1)data.put("disabledBy",(block==rx?RX:gate)+" · "+block.sources());
            out.put(key,data);
        }
        if(rx.value==1)out.put("rxReason",rx.sources());
        if(off.value==1)out.put("fastReason",off.sources());
        if(!"disable".equals(tx()))return out.length()>0?out:null;
        Path enable=proc.resolve("enable_rx"),sleep=proc.resolve("user_sleep_mode");
        int allowed=number(enable);
        if(bit(allowed)&&editable(enable,rx)&&rx.active.contains("DEBUG_VOTER")==(allowed==0))
            out.put("rx",allowed==1);
        // Older drivers apply user_sleep_mode directly, without a quiet-mode votable.
        boolean direct=Files.notExists(status(QUIET))&&rx.valid&&Files.isWritable(sleep);
        if(allowed!=0&&rx.value!=1&&(direct||editable(sleep,quiet))&&quietCapable()){
            String requested=read(sleep);
            boolean on="1".equals(requested);
            if((on||"0".equals(requested)||"-1".equals(requested))&&
                (direct||quiet.active.contains("WLS_QUIET_MODE_VOTER")==on))out.put("quiet",on);
        }
        return out.length()>0?out:null;
    }
    static boolean command(String key,String value){
        return ("rx".equals(key)||"quiet".equals(key))&&("0".equals(value)||"1".equals(value));
    }
    synchronized void set(String key,String value)throws IOException,JSONException{
        if(!command(key,value))throw new IOException("无线充电参数无效");
        JSONObject before=settings();
        if(before==null||!before.has(key))throw new IOException("无线充电状态已变化");
        boolean desired="1".equals(value);
        if(before.getBoolean(key)==desired)return;
        boolean rx="rx".equals(key);
        Path control=proc.resolve(rx?"enable_rx":"user_sleep_mode");
        boolean direct=!rx&&Files.notExists(status(QUIET));
        writer.write(control,value);
        if(!value.equals(read(control)))throw new IOException("无线充电设置未生效");
        if(direct)return;
        Vote vote=vote(rx?RX:QUIET);
        boolean asserted=rx?!desired:desired;
        if(!vote.valid||!bit(vote.value)||
            vote.active.contains(rx?"DEBUG_VOTER":"WLS_QUIET_MODE_VOTER")!=asserted||
            asserted&&vote.value!=1)
            throw new IOException("无线充电设置未生效");
        if(!asserted&&vote.value==1)
            throw new IOException(rx?"无线接收仍受其他投票限制":"其他投票仍在请求静音");
    }

    // Only invoked when opening the temperature table. Match compatible, not a board-specific path.
    private static Path findNode(Path parent,int depth){
        File[] children=parent.toFile().listFiles(File::isDirectory);
        if(children==null)return null;
        List<Path> nested=new ArrayList<>();
        for(File child:children){
            Path dir=child.toPath();
            if(Files.isSymbolicLink(dir))continue;
            String status=read(dir.resolve("status"));
            if(!status.isEmpty()&&!"okay".equals(status)&&!"ok".equals(status))continue;
            if(Arrays.asList(read(dir.resolve("compatible")).split("\0")).contains("oplus,chg_wls"))return dir;
            if(depth>0)nested.add(dir);
        }
        for(Path dir:nested){
            Path found=findNode(dir,depth-1);
            if(found!=null)return found;
        }
        return null;
    }
    JSONObject cooling(String battery)throws JSONException{
        if(!supported()||!Files.isReadable(status("WLS_NOR_ICL"))&&!Files.isReadable(status("WLS_FCC")))return null;
        for(String mount:new String[]{"proc/device-tree","sys/firmware/devicetree/base"}){
            Path tree=root.resolve(mount);
            if(!Files.isDirectory(tree))continue;
            Path node=findNode(tree.resolve("soc"),0);
            if(node==null)node=findNode(tree,3);
            if(node==null)continue;
            if(battery!=null&&battery.matches("[a-zA-Z0-9_-]+")&&Files.isDirectory(node.resolve(battery)))node=node.resolve(battery);
            JSONObject result=new JSONObject();
            for(String mode:MODES){
                try{
                    byte[] bytes=Files.readAllBytes(node.resolve("cool-down-"+mode));
                    if(bytes.length<8||bytes.length%4!=0||bytes.length>32*4)continue;
                    ByteBuffer b=ByteBuffer.wrap(bytes);
                    JSONArray table=new JSONArray();
                    while(b.hasRemaining())table.put(b.getInt());
                    result.put(mode,table);
                }catch(IOException ignored){}
            }
            if(result.length()>0)return result;
        }
        return null;
    }
}
