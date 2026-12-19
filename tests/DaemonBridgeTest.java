package cn.astriafr.acobattery.daemon;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.EnumMap;
import org.json.JSONObject;
import static cn.astriafr.acobattery.daemon.OplusVotes.ForceState;
import static cn.astriafr.acobattery.daemon.OplusVotes.Node;

/** Host-runnable daemon tests using JSON: bridge command routing/security and parallel recording context isolation. */
public final class DaemonBridgeTest {
    static void check(boolean value){if(!value)throw new AssertionError();}
    static void rejected(String command){
        try{AppBridge.parse(command);throw new AssertionError("Unsafe command accepted: "+command);}
        catch(IllegalArgumentException expected){}
    }
    static void set(Main main,String name,Object value)throws Exception{
        Field field=Main.class.getDeclaredField(name);field.setAccessible(true);field.set(main,value);
    }

    static void accelerationAccess()throws Exception{
        PowerInputs.Result offline=new PowerInputs.Result(false,false);
        java.util.Map<String,String> log=new java.util.HashMap<>();
        check(ChargingThermal.startIssue(offline,log).isEmpty());
        check(!ChargingThermal.startIssue(new PowerInputs.Result(true,false),log).isEmpty());
        check(!ChargingThermal.startIssue(PowerInputs.Result.unknown("test"),log).isEmpty());
        log.put("wired_online","1");
        check(!ChargingThermal.startIssue(offline,log).isEmpty());
        log.put("wired_online","0");log.put("prop_status","1");
        check(!ChargingThermal.startIssue(offline,log).isEmpty());
        for(int target=360;target<=480;target++)
            check(ChargingThermal.validTarget(target)==(target>=400&&target<=470&&target%10==0));
        for(int target=370;target<400;target+=10)check(ChargingThermal.restoreTarget(target)==400);
        check(ChargingThermal.restoreTarget(405)==400);
        check(ChargingThermal.restoreTarget(470)==470);
        check(ChargingThermal.restoreTarget(null)==430);
        check(ChargingThermal.restoreTarget(480)==430);
        check(!ChargingThermal.targetLocked(false,true,true));
        check(!ChargingThermal.targetLocked(true,false,false));
        check(ChargingThermal.targetLocked(true,true,false));
        check(ChargingThermal.targetLocked(true,false,true));
        ChargingThermal.checkTargetChange(ChargingThermal.targetLocked(true,false,false),430,440);
        ChargingThermal.checkTargetChange(true,430,430);
        try{
            ChargingThermal.checkTargetChange(true,430,440);
            throw new AssertionError("Changed target while acceleration was in control");
        }catch(IOException expected){check(expected.getMessage().contains("目标温度"));}
    }

    static void accelerationConfiguration()throws Exception{
        boolean[] saved={false},enabled={false},owned={false};
        int[] wakeCount={0};
        Runnable wake=()->wakeCount[0]++;
        try{
            ChargingThermal.applyConfiguration(true,()->{throw new IOException("journal");},
                ()->{saved[0]=true;enabled[0]=true;},()->{throw new AssertionError("started without journal");},
                ()->{throw new AssertionError("unexpected cleanup");},wake);
            throw new AssertionError("Accepted enable without a journal");
        }catch(IOException expected){check(expected.getCause() instanceof IOException);}
        check(!saved[0]&&!enabled[0]&&!owned[0]&&wakeCount[0]==0);

        ChargingThermal.applyConfiguration(true,()->check(!saved[0]&&!enabled[0]),
            ()->{saved[0]=true;enabled[0]=true;},
            ()->{check(saved[0]&&enabled[0]);owned[0]=true;},
            ()->{throw new AssertionError("unexpected cleanup");},wake);
        check(saved[0]&&enabled[0]&&owned[0]&&wakeCount[0]==1);
        ChargingThermal.applyConfiguration(false,()->{throw new AssertionError("disable preflight");},
            ()->{saved[0]=false;enabled[0]=false;},
            ()->{throw new AssertionError("unexpected enable");},
            ()->{check(!saved[0]&&!enabled[0]);throw new IOException("cleanup");},wake);
        check(!saved[0]&&!enabled[0]&&owned[0]&&wakeCount[0]==2);
        ChargingThermal.applyConfiguration(false,()->{throw new AssertionError("disable preflight");},
            ()->check(!saved[0]&&!enabled[0]),()->{throw new AssertionError("unexpected enable");},
            ()->owned[0]=false,wake);
        check(!saved[0]&&!enabled[0]&&!owned[0]&&wakeCount[0]==3);
    }

