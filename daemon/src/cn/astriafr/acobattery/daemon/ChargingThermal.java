package cn.astriafr.acobattery.daemon;

import android.database.sqlite.SQLiteDatabase;
import android.os.SystemClock;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.json.JSONException;
import org.json.JSONObject;
import static cn.astriafr.acobattery.daemon.ChargingCurrentControl.*;
import cn.astriafr.acobattery.daemon.AdapterVoltage.Group;

/** Session limits are additive. The manual charging mode and the thermal pause share one driver input. */
final class ChargingThermal {
    static final String ACTION="set_charge_thermal";
    static final String KEY="charge_thermal_v1";
    private static final String TEMPERATURE_CONTROL_KEY="charge_extra_temperature_v1";
    private static final String STABLE_MODE_KEY="charge_stable_voltage_v1";
    static final String PAUSE_KEY="charge_thermal_pause_v1";
    static final String CURRENT_KEY="charge_thermal_current_v1";
    static final String VOLTAGE_PAUSE_KEY="charge_voltage_pause_v1";
    static final int DEFAULT_TARGET=420;
    private static final int MIN_TARGET=400, MAX_TARGET=470, TARGET_STEP=10;
    static final int DEFAULT_ORIGINAL_MAX_CURRENT=8000, DEFAULT_THIRD_PARTY_MAX_CURRENT=5000;
    private static final int MIN_CONFIGURED_CURRENT=3000, MAX_ORIGINAL_CURRENT=12000, MAX_THIRD_PARTY_CURRENT=7000;
    private static final Path UFCS_TREE=Paths.get("/sys/firmware/devicetree/base/soc/oplus,ufcs_charge");
    static final int HIGH_SOC_PERCENT=75;
    private static final int FIVE_VOLT_INPUT_LIMIT_MV=5400;
    private static final Path THERMAL_ZONES=Paths.get("/sys/class/thermal");
    private static final long IDLE_POLL=15_000, STANDBY_POLL=60_000;
    private static final long COMPATIBILITY_REFRESH_MS=5_000;
    private static final long VOLTAGE_PAUSE_MS=6_000;
    private final SQLiteDatabase db;
    private final String boot;
    private final Runnable wake;
    private final BooleanSupplier wakeAlarm;
    private final android.content.Context context;
    private final ChargingCurrentControl currentControl=new ChargingCurrentControl();
    private final ChargingCoolDown coolDown;
    private final ChargingCurrentOverride currentOverride;
    private final ChargingForceLease forceLease;
    private final ChargingFloatVoltage floatVoltage;
    private final GaugeUpdate gaugeUpdate;
    private final ChargingTemperatureRegion temperatureRegion=new ChargingTemperatureRegion();
    private volatile long next=Long.MAX_VALUE;
    private volatile boolean standby;
    private volatile boolean wakeForControl;
    private int unknownConnectionChecks;
    private volatile boolean wired,enabled,temperatureControl=true;
    private boolean closed;
    private int target=DEFAULT_TARGET,originalMaxCurrent=DEFAULT_ORIGINAL_MAX_CURRENT,thirdPartyMaxCurrent=DEFAULT_THIRD_PARTY_MAX_CURRENT;
    private AdapterVoltage original,thirdParty;
    private ProtocolVoltageCurve voltageCurve;
    private int originalPreference,thirdPartyPreference;
    private Group voltageGroup=Group.UNKNOWN;
    private int current,pendingCurrent,alternatePendingCurrent;
    private int setCurrent=-1;
    private double batteryCurrent=Double.NaN,batteryPower=Double.NaN;
    private Integer batteryTemp,shellTemp,highestCell,targetCellMv;
    private Path shellSensor;
    private long nextShellSensorSearch;
    private ChargingCompatibility hardware;
    private long nextCompatibilityCheck;
    private boolean ready;
    private int voltageResumeMv;
    private long voltageResumeAt=-1;
    private boolean voltageRestart,voltageNeedsCooling;
    private boolean acceleratedThisConnection;
    private String handoffReason;
    private int protocolType=-1;
    private boolean gaugeRead;
    private long controlRevision,metricsAt=-POLL_MS;
    private final BooleanSupplier halveDisplayCurrent;
    private String status="";

    ChargingThermal(Main host,GaugeUpdate gaugeUpdate){
        this(host.db,host.data,host.boot,host::wakeCollector,()->(host.capabilities&Main.CAP_WAKE_ALARM)!=0,host.ctx,host.cellProfile::halveCharging,gaugeUpdate);
    }

    ChargingThermal(SQLiteDatabase db,File data,String boot,Runnable wake,GaugeUpdate gaugeUpdate){
        this(db,data,boot,wake,()->false,null,()->false,gaugeUpdate);
    }

