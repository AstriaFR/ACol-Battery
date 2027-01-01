package cn.astriafr.acobattery.daemon;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** Use the current temperature region's highest-SOC curve at any charge level. */
final class ProtocolVoltageCurve {
    private static final int NONE=Integer.MAX_VALUE;
    private static final int MARGIN_MV=15;
    // Driver temperature enums in order. V2 adds LITTLE_COOL_HIGH before NORMAL_LOW.
    private static final String[] V1={"little_cold","cool","little_cool","normal_low","normal_high","warm"};
    private static final String[] V2={"little_cold","cool","little_cool","little_cool_high","normal_low","normal_high","warm"};
    final OplusVotes.Node protocol;
    private final Profile original,third;

    private static final class Profile {
        final int sensor;
        final int[] temperatures,ceilings;
        Profile(int sensor,int[] temperatures,Path row,String[] regions){
            this.sensor=sensor;
            this.temperatures=temperatures;
            ceilings=new int[regions.length];
            for(int i=0;i<regions.length;i++)
                ceilings[i]=readCeiling(row.resolve("strategy_temp_"+regions[i]));
        }
        int ceiling(Integer battery,Integer shell){
            Integer temp=sensor==0?battery:shell;
            if(temp==null||temp<temperatures[0])return NONE;
            for(int i=0;i<ceilings.length;i++)if(temp<temperatures[i+1])return ceilings[i];
            return NONE;
        }
    }

    ProtocolVoltageCurve(Path root,OplusVotes.Node protocol,String batteryType){
        this.protocol=protocol;
        String prefix=protocol==OplusVotes.Node.PPS_CURR?"pps_charge_":"ufcs_charge_";
        Path node=root;
        if(batteryType!=null&&batteryType.matches("[a-zA-Z0-9_-]+")){
            Path specific=root.resolve(batteryType);
            if(!Files.notExists(specific))node=specific;
        }
        String strategy=BatteryService.read(node.resolve("oplus,curve_strategy_name").toString());
        String[] regions="pps_ufcs_curve_v2".equals(strategy)?V2:"pps_ufcs_curve".equals(strategy)?V1:null;
        original=profile(node.resolve(prefix+"oplus_strategy"),regions);
        third=profile(node.resolve(prefix+"third_strategy"),regions);
    }

    private static int[] cells(Path file)throws IOException{
        ByteBuffer bytes=ByteBuffer.wrap(Files.readAllBytes(file));
        if(bytes.remaining()==0||bytes.remaining()%4!=0)throw new IOException("Invalid voltage curve");
        int[] result=new int[bytes.remaining()/4];
        bytes.asIntBuffer().get(result);
        return result;
    }

    private static boolean increasing(int[] values){
        for(int i=1;i<values.length;i++)if(values[i]<=values[i-1])return false;
        return true;
    }

    // The UFCS LCF table ends at warm entry, whereas PPS also lists the hot limit.
    static Integer warmBoundary(Path soc,OplusVotes.Node protocol,String batteryType){
        boolean pps=protocol==OplusVotes.Node.PPS_CURR;
        if(!pps&&protocol!=OplusVotes.Node.UFCS_CURR)return null;
        Path root=soc.resolve(pps?"oplus,pps_charge":"oplus,ufcs_charge");
        if(batteryType!=null&&batteryType.matches("[a-zA-Z0-9_-]+")){
            Path specific=root.resolve(batteryType);
            try{
                if(!Files.notExists(specific.resolve(warmProperty(pps))))root=specific;
            }catch(SecurityException unavailable){return null;}
        }
        return warmBoundaryAt(root,pps);
    }

    private static String warmProperty(boolean pps){
        return pps?"oplus,pps_charge_strategy_temp":"ufcs_oplus_lcf_strategy/oplus,temp_range";
    }

    static Integer warmBoundaryAt(Path root,boolean pps){
        try{
            Path file=root.resolve(warmProperty(pps));
            int[] edges=cells(file);
            if(edges.length<3||!increasing(edges)||edges[0]<-400||edges[edges.length-1]>1250)return null;
            int warm=edges[edges.length-(pps?2:1)];
            return warm>0?warm:null;
        }catch(IOException|SecurityException unavailable){return null;}
    }

    static Integer warmBoundary(OplusVotes.Node protocol,String batteryType){
        return warmBoundary(Paths.get("/sys/firmware/devicetree/base/soc"),protocol,batteryType);
    }

    private static Profile profile(Path dir,String[] regions){
        if(regions==null)return null;
        try{
            int[] temperatures=cells(dir.resolve("oplus,temp_range"));
            if(temperatures.length!=regions.length+1||!increasing(temperatures))return null;
            Path type=dir.resolve("oplus,temp_type");
            // Both vendor curve versions default to shell temperature when temp_type is absent.
            int[] sensor=Files.notExists(type)?new int[]{1}:cells(type);
            if(sensor.length!=1||(sensor[0]!=0&&sensor[0]!=1))return null;
            return new Profile(sensor[0],temperatures,dir.resolve("strategy_soc_range_high"),regions);
        }catch(IOException|SecurityException unavailable){return null;}
    }

    // A missing or malformed curve only disables the ceiling for its own region.
    static int stockTail(Path file){
        int mv=readCeiling(file);
        return mv==NONE?0:mv+MARGIN_MV;
    }

    private static int readCeiling(Path file){
        try{
            int[] curve=cells(file);
            // Five cells per step: VBUS, VBAT, IBUS, flags, time. Bit zero marks the last gear.
            int last=curve.length-5;
            if(curve.length%5!=0||(curve[last+3]&1)==0)return NONE;
            int tail=curve[last+1];
            if(tail<3500||tail>4800||curve[last]<=0||curve[last+2]<=0)return NONE;
            return tail-MARGIN_MV;
        }catch(IOException|SecurityException unavailable){return NONE;}
    }

    int ceiling(String adapter,Integer battery,Integer shell){
        int a=original==null?NONE:original.ceiling(battery,shell);
        int b=third==null?NONE:third.ceiling(battery,shell);
        // ppschg_ing uses opposite original/third-party ordering for UFCS.
        boolean pps=protocol==OplusVotes.Node.PPS_CURR;
        if((pps?"1":"4").equals(adapter))return a;
        if((pps?"2":"3").equals(adapter))return b;
        if(adapter!=null&&!adapter.isEmpty())return NONE;
        return a==b?a:NONE;
    }
}
