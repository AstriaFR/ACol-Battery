package cn.astriafr.acobattery.daemon;

import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteDatabaseCorruptException;
import android.os.SystemClock;
import cn.astriafr.acobattery.common.FallbackDiagnostics;
import java.io.IOException;
import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Saves the user's manual driver settings independently of the recording modes. */
final class AdvancedRestore {
    private final ChargingThermal chargingAcceleration;
    private final Pd20W pd20w;
    static final String KEY="advanced_restore_v1";
    static final String UPGRADE_ACTION="restore_upgrade_defaults";
    private static final long INTERVAL=60*60_000L, BOOT_DELAY=20_000L, POWER_DELAY=10_000L;
    private static final long NONE=Long.MAX_VALUE;
    private static final EnumSet<OplusVotes.Node> ACCELERATION_CONFLICTS=EnumSet.of(OplusVotes.Node.COOL_DOWN,
        OplusVotes.Node.PPS_CURR,OplusVotes.Node.UFCS_CURR,OplusVotes.Node.UFCS_DISABLE);
    // Also filters pending releases saved by earlier versions. Keep both wired current settings.
    private static final EnumSet<OplusVotes.Node> UPGRADE_DEFAULTS=EnumSet.of(OplusVotes.Node.FV_MIN,OplusVotes.Node.VOOC_CURR);

    private final Consumer<String> persist;
    private final LongSupplier elapsed;
    private final ReserveSoc reserve;
    private final Supplier<Integer> reserveStock;
    private final String boot;
    private final GaugeUpdate gaugeUpdate;
    private final Runnable wake;
    private final EnumMap<OplusVotes.Node,Integer> targets=new EnumMap<>(OplusVotes.Node.class);
    private EnumSet<OplusVotes.Node> upgradePending=EnumSet.noneOf(OplusVotes.Node.class);
    private long appVersionCode;
    private String reserveTarget,reserveOriginal,legacyReserveSecond;
    private boolean reserveResetPending;
    private final ExecutorService worker=Executors.newSingleThreadExecutor(task->new Thread(task,"aco-advanced-restore"));
    private final AtomicBoolean queued=new AtomicBoolean();
    private volatile boolean screenOn,closed;
    private volatile Schedule schedule=new Schedule(true,NONE,NONE);
    private volatile Boolean powerOnline;
    private volatile long powerAt=NONE;

    private static final class Schedule {
        final boolean enabled;
        final long next,bootAt;
        Schedule(boolean enabled,long next,long bootAt){
            this.enabled=enabled;this.next=next;this.bootAt=bootAt;
        }
    }

    AdvancedRestore(SQLiteDatabase db,String boot,GaugeUpdate gaugeUpdate,ChargingThermal chargingAcceleration,Pd20W pd20w,String saved,Runnable wake){
        this(state->db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES(?,?)",new Object[]{KEY,state}),
            SystemClock::elapsedRealtime,ReserveSoc.NODE,ReserveSoc::stock,boot,gaugeUpdate,chargingAcceleration,pd20w,saved,wake);
    }