    static void bridgeRouting()throws Exception{
        JSONObject startup=new JSONObject().put("ok",true).put("frameworkHealthy",true);
        check(Admin.ready(startup));
        check(!Admin.ready(startup.put("recorderReady",false)));
        check(Admin.ready(startup.put("recorderReady",true)));
        Admin.requireShutdownReply(new JSONObject().put("ok",true));
        try{
            Admin.requireShutdownReply(new JSONObject().put("ok",false).put("error","stop failed"));
            throw new AssertionError("Rejected shutdown accepted");
        }catch(IOException expected){check("stop failed".equals(expected.getMessage()));}

        String client=AppBridge.ROOT+"bin/curve-client ";
        check(Arrays.equals(AppBridge.parse(client+"app_labels android cn.example.a cn.example.b"),
            new String[]{"api","app_labels","android","cn.example.a","cn.example.b"}));
        rejected(client+"app_labels");
        rejected(client+"app_labels cn.example.a ../b");
        rejected(client+"app_labels "+String.join(" ",java.util.Collections.nCopies(17,"a")));
        for(String pkg:new String[]{"android","com.example.app_2","com.Example.app"})
            check(Arrays.equals(AppBridge.parse(client+"app_icon "+pkg),new String[]{"api","app_icon",pkg}));
        for(String arg:new String[]{""," __other__"," com.app 10"," ../app"," app;id"," com..app"," app\nid"," "+new String(new char[256]).replace('\0','a')})
            rejected(client+"app_icon"+arg);
        check(Arrays.equals(AppBridge.parse(client+"set_charge_thermal temperature 0"),
            new String[]{"api","set_charge_thermal","temperature","0"}));
        rejected(client+"set_charge_thermal temperature 2");
        check(Arrays.equals(AppBridge.parse(client+"default_settings"),new String[]{"api","default_settings"}));
        check(AppBridge.parse(client+"reset_settings")[1].equals("reset_settings"));
        rejected(client+"reset_settings 1");
        check(AppBridge.parse(client+"set_settings 5 30 560 1 300 450 50 60 2 120 0.7 1 2 0.5 10001 0").length==18);
        check(AppBridge.parse(client+"set_settings 5 30 560 1 300 450 50 60 2 120 0.7 1 2 0.5 10001 0 0").length==19);
        rejected(client+"set_settings 5 30 560 1 300 450 50 60 2 120 0.75 1 2 0.5 10001 0");
        rejected(client+"set_settings 5 30 560 1 300 450 50 60 2 120 10 1 2 0.55 10001 0");
        check(AppBridge.parse(client+"set_setting 13 0.7 0")[3].equals("0.7"));
        rejected(client+"set_setting 2 0.7 0");
        rejected(client+"set_setting 13 0.75 0");
        rejected(client+"set_recording 0.5");
        for(String value:new String[]{"0","1"})
            check(AppBridge.parse(client+"set_half_charge_current "+value)[2].equals(value));
        for(String invalid:new String[]{""," 2"," 0.5"," 0 1"})
            rejected(client+"set_half_charge_current"+invalid);
        for(String count:new String[]{"1","2"})
            check(Arrays.equals(AppBridge.parse(client+"set_cell_count "+count),new String[]{"api","set_cell_count",count}));
        for(String invalid:new String[]{""," 0"," 3"," 1.0"," 1 2"})
            rejected(client+"set_cell_count"+invalid);
        check(Arrays.equals(AppBridge.parse(client+"set_game_metrics 73 1 1"),new String[]{"api","set_game_metrics","73","1","1"}));
        check(AppBridge.parse(client+"set_oplus_vote GAUGE_TERM_VOLTAGE 3000")[2].equals("GAUGE_TERM_VOLTAGE"));
        check(AppBridge.parse(client+"set_oplus_vote GAUGE_SHUTDOWN_VOLTAGE stock")[3].equals("stock"));
        rejected(client+"set_oplus_vote TARGET_TERM_VOLTAGE 3000");
        check(Arrays.equals(AppBridge.parse(client+"set_charge_thermal 1"),new String[]{"api","set_charge_thermal","1"}));
        check(Arrays.equals(AppBridge.parse(client+"set_charge_thermal 0"),new String[]{"api","set_charge_thermal","0"}));
        check(AppBridge.parse(client+"set_charge_thermal 1 420 8500").length==5);
        check(AppBridge.parse(client+"oplus_votes").length==2);
        check(AppBridge.parse(client+"oplus_votes 1")[2].equals("1"));
        rejected(client+"oplus_votes 2");
        check(AppBridge.parse(client+"set_charge_thermal 1 430 8000 5000 4570 4500").length==8);
        check(AppBridge.parse(client+"set_charge_thermal 1 430 8000 5000 keep 4400")[6].equals("keep"));
        rejected(client+"set_charge_thermal 1 430 8000 5000 keep");
        rejected(client+"set_charge_thermal 1 430 8000 5000 4500 keep");
        rejected(client+"set_charge_thermal");
        rejected(client+"set_charge_thermal 2");
        rejected(client+"set_charge_thermal 1 8500");
        check(Arrays.equals(AppBridge.parse(client+"pd20w"),new String[]{"api","pd20w"}));
        check(Arrays.equals(AppBridge.parse(client+"set_pd20w 1"),new String[]{"api","set_pd20w","1"}));
        for(String invalid:new String[]{"pd20w 1","set_pd20w","set_pd20w 2","set_pd20w 1 2200"})rejected(client+invalid);
        for(String unsafe:new String[]{
            "/system/bin/sh "+AppBridge.ROOT+"cutoff.sh status",
            client+"default_settings; id",
            client+"set_game_metrics 73 1;id",
            client+"unknown_action",
            "/system/bin/id"
        })rejected(unsafe);
    }

