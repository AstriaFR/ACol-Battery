package cn.astriafr.acobattery.daemon;

import java.io.IOException;
import java.util.function.Consumer;

/** Keeps enough same-boot state to undo an interrupted protocol force write. */
final class ChargingCurrentOverride {
    static final String KEY="charge_thermal_protocol_force_v1";
    private final String boot;
    private final Consumer<String> save;
    private OplusVotes.Node node;
    private int applied,pending;

    ChargingCurrentOverride(String boot,String saved,Consumer<String> save){
        this.boot=boot;this.save=save;
        String[] parts=saved.split(":",-1);
        if(parts.length!=4||!Core.sameBoot(parts[0],boot))return;
        OplusVotes.Node savedNode;
        try{savedNode=OplusVotes.Node.valueOf(parts[1]);}
        catch(IllegalArgumentException ignored){return;}
        if(savedNode!=OplusVotes.Node.UFCS_CURR&&savedNode!=OplusVotes.Node.PPS_CURR&&savedNode!=OplusVotes.Node.VOOC_CURR)return;
        Integer previous=BatteryService.integer(parts[2]),next=BatteryService.integer(parts[3]);
        if(previous==null||next==null||previous<0||next<0||previous>savedNode.maximum||next>savedNode.maximum||previous+next==0)return;
        node=savedNode;applied=previous;pending=next;
    }

    boolean owned(){return node!=null;}
    boolean owns(OplusVotes.Node active,int value){return node==active&&value>0&&(value==applied||value==pending);}
    boolean needsRelease(OplusVotes.Node active){return owned()&&(node!=active||pending>0);}
    boolean ownsNode(OplusVotes.Node active){return node==active;}

    private void remember(OplusVotes.Node active,int value,int next)throws IOException{
        try{save.accept(active==null?"":boot+":"+active.name()+":"+value+":"+next);}
        catch(RuntimeException failure){throw new IOException("充电电流接管状态保存失败。",failure);}
        node=active;applied=value;pending=next;
    }

    void apply(OplusVotes.Node active,int value,boolean effectiveMatches)throws IOException{
        int forced=OplusVotes.readForceValue(active);
        if(forced>=0&&!owns(active,forced))throw new IOException("手动电流覆盖生效，充电加速待命。");
        if(value!=applied||node!=active||forced!=value||!effectiveMatches){
            remember(active,forced>0?forced:0,value);
            OplusVotes.apply(active,value,null);
            remember(active,value,0);
        }
    }

    void release()throws IOException{
        if(!owned())return;
        int forced=OplusVotes.readForceValue(node);
        if(owns(node,forced))OplusVotes.apply(node,null,null);
        remember(null,0,0);
    }
}