    AdvancedRestore(Consumer<String> persist,LongSupplier elapsed,Path reserveNode,Supplier<Integer> reserveStock,
                    String boot,GaugeUpdate gaugeUpdate,ChargingThermal chargingAcceleration,Pd20W pd20w,String saved,Runnable wake,
                    Path... reserveRoots){
        this.chargingAcceleration=chargingAcceleration;
        this.pd20w=pd20w;
        this.persist=persist;this.elapsed=elapsed;this.reserve=new ReserveSoc(reserveNode,reserveRoots);this.reserveStock=reserveStock;
        this.boot=boot;this.gaugeUpdate=gaugeUpdate;this.wake=wake;
        if(saved.isEmpty())return;
        try{
            JSONObject state=new JSONObject(saved),votes=state.optJSONObject("votes");
            // Retired settings go directly to cleanup, never through the auto-restore worker.
            if(votes!=null&&votes.has("VOOC_CURR"))upgradePending.add(OplusVotes.Node.VOOC_CURR);
            if(votes!=null)for(OplusVotes.Node node:OplusVotes.Node.values()){
                if(node.editable()&&votes.has(node.name())){
                    int value=votes.getInt(node.name());
                    if(node==OplusVotes.Node.WIRED_FCC||node==OplusVotes.Node.WIRED_ICL)value=Math.min(value,node.maximum);
                    targets.put(node,value);
                }
            }
            // Older FV Target settings used a separate key for the same FV_MAX vote.
            if(votes!=null&&votes.has("FV_TARGET"))targets.put(OplusVotes.Node.FV_MAX,votes.getInt("FV_TARGET"));
            String desired=state.optString("reserveSoc");
            if(ReserveSoc.valid(desired)&&(!"0".equals(desired)||state.optBoolean("reserveZeroTarget")))
                reserveTarget=desired;
            String original=state.optString("reserveSocOriginal");
            if(original.matches("[1-5]"))reserveOriginal=original;
            reserveResetPending=state.optBoolean("reserveSocResetPending");
            if(reserveResetPending)reserveTarget=null;
            // Old versions only edited matching pairs, so their saved baseline covers both fields.
            String legacy=state.optString("legacyReserveSecond");
            if(!state.optBoolean("reserveFirstOnly"))legacyReserveSecond=reserveTarget;
            else if(ReserveSoc.valid(legacy))legacyReserveSecond=legacy;
            appVersionCode=state.optLong("appVersionCode");
            JSONArray pending=state.optJSONArray("upgradePending");
            if(pending!=null)for(int i=0;i<pending.length();i++)for(OplusVotes.Node node:UPGRADE_DEFAULTS)
                if(node.name().equals(pending.optString(i)))upgradePending.add(node);
            boolean enabled=state.optBoolean("enabled",true);
            boolean sameBoot=Core.sameBoot(state.optString("boot"),boot);
            if(sameBoot&&state.optBoolean("reserveZeroVerified")&&("0".equals(reserveTarget)||reserveResetPending))
                reserve.restoreVerifiedZero();
            if(reserveTarget!=null)reserve.refreshStrategy();
            if(enabled&&hasTargets()){
                long now=elapsed.getAsLong();
                boolean currentFormat=state.has("bootAt");
                long bootAt=NONE,next=now+INTERVAL;
                if(sameBoot&&currentFormat){
                    bootAt=state.optLong("bootAt",NONE);
                    next=state.optLong("next",next);
                    powerAt=state.optLong("powerAt",NONE);
                }else if(!boot.isEmpty()&&(!sameBoot||state.optBoolean("bootPending"))){
                    bootAt=now+BOOT_DELAY;
                    next=bootAt+INTERVAL;
                }
                schedule=new Schedule(true,next,bootAt);
                if(!sameBoot||!currentFormat)saveQuietly();
            }else schedule=new Schedule(enabled,NONE,NONE);
        }catch(JSONException ignored){
            targets.clear();reserveTarget=null;reserveOriginal=null;legacyReserveSecond=null;reserveResetPending=false;
        }
    }

    boolean enabled(){return schedule.enabled;}
    synchronized boolean hasTargets(){return !targets.isEmpty()||(reserveTarget!=null&&!reserve.bsManaged());}
    boolean screen(boolean on){
        if(screenOn==on)return false;
        screenOn=on;
        return schedule.next!=NONE;
    }

    boolean watchesPower(){return !closed&&schedule.next!=NONE;}
    boolean needsPowerState(long now){return powerOnline==null||now>=powerAt;}
    boolean idleOffline(){return !watchesPower()||Boolean.FALSE.equals(powerOnline);}

    synchronized void observePower(boolean online,long now){
        if(!watchesPower())return;
        Boolean previous=powerOnline;
        powerOnline=online;
        if(previous!=null&&previous!=online){
            powerAt=now+POWER_DELAY;
            saveQuietly();
        }
    }

