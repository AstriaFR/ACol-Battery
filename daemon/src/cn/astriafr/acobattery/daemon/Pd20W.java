package cn.astriafr.acobattery.daemon;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import org.json.JSONObject;
import org.json.JSONException;
import static cn.astriafr.acobattery.daemon.OplusVotes.ForceState;
import static cn.astriafr.acobattery.daemon.OplusVotes.Node;

/** One-use ordinary wired current override, independent of saved manual parameters. */
final class Pd20W {
    static final String STATUS="pd20w", SET="set_pd20w";
    private static final int INPUT_CURRENT=2200, STOP_PERCENT=90;
    private static final long CHECK_INTERVAL_MS=30_000;

    interface Driver {
        ForceState read(Node node,boolean preflight)throws IOException;
        void write(Node node,ForceState state)throws IOException;
    }

    interface ClearSavedCurrents {
        void run()throws IOException;
    }

    private static final Driver WIRED_VOTES=new Driver(){
        public ForceState read(Node node,boolean preflight)throws IOException{return OplusVotes.forceState(node,preflight);}
        public void write(Node node,ForceState state)throws IOException{OplusVotes.writeForceState(node,state);}
    };

    private static final class Session {
        final ForceState input,battery;
        final int batteryTarget;
        final boolean enabled,resetToDefaults,waitingUnplug;

        Session(ForceState input,ForceState battery,int batteryTarget,boolean enabled,boolean resetToDefaults,boolean waitingUnplug){
            this.input=input;this.battery=battery;this.batteryTarget=batteryTarget;
            this.enabled=enabled;this.resetToDefaults=resetToDefaults;this.waitingUnplug=waitingUnplug;
        }

        Session enabled(boolean value){return new Session(input,battery,batteryTarget,value,resetToDefaults,waitingUnplug);}
        Session resetToDefaults(){return new Session(input,battery,batteryTarget,false,true,false);}
        Session waitingUnplug(boolean value){return new Session(input,battery,batteryTarget,false,value,value);}
    }

    private final File journal;
    private final String boot;
    private final Driver driver;
    private Session session;
    private volatile long next=Long.MAX_VALUE;
    private volatile boolean wakeForCheck=true;

    Pd20W(File data,String boot){this(data,boot,WIRED_VOTES);}

    Pd20W(File data,String boot,Driver driver){
        journal=new File(data,"pd20w.state");this.boot=boot;this.driver=driver;
        try{
            JSONObject saved=new JSONObject(Owner.read(journal));
            int target=saved.getInt("batteryTarget");
            if(Core.sameBoot(saved.getString("boot"),boot)&&(target==2200||target==4400)){
                session=new Session(new ForceState(saved.getBoolean("inputActive"),saved.getInt("inputValue")),
                    new ForceState(saved.getBoolean("batteryActive"),saved.getInt("batteryValue")),target,saved.getBoolean("enabled"),saved.optBoolean("resetToDefaults",false),saved.optBoolean("waitingUnplug",false));
                next=0;
            }
        }catch(IOException|JSONException ignored){}
    }

    static boolean uses(Node node){return node==Node.WIRED_ICL||node==Node.WIRED_FCC;}
    boolean ownsWiredVotes(){synchronized(OplusVotes.class){return session!=null;}}
    long deadline(){return next;}
    long wakeDeadline(boolean hasPowerEvents){return wakeForCheck||!hasPowerEvents?next:Long.MAX_VALUE;}

    JSONObject snapshot(int cells)throws JSONException {
        synchronized(OplusVotes.class){
            boolean enabled=session!=null&&session.enabled;
            String reason="";
            if(session!=null&&!enabled)reason=session.waitingUnplug?"等待拔电后恢复原设置":"正在恢复原设置";
            else if(!enabled)try{prepare(cells);}catch(IOException failure){reason=failure.getMessage();}
            return new JSONObject().put("ok",true).put("enabled",enabled).put("available",reason.isEmpty()).put("reason",reason);
        }
    }

