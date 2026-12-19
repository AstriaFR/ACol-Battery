package cn.astriafr.acobattery.daemon;

import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteDatabaseCorruptException;
import android.os.SystemClock;
import cn.astriafr.acobattery.common.FallbackDiagnostics;
import java.io.IOException;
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
        OplusVotes.Node.PPS_CURR,OplusVotes.Node.UFCS_CURR,OplusVotes.Node.VOOC_CURR,OplusVotes.Node.UFCS_DISABLE);
    // Also filters pending releases saved by earlier versions. Keep both wired current settings.
    private static final EnumSet<OplusVotes.Node> UPGRADE_DEFAULTS=EnumSet.of(OplusVotes.Node.FV_MIN);

    private final SQLiteDatabase db;
    private final String boot;
    private final GaugeUpdate gaugeUpdate;
    private final Runnable wake;
    private final EnumMap<OplusVotes.Node,Integer> targets=new EnumMap<>(OplusVotes.Node.class);
    private EnumSet<OplusVotes.Node> upgradePending=EnumSet.noneOf(OplusVotes.Node.class);
    private long appVersionCode;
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
        this.chargingAcceleration=chargingAcceleration;
        this.pd20w=pd20w;
        this.db=db;this.boot=boot;this.gaugeUpdate=gaugeUpdate;this.wake=wake;
        if(saved.isEmpty())return;
        try{
            JSONObject state=new JSONObject(saved),votes=state.optJSONObject("votes");
            if(votes!=null)for(OplusVotes.Node node:OplusVotes.Node.values()){
                if(node.maximum>0&&votes.has(node.name())){
                    int value=votes.getInt(node.name());
                    if(node==OplusVotes.Node.WIRED_FCC||node==OplusVotes.Node.WIRED_ICL)value=Math.min(value,node.maximum);
                    targets.put(node,value);
                }
            }
            // Older FV Target settings used a separate key for the same FV_MAX vote.
            if(votes!=null&&votes.has("FV_TARGET"))targets.put(OplusVotes.Node.FV_MAX,votes.getInt("FV_TARGET"));
            appVersionCode=state.optLong("appVersionCode");
            JSONArray pending=state.optJSONArray("upgradePending");
            if(pending!=null)for(int i=0;i<pending.length();i++)for(OplusVotes.Node node:UPGRADE_DEFAULTS)
                if(node.name().equals(pending.optString(i)))upgradePending.add(node);
            boolean enabled=state.optBoolean("enabled",true);
            boolean sameBoot=Core.sameBoot(state.optString("boot"),boot);
            long now=SystemClock.elapsedRealtime();
            if(enabled&&hasTargets()){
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
            targets.clear();
        }
    }

    boolean enabled(){return schedule.enabled;}
    synchronized boolean hasTargets(){return !targets.isEmpty();}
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
        db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES(?,?)",new Object[]{KEY,state.toString()});
    }

    private void saveQuietly(){
        try{save();}catch(JSONException|RuntimeException ignored){}
    }

    synchronized void setEnabled(boolean enabled)throws IOException,JSONException{
        ensureOpen();
        if(schedule.enabled==enabled)return;
        schedule=new Schedule(enabled,enabled&&hasTargets()?SystemClock.elapsedRealtime()+INTERVAL:NONE,NONE);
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
        }else if(current.next==NONE)schedule=new Schedule(true,SystemClock.elapsedRealtime()+INTERVAL,NONE);
        save();wake.run();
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
            if(Pd20W.uses(node))pd20w.disable();
            chargingAcceleration.beforeManualOverride(node);
            OplusVotes.apply(node,value,gaugeUpdate);
        }
        if(value!=null&&(value!=0||node==OplusVotes.Node.COOL_DOWN)){
            targets.put(node,value);targetsChanged();
        }else if(targets.remove(node)!=null)targetsChanged();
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
        targetsChanged();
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
                try{pd20w.disable();}
                catch(IOException|RuntimeException failure){
                    failed.append("PD20W");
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

    synchronized void observePd20w(long now,Boolean online,double percent){
        // Same lock order as apply(): AdvancedRestore before OplusVotes.
        pd20w.observe(now,online,percent,()->{
            targets.remove(OplusVotes.Node.WIRED_FCC);
            targets.remove(OplusVotes.Node.WIRED_ICL);
            try{targetsChanged();}
            catch(JSONException|RuntimeException failure){throw new IOException("清除普通电流自动恢复值失败。",failure);}
        });
    }

    synchronized void accelerationDisabled(){
        Schedule current=schedule;
        if(closed||!current.enabled||Collections.disjoint(ACCELERATION_CONFLICTS,targets.keySet()))return;
        schedule=new Schedule(true,SystemClock.elapsedRealtime(),current.bootAt);
        saveQuietly();wake.run();
    }

    void checkIfDue(long now){
        if(closed||now<deadline()||!queued.compareAndSet(false,true))return;
        try{
            worker.execute(()->{
                try{check();}
                finally{queued.set(false);if(!closed)wake.run();}
            });
        }catch(RejectedExecutionException ignored){queued.set(false);}
    }

    private void check(){
        Schedule next;
        boolean allowScreenOff;
        synchronized(this){
            Schedule current=schedule;
            long now=SystemClock.elapsedRealtime();
            boolean bootDue=now>=current.bootAt,powerDue=now>=powerAt;
            allowScreenOff=bootDue||powerDue;
            if(closed||!current.enabled||!allowScreenOff&&(!screenOn||now<current.next))return;
            if(powerDue)powerAt=NONE;
            schedule=next=new Schedule(true,now+INTERVAL,bootDue?NONE:current.bootAt);
            saveQuietly();
        }
        for(OplusVotes.Node node:OplusVotes.Node.values()){
            synchronized(this){
                if(closed||schedule!=next||!screenOn&&!allowScreenOff)return;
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

    void close(){
        closed=true;
        worker.shutdownNow();
        synchronized(this){/* Finish any pending write before the database closes. */}
    }
}