    private ChargingThermal(SQLiteDatabase db,File data,String boot,Runnable wake,BooleanSupplier wakeAlarm,android.content.Context context,BooleanSupplier halveDisplayCurrent,GaugeUpdate gaugeUpdate){
        this.gaugeUpdate=gaugeUpdate;
        this.halveDisplayCurrent=halveDisplayCurrent;
        this.context=context;
        this.db=db;this.boot=boot;this.wake=wake;this.wakeAlarm=wakeAlarm;
        String settings=RecordStore.runtimeValue(db,KEY),pauseOwner=RecordStore.runtimeValue(db,PAUSE_KEY);
        String currentOwner=RecordStore.runtimeValue(db,CURRENT_KEY),voltagePauseOwner=RecordStore.runtimeValue(db,VOLTAGE_PAUSE_KEY);
        String coolDownOwner=RecordStore.runtimeValue(db,ChargingCoolDown.KEY),protocolOwner=RecordStore.runtimeValue(db,ChargingCurrentOverride.KEY);
        forceLease=new ChargingForceLease(data,boot,protocolOwner,coolDownOwner);
        floatVoltage=new ChargingFloatVoltage(forceLease,temperatureRegion);
        coolDown=new ChargingCoolDown(boot,coolDownOwner,value->saveOverride(ChargingCoolDown.KEY,value));
        currentOverride=new ChargingCurrentOverride(boot,protocolOwner,value->saveOverride(ChargingCurrentOverride.KEY,value));
        temperatureControl=!"0".equals(RecordStore.runtimeValue(db,TEMPERATURE_CONTROL_KEY));
        currentControl.setStableMode("1".equals(RecordStore.runtimeValue(db,STABLE_MODE_KEY)));
        refreshVoltages();
        String[] voltageState=voltagePauseOwner.split(":",-1);
        if(Core.sameBoot(voltageState[0],boot)){
            voltageRestart=voltageState.length==2&&"restart".equals(voltageState[1]);
            if(!voltageRestart){
                Integer savedMv=voltageState.length>=2?BatteryService.integer(voltageState[1]):null;
                int maxResumeMv=Math.max(original.max,thirdParty.max)-Stage.HIGH_SOC.targetOffset;
                voltageResumeMv=savedMv!=null&&Core.cellVoltage(savedMv)&&savedMv<=maxResumeMv?
                    savedMv:Math.min(original.defaultMv,thirdParty.defaultMv)-Stage.HIGH_SOC.targetOffset;
                voltageNeedsCooling=voltageState.length==3&&"thermal".equals(voltageState[2]);
            }
        }
        boolean legacy=!settings.startsWith("v2:");
        String[] values=(legacy?settings:settings.substring(3)).split(":",-1);
        if(values.length>=2&&values.length<=6){
            Integer saved=BatteryService.integer(values[1]);
            target=restoreTarget(saved);
            enabled="1".equals(values[0]);
            // Keep v2 slots: former UFCS/SVOOC and PPS settings become original and third-party.
            Integer limit=values.length>=3?BatteryService.integer(values[2]):null;
            if(limit!=null&&validOriginalMaxCurrent(limit))originalMaxCurrent=limit;
            Integer thirdPartyLimit=values.length>=4?BatteryService.integer(values[3]):null;
            if(thirdPartyLimit!=null&&validThirdPartyMaxCurrent(thirdPartyLimit))thirdPartyMaxCurrent=thirdPartyLimit;
            if(values.length>=5)originalPreference=AdapterVoltage.restore(BatteryService.integer(values[4]),Group.ORIGINAL,legacy);
            if(values.length==6)thirdPartyPreference=AdapterVoltage.restore(BatteryService.integer(values[5]),Group.THIRD_PARTY,legacy);
        }
        values=pauseOwner.split(":",-1);
        Boolean manual=values.length==2&&Core.sameBoot(values[0],boot)&&values[1].matches("[01]")?"1".equals(values[1]):null;
        AccelerationVotes.loadThermalPause(manual,value->save(PAUSE_KEY,value==null?"":boot+":"+(value?"1":"0")));
        values=currentOwner.split(":",-1);
        if(values.length==4&&Core.sameBoot(values[0],boot)){
            current=savedCurrent(values[1]);pendingCurrent=savedCurrent(values[2]);
            Integer alternate=BatteryService.integer(values[3]);
            if(pendingCurrent>0&&alternate!=null&&(alternate==pendingCurrent/2||alternate==pendingCurrent*2))
                alternatePendingCurrent=alternate;
        }
        if(enabled||hasOwnedState())next=0;
    }

    static int restoreTarget(Integer saved){
        if(saved==null)return DEFAULT_TARGET;
        if(validTarget(saved))return saved;
        if(saved>=370&&saved<MIN_TARGET&&saved%TARGET_STEP==0)return MIN_TARGET;
        if(saved>=MIN_TARGET&&saved<=450&&saved%5==0)return saved-saved%TARGET_STEP;
        return DEFAULT_TARGET;
    }
    static boolean validTarget(int value){return value>=MIN_TARGET&&value<=MAX_TARGET&&value%TARGET_STEP==0;}
    static boolean validOriginalMaxCurrent(int value){
        return value>=MIN_CONFIGURED_CURRENT&&value<=MAX_ORIGINAL_CURRENT&&value%FINE_CURRENT_STEP==0;
    }
    static boolean validThirdPartyMaxCurrent(int value){
        return value>=MIN_CONFIGURED_CURRENT&&value<=MAX_THIRD_PARTY_CURRENT&&value%FINE_CURRENT_STEP==0;
    }
    private void refreshVoltages(){
        original=AdapterVoltage.read(UFCS_TREE,Group.ORIGINAL);
        thirdParty=AdapterVoltage.read(UFCS_TREE,Group.THIRD_PARTY);
    }

    static boolean targetLocked(boolean enabled,boolean controlling,boolean protectionPaused){
        return enabled&&(controlling||protectionPaused);
    }

    private boolean targetLocked(){
        return targetLocked(enabled,currentOverride.owned(),voltageResumeMv>0||AccelerationVotes.thermalPauseOwned());
    }

    private boolean voltageLocked(){
        return enabled&&(acceleratedThisConnection||currentOverride.owned()||voltageResumeMv>0||AccelerationVotes.thermalPauseOwned());
    }

    static void discardImported(SQLiteDatabase db){
        db.delete("runtime","key IN (?,?,?,?,?,?,?)",new String[]{
            KEY,Pd20W.KEY,PAUSE_KEY,VOLTAGE_PAUSE_KEY,CURRENT_KEY,ChargingCoolDown.KEY,ChargingCurrentOverride.KEY});
    }

    private static int savedCurrent(String value){
        Integer parsed=BatteryService.integer(value);
        return parsed!=null&&parsed>=MIN_CURRENT&&parsed<=MAX_CURRENT&&parsed%FINE_CURRENT_STEP==0?parsed:0;
    }

    private void save(String key,String value){
        db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES(?,?)",new Object[]{key,value});
    }

    private void saveOverride(String key,String value){
        try{
            // The supervisor must know the ownership before any driver write.
            if(!value.isEmpty())forceLease.record(key,value);
            save(key,value);
            if(value.isEmpty())forceLease.record(key,value);
        }catch(IOException failure){throw new UncheckedIOException(failure);}
    }

    private boolean needsProtection(){
        return current>0||pendingCurrent>0||voltageResumeMv>0||voltageRestart||
            AccelerationVotes.thermalPauseOwned()||currentOverride.owned()||floatVoltage.owned();
    }

    private boolean hasOwnedState(){return coolDown.owned()||needsProtection();}

    private void rememberVoltageState(int resumeMv,boolean restarting)throws IOException{
        rememberVoltageState(resumeMv,restarting,false);
    }

    private void rememberVoltageState(int resumeMv,boolean restarting,boolean needsCooling)throws IOException{
        String value=resumeMv>0?boot+":"+resumeMv+(needsCooling?":thermal":""):restarting?boot+":restart":"";
        try{save(VOLTAGE_PAUSE_KEY,value);}
        catch(RuntimeException failure){throw new IOException("电压暂停状态保存失败。",failure);}
        if(voltageResumeMv!=resumeMv)voltageResumeAt=-1;
        voltageResumeMv=resumeMv;
        voltageRestart=restarting;
        voltageNeedsCooling=needsCooling;
    }

    private ChargingCompatibility compatibility(long now,boolean fresh){
        if(!wakeAlarm.getAsBoolean())return ChargingCompatibility.unavailable("充电后台唤醒不可用");
        if(hardware==null||fresh||now>=nextCompatibilityCheck){
            hardware=ChargingCompatibility.probe(forceLease.available());
            nextCompatibilityCheck=now+COMPATIBILITY_REFRESH_MS;
        }
        return hardware;
    }

