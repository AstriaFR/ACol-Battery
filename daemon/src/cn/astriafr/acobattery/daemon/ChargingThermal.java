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
    static final String PAUSE_KEY="charge_thermal_pause_v1";
    static final String CURRENT_KEY="charge_thermal_current_v1";
    static final String VOLTAGE_PAUSE_KEY="charge_voltage_pause_v1";
    static final int DEFAULT_TARGET=430;
    private static final int MIN_TARGET=380, MAX_TARGET=450, TARGET_STEP=10;
    static final int DEFAULT_ORIGINAL_MAX_CURRENT=8000, DEFAULT_THIRD_PARTY_MAX_CURRENT=5000;
    private static final int MIN_CONFIGURED_CURRENT=3000, MAX_ORIGINAL_CURRENT=12000, MAX_THIRD_PARTY_CURRENT=7000;
    private static final Path UFCS_TREE=Paths.get("/sys/firmware/devicetree/base/soc/oplus,ufcs_charge");
    private static final int PAUSE_TEMP=480;
    private static final int HIGH_SOC_PERCENT=80, STOP_WIRED_PERCENT=90;
    private static final int FIVE_VOLT_INPUT_LIMIT_MV=5400;
    private static final Path THERMAL_ZONES=Paths.get("/sys/class/thermal");
    private static final long IDLE_POLL=15_000, STABLE=15_000;
    private static final long COMPATIBILITY_REFRESH_MS=5_000;
    private static final long VOLTAGE_PAUSE_MS=6_000;
    private static final String SYSTEM_CHARGING="已达 "+SYSTEM_CHARGE_PERCENT+"%，系统控流";
    private final SQLiteDatabase db;
    private final String boot;
    private final Runnable wake;
    private final BooleanSupplier wakeAlarm;
    private final ChargingCurrentControl currentControl=new ChargingCurrentControl();
    private final ChargingCoolDown coolDown;
    private final ChargingCurrentOverride currentOverride;
    private final ChargingForceLease forceLease;
    private final ChargingFloatVoltage floatVoltage;
    private final Pd20W pd20w;
    private volatile long next=Long.MAX_VALUE;
    private volatile boolean wired,enabled;
    private boolean closed;
    private int target=DEFAULT_TARGET,originalMaxCurrent=DEFAULT_ORIGINAL_MAX_CURRENT,thirdPartyMaxCurrent=DEFAULT_THIRD_PARTY_MAX_CURRENT;
    private AdapterVoltage original,thirdParty;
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
    private boolean voltageRestart,voltageNeedsCooling,thermalRestart;
    private boolean acceleratedThisConnection;
    private String handoffReason;
    private volatile boolean wiredClearedThisConnection,clearWiredTargetsPending;
    private int protocolType=-1;
    private long pauseCooledAt=-1,lastCoolingSampleAt=-1;
    private String status="";

    ChargingThermal(Main host){
        this(host.db,host.data,host.boot,host::wakeCollector,()->(host.capabilities&Main.CAP_WAKE_ALARM)!=0,host.pd20w);
    }

    ChargingThermal(SQLiteDatabase db,File data,String boot,Runnable wake){
        this(db,data,boot,wake,()->false,null);
    }

    private ChargingThermal(SQLiteDatabase db,File data,String boot,Runnable wake,BooleanSupplier wakeAlarm,Pd20W pd20w){
        this.db=db;this.boot=boot;this.wake=wake;this.wakeAlarm=wakeAlarm;this.pd20w=pd20w;
        String settings=RecordStore.runtimeValue(db,KEY),pauseOwner=RecordStore.runtimeValue(db,PAUSE_KEY);
        String currentOwner=RecordStore.runtimeValue(db,CURRENT_KEY),voltagePauseOwner=RecordStore.runtimeValue(db,VOLTAGE_PAUSE_KEY);
        String coolDownOwner=RecordStore.runtimeValue(db,ChargingCoolDown.KEY),protocolOwner=RecordStore.runtimeValue(db,ChargingCurrentOverride.KEY);
        forceLease=new ChargingForceLease(data,boot,protocolOwner,coolDownOwner);
        floatVoltage=new ChargingFloatVoltage(forceLease);
        coolDown=new ChargingCoolDown(boot,coolDownOwner,value->saveOverride(ChargingCoolDown.KEY,value));
        currentOverride=new ChargingCurrentOverride(boot,protocolOwner,value->saveOverride(ChargingCurrentOverride.KEY,value));
        refreshVoltages();
        String[] voltageState=voltagePauseOwner.split(":",-1);
        if(Core.sameBoot(voltageState[0],boot)){
            voltageRestart=voltageState.length==2&&"restart".equals(voltageState[1]);
            if(!voltageRestart){
                Integer savedMv=voltageState.length>=2?BatteryService.integer(voltageState[1]):null;
                voltageResumeMv=savedMv!=null&&Core.cellVoltage(savedMv)&&savedMv<=Math.max(original.max,thirdParty.max)-30?
                    savedMv:Math.min(original.defaultMv,thirdParty.defaultMv)-40;
                voltageNeedsCooling=voltageState.length==3&&"thermal".equals(voltageState[2]);
            }
        }
        boolean legacy=!settings.startsWith("v2:");
        String[] values=(legacy?settings:settings.substring(3)).split(":",-1);
        if(values.length>=2&&values.length<=6){
            Integer saved=BatteryService.integer(values[1]);
            if(saved!=null&&validTarget(saved))target=saved;
            else if(saved!=null&&saved>=400&&saved<=450&&saved%5==0)
                target=Math.min(MAX_TARGET,saved-saved%TARGET_STEP);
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

    private boolean voltageLocked(){
        return enabled&&(acceleratedThisConnection||currentOverride.owned()||voltageResumeMv>0||AccelerationVotes.thermalPauseOwned());
    }

    static void discardImported(SQLiteDatabase db){
        db.delete("runtime","key IN (?,?,?,?,?,?)",new String[]{
            KEY,PAUSE_KEY,VOLTAGE_PAUSE_KEY,CURRENT_KEY,ChargingCoolDown.KEY,ChargingCurrentOverride.KEY});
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

    private boolean hasOwnedState(){
        return current>0||pendingCurrent>0||voltageResumeMv>0||voltageRestart||
            AccelerationVotes.thermalPauseOwned()||coolDown.owned()||currentOverride.owned()||floatVoltage.owned();
    }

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

    private String availabilityIssue(long now,boolean fresh){
        ChargingCompatibility profile=compatibility(now,fresh);
        if(!profile.issue.isEmpty())return profile.issue;
        Map<String,String> log=BatteryService.readBatteryLog();
        // Connection and negotiation readings are checked when taking control of a live session.
        if(profile.highestCell(log)==null)return "无法确认最高单芯电压";
        if(BatteryService.readChargingBatteryTemperature(log)==null||shellTemperature(log,readShellTemperature(now))==null)
            return "电池或壳温读数不可用";
        if(!Core.validPercentage(batteryPercentage(log)))return "电量读数不可用";
        return "";
    }

    JSONObject snapshot(boolean enteringSettings)throws JSONException{
        synchronized(OplusVotes.class){
            if(enteringSettings&&!voltageLocked())refreshVoltages();
            long now=SystemClock.elapsedRealtime();
            String unavailable=availabilityIssue(now,false);
            if(enabled&&!wired&&unavailable.isEmpty())readMetrics(now,compatibility(now,false),BatteryService.readBatteryLog());
            return new JSONObject().put("enabled",enabled).put("target",target).put("originalMaxCurrent",originalMaxCurrent)
                .put("thirdPartyMaxCurrent",thirdPartyMaxCurrent)
                .put("originalVoltage",original.resolve(originalPreference)).put("originalVoltageMax",original.max)
                .put("thirdPartyVoltage",thirdParty.resolve(thirdPartyPreference)).put("thirdPartyVoltageMax",thirdParty.max)
                .put("voltageLocked",voltageLocked())
                .put("floatVoltageOwned",floatVoltage.owned())
                .put("configured",enabled||target!=DEFAULT_TARGET||originalMaxCurrent!=DEFAULT_ORIGINAL_MAX_CURRENT||thirdPartyMaxCurrent!=DEFAULT_THIRD_PARTY_MAX_CURRENT||originalPreference!=0||thirdPartyPreference!=0)
                .put("available",unavailable.isEmpty()).put("unavailableReason",unavailable)
                .put("status",status).put("batteryTemperature",batteryTemp).put("shellTemperature",shellTemp)
                .put("highestCellMv",highestCell).put("targetCellMv",targetCellMv)
                .put("coolDownStatus",coolDown.status())
                .put("batteryCurrent",Core.finite(batteryCurrent)?batteryCurrent:JSONObject.NULL)
                .put("batteryPower",Core.finite(batteryPower)?batteryPower:JSONObject.NULL)
                .put("setCurrent",setCurrent>=0?setCurrent:JSONObject.NULL)
                .put("recovering",!enabled&&hasOwnedState());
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
                String unavailable=availabilityIssue(now,true);
                if(!unavailable.isEmpty())throw new IOException(unavailable+"。");
            }
            if(enable==enabled&&requested==target&&limit==originalMaxCurrent&&thirdPartyLimit==thirdPartyMaxCurrent&&
                originalSetting==originalPreference&&thirdPartySetting==thirdPartyPreference&&(enable||!hasOwnedState()))return;
            boolean starting=enable&&!enabled;
            save(KEY,"v2:"+(enable?"1":"0")+":"+requested+":"+limit+":"+thirdPartyLimit+":"+originalSetting+":"+thirdPartySetting);
            if(enable!=enabled||requested!=target){
                pauseCooledAt=-1;currentControl.reset();
            }
            enabled=enable;ready=enable;target=requested;originalMaxCurrent=limit;thirdPartyMaxCurrent=thirdPartyLimit;
            originalPreference=originalSetting;thirdPartyPreference=thirdPartySetting;
            next=0;status="";
            try{
                forceLease.restoreJournal();
                if(enable){
                    if(starting)clearManualProtocolCurrents();
                    status=syncCoolDown();
                    readMetrics(now,compatibility(now,false),BatteryService.readBatteryLog());
                }else{
                    resetConnection();
                    clearDisabledState();
                }
            }
            catch(IOException failure){status=failure.getMessage();throw failure;}
            finally{wake.run();}
        }
    }

    void reset()throws IOException{
        synchronized(OplusVotes.class){
            refreshVoltages();
            configure(false,DEFAULT_TARGET,DEFAULT_ORIGINAL_MAX_CURRENT,DEFAULT_THIRD_PARTY_MAX_CURRENT,original.defaultMv,thirdParty.defaultMv);
            if(hasOwnedState())throw new IOException("充电加速的覆盖尚未完全解除。");
        }
    }

    long deadline(){return next;}
    long wakeDeadline(){return wired||currentOverride.owned()||floatVoltage.owned()?next:Long.MAX_VALUE;}
    boolean ownsFloatVoltage(){return floatVoltage.owned();}
    boolean watchesPower(){return next!=Long.MAX_VALUE;}
    boolean enabled(){return enabled;}
    boolean wiredCurrentsCleared(){return clearWiredTargetsPending||wiredClearedThisConnection;}
    boolean consumeWiredCurrentClear(){
        if(!clearWiredTargetsPending)return false;
        clearWiredTargetsPending=false;
        return true;
    }

    void checkIfDue(boolean powerEvent){
        if(!watchesPower()||!powerEvent&&SystemClock.elapsedRealtime()<next)return;
        synchronized(OplusVotes.class){
            long now=SystemClock.elapsedRealtime();
            if(closed||!watchesPower()||!powerEvent&&now<next)return;
            try{
                forceLease.restoreJournal();
                if(enabled){
                    Map<String,String> log=BatteryService.readBatteryLog();
                    if(forceLease.available())floatVoltage.observe(now,log);
                    ChargingCompatibility profile=compatibility(now,false);
                    String unavailable=ready?profile.issue:availabilityIssue(now,false);
                    ready=unavailable.isEmpty();
                    if(ready){
                        control(now,profile,syncCoolDown(),log);
                    }else{
                        try{releaseCurrents();}finally{coolDown.restore();}
                        currentControl.reset();setCurrent=-1;targetCellMv=null;
                        status=unavailable;
                    }
                }else clearDisabledState();
            }catch(IOException failure){
                try{releaseCurrents();}
                catch(IOException cleanup){failure.addSuppressed(cleanup);}
                currentControl.reset();setCurrent=-1;targetCellMv=null;
                status=currentOverride.owned()?"等待解除协议电流覆盖":failure.getMessage();
            }
            finally{
                next=enabled||hasOwnedState()?now+(wired?POLL_MS:IDLE_POLL):Long.MAX_VALUE;
                if(voltageResumeAt>now)next=Math.min(next,voltageResumeAt);
                if(enabled&&wired){
                    int cells=hardware!=null&&hardware.cells>0?hardware.cells:BatteryService.detectCellCount();
                    Core.Reading gauge=BatteryService.readChargingGauge(cells);
                    batteryCurrent=gauge.chargingCurrent();
                    batteryPower=gauge.power();
                }else{
                    batteryCurrent=Double.NaN;
                    batteryPower=Double.NaN;
                }
            }
        }
    }

    void close(String stopReason){
        synchronized(OplusVotes.class){
            if(closed)return;
            closed=true;next=Long.MAX_VALUE;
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

    private void readMetrics(long now,ChargingCompatibility profile,Map<String,String> log){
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
        String issue;
        try{
            if(!AccelerationVotes.hasUsbCoolDownVote())return "";
            issue="USB 降温保护生效，已交还厂商控流。";
        }catch(IOException unreadable){issue="USB 降温保护状态不可用，已交还厂商控流。";}
        coolDown.restore();
        return issue;
    }

    private String syncCoolDown(){
        String issue=usbCoolDownIssue();
        if(issue.isEmpty())coolDown.engage();
        return issue;
    }

    private void control(long now,ChargingCompatibility profile,String usbIssue,Map<String,String> log)throws IOException{
        setCurrent=-1;targetCellMv=null;
        batteryCurrent=Double.NaN;
        batteryPower=Double.NaN;
        Boolean usb=PowerInputs.parseOnline(BatteryService.read(ChargingCompatibility.USB+"online"));
        Boolean vendor=PowerInputs.parseOnline(log.get("wired_online"));
        boolean online=Boolean.TRUE.equals(usb)||Boolean.TRUE.equals(vendor);
        boolean voltageRecovery=voltageResumeMv>0||voltageRestart;
        boolean checkPresence=acceleratedThisConnection||handoffReason!=null||voltageRecovery||AccelerationVotes.thermalPauseOwned();
        Boolean present=!online&&checkPresence?PowerInputs.parseOnline(BatteryService.read(ChargingCompatibility.USB+"present")):null;
        boolean connected=online||Boolean.TRUE.equals(present);
        boolean known=connected||Boolean.FALSE.equals(usb)||Boolean.FALSE.equals(vendor)||Boolean.FALSE.equals(present);
        if(voltageRecovery&&!connected&&!Boolean.FALSE.equals(present)&&!(Boolean.FALSE.equals(usb)&&Boolean.FALSE.equals(vendor))){
            wired=true;
            known=false;
        }
        if(connected&&!wired&&!voltageLocked())refreshVoltages();
        if(known)wired=connected;
        if(!wired){
            if(known){resetConnection();clearSessionState();}
            else{releaseOverride();currentControl.reset();}
            readMetrics(now,profile,log);
            status=known?"等待连接充电器":"暂未读到有线连接状态";
            return;
        }
        readMetrics(now,profile,log);
        double percentage=batteryPercentage(log);
        if(known&&Core.validPercentage(percentage)&&percentage>=STOP_WIRED_PERCENT){
            clearWiredCurrentsOnFull();
        }
        boolean reachedHandoff=handoffReason!=null||socRequiresHandoff(known,percentage);
        boolean protectionOwned=voltageResumeMv>0||AccelerationVotes.thermalPauseOwned();
        if(reachedHandoff&&!protectionOwned){
            handoffToSystem(SYSTEM_CHARGING);
            return;
        }

        Integer chargeType=BatteryService.integer(log.get("charge_type"));
        if(Integer.valueOf(13).equals(chargeType)&&!protectionOwned){
            releaseControl(true);
            status="普通 VOOC，厂商控流";
            return;
        }
        double inputMv=known?ChargingCompatibility.inputMv(log):Double.NaN;
        OplusVotes.Node reportedProtocol=protocol(chargeType);
        if(reportedProtocol!=null&&!profile.supports(reportedProtocol)&&!protectionOwned){
            releaseControl(true);
            status="当前快充协议接口不兼容，系统控流";
            return;
        }
        OplusVotes.Node active=inputMv>=FIVE_VOLT_INPUT_LIMIT_MV&&profile.supports(reportedProtocol)?reportedProtocol:null;
        String adapter=reportedProtocol==OplusVotes.Node.UFCS_CURR?BatteryService.read(BatteryService.BAT+"ppschg_ing"):null;
        Group group=AdapterVoltage.group(chargeType,adapter);
        ChargingCurrentControl.Stage stage=Core.validPercentage(percentage)?
            ChargingCurrentControl.Stage.fromPercentage(percentage,HIGH_SOC_PERCENT):ChargingCurrentControl.Stage.PRIMARY;
        int limitMv=group==Group.THIRD_PARTY?thirdParty.resolve(thirdPartyPreference):original.resolve(originalPreference);
        VoltageLimits voltageLimits=new VoltageLimits(limitMv,stage);
        int observedType=active==null?-1:chargeType;
        boolean protocolChanged=observedType!=protocolType||group!=voltageGroup;
        if(protocolChanged)currentControl.reset();
        currentControl.observe(now,batteryTemp,shellTemp,highestCell,voltageLimits);
        boolean voltageDemand=currentControl.voltageNeedsReduction();
        int hot=Math.max(batteryTemp==null?Integer.MIN_VALUE:batteryTemp,shellTemp==null?Integer.MIN_VALUE:shellTemp);
        boolean validTemperatures=known&&batteryTemp!=null&&shellTemp!=null;
        if(voltageResumeMv>0||voltageLimits.shouldPause(highestCell)){
            boolean needsCooling=hot>=PAUSE_TEMP||voltageNeedsCooling||
                voltageResumeMv==0&&AccelerationVotes.thermalPauseOwned();
            boolean recovered=voltageRecovered(now,voltageLimits,validTemperatures,hot,percentage,needsCooling);
            voltagePause(voltageLimits,recovered,needsCooling);
            return;
        }
        if(hot>=PAUSE_TEMP){
            setCurrent=0;
            pauseCooledAt=-1;currentControl.reset();
            try{AccelerationVotes.setThermalPause(true);}
            finally{releaseOverride();}
            status="温控暂停充电";
            return;
        }
        boolean fiveVoltInput=inputMv>0&&inputMv<FIVE_VOLT_INPUT_LIMIT_MV;
        if(!validTemperatures){
            releaseOverride();
            pauseCooledAt=-1;
            boolean paused=AccelerationVotes.thermalPauseOwned();
            if(paused)AccelerationVotes.setThermalPause(true);
            if(paused||!known||!fiveVoltInput&&!requiresMinimum(hot,target)&&!voltageDemand){
                status=known?"温度读取不完整":"暂未读到有线连接状态";
                return;
            }
        }
        if(AccelerationVotes.thermalPauseOwned()){
            releaseOverride();
            if(!temperatureRecovered(now,validTemperatures,hot)){
                setCurrent=0;
                AccelerationVotes.setThermalPause(true);
                currentControl.reset();
                status="温控暂停充电";
                return;
            }
            AccelerationVotes.setThermalPause(false);
            pauseCooledAt=-1;
            thermalRestart=true;
            if(reachedHandoff)return;
        }

        if(!Core.validPercentage(percentage)){
            releaseControl(true);
            status="电量读取不完整，系统控流";
            return;
        }
        if(!usbIssue.isEmpty()){
            releaseCurrents();
            currentControl.reset();
            status=usbIssue;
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
        if(validTemperatures&&highestCell!=null&&"0".equals(log.get("batt_full"))&&
            OplusVotes.readSwitch(OplusVotes.CHARGING_ENABLE)){
            controlDirect(now,active,stage);
            if(setCurrent>0)targetCellMv=voltageLimits.targetMv;
        }else{
            releaseOverride();
            currentControl.reset();
            status="等待有效的快充状态";
        }
    }

    private boolean temperatureRecovered(long now,boolean validTemperatures,int hot){
        if(!validTemperatures||hot>target){
            pauseCooledAt=-1;
            return false;
        }
        if(pauseCooledAt<0||now<lastCoolingSampleAt||now-lastCoolingSampleAt>3*POLL_MS)pauseCooledAt=now;
        lastCoolingSampleAt=now;
        return now-pauseCooledAt>=STABLE;
    }

    private boolean voltageRecovered(long now,VoltageLimits limits,boolean validTemperatures,int hot,double percentage,boolean needsCooling){
        boolean temperatureReady=!needsCooling||temperatureRecovered(now,validTemperatures,hot);
        return voltageResumeAt>=0&&now>=voltageResumeAt&&validTemperatures&&temperatureReady&&hot<PAUSE_TEMP&&
            Core.validPercentage(percentage)&&highestCell!=null&&highestCell<=Math.min(voltageResumeMv,limits.targetMv);
    }

    private void voltagePause(VoltageLimits limits,boolean recovered,boolean needsCooling)throws IOException{
        currentControl.reset();
        if(recovered){
            releaseOverride();
            AccelerationVotes.setThermalPause(false);
            rememberVoltageState(0,true);
            pauseCooledAt=-1;
            status="电压回落，等待快充恢复";
            return;
        }
        setCurrent=0;
        try{
            if(voltageResumeMv==0||needsCooling!=voltageNeedsCooling)
                rememberVoltageState(voltageResumeMv==0?limits.targetMv:voltageResumeMv,false,needsCooling);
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
        acceleratedThisConnection=thermalRestart=false;
        handoffReason=null;
        currentControl.clearLimitedRise();
        wiredClearedThisConnection=clearWiredTargetsPending=false;
    }

    private void clearWiredCurrentsOnFull(){
        if(wiredClearedThisConnection)return;
        clearWiredTargetsPending=true;
        try{
            if(pd20w!=null)pd20w.disable();
            OplusVotes.restoreIfAdjusted(OplusVotes.Node.WIRED_FCC,null);
            OplusVotes.restoreIfAdjusted(OplusVotes.Node.WIRED_ICL,null);
            wiredClearedThisConnection=true;
        }catch(IOException|RuntimeException ignored){}
    }

    private void controlDirect(long now,OplusVotes.Node active,ChargingCurrentControl.Stage stage)throws IOException{
        if(!AccelerationVotes.thermalPauseAvailable())throw new IOException("暂停充电接口不可用。");
        if(Boolean.TRUE.equals(OplusVotes.modeEnabled(OplusVotes.Node.PLC))||
            Boolean.TRUE.equals(OplusVotes.modeEnabled(OplusVotes.Node.WIRED_CHARGE_SUSPEND)))
            throw new IOException("旁路或禁止充电生效，已交还厂商控流。");
        if(!AccelerationVotes.protocolAllowsCharging(active))throw new IOException("厂商限制当前快充协议，已交还系统控流。");
        AccelerationVotes.CurrentVotes live=readDirectVotes(active);
        boolean forced=live.forced;
        int configuredLimit=voltageGroup.maxCurrent(originalMaxCurrent,thirdPartyMaxCurrent);
        ChargingCurrentControl.Decision plan=currentControl.decide(now,target,configuredLimit,live.effective,forced,voltageRestart||thermalRestart,stage);
        if(plan.voltageHandoff){
            handoffToSystem("电压限流 ≤ "+(VOLTAGE_HANDOFF_MA/1000)+" A，系统控流");
            return;
        }
        setCurrent=plan.demand;
        String usbIssue=usbCoolDownIssue();
        if(!usbIssue.isEmpty())throw new IOException(usbIssue);
        forceLease.renew();
        currentOverride.apply(active,plan.output,forced&&plan.output==live.effective);
        acceleratedThisConnection=true;
        if(voltageRestart)rememberVoltageState(0,false);
        thermalRestart=false;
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

    private static OplusVotes.Node protocol(Integer type){
        if(type==null)return null;
        switch(type){
            case 8:return OplusVotes.Node.PPS_CURR;
            case 14:return OplusVotes.Node.VOOC_CURR;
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
        floatVoltage.reset();
        try{clearSessionState();}
        finally{coolDown.restore();}
    }

    private void releaseControl()throws IOException{
        releaseControl(false);
    }

    private void releaseControl(boolean keepVoltageRestart)throws IOException{
        protocolType=-1;
        voltageGroup=Group.UNKNOWN;
        pauseCooledAt=-1;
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