    long deadline(){
        Schedule current=schedule;
        return !queued.get()&&!closed?Math.min(Math.min(current.bootAt,powerAt),screenOn?current.next:NONE):NONE;
    }

    long wakeDeadline(){
        Schedule current=schedule;
        return !queued.get()&&!closed?Math.min(current.bootAt,powerAt):NONE;
    }

    private void save()throws JSONException{
        JSONObject votes=new JSONObject();
        for(Map.Entry<OplusVotes.Node,Integer> target:targets.entrySet())
            votes.put(target.getKey().name(),target.getValue());
        JSONArray pending=new JSONArray();
        for(OplusVotes.Node node:upgradePending)pending.put(node.name());
        Schedule current=schedule;
        JSONObject state=new JSONObject().put("enabled",current.enabled).put("boot",boot)
            .put("next",current.next).put("bootAt",current.bootAt).put("powerAt",powerAt).put("mode",0).put("votes",votes)
            .put("appVersionCode",appVersionCode).put("upgradePending",pending);
        state.put("reserveFirstOnly",true);
        if(legacyReserveSecond!=null)state.put("legacyReserveSecond",legacyReserveSecond);
        if(reserveTarget!=null)state.put("reserveSoc",Integer.parseInt(reserveTarget));
        if("0".equals(reserveTarget))state.put("reserveZeroTarget",true);
        if(reserveOriginal!=null)state.put("reserveSocOriginal",Integer.parseInt(reserveOriginal));
        if(reserveResetPending)state.put("reserveSocResetPending",true);
        if(reserve.verifiedZero())state.put("reserveZeroVerified",true);
        persist.accept(state.toString());
    }

    private void saveQuietly(){
        try{save();}catch(JSONException|RuntimeException ignored){}
    }

    synchronized void setEnabled(boolean enabled)throws IOException,JSONException{
        ensureOpen();
        if(schedule.enabled==enabled)return;
        schedule=new Schedule(enabled,enabled&&hasTargets()?elapsed.getAsLong()+INTERVAL:NONE,NONE);
        powerOnline=null;powerAt=NONE;
        save();wake.run();
    }

    private void ensureOpen()throws IOException{
        if(closed)throw new IOException("后台正在结束，请稍后重试。");
    }

    private void targetsChanged()throws JSONException{
        Schedule current=schedule;
        if(!current.enabled||!hasTargets()){
            schedule=new Schedule(current.enabled,NONE,NONE);
            powerOnline=null;powerAt=NONE;
        }else if(current.next==NONE)schedule=new Schedule(true,elapsed.getAsLong()+INTERVAL,NONE);
        save();wake.run();
    }

    private void forgetOrdinaryTargets()throws JSONException {
        boolean removed=targets.remove(OplusVotes.Node.WIRED_ICL)!=null;
        removed|=targets.remove(OplusVotes.Node.WIRED_FCC)!=null;
        if(removed)targetsChanged();
    }

    synchronized void setOrdinaryAcceleration(int cells,boolean enabled)throws IOException,JSONException{
        ensureOpen();
        if(enabled){
            pd20w.enable(cells);
            forgetOrdinaryTargets();
        }else{
            if(pd20w.active())forgetOrdinaryTargets();
            pd20w.disable();
        }
    }

    synchronized void syncOrdinaryAcceleration(int cells,boolean optedOut)throws JSONException{
        pd20w.sync(cells,optedOut);
        if(pd20w.active())forgetOrdinaryTargets();
    }