    private String availabilityIssue(long now,ChargingCompatibility profile,Map<String,String> log){
        if(!profile.issue.isEmpty())return profile.issue;
        // Connection and negotiation readings are checked when taking control of a live session.
        if(profile.highestCell(log)==null)return "无法确认最高单芯电压";
        if(temperatureControl&&(BatteryService.readChargingBatteryTemperature(log)==null||shellTemperature(log,readShellTemperature(now))==null))
            return "电池或壳温读数不可用";
        if(!Core.validPercentage(batteryPercentage(log)))return "电量读数不可用";
        return "";
    }

    static String startIssue(PowerInputs.Result power,Map<String,String> log){
        if(power.online||Boolean.TRUE.equals(PowerInputs.parseOnline(log.get("wired_online")))||"1".equals(log.get("prop_status")))
            return "请断开充电器后开启";
        return power.known?"":"充电连接状态暂不可用";
    }

    static void checkTargetChange(boolean locked,int current,int requested)throws IOException{
        if(locked&&requested!=current)throw new IOException("充电加速运行中，暂不能调整目标温度。");
    }

    JSONObject snapshot(boolean enteringSettings)throws JSONException{
        synchronized(OplusVotes.class){
            if(enteringSettings&&!voltageLocked())refreshVoltages();
            long now=SystemClock.elapsedRealtime();
            ChargingCompatibility profile=compatibility(now,false);
            Map<String,String> log=BatteryService.readBatteryLog();
            String unavailable=availabilityIssue(now,profile,log);
            if(enabled&&!wired&&unavailable.isEmpty()&&now-metricsAt>=POLL_MS)readMetrics(now,profile,log);
            return putReadings(new JSONObject().put("enabled",enabled).put("temperatureControl",temperatureControl).put("target",target).put("originalMaxCurrent",originalMaxCurrent)
                .put("ppsCharging",enabled&&ppsCharging(log))
                .put("thirdPartyMaxCurrent",thirdPartyMaxCurrent).put("stableMode",currentControl.stableMode())
                .put("originalVoltage",original.resolve(originalPreference)).put("originalVoltageMax",original.max)
                .put("originalVoltageDefault",original.defaultMv)
                .put("thirdPartyVoltage",thirdParty.resolve(thirdPartyPreference)).put("thirdPartyVoltageMax",thirdParty.max)
                .put("thirdPartyVoltageDefault",thirdParty.defaultMv)
                .put("voltageLocked",voltageLocked()).put("targetLocked",targetLocked())
                .put("floatVoltageOwned",floatVoltage.owned())
                .put("configured",enabled||!temperatureControl||currentControl.stableMode()||target!=DEFAULT_TARGET||originalMaxCurrent!=DEFAULT_ORIGINAL_MAX_CURRENT||thirdPartyMaxCurrent!=DEFAULT_THIRD_PARTY_MAX_CURRENT||originalPreference!=0||thirdPartyPreference!=0)
                .put("available",unavailable.isEmpty()).put("unavailableReason",unavailable)
                .put("startIssue",!enabled&&unavailable.isEmpty()?startIssue(BatteryService.online(context),log):"")
                .put("coolDownStatus",coolDown.status())
                .put("managesCoolDown",enabled)
                .put("recovering",!enabled&&hasOwnedState()));
        }
    }

    private JSONObject putReadings(JSONObject out)throws JSONException{
        // The controller, power and protocol setpoint always use their original values.
        double shown=wired&&halveDisplayCurrent.getAsBoolean()?batteryCurrent/2:batteryCurrent;
        return out.put("readingAt",SystemClock.elapsedRealtimeNanos()).put("controlRevision",controlRevision)
            .put("status",enabled?status:hasOwnedState()?"已关闭，正在解除覆盖":"已关闭")
            .put("batteryTemperature",batteryTemp).put("shellTemperature",shellTemp)
            .put("highestCellMv",highestCell).put("targetCellMv",targetCellMv)
            .put("batteryCurrent",Core.finite(shown)?shown:JSONObject.NULL)
            .put("batteryPower",Core.finite(batteryPower)?batteryPower:JSONObject.NULL)
            .put("setCurrent",setCurrent>=0?setCurrent:JSONObject.NULL);
    }

    // Coalesce event bursts. Allow a little scheduler jitter before repeating a wired sample.
    static long readingDelay(long age,boolean changed,boolean wired){
        return Math.max(0,(changed?100:wired?POLL_MS+250:POLL_MS)-age);
    }

    // Wait releases the vote lock. A wired update reuses the completed control sample,
    // including its setpoint. Only the visible unplugged panel needs a separate refresh.
    JSONObject awaitReadings(long seen,long sentAt,java.util.function.BooleanSupplier paused)throws InterruptedException,JSONException{
        synchronized(OplusVotes.class){
            while(seen>=0&&!closed&&enabled){
                long delay=readingDelay(SystemClock.elapsedRealtime()-sentAt,controlRevision!=seen,wired);
                if(delay==0)break;
                OplusVotes.class.wait(delay);
            }
            if(closed||!enabled||paused.getAsBoolean())return null;
            long now=SystemClock.elapsedRealtime();
            if(!wired&&now-metricsAt>=POLL_MS&&hardware!=null&&hardware.issue.isEmpty())
                readMetrics(now,hardware,BatteryService.readBatteryLog());
            return putReadings(new JSONObject());
        }
    }

    void setEnabled(boolean enable)throws IOException{
        synchronized(OplusVotes.class){
            configure(enable,target,null);
        }
    }

    void configure(boolean enable,int requested,Integer requestedOriginalMax)throws IOException{
        configure(enable,requested,requestedOriginalMax,null);
    }

    void configure(boolean enable,int requested,Integer requestedOriginalMax,Integer requestedThirdPartyMax)throws IOException{
        configure(enable,requested,requestedOriginalMax,requestedThirdPartyMax,null,null);
    }

