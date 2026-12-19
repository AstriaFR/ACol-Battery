package cn.astriafr.acobattery.daemon;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Per-cell software limits. A zero preference follows the device's current default. */
final class AdapterVoltage {
    enum Group {
        ORIGINAL, THIRD_PARTY, UNKNOWN;

        int maxCurrent(int original,int thirdParty){
            return this==ORIGINAL?original:thirdParty;
        }
    }

    static Group group(Integer chargeType,String ppschgIng){
        if(chargeType==null)return Group.UNKNOWN;
        switch(chargeType){
            case 8:return Group.THIRD_PARTY;
            case 14:return Group.ORIGINAL;
            case 15:return "4".equals(ppschgIng)?Group.ORIGINAL:Group.THIRD_PARTY;
            default:return Group.UNKNOWN;
        }
    }

    private static final int MIN_MV=4400, NORMAL_HEADROOM_MV=20, LEGACY_STEP_MV=10;
    final int min=MIN_MV,max,defaultMv;

    private AdapterVoltage(int max,int defaultMv){
        this.max=max;
        this.defaultMv=defaultMv;
    }

    static AdapterVoltage read(Path directory,Group group){
        if(group==Group.UNKNOWN)throw new IllegalArgumentException();
        boolean original=group==Group.ORIGINAL;
        int ceiling=original?4610:4550;
        String node="oplus,ufcs_full_normal_sw_vbat"+(original?"":"_third");
        // Device-tree cells are unsigned big-endian u32. Reject arrays and non-cell values.
        try(DataInputStream in=new DataInputStream(Files.newInputStream(directory.resolve(node)))){
            int mv=in.readInt();
            if(in.read()==-1&&mv>=MIN_MV){
                if(mv>ceiling)return new AdapterVoltage(ceiling,original?4540:4470);
                int floor=original?4530:4460;
                int max=mv<floor?floor:Math.min(ceiling,mv+NORMAL_HEADROOM_MV);
                return new AdapterVoltage(max,mv);
            }
        }catch(IOException|SecurityException ignored){}
        // Missing or unusable data has a lower ceiling than an explicit over-limit reading.
        return original?new AdapterVoltage(4570,4530):new AdapterVoltage(4500,4460);
    }

    boolean accepts(int mv){
        return mv>=min&&mv<=max;
    }

    int resolve(int preference){
        if(preference==0||preference==defaultMv)return defaultMv;
        return Math.max(min,Math.min(max,preference));
    }

    static int restore(Integer saved,Group group,boolean legacy){
        if(saved==null||saved==0)return 0;
        if(legacy){
            int previousDefault=group==Group.ORIGINAL?4570:4500;
            if(saved==previousDefault||saved<MIN_MV||saved>previousDefault+10||saved%LEGACY_STEP_MV!=0)return 0;
        }
        return saved>=3400&&saved<=4800?saved:0;
    }
}
