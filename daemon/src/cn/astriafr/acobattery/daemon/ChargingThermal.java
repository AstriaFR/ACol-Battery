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

/** Session limits are additive. The manual charging mode and the thermal pause share one driver input. */
final class ChargingThermal {
    static final String ACTION="set_charge_thermal";
    static final String KEY="charge_thermal_v1";
    static final String PAUSE_KEY="charge_thermal_pause_v1";
    static final String CURRENT_KEY="charge_thermal_current_v1";
    static final String VOLTAGE_PAUSE_KEY="charge_voltage_pause_v1";
    static final int DEFAULT_TARGET=430;
    private static final int MIN_TARGET=380, MAX_TARGET=450, TARGET_STEP=10;
    static final int DEFAULT_MAX_CURRENT=8000, DEFAULT_PPS_MAX_CURRENT=5000;
    private static final int MIN_CONFIGURED_CURRENT=3000, MAX_CONFIGURED_CURRENT=12000, MAX_PPS_CONFIGURED_CURRENT=7000;
    static final int DEFAULT_MAX_VOLTAGE=4570, DEFAULT_PPS_MAX_VOLTAGE=4500;
    private static final int MIN_CONFIGURED_VOLTAGE=4470, MAX_CONFIGURED_VOLTAGE=4580, MAX_PPS_CONFIGURED_VOLTAGE=4510, VOLTAGE_STEP=10;
    private static final int PAUSE_TEMP=480;
    private static final int HIGH_SOC_PERCENT=80, SYSTEM_CHARGE_PERCENT=93, STOP_WIRED_PERCENT=90;
    private static final int FIVE_VOLT_INPUT_LIMIT_MV=5400;
    private static final int NOMINAL_FAST_INPUT_MV=11_000;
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
    private final Pd20W pd20w;
    private volatile long next=Long.MAX_VALUE;
    private volatile boolean wired,enabled;
    private boolean closed;
    private int target=DEFAULT_TARGET,maxCurrent=DEFAULT_MAX_CURRENT,ppsMaxCurrent=DEFAULT_PPS_MAX_CURRENT;
    private int maxVoltage=DEFAULT_MAX_VOLTAGE,ppsMaxVoltage=DEFAULT_PPS_MAX_VOLTAGE;
    private int current,pendingCurrent,alternatePendingCurrent;
    private int setCurrent=-1;
    private double batteryCurrent=Double.NaN,batteryPower=Double.NaN;
    private Integer batteryTemp,shellTemp,highestCell;
    private Path shellSensor;
    private long nextShellSensorSearch;
    private ChargingCompatibility hardware;
    private long nextCompatibilityCheck;
    private boolean ready;
    private int voltageResumeMv;
    private long voltageResumeAt=-1;
    private boolean voltageRestart,voltageNeedsCooling,thermalRestart;
    private boolean acceleratedThisConnection,systemHandoff;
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
        coolDown=new ChargingCoolDown(boot,coolDownOwner,value->saveOverride(ChargingCoolDown.KEY,value));
        currentOverride=new ChargingCurrentOverride(boot,protocolOwner,value->saveOverride(ChargingCurrentOverride.KEY,value));
        String[] voltageState=voltagePauseOwner.split(":",-1);
        if(Core.sameBoot(voltageState[0],boot)){
            voltageRestart=voltageState.length==2&&"restart".equals(voltageState[1]);
            if(!voltageRestart){
                Integer savedMv=voltageState.length>=2?BatteryService.integer(voltageState[1]):null;
                voltageResumeMv=savedMv!=null&&Core.cellVoltage(savedMv)&&savedMv<=VoltageLimits.HIGH_SOC_STANDARD.targetMv+VOLTAGE_STEP?
                    savedMv:VoltageLimits.PPS.targetMv;
                voltageNeedsCooling=voltageState.length==3&&"thermal".equals(voltageState[2]);
            }
        }
        String[] values=settings.split(":",-1);
        if(values.length>=2&&values.length<=6){
            Integer saved=BatteryService.integer(values[1]);
            if(saved!=null&&validTarget(saved))target=saved;
            else if(saved!=null&&saved>=400&&saved<=450&&saved%5==0)
                target=Math.min(MAX_TARGET,saved-saved%TARGET_STEP);
            enabled="1".equals(values[0]);
            Integer limit=values.length>=3?BatteryService.integer(values[2]):null;
            if(limit!=null&&validMaxCurrent(limit))maxCurrent=limit;
            Integer ppsLimit=values.length>=4?BatteryService.integer(values[3]):null;
            if(ppsLimit!=null&&validPpsMaxCurrent(ppsLimit))ppsMaxCurrent=ppsLimit;
            Integer vLimit=values.length>=5?BatteryService.integer(values[4]):null;
            if(vLimit!=null&&validMaxVoltage(vLimit))maxVoltage=vLimit;
            Integer ppsVLimit=values.length==6?BatteryService.integer(values[5]):null;
            if(ppsVLimit!=null&&validPpsMaxVoltage(ppsVLimit))ppsMaxVoltage=ppsVLimit;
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
    static boolean validMaxCurrent(int value){
        return value>=MIN_CONFIGURED_CURRENT&&value<=MAX_CONFIGURED_CURRENT&&value%FINE_CURRENT_STEP==0;
    }
    static boolean validPpsMaxCurrent(int value){
        return value>=MIN_CONFIGURED_CURRENT&&value<=MAX_PPS_CONFIGURED_CURRENT&&value%FINE_CURRENT_STEP==0;
    }
    static boolean validMaxVoltage(int value){
        return value>=MIN_CONFIGURED_VOLTAGE&&value<=MAX_CONFIGURED_VOLTAGE&&value%VOLTAGE_STEP==0;
    }
    static boolean validPpsMaxVoltage(int value){
        return value>=MIN_CONFIGURED_VOLTAGE&&value<=MAX_PPS_CONFIGURED_VOLTAGE&&value%VOLTAGE_STEP==0;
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
            AccelerationVotes.thermalPauseOwned()||coolDown.owned()||currentOverride.owned();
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

    JSONObject snapshot()throws JSONException{
        synchronized(OplusVotes.class){
            long now=SystemClock.elapsedRealtime();
            String unavailable=availabilityIssue(now,false);
            if(enabled&&!wired&&unavailable.isEmpty())readMetrics(now,compatibility(now,false),BatteryService.readBatteryLog());
            return new JSONObject().put("enabled",enabled).put("target",target).put("maxCurrent",maxCurrent)
                .put("ppsMaxCurrent",ppsMaxCurrent)
                .put("maxVoltage",maxVoltage).put("ppsMaxVoltage",ppsMaxVoltage)
                .put("voltageLocked",voltageLocked())
                .put("configured",enabled||target!=DEFAULT_TARGET||maxCurrent!=DEFAULT_MAX_CURRENT||ppsMaxCurrent!=DEFAULT_PPS_MAX_CURRENT||maxVoltage!=DEFAULT_MAX_VOLTAGE||ppsMaxVoltage!=DEFAULT_PPS_MAX_VOLTAGE)
                .put("available",unavailable.isEmpty()).put("unavailableReason",unavailable)
                .put("status",status).put("batteryTemperature",batteryTemp).put("shellTemperature",shellTemp)
                .put("highestCellMv",highestCell)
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

    void configure(boolean enable,int requested,Integer requestedMax)throws IOException{
        configure(enable,requested,requestedMax,null);
    }

    void configure(boolean enable,int requested,Integer requestedMax,Integer requestedPpsMax)throws IOException{
        configure(enable,requested,requestedMax,requestedPpsMax,null,null);
    }

    void configure(boolean enable,int requested,Integer requestedMax,Integer requestedPpsMax,Integer requestedMaxVoltage,Integer requestedPpsMaxVoltage)throws IOException{
        synchronized(OplusVotes.class){
            int limit=requestedMax==null?maxCurrent:requestedMax;
            int ppsLimit=requestedPpsMax==null?ppsMaxCurrent:requestedPpsMax;
            int vLimit=requestedMaxVoltage==null?maxVoltage:requestedMaxVoltage;
            int ppsVLimit=requestedPpsMaxVoltage==null?ppsMaxVoltage:requestedPpsMaxVoltage;
            if(closed||!validTarget(requested)||!validMaxCurrent(limit)||!validPpsMaxCurrent(ppsLimit)||
                !validMaxVoltage(vLimit)||!validPpsMaxVoltage(ppsVLimit))throw new IOException("充电加速设置无效。");
            if(enable&&voltageLocked()&&(vLimit!=maxVoltage||ppsVLimit!=ppsMaxVoltage))
                throw new IOException("实际开始加速后不可调整极限电压。");
            long now=SystemClock.elapsedRealtime();
            if(enable){
                String unavailable=availabilityIssue(now,true);
                if(!unavailable.isEmpty())throw new IOException(unavailable+"。");
            }
            if(enable==enabled&&requested==target&&limit==maxCurrent&&ppsLimit==ppsMaxCurrent&&
                vLimit==maxVoltage&&ppsVLimit==ppsMaxVoltage&&(enable||!hasOwnedState()))return;
            boolean starting=enable&&!enabled;
            save(KEY,(enable?"1":"0")+":"+requested+":"+limit+":"+ppsLimit+":"+vLimit+":"+ppsVLimit);
            if(enable!=enabled||requested!=target){
                pauseCooledAt=-1;currentControl.reset();
            }
            enabled=enable;ready=enable;target=requested;maxCurrent=limit;ppsMaxCurrent=ppsLimit;
            maxVoltage=vLimit;ppsMaxVoltage=ppsVLimit;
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
            configure(false,DEFAULT_TARGET,DEFAULT_MAX_CURRENT,DEFAULT_PPS_MAX_CURRENT,DEFAULT_MAX_VOLTAGE,DEFAULT_PPS_MAX_VOLTAGE);
            if(hasOwnedState())throw new IOException("充电加速的覆盖尚未完全解除。");
        }
    }

    long deadline(){return next;}
    long wakeDeadline(){return wired||currentOverride.owned()?next:Long.MAX_VALUE;}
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
                    ChargingCompatibility profile=compatibility(now,false);
                    String unavailable=ready?profile.issue:availabilityIssue(now,false);
                    ready=unavailable.isEmpty();
                    if(ready){
                        control(now,profile,syncCoolDown());
                    }else{
                        try{releaseCurrents();}finally{coolDown.restore();}
                        currentControl.reset();setCurrent=-1;
                        status=unavailable;
                    }
                }else clearDisabledState();
            }catch(IOException failure){
                try{releaseCurrents();}
                catch(IOException cleanup){failure.addSuppressed(cleanup);}
                currentControl.reset();setCurrent=-1;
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
            finally{coolDown.restore();}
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

    private void control(long now,ChargingCompatibility profile,String usbIssue)throws IOException{
        setCurrent=-1;
        batteryCurrent=Double.NaN;
        batteryPower=Double.NaN;
        Map<String,String> log=BatteryService.readBatteryLog();
        Boolean usb=PowerInputs.parseOnline(BatteryService.read(ChargingCompatibility.USB+"online"));
        Boolean vendor=PowerInputs.parseOnline(log.get("wired_online"));
        boolean online=Boolean.TRUE.equals(usb)||Boolean.TRUE.equals(vendor);
        boolean voltageRecovery=voltageResumeMv>0||voltageRestart;
        boolean checkPresence=acceleratedThisConnection||systemHandoff||voltageRecovery||AccelerationVotes.thermalPauseOwned();
        Boolean present=!online&&checkPresence?PowerInputs.parseOnline(BatteryService.read(ChargingCompatibility.USB+"present")):null;
        boolean connected=online||Boolean.TRUE.equals(present);
        boolean known=connected||Boolean.FALSE.equals(usb)||Boolean.FALSE.equals(vendor)||Boolean.FALSE.equals(present);
        if(voltageRecovery&&!connected&&!Boolean.FALSE.equals(present)&&!(Boolean.FALSE.equals(usb)&&Boolean.FALSE.equals(vendor))){
            wired=true;
            known=false;
        }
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
        boolean reachedHandoff=known&&Core.validPercentage(percentage)&&percentage>=SYSTEM_CHARGE_PERCENT;
        boolean protectionOwned=voltageResumeMv>0||AccelerationVotes.thermalPauseOwned();
        if(systemHandoff||reachedHandoff&&!protectionOwned){
            handoffToSystem();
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
        // A missing VBUS sample must not raise the protection threshold while PPS is still reported.
        boolean pps=reportedProtocol==OplusVotes.Node.PPS_CURR&&(inputMv>=FIVE_VOLT_INPUT_LIMIT_MV||!Core.finite(inputMv));
        ChargingCurrentControl.Stage stage=Core.validPercentage(percentage)?
            ChargingCurrentControl.Stage.fromPercentage(percentage,HIGH_SOC_PERCENT):ChargingCurrentControl.Stage.PRIMARY;
        int voltageDelta=pps?ppsMaxVoltage-DEFAULT_PPS_MAX_VOLTAGE:maxVoltage-DEFAULT_MAX_VOLTAGE;
        VoltageLimits voltageLimits=profile.limits(pps,stage==ChargingCurrentControl.Stage.HIGH_SOC).shifted(voltageDelta);
        int observedType=active==null?-1:chargeType;
        boolean protocolChanged=observedType!=protocolType;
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
            controlDirect(now,active,inputMv,stage);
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

    private void handoffToSystem()throws IOException{
        releaseControl();
        currentControl.clearLimitedRise();
        systemHandoff=true;
        status=SYSTEM_CHARGING;
    }

    private void resetConnection(){
        acceleratedThisConnection=systemHandoff=thermalRestart=false;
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

    private void controlDirect(long now,OplusVotes.Node active,double inputMv,ChargingCurrentControl.Stage stage)throws IOException{
        if(!AccelerationVotes.thermalPauseAvailable())throw new IOException("暂停充电接口不可用。");
        if(Boolean.TRUE.equals(OplusVotes.modeEnabled(OplusVotes.Node.PLC))||
            Boolean.TRUE.equals(OplusVotes.modeEnabled(OplusVotes.Node.WIRED_CHARGE_SUSPEND)))
            throw new IOException("旁路或禁止充电生效，已交还厂商控流。");
        if(!AccelerationVotes.protocolAllowsCharging(active))throw new IOException("厂商限制当前快充协议，已交还系统控流。");
        AccelerationVotes.CurrentVotes live=readDirectVotes(active);
        boolean forced=live.forced;
        Integer adapterPower=ChargingCompatibility.power("adapter_power");
        Integer negotiatedPower=ChargingCompatibility.power("cpa_power");
        int powerLimit=negotiatedCurrentLimit(adapterPower,negotiatedPower,inputMv);
        if(powerLimit<MIN_CURRENT)throw new IOException("协商功率不可用，厂商控流。");

        int configuredLimit=active==OplusVotes.Node.PPS_CURR?ppsMaxCurrent:maxCurrent;
        ChargingCurrentControl.Decision plan=currentControl.decide(now,target,configuredLimit,live.effective,forced,voltageRestart||thermalRestart,stage);
        setCurrent=plan.demand;
        String usbIssue=usbCoolDownIssue();
        if(!usbIssue.isEmpty())throw new IOException(usbIssue);
        forceLease.renew();
        int allowed=Math.min(powerLimit,active.maximum);
        int output=Math.min(plan.output,roundDown(allowed));
        currentOverride.apply(active,output,forced&&output==live.effective);
        acceleratedThisConnection=true;
        if(voltageRestart)rememberVoltageState(0,false);
        thermalRestart=false;
        status=(stage==ChargingCurrentControl.Stage.HIGH_SOC?"快充后段 · ":"快充前段 · ")+(output<plan.output?"上限 "+live.limitStatus(powerLimit,allowed):plan.status);
    }

    private AccelerationVotes.CurrentVotes readDirectVotes(OplusVotes.Node active)throws IOException{
        AccelerationVotes.CurrentVotes live=AccelerationVotes.readCurrentVotes(active);
        if(live==null||live.effective>ChargingCompatibility.MAX_DRIVER_CURRENT)
            throw new IOException("当前协议的电流投票不可用。");
        if(live.forced&&!currentOverride.owns(active,live.effective))
            throw new IOException("手动电流覆盖生效，充电加速待命。");
        return live;
    }

    static int negotiatedCurrentLimit(Integer adapterPower,Integer negotiatedPower,double inputMv){
        if(adapterPower==null||negotiatedPower==null||adapterPower<=0||negotiatedPower<=0||
            !Core.finite(inputMv)||inputMv<FIVE_VOLT_INPUT_LIMIT_MV)return 0;
        int powerMw=Math.min(adapterPower,negotiatedPower);
        return (int)(powerMw*1000L/Math.max(NOMINAL_FAST_INPUT_MV,inputMv));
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
        setCurrent=-1;batteryCurrent=Double.NaN;
        releaseControl();
        status="";
    }

    private void clearDisabledState()throws IOException{
        try{clearSessionState();}
        finally{coolDown.restore();}
    }

    private void releaseControl()throws IOException{
        releaseControl(false);
    }

    private void releaseControl(boolean keepVoltageRestart)throws IOException{
        protocolType=-1;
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