    void configure(boolean enable,int requested,Integer requestedOriginalMax,Integer requestedThirdPartyMax,Integer requestedOriginal,Integer requestedThirdParty)throws IOException{
        synchronized(OplusVotes.class){
            checkTargetChange(targetLocked(),target,requested);
            if(enable&&!enabled)refreshVoltages();
            int limit=requestedOriginalMax==null?originalMaxCurrent:requestedOriginalMax;
            int thirdPartyLimit=requestedThirdPartyMax==null?thirdPartyMaxCurrent:requestedThirdPartyMax;
            if(closed||!validTarget(requested)||!validOriginalMaxCurrent(limit)||!validThirdPartyMaxCurrent(thirdPartyLimit)||
                requestedOriginal!=null&&!original.accepts(requestedOriginal)||
                requestedThirdParty!=null&&!thirdParty.accepts(requestedThirdParty))throw new IOException("充电加速设置无效。");
            int originalSetting=requestedOriginal==null?originalPreference:requestedOriginal==original.defaultMv?0:requestedOriginal;
            int thirdPartySetting=requestedThirdParty==null?thirdPartyPreference:requestedThirdParty==thirdParty.defaultMv?0:requestedThirdParty;
            if(enable&&voltageLocked()&&(originalSetting!=originalPreference||thirdPartySetting!=thirdPartyPreference))
                throw new IOException("实际开始加速后不可调整极限电压。");
            long now=SystemClock.elapsedRealtime();
            if(enable){
                String unavailable=availabilityIssue(now,compatibility(now,true),BatteryService.readBatteryLog());
                if(!unavailable.isEmpty())throw new IOException(unavailable+"。");
            }
            if(enable==enabled&&requested==target&&limit==originalMaxCurrent&&thirdPartyLimit==thirdPartyMaxCurrent&&
                originalSetting==originalPreference&&thirdPartySetting==thirdPartyPreference&&(enable||!hasOwnedState()))return;
            boolean starting=enable&&!enabled;
            // Recheck under the same lock as the write, including tile and stale UI requests.
            if(starting){
                String issue=startIssue(BatteryService.online(context),BatteryService.readBatteryLog());
                if(!issue.isEmpty())throw new IOException(issue+"。");
            }
            applyConfiguration(enable,forceLease::restoreJournal,()->{
                save(KEY,"v2:"+(enable?"1":"0")+":"+requested+":"+limit+":"+thirdPartyLimit+":"+originalSetting+":"+thirdPartySetting);
                if(enable!=enabled||requested!=target)currentControl.reset();
                enabled=enable;ready=enable;target=requested;originalMaxCurrent=limit;thirdPartyMaxCurrent=thirdPartyLimit;
                originalPreference=originalSetting;thirdPartyPreference=thirdPartySetting;
                next=0;status="";
            },()->{
                if(starting)clearManualProtocolCurrents();
                status=syncCoolDown();
                readMetrics(now,compatibility(now,false),BatteryService.readBatteryLog());
            },()->{
                gaugeUpdate.charging(false);
                resetConnection();
                if(hasOwnedState())forceLease.restoreJournal();
                clearDisabledState();
            },wake);
        }
    }

    interface ConfigIo{void run()throws IOException;}

    static void applyConfiguration(boolean enable,ConfigIo prepareLease,Runnable commit,
                                   Runnable onEnabled,ConfigIo cleanup,Runnable wake)throws IOException{
        // Reject enable before either persisting it or exposing it to the collector.
        if(enable)try{prepareLease.run();}
        catch(IOException|UncheckedIOException|SecurityException failure){
            throw new IOException("充电加速监护初始化失败，设置未更改。",failure);
        }
        commit.run();
        try{
            if(enable)onEnabled.run();
            else try{cleanup.run();}
            catch(IOException|UncheckedIOException|SecurityException pending){
                // The disable was committed. Keep unresolved ownership for the collector to retry.
            }
        }finally{wake.run();}
    }

    void setTemperatureControl(boolean value)throws IOException{
        synchronized(OplusVotes.class){
            if(closed)throw new IOException("后台正在关闭。");
            if(temperatureControl!=value){
                save(TEMPERATURE_CONTROL_KEY,value?"1":"0");
                temperatureControl=value;
                currentControl.clearThermalSession();
                ready=false;
                if(enabled||hasOwnedState())next=0;
                wake.run();
            }
        }
    }

    void setStableMode(boolean value)throws IOException{
        synchronized(OplusVotes.class){
            if(closed)throw new IOException("后台正在关闭。");
            if(currentControl.stableMode()==value)return;
            save(STABLE_MODE_KEY,value?"1":"0");
            currentControl.setStableMode(value);
            targetCellMv=null;
            if(enabled){next=0;wake.run();}
        }
    }

    static boolean resettableField(String field){
        return "originalMaxCurrent".equals(field)||"thirdPartyMaxCurrent".equals(field)
            ||"originalVoltage".equals(field)||"thirdPartyVoltage".equals(field);
    }

    void resetField(String field)throws IOException{
        synchronized(OplusVotes.class){
            if(!resettableField(field))throw new IOException("充电加速设置无效。");
            if(!enabled)throw new IOException("充电加速已关闭。");
            // Keep unrelated settings under the same lock, even if the keypad stayed open.
            if(field.endsWith("Voltage")&&voltageLocked())throw new IOException("实际开始加速后不可调整极限电压。");
            configure(true,target,
                "originalMaxCurrent".equals(field)?DEFAULT_ORIGINAL_MAX_CURRENT:null,
                "thirdPartyMaxCurrent".equals(field)?DEFAULT_THIRD_PARTY_MAX_CURRENT:null,
                "originalVoltage".equals(field)?original.defaultMv:null,
                "thirdPartyVoltage".equals(field)?thirdParty.defaultMv:null);
        }
    }

    void reset()throws IOException{
        synchronized(OplusVotes.class){
            if(enabled)setEnabled(false);
            refreshVoltages();
            configure(false,DEFAULT_TARGET,DEFAULT_ORIGINAL_MAX_CURRENT,DEFAULT_THIRD_PARTY_MAX_CURRENT,original.defaultMv,thirdParty.defaultMv);
            setTemperatureControl(true);
            setStableMode(false);
            if(hasOwnedState())throw new IOException("充电加速的覆盖尚未完全解除。");
        }
    }

    long deadline(){return next;}
    long wakeDeadline(){return wakeForControl||currentOverride.owned()||floatVoltage.owned()||!enabled&&coolDown.owned()?next:Long.MAX_VALUE;}
    boolean ownsFloatVoltage(){return floatVoltage.owned();}
    boolean watchesPower(){return next!=Long.MAX_VALUE;}
    // The vendor can confirm a wired session even if Android's supply read failed.
    boolean connectedForControl(){return enabled&&wired&&unknownConnectionChecks==0;}
    boolean idleOffline(){return !watchesPower()||standby&&!wakeForControl;}
    boolean duplicateOfflineEvent(){
        synchronized(OplusVotes.class){
            return !watchesPower()||standby&&enabled&&ready&&!needsProtection()
                &&confirmedOffline(usbOnline(),BatteryService.readBatteryLog())&&!AccelerationVotes.hasUsbCoolDownVote();
        }
    }
    boolean enabled(){return enabled;}

    static boolean confirmedOffline(Boolean usb,Map<String,String> log){
        return Boolean.FALSE.equals(usb)&&"0".equals(log.get("wired_online"))
            &&"2".equals(log.get("prop_status"))&&!"1".equals(log.get("batt_full"));
    }

