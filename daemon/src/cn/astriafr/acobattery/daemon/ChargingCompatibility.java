package cn.astriafr.acobattery.daemon;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.EnumSet;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static cn.astriafr.acobattery.daemon.OplusVotes.Node;

/** Read-only preflight for the OPLUS driver contract used by charging acceleration. */
final class ChargingCompatibility {
    static final String COMMON="/sys/class/oplus_chg/common/";
    static final String USB=BatteryService.PS+"usb/";
    static final Node[] PROTOCOLS={Node.UFCS_CURR,Node.PPS_CURR,Node.VOOC_CURR};
    private static final Path COMM_SPEC=Paths.get("/proc/device-tree/soc/oplus,comm");
    private static final Pattern EFFECTIVE=Pattern.compile(
        "^(\\w+): effective=(\\S+) type=(\\w+) v=(-?\\d{1,9})[ \\t]*$",Pattern.MULTILINE);
    static final int MAX_DRIVER_CURRENT=30000;
    private static final int MAX_POWER_MW=300000;
    private static final int MAX_VBUS_MV=50000;

    final String issue;
    final int cells;
    private final EnumSet<Node> protocols;
    private final ChargingCurrentControl.VoltageLimits standard,pps;

    private ChargingCompatibility(String issue,int cells,EnumSet<Node> protocols,int ceiling){
        this.issue=issue;
        this.cells=cells;
        this.protocols=protocols;
        standard=ChargingCurrentControl.VoltageLimits.STANDARD.cappedAt(ceiling);
        pps=ChargingCurrentControl.VoltageLimits.PPS.cappedAt(ceiling);
    }

    static ChargingCompatibility unavailable(String issue){
        return new ChargingCompatibility(issue,0,EnumSet.noneOf(Node.class),ChargingCurrentControl.VoltageLimits.STANDARD.pauseMv);
    }

    static ChargingCompatibility probe(boolean watched){
        if(!watched)return unavailable("充电保护监护不可用");
        if(!AccelerationVotes.thermalPauseAvailable()||!canReadPause()||
            !voteInRange(Node.CHG_DISABLE.directory,"CHG_DISABLE","Set_any",1,false))
            return unavailable("暂停充电接口缺失或不兼容");
        if(!canForce(Node.COOL_DOWN,Node.COOL_DOWN.maximum)||
            !voteInRange(Node.COOL_DOWN.directory,"COOL_DOWN","Max",Node.COOL_DOWN.maximum,false)&&
            !voteInRange(Node.COOL_DOWN.directory,"COOL_DOWN","Min",Node.COOL_DOWN.maximum,false))
            return unavailable("降温档位接口缺失或读数异常");

        EnumSet<Node> protocols=EnumSet.noneOf(Node.class);
        for(Node node:PROTOCOLS){
            Path disable=protocolVote(node,"_DISABLE"),notAllow=protocolVote(node,"_NOT_ALLOW");
            if(canForce(node,MAX_DRIVER_CURRENT)&&voteInRange(node.directory,node.name(),"Min",MAX_DRIVER_CURRENT,true)&&
                voteInRange(disable,disable.getFileName().toString(),"Set_any",1,false)&&
                (Files.notExists(notAllow)||voteInRange(notAllow,notAllow.getFileName().toString(),"Min",1,true)||
                    voteInRange(notAllow,notAllow.getFileName().toString(),"Max",1,false)||
                    voteInRange(notAllow,notAllow.getFileName().toString(),"Set_any",1,false)))protocols.add(node);
        }
        if(protocols.isEmpty())return unavailable("未找到兼容的快充协议电流接口");

        int cells=BatteryService.detectCellCount();
        int ceiling=voltageCeiling(cells);
        return ceiling>0?new ChargingCompatibility("",cells,protocols,ceiling):unavailable("无法确认单芯充电电压规格");
    }

    boolean supports(Node node){return protocols.contains(node);}

    ChargingCurrentControl.VoltageLimits limits(boolean usePps){return usePps?pps:standard;}

    private static boolean canReadPause(){
        try{OplusVotes.readSwitch(OplusVotes.CHARGING_ENABLE);return true;}
        catch(IOException unreadable){return false;}
    }

    private static boolean canForce(Node node,int maximum){
        Path active=node.directory.resolve("force_active"),value=node.directory.resolve("force_val");
        if(!Files.isWritable(active)||!Files.isWritable(value))return false;
        try{
            boolean forced=OplusVotes.readSwitch(active);
            Integer setting=BatteryService.integer(OplusVotes.read(value));
            return setting!=null&&setting<=maximum&&(setting>=0||!forced&&setting==-22);
        }catch(IOException unreadable){return false;}
    }

