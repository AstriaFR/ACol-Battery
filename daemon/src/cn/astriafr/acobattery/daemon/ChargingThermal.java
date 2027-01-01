package cn.astriafr.acobattery.daemon;

import android.database.sqlite.SQLiteDatabase;
import android.os.SystemClock;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.EnumMap;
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
    private static final String ADVANCED_TARGET_KEY="charge_advanced_target_v1";
    private static final String STABLE_MODE_KEY="charge_stable_voltage_v1";
    static final String PAUSE_KEY="charge_thermal_pause_v1";
    static final String CURRENT_KEY="charge_thermal_current_v1";
    static final String VOLTAGE_PAUSE_KEY="charge_voltage_pause_v1";
    static final int DEFAULT_TARGET=420, DEFAULT_ADVANCED_TARGET=450;
    private static final int MIN_TARGET=380, MAX_TARGET=450, TARGET_STEP=10;
    private static final int MIN_ADVANCED_TARGET=400, MAX_ADVANCED_TARGET=470;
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
    private final AdvancedCharging advanced;
    ChargeEvents events(){return advanced.events;}
    private final ShellTemperature shellSimulation;
    private volatile boolean simulateShell;
    private final ChargingFloatVoltage floatVoltage;
    private final GaugeUpdate gaugeUpdate;
    private final ChargingTemperatureRegion temperatureRegion=new ChargingTemperatureRegion();
    private volatile long next=Long.MAX_VALUE;
    private volatile boolean standby;
    private volatile boolean wakeForControl;
    private volatile boolean shellCharging;
    private int unknownConnectionChecks;
    private volatile boolean wired,enabled;
    private AdvancedChargeSettings pro;
    private int basicShellTarget=ShellTemperature.DEFAULT_TARGET,pauseTarget=DEFAULT_TARGET;
    private long advancedShellRetryAt;
    private boolean closed;
    private int target=DEFAULT_TARGET,originalMaxCurrent=DEFAULT_ORIGINAL_MAX_CURRENT,thirdPartyMaxCurrent=DEFAULT_THIRD_PARTY_MAX_CURRENT;
    private AdapterVoltage original,thirdParty;
    private ProtocolVoltageCurve voltageCurve;
    private int originalPreference,thirdPartyPreference;
    private Group voltageGroup=Group.UNKNOWN;
    private int current,pendingCurrent,alternatePendingCurrent;
    private int setCurrent=-1;
    private double batteryCurrent=Double.NaN,batteryPower=Double.NaN;
    private Integer batteryTemp,highestCell,targetCellMv;
    private ShellTemperature.Reading shell=ShellTemperature.Reading.EMPTY;
    private final ShellTemperature.Sampler shellSampler=new ShellTemperature.Sampler(THERMAL_ZONES);
    private ChargingCompatibility hardware;
    private long nextCompatibilityCheck;
    private boolean ready;
    private int voltageResumeMv;
    private long voltageResumeAt=-1;
    private boolean voltageRestart,voltageNeedsCooling;
    private boolean acceleratedThisConnection;
    private String handoffReason;
    private boolean handoffBySoc;
    private int protocolType=-1;
    private boolean gaugeRead;
    private long controlRevision,metricsAt=-POLL_MS;
    private final BooleanSupplier halveDisplayCurrent,screenOn;
    private String status="";

    ChargingThermal(Main host,GaugeUpdate gaugeUpdate){
        this(host.db,host.data,host.boot,host::wakeCollector,()->(host.capabilities&Main.CAP_WAKE_ALARM)!=0,host.ctx,()->host.cellProfile.count==1,
            ()->host.screenState.known&&host.normalTrack.sampling.interactive,gaugeUpdate);
    }

    ChargingThermal(SQLiteDatabase db,File data,String boot,Runnable wake,GaugeUpdate gaugeUpdate){
        this(db,data,boot,wake,()->false,null,()->false,()->false,gaugeUpdate);
    }

    private ChargingThermal(SQLiteDatabase db,File data,String boot,Runnable wake,BooleanSupplier wakeAlarm,android.content.Context context,BooleanSupplier halveDisplayCurrent,BooleanSupplier screenOn,GaugeUpdate gaugeUpdate){
        this.gaugeUpdate=gaugeUpdate;
        this.halveDisplayCurrent=halveDisplayCurrent;
        this.screenOn=screenOn;
        this.context=context;
        this.db=db;this.boot=boot;this.wake=wake;this.wakeAlarm=wakeAlarm;
        String settings=RecordStore.runtimeValue(db,KEY),pauseOwner=RecordStore.runtimeValue(db,PAUSE_KEY);
        String currentOwner=RecordStore.runtimeValue(db,CURRENT_KEY),voltagePauseOwner=RecordStore.runtimeValue(db,VOLTAGE_PAUSE_KEY);
        String coolDownOwner=RecordStore.runtimeValue(db,ChargingCoolDown.KEY),protocolOwner=RecordStore.runtimeValue(db,ChargingCurrentOverride.KEY);
        forceLease=new ChargingForceLease(data,boot,protocolOwner,coolDownOwner);
        shellSimulation=new ShellTemperature(THERMAL_ZONES,data,boot);
        int shellTarget=ShellTemperature.parseTarget(RecordStore.runtimeValue(db,ShellTemperature.TARGET_KEY));
        if(shellTarget>=0)basicShellTarget=shellTarget;
        floatVoltage=new ChargingFloatVoltage(forceLease,temperatureRegion);
        coolDown=new ChargingCoolDown(boot,coolDownOwner,value->saveOverride(ChargingCoolDown.KEY,value));
        currentOverride=new ChargingCurrentOverride(boot,protocolOwner,value->saveOverride(ChargingCurrentOverride.KEY,value));
        advanced=new AdvancedCharging(data,forceLease,currentOverride,RecordStore.runtimeValue(db,AdvancedCharging.KEY),currentControl);
        pro=AdvancedChargeSettings.restore(RecordStore.runtimeValue(db,ADVANCED_TARGET_KEY));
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
        advanced.bindVoltageState(boot,RecordStore.runtimeValue(db,AdvancedCharging.VOLTAGE_KEY),enabled,
            value->save(AdvancedCharging.VOLTAGE_KEY,value));
        simulateShell=enabled&&forceLease.available()&&
            ShellTemperature.restoreEnabled(enabled,shellSimulation.available(SystemClock.elapsedRealtime()),
                RecordStore.runtimeValue(db,ShellTemperature.KEY));
        values=pauseOwner.split(":",-1);
        Boolean manual=(values.length==2||values.length==3)&&Core.sameBoot(values[0],boot)&&values[1].matches("[01]")?"1".equals(values[1]):null;
        pauseTarget=resumeTarget(manual!=null&&values.length==3?values[2]:"",target);
        AccelerationVotes.loadThermalPause(manual,value->save(PAUSE_KEY,value==null?"":boot+":"+(value?"1":"0")+":"+pauseTarget));
        values=currentOwner.split(":",-1);
        if(values.length==4&&Core.sameBoot(values[0],boot)){
            current=savedCurrent(values[1]);pendingCurrent=savedCurrent(values[2]);
            Integer alternate=BatteryService.integer(values[3]);
            if(pendingCurrent>0&&alternate!=null&&(alternate==pendingCurrent/2||alternate==pendingCurrent*2))
                alternatePendingCurrent=alternate;
        }
        if(monitorsCharging()||hasOwnedState())next=0;
    }

    static int restoreTarget(Integer saved){
        // Keep older whole-degree settings and round legacy half steps down before clamping.
        if(saved==null||saved<370||saved>470||saved%5!=0)return DEFAULT_TARGET;
        return Math.max(MIN_TARGET,Math.min(MAX_TARGET,saved-saved%TARGET_STEP));
    }
    static int restoreAdvancedTarget(Integer saved){
        if(saved==null||saved<400||saved>MAX_ADVANCED_TARGET||saved%TARGET_STEP!=0)return DEFAULT_ADVANCED_TARGET;
        return Math.max(MIN_ADVANCED_TARGET,saved);
    }
    static boolean validTarget(int value){return value>=MIN_TARGET&&value<=MAX_TARGET&&value%TARGET_STEP==0;}
    static boolean validAdvancedTarget(int value){
        return value>=MIN_ADVANCED_TARGET&&value<=MAX_ADVANCED_TARGET&&value%TARGET_STEP==0;
    }
    static int parseAdvancedTarget(String raw){
        if(raw==null||!raw.matches("[0-9]{3}"))return -1;
        int value=Integer.parseInt(raw);
        return validAdvancedTarget(value)?value:-1;
    }
    static int resumeTarget(String saved,int fallback){
        // Either mode may own a pending pause, even after the protocol disappears.
        if(saved==null||!saved.matches("[0-9]{3}"))return fallback;
        int value=Integer.parseInt(saved);
        return validTarget(value)||validAdvancedTarget(value)?value:fallback;
    }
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
        return targetLocked(enabled,currentOverride.owned()||advanced.owned(),voltageResumeMv>0||AccelerationVotes.thermalPauseOwned());
    }

    private boolean voltageLocked(){
        return enabled&&(acceleratedThisConnection||advanced.owned()||currentOverride.owned()||voltageResumeMv>0||AccelerationVotes.thermalPauseOwned());
    }

    static void discardImported(SQLiteDatabase db){
        db.delete("runtime","key IN (?,?,?,?,?,?,?,?,?,?,?,?)",new String[]{AdvancedCharging.KEY,ADVANCED_TARGET_KEY,AdvancedCharging.VOLTAGE_KEY,
            KEY,ShellTemperature.KEY,ShellTemperature.TARGET_KEY,Pd20W.KEY,PAUSE_KEY,VOLTAGE_PAUSE_KEY,CURRENT_KEY,ChargingCoolDown.KEY,ChargingCurrentOverride.KEY});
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
        return advanced.owned()||current>0||pendingCurrent>0||voltageResumeMv>0||voltageRestart||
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
        if(forceLease.restoreBlocked())return ChargingCompatibility.unavailable(ChargingForceLease.RESTORE_ISSUE);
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
        if(BatteryService.readChargingBatteryTemperature(log)==null||readShellTemperature(now,log).control==null)
            return "电池或壳温读数不可用";
        if(!Core.validPercentage(controlSoc(log)))return "电量读数不可用";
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
            return putReadings(new JSONObject().put("enabled",enabled).put("advancedTarget",pro.target)
                .put("advancedShellTarget",pro.shell).put("advancedShellMin",pro.minShell())
                .put("advancedOriginalMaxCurrent",pro.original).put("advancedThirdPartyMaxCurrent",pro.thirdParty)
                .put("target",target).put("originalMaxCurrent",originalMaxCurrent)
                .put("ppsCharging",enabled&&ppsCharging(log))
                .put("thirdPartyMaxCurrent",thirdPartyMaxCurrent).put("stableMode",currentControl.stableMode())
                .put("originalVoltage",original.resolve(originalPreference)).put("originalVoltageMax",original.max)
                .put("originalVoltageDefault",original.defaultMv)
                .put("thirdPartyVoltage",thirdParty.resolve(thirdPartyPreference)).put("thirdPartyVoltageMax",thirdParty.max)
                .put("thirdPartyVoltageDefault",thirdParty.defaultMv)
                .put("voltageLocked",voltageLocked()).put("targetLocked",targetLocked())
                .put("floatVoltageOwned",floatVoltage.owned())
                .put("configured",advanced.configured()||enabled||pro.configured()||currentControl.stableMode()||target!=DEFAULT_TARGET||originalMaxCurrent!=DEFAULT_ORIGINAL_MAX_CURRENT||thirdPartyMaxCurrent!=DEFAULT_THIRD_PARTY_MAX_CURRENT||originalPreference!=0||thirdPartyPreference!=0)
                .put("available",unavailable.isEmpty()).put("unavailableReason",unavailable)
                .put("startIssue",!enabled&&unavailable.isEmpty()?startIssue(BatteryService.online(context),log):"")
                .put("coolDownStatus",coolDown.status())
                .put("managesCoolDown",enabled)
                .put("shellSimulation",simulateShell)
                .put("shellTarget",basicShellTarget)
                .put("shellAvailable",simulateShell||forceLease.available()&&shellSimulation.available(now))
                .put("recovering",!enabled&&(hasOwnedState()||shellSimulation.active())));
        }
    }

    private JSONObject putReadings(JSONObject out)throws JSONException{
        // The controller, power and protocol setpoint always use their original values.
        double shown=halveDisplayCurrent.getAsBoolean()?batteryCurrent/2:batteryCurrent;
        return out.put("readingAt",SystemClock.elapsedRealtimeNanos()).put("controlRevision",controlRevision)
            .put("status",enabled?status:(hasOwnedState()||shellSimulation.active())?"已关闭，正在解除覆盖":"已关闭")
            .put("advancedEnabled",advanced.enabled()).put("advancedSource",advanced.source())
            .put("advancedNode",advanced.activeNode()).put("advancedOutput",advanced.output())
            .put("advancedState",advanced.state()).put("advancedPending",advanced.recovering())
            .put("shellSimulationActive",shellSimulation.applied())
            .put("batteryTemperature",batteryTemp).put("shellTemperature",shell.control)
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

    JSONObject advancedCommand(String command,String token,String arg)throws IOException,JSONException{
        synchronized(OplusVotes.class){
            if(closed||!AdvancedCharging.valid(command,token,arg))throw new IOException("进阶操作无效");
            long now=SystemClock.elapsedRealtime();
            boolean read="check".equals(command)||"state".equals(command);
            boolean ppsSetting=AdvancedCharging.ppsSetting(command);
            boolean enable="enable".equals(command)||ppsSetting&&"1".equals(arg);
            AdvancedChargeDevice checked=null;
            if(read||enable){
                boolean fresh=enable||"check".equals(command);
                ChargingCompatibility profile=compatibility(now,fresh);
                String issue=availabilityIssue(now,profile,BatteryService.readBatteryLog());
                checked=advanced.inspect(now,profile,issue,fresh);
            }
            if(!read){
                advanced.configure(command,token,arg,checked,value->save(AdvancedCharging.KEY,value));
                try{
                    boolean disable="disable".equals(command);
                    try{
                        if((disable&&advanced.owned())||(ppsSetting&&advanced.ownsPps())){
                            releaseCurrents();
                            events().exit(now,disable?"已停用进阶模式":"PPS 参数变更");
                            currentControl.reset();
                            protocolType=-1;setCurrent=-1;targetCellMv=null;
                            status=enabled?(advanced.enabled()?"等待协议复核":"等待基础模式"):"";
                        }
                    }finally{if(disable)advanced.disableProtection();}
                }finally{
                    if(enabled||hasOwnedState())next=0;
                    wake.run();
                }
            }
            return advanced.page(enabled,status);
        }
    }

    void checkDataIdentity(long now)throws IOException{
        synchronized(OplusVotes.class){
            if(!closed&&advanced.cleared(now)){
                // Android clearing app storage does not clear the independent root database.
                if(enabled)setEnabled(false);
                reset();
            }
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
                originalSetting==originalPreference&&thirdPartySetting==thirdPartyPreference&&(enable||!hasOwnedState()&&!shellSimulation.active()))return;
            boolean starting=enable&&!enabled;
            // Recheck under the same lock as the write, including tile and stale UI requests.
            if(starting){
                String issue=startIssue(BatteryService.online(context),BatteryService.readBatteryLog());
                if(!issue.isEmpty())throw new IOException(issue+"。");
            }
            // Each explicit acceleration start defaults to simulation only on supported devices.
            // Changing other acceleration parameters does not re-enable a manually disabled simulation.
            boolean nextSimulation=ShellTemperature.configuredEnabled(enable,starting,
                starting&&forceLease.available()&&shellSimulation.available(now),simulateShell);
            applyConfiguration(enable,forceLease::restoreJournal,()->{
                db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES(?,?),(?,?)",new Object[]{
                    KEY,"v2:"+(enable?"1":"0")+":"+requested+":"+limit+":"+thirdPartyLimit+":"+originalSetting+":"+thirdPartySetting,
                    ShellTemperature.KEY,nextSimulation?"1":"0"});
                if(enable!=enabled||requested!=target)currentControl.reset();
                enabled=enable;simulateShell=nextSimulation;
                if(!enable||!simulateShell&&!advanced.enabled())shellCharging=false;
                ready=enable;target=requested;originalMaxCurrent=limit;thirdPartyMaxCurrent=thirdPartyLimit;
                originalPreference=originalSetting;thirdPartyPreference=thirdPartySetting;
                next=0;status="";
            },()->{
                if(starting)clearManualProtocolCurrents();
                status=syncCoolDown();
                readMetrics(now,compatibility(now,false),BatteryService.readBatteryLog());
            },()->{
                try{
                    gaugeUpdate.charging(false);
                    try{resetConnection();}
                    finally{
                        // A failed database cleanup must not defer releasing live controls.
                        if(hasOwnedState())forceLease.restoreJournal();
                        clearDisabledState();
                        events().exit(now,"已关闭充电加速");
                    }
                }finally{
                    // The main switch owns this simulation; relinquish it immediately.
                    shellSimulation.release();
                    if(!shellSimulation.active())shellCharging=false;
                }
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

    void setAdvancedValue(String key,String raw)throws IOException{
        synchronized(OplusVotes.class){
            if(closed||!enabled)throw new IOException("充电加速已关闭。");
            AdvancedChargeSettings updated=pro.change(key,raw,targetLocked());
            save(ADVANCED_TARGET_KEY,updated.encode());
            pro=updated;
            next=0;
            wake.run();
        }
    }

    void setShellTarget(int value)throws IOException{
        synchronized(OplusVotes.class){
            if(closed)throw new IOException("后台正在关闭。");
            if(!ShellTemperature.validTarget(value))throw new IOException("壳温模拟温度应为 32.0–37.0 ℃。");
            if(basicShellTarget==value)return;
            save(ShellTemperature.TARGET_KEY,Integer.toString(value));
            basicShellTarget=value;
            if(simulateShell&&!advanced.enabled()){
                next=0;
                wake.run();
            }
        }
    }

    void setShellSimulation(boolean value)throws IOException{
        synchronized(OplusVotes.class){
            if(closed)throw new IOException("后台正在关闭。");
            if(value&&!enabled)throw new IOException("充电加速已关闭。");
            if(value&&(!forceLease.available()||!shellSimulation.available(SystemClock.elapsedRealtime())))
                throw new IOException("壳温模拟接口或监护不可用。");
            save(ShellTemperature.KEY,value?"1":"0");
            simulateShell=value;
            try{
                if(!value&&!advanced.enabled()){
                    shellCharging=false;
                    shellSimulation.release();
                }
            }finally{
                // A failed release is retried by the collector, never re-enabled by it.
                next=0;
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
            ||"advancedOriginalMaxCurrent".equals(field)||"advancedThirdPartyMaxCurrent".equals(field)
            ||"originalVoltage".equals(field)||"thirdPartyVoltage".equals(field);
    }

    void resetField(String field)throws IOException{
        synchronized(OplusVotes.class){
            if(!resettableField(field))throw new IOException("充电加速设置无效。");
            if(!enabled)throw new IOException("充电加速已关闭。");
            if("advancedOriginalMaxCurrent".equals(field)||"advancedThirdPartyMaxCurrent".equals(field)){
                setAdvancedValue(field,Integer.toString("advancedOriginalMaxCurrent".equals(field)?
                    AdvancedChargeSettings.DEFAULTS.original:AdvancedChargeSettings.DEFAULTS.thirdParty));
                return;
            }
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
            save(AdvancedCharging.KEY,"");
            advanced.reset();
            if(advanced.owned())releaseCurrents();
            refreshVoltages();
            configure(false,DEFAULT_TARGET,DEFAULT_ORIGINAL_MAX_CURRENT,DEFAULT_THIRD_PARTY_MAX_CURRENT,original.defaultMv,thirdParty.defaultMv);
            save(ADVANCED_TARGET_KEY,"");
            pro=AdvancedChargeSettings.DEFAULTS;
            advancedShellRetryAt=0;
            setStableMode(false);
            if(hasOwnedState()||shellSimulation.active())throw new IOException("充电加速的覆盖尚未完全解除。");
        }
    }

    long deadline(){return next;}
    long wakeDeadline(){return wakeForControl||shellSimulation.active()||currentOverride.owned()||floatVoltage.owned()||!enabled&&coolDown.owned()?next:Long.MAX_VALUE;}
    boolean ownsFloatVoltage(){return floatVoltage.owned();}
    boolean watchesPower(){return next!=Long.MAX_VALUE;}
    boolean monitorsCharging(){return enabled;}
    // A vendor charging indication can keep the shell checks running even without a USB session.
    boolean connectedForControl(){return monitorsCharging()&&wired&&unknownConnectionChecks==0||shellCharging||shellSimulation.active();}
    boolean idleOffline(){return !watchesPower()||standby&&!wakeForControl;}
    boolean duplicateOfflineEvent(){
        synchronized(OplusVotes.class){
            return !watchesPower()||standby&&enabled&&ready&&!needsProtection()
                &&confirmedOffline(usbOnline(),BatteryService.readBatteryLog())&&!AccelerationVotes.hasUsbCoolDownVote();
        }
    }
    boolean enabled(){return enabled;}

    Integer liveSetCurrentMa(){
        if(!enabled||!wired)return null;
        synchronized(OplusVotes.class){
            return !closed&&enabled&&wired&&setCurrent>=0?setCurrent:null;
        }
    }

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

    private Boolean observeConnection(Boolean usb,Map<String,String> log)throws IOException{
        Boolean vendor=PowerInputs.parseOnline(log.get("wired_online"));
        boolean recovery=voltageResumeMv>0||voltageRestart||advanced.voltageProtected()||
            advanced.enabled()&&(advanced.locked()||advanced.completed());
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
            if(!connected&&(wired||advanced.voltageProtected())){
                events().unplug();
                resetConnection();
            }
            wired=connected;
        }
        return connected;
    }

    static boolean fullCheckDue(long now,long next,boolean force,boolean standby,boolean allowStandby){
        return force||now>=next||standby&&!allowStandby;
    }

    private static Boolean usbOnline(){
        return PowerInputs.parseOnline(BatteryService.read(ChargingCompatibility.USB+"online"));
    }

    private void updateShellSimulation(long now,boolean charging,Map<String,String> log,Integer temp,ShellTemperature.Reading sample){
        int desired=ShellTemperature.selectedTarget(enabled,charging,advanced.enabled(),simulateShell,basicShellTarget,pro.shell);
        try{
            shellCharging=desired>0&&forceLease.available()&&(!advanced.enabled()||now>=advancedShellRetryAt
                &&(shellCharging||shellSimulation.available(now)));
            if(!shellCharging){
                shellSimulation.release();
                return;
            }
            if(shellSimulation.target()!=desired)shellSimulation.setTarget(desired);
            if(sample==null&&log!=null)temp=BatteryService.readChargingBatteryTemperature(log);
            boolean eligible=!AccelerationVotes.thermalPauseOwned()
                &&!AccelerationVotes.hasUsbCoolDownVote();
            shellSimulation.update(now,eligible,temp,sample==null?ShellTemperature::readProc:()->sample.proc);
        }catch(IOException|SecurityException failure){
            try{shellSimulation.release();}catch(IOException|SecurityException ignored){}
            shellCharging=false;
            if(advanced.enabled()){
                advancedShellRetryAt=now+IDLE_POLL;
                System.err.println("进阶壳温模拟写入失败，稍后重试："+failure.getMessage());
            }else if(simulateShell){
                simulateShell=false;
                save(ShellTemperature.KEY,"0");
                System.err.println("壳温模拟写入失败，已关闭："+failure.getMessage());
            }
        }
    }

    void checkIfDue(boolean powerEvent,boolean force,boolean allowStandby){
        if(enabled&&wired&&!wakeForControl&&!allowStandby)force=true;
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
            boolean chargingNow=false;
            Integer sampledBattery=null;
            ShellTemperature.Reading sampledShell=null;
            try{
                checkDataIdentity(now);
                Boolean usb=null,connected=null,charging=null;
                if(monitorsCharging()||shellSimulation.active()){
                    if(log==null)log=BatteryService.readBatteryLog();
                    usb=usbOnline();
                    connected=observeConnection(usb,log);
                    charging=ChargingLog.isCharging(log);
                    chargingNow=Boolean.TRUE.equals(charging);
                    if(enabled){
                        if(Boolean.FALSE.equals(connected)||Boolean.FALSE.equals(charging))gaugeUpdate.charging(false);
                        else if(Boolean.TRUE.equals(connected)&&chargingNow)gaugeUpdate.charging(true);
                    }else{
                        standby=allowStandby&&confirmedOffline(usb,log);
                    }
                }
                if(!enabled&&!hasOwnedState()){
                    if(!simulateShell)wired=false;
                    return;
                }
                forceLease.restoreJournal();
                if(enabled){
                    if(advanced.recovering())releaseCurrents();
                    ChargingCompatibility profile=compatibility(now,false);
                    readMetrics(now,profile,log);
                    // Wired control may clear its metrics while wireless charging continues.
                    sampledBattery=batteryTemp;
                    sampledShell=shell;
                    Integer chargeType=BatteryService.integer(log.get("charge_type"));
                    OplusVotes.Node reportedProtocol=protocol(chargeType);
                    int hot=Math.max(batteryTemp==null?Integer.MIN_VALUE:batteryTemp,shell.control==null?Integer.MIN_VALUE:shell.control);
                    boolean regulated=wired&&reportedProtocol!=null&&profile.supports(reportedProtocol);
                    // FV follows charging across all protocols, including wireless and the stock tail.
                    Handoff region=regulated||chargingNow?temperatureRegion.policy(now,hot):null;
                    Handoff handoff=regulated?region:null;
                    if(forceLease.available())floatVoltage.observeCharging(now,charging,region);
                    String issue=forceLease.available()?syncCoolDown():"充电保护监护不可用";
                    if(forceLease.restoreBlocked()){
                        floatVoltage.reset();
                        coolDown.restore();
                    }
                    if(!advanced.enabled()&&advanced.voltageProtected())advanced.disableProtection();
                    String unavailable=ready?profile.issue:availabilityIssue(now,profile,log);
                    ready=unavailable.isEmpty();
                    if(ready){
                        control(now,issue,log,connected!=null,hot,handoff,chargeType);
                        standby=allowStandby&&!wired&&confirmedOffline(usb,log)&&issue.isEmpty()
                            &&coolDown.status().isEmpty()&&!needsProtection();
                    }else{
                        if(Boolean.FALSE.equals(connected))clearSessionState();
                        else{
                            releaseCurrents();
                            boolean canCheckPause=forceLease.restoreBlocked()&&Boolean.TRUE.equals(connected)&&
                                batteryTemp!=null&&shell.control!=null;
                            if(advanced.paused()){
                                pauseTarget=pro.target;
                                if(canCheckPause)readGauge(log);
                                advanced.holdPause(now,canCheckPause?highestCell:null,
                                    canCheckPause?batteryCurrent:Double.NaN,hot,pro.target);
                            }else if(canCheckPause&&voltageResumeMv==0&&AccelerationVotes.thermalPauseOwned()&&
                                    canResume(true,hot,pauseTarget)){
                                AccelerationVotes.setThermalPause(false);
                            }
                        }
                        currentControl.reset();setCurrent=-1;targetCellMv=null;
                        status=unavailable;
                    }
                }else clearDisabledState();
            }catch(IOException|UncheckedIOException|SecurityException failure){
                advanced.abort();
                try{releaseCurrents();}
                catch(IOException|UncheckedIOException|SecurityException cleanup){if(cleanup!=failure)failure.addSuppressed(cleanup);}
                currentControl.reset();setCurrent=-1;targetCellMv=null;
                status=currentOverride.owned()?"等待解除协议电流覆盖":failure.getMessage();
            }
            finally{
                // Shell emulation has its own cadence, independent of protocol control and its failures.
                updateShellSimulation(now,chargingNow,log,sampledBattery,sampledShell);
                boolean fast=enabled&&chargingNow||fastCheck(enabled&&wired,needsProtection(),allowStandby,unknownConnectionChecks);
                wakeForControl=fast||shellCharging||shellSimulation.active();
                next=monitorsCharging()||shellSimulation.active()||hasOwnedState()?now+pollInterval(fast,standby):Long.MAX_VALUE;
                if(enabled&&wired&&advanced.fastBusCheck(now))next=Math.min(next,now+500);
                if(shellSimulation.deadline()>now)next=Math.min(next,shellSimulation.deadline());
                if(voltageResumeAt>now)next=Math.min(next,voltageResumeAt);
                if(currentControl.clampDeadline()>now)next=Math.min(next,currentControl.clampDeadline());
                if(enabled&&wired){
                    if(!gaugeRead)readGauge(log);
                }else{
                    batteryCurrent=Double.NaN;
                    batteryPower=Double.NaN;
                }
                if(!currentOverride.owned()&&(!advanced.owned()||advanced.paused()))
                    events().exit(now,!enabled?"已关闭充电加速":!wired&&unknownConnectionChecks==0?"有线连接断开":status,
                        highestCell,batteryTemp,shell.control);
                controlRevision++;
                OplusVotes.class.notifyAll();
            }
        }
    }

    void close(String stopReason){
        synchronized(OplusVotes.class){
            if(closed)return;
            closed=true;next=Long.MAX_VALUE;
            try{shellSimulation.release();}catch(IOException|SecurityException ignored){/* Supervisor retries. */}
            gaugeUpdate.charging(false);
            // Carry a voltage stop through a same-boot daemon handoff.
            boolean keepPause=stopReason==null||"framework_restarted".equals(stopReason)||
                (voltageResumeMv>0||voltageRestart)&&"service_updated".equals(stopReason)||
                advanced.voltageProtected()&&Core.resumableStop(stopReason);
            try{
                if(keepPause)releaseCurrents();
                else{
                    try{clearSessionState();}finally{advanced.disableProtection();}
                }
            }
            catch(IOException ignored){}
            finally{floatVoltage.reset();coolDown.restore();}
        }
    }

    private ShellTemperature.Reading readShellTemperature(long now,Map<String,String> log){
        return shellSampler.read(now,log.get("shell_temp"));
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
        shell=readShellTemperature(now,log);
    }

    private String usbCoolDownIssue(){
        if(!AccelerationVotes.hasUsbCoolDownVote())return "";
        coolDown.restore();
        return "USB 降温保护生效，已交还厂商控流。";
    }

    private String syncCoolDown(){
        // Both control modes share this override.
        String issue=usbCoolDownIssue();
        if(enabled&&issue.isEmpty())coolDown.engage();
        return issue;
    }

    static boolean screenLit(String led,BooleanSupplier fallback){
        Integer value=BatteryService.integer(led);
        return value!=null&&value>=0?value!=0:fallback.getAsBoolean();
    }

    private void control(long now,String coolDownIssue,Map<String,String> log,boolean known,
                         int hot,Handoff handoff,Integer chargeType)throws IOException{
        setCurrent=-1;targetCellMv=null;
        batteryCurrent=Double.NaN;
        batteryPower=Double.NaN;
        if(!wired){
            if(known)releaseControl();
            else{releaseCurrents();currentControl.reset();}
            status=known?"等待连接充电器":"暂未读到有线连接状态";
            return;
        }
        OplusVotes.Node reportedProtocol=protocol(chargeType);
        boolean protectionOwned=voltageResumeMv>0||AccelerationVotes.thermalPauseOwned();
        // A thermal pause can hide the protocol. Retain its original threshold through recovery.
        if(!AccelerationVotes.thermalPauseOwned())pauseTarget=target;
        if(advanced.paused()){
            pauseTarget=pro.target;
            if(currentOverride.owned()||current>0||pendingCurrent>0)releaseCurrents();
            readGauge(log);
            boolean complete=known&&batteryTemp!=null&&shell.control!=null;
            advanced.holdPause(now,complete?highestCell:null,batteryCurrent,hot,pro.target);
            setCurrent=0;status=advanced.state();return;
        }
        // A restart can hide the protocol or report a short discharging interval.
        if(!protectionOwned&&advanced.enabled()&&advanced.owned()&&shouldPause(hot,pro.target)){
            pauseTarget=pro.target;
            advanced.pauseForHeat();
            setCurrent=0;status=advanced.state();return;
        }
        if(advanced.negotiating()&&advanced.negotiate(now,chargeType==null?-1:chargeType,
                ChargingCompatibility.inputMv(log),known&&batteryTemp!=null&&shell.control!=null&&highestCell!=null&&
                !protectionOwned&&coolDownIssue.isEmpty(),hot,pro.target,highestCell,pro.original,log)){
            status=advanced.state();return;
        }
        double startupInput=Double.NaN;
        int observedCells=0;
        // A trip can clear charge_type or prop_status before the next normal step.
        // Capture the falling edge before a post-negotiation startup hold resets the estimator.
        if(known&&advanced.observesBus(now)&&highestCell!=null){
            startupInput=ChargingCompatibility.inputMv(log);
            observedCells=readGauge(log);
            double raw="2".equals(log.get("prop_status"))?-1:batteryCurrent;
            advanced.observeBus(now,startupInput,highestCell,raw,observedCells);
        }
        if(advanced.verifying()&&known&&!protectionOwned&&coolDownIssue.isEmpty()&&
            batteryTemp!=null&&shell.control!=null&&highestCell!=null&&"0".equals(log.get("batt_full"))){
            if(!Double.isFinite(startupInput))startupInput=ChargingCompatibility.inputMv(log);
            boolean interrupted="0".equals(log.get("wired_online"))||"2".equals(log.get("prop_status"))||
                "3".equals(log.get("prop_status"));
            if(advanced.waitStartup(now,chargeType==null?-1:chargeType,startupInput,interrupted,highestCell,hot,pro.target)){
                status=advanced.state();return;
            }
        }
        double percentage=controlSoc(log);
        if(advanced.fallingInput(now,chargeType,startupInput,percentage,batteryTemp,highestCell,
                known&&!protectionOwned&&coolDownIssue.isEmpty()&&shell.control!=null&&
                "1".equals(log.get("wired_online"))&&"0".equals(log.get("batt_full")))){
            status=advanced.state();return;
        }
        if(handoff==null&&advanced.enabled())advanced.basic(chargeType);
        // A pause can temporarily hide the negotiated protocol. Finish its recovery,
        // but never start a new controller on a vendor-managed connection.
        if(handoff==null&&!protectionOwned){
            releaseControl(true);
            if(!coolDownIssue.isEmpty())status=coolDownIssue;
            else if(!coolDown.status().isEmpty())status=coolDown.status();
            else if(reportedProtocol==OplusVotes.Node.VOOC_CURR)status="SVOOC · 厂商控流";
            else if(reportedProtocol!=null)status="当前快充协议接口不兼容，系统控流";
            else if(coolDownOnly(known,chargeType))status="厂商控流";
            else status="等待充电协议";
            return;
        }
        // The basic SOC cutoff belongs to basic control. Voltage handoff still blocks both.
        if(handoffReason!=null&&!protectionOwned&&!(handoffBySoc&&advanced.enabled())){
            handoffToSystem(handoffReason,handoffBySoc);
            return;
        }
        String adapter=reportedProtocol!=null?BatteryService.read(BatteryService.BAT+"ppschg_ing"):null;
        Group group=AdapterVoltage.group(chargeType,adapter);
        boolean thirdPartyAdapter=group==Group.THIRD_PARTY;
        if(advanced.enabled()&&handoff!=null&&!protectionOwned){
            boolean valid=known&&coolDownIssue.isEmpty()&&Core.validPercentage(percentage)&&highestCell!=null&&
                batteryTemp!=null&&shell.control!=null&&"1".equals(log.get("wired_online"))&&
                "0".equals(log.get("batt_full"))&&Boolean.TRUE.equals(ChargingLog.isCharging(log));
            if(valid){
                if(current>0||pendingCurrent>0)releaseLegacyCurrent();
                if(!advanced.owned()&&currentOverride.needsRelease(reportedProtocol))releaseOverride();
                int cells=observedCells>0?observedCells:readGauge(log);
                pauseTarget=pro.target;
                double input=Double.isFinite(startupInput)?startupInput:ChargingCompatibility.inputMv(log);
                if(advanced.tick(now,chargeType,input,percentage,batteryCurrent,cells,
                    highestCell,batteryTemp,shell.control,pro.target,
                    group.maxCurrent(pro.original,pro.thirdParty),hardware,screenLit(log.get("led_on"),screenOn),
                    "1".equals(log.get("vooc_online_keep")))){
                    currentControl.resetVoltage();
                    protocolType=-1;voltageGroup=Group.UNKNOWN;voltageCurve=null;
                    setCurrent=advanced.output();targetCellMv=advanced.target();status=advanced.state();
                    if(setCurrent>0)acceleratedThisConnection=true;
                    if(voltageRestart&&setCurrent>0)rememberVoltageState(0,false);
                    return;
                }
                pauseTarget=target;
            }else{
                // Only a valid tick may explicitly hand control to basic acceleration.
                // Invalid frames also release an existing fallback vote, even without a KO.
                boolean basicHeat=!advanced.owned()&&currentOverride.owned()&&shouldPause(hot,target);
                releaseCurrents();currentControl.reset();
                if(basicHeat){
                    AccelerationVotes.setThermalPause(true);
                    setCurrent=0;status="温控暂停充电";return;
                }
                status=advanced.completed()?advanced.completionState():advanced.locked()?"保护交回 · 厂商控流":
                    !coolDownIssue.isEmpty()?coolDownIssue:"等待有效的快充状态";
                return;
            }
        }
        if(advanced.owned())releaseCurrents();
        if(forceLease.restoreBlocked()){status=ChargingForceLease.RESTORE_ISSUE;return;}
        boolean reachedHandoff=handoff!=null&&(handoffReason!=null||handoff.bySoc(known,percentage,acceleratedThisConnection,thirdPartyAdapter));
        if(reachedHandoff&&!protectionOwned){
            int threshold=handoff.percent(thirdPartyAdapter);
            handoffToSystem(percentage>=threshold?"已达 "+threshold+"%，系统控流":
                "电量超过 "+handoff.initialMaxPercent(thirdPartyAdapter)+"%，系统控流",true);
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
            ceiling=voltageCurve.ceiling(adapter,batteryTemp,shell.curve);
        }else voltageCurve=null;
        VoltageLimits voltageLimits=currentControl.observe(now,batteryTemp,shell.control,highestCell,
            new VoltageLimits(limitMv,stage,false,ceiling),thirdPartyAdapter);
        boolean voltageDemand=currentControl.voltageNeedsReduction();
        boolean validTemperatures=known&&batteryTemp!=null&&shell.control!=null;
        // Only finish a physical pause inherited from an earlier version on this boot.
        // New voltage crossings are handled by the protocol current controller.
        if(voltageResumeMv>0){
            boolean needsCooling=shouldPause(hot,target)||voltageNeedsCooling;
            boolean recovered=voltageRecovered(now,voltageLimits,validTemperatures,hot,percentage,needsCooling);
            finishLegacyVoltagePause(recovered,needsCooling);
            return;
        }
        if(shouldPause(hot,pauseTarget)){
            setCurrent=0;
            currentControl.reset();
            try{AccelerationVotes.setThermalPause(true);}
            finally{releaseOverride();}
            status="温控暂停充电";
            return;
        }
        boolean fiveVoltInput=inputMv>0&&inputMv<FIVE_VOLT_INPUT_LIMIT_MV;
        if(!validTemperatures){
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
            if(!canResume(validTemperatures,hot,pauseTarget)){
                setCurrent=0;
                AccelerationVotes.setThermalPause(true);
                currentControl.reset();
                status="温控暂停充电";
                return;
            }
            AccelerationVotes.setThermalPause(false);
            currentControl.resumeThermal();
            if(advanced.enabled()){advanced.basic(chargeType);status="温度回落，等待协议复核";return;}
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
        if(known&&validTemperatures&&highestCell!=null&&"0".equals(log.get("batt_full"))&&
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
            validTemperatures&&temperatureReady&&!shouldPause(hot,target)&&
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

    private void handoffToSystem(String reason,boolean bySoc)throws IOException{
        // Keep the original reason across polls and retries, until unplugged.
        if(handoffReason==null){handoffReason=reason;handoffBySoc=bySoc;}
        releaseControl();
        currentControl.clearLimitedRise();
        status=handoffReason;
    }

    private void resetConnection()throws IOException{
        advanced.unplug();
        voltageCurve=null;
        acceleratedThisConnection=false;
        handoffReason=null;handoffBySoc=false;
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
        int cells=gaugeRead?hardware.cells:readGauge(log);
        ChargingCurrentControl.Decision plan=currentControl.decide(now,target,configuredLimit,live.effective,forced,
            voltageRestart,stage,batteryCurrent,true,handoff,cells);
        if(plan.voltageHandoff){
            handoffToSystem(plan.status+"，系统控流",false);
            return;
        }
        setCurrent=plan.demand;
        String usbIssue=usbCoolDownIssue();
        if(!usbIssue.isEmpty())throw new IOException(usbIssue);
        forceLease.renew();
        currentOverride.apply(active,plan.output,forced&&plan.output==live.effective);
        ChargingCurrentControl.Adjustment adjustment=currentControl.applied(plan,SystemClock.elapsedRealtime());
        events().applied(now,protocolType,false,plan.output,adjustment,false,highestCell,
            batteryTemp==null?ChargeEvents.UNKNOWN:batteryTemp,shell.control==null?ChargeEvents.UNKNOWN:shell.control,"",0);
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

    boolean managesVooc(){
        return enabled&&hardware!=null&&hardware.supports(OplusVotes.Node.VOOC_CURR);
    }

    private void clearManualProtocolCurrents(){
        for(OplusVotes.Node node:ChargingCompatibility.PROTOCOLS){
            if(node==OplusVotes.Node.VOOC_CURR&&!managesVooc())continue;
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
        if(advanced.owned()&&(node==OplusVotes.Node.PPS_CURR||node==OplusVotes.Node.UFCS_CURR||
            node==OplusVotes.Node.VOOC_CURR||node==OplusVotes.Node.UFCS_DISABLE||node.chargingMode())){
            releaseCurrents();
            status="等待手动设置生效";setCurrent=-1;targetCellMv=null;
        }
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
            case 14:return OplusVotes.Node.VOOC_CURR;
            case 15:return OplusVotes.Node.UFCS_CURR;
            default:return null;
        }
    }

    static double controlSoc(Map<String,String> log){
        double level=ChargingLog.controlSoc(log);
        return Core.validPercentage(level)?level:BatteryService.num(BatteryService.read(BatteryService.PS+"battery/capacity"));
    }

    private static EnumMap<OplusVotes.Node,AccelerationVotes.CurrentVotes> readVotes()throws IOException{
        EnumMap<OplusVotes.Node,AccelerationVotes.CurrentVotes> votes=new EnumMap<>(OplusVotes.Node.class);
        // Old BCC overrides could also affect VOOC. Keep checking all three on cleanup.
        for(OplusVotes.Node node:ChargingCompatibility.PROTOCOLS){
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
        finally{
            if(advanced.owned())try{advanced.release();}
            catch(IOException error){
                if(failure==null)failure=error;else failure.addSuppressed(error);
            }
        }
        try{releaseLegacyCurrent();}catch(IOException error){
            if(failure==null)failure=error;else failure.addSuppressed(error);
        }
        if(failure!=null)throw failure;
    }

    private void clearSessionState()throws IOException{
        batteryTemp=highestCell=null;
        shell=ShellTemperature.Reading.EMPTY;
        setCurrent=-1;targetCellMv=null;batteryCurrent=Double.NaN;
        releaseControl();
        status="";
    }

    private void clearDisabledState()throws IOException{
        wired=false;
        unknownConnectionChecks=0;
        floatVoltage.reset();
        try{clearSessionState();}
        finally{
            try{if(advanced.voltageProtected())advanced.disableProtection();}
            finally{coolDown.restore();}
        }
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