    static long pollInterval(boolean wired,boolean standby){
        return wired?POLL_MS:standby?STANDBY_POLL:IDLE_POLL;
    }

    static Boolean connection(Boolean usb,Boolean vendor,Boolean present,boolean voltageRecovery){
        if(Boolean.TRUE.equals(usb)||Boolean.TRUE.equals(vendor)||Boolean.TRUE.equals(present))return true;
        if(voltageRecovery&&!Boolean.FALSE.equals(present)&&!(Boolean.FALSE.equals(usb)&&Boolean.FALSE.equals(vendor)))
            return null;
        if(Boolean.FALSE.equals(usb)||Boolean.FALSE.equals(vendor)||Boolean.FALSE.equals(present))return false;
        return null;
    }

    // A missing reading is not an unplug. Only relax an unprotected stale session
    // when power events can immediately restart control on a new connection.
    static boolean fastCheck(boolean wired,boolean protection,boolean allowStandby,int unknownChecks){
        return protection||wired&&(!allowStandby||unknownChecks<3);
    }

    private Boolean observeConnection(Boolean usb,Map<String,String> log){
        Boolean vendor=PowerInputs.parseOnline(log.get("wired_online"));
        boolean recovery=voltageResumeMv>0||voltageRestart;
        boolean checkPresence=acceleratedThisConnection||handoffReason!=null||recovery||AccelerationVotes.thermalPauseOwned();
        Boolean present=checkPresence&&!Boolean.TRUE.equals(usb)&&!Boolean.TRUE.equals(vendor)
            ?PowerInputs.parseOnline(BatteryService.read(ChargingCompatibility.USB+"present")):null;
        Boolean connected=connection(usb,vendor,present,recovery);
        if(connected==null){
            if(recovery)wired=true;
            unknownConnectionChecks="1".equals(log.get("prop_status"))?0:Math.min(3,unknownConnectionChecks+1);
        }else{
            unknownConnectionChecks=0;
            if(connected&&!wired&&!voltageLocked())refreshVoltages();
            wired=connected;
            if(!connected)resetConnection();
        }
        return connected;
    }

    static boolean fullCheckDue(long now,long next,boolean force,boolean standby,boolean allowStandby){
        return force||now>=next||standby&&!allowStandby;
    }

    private static Boolean usbOnline(){
        return PowerInputs.parseOnline(BatteryService.read(ChargingCompatibility.USB+"online"));
    }

    void checkIfDue(boolean powerEvent,boolean force,boolean allowStandby){
        if(wired&&!wakeForControl&&!allowStandby)force=true;
        if(!watchesPower()||!powerEvent&&!fullCheckDue(SystemClock.elapsedRealtime(),next,force,standby,allowStandby))return;
        synchronized(OplusVotes.class){
            long now=SystemClock.elapsedRealtime();
            if(closed||!watchesPower())return;
            Map<String,String> log=null;
            if(!fullCheckDue(now,next,force,standby,allowStandby)){
                if(!powerEvent)return;
                // Recheck both inputs on every event. A duplicate must not push the deadline back.
                if(standby&&enabled&&ready&&!needsProtection()){
                    log=BatteryService.readBatteryLog();
                    if(confirmedOffline(usbOnline(),log)&&!AccelerationVotes.hasUsbCoolDownVote())return;
                }
            }
            standby=false;
            gaugeRead=false;
            try{
                // Even when compatibility or vote recovery fails, unplug must
                // invalidate the previous connection's one-second alarm.
                Boolean usb=null,connected=null,charging=null;
                if(enabled){
                    if(log==null)log=BatteryService.readBatteryLog();
                    usb=usbOnline();
                    connected=observeConnection(usb,log);
                    if(wired)charging=ChargingLog.isCharging(log);
                    if(Boolean.FALSE.equals(connected)||Boolean.FALSE.equals(charging))gaugeUpdate.charging(false);
                    else if(Boolean.TRUE.equals(connected)&&Boolean.TRUE.equals(charging))gaugeUpdate.charging(true);
                }
                forceLease.restoreJournal();
                if(enabled){
                    ChargingCompatibility profile=compatibility(now,false);
                    readMetrics(now,profile,log);
                    Integer chargeType=BatteryService.integer(log.get("charge_type"));
                    OplusVotes.Node reportedProtocol=protocol(chargeType);
                    int hot=Math.max(batteryTemp==null?Integer.MIN_VALUE:batteryTemp,shellTemp==null?Integer.MIN_VALUE:shellTemp);
                    boolean regulated=wired&&reportedProtocol!=null&&profile.supports(reportedProtocol);
                    Handoff handoff=regulated?temperatureRegion.policy(now,hot):null;
                    if(forceLease.available()){
                        if(!regulated)floatVoltage.reset();
                        else floatVoltage.observeCharging(now,charging,handoff);
                    }
                    String unavailable=ready?profile.issue:availabilityIssue(now,profile,log);
                    ready=unavailable.isEmpty();
                    if(ready){
                        String issue=syncCoolDown();
                        control(now,issue,log,connected!=null,hot,handoff,chargeType);
                        standby=allowStandby&&!wired&&confirmedOffline(usb,log)&&issue.isEmpty()
                            &&coolDown.status().isEmpty()&&!needsProtection();
                    }else{
                        try{
                            if(Boolean.FALSE.equals(connected))clearSessionState();
                            else releaseCurrents();
                        }finally{coolDown.restore();}
                        currentControl.reset();setCurrent=-1;targetCellMv=null;
                        status=unavailable;
                    }
                }else clearDisabledState();
            }catch(IOException|UncheckedIOException|SecurityException failure){
                try{releaseCurrents();}
                catch(IOException|UncheckedIOException|SecurityException cleanup){if(cleanup!=failure)failure.addSuppressed(cleanup);}
                currentControl.reset();setCurrent=-1;targetCellMv=null;
                status=currentOverride.owned()?"等待解除协议电流覆盖":failure.getMessage();
            }
            finally{
                wakeForControl=fastCheck(enabled&&wired,needsProtection(),allowStandby,unknownConnectionChecks);
                next=enabled||hasOwnedState()?now+pollInterval(wakeForControl,standby):Long.MAX_VALUE;
                if(voltageResumeAt>now)next=Math.min(next,voltageResumeAt);
                if(currentControl.clampDeadline()>now)next=Math.min(next,currentControl.clampDeadline());
                if(enabled&&wired){
                    if(!gaugeRead)readGauge(log);
                }else{
                    batteryCurrent=Double.NaN;
                    batteryPower=Double.NaN;
                }
                controlRevision++;
                OplusVotes.class.notifyAll();
            }
        }
    }