    private static boolean voteInRange(Path directory,String node,String type,int maximum,boolean emptyMin){
        try{
            Matcher effective=EFFECTIVE.matcher(OplusVotes.read(directory.resolve("status")));
            if(!effective.find()||!node.equals(effective.group(1))||!type.equals(effective.group(3)))return false;
            int value=Integer.parseInt(effective.group(4));
            return value>=0&&value<=maximum||emptyMin&&value==-22&&"none".equals(effective.group(2));
        }catch(IOException unreadable){return false;}
    }

    static Path protocolVote(Node node,String suffix){
        String name=node.name();
        return node.directory.resolveSibling(name.substring(0,name.length()-5)+suffix);
    }

    static Integer power(String name){
        Integer value=BatteryService.integer(BatteryService.read(COMMON+name));
        return value!=null&&(value==-22||value>=0&&value<=MAX_POWER_MW)?value:null;
    }

    static double inputMv(Map<String,String> log){
        double usb=BatteryService.num(BatteryService.read(USB+"voltage_now"))/1000;
        if(usb>=1000&&usb<=MAX_VBUS_MV)return usb;
        double vendor=BatteryService.num(log.get("wired_vbus_mv"));
        if(vendor>=0&&vendor<=MAX_VBUS_MV)return vendor;
        return usb>=0&&usb<1000?usb:Double.NaN;
    }

    Integer highestCell(Map<String,String> log){
        double high=BatteryService.num(log.get("vbat_mv")),low=BatteryService.num(log.get("vbat_min_mv"));
        if(Core.cellVoltage(high)&&Core.cellVoltage(low)&&Math.abs(high-low)<=600)return (int)Math.max(high,low);
        if(cells==0)return null;
        if(cells==1&&Core.cellVoltage(high))return (int)high;
        Core.Reading reading=new Core.Reading();
        reading.cellCount=cells;
        Core.applyBcc(reading,BatteryService.read(BatteryService.BAT+"bcc_parms"));
        if(Core.cellVoltage(reading.vmax))return (int)reading.vmax;
        // A pack voltage does not reveal the highest cell, even when the cell count is known.
        if(cells!=1)return null;
        double single=BatteryService.num(BatteryService.read(BatteryService.PS+"battery/voltage_now"))/1000;
        if(!Core.cellVoltage(single))single=BatteryService.num(BatteryService.alternateReading("voltage_now"))/1000;
        return Core.cellVoltage(single)?(int)single:null;
    }

    private static int voltageCeiling(int cells){
        int design=positiveMin(rating(BatteryService.read(BatteryService.PS+"battery/voltage_max_design"),cells),
            rating(BatteryService.alternateReading("voltage_max_design"),cells));
        String type=BatteryService.readBatteryType();
        Path spec=COMM_SPEC;
        if(type.matches("[A-Za-z0-9_-]+")&&Files.isDirectory(spec.resolve(type)))spec=spec.resolve(type);
        int vendor=Math.max(treeRating(spec.resolve("oplus_spec,fv-mv"),cells),
            treeRating(spec.resolve("oplus_spec,wired-ffc-fv-mv"),cells));
        int ceiling=positiveMin(design,vendor);
        int overVoltage=treeRating(spec.resolve("oplus_spec,vbatt-ov-thr-mv"),cells);
        return ceiling==0||overVoltage==0?ceiling:Math.min(ceiling,overVoltage-20);
    }

    private static int rating(String microvolts,int cells){
        Integer value=BatteryService.integer(microvolts);
        return value==null?0:rating(value/1000,cells);
    }

    private static int rating(int millivolts,int cells){
        if(cells==2&&millivolts>=8000&&millivolts<=9600)millivolts/=2;
        return millivolts>=4000&&millivolts<=4800?millivolts:0;
    }

    private static int treeRating(Path property,int cells){
        try{
            ByteBuffer data=ByteBuffer.wrap(Files.readAllBytes(property));
            if(data.remaining()%Integer.BYTES!=0||data.remaining()>9*Integer.BYTES)return 0;
            int value=0;
            while(data.hasRemaining())value=Math.max(value,rating(data.getInt(),cells));
            return value;
        }catch(IOException missing){return 0;}
    }

    private static int positiveMin(int first,int second){
        return first==0?second:second==0?first:Math.min(first,second);
    }
}
