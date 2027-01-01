package cn.astriafr.acobattery.daemon;

import java.io.File;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.io.IOException;
import java.nio.file.Files;
import org.json.JSONObject;
import org.json.JSONException;
import static cn.astriafr.acobattery.daemon.OplusVotes.ForceState;
import static cn.astriafr.acobattery.daemon.OplusVotes.Node;

/** Ordinary wired acceleration. Retain the old command and journal names for upgrades. */
final class Pd20W {
    static final String STATUS="pd20w", SET="set_pd20w";
    private static final int INPUT_CURRENT=2500,SINGLE_CURRENT=4500,DUAL_CURRENT=2200;
    static final String KEY="wired_acceleration_off_v1";
    private static final long CHECK_INTERVAL_MS=30_000;

    interface Driver {
        ForceState read(Node node,boolean preflight)throws IOException;
        void write(Node node,ForceState state)throws IOException;
        default void writeIfUnchanged(Node node,ForceState target,ForceState expected)throws IOException{
            if(!read(node,false).matches(expected))throw new IOException("普通有线电流已变化");
            write(node,target);
        }
    }

    private static final Driver WIRED_VOTES=new Driver(){
        public ForceState read(Node node,boolean preflight)throws IOException{return OplusVotes.forceState(node,preflight);}
        public void write(Node node,ForceState state)throws IOException{OplusVotes.writeForceState(node,state);}
        public void writeIfUnchanged(Node node,ForceState target,ForceState expected)throws IOException{
            OplusVotes.writeForceState(node,target,expected);
        }
    };

    private static final class Session {
        final ForceState input,battery;
        final int cells,inputTarget,batteryTarget,previousInput,previousBattery;
        final boolean enabled,stock;

        Session(ForceState input,ForceState battery,int cells,int inputTarget,int batteryTarget,
                boolean enabled,boolean stock,int previousInput,int previousBattery){
            this.input=input;this.battery=battery;this.cells=cells;
            this.inputTarget=inputTarget;this.batteryTarget=batteryTarget;
            this.enabled=enabled;this.stock=stock;
            this.previousInput=previousInput;this.previousBattery=previousBattery;
        }

        Session state(boolean enabled,boolean stock){
            return new Session(input,battery,cells,inputTarget,batteryTarget,enabled,stock,previousInput,previousBattery);
        }

        Session replacing(Node node,int value){
            boolean icl=node==Node.WIRED_ICL;
            return new Session(input,battery,cells,icl?value:inputTarget,icl?batteryTarget:value,
                false,true,icl?inputTarget:0,icl?0:batteryTarget);
        }

        Session committed(){
            return new Session(input,battery,cells,inputTarget,batteryTarget,true,true,0,0);
        }
    }

    private final BooleanSupplier parent;
    private final IntSupplier confirmedCells;
    private final Consumer<Boolean> saveOff;
    private final File journal,preferences;
    private final String boot;
    private final Driver driver;
    private Session session;
    private boolean maintenanceResume;
    private volatile long next=Long.MAX_VALUE;
    private volatile int retries;
    private String problem="";
    private int savedInput,savedSingle,savedDual;

