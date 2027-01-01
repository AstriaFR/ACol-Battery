package cn.astriafr.acobattery.daemon;

import android.content.Context;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.hardware.display.DisplayManager;
import android.os.Looper;
import android.os.Build;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Display;
import org.json.*;
import cn.astriafr.acobattery.common.RecordingGate;
import cn.astriafr.acobattery.common.StartupFailure;
import cn.astriafr.acobattery.common.FallbackDiagnostics;
import cn.astriafr.acobattery.common.ErrorLogStore;
import cn.astriafr.acobattery.common.AllDataReset;
import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;
import static cn.astriafr.acobattery.daemon.BatteryService.*;
import static cn.astriafr.acobattery.daemon.MonitorAppearance.*;

public final class Main {
    static final String BATTERY_COMPENSATION_FLOOR="battery_compensation_floor";
    private static final int DEFAULT_CHARGE_SECONDS=SettingsStore.DEFAULT_CHARGE_SECONDS;
    static final double DEFAULT_GAME_SECONDS=SettingsStore.DEFAULT_GAME_SECONDS;
    JSONObject settings;
    final SettingsStore settingsStore=new SettingsStore(this);
    volatile boolean recordingEnabled,stopping;
    String recordingProblem="";
    String readingRecoveryProblem="";
    boolean recorderReady;
    boolean fastEnabled;long fastScreenOffAt=-1;
    GameMetrics gameMetrics=GameMetrics.DEFAULT;
    String stopReason="recording_stopped";
    long ownerNext=SystemClock.elapsedRealtime()+3600000;int ownerMissing;
    long settingsVersion=SystemClock.elapsedRealtime();
    final CellProfile cellProfile=new CellProfile(this);
    final MonitorSampler monitorSampler=new MonitorSampler(this);
    final GameModeController gameMode=new GameModeController(this);
    final UsageSettlement usageSettlement=new UsageSettlement(this);
    final DaemonServer server=new DaemonServer(this);
    static final int CAP_WAKE_ALARM=1;
    private static final int WAIT_POWER=2,WAIT_SUPPLIES_CHANGED=16,WAIT_MODULE_LOST=128,WAIT_ALARM_LOST=256;
    private static final int WAIT_CHANNEL_LOST=32|64|WAIT_MODULE_LOST|WAIT_ALARM_LOST|512;
    private static final int WAIT_POLL_FAILED=2048;
    private static final int WAIT_INPUT_ACTIVE=1024;
    private static final int WAIT_DISCHARGE=4096;
    static native int initWait(boolean allowHold);
    static native int waitCapabilities();
    static native String waitDiagnostics();
    static native int waitEvent(long due,long wakeDue,long quietAt,long dischargeDue,boolean watchPower,boolean skipPoll);
    static native int kernelHold(long timeoutMs,boolean probe);
    static native int kernelRelease();
    final SamplerWakeLock wakeLock;
    static native void interruptWait();
    static native boolean watchModule(String path);
    final Object mutex=new Object();
    final Context ctx;
    final File module, data;
    final String daemonHash;
    final SQLiteDatabase db;
    final RecordStore store;
    final BatteryService battery;
    boolean batteryCompensationFloor;
    final String boot;
    final RecordTrack normalTrack=new RecordTrack(false);
    final RecordTrack gameTrack=new RecordTrack(true);
    final TrackRecorder recorder=new TrackRecorder(this);
    Core.Reading latest, uiReading;
    final String statsEpoch=android.os.Process.myPid()+":"+SystemClock.elapsedRealtime();
    long statsVersion;
    long candidateAt=-1;
    Core.Reading candidate;
    volatile int capabilities;
    boolean stableOnline;
    // Physical supply state changes before the recorder's three-second debounce.
    private boolean externalPower;
    volatile boolean moduleWatch;
    boolean screenListenerReady;
    String screenError="";
    String screenEventApi="unavailable";
    DisplayManager displays;
    DisplayManager.DisplayListener displayListener;
    BroadcastReceiver screenReceiver;Handler screenHandler;
    String registeredScreenApi="unavailable";
    final ScreenState screenState;
    private final AppMetadataDelivery appMetadata;
    ScreenState createScreenState(){return new ScreenState(normalTrack.sampling,()->{
        PowerManager power=ctx.getSystemService(PowerManager.class);return power==null?null:power.isInteractive();
    },()->{
        DisplayManager manager=ctx.getSystemService(DisplayManager.class);Display display=manager==null?null:manager.getDisplay(Display.DEFAULT_DISPLAY);
        if(display==null)return null;int value=display.getState();if(value==Display.STATE_UNKNOWN)return null;
        return value==Display.STATE_ON||value==Display.STATE_VR;
    },error->{if(framework!=null)framework.observe(error);});}
    private boolean screenPollPending;
    private boolean connectedSignal;
    // Monotonic lower bound for the foreground charger's private kmsg cursor.
    volatile long chargerLogStart;
    private long chargerLogEnd;
    // Handler delays use uptime: never program a wake alarm, bypass the quiet cutoff or hold a wake lock.
    private final QuietPlugRetry quietPlug=new QuietPlugRetry(mutex,new QuietPlugRetry.Queue(){
        public boolean post(Runnable r,long ms){return screenHandler!=null&&screenHandler.postDelayed(r,ms);}
        public void remove(Runnable r){if(screenHandler!=null)screenHandler.removeCallbacks(r);}
    },SystemClock::elapsedRealtime,this::quietPlugEligible,this::wakeCollector);
    private PowerInputs.Result readQuietInput(){
        SYSTEM_POWER.invalidate();POWER_INPUTS.invalidate();return online(ctx);
    }
    private boolean quietPlugEligible(){return !stopping&&requestsPaused()&&chargingAcceleration.monitorsCharging();}

    private volatile long pauseRequestsAt=Long.MAX_VALUE;
    boolean requestsPaused(){return SystemClock.elapsedRealtime()>=pauseRequestsAt;}
    private long screenQuietAt(){
        boolean plugged=candidateAt>=0&&candidate!=null?candidate.online:externalPower;
        return screenState.quietAt(plugged||chargingAcceleration.connectedForControl());
    }
    private void syncScreenPoll(long quietAt){
        if(stopping||screenListenerReady||screenHandler==null)return;
        boolean needed=screenState.needsPoll(SystemClock.elapsedRealtime(),quietAt);
        if(needed==screenPollPending)return;
        if(needed)screenPollPending=screenHandler.postDelayed(screenPoll,ScreenState.POLL_MS);
        else{screenHandler.removeCallbacks(screenPoll);screenPollPending=false;}
    }
    final Runnable screenPoll=new Runnable(){public void run(){
        synchronized(mutex){
            screenPollPending=false;
            if(stopping||screenListenerReady)return;
            if(!screenState.needsPoll(SystemClock.elapsedRealtime(),screenQuietAt()))return;
            refreshScreen(false);
            syncScreenPoll(screenQuietAt());
        }
    }};
    volatile String usageError="";
    volatile String runtimeError="";
    final WaitRetry waitRetry=new WaitRetry();
    boolean powerReady;long powerRetryAt;
    final RetryGate powerRetry=new RetryGate();
    private long nextPowerFallback;
    String powerError="";
    long usageCheckedAt;
    volatile long usageErrorAt;
    FrameworkWatch framework;
    String[] header;
    RandomAccessFile lockFile;
    FileLock lock;
    final PerformanceCollector performance;
    final PowerIndicator powerIndicator;
    final RecordNotification recordNotification;
    long chargeNoticeSession=-1,chargeNoticeX=-1;
    private final GaugeUpdate gaugeUpdate;
    final AdvancedRestore advancedRestore;
    final ChargingThermal chargingAcceleration;
    final Pd20W pd20w;
    final DeferredStats deferred;
    long performanceSession=-1,performanceMetaSession=-1;
    String performanceMetaText="";
    private int performanceFpsSources;
    final Core.Cadence performanceCadence=new Core.Cadence(Math.round(DEFAULT_GAME_SECONDS*1000));

    private int savedFpsSources(long id)throws JSONException{
        if(performanceMetaSession==id)return performanceFpsSources;
        // Restore once per session. A legacy profile cannot establish the earlier source.
        try(Cursor c=db.rawQuery("SELECT meta FROM performance_profiles WHERE session=?",new String[]{""+id})){
            return c.moveToFirst()?new JSONObject(c.getString(0)).optInt("fpsSources",-1):0;
        }
    }