    synchronized void apply(OplusVotes.Node node,Integer value)throws IOException,JSONException{
        ensureOpen();
        if(node==OplusVotes.Node.UFCS_DISABLE&&Integer.valueOf(0).equals(value))value=null;
        synchronized(OplusVotes.class){
            if(node==OplusVotes.Node.FV_MAX&&chargingAcceleration.ownsFloatVoltage())
                throw new IOException("充电期间浮充电压上限由充电加速管理。");
            if(value==null&&(node.dischargeVoltage()||node==OplusVotes.Node.UFCS_DISABLE||node.floatingVoltage())){
                // Persist the manual release before the driver write or its fallible readback.
                targets.remove(node);
                targetsChanged();
            }
            if(Pd20W.uses(node)&&pd20w.ownsWiredVotes()){
                if(!pd20w.active()){
                    if(value==null||value==0)pd20w.disable();
                    else throw new IOException("正在恢复普通充电加速的电流，请稍后重试。");
                }else if(value==null||value==0){
                    forgetOrdinaryTargets();
                    pd20w.disable();
                }else{
                    pd20w.changeCurrent(node,value);
                    forgetOrdinaryTargets();
                }
                wake.run();
                return;
            }
            chargingAcceleration.beforeManualOverride(node);
            OplusVotes.apply(node,value,gaugeUpdate);
        }
        if(value!=null&&(value!=0||node==OplusVotes.Node.COOL_DOWN)){
            targets.put(node,value);targetsChanged();
        }else if(targets.remove(node)!=null)targetsChanged();
    }

    private void rememberReserve(String value,String original,boolean resetPending)throws JSONException{
        String previous=reserveTarget,previousOriginal=reserveOriginal;
        boolean previousPending=reserveResetPending;
        Schedule previousSchedule=schedule;
        long previousPowerAt=powerAt;
        Boolean previousPowerOnline=powerOnline;
        reserveTarget=value;reserveOriginal=original;reserveResetPending=resetPending;
        try{targetsChanged();}
        catch(JSONException|RuntimeException failure){
            reserveTarget=previous;reserveOriginal=previousOriginal;reserveResetPending=previousPending;
            schedule=previousSchedule;powerAt=previousPowerAt;powerOnline=previousPowerOnline;
            throw failure;
        }
    }

    synchronized JSONObject reserveSnapshot()throws JSONException{
        return reserveSnapshot(BatteryService.readBatteryType(),true);
    }

    synchronized JSONObject reserveSnapshot(String batteryType,boolean enteringSettings)throws JSONException{
        boolean verified=reserve.verifiedZero();
        JSONObject reading=reserve.snapshot(batteryType,enteringSettings);
        if(verified&&!reserve.verifiedZero())saveQuietly();
        return reading;
    }

    synchronized void setReserveSoc(String value)throws IOException,JSONException{
        ensureOpen();
        if("stock".equals(value))restoreReserveStock();
        else applyReserve(value);
    }

    private void applyReserve(String value)throws IOException,JSONException{
        if(!ReserveSoc.valid(value))throw new IOException("预留电量仅支持 0–5");
        if(reserveOriginal==null&&!reserveResetPending){
            // Save before writing. An older installation's own target is not a baseline.
            String current=reserve.current();
            if(!"0".equals(current)&&!current.equals(reserveTarget))rememberReserve(reserveTarget,current,false);
        }
        boolean verified=reserve.verifiedZero();
        reserve.set(value);
        if(!value.equals(reserveTarget))rememberReserve(value,reserveOriginal,false);
        else if(verified!=reserve.verifiedZero())save();
    }

    private void restoreReserveStock()throws IOException,JSONException{
        if(reserve.refreshStrategy()){
            // Discard a stale override on explicit reset without touching strategy-owned values.
            if(reserveTarget!=null||reserveOriginal!=null||reserveResetPending)rememberReserve(null,null,false);
            return;
        }
        // Stop reapplying the override, but keep the rollback information until readback succeeds.
        if(reserveTarget!=null||reserveOriginal!=null||reserveResetPending)
            rememberReserve(null,reserveOriginal,true);
        Integer value=reserveStock.get();
        String restore=value!=null&&value>=1&&value<=5?value.toString():reserveOriginal;
        if(restore==null)throw new IOException("未读到原厂预留电量，也没有修改前的记忆值，当前值未改动");
        reserve.set(restore);
        if(reserveResetPending)rememberReserve(null,null,false);
    }