    void close(String stopReason){
        synchronized(OplusVotes.class){
            if(closed)return;
            closed=true;next=Long.MAX_VALUE;
            gaugeUpdate.charging(false);
            // Carry a voltage stop through a same-boot daemon handoff.
            boolean keepPause=stopReason==null||"framework_restarted".equals(stopReason)||
                (voltageResumeMv>0||voltageRestart)&&"service_updated".equals(stopReason);
            try{if(keepPause)releaseCurrents();else clearSessionState();}
            catch(IOException ignored){}
            finally{floatVoltage.reset();coolDown.restore();}
        }
    }

    private Integer readShellTemperature(long now){
        if(shellSensor==null&&now>=nextShellSensorSearch){
            nextShellSensorSearch=now+60_000;
            try(DirectoryStream<Path> zones=Files.newDirectoryStream(THERMAL_ZONES,"thermal_zone*")){
                for(Path zone:zones){
                    String type=BatteryService.read(zone.resolve("type").toString());
                    Path temp=zone.resolve("temp");
                    if(!Files.isReadable(temp))continue;
                    if("shell_back".equals(type)){
                        shellSensor=temp;
                        break;
                    }
                    if(shellSensor==null&&("shell".equals(type)||"skin".equals(type)||"skin-therm".equals(type)))
                        shellSensor=temp;
                }
            }catch(IOException ignored){}
        }
        if(shellSensor==null)return null;
        Integer raw=BatteryService.integer(BatteryService.read(shellSensor.toString()));
        if(raw!=null&&raw>=-40000&&raw<=125000)return raw/100;
        shellSensor=null;
        return null;
    }

    private int readGauge(Map<String,String> log){
        int cells=hardware!=null&&hardware.cells>0?hardware.cells:BatteryService.detectCellCount();
        Core.Reading gauge=BatteryService.readChargingGauge(context,cells,log);
        batteryCurrent=gauge.chargingCurrent();
        batteryPower=gauge.power();
        gaugeRead=true;
        return cells;
    }

    private void readMetrics(long now,ChargingCompatibility profile,Map<String,String> log){
        metricsAt=now;
        batteryTemp=BatteryService.readChargingBatteryTemperature(log);
        highestCell=profile.highestCell(log);
        shellTemp=shellTemperature(log,readShellTemperature(now));
    }

    private static Integer shellTemperature(Map<String,String> log,Integer sensor){
        Integer vendor=BatteryService.chargingTemperature(log.get("shell_temp"));
        if(sensor==null)return vendor;
        return vendor==null?sensor:Math.max(sensor,vendor);
    }

    private String usbCoolDownIssue(){
        if(!AccelerationVotes.hasUsbCoolDownVote())return "";
        coolDown.restore();
        return "USB 降温保护生效，已交还厂商控流。";
    }

    private String syncCoolDown(){
        // The acceleration switch owns level zero independently of extra temperature control.
        String issue=usbCoolDownIssue();
        if(enabled&&issue.isEmpty())coolDown.engage();
        return issue;
    }

    private void control(long now,String coolDownIssue,Map<String,String> log,boolean known,
                         int hot,Handoff handoff,Integer chargeType)throws IOException{
        setCurrent=-1;targetCellMv=null;
        batteryCurrent=Double.NaN;
        batteryPower=Double.NaN;
        if(!wired){
            if(known)releaseControl();
            else{releaseOverride();currentControl.reset();}
            status=known?"等待连接充电器":"暂未读到有线连接状态";
            return;
        }
        OplusVotes.Node reportedProtocol=protocol(chargeType);
        boolean protectionOwned=voltageResumeMv>0||AccelerationVotes.thermalPauseOwned();
        // A pause can temporarily hide the negotiated protocol. Finish its recovery,
        // but never start a new controller on a vendor-managed connection.
        if(handoff==null&&!protectionOwned){
            releaseControl(true);
            if(!coolDownIssue.isEmpty())status=coolDownIssue;
            else if(!coolDown.status().isEmpty())status=coolDown.status();
            else if(reportedProtocol!=null)status="当前快充协议接口不兼容，系统控流";
            else if(coolDownOnly(known,chargeType))status=Integer.valueOf(14).equals(chargeType)?"SVOOC · 厂商控流":"厂商控流";
            else status="等待充电协议";
            return;
        }
        if(handoffReason!=null&&!protectionOwned){
            handoffToSystem(handoffReason);
            return;
        }
        String adapter=reportedProtocol!=null?BatteryService.read(BatteryService.BAT+"ppschg_ing"):null;
        Group group=AdapterVoltage.group(chargeType,adapter);
        boolean thirdPartyAdapter=group==Group.THIRD_PARTY;
        double percentage=batteryPercentage(log);
        boolean reachedHandoff=handoff!=null&&(handoffReason!=null||handoff.bySoc(known,percentage,acceleratedThisConnection,thirdPartyAdapter));
        if(reachedHandoff&&!protectionOwned){
            int threshold=handoff.percent(thirdPartyAdapter);
            handoffToSystem(percentage>=threshold?"已达 "+threshold+"%，系统控流":
                "电量超过 "+handoff.initialMaxPercent(thirdPartyAdapter)+"%，系统控流");
            return;
        }

        double inputMv=known?ChargingCompatibility.inputMv(log):Double.NaN;
        OplusVotes.Node active=handoff!=null&&inputMv>=FIVE_VOLT_INPUT_LIMIT_MV?reportedProtocol:null;
        ChargingCurrentControl.Stage stage=Core.validPercentage(percentage)?
            ChargingCurrentControl.Stage.fromPercentage(percentage,HIGH_SOC_PERCENT):ChargingCurrentControl.Stage.PRIMARY;
        int limitMv=thirdPartyAdapter?thirdParty.resolve(thirdPartyPreference):original.resolve(originalPreference);
        int observedType=active==null?-1:chargeType;
        boolean protocolChanged=observedType!=protocolType||group!=voltageGroup;
        if(protocolChanged)currentControl.reset();
        int ceiling=Integer.MAX_VALUE;
        if(active==OplusVotes.Node.PPS_CURR||active==OplusVotes.Node.UFCS_CURR){
            if(voltageCurve==null||voltageCurve.protocol!=active){
                Path tree=active==OplusVotes.Node.PPS_CURR?UFCS_TREE.resolveSibling("oplus,pps_charge"):UFCS_TREE;
                if(Files.notExists(tree))tree=Paths.get("/proc/device-tree/soc").resolve(tree.getFileName());
                voltageCurve=new ProtocolVoltageCurve(tree,active,BatteryService.readBatteryType());
            }
            Integer vendorShell=BatteryService.chargingTemperature(log.get("shell_temp"));
            ceiling=voltageCurve.ceiling(adapter,batteryTemp,vendorShell!=null?vendorShell:shellTemp);
        }else voltageCurve=null;
        VoltageLimits voltageLimits=currentControl.observe(now,batteryTemp,shellTemp,highestCell,
            new VoltageLimits(limitMv,stage,false,ceiling),thirdPartyAdapter);
        boolean voltageDemand=currentControl.voltageNeedsReduction();
        boolean validTemperatures=known&&batteryTemp!=null&&shellTemp!=null;
        // Only finish a physical pause inherited from an earlier version on this boot.
        // New voltage crossings are handled by the protocol current controller.
        if(voltageResumeMv>0){
            boolean needsCooling=temperatureControl&&(shouldPause(hot,target)||voltageNeedsCooling);
            boolean recovered=voltageRecovered(now,voltageLimits,validTemperatures,hot,percentage,needsCooling);
            finishLegacyVoltagePause(recovered,needsCooling);
            return;
        }
        if(temperatureControl&&shouldPause(hot,target)){
            setCurrent=0;
            currentControl.reset();
            try{AccelerationVotes.setThermalPause(true);}
            finally{releaseOverride();}
            status="温控暂停充电";
            return;
        }
        boolean fiveVoltInput=inputMv>0&&inputMv<FIVE_VOLT_INPUT_LIMIT_MV;
        if(temperatureControl&&!validTemperatures){
            releaseOverride();
            boolean paused=AccelerationVotes.thermalPauseOwned();
            if(paused)AccelerationVotes.setThermalPause(true);
            if(paused||!known||!fiveVoltInput&&!requiresMinimum(hot,target)&&!voltageDemand){
                status=known?"温度读取不完整":"暂未读到有线连接状态";
                return;
            }
        }
        if(AccelerationVotes.thermalPauseOwned()){
            releaseOverride();
            if(temperatureControl&&!canResume(validTemperatures,hot,target)){
                setCurrent=0;
                AccelerationVotes.setThermalPause(true);
                currentControl.reset();
                status="温控暂停充电";
                return;
            }
            AccelerationVotes.setThermalPause(false);
            if(temperatureControl)currentControl.resumeThermal();
            if(reachedHandoff)return;
        }

        if(!Core.validPercentage(percentage)){
            releaseControl(true);
            status="电量读取不完整，系统控流";
            return;
        }
        if(!coolDownIssue.isEmpty()){
            releaseCurrents();
            currentControl.reset();
            status=coolDownIssue;
            return;
        }
        if(protocolChanged||pendingCurrent>0||active==null&&current>0||currentOverride.needsRelease(active)){
            releaseOverride();
            releaseLegacyCurrent();
            protocolType=observedType;
            voltageGroup=group;
        }
        if(active==null){
            releaseOverride();
            currentControl.reset();
            status=fiveVoltInput?"5 V 输入，厂商控流":"等待支持的快充协议";
            return;
        }

        if(current>0)releaseLegacyCurrent();
        if(known&&(!temperatureControl||validTemperatures)&&highestCell!=null&&"0".equals(log.get("batt_full"))&&
            OplusVotes.readSwitch(OplusVotes.CHARGING_ENABLE)){
            controlDirect(now,active,stage,handoff,log);
            if(setCurrent>0)targetCellMv=currentControl.activeLimits().targetMv;
        }else{
            releaseOverride();
            currentControl.reset();
            status="等待有效的快充状态";
        }
    }