    static void parallelRecording()throws Exception{
        Class<?> type=Class.forName("sun.misc.Unsafe");Field field=type.getDeclaredField("theUnsafe");field.setAccessible(true);
        Main main=(Main)type.getMethod("allocateInstance",Class.class).invoke(field.get(null),Main.class);
        set(main,"normalTrack",new RecordTrack(false));set(main,"gameTrack",new RecordTrack(true));set(main,"recorder",new TrackRecorder(main));
        main.gameMetrics=GameMetrics.DEFAULT;
        main.settings=new JSONObject().put("fastSeconds",3);
        RecordTrack normal=main.normalTrack,game=main.gameTrack;
        normal.sampling.next=120000;normal.sampling.expected=120000;
        normal.session=10;normal.state=0;normal.startElapsed=100;normal.startWall=1000;
        normal.previous=new Core.Reading();normal.previous.elapsed=100;
        Core.Reading normalPrevious=normal.previous;Core.Timeline normalTimeline=normal.timeline;
        Core.Depletion normalDepletion=normal.depletion;Core.Sampling normalSampling=normal.sampling;

        main.syncGameSampling();
        check(game.session==-1&&game.game&&!normal.game&&game.timeline!=normalTimeline&&game.depletion!=normalDepletion);
        game.session=20;game.startElapsed=200;game.previous=new Core.Reading();game.previous.elapsed=200;
        game.sampling.sampled(0,200);game.fastStatsPrevious=game.previous;game.fastStatsNext=60200;
        game.depletion.restore(2);game.timelineReady=true;game.powerGap=true;

        check(normal.session==10&&normal.previous==normalPrevious&&normal.timeline==normalTimeline);
        check(normal.sampling==normalSampling&&normal.sampling.next==120000&&normal.sampling.fastMs==0);
        check(!normal.powerGap&&main.preferredSession()==20);
        check(main.activeSession(10)&&main.activeSession(20)&&!main.activeSession(30));
        check(main.settledReading(10)==normalPrevious&&main.settledReading(20)==game.fastStatsPrevious);

        check(game.session==20&&game.sampling.next==3200);
        game.session=21;
        check(normal.session==10&&normal.previous==normalPrevious&&game.session==21);

        main.settings.put("chargeSeconds",2);main.stableOnline=true;normal.state=1;
        main.syncGameSampling();
        check(game.sampling.fastMs==3000&&game.session==21);
        check(normal.session==10&&normal.sampling==normalSampling&&normal.state==1);

        main.fastEnabled=true;main.recordingEnabled=true;main.stopping=true;main.candidateAt=-1;
        game.previous.online=true;game.fastStatsNext=0;
        Core.Reading charging=new Core.Reading();charging.online=true;charging.elapsed=2200;
        main.collectGame(null,false,2200);main.collectGame(charging,false,2200);
        check(normal.session==10&&game.session==21&&game.sampling.next==3200);

        Core.Reading off=new Core.Reading(),on=new Core.Reading();on.online=true;
        on.cellCount=1;on.current=1801;on.vmin=4000;on.halfChargeCurrent=true;
        JSONObject shown=BatteryService.readingJson(on,true,true);
        check(shown.getDouble("displayCurrent")==-900.5&&shown.getDouble("current")==-1801);
        check(shown.getDouble("power")==-7.204);
        check(BatteryService.readingJson(on,true,false).getDouble("displayCurrent")==-1801);
        check(Core.gameDischargeInterval(off,off)&&!Core.gameDischargeInterval(off,on)&&!Core.gameDischargeInterval(on,on));
        Core.Reading saved=TrackRecorder.restoreReading(TrackRecorder.checkpointReading(on));check(saved.online&&saved.onlineKnown);
        check(saved.chargingCurrent()==-1801&&saved.compensatedCurrent()==-900.5&&saved.power()==-7.204);
        saved.onlineKnown=false;saved=TrackRecorder.restoreReading(TrackRecorder.checkpointReading(saved));
        check(!saved.onlineKnown&&saved.compensatedCurrent()==-1801);
        saved.onlineKnown=true;saved.online=false;saved=TrackRecorder.restoreReading(TrackRecorder.checkpointReading(saved));
        check(!saved.online&&saved.compensatedCurrent()==-1801);
        JSONObject legacy=TrackRecorder.checkpointReading(on);
        legacy.remove("halfChargeCurrent");
        check(TrackRecorder.restoreReading(legacy).compensatedCurrent()==-1801);
        for(long x:new long[]{0,1000}){
            int mask=RecordNotification.invalidChargeQuality(x);
            check((mask&Core.HALF_CHARGE_CURRENT)==0&&(mask&4)!=0);
            check(Core.sampleCurrent(-1801,1,Core.HALF_CHARGE_CURRENT)==-900.5);
        }
        game.clearSession();
        check(normal.session==10&&normal.previous==normalPrevious&&main.preferredSession()==10);
    }

