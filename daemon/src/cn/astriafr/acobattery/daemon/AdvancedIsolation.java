package cn.astriafr.acobattery.daemon;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import static cn.astriafr.acobattery.daemon.AdvancedChargePolicy.*;

/** Same bits as advanced_watchdog.h. Values 1 and 2 also describe legacy journals. */
final class AdvancedIsolation {
    static final int MMI=1,VOOC_OFF=2,UFCS_OFF=4,PPS_OFF=8;
    interface Journal { void record(int flags)throws IOException; }
    private final Path root,mmi;
    private final Journal journal;
    private int owned;

    AdvancedIsolation(Path root,Path mmi,Journal journal){
        this.root=root;this.mmi=mmi;this.journal=journal;
    }

    static int primary(int type){return type==AP?VOOC_OFF:type==UFCS?MMI:0;}
    private void record(int flags)throws IOException{
        journal.record(flags);
        owned=flags;
    }

    private void disable(String name,int bit,boolean required)throws IOException{
        Path dir=root.resolve(name),active=dir.resolve("force_active"),value=dir.resolve("force_val");
        if(!required&&(Files.notExists(active)||Files.notExists(value)))return;
        if(OplusVotes.readSwitch(active)){
            if(required)throw new IOException("VOOC 已有外部限制");
            return;
        }
        // Each intent is durable before its first write. Do not borrow another owner's force.
        record(owned|bit);
        OplusVotes.write(value,"1");
        OplusVotes.write(active,"1");
        if(!OplusVotes.readSwitch(active)||!OplusVotes.readSwitch(value))
            throw new IOException(name+" 临时禁用失败");
    }

    private void release(String name,int bit)throws IOException{
        if((owned&bit)==0)return;
        Path dir=root.resolve(name),active=dir.resolve("force_active");
        if(OplusVotes.readSwitch(active)&&OplusVotes.readSwitch(dir.resolve("force_val"))){
            OplusVotes.write(active,"0");
            if(OplusVotes.readSwitch(active))throw new IOException(name+" 临时投票待恢复");
        }
        record(owned&~bit);
    }

    void start(int type)throws IOException{
        if(owned!=0)throw new IOException("上次协议隔离待恢复");
        if(type==AP){
            disable("UFCS_DISABLE",UFCS_OFF,false);
            disable("PPS_DISABLE",PPS_OFF,false);
            disable("VOOC_DISABLE",VOOC_OFF,true);
        }else if(type==UFCS){
            disable("VOOC_DISABLE",VOOC_OFF,false);
            if(!OplusVotes.readSwitch(mmi))throw new IOException("充电已停用");
            record(owned|MMI);
            OplusVotes.write(mmi,"0");
            if(OplusVotes.readSwitch(mmi))throw new IOException("UFCS 暂停未生效");
        }else throw new IOException("协议不支持重新协商");
    }

    // Re-enable only the original protocol while waiting for the high-voltage handshake.
    void endPulse(int type)throws IOException{
        if(type==AP)release("VOOC_DISABLE",VOOC_OFF);
        if(type==UFCS&&(owned&MMI)!=0){
            if(!OplusVotes.readSwitch(mmi))OplusVotes.write(mmi,"1");
            if(!OplusVotes.readSwitch(mmi))throw new IOException("UFCS 恢复未生效");
            record(owned&~MMI);
        }
    }

    void endIsolation(int type)throws IOException{
        if((owned&primary(type))!=0)throw new IOException("协议尚未恢复");
        if(type==AP){
            release("PPS_DISABLE",PPS_OFF);
            release("UFCS_DISABLE",UFCS_OFF);
        }else if(type==UFCS)release("VOOC_DISABLE",VOOC_OFF);
    }
}
