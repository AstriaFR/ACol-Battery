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

    static final int STEP=10;
    final int min,max,defaultMv;

    private AdapterVoltage(int max,boolean fallback){
        this.max=max;
        min=max-100;
        defaultMv=fallback?max-50:max;
    }

    static AdapterVoltage read(Path directory,Group group){
        if(group==Group.UNKNOWN)throw new IllegalArgumentException();
        boolean original=group==Group.ORIGINAL;
        String node="oplus,ufcs_full_normal_sw_vbat"+(original?"":"_third");
        // Device-tree cells are unsigned big-endian u32. Reject arrays and non-cell values.
        try(DataInputStream in=new DataInputStream(Files.newInputStream(directory.resolve(node)))){
            int mv=in.readInt();
            if(in.read()==-1&&mv>=3500&&mv<=4800)return new AdapterVoltage(mv,false);
        }catch(IOException|SecurityException ignored){}
        return new AdapterVoltage(original?4570:4500,true);
    }

    boolean accepts(int mv){
        return mv>=min&&mv<=max&&(max-mv)%STEP==0;
    }

    int resolve(int preference){
        if(preference==0)return defaultMv;
        int bounded=Math.max(min,Math.min(max,preference));
        return bounded-Math.floorMod(bounded-max,STEP);
    }

    static int restore(Integer saved,Group group,boolean legacy){
        if(saved==null||saved==0)return 0;
        if(legacy){
            int previousDefault=group==Group.ORIGINAL?4570:4500;
            if(saved==previousDefault||saved<4470||saved>previousDefault+10||saved%STEP!=0)return 0;
        }
        return saved>=3400&&saved<=4800?saved:0;
    }
}