    static void pd20w()throws Exception{
        Path path=Files.createTempDirectory("acol-pd20w-test-");
        ForceState input=new ForceState(false,0),battery=new ForceState(true,1600);
        class Driver implements Pd20W.Driver {
            final EnumMap<Node,ForceState> values=new EnumMap<>(Node.class);
            boolean missing,failApply,failRestore,failDefault;
            int writes;
            Driver(){values.put(Node.WIRED_ICL,input);values.put(Node.WIRED_FCC,battery);}
            public ForceState read(Node node,boolean preflight)throws IOException{
                if(missing&&node==Node.WIRED_FCC)throw new IOException("missing");
                return values.get(node);
            }
            public void write(Node node,ForceState value)throws IOException{
                writes++;
                if(failRestore&&node==Node.WIRED_FCC&&value.matches(battery))throw new IOException("restore failed");
                if(failDefault&&node==Node.WIRED_FCC&&!value.active)throw new IOException("release failed");
                values.put(node,value);
                if(failApply&&node==Node.WIRED_FCC&&value.value==4400)throw new IOException("readback failed");
            }
        }
        Driver driver=new Driver();
        try{
            Pd20W preset=new Pd20W(path.toFile(),"boot-a",driver);
            driver.missing=true;
            check(!preset.snapshot(1).getBoolean("available"));
            try{preset.enable(1,false,50);throw new AssertionError("Missing node accepted");}catch(IOException expected){}
            check(driver.writes==0);
            driver.missing=false;
            try{preset.enable(1,true,90);throw new AssertionError("Enabled at stop threshold");}catch(IOException expected){}
            check(driver.writes==0);
            driver.failApply=true;driver.failRestore=true;
            try{preset.enable(1,false,50);throw new AssertionError("Failed write accepted");}catch(IOException expected){}
            check(!preset.snapshot(1).getBoolean("enabled")&&driver.values.get(Node.WIRED_ICL).matches(input));
            Pd20W restarted=new Pd20W(path.toFile(),"boot-a",driver);
            check(restarted.ownsWiredVotes()&&!restarted.snapshot(1).getBoolean("available"));
            driver.failApply=false;driver.failRestore=false;
            restarted.observe(1000,false,50,()->{throw new AssertionError("rollback cleared saved values");});
            check(!restarted.ownsWiredVotes()&&driver.values.get(Node.WIRED_FCC).matches(battery));
            restarted.enable(1,true,89);
            check(restarted.snapshot(1).getBoolean("enabled")&&driver.values.get(Node.WIRED_FCC).matches(new ForceState(true,4400)));
            restarted.observe(2000,false,90,()->{throw new AssertionError("offline reset");});
            check(restarted.snapshot(1).getBoolean("enabled"));
            restarted.observe(3000,true,90,()->{throw new IOException("save failed");});
            check(restarted.ownsWiredVotes()&&driver.values.get(Node.WIRED_FCC).active&&driver.values.get(Node.WIRED_ICL).active);
            Pd20W finishing=new Pd20W(path.toFile(),"boot-a",driver);
            int[] clears={0};
            driver.failDefault=true;
            finishing.observe(4000,true,90,()->clears[0]++);
            check(clears[0]==1&&finishing.ownsWiredVotes()&&driver.values.get(Node.WIRED_FCC).active&&!driver.values.get(Node.WIRED_ICL).active);
            driver.failDefault=false;
            finishing.observe(5000,true,90,()->clears[0]++);
            check(clears[0]==2&&finishing.ownsWiredVotes()&&!finishing.snapshot(1).getBoolean("enabled"));
            check(!driver.values.get(Node.WIRED_ICL).active&&!driver.values.get(Node.WIRED_FCC).active);
            finishing.close();
            restarted=new Pd20W(path.toFile(),"boot-a",driver);
            restarted.observe(6000,null,90,()->{throw new AssertionError("cleared twice");});
            check(restarted.ownsWiredVotes()&&!driver.values.get(Node.WIRED_FCC).active);
            restarted.observe(7000,false,90,()->{throw new AssertionError("cleared after unplug");});
            check(!restarted.ownsWiredVotes()&&driver.values.get(Node.WIRED_ICL).matches(input)&&driver.values.get(Node.WIRED_FCC).matches(battery));
            restarted.enable(2,true,89);
            check(driver.values.get(Node.WIRED_ICL).matches(new ForceState(true,2200))&&driver.values.get(Node.WIRED_FCC).matches(new ForceState(true,2200)));
            restarted.disable();
            check(!restarted.ownsWiredVotes()&&driver.values.get(Node.WIRED_FCC).matches(battery));
        }finally{
            Files.deleteIfExists(path.resolve("pd20w.state"));
            Files.deleteIfExists(path.resolve("pd20w.state.next"));
            Files.delete(path);
        }
    }