    void enable(int cells,boolean online,double percent)throws IOException {
        synchronized(OplusVotes.class){
            if(session!=null&&session.enabled)return;
            if(session!=null)disable();
            if(reachedLimit(online,percent))throw new IOException("电量已达到 90%。");
            Session original=prepare(cells);
            remember(original);
            wakeForCheck=true;
            next=0;
            try{
                driver.write(Node.WIRED_ICL,new ForceState(true,INPUT_CURRENT));
                driver.write(Node.WIRED_FCC,new ForceState(true,original.batteryTarget));
                remember(original.enabled(true));
            }catch(IOException|RuntimeException failure){
                try{restore(false);}
                catch(IOException|RuntimeException rollback){
                    failure.addSuppressed(rollback);
                    throw new IOException("PD20W 未开启，正在恢复原电流。",failure);
                }
                throw new IOException("PD20W 写入失败，已恢复原电流。",failure);
            }
        }
    }

    void disable()throws IOException {
        synchronized(OplusVotes.class){
            if(session==null)return;
            if(session.resetToDefaults)throw new IOException(session.waitingUnplug?"请拔电以恢复 PD20W 开启前的设置。":"PD20W 正在恢复默认值。");
            if(session.enabled)remember(session.enabled(false));
            restore(false);
        }
    }

    void observe(long now,Boolean online,double percent,ClearSavedCurrents clearSaved){
        synchronized(OplusVotes.class){
            if(session==null)return;
            next=now+CHECK_INTERVAL_MS;
            wakeForCheck=!session.enabled||!Boolean.FALSE.equals(online);
            if(session.enabled&&!reachedLimit(Boolean.TRUE.equals(online),percent))return;
            try{
                if(session.enabled)remember(session.resetToDefaults());
                if(session.resetToDefaults&&!session.waitingUnplug){
                    // Remove saved targets before releasing the temporary votes.
                    clearSaved.run();
                    restore(true);
                    remember(session.waitingUnplug(true));
                }
                if(session.waitingUnplug){
                    // An unknown reading is not evidence of unplugging.
                    if(!Boolean.FALSE.equals(online)){wakeForCheck=false;return;}
                    remember(session.waitingUnplug(false));
                }
                disable();
            }catch(IOException|RuntimeException ignored){/* Retry restoration at the next check. */}
        }
    }

    void close(){
        try{disable();}catch(IOException|RuntimeException ignored){/* Keep the journal for the next daemon. */}
    }

    private static boolean reachedLimit(boolean online,double percent){
        return online&&Core.validPercentage(percent)&&percent>=STOP_PERCENT;
    }

    private Session prepare(int cells)throws IOException {
        if(cells!=1&&cells!=2)throw new IOException("电芯数量未确认");
        if(boot.isEmpty())throw new IOException("本次开机状态不可读");
        return new Session(driver.read(Node.WIRED_ICL,true),driver.read(Node.WIRED_FCC,true),cells==1?4400:2200,false,false,false);
    }

    private void remember(Session value)throws IOException {
        try{
            if(value==null)Files.deleteIfExists(journal.toPath());
            else{
                JSONObject data=new JSONObject().put("boot",boot).put("enabled",value.enabled).put("batteryTarget",value.batteryTarget)
                    .put("inputActive",value.input.active).put("inputValue",value.input.value)
                    .put("resetToDefaults",value.resetToDefaults).put("waitingUnplug",value.waitingUnplug).put("batteryActive",value.battery.active).put("batteryValue",value.battery.value);
                Owner.write(journal,data.toString());
            }
        }catch(IOException|JSONException|RuntimeException failure){throw new IOException("PD20W 状态保存失败。",failure);}
        session=value;
    }

    private void restore(boolean defaults)throws IOException {
        wakeForCheck=true;
        IOException failure=null;
        try{restore(Node.WIRED_FCC,session.battery,session.batteryTarget,defaults);}catch(IOException error){failure=error;}
        try{restore(Node.WIRED_ICL,session.input,INPUT_CURRENT,defaults);}catch(IOException error){
            if(failure==null)failure=error;
            else failure.addSuppressed(error);
        }
        if(failure!=null)throw failure;
        if(!defaults){
            remember(null);
            next=Long.MAX_VALUE;
        }
    }

    private void restore(Node node,ForceState original,int temporary,boolean defaults)throws IOException {
        ForceState current=driver.read(node,false);
        if(defaults){
            if(current.active)driver.write(node,new ForceState(false,current.value));
            return;
        }
        // A failed write may have changed the value without enabling the force flag.
        if(!current.matches(original)&&(current.value==temporary||current.value==original.value))driver.write(node,original);
    }
}