    Pd20W(Main host){
        this(host.data,host.boot,WIRED_VOTES,()->host.chargingAcceleration.enabled(),host.cellProfile::confirmedCount,
            off->host.db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES(?,?)",new Object[]{KEY,off?"1":"0"}));
    }

    Pd20W(File data,String boot){this(data,boot,WIRED_VOTES,()->false,()->0,off->{});}

    Pd20W(File data,String boot,Driver driver,BooleanSupplier parent,IntSupplier confirmedCells,Consumer<Boolean> saveOff){
        this.parent=parent;this.confirmedCells=confirmedCells;this.saveOff=saveOff;
        journal=new File(data,"pd20w.state");preferences=new File(data,"pd20w.currents");this.boot=boot;this.driver=driver;
        try{
            JSONObject saved=new JSONObject(Owner.read(preferences));
            savedInput=bounded(saved.optInt("input"),Node.WIRED_ICL);
            savedSingle=bounded(saved.optInt("single"),Node.WIRED_FCC);
            savedDual=bounded(saved.optInt("dual"),Node.WIRED_FCC);
        }catch(IOException|JSONException ignored){}
        try{
            JSONObject saved=new JSONObject(Owner.read(journal));
            int target=bounded(saved.getInt("batteryTarget"),Node.WIRED_FCC);
            // Journals predating explicit cell and input fields used fixed 4400/2200 mA targets.
            int cells=saved.optInt("cells",target==4400?1:target==2200?2:0);
            int icl=bounded(saved.optInt("inputTarget",2200),Node.WIRED_ICL);
            boolean enabled=saved.getBoolean("enabled");
            if(Core.sameBoot(saved.getString("boot"),boot)&&(cells==1||cells==2)&&target>0&&icl>0){
                session=new Session(new ForceState(saved.getBoolean("inputActive"),saved.getInt("inputValue")),
                    new ForceState(saved.getBoolean("batteryActive"),saved.getInt("batteryValue")),cells,icl,target,
                    enabled,saved.optBoolean("stock",enabled),bounded(saved.optInt("previousInput"),Node.WIRED_ICL),
                    bounded(saved.optInt("previousBattery"),Node.WIRED_FCC));
                maintenanceResume=enabled&&saved.optBoolean("maintenance");
                next=0;
            }
        }catch(IOException|JSONException ignored){}
    }

    static boolean uses(Node node){return node==Node.WIRED_ICL||node==Node.WIRED_FCC;}
    private static int bounded(int value,Node node){return value>0&&value<=node.maximum?value:0;}
    private boolean votesMatch(int cells)throws IOException{
        ForceState input=driver.read(Node.WIRED_ICL,true);
        ForceState battery=driver.read(Node.WIRED_FCC,true);
        return session.cells==cells&&input.active&&input.value==session.inputTarget
            &&battery.active&&battery.value==session.batteryTarget;
    }

    boolean active(){
        synchronized(OplusVotes.class){
            if(!parent.getAsBoolean()||session==null||!session.enabled)return false;
            try{return votesMatch(session.cells);}
            catch(IOException|SecurityException unavailable){return false;}
        }
    }

    private void saveCurrent(Node node,int cells,int value)throws IOException {
        int input=node==Node.WIRED_ICL?value:savedInput;
        int single=node==Node.WIRED_FCC&&cells==1?value:savedSingle;
        int dual=node==Node.WIRED_FCC&&cells==2?value:savedDual;
        try{Owner.write(preferences,new JSONObject().put("input",input).put("single",single).put("dual",dual).toString());}
        catch(JSONException|RuntimeException failure){throw new IOException("普通充电加速电流记忆保存失败。",failure);}
        savedInput=input;savedSingle=single;savedDual=dual;
    }

    void changeCurrent(Node node,int value)throws IOException {
        synchronized(OplusVotes.class){
            if(!uses(node)||bounded(value,node)==0)throw new IOException("设置值超出范围。");
            if(!active())throw new IOException("普通充电加速未开启。");
            Session before=session;
            ForceState current=driver.read(node,true);
            int target=node==Node.WIRED_ICL?before.inputTarget:before.batteryTarget;
            if(!current.matches(new ForceState(true,target)))throw new IOException("当前电流覆盖已变化，请先关闭再开启普通充电加速。");
            Session pending=before.replacing(node,value);
            remember(pending);
            next=0;
            try{
                driver.write(node,new ForceState(true,value));
                saveCurrent(node,before.cells,value);
            }catch(IOException|RuntimeException failure){
                try{driver.write(node,current);remember(before);next=Long.MAX_VALUE;}
                catch(IOException|RuntimeException rollback){
                    failure.addSuppressed(rollback);
                    try{saveOff.accept(true);release();}
                    catch(IOException|RuntimeException cleanup){failure.addSuppressed(cleanup);}
                }
                throw new IOException("普通充电加速电流修改失败。",failure);
            }
            // If committing the journal fails, the pending record still protects both
            // driver values and the saved preferences are used on the next start.
            try{remember(pending.committed());}
            catch(IOException ignored){
                session=pending.state(true,true);
            }
            next=Long.MAX_VALUE;
            problem="";
        }
    }
    boolean ownsWiredVotes(){synchronized(OplusVotes.class){return session!=null;}}
    boolean hasRestoreTarget(){
        synchronized(OplusVotes.class){return session!=null&&session.enabled&&parent.getAsBoolean();}
    }
    long deadline(boolean interactive){
        return !interactive&&retries>=RetryGate.QUICK_RETRIES?Long.MAX_VALUE:next;
    }

    // Both runtime recovery and same-boot restart must check the pair before repairing either vote.
    private void resumeVotes()throws IOException{
        ForceState input=driver.read(Node.WIRED_ICL,true);
        ForceState battery=driver.read(Node.WIRED_FCC,true);
        ForceState inputTarget=new ForceState(true,session.inputTarget);
        ForceState batteryTarget=new ForceState(true,session.batteryTarget);
        boolean setInput=!input.matches(inputTarget),setBattery=!battery.matches(batteryTarget);
        if(setInput)driver.write(Node.WIRED_ICL,inputTarget);
        if(setBattery)driver.write(Node.WIRED_FCC,batteryTarget);
        if((setInput||setBattery)&&!votesMatch(session.cells))throw new IOException("普通充电加速电流未生效");
        if(maintenanceResume)remember(session);
        next=Long.MAX_VALUE;
        problem="";
    }

    private void resumeOrDisable(int cells)throws IOException{
        try{
            if(session.cells!=cells)throw new IOException("电芯数量已变化");
            resumeVotes();
        }catch(IOException|RuntimeException failure){
            // Do not leave half of a failed repair active.
            disable();
            problem="普通有线电流已变化或无法确认，普通充电加速已关闭";
        }
    }

    // Scheduled checks must never start a new session or take over an unfinished rollback.
    void restoreIfNeeded(){
        synchronized(OplusVotes.class){
            if(next!=Long.MAX_VALUE||!hasRestoreTarget())return;
            try{resumeOrDisable(confirmedCells.getAsInt());}
            catch(IOException|RuntimeException failure){problem="普通充电加速未生效，请检查电芯数量和电流接口";}
        }
    }

    void sync(int cells,boolean optedOut){
        synchronized(OplusVotes.class){
            try{
                if(!parent.getAsBoolean()||optedOut){
                    release();
                    return;
                }
                if(maintenanceResume&&session.cells!=cells){
                    disable();
                    return;
                }
                if(session!=null&&(!session.enabled||cells!=1&&cells!=2||session.cells!=cells))release();
                if(session==null)enable(cells);
                else resumeOrDisable(cells);
            }catch(IOException|RuntimeException failure){problem="普通充电加速未生效，请检查电芯数量和电流接口";}
        }
    }

    JSONObject snapshot(int cells)throws JSONException {
        synchronized(OplusVotes.class){
            boolean enabled=false,available=false;
            String reason="";
            if(!parent.getAsBoolean())reason="请先开启充电加速";
            else if(session!=null&&!session.enabled)reason=session.stock?"正在恢复默认电流":"正在恢复原设置";
            else try{
                if(session==null)prepare(cells);
                else if(session.cells!=cells)throw new IOException("电芯数量已变化");
                else if(votesMatch(cells))enabled=true;
                else reason="普通有线电流已变化，普通充电加速未生效";
                available=true;
            }catch(IOException|SecurityException failure){reason=failure.getMessage();}
            return new JSONObject().put("ok",true).put("enabled",enabled).put("available",available).put("reason",reason==null||reason.isEmpty()?problem:reason);
        }
    }

    void enable(int cells)throws IOException {
        synchronized(OplusVotes.class){
            if(!parent.getAsBoolean())throw new IOException("请先开启充电加速。");
            if(session!=null&&session.enabled&&votesMatch(cells)){next=Long.MAX_VALUE;return;}
            if(session!=null)release();
            Session original=prepare(cells);
            remember(original);
            next=0;
            try{
                driver.write(Node.WIRED_ICL,new ForceState(true,original.inputTarget));
                driver.write(Node.WIRED_FCC,new ForceState(true,original.batteryTarget));
                saveOff.accept(false);
                remember(original.committed());
                problem="";
                next=Long.MAX_VALUE;
            }catch(IOException|RuntimeException failure){
                try{release();}
                catch(IOException|RuntimeException rollback){
                    failure.addSuppressed(rollback);
                    throw new IOException("普通充电加速未开启，正在恢复原电流。",failure);
                }
                throw new IOException("普通充电加速写入失败，已恢复原电流。",failure);
            }
        }
    }

    void disable()throws IOException {
        synchronized(OplusVotes.class){
            if(parent.getAsBoolean())saveOff.accept(true);
            release();
        }
    }

    void reset()throws IOException {
        synchronized(OplusVotes.class){
            disable();
            Files.deleteIfExists(preferences.toPath());
            savedInput=savedSingle=savedDual=0;
        }
    }

    private void release()throws IOException {
        problem="";
        if(session==null)return;
        next=0;
        if(session.enabled)remember(session.state(false,true));
        restoreVotes();
        remember(null);
        next=Long.MAX_VALUE;
        retries=0;
    }

    void retry(long now,boolean interactive){
        synchronized(OplusVotes.class){
            if(now<deadline(interactive))return;
            try{release();}
            catch(IOException|RuntimeException ignored){
                if(retries<RetryGate.QUICK_RETRIES)retries++;
                next=now+(retries>=RetryGate.QUICK_RETRIES?RetryGate.HOUR:CHECK_INTERVAL_MS);
            }
        }
    }

    void close(){close(false);}

    void close(boolean resume){
        synchronized(OplusVotes.class){
            if(resume&&parent.getAsBoolean()){
                // Release owned votes for a resumable stop. Keep the pair of targets for restart.
                // Import clears the parent switch, so the next sync only finishes cleanup.
                if(session!=null&&session.enabled)try{
                    remember(session.committed(),true);
                    restoreVotes();
                    return;
                }catch(IOException|RuntimeException failure){/* Do not retry this as a fresh enable. */}
                try{saveOff.accept(true);}catch(RuntimeException ignored){/* Still release owned votes. */}
            }
            try{release();}catch(IOException|RuntimeException ignored){/* Keep the journal for the next daemon. */}
        }
    }

    private Session prepare(int cells)throws IOException {
        if(cells!=1&&cells!=2)throw new IOException("电芯数量未确认");
        if(boot.isEmpty())throw new IOException("本次开机状态不可读");
        int battery=cells==1?savedSingle:savedDual;
        return new Session(driver.read(Node.WIRED_ICL,true),driver.read(Node.WIRED_FCC,true),cells,
            savedInput>0?savedInput:INPUT_CURRENT,battery>0?battery:cells==1?SINGLE_CURRENT:DUAL_CURRENT,false,false,0,0);
    }

    private void remember(Session value)throws IOException {remember(value,false);}

    private void remember(Session value,boolean maintenance)throws IOException {
        try{
            if(value==null)Files.deleteIfExists(journal.toPath());
            else{
                JSONObject data=new JSONObject().put("boot",boot).put("enabled",value.enabled).put("stock",value.stock)
                    .put("cells",value.cells).put("inputTarget",value.inputTarget).put("batteryTarget",value.batteryTarget)
                    .put("previousInput",value.previousInput).put("previousBattery",value.previousBattery)
                    .put("inputActive",value.input.active).put("inputValue",value.input.value)
                    .put("batteryActive",value.battery.active).put("batteryValue",value.battery.value);
                if(maintenance)data.put("maintenance",true);
                Owner.write(journal,data.toString());
            }
        }catch(IOException|JSONException|RuntimeException failure){throw new IOException("普通充电加速状态保存失败。",failure);}
        session=value;
        maintenanceResume=maintenance;
    }

    private void restoreVotes()throws IOException {
        IOException failure=null;
        try{restore(Node.WIRED_FCC,session.battery,session.batteryTarget,session.previousBattery);}catch(IOException error){failure=error;}
        try{restore(Node.WIRED_ICL,session.input,session.inputTarget,session.previousInput);}catch(IOException error){
            if(failure==null)failure=error;
            else failure.addSuppressed(error);
        }
        if(failure!=null)throw failure;
    }

    private void restore(Node node,ForceState original,int temporary,int previous)throws IOException {
        ForceState current=driver.read(node,maintenanceResume);
        if(session.stock){
            // Release only our vote; do not overwrite a newer external value.
            if(current.active&&(current.value==temporary||previous>0&&current.value==previous))
                driver.writeIfUnchanged(node,new ForceState(false,current.value),current);
        }else if(!current.matches(original)&&(current.value==temporary||current.value==original.value)){
            // An incomplete enable must roll back to the pre-enable state.
            driver.write(node,original);
        }
    }
}