    static void firstDischargeDelay() {
        RecordTrack normal=new RecordTrack(false),game=new RecordTrack(true);
        normal.state=0;
        normal.sampling.next=150_000;
        check(normal.dischargeWakeDeadline()==Long.MAX_VALUE);
        normal.session=game.session=1;
        check(normal.dischargeWakeDeadline()==150_000&&game.dischargeWakeDeadline()==Long.MAX_VALUE);
        normal.sampling.screenSample=true;
        check(normal.dischargeWakeDeadline()==Long.MAX_VALUE);
        normal.sampling.screenSample=false;
        normal.state=1;
        check(normal.dischargeWakeDeadline()==Long.MAX_VALUE);
        normal.state=0;
        normal.session=game.session=-1;
        normal.scheduleFirstDischarge(RecordTrack.dischargeDeadline(1000));
        check(normal.dischargeWakeDeadline()==11000);
        normal.retryOnScreenOn(4000);
        check(normal.sampleDeadline()==11000);
        check(!normal.sampleDue(false,4000)&&!normal.sampleDue(true,10999));
        check(normal.sampleDue(false,11000)&&normal.sampleDue(true,11000));
        normal.sampling.interactive=false;
        long now=11000;
        for(long delay:new long[]{5000,10000,20000,40000,80000}){
            normal.retryFirstDischarge(now);
            check(normal.dischargeWakeDeadline()==Long.MAX_VALUE);
            check(normal.sampleDeadline()==now+delay&&!normal.sampleDue(true,now+delay-1));
            now+=delay;
        }
        normal.retryFirstDischarge(now);
        check(normal.wakeDeadline()==Long.MAX_VALUE&&!normal.sampleDue(true,now+RetryGate.HOUR));
        normal.sampling.interactive=true;
        normal.retryOnScreenOn(now+100);
        check(!normal.retryAllowed(false)&&normal.retryAllowed(true));
        check(!normal.sampleDue(true,now+RetryGate.HOUR-1)&&normal.sampleDue(true,now+RetryGate.HOUR));
        normal.retryFirstDischarge(now+RetryGate.HOUR);
        check(normal.sampleDeadline()==now+2*RetryGate.HOUR&&normal.wakeDeadline()==Long.MAX_VALUE);
        normal.scheduleFirstDischarge(now);
        normal.retryFirstDischarge(now);
        check(normal.sampleDeadline()==now+1000);
        normal.sampling.interactive=false;
        normal.scheduleFirstDischarge(11000);
        normal.retryFirstDischarge(11000);
        check(normal.sampleDeadline()==16000);
        normal.state=1;
        check(normal.sampleDue(true,5000)&&normal.sampleDeadline()==150_000);
        normal.state=0;normal.session=12;
        check(normal.sampleDue(true,5000)&&normal.sampleDeadline()==150_000);
        game.firstDischargeAt=11000;
        check(game.sampleDue(true,5000)&&!game.awaitingFirstDischarge());
    }