    private boolean voltageRecovered(long now,VoltageLimits limits,boolean validTemperatures,int hot,double percentage,boolean needsCooling){
        boolean temperatureReady=!needsCooling||canResume(validTemperatures,hot,target);
        return voltageResumeAt>=0&&now>=voltageResumeAt&&
            (!temperatureControl||validTemperatures&&temperatureReady&&!shouldPause(hot,target))&&
            Core.validPercentage(percentage)&&highestCell!=null&&highestCell<=Math.min(voltageResumeMv,limits.baseTargetMv);
    }

    private void finishLegacyVoltagePause(boolean recovered,boolean needsCooling)throws IOException{
        currentControl.reset();
        if(recovered){
            releaseOverride();
            AccelerationVotes.setThermalPause(false);
            rememberVoltageState(0,true);
            if(needsCooling)currentControl.resumeThermal();
            status="电压回落，等待快充恢复";
            return;
        }
        setCurrent=0;
        try{
            if(needsCooling!=voltageNeedsCooling)rememberVoltageState(voltageResumeMv,false,needsCooling);
        }
        finally{
            try{
                AccelerationVotes.setThermalPause(true);
                if(voltageResumeAt<0)voltageResumeAt=SystemClock.elapsedRealtime()+VOLTAGE_PAUSE_MS;
            }finally{releaseOverride();}
        }
        status=needsCooling?"电压和温控保护暂停充电":"电压保护暂停充电";
    }

    private void handoffToSystem(String reason)throws IOException{
        // Keep the original reason across polls and retries, until unplugged.
        if(handoffReason==null)handoffReason=reason;
        releaseControl();
        currentControl.clearLimitedRise();
        status=handoffReason;
    }

    private void resetConnection(){
        voltageCurve=null;
        acceleratedThisConnection=false;
        handoffReason=null;
        temperatureRegion.reset();
        currentControl.resetConnection();
    }

    private void controlDirect(long now,OplusVotes.Node active,ChargingCurrentControl.Stage stage,Handoff handoff,Map<String,String> log)throws IOException{
        if(!AccelerationVotes.thermalPauseAvailable())throw new IOException("暂停充电接口不可用。");
        if(Boolean.TRUE.equals(OplusVotes.modeEnabled(OplusVotes.Node.PLC))||
            Boolean.TRUE.equals(OplusVotes.modeEnabled(OplusVotes.Node.WIRED_CHARGE_SUSPEND)))
            throw new IOException("旁路或禁止充电生效，已交还厂商控流。");
        if(!AccelerationVotes.protocolAllowsCharging(active))throw new IOException("厂商限制当前快充协议，已交还系统控流。");
        AccelerationVotes.CurrentVotes live=readDirectVotes(active);
        boolean forced=live.forced;
        boolean sameNode=currentOverride.ownsNode(active);
        if(!sameNode)currentControl.forgetVote();
        if(!live.permitsControl(sameNode)){
            releaseOverride();
            currentControl.reset();
            status="等待有效的快充状态";
            return;
        }
        int configuredLimit=voltageGroup.maxCurrent(originalMaxCurrent,thirdPartyMaxCurrent);
        int cells=readGauge(log);
        ChargingCurrentControl.Decision plan=currentControl.decide(now,target,configuredLimit,live.effective,forced,
            voltageRestart,stage,batteryCurrent,temperatureControl,handoff,cells);
        if(plan.voltageHandoff){
            handoffToSystem(plan.status+"，系统控流");
            return;
        }
        setCurrent=plan.demand;
        String usbIssue=usbCoolDownIssue();
        if(!usbIssue.isEmpty())throw new IOException(usbIssue);
        forceLease.renew();
        currentOverride.apply(active,plan.output,forced&&plan.output==live.effective);
        currentControl.applied(plan,SystemClock.elapsedRealtime());
        acceleratedThisConnection=true;
        if(voltageRestart)rememberVoltageState(0,false);
        status=(stage==ChargingCurrentControl.Stage.HIGH_SOC?"快充后段 · ":"快充前段 · ")+plan.status;
    }

