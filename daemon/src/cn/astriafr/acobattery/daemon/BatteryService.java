package cn.astriafr.acobattery.daemon;
import android.content.*;
import android.os.*;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Function;
import cn.astriafr.acobattery.common.*;
/** Battery interfaces, fallback sources and battery-information snapshots. */
final class BatteryService {
    final Context ctx;
    private final Integer designCapacityMah;
    final GaugeFcc gaugeFcc;
    BatteryService(Context ctx){
        this(ctx,new GaugeFcc("","",ignored->{}));
    }
    BatteryService(Context ctx,GaugeFcc gaugeFcc){
        this.ctx=ctx;
        this.gaugeFcc=gaugeFcc;
        designCapacityMah=readDesignCapacityMah(read(BAT+"design_capacity"),new File(PS));
    }

    Integer designCapacityMah(){return designCapacityMah;}

    static final String BAT="/sys/class/oplus_chg/battery/";
    static final String PS="/sys/class/power_supply/";
    static final PowerInputs POWER_INPUTS=new PowerInputs(new File(PS),path->new String(Files.readAllBytes(Paths.get(path)),StandardCharsets.UTF_8));
    static final SystemPower SYSTEM_POWER=new SystemPower();
    static volatile String powerInputDiagnostics="";
    private static File alternateSupply;
    private static long nextBatteryScan;
    static String read(String path) {
        try {return new String(Files.readAllBytes(Paths.get(path)),StandardCharsets.UTF_8).trim();}
        catch(Exception e){return "";}
    }
    static double num(String s) {try{return Double.parseDouble(s.trim());}catch(Exception e){return Double.NaN;}}
    static Double nullable(double v){return Core.finite(v)?v:null;}
    private static boolean internalBattery(File supply){
        return "Battery".equalsIgnoreCase(read(new File(supply,"type").getPath()))
            &&!"Device".equalsIgnoreCase(read(new File(supply,"scope").getPath()))
            &&!"0".equals(read(new File(supply,"present").getPath()));
    }
    static Integer readDesignCapacityMah(String vendorValue,File powerSupplies){
        Integer vendorMah=integer(vendorValue);
        if(vendorMah!=null&&vendorMah>=1000&&vendorMah<=20000)return vendorMah;

        File primary=new File(powerSupplies,"battery");
        Integer standardMah=internalBattery(primary)?readStandardDesignCapacityMah(primary):null;
        if(standardMah!=null)return standardMah;
        try{
            return readStandardDesignCapacityMah(discoverAlternateBattery(powerSupplies));
        }catch(SecurityException ignored){return null;}
    }
    private static Integer readStandardDesignCapacityMah(File supply){
        if(supply==null)return null;
        Integer microampHours=integer(read(new File(supply,"charge_full_design").getPath()));
        if(microampHours==null||microampHours<1_000_000||microampHours>20_000_000)return null;
        return (microampHours+500)/1000;
    }
    static File discoverAlternateBattery(File root){
        File[] entries=root.listFiles();
        if(entries==null)return null;
        File found=null;
        boolean ambiguous=false;
        for(File entry:entries){
            String name=entry.getName();
            if(name.equals("battery")||!internalBattery(entry))continue;
            if(name.equals("main_battery"))return entry;
            if(found==null)found=entry;
            else ambiguous=true;
        }
        return ambiguous?null:found;
    }
    static int detectCellCount(){
        return detectCellCount(read(BAT+"aging_ffc_data"),new File(PS),new File(BAT).isDirectory());
    }
    static int detectCellCount(String vendor,File root,boolean vendorGauge){
        int count=Core.detectCellCount(vendor);
        if(count!=0)return count;
        File primary=new File(root,"battery"),alternate=discoverAlternateBattery(root);
        if(!internalBattery(primary))primary=null;
        int first=reportedCells(primary),second=reportedCells(alternate);
        if(first>0||second>0){
            if(first>2||second>2||first>0&&second>0&&first!=second)return 0;
            return Math.max(first,second);
        }
        first=designCells(primary,vendorGauge);second=designCells(alternate,vendorGauge);
        return first!=0&&second!=0&&first!=second?0:Math.max(first,second);
    }
    private static int reportedCells(File supply){
        Integer count=supply==null?null:integer(read(new File(supply,"number_of_serial_cells").getPath()));
        return count==null?0:Math.max(0,count);
    }
    private static int designCells(File supply,boolean vendorGauge){
        if(supply==null)return 0;
        double min=num(read(new File(supply,"voltage_min_design").getPath()))/1000;
        double max=num(read(new File(supply,"voltage_max_design").getPath()))/1000;
        double now=num(read(new File(supply,"voltage_now").getPath()))/1000;
        // A per-cell voltage can also be reported by a dual-cell vendor gauge.
        // Only infer from a consistent set of pack properties on the same supply.
        if(now<min||now>max||!Core.finite(now))return 0;
        if(!vendorGauge&&min>=2200&&min<=3900&&max>=4000&&max<=4800)return 1;
        if(min>=4400&&min<=7800&&max>=8000&&max<=9600)return 2;
        return 0;
    }
    static synchronized File alternateBattery(){
        long now=SystemClock.elapsedRealtime();
        if(nextBatteryScan==0||now>=nextBatteryScan){
            alternateSupply=discoverAlternateBattery(new File(PS));
            nextBatteryScan=now+60000;
        }
        return alternateSupply;
    }
    static String alternateReading(String node){
        File supply=alternateBattery();
        return supply==null?"":read(new File(supply,node).getPath());
    }
    static long batteryProperty(Context ctx,int property){
        if(ctx==null)return Long.MIN_VALUE;
        try{
            BatteryManager manager=ctx.getSystemService(BatteryManager.class);
            return manager==null?Long.MIN_VALUE:manager.getLongProperty(property);
        }catch(Exception ignored){return Long.MIN_VALUE;}
    }
    static PowerInputs.Result online(Context ctx) {
        PowerInputs.Result result=POWER_INPUTS.resolve(()->SYSTEM_POWER.read(SystemClock.elapsedRealtime(),()->{
            if(ctx==null)return null;
            Intent battery=ctx.registerReceiver(null,new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if(battery==null)throw new IOException("ACTION_BATTERY_CHANGED 返回空广播");
            if(!battery.hasExtra(BatteryManager.EXTRA_PLUGGED))throw new IOException("电池广播缺少 plugged 字段");
            return String.valueOf(battery.getIntExtra(BatteryManager.EXTRA_PLUGGED,-1));
        },()->{
            java.lang.Process process=new ProcessBuilder("/system/bin/dumpsys","-t","1","battery").redirectErrorStream(true).start();
            ProcessResponse output=ProcessResponse.read(process,System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(2),32768);
            if(output.code!=0)throw new IOException("dumpsys battery 退出码="+output.code+"；"+output.text.substring(0,Math.min(512,output.text.length())));
            return output.text;
        }));
        powerInputDiagnostics=result.known?"":result.diagnostics;
        if(!result.known)FallbackDiagnostics.record("充电连接状态不可用",result.diagnostics);
        return result;
    }
    static Core.Reading readHardware(String[] knownHeader) {
        return readHardware(null,knownHeader,detectCellCount());
    }
    static Core.Reading readGauge(Context ctx,int cells) {
        return readGauge(ctx,cells,true);
    }
    static final class MonitorTemperature {
        final double celsius;
        final boolean charging;
        MonitorTemperature(double celsius,boolean charging){this.celsius=celsius;this.charging=charging;}
    }
    static MonitorTemperature readMonitorTemperature(Context ctx){
        double temp=readBatteryLogSample(null).temperature();
        if(!Core.batteryTemperature(temp))temp=num(read(PS+"battery/temp"))/10;
        if(!Core.batteryTemperature(temp))temp=num(alternateReading("temp"))/10;
        String status=read(PS+"battery/status");
        if(ctx!=null&&(status.isEmpty()||!Core.batteryTemperature(temp))){
            try{
                Intent battery=ctx.registerReceiver(null,new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                if(battery!=null){
                    if(!Core.batteryTemperature(temp))temp=battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE,Integer.MIN_VALUE)/10.0;
                    if(status.isEmpty()&&battery.getIntExtra(BatteryManager.EXTRA_STATUS,0)==BatteryManager.BATTERY_STATUS_CHARGING)status="Charging";
                }
            }catch(Exception ignored){}
        }
        return new MonitorTemperature(Core.batteryTemperature(temp)?temp:Double.NaN,"Charging".equalsIgnoreCase(status));
    }
    static Core.Reading readGauge(Context ctx,int cells,boolean withTemperature) {
        return readGauge(ctx,cells,true,true,withTemperature);
    }
    static Core.Reading readChargingGauge(Context ctx,int cells,Map<String,String> log){
        // Allow BatteryManager for current without introducing voltage broadcasts in the control loop.
        return readGauge(ctx,cells,true,true,false,log,false);
    }

    static Core.Reading readBatteryInfoGauge(Context ctx,int cells,Map<String,String> log) {
        return readGauge(ctx,cells,true,true,false,log,true);
    }
    private static Core.Reading readGauge(Context ctx,int cells,boolean withVoltage,boolean withCurrent,boolean withTemperature) {
        return readGauge(ctx,cells,withVoltage,withCurrent,withTemperature,withTemperature?readBatteryLog():null,true);
    }
    private static Core.Reading readGauge(Context ctx,int cells,boolean withVoltage,boolean withCurrent,boolean withTemperature,Map<String,String> log,boolean allowBroadcast) {
        Core.Reading r=new Core.Reading();r.elapsed=SystemClock.elapsedRealtime();r.wall=System.currentTimeMillis();
        r.cellCount=Core.effectiveCellCount(cells);r.onlineKnown=false;
        if(!withVoltage&&!withCurrent&&!withTemperature)return r;
        // Reading bcc_parms requests a new ADSP gauge response. GET_BATT_VOL alone
        // can return a stale BCC cache on some drivers.
        Core.applyBcc(r,read(BAT+"bcc_parms"));
        if(!withVoltage)r.vmin=r.vmax=r.cell1=r.cell2=Double.NaN;
        if(!withCurrent){r.current=Double.NaN;r.currentSource="";}
        if(log==null&&(withTemperature||withCurrent&&!Core.finite(r.current)))log=readBatteryLog();
        if(withCurrent&&!Core.finite(r.current))ChargingLog.applyCurrent(r,log);
        if(withTemperature)Core.preferBatteryLogTemperature(r,num(log.get("batt_temp"))/10.0);
        else {r.temp=Double.NaN;r.tempSource="";}
        boolean needVoltage=withVoltage&&!Core.finite(r.displayVoltage());
        boolean needCurrent=withCurrent&&!Core.finite(r.current);
        boolean needTemperature=withTemperature&&!Core.finite(r.temp);
        if(needVoltage||needCurrent||needTemperature){
            double voltage=Double.NaN,temp=Double.NaN;
            if(ctx!=null&&allowBroadcast&&(needVoltage||needTemperature)){
                try {
                    Intent battery=ctx.registerReceiver(null,new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                    if(battery!=null){
                        if(needVoltage)voltage=battery.getIntExtra(BatteryManager.EXTRA_VOLTAGE,-1);
                        int rawTemp=battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE,Integer.MIN_VALUE);
                        if(needTemperature&&rawTemp!=Integer.MIN_VALUE)temp=rawTemp/10.0;
                    }
                }catch(Exception ignored){}
            }
            double current=needCurrent?batteryProperty(ctx,BatteryManager.BATTERY_PROPERTY_CURRENT_NOW):Double.NaN;
            applyGaugeFallback(r,voltage,current,temp,needVoltage,needTemperature,
                node->read(PS+"battery/"+node),BatteryService::alternateReading);
            List<String> missing=new ArrayList<>(3);
            if(withVoltage&&!Core.finite(r.displayVoltage()))missing.add("电压");
            if(withCurrent&&!Core.finite(r.current))missing.add("电流");
            if(withTemperature&&!Core.finite(r.temp))missing.add("温度");
            if(!missing.isEmpty())FallbackDiagnostics.record("电池读数缺失",String.join("、",missing)+"在可用接口中均未取得有效读数。");
        }
        return r;
    }
    static void applyGaugeFallback(Core.Reading r,double voltage,double current,double temp,boolean withVoltage,boolean withTemperature,
            Function<String,String> fixed,Function<String,String> alternate){
        if(withVoltage&&!Core.finite(r.displayVoltage())&&!Core.finite(Core.systemVoltage(r.cellCount,voltage))){
            voltage=num(fixed.apply("voltage_now"))/1000;
            if(!Core.finite(Core.systemVoltage(r.cellCount,voltage)))voltage=num(alternate.apply("voltage_now"))/1000;
        }
        boolean useTemperatureNode=withTemperature&&!Core.batteryTemperature(r.temp)&&!Core.batteryTemperature(temp);
        if(useTemperatureNode){
            temp=num(fixed.apply("temp"))/10;
            if(!Core.batteryTemperature(temp))temp=num(alternate.apply("temp"))/10;
        }
        Core.applySystem(r,withVoltage?voltage:Double.NaN,current,withTemperature?temp:Double.NaN);
        if(useTemperatureNode&&Core.batteryTemperature(r.temp))r.tempSource="temp";
    }
    static Core.Reading readGameHardware(Context ctx,int cells,int metrics){
        boolean voltage=(metrics&(GameMetrics.VOLTAGE|GameMetrics.WATTS))!=0;
        boolean current=(metrics&(GameMetrics.CURRENT|GameMetrics.WATTS))!=0;
        boolean temp=(metrics&GameMetrics.BATTERY_TEMP)!=0;
        boolean capacity=(metrics&GameMetrics.CAPACITY)!=0,level=(metrics&GameMetrics.LEVEL)!=0;
        Core.Reading r=readGauge(ctx,cells,voltage,current,temp);
        r.gamePartial=true;
        r.gameAccounting=(metrics&GameMetrics.ACCOUNTING)==GameMetrics.ACCOUNTING;
        if(capacity)readRemainingCapacity(ctx,r);
        if(level)readPercentage(ctx,r);
        PowerInputs.Result power=online(ctx);r.online=power.online;r.onlineKnown=power.known;r.onlineSource=power.source;
        if(capacity&&!Core.finite(r.rm)||level&&!Core.validPercentage(r.pct)
            ||voltage&&!Core.finite(r.displayVoltage())||current&&!Core.finite(r.current)||temp&&!Core.finite(r.temp))
            r.error="部分电池读数缺失";
        return r;
    }
    static void readRemainingCapacity(Context ctx,Core.Reading r) {
        r.rm=num(read(BAT+"battery_rm"));r.rmSource="";
        if(Core.finite(r.rm)&&r.rm>=0){r.rmSource="battery_rm";return;}
        r.rm=Double.NaN;
        long counter=batteryProperty(ctx,BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER);
        r.rm=Core.remainingMah(counter);
        if(Core.finite(r.rm)){r.rmSource="android";return;}
        Integer charge=integer(read(PS+"battery/charge_now"));
        if(charge==null||charge<0)charge=integer(alternateReading("charge_now"));
        if(charge!=null)r.rm=Core.remainingMah(charge);
        if(Core.finite(r.rm))r.rmSource="charge_now";
        else FallbackDiagnostics.record("剩余容量缺失","battery_rm、CHARGE_COUNTER 和 charge_now 均未提供有效读数。");
    }
    static void readPercentage(Context ctx,Core.Reading r){
        r.pct=num(read(PS+"battery/capacity"));
        if(Core.validPercentage(r.pct)){r.pctSource="capacity";return;}
        r.pct=batteryProperty(ctx,BatteryManager.BATTERY_PROPERTY_CAPACITY);
        if(Core.validPercentage(r.pct)){r.pctSource="android";return;}
        if(ctx!=null)try{
            Intent battery=ctx.registerReceiver(null,new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if(battery!=null){
                r.pct=Core.levelPercentage(battery.getIntExtra(BatteryManager.EXTRA_LEVEL,-1),battery.getIntExtra(BatteryManager.EXTRA_SCALE,-1));
                if(Core.validPercentage(r.pct)){r.pctSource="battery_broadcast";return;}
            }
        }catch(Exception ignored){}
        r.pct=num(alternateReading("capacity"));
        if(Core.validPercentage(r.pct)){r.pctSource="alternate_capacity";return;}
        r.pct=Double.NaN;
        FallbackDiagnostics.record("系统电量校验","电池节点和系统接口均未提供有效电量。");
    }
    static Core.Reading readHardware(Context ctx,String[] knownHeader,int cells) {
        return readHardware(ctx,knownHeader,cells,null);
    }
    static Core.Reading readHardware(Context ctx,String[] knownHeader,int cells,java.util.function.Consumer<String[]> rememberHeader) {
        ChargingLog.Sample log=readBatteryLogSample(knownHeader);
        Core.Reading r=readGauge(ctx,cells,true,true,true,log.data(),true);
        readRemainingCapacity(ctx,r);readPercentage(ctx,r);
        if(cells==0)FallbackDiagnostics.record("无法读取电芯数量","暂按单电芯计算。请在参数设置中手动选择单电芯或双电芯。");
        PowerInputs.Result power=online(ctx);r.online=power.online;r.onlineKnown=power.known;r.onlineSource=power.source;
        log.applyCharging(r);
        if(rememberHeader!=null&&log.header().length>1)rememberHeader.accept(log.header());
        r.source="cells="+cells+"; voltage="+r.voltageSource+"; current="+r.currentSource+"; remaining="+r.rmSource+"; capacity="+r.pctSource;
        if(!r.onlineKnown)r.error="充电连接状态暂不可用，记录采样等待重试";
        else if(!r.valid())r.error="剩余容量 / 系统电量读取失败";
        else if(!Core.finite(r.displayVoltage())||!Core.finite(r.current))r.error="电压或电流读取失败，保留缺口";
        else if(!Core.finite(r.temp))r.error="温度读取失败，保留缺口";
        return r;
    }
    static Integer integer(String value){try{return Integer.valueOf(value.trim());}catch(Exception e){return null;}}
    private static ChargingLog.Sample readBatteryLogSample(String[] header){
        return ChargingLog.sample(header,BAT,BatteryService::read);
    }
    static Map<String,String> readBatteryLog(){
        return readBatteryLogSample(null).data();
    }
    static int gaugeSoc(String chipSoc,Map<String,String> log){
        Integer soc=integer(chipSoc);
        if(soc==null||soc<0||soc>100)soc=integer(log.get("batt_soc"));
        return soc!=null&&soc>=0&&soc<=100?soc:-1;
    }
    static int gaugeRm(double batteryRm,Map<String,String> log){
        if(batteryRm>0&&batteryRm<=20000)return (int)Math.round(batteryRm);
        Integer rm=integer(log.get("batt_rm"));
        return rm!=null&&rm>0?rm:0;
    }
    static int unplugSoc(){
        String chip=read(BAT+"chip_soc");
        int soc=gaugeSoc(chip,Collections.emptyMap());
        return soc>=0?soc:gaugeSoc(chip,readBatteryLog());
    }
    static GaugeFcc.Estimate settledFcc(){
        Map<String,String> log=readBatteryLog();
        Integer direct=integer(log.get("batt_fcc"));
        if(direct!=null&&direct>0)return null;
        return GaugeFcc.estimate(gaugeRm(num(read(BAT+"battery_rm")),log),gaugeSoc(read(BAT+"chip_soc"),log));
    }
    void foregroundFcc(JSONObject info,Map<String,String> log,Core.Reading r,boolean charging)throws JSONException{
        int direct=info.optInt("battFcc");
        if(direct>0&&r.rm>=0&&r.rm<=direct)return;
        int soc=gaugeSoc(read(BAT+"chip_soc"),log);
        if(soc>=0)info.put("gaugeSoc",soc);
        if(direct>0)return;
        int rm=gaugeRm("battery_rm".equals(r.rmSource)?r.rm:Double.NaN,log);
        GaugeFcc.put(info,gaugeFcc.foreground(r.elapsed,rm,soc,charging&&soc>=70&&soc<90));
    }
    static Integer chargingTemperature(String value){
        Integer parsed=integer(value);
        return parsed!=null&&parsed>=-400&&parsed<=1250?parsed:null;
    }
    static Integer readChargingBatteryTemperature(Map<String,String> batteryLog){
        Integer temperature=chargingTemperature(batteryLog.get("batt_temp"));
        return temperature!=null?temperature:chargingTemperature(read(PS+"battery/temp"));
    }
    static Object jsonValue(Object value){return value==null?JSONObject.NULL:value;}
    static String optionalText(String value){return value.isEmpty()?null:value;}
    static String readBatteryType(){return read(BAT+"battery_type");}
    static Integer readFastDropSocVoltage(String batteryType){
        return readFastDropSocVoltage(batteryType,Paths.get("/proc/device-tree/soc/oplus,comm"),
            Paths.get("/sys/firmware/devicetree/base/soc/oplus,comm"));
    }
    static Integer readFastDropSocVoltage(String batteryType,Path... roots){
        boolean named=batteryType!=null&&batteryType.matches("[a-zA-Z0-9_-]+");
        for(Path root:roots){
            try{
                if(!Files.isDirectory(root))continue;
                // Both properties must come from the same battery profile.
                Path specific=named?root.resolve(batteryType):root;
                Path node=Files.isDirectory(specific)?specific:root;
                if(!Files.isRegularFile(node.resolve("oplus_spec,support_uisoc_low_battery_control")))continue;
                Path voltage=node.resolve("oplus_spec,volt_of_fast_drop_soc_1");
                try(DataInputStream in=new DataInputStream(Files.newInputStream(voltage))){
                    int mv=in.readInt(); // One big-endian device-tree cell.
                    if(mv>0&&mv<10000&&in.read()==-1)return mv;
                }
            }catch(IOException|SecurityException ignored){/* Try the other device-tree mount. */}
        }
        return null;
    }
    Integer readCycleCount(){
        Integer cycles=integer(read(PS+"battery/cycle_count"));
        if(cycles==null||cycles<0)try{
            Intent intent=ctx.registerReceiver(null,new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            int value=intent==null?-1:intent.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT,-1);cycles=value>=0?value:null;
        }catch(Exception ignored){cycles=null;}
        return cycles;
    }
    enum BatteryInfoUse { DASHBOARD, MORE, HISTORY }

    static final class BatteryProfile {
        final String type,serial,date;
        final List<int[]> coefficients;
        BatteryProfile(String type,String serial,String date,List<int[]> coefficients){
            this.type=type;this.serial=serial;this.date=date;this.coefficients=coefficients;
        }
        boolean complete(){return !type.isEmpty()&&!serial.isEmpty()&&!date.isEmpty()&&!coefficients.isEmpty();}
    }
    // Per More-page subscription. Stable identification and device-tree reads are
    // throttled; live cutoff/FCC/SOH and historical captures are always sampled separately.
    static final class MoreProfileCache {
        private BatteryProfile profile;
        private long next;
        BatteryProfile get(long now,java.util.function.Supplier<BatteryProfile> read){
            if(profile==null||now>=next){
                profile=read.get();
                next=now+(profile.complete()?60_000L:10_000L);
            }
            return profile;
        }
    }
    private static BatteryProfile batteryProfile(boolean identity){
        String type=readBatteryType();byte[] coefficients=new byte[0];
        String tree="/proc/device-tree/soc/oplus,mms_gauge/";
        String[] paths=type.matches("[A-Za-z0-9_.-]+")?new String[]{tree+type+"/deep_spec,term_coeff",tree+"deep_spec,term_coeff"}:new String[]{tree+"deep_spec,term_coeff"};
        for(String path:paths)try{coefficients=Files.readAllBytes(Paths.get(path));break;}catch(IOException ignored){}
        return new BatteryProfile(type,identity?read(BAT+"battery_sn"):"",identity?read(BAT+"battery_manu_date"):"",BatteryDetails.coefficients(coefficients));
    }
    JSONObject batteryInfoSnapshot(boolean compensationFloorConfirmed)throws Exception {
        return batteryInfoSnapshot(compensationFloorConfirmed,Double.NaN);
    }
    JSONObject batteryInfoSnapshot(boolean compensationFloorConfirmed,double tailRm)throws Exception {
        return batteryInfo(BatteryInfoUse.HISTORY,compensationFloorConfirmed,tailRm,readBatteryLog());
    }
    static Integer floatVoltageMv(){
        Long value=OplusVotes.readEffectiveValue(OplusVotes.Node.FV_MIN);
        return value!=null&&Core.cellVoltage(value)?value.intValue():null;
    }
    JSONObject batteryInfo(BatteryInfoUse use,boolean compensationFloorConfirmed,double tailRm,Map<String,String> batteryLog)throws Exception {
        return batteryInfo(use,compensationFloorConfirmed,tailRm,batteryLog,null);
    }
    JSONObject batteryInfo(BatteryInfoUse use,boolean compensationFloorConfirmed,double tailRm,Map<String,String> batteryLog,MoreProfileCache moreCache)throws Exception {
        Integer fcc=integer(read(BAT+"battery_fcc")),battFcc=integer(batteryLog.get("batt_fcc"));
        if(fcc!=null&&fcc<=0)fcc=null;
        if(battFcc!=null&&battFcc<=0)battFcc=null;
        Integer cutoff=BatteryDetails.termVoltage(read("/proc/oplus-votable/GAUGE_TERM_VOLTAGE/status")),design=designCapacityMah();
        JSONObject info=new JSONObject().put("fcc",jsonValue(fcc)).put("battFcc",jsonValue(battFcc))
            .put("cutoffMv",jsonValue(cutoff)).put("designCapacity",jsonValue(design));
        if(use!=BatteryInfoUse.MORE){
            info.put("cycles",jsonValue(readCycleCount())).put("floatVoltageMv",jsonValue(floatVoltageMv()));
            GaugeFcc.put(info,battFcc==null?gaugeFcc.cached():null);
        }
        if(use==BatteryInfoUse.DASHBOARD){
            Integer qmax=integer(batteryLog.get("batt_qmax"));
            return info.put("qmax",jsonValue(BatteryDetails.normalizeQmax(qmax,fcc,design)));
        }

        Integer soh=integer(read(BAT+"battery_soh"));
        if(soh!=null&&(soh<=0||soh>100))soh=null;
        BatteryProfile profile=use==BatteryInfoUse.MORE&&moreCache!=null?
            moreCache.get(SystemClock.elapsedRealtime(),()->batteryProfile(true)):batteryProfile(use==BatteryInfoUse.MORE);
        List<int[]> table=profile.coefficients;
        Integer lowest=BatteryDetails.lowestCutoff(table);
        boolean confirmed=BatteryDetails.confirmCompensationFloor(compensationFloorConfirmed,cutoff,lowest,fcc,tailRm);
        boolean useFloor=confirmed&&cutoff!=null&&lowest!=null&&cutoff<lowest;
        Integer calculationCutoff=useFloor?lowest:cutoff;
        info.put("soh",jsonValue(soh)).put("compensationCutoffMv",jsonValue(calculationCutoff))
            .put("compensationFloorConfirmed",confirmed).put("noCompensation",BatteryDetails.noCompensation(calculationCutoff,table));
        if(use==BatteryInfoUse.MORE){
            JSONArray relationships=new JSONArray();
            for(int[] row:table)relationships.put(new JSONObject().put("cutoffMv",row[0]).put("fccOffset",row[1]).put("sohOffset",row[2]));
            info.put("coefficients",relationships).put("serial",jsonValue(optionalText(profile.serial)))
                .put("manufactureDate",jsonValue(optionalText(profile.date)))
                .put("batteryType",jsonValue(optionalText(profile.type)));
            return info.put("legacyCapacity",legacyCapacity(info,table));
        }
        Integer battSoh=integer(batteryLog.get("batt_soh"));
        if(battSoh!=null&&(battSoh<=0||battSoh>100))battSoh=null;
        Double rawSoh=battSoh!=null?Double.valueOf(battSoh):BatteryDetails.rawSoh(soh,calculationCutoff,table,useFloor);
        Integer rawFcc=battFcc!=null?null:BatteryDetails.rawFcc(fcc,rawSoh,calculationCutoff,table,design);
        Integer rawFccAbove=battFcc!=null?null:BatteryDetails.rawFccAbove(fcc,soh,calculationCutoff,table,design,battSoh);
        return info.put("battSoh",jsonValue(battSoh)).put("rawSoh",jsonValue(rawSoh))
            .put("rawFcc",jsonValue(rawFcc)).put("rawFccAbove",jsonValue(rawFccAbove));
    }
    // The legacy comparison reverses the system's compensation even when gauge readings exist.
    static JSONObject legacyCapacity(JSONObject info,List<int[]> table)throws JSONException {
        int cutoff=info.optInt("cutoffMv"),tier=info.optInt("compensationCutoffMv",cutoff);
        JSONObject result=new JSONObject();
        if(info.optBoolean("noCompensation")){
            if(BatteryHistorySnapshot.uncompensatedFccLimited(info,cutoff,true))result.put("fccAbove",info.get("fcc"));
            return result;
        }
        if(cutoff<=0||table.isEmpty())return result;
        Integer soh=info.isNull("soh")?null:info.getInt("soh");
        int fcc=info.optInt("fcc"),design=info.optInt("designCapacity");
        Double rawSoh=BatteryDetails.rawSoh(soh,tier,table,tier>cutoff);
        return result.put("rawSoh",jsonValue(rawSoh))
            .put("rawFcc",jsonValue(BatteryDetails.rawFcc(fcc,rawSoh,tier,table,design)))
            .put("rawFccAbove",jsonValue(BatteryDetails.rawFccAbove(fcc,soh,tier,table,design)));
    }
    static JSONObject readingJson(Core.Reading r,boolean doubleCellCurrent,boolean halfChargeCurrent)throws JSONException {
        JSONObject o=new JSONObject();
        o.put("elapsed",r.elapsed).put("wall",r.wall).put("rm",nullable(r.rm)).put("pct",nullable(r.pct));
        o.put("current",jsonValue(nullable(r.chargingCurrent()))).put("voltage",jsonValue(nullable(r.displayVoltage())));
        o.put("cellCount",r.cellCount).put("displayCurrent",nullable(r.displayCurrent(doubleCellCurrent,halfChargeCurrent)));
        o.put("voltageSource",r.voltageSource).put("currentSource",r.currentSource).put("rmSource",r.rmSource).put("pctSource",r.pctSource).put("onlineSource",r.onlineSource);
        o.put("vmax",nullable(r.vmax)).put("vmin",nullable(r.vmin)).put("power",nullable(r.power()));
        o.put("cell1",nullable(r.cell1)).put("cell2",nullable(r.cell2));
        o.put("onlineKnown",r.onlineKnown).put("online",r.onlineKnown?r.online:JSONObject.NULL).put("driverFull",r.full).put("enabled",r.enabled).put("fv",nullable(r.fv));
        o.put("temp",jsonValue(nullable(r.temp))).put("tempSource",r.tempSource).put("source",r.source).put("error",r.error);return o;
    }

    static void addInputLimits(JSONObject reading,int type,double inputMillivolts)throws JSONException {
        OplusVotes.Node currentVote=inputCurrentVote(type,inputMillivolts);
        if(currentVote==null)return;
        reading.put("targetInputCurrentSource",currentVote.name());
        Long target=OplusVotes.readEffectiveValue(currentVote);
        if(target!=null)reading.put("targetInputCurrent",target);
        if(currentVote==OplusVotes.Node.WIRED_ICL){
            Long batteryLimit=OplusVotes.readEffectiveValue(OplusVotes.Node.WIRED_FCC);
            if(batteryLimit!=null)reading.put("batteryCurrentLimit",batteryLimit);
        }
    }

    static String chargingProtocolName(int type){
        switch(type){
            case 0:return "未知";
            case 1:return "SDP";
            case 2:return "DCP";
            case 3:return "CDP";
            case 4:return "ACA";
            case 5:return "USB Type-C";
            case 6:return "USB PD";
            case 7:return "USB PD DRP";
            case 8:return "USB PD PPS";
            case 9:return "USB PD SDP";
            case 10:return "Apple BrickID";
            case 11:return "QC 2.0";
            case 12:return "QC 3.0";
            case 13:return "VOOC";
            case 14:return "SUPERVOOC";
            case 15:return "UFCS";
            default:return null;
        }
    }

    static OplusVotes.Node inputCurrentVote(int type,double inputMillivolts){
        if(type<1||type>15)return null;
        if(inputMillivolts>0&&inputMillivolts<=5400)return OplusVotes.Node.WIRED_ICL;
        switch(type){
            case 13:case 14:return OplusVotes.Node.VOOC_CURR;
            case 8:return OplusVotes.Node.PPS_CURR;
            case 15:return OplusVotes.Node.UFCS_CURR;
            default:return OplusVotes.Node.WIRED_ICL;
        }
    }

    boolean usesLowVoltageProfile(){
        switch(Build.MODEL==null?"":Build.MODEL.trim().toUpperCase(java.util.Locale.ROOT)){
            case "PLC110":case "PLF110": // OnePlus Ace 5 Ultra and Racing
            case "RMX5060":case "RMX5080":case "RMX5062":case "RMX6688": // Realme Neo7, Neo7 SE, Neo7 Turbo and GT7
            case "RMX5105":case "RMX5112":case "RMX5100": // Realme 15, 15T and 15 Pro
                return false;
        }
        return designCapacityMah!=null&&designCapacityMah>=6600;
    }


}