    synchronized void setMode(int requested)throws IOException,JSONException{
        ensureOpen();
        OplusVotes.setChargingMode(requested);
    }

    synchronized String reset()throws IOException,JSONException{
        ensureOpen();
        EnumSet<OplusVotes.Node> skipped=EnumSet.noneOf(OplusVotes.Node.class);
        String failed=restoreHardwareDefaults(chargingAcceleration,pd20w,gaugeUpdate,skipped);
        if(failed.isEmpty()){
            targets.clear();
        }else{
            EnumSet<OplusVotes.Node> retain=EnumSet.copyOf(skipped);
            for(String part:failed.split("、")){
                try{retain.add(OplusVotes.Node.valueOf(part));}
                catch(IllegalArgumentException ignored){}
            }
            targets.keySet().retainAll(retain);
        }
        if(reserveTarget!=null||reserveOriginal!=null||reserveResetPending){
            try{restoreReserveStock();}
            catch(IOException|SecurityException failure){
                failed=failed.isEmpty()?"预留电量":failed+"、预留电量";
            }
        }else targetsChanged();
        return failed;
    }

    synchronized void restoreUpgradeDefaults(long versionCode,boolean updatedInstall)throws IOException,JSONException{
        ensureOpen();
        if(versionCode<appVersionCode)return;
        if(versionCode>appVersionCode){
            long previousVersion=appVersionCode,previousPowerAt=powerAt;
            Boolean previousPower=powerOnline;
            Schedule previousSchedule=schedule;
            EnumMap<OplusVotes.Node,Integer> previousTargets=targets.clone();
            EnumSet<OplusVotes.Node> previousPending=upgradePending.clone();
            if(appVersionCode>0||updatedInstall){
                for(OplusVotes.Node node:UPGRADE_DEFAULTS)
                    if(targets.remove(node)!=null)upgradePending.add(node);
            }
            appVersionCode=versionCode;
            // Save the new version, pending releases and cleared restore targets together.
            try{targetsChanged();}
            catch(JSONException|RuntimeException failure){
                appVersionCode=previousVersion;upgradePending=previousPending;
                targets.clear();targets.putAll(previousTargets);
                schedule=previousSchedule;powerOnline=previousPower;powerAt=previousPowerAt;
                throw failure;
            }
        }
        if(legacyReserveSecond!=null){
            try{
                reserve.restoreLegacySecond(legacyReserveSecond,reserveOriginal);
                legacyReserveSecond=null;
                save();
            }catch(IOException|SecurityException unavailable){
                // Keep the pending migration for the next startup, outside periodic auto-restore.
            }
        }
        if(upgradePending.isEmpty())return;
        synchronized(OplusVotes.class){
            for(OplusVotes.Node node:upgradePending.clone()){
                // A manual override saved after an interrupted upgrade takes precedence.
                if(!targets.containsKey(node))try{
                    OplusVotes.restoreIfAdjusted(node,gaugeUpdate);
                }catch(IOException failure){
                    FallbackDiagnostics.record("应用升级恢复 "+node.name(),failure);
                    continue;
                }
                upgradePending.remove(node);
            }
        }
        save();
    }

    static String restoreHardwareDefaults(ChargingThermal chargingAcceleration,Pd20W pd20w,GaugeUpdate gaugeUpdate){
        return restoreHardwareDefaults(chargingAcceleration,pd20w,gaugeUpdate,null);
    }

