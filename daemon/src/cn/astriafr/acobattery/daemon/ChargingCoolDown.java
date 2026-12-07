package cn.astriafr.acobattery.daemon;

import java.io.IOException;
import java.util.function.Consumer;

/** Holds the cooldown level at zero while charging acceleration is enabled. */
final class ChargingCoolDown {
    static final String KEY="charge_thermal_cooldown_force_v1";

    private final String boot;
    private final Consumer<String> save;
    private volatile Integer previousForce;
    private String status="";

    ChargingCoolDown(String boot,String saved,Consumer<String> save){
        this.boot=boot;
        this.save=save;
        previousForce=readPreviousForce(saved,boot);
    }

    static Integer readPreviousForce(String saved,String boot){
        String[] parts=saved.split(":",-1);
        if(!Core.sameBoot(parts[0],boot))return null;
        if(parts.length==1)return -1;
        Integer previous=parts.length==2?BatteryService.integer(parts[1]):null;
        return previous!=null&&previous>=-1&&previous<=OplusVotes.Node.COOL_DOWN.maximum?previous:null;
    }

    boolean owned(){return previousForce!=null;}
    String status(){return status;}

    private void remember(Integer previous){
        save.accept(previous==null?"":boot+":"+previous);
        previousForce=previous;
    }

    void engage(){
        try{
            int forced=OplusVotes.readForceValue(OplusVotes.Node.COOL_DOWN);
            if(!owned()&&forced>OplusVotes.Node.COOL_DOWN.maximum)throw new IOException("无法保存原降温档位。");
            if(owned()||forced!=0||!Long.valueOf(0).equals(OplusVotes.readEffectiveValue(OplusVotes.Node.COOL_DOWN))){
                if(!owned())remember(forced);
                OplusVotes.restoreIfChanged(OplusVotes.Node.COOL_DOWN,0,null);
            }
            status="普通降温档已强制为 0";
        }catch(IOException|RuntimeException failure){
            status="普通降温档覆盖未生效";
        }
    }

    void restore(){
        status="";
        if(!owned())return;
        try{
            OplusVotes.Node node=OplusVotes.Node.COOL_DOWN;
            int current=OplusVotes.readForceValue(node);
            if(current<=0&&current!=previousForce)OplusVotes.apply(node,previousForce<0?null:previousForce,null);
            remember(null);
        }catch(IOException|RuntimeException failure){status="等待解除普通降温档覆盖";}
    }
}