    static void persistentPowerDisplay() {
        check(Main.restorePowerDisplayEnabled("1","boot-a")&&Main.restorePowerDisplayEnabled("1","boot-b"));
        check(!Main.restorePowerDisplayEnabled("0","boot-b")&&!Main.restorePowerDisplayEnabled("","boot-b"));
        check(Main.restorePowerDisplayEnabled("boot-a","boot-a")&&!Main.restorePowerDisplayEnabled("boot-a","boot-b"));
        check(!Main.restorePowerDisplayEnabled("",""));
    }

    static void waitFailures()throws Exception{
        Main.WaitRetry retry=new Main.WaitRetry();
        long now=1000;
        for(long ms:new long[]{1000,2000,4000,8000,16000}){
            retry.result(now,false,-1);
            check(retry.delay(now,Long.MAX_VALUE,false)==ms);
            check(retry.delay(now,now+300,false)==300&&!retry.both.ready(now+300,true));
            now+=ms;
            check(retry.both.ready(now,false));
        }
        retry.result(now,false,-1);
        check(retry.delay(now,Long.MAX_VALUE,true)==RetryGate.HOUR);
        check(!retry.both.ready(now+RetryGate.HOUR-1,true));
        check(!retry.both.ready(now+RetryGate.HOUR,false)&&retry.both.ready(now+RetryGate.HOUR,true));
        check(retry.delay(now,now+50,false)==50);
        retry.result(now+RetryGate.HOUR,false,-1);
        check(retry.delay(now+RetryGate.HOUR,Long.MAX_VALUE,true)==RetryGate.HOUR);
        retry.result(now+2*RetryGate.HOUR,false,1);
        check(retry.both.failures()==0&&retry.poll.failures()==0);
        retry.result(now,false,2048|1);
        check(!retry.poll.ready(now,true)&&retry.both.ready(now,true));
        retry.result(now,true,1);
        check(!retry.poll.ready(now,true));
        // An already delivered stop/change must bypass the wait even if the
        // native eventfd could not be polled. A real wait would throw here.
        long before=retry.ticket();
        retry.signal();
        Thread.currentThread().interrupt();
        try{
            retry.pause(before,60000);
            check(Thread.currentThread().isInterrupted());
            try{retry.pause(retry.ticket(),60000);throw new AssertionError();}
            catch(InterruptedException expected){}
        }finally{Thread.interrupted();}
    }

    public static void main(String[] args)throws Exception{
        waitFailures();
        firstDischargeDelay();
        persistentPowerDisplay();
        accelerationAccess();
        accelerationConfiguration();
        bridgeRouting();
        parallelRecording();
        pd20w();
        System.out.println("DaemonBridge: command routing, record isolation and PD20W rollback passed");
    }
}
