package cn.astriafr.acobattery.daemon;

import java.io.DataInputStream;
import java.io.IOException;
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
    private static final Pattern EFFECTIVE=Pattern.compile(
        "^(\\w+): effective=(\\S+) type=(\\w+) v=(-?\\d{1,9})[ \\t]*$",Pattern.MULTILINE);
    static final int MAX_DRIVER_CURRENT=30000;
    private static final int MAX_VBUS_MV=50000;

    final String issue;
    final int cells;
    private final EnumSet<Node> protocols;
    private ChargingCompatibility(String issue,int cells,EnumSet<Node> protocols){
        this.issue=issue;
        this.cells=cells;
        this.protocols=protocols;
    }

    static ChargingCompatibility unavailable(String issue){
        return new ChargingCompatibility(issue,0,EnumSet.noneOf(Node.class));
    }

    // A single big-endian cell. Do not infer AP support from VOOC_CURR or a boolean property.
    static boolean apVoocPhy(Path... roots){
        int mode=voocPhy(roots);
        return mode==2||mode==3;
    }

    static int voocPhy(Path... roots){
        for(Path root:roots)for(String name:new String[]{"soc/oplus,vooc","oplus,vooc","soc/oplus_chg/oplus,vooc"}){
            Path dir=root.resolve(name);
            try(DataInputStream in=new DataInputStream(Files.newInputStream(dir.resolve("oplus,voocphy_support")))){
                int mode=in.readInt();
                if(in.read()!=-1||mode<1||mode>3)return 0;
                for(Path p=dir;!p.equals(root);p=p.getParent()){
                    Path status=p.resolve("status");
                    if(Files.notExists(status))continue;
                    String value=OplusVotes.read(status);
                    if(!"okay".equals(value)&&!"ok".equals(value))return 0;
                }
                return mode;
            }catch(java.nio.file.NoSuchFileException missing){/* Try another path. */}
            catch(IOException|SecurityException unreadable){return 0;}
        }
        return 0;
    }

    static ChargingCompatibility probe(boolean watched){
        if(!watched)return unavailable("充电保护监护不可用");
        if(!AccelerationVotes.thermalPauseAvailable()||!canReadPause()||
            !voteInRange(Node.CHG_DISABLE.directory,"CHG_DISABLE","Set_any",1,false))
            return unavailable("暂停充电接口缺失或不兼容");

        EnumSet<Node> protocols=EnumSet.noneOf(Node.class);
        boolean ap=apVoocPhy(Paths.get("/sys/firmware/devicetree/base"),Paths.get("/proc/device-tree"));
        for(Node node:PROTOCOLS){
            if(node==Node.VOOC_CURR&&!ap)continue;
            Path disable=protocolVote(node,"_DISABLE"),notAllow=protocolVote(node,"_NOT_ALLOW");
            if(canForce(node,MAX_DRIVER_CURRENT)&&voteInRange(node.directory,node.name(),"Min",MAX_DRIVER_CURRENT,true)&&
                voteInRange(disable,disable.getFileName().toString(),"Set_any",1,false)&&
                (Files.notExists(notAllow)||voteInRange(notAllow,notAllow.getFileName().toString(),"Min",1,true)||
                    voteInRange(notAllow,notAllow.getFileName().toString(),"Max",1,false)||
                    voteInRange(notAllow,notAllow.getFileName().toString(),"Set_any",1,false)))protocols.add(node);
        }
        if(protocols.isEmpty()&&(!canForce(Node.COOL_DOWN,Node.COOL_DOWN.maximum)||
            !Files.isReadable(Node.COOL_DOWN.directory.resolve("status"))))
            return unavailable("未找到兼容的快充协议或降温档位接口");

        int cells=BatteryService.detectCellCount();
        return new ChargingCompatibility("",cells,protocols);
    }

    boolean supports(Node node){return protocols.contains(node);}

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

}