    private AccelerationVotes.CurrentVotes readDirectVotes(OplusVotes.Node active)throws IOException{
        AccelerationVotes.CurrentVotes live=AccelerationVotes.readCurrentVotes(active);
        if(live==null||live.effective>ChargingCompatibility.MAX_DRIVER_CURRENT)
            throw new IOException("当前协议的电流投票不可用。");
        if(live.forced&&!currentOverride.owns(active,live.effective))
            throw new IOException("手动电流覆盖生效，充电加速待命。");
        return live;
    }

    private void clearManualProtocolCurrents(){
        for(OplusVotes.Node node:ChargingCompatibility.PROTOCOLS){
            if(currentOverride.ownsNode(node))continue;
            try{
                Path active=node.directory.resolve("force_active");
                if(Files.isReadable(active)&&OplusVotes.readSwitch(active))OplusVotes.apply(node,null,null);
            }catch(IOException ignored){}
        }
    }

    private void releaseOverride()throws IOException{
        currentOverride.release();
    }

    void beforeManualOverride(OplusVotes.Node node)throws IOException{
        if(currentOverride.ownsNode(node)){
            currentOverride.release();
        }
        if(node==OplusVotes.Node.COOL_DOWN){
            if(enabled)throw new IOException("充电加速已固定降温档位为 0。");
            coolDown.restore();
            if(coolDown.owned())throw new IOException(coolDown.status());
        }
    }

    // The settings hint follows the reported charger, including when the vendor owns current control.
    static boolean ppsCharging(Map<String,String> log){
        return protocol(BatteryService.integer(log.get("charge_type")))==OplusVotes.Node.PPS_CURR
            &&!"0".equals(log.get("wired_online"))&&Boolean.TRUE.equals(ChargingLog.isCharging(log));
    }

    static boolean coolDownOnly(boolean connected,Integer type){
        return connected&&type!=null&&type>0&&protocol(type)==null;
    }

    static OplusVotes.Node protocol(Integer type){
        if(type==null)return null;
        switch(type){
            case 8:return OplusVotes.Node.PPS_CURR;
            case 15:return OplusVotes.Node.UFCS_CURR;
            default:return null;
        }
    }

    private static double batteryPercentage(Map<String,String> log){
        double level=BatteryService.num(log.get("ui_soc"));
        return Core.validPercentage(level)?level:BatteryService.num(BatteryService.read(BatteryService.PS+"battery/capacity"));
    }

    private static EnumMap<OplusVotes.Node,AccelerationVotes.CurrentVotes> readVotes()throws IOException{
        EnumMap<OplusVotes.Node,AccelerationVotes.CurrentVotes> votes=new EnumMap<>(OplusVotes.Node.class);
        // Old BCC overrides could also affect VOOC. Keep checking all three on cleanup.
        for(OplusVotes.Node node:EnumSet.of(OplusVotes.Node.PPS_CURR,OplusVotes.Node.UFCS_CURR,OplusVotes.Node.VOOC_CURR)){
            AccelerationVotes.CurrentVotes view=AccelerationVotes.readCurrentVotes(node);
            if(view!=null)votes.put(node,view);
        }
        return votes;
    }

    private boolean hasForeignCurrent(EnumMap<OplusVotes.Node,AccelerationVotes.CurrentVotes> votes){
        for(AccelerationVotes.CurrentVotes view:votes.values()){
            if(view.bcc!=0&&!ownsCurrent(view.bcc))return true;
        }
        return false;
    }

    private boolean hasOwnedCurrent(EnumMap<OplusVotes.Node,AccelerationVotes.CurrentVotes> votes){
        for(AccelerationVotes.CurrentVotes view:votes.values()){
            if(ownsCurrent(view.bcc))return true;
        }
        return false;
    }

    private boolean ownsCurrent(int value){
        return value>0&&(value==current||value==pendingCurrent||value==alternatePendingCurrent);
    }

    private void releaseLegacyCurrent()throws IOException{
        if(current==0&&pendingCurrent==0)return;
        EnumMap<OplusVotes.Node,AccelerationVotes.CurrentVotes> votes=readVotes();
        if(hasOwnedCurrent(votes)){
            if(hasForeignCurrent(votes))throw new IOException("等待厂商电流控制结束后清理温控限流。");
            AccelerationVotes.clearLegacyThermalCurrent();
            if(hasOwnedCurrent(readVotes()))throw new IOException("等待协议驱动释放温控限流。");
        }
        try{save(CURRENT_KEY,"");}
        catch(RuntimeException failure){throw new IOException("温控限流状态保存失败。",failure);}
        current=pendingCurrent=alternatePendingCurrent=0;
    }

    private void releaseCurrents()throws IOException{
        IOException failure=null;
        try{releaseOverride();}catch(IOException error){failure=error;}
        try{releaseLegacyCurrent();}catch(IOException error){
            if(failure==null)failure=error;else failure.addSuppressed(error);
        }
        if(failure!=null)throw failure;
    }

    private void clearSessionState()throws IOException{
        batteryTemp=shellTemp=highestCell=null;
        setCurrent=-1;targetCellMv=null;batteryCurrent=Double.NaN;
        releaseControl();
        status="";
    }

    private void clearDisabledState()throws IOException{
        wired=false;
        unknownConnectionChecks=0;
        floatVoltage.reset();
        try{clearSessionState();}
        finally{coolDown.restore();}
    }

    private void releaseControl()throws IOException{
        releaseControl(false);
    }

    private void releaseControl(boolean keepVoltageRestart)throws IOException{
        voltageCurve=null;
        protocolType=-1;
        voltageGroup=Group.UNKNOWN;
        currentControl.reset();
        IOException failure=null;
        try{releaseCurrents();}catch(IOException error){failure=error;}
        try{
            AccelerationVotes.setThermalPause(false);
            if(voltageResumeMv>0||voltageRestart&&!keepVoltageRestart)rememberVoltageState(0,false);
        }catch(IOException error){
            if(failure==null)failure=error;
            else failure.addSuppressed(error);
        }
        if(failure!=null)throw failure;
    }
}