    public static void main(String[] args) {
        boolean recorder=args.length==2&&!args[0].startsWith("--")&&new File(args[1]).getAbsoluteFile().equals(Owner.BASE.getAbsoluteFile());
        String attempt=recorder?StartupFailure.attempt(Owner.BASE):"";
        try{run(args,attempt);}
        catch(Throwable failure){
            if(recorder&&!new File(Owner.BASE,AllDataReset.PENDING).exists())FallbackDiagnostics.record("后台异常退出",failure);
            if(recorder&&!new File(Owner.BASE,AllDataReset.PENDING).exists())try{StartupFailure.record(Owner.BASE,attempt,failure);}catch(Throwable reportError){failure.addSuppressed(reportError);}
            StartupFailure.print(failure,System.err);System.exit(1);
        }
    }
    static void run(String[] args,String attempt)throws Exception {
        if(android.os.Process.myUid()!=0) { System.err.println("root required");System.exit(1); }
        if(args.length>0 && args[0].equals("--client")) { DaemonServer.client(Arrays.copyOfRange(args,1,args.length));return; }
        if(args.length>0 && args[0].equals("--probe")) {
            Context ctx=Admin.context();
            System.load(args[1]+"/bin/libcurvewait.so");
            JSONObject report=new JSONObject();
            report.put("androidSdk",Build.VERSION.SDK_INT).put("androidVersion",Build.VERSION.RELEASE);
            SamplerWakeLock probeLock=new SamplerWakeLock(ctx,true);
            boolean allowed=startupHold(ctx);
            int flags=initWait(allowed);
            try{if(allowed)probeLock.acquire(Long.MAX_VALUE,false);}
            finally{probeLock.release();}
            probeLock.report(report,"nativeCapabilities",flags);
            report.put("nativeDiagnostics",waitDiagnostics()+probeLock.diagnostics());
            int cells=BatteryService.detectCellCount();
            Core.Reading probeReading=readHardware(ctx,null,cells);
            report.put("cellCount",cells);
            report.put("powerInputDiagnostics",powerInputDiagnostics);
            report.put("reading",readingJson(probeReading,true,false));
            DisplayManager manager=null;
            DisplayManager.DisplayListener listener=new DisplayManager.DisplayListener(){public void onDisplayAdded(int id){}public void onDisplayRemoved(int id){}public void onDisplayChanged(int id){}};
            try{
                manager=ctx.getSystemService(DisplayManager.class);
                if(manager==null)throw new IOException("显示服务不可用");
                report.put("screenEventApi",ScreenEvents.register(manager,listener,new Handler(Looper.getMainLooper())));
                report.put("screenListener",true);
            }catch(Throwable ignored){report.put("screenListener",false);}
            finally{if(manager!=null)try{manager.unregisterDisplayListener(listener);}catch(Throwable ignored){}}
            // Usage events are optional and checked by normal attribution after startup.
            report.put("fallbackDiagnostics",FallbackDiagnostics.snapshot());System.out.println(report);System.exit(0);
        }
        if(args.length!=2)throw new IllegalArgumentException("module and data directory required");
        File data=new File(args[1]);
        if(new File(data,AllDataReset.PENDING).exists())throw new IOException("清除全部数据未完成，请重新打开应用继续清除。");
        FallbackDiagnostics.setSink((title,report)->{try{new ErrorLogStore(new File(data,"error-logs")).append("runtime",title,report);}catch(Exception ignored){}});
        FrameworkWatch.awaitReady();
        Context ctx=Admin.context();
        System.err.println("BatteryCurves: opening database");
        Main app=new Main(ctx,new File(args[0]),data);
        System.load(args[0]+"/bin/libcurvewait.so");
        try{
            boolean allowed=startupHold(ctx);
            app.capabilities=initWait(allowed);
            if(allowed)app.wakeLock.acquire(Long.MAX_VALUE,false);
            startCollector(app,args[1],attempt);
        }catch(Exception|Error failure){
            app.wakeLock.release();
            throw failure;
        }
        Looper.loop();
    }

    private static boolean startupHold(Context ctx){
        try{
            PowerManager manager=ctx.getSystemService(PowerManager.class);
            if(manager!=null&&manager.isInteractive())return true;
        }catch(RuntimeException ignored){}
        PowerInputs.Result input=online(ctx);
        return input.known&&input.online;
    }

    // Ownership of the startup hold passes to collect() only after start succeeds.
    private static void startCollector(Main app,String directory,String attempt)throws Exception {
        app.framework=new FrameworkWatch(app::wakeCollector);app.framework.start();
        app.usageError=app.framework.usageError();
        if(!app.usageError.isEmpty()){app.usageErrorAt=System.currentTimeMillis();FallbackDiagnostics.record("应用使用统计服务",app.usageError);}
        app.moduleWatch=watchModule(directory);app.monitorScreen();

        System.err.println("AColBattery App 3.5 Android="+Build.VERSION.RELEASE+" SDK="+Build.VERSION.SDK_INT+" capabilities="+app.capabilities);
        Thread server=new Thread(app.server::serve,"curve-ipc");server.setDaemon(true);server.start();
        Thread collector=new Thread(()->{
            try {app.collect(attempt);System.exit("framework_restarted".equals(app.stopReason)?75:0);}
            catch(Throwable e){
                if(app.framework!=null)app.framework.close();
                app.powerIndicator.close();
                app.recordNotification.close();
                app.chargingAcceleration.close(null);
                app.pd20w.close();
                try{StartupFailure.record(Owner.BASE,attempt,e);}catch(Throwable reportError){e.addSuppressed(reportError);}
                StartupFailure.print(e,System.err);System.exit(1);
            }
        },"curve-sampler");collector.start();
    }

    private static String recorderBootId(){
        String path="/proc/sys/kernel/random/boot_id";
        String id=read(path);
        for(int delay=50;id.length()!=36&&delay<=100;delay*=2){
            SystemClock.sleep(delay);
            id=read(path);
        }
        if(id.length()!=36)FallbackDiagnostics.record("充电监护启动","记录进程无法读取有效的 boot_id");
        if(!"1".equals(System.getenv("ACO_CHARGING_WATCHDOG"))){
            String issue=System.getenv("ACO_CHARGING_WATCHDOG_ERROR");
            FallbackDiagnostics.record("原生充电监护启动",issue==null?"记录进程未收到原生监护就绪标志":issue);
        }
        return id;
    }