    private static String restoreHardwareDefaults(ChargingThermal chargingAcceleration,Pd20W pd20w,GaugeUpdate gaugeUpdate,EnumSet<OplusVotes.Node> skipped){
        StringBuilder failed=new StringBuilder();
        EnumSet<OplusVotes.Node> skip=skipped!=null?skipped:EnumSet.noneOf(OplusVotes.Node.class);
        synchronized(OplusVotes.class){
            if(pd20w!=null){
                try{pd20w.reset();}
                catch(IOException|RuntimeException failure){
                    failed.append("普通充电加速");
                    skip.add(OplusVotes.Node.WIRED_FCC);
                    skip.add(OplusVotes.Node.WIRED_ICL);
                }
            }
            // Release acceleration's ownership before clearing the underlying manual votes.
            if(chargingAcceleration!=null){
                try{chargingAcceleration.reset();}
                catch(SQLiteDatabaseCorruptException damaged){throw damaged;}
                catch(IOException|RuntimeException failure){
                    if(failed.length()>0)failed.append("、");
                    failed.append("充电加速");
                    skip.addAll(ACCELERATION_CONFLICTS);
                    if(chargingAcceleration.ownsFloatVoltage())skip.add(OplusVotes.Node.FV_MAX);
                }
            }
            String votes=OplusVotes.restoreAll(gaugeUpdate,skip);
            if(!votes.isEmpty()){
                if(failed.length()>0)failed.append("、");
                failed.append(votes);
            }
            return failed.toString();
        }
    }

    synchronized void accelerationDisabled(){
        Schedule current=schedule;
        if(closed||!current.enabled||Collections.disjoint(ACCELERATION_CONFLICTS,targets.keySet()))return;
        schedule=new Schedule(true,elapsed.getAsLong(),current.bootAt);
        saveQuietly();wake.run();
    }

    void checkIfDue(long now,java.util.function.BooleanSupplier paused){
        if(closed||now<deadline()||!queued.compareAndSet(false,true))return;
        try{
            worker.execute(()->{
                try{if(!paused.getAsBoolean())check(paused);}
                finally{queued.set(false);if(!closed&&!paused.getAsBoolean())wake.run();}
            });
        }catch(RejectedExecutionException ignored){queued.set(false);}
    }

    void check(java.util.function.BooleanSupplier paused){
        Schedule next;
        boolean allowScreenOff;
        synchronized(this){
            Schedule current=schedule;
            long now=elapsed.getAsLong();
            boolean bootDue=now>=current.bootAt,powerDue=now>=powerAt;
            allowScreenOff=bootDue||powerDue;
            if(closed||!current.enabled||!allowScreenOff&&(!screenOn||now<current.next))return;
            if(powerDue)powerAt=NONE;
            schedule=next=new Schedule(true,now+INTERVAL,bootDue?NONE:current.bootAt);
            saveQuietly();
        }
        synchronized(this){
            if(reserveTarget!=null&&!reserve.bsManaged()&&mayRestore(next,allowScreenOff,paused)){
                try{applyReserve(reserveTarget);}
                catch(IOException|JSONException|RuntimeException ignored){/* Unavailable or strategy-controlled; wait for next scheduled check. */}
            }
        }
        for(OplusVotes.Node node:OplusVotes.Node.values()){
            synchronized(this){
                if(!mayRestore(next,allowScreenOff,paused))return;
                Integer value=targets.get(node);
                if(value==null)continue;
                try{
                    synchronized(OplusVotes.class){
                        if(Pd20W.uses(node)&&pd20w.ownsWiredVotes())continue;
                        if(node==OplusVotes.Node.FV_MAX&&chargingAcceleration.ownsFloatVoltage())continue;
                        if(chargingAcceleration.enabled()&&ACCELERATION_CONFLICTS.contains(node)&&
                            (node!=OplusVotes.Node.COOL_DOWN||chargingAcceleration.managesCoolDown()))continue;
                        chargingAcceleration.beforeManualOverride(node);
                        OplusVotes.restoreIfUnforced(node,value,gaugeUpdate);
                    }
                }
                catch(IOException|RuntimeException ignored){}
            }
        }
    }

    private boolean mayRestore(Schedule expected,boolean allowScreenOff,java.util.function.BooleanSupplier paused){
        return !closed&&schedule==expected&&(screenOn||allowScreenOff)&&!paused.getAsBoolean();
    }

    void close(){
        closed=true;
        worker.shutdownNow();
        synchronized(this){/* Finish any pending write before the database closes. */}
    }
}