    Main(Context ctx,File module,File data) throws Exception {
        this.ctx=ctx;this.module=module;this.data=data;data.mkdirs();
        wakeLock=new SamplerWakeLock(ctx,false);
        if(new File(data,AllDataReset.PENDING).exists())throw new IOException("清除全部数据未完成，请重新打开应用继续清除。");
        screenState=createScreenState();
        recordingEnabled=!new File(data,"recording.disabled").exists();
        recordingProblem=read(new File(data,RecordingGate.PROBLEM).getPath());
        lockFile=new RandomAccessFile(new File(data,"daemon.lock"),"rw");
        lock=lockFile.getChannel().tryLock();
        if(lock==null){System.exit(73);throw new IOException("already running");}
        DataTransfer.checkPending(System.getenv(DataTransfer.RESTORE_TOKEN_ENV));
        // Snapshot the running image once. Replacing the JAR cannot update an existing JVM.
        daemonHash=data.equals(Owner.BASE)?cn.astriafr.acobattery.common.RuntimePayload.daemonHash(module):"";
        boot=recorderBootId();
        gaugeUpdate=new GaugeUpdate(data,boot);
        // OPLUS Android 17's default sync-mode resolver expects an app-bound array.
        // Supply both modes explicitly so a root app_process needs no app binding.
        store=new RecordStore(data);db=store.db;
        battery=new BatteryService(ctx,new GaugeFcc(boot,runtimeValue(GaugeFcc.KEY),state->
            db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES(?,?)",new Object[]{GaugeFcc.KEY,state})));
        pd20w=new Pd20W(this);
        chargingAcceleration=new ChargingThermal(this,gaugeUpdate);
        batteryCompensationFloor="1".equals(runtimeValue(BATTERY_COMPENSATION_FLOOR));
        advancedRestore=new AdvancedRestore(db,boot,gaugeUpdate,chargingAcceleration,pd20w,runtimeValue(AdvancedRestore.KEY),()->{if(!stopping)wakeCollector();});
        recordNotification=new RecordNotification(ctx,db,data,this::requestsPaused);
        settingsStore.load();
        gameMetrics=GameMetrics.load(runtimeValue("game_metrics"));
        store.upgrade();
        appMetadata=data.equals(Owner.BASE)?new AppMetadataDelivery(ctx,this::requestsPaused):null;
        deferred=new DeferredStats(ctx,store,new DeferredStats.Host(){
            public void observedPackage(String pkg){if(appMetadata!=null&&!stopping&&!requestsPaused())appMetadata.observe(pkg);}
            public boolean activeSession(long id){synchronized(mutex){return Main.this.activeSession(id);}}
            public Core.Reading settledReading(long id){synchronized(mutex){return Main.this.settledReading(id);}}
            public boolean interactive(){return normalTrack.sampling.interactive;}
            public boolean requestsPaused(){return Main.this.requestsPaused();}
            public long screenSince(){return screenStateAvailable()?screenState.changedAt:-1;}
            public double credit(long id){synchronized(mutex){return id==gameTrack.session?gameTrack.depletion.checkpoint():normalTrack.depletion.checkpoint();}}
            public void usageError(Throwable error){usageError=error==null?"":error.toString();usageErrorAt=error==null?0:System.currentTimeMillis();}
            public void observe(Throwable error){if(framework!=null)framework.observe(error);}
            public void statsChanged(){synchronized(mutex){statsVersion++;}}
            public void eventsReady(){if(!stopping&&!requestsPaused())wakeCollector();}
        });
        store.backfillHistory();
        fastEnabled=modeEnabledThisBoot("fast_discharge");configureSampling(false);
        cellProfile.load();
        advancedRestore.syncOrdinaryAcceleration(chargingAcceleration.enabled()?cellProfile.confirmedCount():0,"1".equals(runtimeValue(Pd20W.KEY)),true);
        String savedPowerDisplay=runtimeValue(POWER_DISPLAY_KEY);
        boolean powerDisplayOn=restorePowerDisplayEnabled(savedPowerDisplay,boot);
        if(powerDisplayOn&&!"1".equals(savedPowerDisplay))savePowerDisplayEnabled(true);
        powerIndicator=new PowerIndicator(ctx,powerDisplayOn,
            MonitorAppearance.load(runtimeValue("monitor_appearance"),"1".equals(runtimeValue("monitor_task_fps_callback")),runtimeValue(ORDER_KEY)),
            MonitorPosition.loadShift(runtimeValue(MonitorPosition.SHIFT_KEY)));
        performance=new PerformanceCollector((id,start,wall,row,meta)->{
            synchronized(mutex){
                if(stopping||!fastEnabled||gameTrack.session!=id||gameTrack.startElapsed!=start)return;
                int sources=savedFpsSources(id)|meta.getInt("fpsSources");
                String metaText=meta.put("fpsSources",sources).toString();
                db.beginTransaction();try{
                    if(performanceMetaSession!=id||!metaText.equals(performanceMetaText))db.execSQL("INSERT INTO performance_profiles(session,meta) VALUES(?,?) ON CONFLICT(session) DO UPDATE SET meta=excluded.meta",new Object[]{id,metaText});
                    db.execSQL("INSERT OR IGNORE INTO performance_samples(session,x,data,wall) VALUES(?,?,?,?)",new Object[]{id,row.getLong(0),row.toString(),wall});
                    db.setTransactionSuccessful();
                }finally{db.endTransaction();}
                performanceMetaSession=id;
                performanceMetaText=metaText;
                performanceFpsSources=sources;
            }
        },powerIndicator::updateFps);
        gameMode.syncFpsSource();
    }

    void syncGameSampling(){gameTrack.syncSamplingFrom(normalTrack,powerIntervalMs());}
    long preferredSession(){return gameTrack.session>0?gameTrack.session:normalTrack.session;}
    boolean activeSession(long id){return id>0&&(id==normalTrack.session||id==gameTrack.session);}
    Core.Reading settledReading(long id){return id==gameTrack.session?gameTrack.fastStatsPrevious:id==normalTrack.session?normalTrack.previous:null;}
    private static final String DISCHARGE_DELAY_KEY = "normal_discharge_start_v1";
    void restoreDischargeDelay(Core.Reading r) {
        normalTrack.scheduleFirstDischarge(-1);
        if(r.online)return;
        String value=runtimeValue(DISCHARGE_DELAY_KEY);
        String prefix=boot+":";
        if(boot.isEmpty()||!value.startsWith(prefix))return;
        try{
            long due=Long.parseLong(value.substring(prefix.length()));
            if(due>=0&&due<=RecordTrack.dischargeDeadline(r.elapsed))normalTrack.scheduleFirstDischarge(due);
        }catch(NumberFormatException ignored){}
    }
    void saveDischargeDelay(boolean plugged,long unplugAt){
        normalTrack.scheduleFirstDischarge(plugged?-1:RecordTrack.dischargeDeadline(unplugAt));
        if(plugged)db.execSQL("DELETE FROM runtime WHERE key=?",new Object[]{DISCHARGE_DELAY_KEY});
        else db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES(?,?)",
            new Object[]{DISCHARGE_DELAY_KEY,boot+":"+normalTrack.firstDischargeAt});
    }
    void recoverTracks(Core.Reading r)throws Exception {
        if(recordingEnabled){restoreDischargeDelay(r);recorder.recover(normalTrack,r);normalTrack.sampling.sampled(normalTrack.state,r.elapsed);}
        else normalTrack.state=r.online?1:0;
        if(fastEnabled){syncGameSampling();recorder.recover(gameTrack,r);gameTrack.sampling.sampled(0,r.elapsed);}
        else{
            db.execSQL("UPDATE sessions SET active=0,reason=? WHERE active=1 AND fast_seconds>0",new Object[]{"fast_stopped"});
            settingsVersion++;
        }
    }
    void stopGame(Core.Reading r,String reason)throws Exception {
        if(gameTrack.session>=0){
            syncGameSampling();
            if(r!=null&&r.onlineKnown)recorder.append(gameTrack,r);
            recorder.finish(gameTrack,reason);
        }else if(fastEnabled){
            db.execSQL("UPDATE sessions SET active=0,reason=? WHERE active=1 AND fast_seconds>0",new Object[]{reason});
            deferred.requestCapture();
        }
    }
    void recoverWhenReady(Core.Reading r)throws Exception {
        if(!r.onlineKnown){powerUnavailable(r.elapsed);return;}
        externalPower=r.online;
        String problem=RecordingGate.problem(r.rm,r.pct);
        if(!problem.isEmpty()){
            readingRecoveryProblem=problem;retryPower(r.elapsed);return;
        }
        powerReady=true;stableOnline=r.online;powerError="";readingRecoveryProblem="";powerRetryAt=0;powerRetry.reset();
        recoverTracks(r);
    }
    void collectGame(Core.Reading reading,boolean screenBoundary,long now)throws Exception {
        if(!fastEnabled||candidateAt>=0)return;
        if(gameTrack.session<0){
            Core.Reading first=reading!=null?reading:hardwareReading(header);requirePower(first);
            if(first.online!=stableOnline){candidate=first;candidateAt=now;return;}
            syncGameSampling();recorder.begin(gameTrack,first);gameTrack.sampling.sampled(0,first.elapsed);return;
        }
        boolean boundary=reading!=null&&gameTrack.previous!=null&&reading.online!=gameTrack.previous.online;
        long sampleTime=reading==null?now:Math.max(now,reading.elapsed);
        boolean powerDue=screenBoundary||boundary||gameMetrics.battery!=0&&sampleTime>=gameTrack.sampling.next;
        boolean statsDue=sampleTime>=gameTrack.fastStatsNext&&(!stableOnline||powerDue||gameMetrics.battery==0);
        if(!powerDue&&!statsDue){
            samplePerformance(now);return;
        }
        boolean chargeDue=recordingEnabled&&normalTrack.state==1&&normalTrack.session>=0&&normalTrack.sampleDue(screenBoundary,now);
        Core.Reading r=reading!=null?reading:readGamePower(powerDue,statsDue||gameTrack.recoveryBoundary||gameTrack.powerGap,
            screenBoundary||powerDue&&chargeDue);
        requirePower(r);
        if(r.online!=stableOnline){
            candidate=r.gamePartial?hardwareReading(header):r;
            requirePower(candidate);
            if(candidate.online==stableOnline){candidate=null;return;}
            candidateAt=now;return;
        }
        if(!r.gamePartial)latest=r;
        syncGameSampling();
        if(powerDue){
            recorder.append(gameTrack,r);
            if(screenBoundary){recorder.sampleFastStats(gameTrack,r,true);if(gameTrack.timelineReady)gameTrack.timeline.apply(new Core.Event(r.wall,normalTrack.sampling.interactive?15:16,null));}
            gameTrack.sampling.sampled(0,r.elapsed);
        }else recorder.sampleFastStats(gameTrack,r,false);
        samplePerformance(now);
    }

    void collectStable(Core.Reading reading,boolean screenBoundary,long now)throws Exception {
        boolean gameFirst=fastEnabled&&stableOnline&&recordingEnabled&&normalTrack.state==1&&normalTrack.session>=0;
        if(gameFirst){
            collectGame(reading,screenBoundary,now);
            if(candidateAt>=0)return;
        }
        if(recordingEnabled&&normalTrack.sampleDue(screenBoundary,now)&&normalTrack.retryAllowed(screenStateAvailable())){
            Core.Reading game=gameTrack.previous;
            if(reading==null&&gameFirst&&Core.canReuseGameCharge(game,normalTrack.previous,Math.max(now,SystemClock.elapsedRealtime())))reading=game;
            Core.Reading r=reading!=null?reading:hardwareReading(header);latest=r;reading=r;
            requirePower(r);
            if(r.online!=stableOnline){
                if(normalTrack.state==2)normalTrack.fullGate.interrupt();
                candidate=r;candidateAt=now;return;
            }
            if(normalTrack.awaitingFirstDischarge()){
                // Hold the old charging end time. The new record starts with a fresh, valid unplugged sample.
                if(r.elapsed>=normalTrack.firstDischargeAt&&r.valid()){
                    recorder.begin(normalTrack,r);
                    normalTrack.scheduleFirstDischarge(-1);
                }else normalTrack.retryFirstDischarge(now);
            }else if(normalTrack.state==2){
                if(normalTrack.fullGate.resumedCharging(r)){normalTrack.state=1;recorder.begin(normalTrack,r);}
            }else{
                recorder.append(normalTrack,r);
                if(screenBoundary&&normalTrack.state==0&&normalTrack.timelineReady){
                    // The display callback is authoritative even if UsageStats publishes the event later.
                    normalTrack.timeline.apply(new Core.Event(r.wall,normalTrack.sampling.interactive?15:16,null));
                }
                if(normalTrack.state==1&&normalTrack.fullGate.complete(r.elapsed)){recorder.finish(normalTrack,"full_tail_confirmed");normalTrack.state=2;}
            }
            normalTrack.sampling.sampled(normalTrack.state,now);
        }
        if(!gameFirst&&fastEnabled)collectGame(recordingEnabled&&!stableOnline?null:reading,screenBoundary,now);
    }

    String runtimeValue(String key){
        return RecordStore.runtimeValue(db,key);
    }
    static final String POWER_DISPLAY_KEY="power_indicator";
    // Legacy values were boot IDs. Carry over a currently active setting on upgrade,
    // but don't turn on a monitor that the old version already left off after reboot.
    static boolean restorePowerDisplayEnabled(String saved,String boot){
        return "1".equals(saved)||Core.sameBoot(saved,boot);
    }
    void savePowerDisplayEnabled(boolean enabled){
        db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES(?,?)",
            new Object[]{POWER_DISPLAY_KEY,enabled?"1":"0"});
    }
    private boolean modeEnabledThisBoot(String key){return Core.sameBoot(runtimeValue(key),boot);}
    void saveBootMode(String key,boolean enabled){
        db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES(?,?)",new Object[]{key,enabled?boot:"0"});
    }
    long powerIntervalMs(){return Math.round(settings.optDouble("fastSeconds",DEFAULT_GAME_SECONDS)*1000);}
    boolean gaugeIntervalOverride(){return settings.optBoolean("gaugeIntervalOverride",false);}
    void updateGaugeInterval(){
        if(gaugeIntervalOverride()&&(fastEnabled&&gameMetrics.battery(GameMetrics.CURRENT|GameMetrics.WATTS)
            ||powerIndicator.state.enabled&&powerIndicator.appearance().shows(POWER)))gaugeUpdate.apply(powerIntervalMs());
    }
    void configureSampling(boolean reschedule){
        long oldInterval=interval();
        normalTrack.sampling.screenOnMs=settings.optLong("screenOnMinutes",2)*60000;
        normalTrack.sampling.screenOffMs=settings.optLong("screenOffMinutes",30)*60000;
        normalTrack.sampling.chargeMs=Math.round(settings.optDouble("chargeSeconds",DEFAULT_CHARGE_SECONDS)*1000);
        normalTrack.sampling.fastMs=0;
        long gameInterval=powerIntervalMs();
        if(reschedule&&gameTrack.sampling.fastMs!=gameInterval)gameTrack.sampling.next=Math.max(SystemClock.elapsedRealtime(),(gameTrack.previous==null?0:gameTrack.previous.elapsed)+gameInterval);
        syncGameSampling();
        if(reschedule)gameTrack.sampling.expected=Math.max(gameTrack.sampling.expected,gameInterval);
        performanceCadence.configure(Math.round(settings.optDouble("performanceSeconds",DEFAULT_GAME_SECONDS)*1000),reschedule?SystemClock.elapsedRealtime():0);
        if(reschedule&&recordingEnabled){
            long now=SystemClock.elapsedRealtime(),nextInterval=interval();
            if(nextInterval!=oldInterval)normalTrack.sampling.next=Math.max(now,(normalTrack.previous==null?now:normalTrack.previous.elapsed)+nextInterval);
            // A longer interval is intentional, not missing samples. Preserve an
            // already elapsed old plan when shortening without splitting a record.
            normalTrack.sampling.expected=Math.max(normalTrack.sampling.expected,nextInterval);
        }
        if(reschedule&&fastEnabled&&gameTrack.session>=0)gameMode.saveIntervals(gameTrack.session);
    }
    void syncRecordNotification(){
        if(!stopping&&recordingEnabled&&normalTrack.session>=0&&normalTrack.previous!=null&&settings.optBoolean(RecordNotification.SETTING)){
            if(normalTrack.state==0&&!normalTrack.previous.online){
                recordNotification.sample(normalTrack,normalTrack.previous.elapsed-normalTrack.startElapsed,battery.usesLowVoltageProfile());
                return;
            }
            if(normalTrack.state==1&&normalTrack.previous.online&&chargeNoticeSession==normalTrack.session){
                recordNotification.sample(normalTrack,chargeNoticeX,false);
                return;
            }
        }
        recordNotification.clear();
    }
    static final class PowerUnavailable extends IOException {PowerUnavailable(){super("暂时无法确认充电连接状态，请稍后重试。");}}
    static void requirePower(Core.Reading r)throws PowerUnavailable {
        if(!r.onlineKnown)throw new PowerUnavailable();
    }
    void powerUnavailable(long now){
        readingRecoveryProblem="";
        powerError="充电连接状态暂不可用，采样已暂停，后台正在重试。";retryPower(now);normalTrack.powerGap=true;
        candidate=null;candidateAt=-1;normalTrack.fullGate.interrupt();normalTrack.recoveryBoundary=true;gameTrack.powerGap=true;gameTrack.recoveryBoundary=true;
    }
    private void retryInconsistentPower(long now){
        powerRetryAt=powerRetry.powerFailed(Math.max(now,SystemClock.elapsedRealtime()),normalTrack.sampling.interactive,1000);
    }
    private void retryPower(long now){
        powerRetryAt=powerRetry.powerFailed(Math.max(now,SystemClock.elapsedRealtime()),normalTrack.sampling.interactive,5000);
    }
    Core.Reading hardwareReading(String[] knownHeader){
        Core.Reading r=readHardware(ctx,knownHeader,cellProfile.count,updated->header=updated);
        cellProfile.applyDisplayMode(r);
        if(recordingEnabled)normalTrack.sampleHandshake(r,ChargingHandshake.SYSTEM);
        // A successful foreground read also belongs to this charging record,
        // even when it falls between two scheduled recorder samples.
        if(normalTrack.state==1)recorder.observeProtocol(normalTrack,r);
        return r;
    }
    private Core.Reading readGamePower(boolean curve,boolean accounting,boolean full){
        if(full||curve&&gameMetrics.battery==GameMetrics.BATTERY_ALL)return hardwareReading(header);
        Core.Reading reading=readGameHardware(ctx,cellProfile.count,(curve?gameMetrics.battery:0)|(accounting?GameMetrics.ACCOUNTING:0));
        cellProfile.applyDisplayMode(reading);
        return reading;
    }
    // Last resort when neither native wait can deliver the timer or eventfd.
    // A signal between calculating deadlines and entering wait must not be lost.
    static final class WaitRetry {
        private long generation;
        final RetryGate poll=new RetryGate(),both=new RetryGate();
        private long lastDue=Long.MIN_VALUE;
        synchronized long ticket(){return generation;}
        synchronized void signal(){generation++;notifyAll();}
        private void failed(RetryGate gate,long now){
            gate.failed(now,1000L<<gate.failures());
        }
        void result(long now,boolean skipped,int event){
            if(!skipped){
                if(event<0||(event&WAIT_POLL_FAILED)!=0)failed(poll,now);
                else poll.reset();
            }
            if(event<0)failed(both,now);
            else{both.reset();lastDue=Long.MIN_VALUE;}
        }
        long delay(long now,long due,boolean interactive){
            long retry=both.deadline(interactive);
            if(due==lastDue&&due<=now)return Math.max(0,retry-now);
            lastDue=due<=now?due:Long.MIN_VALUE;
            return Math.max(0,Math.min(retry,due)-now);
        }
        synchronized void pause(long ticket,long millis)throws InterruptedException{
            if(ticket==generation&&millis>0)wait(millis);
        }
    }
    // Settings can also be changed directly, outside the IPC dispatcher's synchronized block.
    void notifySettingsChanged(){
        synchronized(mutex){mutex.notifyAll();}
    }
    void wakeCollector(){
        waitRetry.signal();
        if((capabilities&16)!=0)interruptWait();
        else if(moduleWatch)try{Owner.write(new File(data,"screen.event"),Long.toString(SystemClock.elapsedRealtime()));}
        catch(IOException e){screenError="采样事件通知不可用，屏幕切换可能延迟";}
        else screenError="采样事件通知不可用，屏幕切换可能延迟";
    }
    void screenChanged(long now,boolean first,boolean changed){
        pauseRequestsAt=screenState.known?screenQuietAt():Long.MAX_VALUE;
        if(!requestsPaused()){connectedSignal=false;quietPlug.clear();}
        syncGameSampling();
        if(first||changed)performance.screenChanged();
        boolean monitorChanged=powerIndicator.screen(normalTrack.sampling.interactive);
        boolean interactive=screenStateAvailable()&&normalTrack.sampling.interactive;
        recordNotification.screen(interactive);
        if(appMetadata!=null)appMetadata.screen(interactive);
        boolean advancedChanged=advancedRestore.screen(interactive);
        if((first&&screenState.known)||changed)gameMode.screenChanged(normalTrack.sampling.interactive,now);
        if(changed&&normalTrack.sampling.interactive){
            if(powerRetryAt>0&&!powerRetry.hourly())powerRetryAt=now;
            normalTrack.retryOnScreenOn(now);
        }
        boolean captureChanged=deferred.captureSchedule.screen(interactive,now);
        if(changed||advancedChanged||!first&&(captureChanged||monitorChanged))wakeCollector();
    }
    void refreshScreen(boolean initial){
        long now=SystemClock.elapsedRealtime();boolean first=!screenState.known;
        boolean changed=screenState.refresh(now,initial);
        if(!screenStateAvailable())FallbackDiagnostics.record("屏幕状态暂不可用",screenState.error);
        screenChanged(now,first,changed);
    }
    boolean screenStateAvailable(){return screenState.available||screenReceiver!=null&&screenState.known;}
    // Called under mutex from a display event, a foreground stream opening or
    // the existing discharge sample. Never schedule a separate wake check.
    void recoverScreenOn(){
        long now=SystemClock.elapsedRealtime();
        if(!stopping&&screenState.recoverWake(now)){
            screenChanged(now,false,true);
            syncScreenPoll(screenQuietAt());
        }
    }
    void stopScreenFallback(){
        if(screenHandler!=null)screenHandler.removeCallbacks(screenPoll);
        screenPollPending=false;
    }
    void registerScreenReceiver(){
        if(screenReceiver==null){
            BroadcastReceiver receiver=new BroadcastReceiver(){public void onReceive(Context context,Intent intent){
                String action=intent.getAction();
                synchronized(mutex){
                    if(stopping)return;
                    if(Intent.ACTION_POWER_CONNECTED.equals(action)){
                        chargerLogStart=Math.max(chargerLogEnd,SystemClock.uptimeMillis()-1500);
                        battery.gaugeFcc.reconnect();
                        if(requestsPaused()&&!connectedSignal){connectedSignal=true;wakeCollector();}
                        return;
                    }
                    if(Intent.ACTION_POWER_DISCONNECTED.equals(action)){
                        chargerLogEnd=SystemClock.uptimeMillis();
                        chargerLogStart=0;
                        if(battery.gaugeFcc.unplug(SystemClock.elapsedRealtime(),unplugSoc()))wakeCollector();
                        connectedSignal=false;quietPlug.clear();return;
                    }
                    if(!Intent.ACTION_SCREEN_ON.equals(action)&&!Intent.ACTION_SCREEN_OFF.equals(action))return;
                    boolean on=Intent.ACTION_SCREEN_ON.equals(action);
                    if(screenState.known&&normalTrack.sampling.interactive==on&&screenState.available)return;
                    long now=SystemClock.elapsedRealtime();boolean first=!screenState.known;
                    boolean changed=screenState.accept(on,now,false,"broadcast");
                    screenChanged(now,first,changed);
                    syncScreenPoll(screenQuietAt());
                }
            }};
            try{
                IntentFilter filter=new IntentFilter();filter.addAction(Intent.ACTION_SCREEN_ON);filter.addAction(Intent.ACTION_SCREEN_OFF);
                filter.addAction(Intent.ACTION_POWER_CONNECTED);filter.addAction(Intent.ACTION_POWER_DISCONNECTED);
                ctx.registerReceiver(receiver,filter,null,screenHandler,Context.RECEIVER_EXPORTED);screenReceiver=receiver;
            }catch(Throwable e){if(framework!=null)framework.observe(e);}
        }
    }
    void screenFallback(){
        screenListenerReady=false;
        registerScreenReceiver();
        screenEventApi=screenReceiver!=null?"screen_broadcast":"state_poll";
        syncScreenPoll(screenQuietAt());
    }
    void monitorScreen() {
        screenHandler=new Handler(Looper.getMainLooper());refreshScreen(true);
        registerScreenReceiver();
        try {
            displays=ctx.getSystemService(DisplayManager.class);
            if(displays==null)throw new IOException("显示服务不可用");
            displayListener=new DisplayManager.DisplayListener() {
                public void onDisplayAdded(int id){}
                public void onDisplayRemoved(int id){}
                public void onDisplayChanged(int id) {
                    if(id!=Display.DEFAULT_DISPLAY)return;
                    synchronized(mutex) {
                        if(stopping)return;
                        // Registered receivers can miss SCREEN_ON. Keep the display
                        // callback independent even after the discharge cutoff.
                        if(requestsPaused()){
                            recoverScreenOn();
                            if(requestsPaused())return;
                        }else refreshScreen(false);
                        if(screenState.available){screenListenerReady=true;screenEventApi=registeredScreenApi;screenError=(capabilities&16)!=0||moduleWatch?"":"采样事件通知不可用，屏幕切换可能延迟";stopScreenFallback();}
                        else screenFallback();
                    }
                }
            };
            registeredScreenApi=ScreenEvents.register(displays,displayListener,screenHandler);
            if(screenState.available){screenEventApi=registeredScreenApi;screenListenerReady=true;screenError=(capabilities&16)!=0||moduleWatch?"":"采样事件通知不可用，屏幕切换可能延迟";}
            else screenFallback();
        }catch(Throwable e){
            if(framework!=null)framework.observe(e);screenFallback();
        }
    }
    // Only defer the suspend blocker in stable, screen-off discharge. Check
    // again after poll: settings, display or recording may have changed.
    private boolean canProbeOffline(){
        return !stopping&&!externalPower&&screenState.known&&screenStateAvailable()&&!normalTrack.sampling.interactive
            &&!normalTrack.sampling.screenSample&&!fastEnabled&&(!recordingEnabled||powerReady&&!stableOnline)
            &&candidateAt<0&&powerRetryAt==0&&pd20w.deadline(false)==Long.MAX_VALUE
            &&advancedRestore.idleOffline()&&chargingAcceleration.idleOffline();
    }
    private boolean duplicateOfflineEvent(long due){
        if(!canProbeOffline()||SystemClock.elapsedRealtime()>=due)return false;
        // No binder/dumpsys fallback without a hold. Unknown requires normal handling.
        return POWER_INPUTS.allOffline()&&chargingAcceleration.duplicateOfflineEvent()
            &&SystemClock.elapsedRealtime()<due;
    }
    private long powerDeadline(boolean includeIdle){
        if(!recordingEnabled&&!fastEnabled)return Long.MAX_VALUE;
        if(powerRetryAt>0){
            if(powerRetry.hourly())return powerRetry.deadline(includeIdle&&screenStateAvailable()&&normalTrack.sampling.interactive);
            return normalTrack.state==2&&!fastEnabled&&!includeIdle?Long.MAX_VALUE:powerRetryAt;
        }
        if(candidateAt>=0)return candidateAt+3000;
        long due=recordingEnabled&&(normalTrack.state!=2||includeIdle)&&normalTrack.retryAllowed(screenStateAvailable())?
            (includeIdle?normalTrack.sampleDeadline():normalTrack.wakeDeadline()):Long.MAX_VALUE;
        if(fastEnabled){
            if(gameTrack.session<0)return 0;
            if(gameMetrics.battery!=0)due=Math.min(due,gameTrack.sampling.next);
            if(!stableOnline||gameMetrics.battery==0)due=Math.min(due,gameTrack.fastStatsNext);
        }
        return due;
    }
    private long dischargeWakeDeadline(){
        if(!recordingEnabled||!powerReady||powerRetryAt>0)return Long.MAX_VALUE;
        // A pending unplug may settle while suspended. Keep the first sample,
        // not the earlier debounce timer, as the next wakeup.
        if(candidateAt>=0)return candidate!=null&&!candidate.online?RecordTrack.dischargeDeadline(candidateAt):Long.MAX_VALUE;
        return stableOnline?Long.MAX_VALUE:normalTrack.dischargeWakeDeadline();
    }
    // Keep the game and its timeout on the recording timer. Background
    // maintenance deadlines must never be folded into this exemption.
    long recordingDeadline(boolean includeIdle){
        return Math.min(powerDeadline(includeIdle),Math.min(performanceDeadline(),gameMode.autoDeadline()));
    }
    long quietRecordingDeadline(long recordingWake){
        return fastEnabled?recordingWake:dischargeWakeDeadline();
    }
    // Ordinary discharge only, after the game has ended or when it is disabled.
    private boolean sampleQuietDischarge(long now)throws Exception{
        Core.Reading sample=hardwareReading(header);
        latest=sample;
        requirePower(sample);
        if(sample.online)return true;
        if(candidateAt>=0)finishPowerTransition(false,sample,now);
        collectStable(sample,false,now);
        powerRetry.reset();
        return false;
    }
    private Core.Reading finishPowerTransition(boolean plugged,Core.Reading reading,long now)throws Exception{
        Core.Reading boundary=candidate;
        if(recordingEnabled){
            saveDischargeDelay(plugged,candidateAt);
            if(!Core.validPercentage(boundary.pct)){
                Core.Reading retry=reading!=null?reading:hardwareReading(header);
                if(retry.onlineKnown&&retry.online==plugged&&retry.valid())boundary=retry;
            }
            recorder.append(normalTrack,boundary);recorder.finish(normalTrack,plugged?"plugged":"unplugged");
        }
        stableOnline=plugged;normalTrack.state=plugged?1:0;
        if(recordingEnabled&&plugged)recorder.begin(normalTrack,boundary);
        candidate=null;candidateAt=-1;normalTrack.sampling.sampled(normalTrack.state,now);
        return boundary;
    }
    long performanceDeadline(){
        if(!fastEnabled||gameMetrics.performance==0||powerRetryAt>0||candidateAt>=0||gameTrack.session<0)return Long.MAX_VALUE;
        return performanceSession==gameTrack.session?performanceCadence.next:0;
    }
    private long powerFallbackDeadline(){
        boolean needed=advancedRestore.watchesPower()||(recordingEnabled||fastEnabled?powerRetryAt==0:chargingAcceleration.watchesPower());
        return (capabilities&2)==0&&needed?nextPowerFallback:Long.MAX_VALUE;
    }
    private boolean powerCheckDue(long now,boolean powerEvent){
        return powerEvent||normalTrack.sampling.screenSample||now>=powerDeadline(true)||now>=powerFallbackDeadline();
    }
    private PowerInputs.Result pollPower(long now){
        PowerInputs.Result input=online(ctx);
        if(input.known)externalPower=input.online;
        if((capabilities&2)==0)nextPowerFallback=now+60_000L;
        if(input.known&&advancedRestore.watchesPower())advancedRestore.observePower(input.online,now);
        return input;
    }
    private void prepareCollector(String attempt) throws Exception {
        synchronized(mutex) {
            gaugeUpdate.recoverPending();
            Core.Reading r=hardwareReading(header);latest=r;
            if(r.onlineKnown){externalPower=r.online;advancedRestore.observePower(r.online,r.elapsed);}
            String problem=RecordingGate.problem(r.rm,r.pct);
            if(!problem.isEmpty()&&!fastEnabled){
                boolean resumable=false;
                if(recordingEnabled)try(Cursor saved=db.rawQuery("SELECT 1 FROM sessions WHERE active=1 AND fast_seconds=0 AND boot<>'' LIMIT 1",null)){
                    resumable=saved.moveToFirst();
                }
                if(!resumable){RecordingGate.pause(data,problem);recordingProblem=problem;recordingEnabled=false;}
            }
            if(!recordingEnabled){
                normalTrack.state=r.online?1:0;
                db.execSQL("UPDATE sessions SET active=0,reason='recording_stopped' WHERE active=1 AND (fast_seconds=0 OR ?=0)",new Object[]{fastEnabled?1:0});
            }
            if(recordingEnabled||fastEnabled)recoverWhenReady(r);
            else{powerReady=r.onlineKnown;if(powerReady)stableOnline=r.online;}
            normalTrack.sampling.sampled(normalTrack.state,r.elapsed);
            StartupFailure.clear(Owner.BASE,attempt);
            recorderReady=true;
            syncRecordNotification();
        }
    }
    private void collectRecording(long now,boolean checkPower,boolean powerEvent,boolean suppliesChanged,
                                  PowerInputs.Result input)throws Exception{
        if(!recordingEnabled&&!fastEnabled){normalTrack.sampling.takeScreenSample();return;}
        if(now>=gameMode.autoDeadline()){gameMode.setFast(false,"fast_idle_timeout");return;}
        if(powerRetryAt>0&&powerRetry.hourly()&&!powerRetry.ready(now,screenStateAvailable()&&normalTrack.sampling.interactive))return;
        if(powerRetryAt>now&&!suppliesChanged){
            // Backoff must not hide an actual plug/unplug edge.
            if(!powerEvent||!powerReady)return;
            if(input==null)input=pollPower(now);
            if(!input.known||input.online==stableOnline)return;
        }
        if(!checkPower){
            if(now>=performanceDeadline())samplePerformance(now);
            return;
        }
        if(input==null)input=pollPower(now);
        if(!input.known){powerUnavailable(now);return;}
        if(powerRetryAt>0){normalTrack.sampling.next=now;gameTrack.sampling.next=now;}
        if(!powerReady){
            Core.Reading first=hardwareReading(header);latest=first;
            recoverWhenReady(first);return;
        }
        powerError="";powerRetryAt=0;
        boolean plugged=input.online;
        boolean screenSample=normalTrack.sampling.takeScreenSample();
        Core.Reading screenReading=screenSample?hardwareReading(header):null;
        if(screenReading!=null){latest=screenReading;if(!screenReading.onlineKnown){powerUnavailable(now);return;}if(screenReading.online!=plugged){candidateAt=-1;candidate=null;retryInconsistentPower(now);return;}}
        if(plugged!=stableOnline) {
            if(normalTrack.state==2)normalTrack.fullGate.interrupt();
            if(candidateAt<0){candidate=screenReading!=null?screenReading:hardwareReading(header);if(!candidate.onlineKnown){powerUnavailable(now);return;}if(candidate.online!=plugged){candidate=null;retryInconsistentPower(now);return;}candidateAt=now;}
            if(now-candidateAt>=3000) {
                Core.Reading boundary=finishPowerTransition(plugged,screenReading,now);
                collectGame(boundary,screenSample,now);
            }
        } else {
            candidateAt=-1;candidate=null;
            collectStable(screenReading,screenSample,now);
        }
        powerRetry.reset();
    }
    void collect(String attempt) throws Exception {
        try{prepareCollector(attempt);}finally{wakeLock.release();}
        for(;;) {
            long ticket=waitRetry.ticket();
            if(stopping)break;
            long due,wakeDue,quietAt,dischargeDue,quietDue;
            boolean collecting,probeOffline,interactive;
            synchronized(mutex) {
                interactive=screenStateAvailable()&&normalTrack.sampling.interactive;
                collecting=recordingEnabled||fastEnabled;
                quietAt=screenQuietAt();
                pauseRequestsAt=screenState.known?quietAt:Long.MAX_VALUE;
                if(!screenListenerReady)syncScreenPoll(quietAt);
                probeOffline=canProbeOffline();
                due=recordingDeadline(true);
                // Keep ordinary monitor and maintenance checks non-waking.
                wakeDue=recordingDeadline(false);
                dischargeDue=quietRecordingDeadline(wakeDue);
                long fccDue=battery.gaugeFcc.deadline();
                quietDue=Math.min(dischargeDue,fccDue);
                due=Math.min(due,fccDue);
                wakeDue=Math.min(wakeDue,fccDue);
                // Startup and power transitions can trigger a restore with the screen off.
                due=Math.min(due,advancedRestore.deadline());
                wakeDue=Math.min(wakeDue,advancedRestore.wakeDeadline());
                due=Math.min(due,chargingAcceleration.deadline());
                wakeDue=Math.min(wakeDue,chargingAcceleration.wakeDeadline());
                due=Math.min(due,pd20w.deadline(interactive));
                wakeDue=Math.min(wakeDue,pd20w.deadline(false));
                due=Math.min(Math.min(due,ownerNext),powerFallbackDeadline());
                MonitorAppearance appearance=powerIndicator.appearance();
                boolean monitorPerformance=performanceDeadline()==Long.MAX_VALUE&&appearance.shows(PERFORMANCE);
                due=Math.min(due,powerIndicator.state.deadline(powerIndicator.canSample(),monitorPerformance,appearance.shows(BATTERY)));
                if(collecting)due=Math.min(due,deferred.captureSchedule.deadline);
                if(!moduleWatch&&(capabilities&16)==0)due=Math.min(due,SystemClock.elapsedRealtime()+60000);
                long now=SystemClock.elapsedRealtime();
                due=ScreenState.allowedDeadline(due,now,pauseRequestsAt,quietDue);
                wakeDue=ScreenState.allowedDeadline(wakeDue,now,pauseRequestsAt,quietDue);
            }
            boolean watchPower=collecting||chargingAcceleration.watchesPower()||advancedRestore.watchesPower()||pd20w.deadline(interactive)!=Long.MAX_VALUE;
            boolean dispatch=false;
            try {
                long started=SystemClock.elapsedRealtime();
                int event=-1;
                boolean attempted=waitRetry.both.ready(started,interactive);
                if(attempted){
                    boolean skipPoll=!waitRetry.poll.ready(started,interactive);
                    event=waitEvent(due,wakeDue,quietAt,quietDue,watchPower,skipPoll);
                    if(event>=0&&(!probeOffline||(event&~WAIT_POLL_FAILED)!=WAIT_POWER)){
                        // Only an expired recording timer may bypass the screen-off cutoff.
                        wakeLock.acquire((event&WAIT_DISCHARGE)!=0?Long.MAX_VALUE:quietAt,interactive);
                    }
                    waitRetry.result(SystemClock.elapsedRealtime(),skipPoll,event);
                    if(event>=0)event&=~WAIT_POLL_FAILED;
                }
                boolean failed=event<0;
                if(failed){
                    wakeLock.release();
                    runtimeError="定时唤醒失败";
                    long failedAt=SystemClock.elapsedRealtime();
                    long delay=waitRetry.delay(failedAt,Math.min(due,wakeDue),interactive);
                    long resume=ScreenState.allowedDeadline(failedAt+delay,failedAt,pauseRequestsAt,quietDue);
                    waitRetry.pause(ticket,Math.max(0,resume-failedAt));
                    if(stopping)break;
                    // A scheduled task or signal can be served during the cooldown
                    // without retrying either failed native wait.
                    event=attempted&&watchPower?WAIT_POWER:0;
                }else{
                    runtimeError="";
                }
                if((event&WAIT_CHANNEL_LOST)!=0){capabilities=waitCapabilities();if((event&WAIT_MODULE_LOST)!=0)moduleWatch=false;}
                boolean suppliesChanged=(event&WAIT_SUPPLIES_CHANGED)!=0;
                if(suppliesChanged)POWER_INPUTS.invalidate();
                boolean powerEvent=(event&WAIT_POWER)!=0;
                if(powerEvent)SYSTEM_POWER.invalidate();
                synchronized(mutex) {
                    long dispatchedAt=SystemClock.elapsedRealtime();
                    if(dispatchedAt>=battery.gaugeFcc.deadline()){
                        SYSTEM_POWER.invalidate();
                        battery.gaugeFcc.settle(dispatchedAt,online(ctx),BatteryService::settledFcc);
                    }
                    boolean connected=connectedSignal;
                    connectedSignal=false;
                    PowerInputs.Result input=null;
                    if(!quietPlugEligible())quietPlug.clear();
                    if(requestsPaused()){
                        boolean sampleDue=dispatchedAt>=dischargeWakeDeadline();
                        if(sampleDue||fastEnabled&&dispatchedAt>=gameTrack.fastStatsNext)recoverScreenOn();
                        if(requestsPaused()){
                            input=quietPlug.check(dispatchedAt,connected,(event&WAIT_INPUT_ACTIVE)!=0,
                                chargingAcceleration.monitorsCharging(),screenReceiver!=null,this::readQuietInput);
                            if(input==null||!input.known||!input.online){
                                if(fastEnabled){
                                    // Run just the recording pipeline, leaving other requests paused.
                                    if(dispatchedAt>=dischargeDue)
                                        collectRecording(dispatchedAt,powerCheckDue(dispatchedAt,powerEvent),powerEvent,suppliesChanged,input);
                                    continue;
                                }
                                if(!sampleDue||!sampleQuietDischarge(dispatchedAt))continue;
                                input=new PowerInputs.Result(true,false);
                            }
                            quietPlug.clear();
                            externalPower=true;
                            pauseRequestsAt=Long.MAX_VALUE;
                            powerEvent=true;
                            if(advancedRestore.watchesPower())advancedRestore.observePower(true,dispatchedAt);
                        }
                    }
                    if(!failed&&probeOffline&&event==WAIT_POWER&&input==null){
                        if(duplicateOfflineEvent(due))continue;
                        wakeLock.acquire(quietAt,interactive);
                    }
                    dispatch=true;
                    if(!framework.healthy()){
                        System.err.println("Framework services disconnected; restarting recorder.");
                        stopReason="framework_restarted";stopping=true;screenListenerReady=false;break;
                    }
                    if(dispatchedAt>=ownerNext)checkOwner();
                    if(stopping)break;
                    long now=SystemClock.elapsedRealtime();
                    boolean checkPower=powerCheckDue(now,powerEvent);
                    boolean recordPower=recordingEnabled||fastEnabled;
                    boolean fallbackDue=now>=powerFallbackDeadline();
                    boolean restorePower=advancedRestore.watchesPower()&&(powerEvent||advancedRestore.needsPowerState(now)||fallbackDue);
                    boolean checkSupply=!recordPower&&(powerEvent||fallbackDue);
                    if(input==null&&(restorePower||checkSupply))
                        input=pollPower(now);
                    if(!failed&&now>=quietAt){
                        boolean screenOn=screenStateAvailable()&&normalTrack.sampling.interactive;
                        if(screenOn||input!=null&&input.known&&input.online)wakeLock.acquire(Long.MAX_VALUE,screenOn);
                    }
                    advancedRestore.checkIfDue(now,this::requestsPaused);
                    boolean screenOffWithEvents=(capabilities&2)!=0&&screenState.known&&screenStateAvailable()
                        &&!normalTrack.sampling.interactive;
                    chargingAcceleration.checkIfDue(powerEvent,suppliesChanged||(event&WAIT_ALARM_LOST)!=0,screenOffWithEvents);
                    boolean canRetryWired=screenStateAvailable()&&normalTrack.sampling.interactive;
                    if(now>=pd20w.deadline(canRetryWired))pd20w.retry(now,canRetryWired);
                    collectRecording(now,checkPower,powerEvent,suppliesChanged,input);
                    recorder.flushChargeEvents();
                }
            } catch(PowerUnavailable unavailable){
                synchronized(mutex){powerUnavailable(SystemClock.elapsedRealtime());}
            } finally {
                try{
                    if(dispatch)synchronized(mutex){
                        if(!requestsPaused()){
                            syncRecordNotification();
                            deferred.captureAsync(false,0);
                            monitorSampler.update(SystemClock.elapsedRealtime());
                        }
                    }
                }finally{wakeLock.release();}
            }
        }
        synchronized(mutex){quietPlug.clear();}
        stopScreenFallback();
        if(screenReceiver!=null){try{ctx.unregisterReceiver(screenReceiver);}catch(Throwable ignored){}screenReceiver=null;}
        if(displays!=null&&displayListener!=null)try{displays.unregisterDisplayListener(displayListener);}catch(RuntimeException ignored){}
        framework.close();performance.close();powerIndicator.close();recordNotification.close();usageSettlement.shutdown();
        if(appMetadata!=null)appMetadata.close();
        // Uninstall is a final stop, not a resumable update. Release the manual
        // parameters while their restore journal and database are still open.
        if("app_uninstalled".equals(stopReason)){
            try{advancedRestore.setEnabled(false);}
            catch(Exception failure){FallbackDiagnostics.record("Uninstall: disable automatic restore",failure);}
            try{
                String failed=advancedRestore.reset();
                if(!failed.isEmpty())FallbackDiagnostics.record("Uninstall: restore parameters",failed);
            }catch(Exception failure){FallbackDiagnostics.record("Uninstall: restore parameters",failure);}
        }
        advancedRestore.close();
        chargingAcceleration.close(stopReason);
        boolean resume=Core.resumableStop(stopReason);
        pd20w.close(resume&&chargingAcceleration.enabled()&&!"1".equals(runtimeValue(Pd20W.KEY)));
        synchronized(mutex) {
            // Updating code or reconnecting framework proxies suspends ownership,
            // not the charge/discharge session. Completed samples are already durable.
            if(!resume){
                stopGame(null,stopReason);recorder.finish(normalTrack,stopReason);
                deferred.capture(true,0);
            }
            db.close();lock.release();lockFile.close();
        }
    }
    JSONObject setRecording(boolean enabled)throws Exception {
        if(stopping)throw new IOException("后台正在结束，请稍后重试。");
        recordingProblem=read(new File(data,RecordingGate.PROBLEM).getPath());
        if(enabled==recordingEnabled)return recordingResult();
        return setRecording(enabled,hardwareReading(header));
    }
    JSONObject recordingResult()throws Exception{return new JSONObject().put("ok",true).put("recordingEnabled",recordingEnabled).put("fastEnabled",fastEnabled).put("recordingProblem",recordingProblem).put("settings",settings);}
    JSONObject setRecording(boolean enabled,Core.Reading r)throws Exception {
        if(stopping)throw new IOException("后台正在结束，请稍后重试。");latest=r;
        File flag=new File(data,"recording.disabled");
        if(!enabled){
            if(!flag.exists()&&!flag.createNewFile())throw new IOException("停止状态保存失败。");
            // Seal the old interval before pausing. A transition at the button
            // boundary is split instead of attributing it to the old session.
            if(r.valid()&&r.onlineKnown){
                if(normalTrack.session>=0&&r.online!=stableOnline){recorder.append(normalTrack,candidate!=null?candidate:r);recorder.finish(normalTrack,r.online?"plugged":"unplugged");}
                else recorder.append(normalTrack,r);
            }
            stopGame(r,"recording_stopped");recorder.finish(normalTrack,"recording_stopped");
            db.execSQL("UPDATE sessions SET active=0,reason='recording_stopped' WHERE active=1 AND fast_seconds=0");
            recordingEnabled=false;if(fastEnabled)gameMode.rememberFast(false);
            readingRecoveryProblem="";powerRetryAt=0;powerRetry.reset();powerReady=r.onlineKnown;stableOnline=r.online;
        }else{
            requirePower(r);
            recordingProblem=RecordingGate.problem(r.rm,r.pct);
            RecordingGate.enable(data,r.rm,r.pct);
            recordingEnabled=true;
            if(!powerReady)recoverWhenReady(r);
            else{
                powerError="";powerRetryAt=0;powerRetry.reset();normalTrack.state=r.online?1:0;stableOnline=r.online;
                restoreDischargeDelay(r);
                if(!normalTrack.awaitingFirstDischarge()||r.elapsed>=normalTrack.firstDischargeAt){
                    recorder.begin(normalTrack,r);normalTrack.scheduleFirstDischarge(-1);
                }
                normalTrack.sampling.sampled(normalTrack.state,r.elapsed);
            }
        }
        if(r.onlineKnown)externalPower=r.online;
        candidate=null;candidateAt=-1;normalTrack.sampling.takeScreenSample();settingsVersion++;syncRecordNotification();wakeCollector();
        return recordingResult();
    }
    void requestStop(String reason)throws Exception {
        synchronized(mutex){
            if(stopping)return;
            Core.Reading stopReading=normalTrack.session>=0||gameTrack.session>=0?hardwareReading(header):null;
            if(stopReading!=null)latest=stopReading;
            if(normalTrack.session>=0){
                Core.Reading r=stopReading;recorder.append(normalTrack,r);
                if(Core.resumableStop(reason)){
                    if(r.onlineKnown&&normalTrack.fastStatsPrevious!=null)recorder.sampleFastStats(normalTrack,r,true);
                }else recorder.finish(normalTrack,reason);
            }
            if(gameTrack.session>=0){
                syncGameSampling();
                Core.Reading r=latest;if(r!=null&&r.onlineKnown)recorder.append(gameTrack,r);
                if(Core.resumableStop(reason)){if(r!=null&&r.onlineKnown)recorder.sampleFastStats(gameTrack,r,true);}
                else recorder.finish(gameTrack,reason);
            }
            if(!Core.resumableStop(reason))deferred.capture(true,0);
            stopReason=reason;stopping=true;wakeCollector();
        }
    }
    void checkOwner(){
        int installed=Owner.check(ctx);
        if(installed==1)try{chargingAcceleration.checkDataIdentity(SystemClock.elapsedRealtime());}
        catch(IOException failure){FallbackDiagnostics.record("应用数据归属检查",failure);}
        if(installed!=0){ownerMissing=0;ownerNext=SystemClock.elapsedRealtime()+3600000;return;}
        ownerNext=SystemClock.elapsedRealtime()+60000;
        if(++ownerMissing<2)return;
        try{Owner.markCleanup();requestStop("app_uninstalled");}
        catch(Exception e){System.err.println("Deferred uninstall cleanup: "+e.getClass().getSimpleName());ownerMissing=0;ownerNext=SystemClock.elapsedRealtime()+3600000;}
    }
    long interval(){return normalTrack.interval();}

    void samplePerformance(long now){
        if(!fastEnabled||gameMetrics.performance==0||gameTrack.session<0||stopping)return;
        if(performanceSession!=gameTrack.session){performanceSession=gameTrack.session;performanceCadence.reset();}
        if(!performanceCadence.due(now))return;
        performanceCadence.sampled(now);
        MonitorAppearance appearance=powerIndicator.appearance();
        boolean interactive=normalTrack.sampling.interactive;
        boolean monitorReady=interactive&&powerIndicator.state.enabled&&powerIndicator.canSample();
        performance.setTaskFpsActive(interactive&&(gameMetrics.recordsFps()||monitorReady&&appearance.shows(FPS)));
        PerformanceCollector.MonitorSample shared=monitorReady&&appearance.shows(PERFORMANCE)
            ?monitorSampler.samplePerformance(now,appearance,gameMetrics.performance):null;
        performance.sample(gameTrack.session,gameTrack.startElapsed,interactive,performanceCadence.interval,shared,gameMetrics);
    }
}
