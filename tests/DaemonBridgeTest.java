package cn.astriafr.acobattery.daemon;

import java.io.EOFException;
import java.io.IOException;
import java.net.SocketTimeoutException;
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
        for(int target=360;target<=480;target++){
            boolean basic=target>=380&&target<=450&&target%10==0;
            boolean advanced=target>=400&&target<=470&&target%10==0;
            check(ChargingThermal.validTarget(target)==basic);
            check(ChargingThermal.parseAdvancedTarget(String.valueOf(target))==(advanced?target:-1));
            if(basic||advanced)check(ChargingThermal.resumeTarget(String.valueOf(target),0)==target);
            if(basic)check(ChargingThermal.restoreTarget(target)==target);
            if(advanced)check(ChargingThermal.restoreAdvancedTarget(target)==target);
        }
        AdvancedChargeSettings pro=AdvancedChargeSettings.restore("");
        check(!pro.configured()&&pro.target==450&&pro.shell==345&&pro.original==9000&&pro.thirdParty==6000);
        check(ChargingThermal.DEFAULT_ORIGINAL_MAX_CURRENT==8000&&ChargingThermal.DEFAULT_THIRD_PARTY_MAX_CURRENT==5000);
        AdvancedChargeSettings legacy=AdvancedChargeSettings.restore("470");
        check(legacy.target==470&&legacy.original==9000&&legacy.thirdParty==6000);
        AdvancedChargeSettings saved=AdvancedChargeSettings.restore("v2:450:360:8000:5000");
        check(saved.shell==360&&saved.original==8000&&saved.thirdParty==5000&&saved.configured());
        pro=pro.change("advancedShellTarget","320",false).change("advancedOriginalMaxCurrent","8300",true)
            .change("advancedThirdPartyMaxCurrent","4400",true);
        for(int t=400;t<=470;t+=10){
            pro=pro.change("advancedTarget",Integer.toString(t),false);
            int floor=t==470?340:t==460?330:320;
            check(pro.shell==floor&&pro.minShell()==floor);
            try{pro.change("advancedShellTarget",Integer.toString(floor-1),false);throw new AssertionError();}
            catch(IOException expected){}
            pro=AdvancedChargeSettings.restore(pro.encode());
            check(pro.target==t&&pro.shell==floor&&pro.original==8300&&pro.thirdParty==4400&&pro.configured());
        }
        check(AdvancedChargeSettings.restore("v2:470:321:8000:5000").shell==340);
        try{pro.change("advancedTarget","460",true);throw new AssertionError();}
        catch(IOException expected){}
        check(pro.change("advancedTarget","450",false).change("advancedShellTarget","320",false).shell==320);
        check(ChargingThermal.restoreTarget(370)==380);
        check(ChargingThermal.restoreTarget(405)==400);
        check(ChargingThermal.restoreTarget(470)==450);
        check(ChargingThermal.restoreTarget(null)==420);
        check(ChargingThermal.restoreTarget(480)==420);
        check(ChargingThermal.restoreAdvancedTarget(null)==450);
        check(ChargingThermal.restoreAdvancedTarget(400)==400);
        check(ChargingThermal.restoreAdvancedTarget(410)==410);
        check(ChargingThermal.restoreAdvancedTarget(480)==450);
        check(ChargingThermal.resumeTarget("400",450)==400);
        check(ChargingThermal.resumeTarget("470",410)==470);
        check(ChargingThermal.resumeTarget("",410)==410);
        check(ChargingThermal.resumeTarget("broken",410)==410);
        check(!ChargingCurrentControl.canResume(true,430,ChargingThermal.resumeTarget("400",450)));
        check(ChargingCurrentControl.canResume(true,430,ChargingThermal.resumeTarget("450",400)));
        check(ChargingCurrentControl.Stage.fromPercentage(74.99,ChargingThermal.HIGH_SOC_PERCENT)==ChargingCurrentControl.Stage.PRIMARY);
        check(ChargingCurrentControl.Stage.fromPercentage(75,ChargingThermal.HIGH_SOC_PERCENT)==ChargingCurrentControl.Stage.HIGH_SOC);
        check(ChargingCurrentControl.Stage.fromPercentage(80,ChargingThermal.HIGH_SOC_PERCENT)==ChargingCurrentControl.Stage.HIGH_SOC);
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
        String hash="a".repeat(64);
        check(!Admin.sameRecorder(startup,hash));
        check(!Admin.sameRecorder(startup.put("daemonSha256",hash).put("schemaVersion",RecordStore.SCHEMA_VERSION-1),hash));
        check(Admin.sameRecorder(startup.put("schemaVersion",RecordStore.SCHEMA_VERSION),hash));
        check(!Admin.sameRecorder(startup,"b".repeat(64)));
        String client=AppBridge.ROOT+"bin/curve-client ";
        String settings="set_settings 5 30 560 1 300 450 50 60 2 120 ";
        String thermal="set_charge_thermal 1 430 8000 5000 ";
        for(String command:new String[]{
            "app_labels android cn.example.a cn.example.b",
            "app_icon android","app_icon com.example.app_2","app_icon com.Example.app",
            "default_settings","reset_settings",settings+"0.7 1 2 0.5 10001 0",settings+"0.7 1 2 0.5 10001 0 0",
            "set_setting 13 0.7 0","set_half_charge_current 0","set_half_charge_current 1",
            "set_cell_count 1","set_cell_count 2","set_game_metrics 73 1 1",
            "set_monitor_burn_in_shift 0","set_monitor_burn_in_shift 1",
            "set_oplus_vote GAUGE_TERM_VOLTAGE 3000","set_oplus_vote GAUGE_SHUTDOWN_VOLTAGE stock",
            "set_oplus_vote WIRED_FCC 4400","set_oplus_vote WIRED_ICL 2200",
            "set_oplus_vote WLS_FCC 1000","set_oplus_vote WLS_NOR_ICL stock","set_oplus_vote WLS_NOR_FCC 1800",
            "charge_events 42 0","charge_events 42 1",
            "set_wireless rx 1","set_wireless rx 0","set_wireless quiet 1","set_wireless quiet 0",
            "set_charge_thermal 1 380","set_charge_thermal 1 450","set_charge_thermal advancedTarget 450",
            "set_charge_thermal advancedTarget 400","set_charge_thermal advancedTarget 470","set_charge_thermal 1","set_charge_thermal 0",
            "set_charge_thermal stable 1","set_charge_thermal stable 0",
            "set_charge_thermal advancedShellTarget 320","set_charge_thermal advancedShellTarget 370",
            "set_charge_thermal advancedOriginalMaxCurrent 3000","set_charge_thermal advancedOriginalMaxCurrent 12000",
            "set_charge_thermal advancedOriginalMaxCurrent 12100","set_charge_thermal advancedOriginalMaxCurrent 15000",
            "set_charge_thermal advancedThirdPartyMaxCurrent 7000",
            "set_charge_thermal reset advancedOriginalMaxCurrent","set_charge_thermal reset advancedThirdPartyMaxCurrent",
            "set_charge_thermal reset originalMaxCurrent","set_charge_thermal reset thirdPartyMaxCurrent",
            "set_charge_thermal reset originalVoltage","set_charge_thermal reset thirdPartyVoltage",
            "set_charge_thermal 1 420 8500",thermal+"4570 4500",thermal+"keep 4400",
            "set_charge_thermal shell 1","set_charge_thermal shell 0",
            "set_charge_thermal shellTarget 320","set_charge_thermal shellTarget 347","set_charge_thermal shellTarget 370",
            "set_oplus_vote VOOC_CURR 5000","set_oplus_vote VOOC_CURR stock",
            "oplus_votes","oplus_votes 1","set_reserve_soc 0","set_reserve_soc 1","set_reserve_soc 5","set_reserve_soc stock","pd20w","set_pd20w 1"
        }){
            String[] actual=AppBridge.parse(client+command);
            if(!Arrays.equals(actual,("api "+command).split(" ")))
                throw new AssertionError(command+" routed as "+Arrays.toString(actual));
        }
        for(String invalid:new String[]{
            "charge_events","charge_events 0 0","charge_events 1","charge_events 1 -1","charge_events 1 1 2",
            "app_labels","app_labels cn.example.a ../b","app_labels cn.example.a@999",
            "app_labels "+String.join(" ",java.util.Collections.nCopies(17,"a")),
            "app_icon","app_icon cn.example.a@999","app_icon __other__","app_icon com.app 10",
            "app_icon ../app","app_icon app;id","app_icon com..app","app_icon app\nid","app_icon "+"a".repeat(256),
            "reset_settings 1",settings+"0.75 1 2 0.5 10001 0",settings+"10 1 2 0.55 10001 0",
            "set_setting 2 0.7 0","set_setting 13 0.75 0","set_recording 0.5",
            "set_half_charge_current","set_half_charge_current 2","set_half_charge_current 0.5","set_half_charge_current 0 1",
            "set_cell_count","set_cell_count 0","set_cell_count 3","set_cell_count 1.0","set_cell_count 1 2",
            "set_monitor_burn_in_shift","set_monitor_burn_in_shift 2","set_monitor_burn_in_shift 0 1",
            "set_reserve_soc","set_reserve_soc 6","set_reserve_soc 1,1","set_reserve_soc 1 1",
            "set_oplus_vote TARGET_TERM_VOLTAGE 3000","oplus_votes 2",
            "set_wireless tx 1","set_wireless rx 2","set_wireless quiet -1","set_wireless rx","set_wireless rx 0 1",
            "set_oplus_vote WLS_RX_DISABLE 1","set_oplus_vote WLS_FASTCHG_DISABLE stock",
            "set_charge_thermal shell 2","set_charge_thermal shell","set_charge_thermal shell 1 0",
            "set_charge_thermal shellTarget 319","set_charge_thermal shellTarget 371","set_charge_thermal shellTarget 35.5",
            "set_charge_thermal shellTarget","set_charge_thermal shellTarget 360 1",
            "set_charge_thermal temperature 0","set_charge_thermal temperature 1","set_charge_thermal temperature 2",
            "set_charge_thermal 1 370","set_charge_thermal 1 460","set_charge_thermal 1 425",
            "set_charge_thermal advancedShellTarget 319","set_charge_thermal advancedShellTarget 371",
            "set_charge_thermal advancedShell 0","set_charge_thermal advancedOriginalMaxCurrent 2900",
            "set_charge_thermal advancedOriginalMaxCurrent 14950","set_charge_thermal advancedOriginalMaxCurrent 15100",
            "set_charge_thermal advancedThirdPartyMaxCurrent 7100","set_charge_thermal advancedThirdPartyMaxCurrent 3050",
            "set_charge_thermal advancedTarget 390","set_charge_thermal advancedTarget 480",
            "set_charge_thermal advancedTarget 425","set_charge_thermal advancedTarget 420 1",thermal+"keep",thermal+"4500 keep",
            "set_charge_thermal stable 2","set_charge_thermal stable","set_charge_thermal stable 1 0",
            "set_charge_thermal reset target","set_charge_thermal reset","set_charge_thermal reset originalVoltage 4500",
            "set_charge_thermal","set_charge_thermal 2","set_charge_thermal 1 8500",
            "pd20w 1","set_pd20w","set_pd20w 2","set_pd20w 1 2200",
            "default_settings; id","set_game_metrics 73 1;id","unknown_action"
        })rejected(client+invalid);
        rejected("/system/bin/sh "+AppBridge.ROOT+"cutoff.sh status");
        rejected("/system/bin/id");
    }

    static Main recordingHost()throws Exception{
        Class<?> type=Class.forName("sun.misc.Unsafe");Field field=type.getDeclaredField("theUnsafe");field.setAccessible(true);
        Main main=(Main)type.getMethod("allocateInstance",Class.class).invoke(field.get(null),Main.class);
        set(main,"normalTrack",new RecordTrack(false));set(main,"gameTrack",new RecordTrack(true));set(main,"recorder",new TrackRecorder(main));
        main.gameMetrics=GameMetrics.DEFAULT;
        return main;
    }

    static void gameScreenOff()throws Exception{
        Main main=recordingHost();
        set(main,"gameMode",new GameModeController(main));
        set(main,"performanceCadence",new Core.Cadence(1000));
        set(main,"screenState",new ScreenState(main.normalTrack.sampling,()->false,()->false,e->{}));
        main.screenState.refresh(10000,true);
        main.candidateAt=-1;main.fastScreenOffAt=-1;
        main.fastEnabled=main.recordingEnabled=main.powerReady=true;
        main.normalTrack.session=1;main.normalTrack.state=0;
        main.normalTrack.sampling.next=1800000;
        main.gameTrack.session=main.performanceSession=2;
        main.gameTrack.fastStatsNext=120000;
        main.gameTrack.sampling.next=82000;
        main.performanceCadence.next=81000;
        for(int oldSwitch:new int[]{0,1}){
            main.settings=SettingsStore.decode(new org.json.JSONArray("[5,30,560,1,300,450,50,60,2,15,1,"+oldSwitch+",2,3]"));
            check(!main.settings.has("fastAutoOff")&&main.settings.getDouble("chargeSeconds")==2&&main.settings.getDouble("performanceSeconds")==3);
            main.gameMode.screenChanged(false,10000);
            check(main.gameMode.autoDeadline()==310000);
            main.gameMode.screenChanged(true,80000);
            check(main.gameMode.autoDeadline()==Long.MAX_VALUE);
        }
        main.gameMode.screenChanged(false,10000);
        long due=main.quietRecordingDeadline(main.recordingDeadline(false));
        check(due==81000&&ScreenState.allowedDeadline(75000,80000,70000,due)==81000);
        main.performanceCadence.next=330000;
        check(main.recordingDeadline(false)==82000);
        main.gameTrack.sampling.next=340000;
        check(main.recordingDeadline(false)==120000);
        main.gameTrack.fastStatsNext=350000;
        main.recordingEnabled=false;
        check(main.quietRecordingDeadline(main.recordingDeadline(false))==310000);
        main.gameMode.screenChanged(true,320000);
        check(main.gameMode.autoDeadline()==310000);
        main.fastEnabled=false;
        check(main.quietRecordingDeadline(main.recordingDeadline(false))==Long.MAX_VALUE);
        main.recordingEnabled=true;
        check(main.quietRecordingDeadline(main.recordingDeadline(false))==1800000);
    }

    static void parallelRecording()throws Exception{
        Main main=recordingHost();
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

    static void voocSetting()throws Exception{
        JSONObject votes=new JSONObject().put("VOOC_CURR",5000).put("WIRED_FCC",4400).put("WIRED_ICL",2200);
        votes.put("WLS_NOR_ICL",1100).put("WLS_NOR_FCC",1500).put("WLS_FCC",2300).put("FV_MIN",4520);
        JSONObject state=new JSONObject().put("enabled",false).put("votes",votes);
        for(boolean retry:new boolean[]{false,true}){
            if(retry){
                votes.remove("VOOC_CURR");
                state.put("upgradePending",new org.json.JSONArray().put("VOOC_CURR").put("FV_MIN"));
            }
            AdvancedRestore restore=new AdvancedRestore(null,"boot",null,null,null,state.toString(),()->{});
            Field targets=AdvancedRestore.class.getDeclaredField("targets");
            targets.setAccessible(true);
            java.util.EnumSet<Node> expected=java.util.EnumSet.of(
                Node.WIRED_FCC,Node.WIRED_ICL,Node.WLS_NOR_ICL,Node.WLS_NOR_FCC,Node.WLS_FCC,Node.FV_MIN);
            if(!retry)expected.add(Node.VOOC_CURR);
            check(((EnumMap<?,?>)targets.get(restore)).keySet().equals(expected));
            restore.close();
        }
    }

    static void pd20w()throws Exception{
        Path path=Files.createTempDirectory("acol-pd20w-test-");
        ForceState input=new ForceState(false,0),battery=new ForceState(true,1600);
        class Driver implements Pd20W.Driver {
            final EnumMap<Node,ForceState> values=new EnumMap<>(Node.class);
            boolean missing,failApply,failRestore;
            int writes;
            Driver(){values.put(Node.WIRED_ICL,input);values.put(Node.WIRED_FCC,battery);}
            public ForceState read(Node node,boolean preflight)throws IOException{
                if(missing&&node==Node.WIRED_FCC)throw new IOException("missing");
                return values.get(node);
            }
            public void write(Node node,ForceState value)throws IOException{
                writes++;
                if(failRestore&&node==Node.WIRED_FCC&&value.matches(battery))throw new IOException("restore failed");
                values.put(node,value);
                if(failApply&&node==Node.WIRED_FCC&&value.value==4500)throw new IOException("readback failed");
            }
        }
        Driver driver=new Driver();
        try{
            boolean[] parent={false},off={false};
            int[] confirmed={2};
            java.util.function.Supplier<Pd20W> load=()->new Pd20W(path.toFile(),"boot-a",driver,()->parent[0],()->confirmed[0],value->off[0]=value);
            Pd20W preset=load.get();
            check(!preset.snapshot(1).getBoolean("available"));
            try{preset.enable(1);throw new AssertionError("Independent enable accepted");}catch(IOException expected){}
            parent[0]=true;
            driver.missing=true;
            check(!preset.snapshot(1).getBoolean("available"));
            try{preset.enable(1);throw new AssertionError("Missing node accepted");}catch(IOException expected){}
            check(driver.writes==0);
            driver.missing=false;
            driver.failApply=true;driver.failRestore=true;
            try{preset.enable(1);throw new AssertionError("Failed write accepted");}catch(IOException expected){}
            check(!preset.snapshot(1).getBoolean("enabled")&&driver.values.get(Node.WIRED_ICL).matches(input));
            Pd20W restarted=load.get();
            check(restarted.ownsWiredVotes()&&!restarted.snapshot(1).getBoolean("available"));
            driver.failApply=false;driver.failRestore=false;
            restarted.retry(1000,true);
            check(!restarted.ownsWiredVotes()&&driver.values.get(Node.WIRED_FCC).matches(battery));
            restarted.sync(1,false);
            check(restarted.snapshot(1).getBoolean("enabled")&&driver.values.get(Node.WIRED_FCC).matches(new ForceState(true,4500)));
            check(driver.values.get(Node.WIRED_ICL).matches(new ForceState(true,2500)));
            check(restarted.deadline(true)==Long.MAX_VALUE);
            restarted.changeCurrent(Node.WIRED_ICL,1900);
            restarted.changeCurrent(Node.WIRED_FCC,4100);
            check(restarted.snapshot(1).getBoolean("enabled")&&driver.values.get(Node.WIRED_FCC).matches(new ForceState(true,4100)));
            driver.failApply=true;
            try{restarted.changeCurrent(Node.WIRED_FCC,4500);throw new AssertionError("Failed readback accepted");}catch(IOException expected){}
            driver.failApply=false;
            check(restarted.snapshot(1).getBoolean("enabled")&&driver.values.get(Node.WIRED_FCC).matches(new ForceState(true,4100)));
            try{restarted.changeCurrent(Node.WIRED_FCC,6001);throw new AssertionError("Out-of-range current accepted");}catch(IOException expected){}
            restarted=load.get();
            restarted.sync(1,false);
            AdvancedRestore restore=new AdvancedRestore(null,"boot-a",null,null,restarted,"",()->{});
            try{restore.apply(Node.WIRED_FCC,null);}finally{restore.close();}
            check(off[0]&&!restarted.ownsWiredVotes()&&!driver.values.get(Node.WIRED_FCC).active&&!driver.values.get(Node.WIRED_ICL).active);
            driver.values.put(Node.WIRED_ICL,new ForceState(true,1700));
            driver.values.put(Node.WIRED_FCC,new ForceState(true,1500));
            restarted=load.get();
            restarted.sync(1,off[0]);
            check(!restarted.ownsWiredVotes()&&driver.values.get(Node.WIRED_FCC).value==1500);
            restarted.enable(1);
            check(driver.values.get(Node.WIRED_FCC).matches(new ForceState(true,4100))&&driver.values.get(Node.WIRED_ICL).matches(new ForceState(true,1900)));
            restarted.disable();
            restarted.sync(2,false);
            check(!off[0]&&driver.values.get(Node.WIRED_ICL).matches(new ForceState(true,1900))&&driver.values.get(Node.WIRED_FCC).matches(new ForceState(true,2200)));
            restarted=load.get();
            restarted.sync(2,off[0]);
            check(restarted.snapshot(2).getBoolean("enabled")&&restarted.deadline(true)==Long.MAX_VALUE);
            // The status path is read-only, even if a driver drops an active vote.
            int writes=driver.writes;
            driver.values.put(Node.WIRED_ICL,new ForceState(false,1900));
            check(!restarted.snapshot(2).getBoolean("enabled")&&!restarted.active()&&driver.writes==writes);
            restarted=load.get();
            restarted.sync(2,false);
            check(restarted.active()&&driver.writes==writes+1&&driver.values.get(Node.WIRED_ICL).matches(new ForceState(true,1900)));
            driver.values.put(Node.WIRED_ICL,input);
            driver.values.put(Node.WIRED_FCC,input);
            restarted=load.get();
            restarted.sync(2,false);
            check(restarted.active()&&driver.writes==writes+3&&restarted.deadline(true)==Long.MAX_VALUE);
            // A running session restores both missing and replaced votes on restart.
            ForceState external=new ForceState(true,1550);
            driver.values.put(Node.WIRED_ICL,input);
            driver.values.put(Node.WIRED_FCC,external);
            restarted=load.get();
            restarted.sync(2,false);
            check(!off[0]&&restarted.active()&&driver.writes==writes+5);
            driver.values.put(Node.WIRED_ICL,external);
            restarted=load.get();
            restarted.sync(2,false);
            check(restarted.active()&&driver.writes==writes+6);
            driver.missing=true;
            check(!restarted.snapshot(2).getBoolean("enabled")&&!restarted.active());
            driver.missing=false;
            check(restarted.snapshot(2).getBoolean("enabled"));
            // A readback failure on the second repair must release the entire partial pair.
            restarted.disable();
            restarted.enable(1);
            restarted.changeCurrent(Node.WIRED_FCC,4500);
            driver.values.put(Node.WIRED_ICL,input);
            driver.values.put(Node.WIRED_FCC,input);
            driver.failApply=true;
            restarted=load.get();
            restarted.sync(1,false);
            // The mock also fails readback on release (same 4500 value, now inactive).
            check(off[0]&&restarted.ownsWiredVotes()&&!restarted.snapshot(1).getBoolean("enabled"));
            check(!driver.values.get(Node.WIRED_ICL).active&&!driver.values.get(Node.WIRED_FCC).active);
            driver.failApply=false;
            restarted.retry(1000,true);
            check(!restarted.ownsWiredVotes()&&restarted.deadline(true)==Long.MAX_VALUE);
            restarted.enable(2);
            restarted.changeCurrent(Node.WIRED_FCC,1800);
            restarted.changeCurrent(Node.WIRED_ICL,1750);
            restarted.disable();
            restarted.enable(1);
            restarted.changeCurrent(Node.WIRED_FCC,3500);
            AdvancedRestore reset=new AdvancedRestore(s->{},()->0L,path.resolve("reserve"),()->null,
                "boot-a",null,null,restarted,"",()->{});
            try{reset.reset();}finally{reset.close();}
            check(!Files.exists(path.resolve("pd20w.currents"))&&!restarted.ownsWiredVotes());
            restarted.enable(1);
            check(driver.values.get(Node.WIRED_FCC).value==4500&&driver.values.get(Node.WIRED_ICL).value==2500);
            restarted.disable();
            restarted=load.get();
            restarted.enable(2);
            check(driver.values.get(Node.WIRED_FCC).value==2200&&driver.values.get(Node.WIRED_ICL).value==2500);
            driver.missing=true;
            try{restarted.disable();throw new AssertionError("missing vote released");}catch(IOException expected){}
            for(int i=0;i<5;i++){
                check(restarted.deadline(false)==i*30_000L);
                restarted.retry(i*30_000L,false);
            }
            long due=120_000L+RetryGate.HOUR;
            check(restarted.deadline(false)==Long.MAX_VALUE&&restarted.deadline(true)==due);
            restarted.retry(due,true);
            check(restarted.deadline(true)==due+RetryGate.HOUR);
            driver.missing=false;
            restarted.retry(due+RetryGate.HOUR-1,true);
            restarted.retry(due+RetryGate.HOUR,false);
            check(restarted.ownsWiredVotes());
            restarted.retry(due+RetryGate.HOUR,true);
            check(!restarted.ownsWiredVotes()&&restarted.deadline(true)==Long.MAX_VALUE);
            for(String reason:new String[]{"service_updated","framework_restarted","data_maintenance"}){
                restarted.enable(2);
                restarted.close(Core.resumableStop(reason));
                check(!driver.values.get(Node.WIRED_ICL).active&&!driver.values.get(Node.WIRED_FCC).active);
                restarted=load.get();
                check(restarted.ownsWiredVotes());
                restarted.sync(2,off[0]);
                check(restarted.active()&&!off[0]);
                for(Node changed:new Node[]{Node.WIRED_ICL,Node.WIRED_FCC}){
                    for(boolean beforeStop:new boolean[]{true,false}){
                        restarted.enable(2);
                        if(beforeStop)driver.values.put(changed,external);
                        restarted.close(Core.resumableStop(reason));
                        if(!beforeStop)driver.values.put(changed,external);
                        int baseline=driver.writes;
                        restarted=load.get();
                        restarted.sync(2,off[0]);
                        check(!off[0]&&restarted.active()&&driver.writes==baseline+2);
                        check(driver.values.get(changed).matches(new ForceState(true,changed==Node.WIRED_ICL?2500:2200)));
                    }
                }
            }
            restarted.disable();
            // The acceleration session alone keeps the normal restore scheduler alive.
            java.util.concurrent.atomic.AtomicLong now=new java.util.concurrent.atomic.AtomicLong(1000);
            java.util.concurrent.atomic.AtomicReference<String> saved=new java.util.concurrent.atomic.AtomicReference<>("");
            try(Closer holder=new Closer(new AdvancedRestore(saved::set,now::get,path.resolve("reserve"),()->null,
                    "boot-a",null,null,restarted,"",()->{}))){
                AdvancedRestore r=holder.restore;
                r.syncOrdinaryAcceleration(2,true,true);
                check(!r.watchesPower()&&!restarted.ownsWiredVotes());
                r.syncOrdinaryAcceleration(2,false,true);
                check(r.wakeDeadline()==now.get()+20_000);
                driver.values.put(Node.WIRED_ICL,external);
                now.set(r.wakeDeadline());r.check(()->false);
                check(restarted.active()&&r.wakeDeadline()==Long.MAX_VALUE);
                r.apply(Node.WIRED_ICL,1850);
                r.apply(Node.WIRED_FCC,2000);
                check(r.watchesPower()&&r.hasTargets()&&new JSONObject(saved.get()).getJSONObject("votes").length()==0);
                r.observePower(false,now.get());
                r.observePower(true,now.get());
                check(r.wakeDeadline()==now.get()+10_000);
                writes=driver.writes;
                driver.values.put(Node.WIRED_FCC,input);
                now.addAndGet(9999);r.check(()->false);
                check(!restarted.snapshot(2).getBoolean("enabled")&&driver.writes==writes);
                now.incrementAndGet();r.check(()->false);
                check(restarted.active()&&driver.writes==writes+1&&driver.values.get(Node.WIRED_FCC).value==2000);
                driver.values.put(Node.WIRED_ICL,external);
                driver.values.put(Node.WIRED_FCC,external);
                now.addAndGet(RetryGate.HOUR);r.check(()->false);
                check(driver.writes==writes+1&&r.wakeDeadline()==Long.MAX_VALUE);
                r.screen(true);r.check(()->false);
                check(driver.writes==writes+3&&restarted.active()&&driver.values.get(Node.WIRED_ICL).value==1850);
                now.set(r.deadline());r.check(()->false);
                check(driver.writes==writes+3);
                r.setEnabled(false);
                driver.values.put(Node.WIRED_ICL,input);
                r.observePower(false,now.get());now.addAndGet(RetryGate.HOUR);r.check(()->false);
                check(driver.writes==writes+3&&!r.watchesPower());
                r.setEnabled(true);
                r.observePower(true,now.get());r.observePower(false,now.get());
                now.set(r.wakeDeadline());r.check(()->false);
                check(restarted.active()&&driver.writes==writes+4);
                r.observePower(true,now.get());
                r.setOrdinaryAcceleration(2,false);
                check(off[0]&&!r.watchesPower()&&r.deadline()==Long.MAX_VALUE);
                writes=driver.writes;
                now.addAndGet(RetryGate.HOUR);r.check(()->false);
                check(driver.writes==writes&&!restarted.ownsWiredVotes());
                r.setOrdinaryAcceleration(2,true);
                driver.values.put(Node.WIRED_ICL,input);
                confirmed[0]=1;
                now.set(r.deadline());r.check(()->false);
                check(off[0]&&!r.watchesPower()&&!driver.values.get(Node.WIRED_ICL).active&&!driver.values.get(Node.WIRED_FCC).active);
                r.setOrdinaryAcceleration(1,true);
                driver.values.put(Node.WIRED_ICL,input);
                driver.values.put(Node.WIRED_FCC,external);
                driver.failApply=true;
                now.set(r.deadline());r.check(()->false);
                check(off[0]&&!r.watchesPower()&&restarted.ownsWiredVotes());
                check(!driver.values.get(Node.WIRED_ICL).active&&!driver.values.get(Node.WIRED_FCC).active);
                driver.failApply=false;
                restarted.retry(now.get(),true);
                check(!restarted.ownsWiredVotes());
                confirmed[0]=2;
            }
            restarted.enable(2);
            parent[0]=false;
            restarted.sync(0,false);
            check(!restarted.ownsWiredVotes()&&!driver.values.get(Node.WIRED_FCC).active&&!driver.values.get(Node.WIRED_ICL).active);
        }finally{
            Files.deleteIfExists(path.resolve("pd20w.state"));
            Files.deleteIfExists(path.resolve("pd20w.state.next"));
            Files.deleteIfExists(path.resolve("pd20w.currents"));
            Files.deleteIfExists(path.resolve("pd20w.currents.next"));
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

    static void samplerWakeLock()throws Exception{
        long[] now={1000};
        class Lock implements SamplerWakeLock.Backend{
            int calls,releases;
            long timeout,prepareMs;
            boolean denied,broken;
            public void prepare(){now[0]+=prepareMs;}
            public void acquire(long ms){
                calls++;timeout=ms;
                if(denied)throw new SecurityException("denied");
            }
            public void release()throws IOException{
                releases++;
                if(broken)throw new IOException("release");
            }
        }
        Lock kernel=new Lock(),system=new Lock();
        SamplerWakeLock guard=new SamplerWakeLock(kernel,system,()->now[0]);
        JSONObject report=new JSONObject();
        guard.acquire(0,false);
        guard.report(report,"capabilities",27);
        check(kernel.calls==0&&system.calls==0&&report.getString("wakeLockBackend").equals("pending"));
        guard.acquire(Long.MAX_VALUE,true);
        guard.acquire(Long.MAX_VALUE,true);
        guard.release();guard.release();
        check(kernel.calls==1&&kernel.releases==1&&kernel.timeout==10000&&system.calls==0);

        kernel.denied=true;
        system.prepareMs=250;
        guard.acquire(now[0]+2000,false);
        guard.report(report,"capabilities",27);
        check(system.timeout==1750&&report.getInt("capabilities")==31&&report.getString("wakeLockBackend").equals("android"));
        guard.release();
        guard.acquire(Long.MAX_VALUE,true);guard.release();
        check(kernel.calls==2&&system.releases==2);
        system.prepareMs=0;system.denied=true;
        for(int i=0;i<6;i++){
            guard.acquire(Long.MAX_VALUE,true);
            int attempts=system.calls;
            guard.acquire(Long.MAX_VALUE,true);
            check(system.calls==attempts);
            now[0]+=1000L<<i;
        }
        guard.report(report,"capabilities",31);
        check(report.getInt("capabilities")==27&&report.getString("wakeLockBackend").equals("unavailable"));
        kernel.denied=false;
        now[0]+=RetryGate.HOUR;
        guard.acquire(Long.MAX_VALUE,false);
        check(kernel.calls==8);
        guard.acquire(Long.MAX_VALUE,true);
        kernel.broken=true;guard.release();
        system.denied=false;
        guard.acquire(Long.MAX_VALUE,true);guard.release();
        check(kernel.calls==9&&system.releases==3);
        system.denied=true;
        guard.acquire(Long.MAX_VALUE,true);
        check(kernel.calls==9);
    }

    private static void shutdown()throws Exception{
        Admin.requireShutdownReply(new JSONObject().put("ok",true));
        try{
            Admin.requireShutdownReply(new JSONObject().put("ok",false).put("error","stop failed"));
            throw new AssertionError("Rejected shutdown accepted");
        }catch(IOException expected){check("stop failed".equals(expected.getMessage()));}

        Admin.awaitShutdown(() -> {},new EOFException("shutdown reply missing"));
        for(IOException reply:new IOException[]{null,new IOException("shutdown rejected")}){
            IOException wait=reply==null?new IOException("wait failed"):new SocketTimeoutException("still running");
            try{
                Admin.awaitShutdown(() -> {throw wait;},reply);
                throw new AssertionError("wait failure swallowed");
            }catch(IOException failure){
                Throwable[] expected=reply==null?new Throwable[0]:new Throwable[]{reply};
                if(failure!=wait||!Arrays.equals(failure.getSuppressed(),expected))
                    throw new AssertionError("shutdown failure chain changed",failure);
            }
        }
    }

    static void reserveSoc()throws Exception{
        java.io.InputStream proc=new java.io.InputStream(){
            int calls;
            @Override public int read(){throw new AssertionError("single-byte proc read");}
            @Override public int read(byte[] b,int off,int size){
                if(++calls!=1||size<3)throw new AssertionError("segmented proc read");
                b[off]='1';b[off+1]=',';b[off+2]='1';
                return 3;
            }
        };
        check("1,1".equals(ReserveSoc.readPair(proc)));
        for(int count:new int[]{1,3}){
            java.nio.channels.WritableByteChannel output=new java.nio.channels.WritableByteChannel(){
                int calls;
                @Override public int write(java.nio.ByteBuffer b){
                    check(++calls==1&&b.remaining()==3);
                    check(b.get(0)=='1'&&b.get(1)==','&&b.get(2)=='1');
                    b.position(count);
                    return count;
                }
                @Override public boolean isOpen(){return true;}
                @Override public void close(){}
            };
            try{ReserveSoc.writePair(output,"1,1");check(count==3);}
            catch(IOException shortWrite){check(count==1);}
        }
        for(byte[] bytes:new byte[][]{new byte[0],new byte[64],"111".getBytes(java.nio.charset.StandardCharsets.US_ASCII)}){
            try{ReserveSoc.readPair(new java.io.ByteArrayInputStream(bytes));throw new AssertionError("invalid proc response");}
            catch(IOException expected){}
        }
        Path node=Files.createTempFile("acol-reserve",".txt");
        ReserveSoc controller=new ReserveSoc(node);
        try{
            Files.writeString(node,"3,3");
            check(controller.snapshot().getString("display").equals("3")&&controller.snapshot().getBoolean("editable"));
            controller.set("1");
            check("1,3".equals(Files.readString(node))&&"1".equals(controller.snapshot().getString("display")));
            for(String bad:new String[]{"6","1,1","1 1","01"}){
                try{controller.set(bad);throw new AssertionError("invalid input");}catch(IOException expected){}
                check(Files.readString(node).equals("1,3"));
            }
            controller.set("0");
            check(Files.readString(node).equals("0,3")&&controller.snapshot().getBoolean("editable")
                &&controller.snapshot().getBoolean("zeroVerified"));
            check(!new ReserveSoc(node).snapshot().getBoolean("editable"));
            Files.writeString(node,"0,0");
            check(controller.snapshot().getBoolean("zeroVerified"));
            controller.set("2");
            check(Files.readString(node).equals("2,0")&&!controller.snapshot().getBoolean("zeroVerified"));
            for(String pair:new String[]{"3,0","2,3"}){
                Files.writeString(node,pair);
                check(controller.snapshot().getBoolean("editable")&&controller.current().equals(pair.substring(0,1)));
                controller.set("1");
                check(Files.readString(node).equals("1"+pair.substring(1)));
            }
            for(String other:new String[]{"6,0","0,0","0,3","bad","1,1,1"}){
                Files.writeString(node,other);
                JSONObject state=controller.snapshot();
                check(!state.getBoolean("editable"));
                if(other.equals("0,0"))check("0".equals(state.getString("display")));
                else if(other.matches("[0-9],[0-9]"))check(other.substring(0,1).equals(state.getString("display")));
                else check(!state.has("display"));
                try{controller.set("2");throw new AssertionError("unsupported format");}catch(IOException expected){}
                check(Files.readString(node).equals(other));
            }
        }finally{Files.delete(node);}
        check(!controller.snapshot().has("display"));
    }

    private static void reserveLifecycle()throws Exception{
        Path node=Files.createTempFile("acol-reserve-lifecycle",".txt");
        Path root=Files.createTempDirectory("acol-reserve-dt");
        Path dt=root.resolve("oplus,reserve_chg_soc");
        java.util.concurrent.atomic.AtomicReference<String> state=new java.util.concurrent.atomic.AtomicReference<>("");
        java.util.concurrent.atomic.AtomicLong now=new java.util.concurrent.atomic.AtomicLong(100);
        java.util.function.Supplier<Integer> stock=()->ReserveSoc.stock(null,root);
        try{
            Files.write(dt,new byte[]{0,0,0,3});
            Files.writeString(node,"3,3");
            check(stock.get()==3);
            try(Closer a=new Closer(new AdvancedRestore(s->{throw new IllegalStateException("save failed");},
                    now::get,node,stock,"first-boot",null,null,null,"",()->{}))){
                try{a.restore.setReserveSoc("1");throw new AssertionError("wrote without rollback state");}
                catch(IllegalStateException expected){check(!a.restore.hasTargets()&&Files.readString(node).equals("3,3"));}
            }
            try(Closer a=new Closer(new AdvancedRestore(state::set,now::get,node,stock,"old-boot",null,null,null,"",()->{}))){
                AdvancedRestore r=a.restore;
                r.setEnabled(false);
                r.setReserveSoc("1");
                check(Files.readString(node).equals("1,3")&&new JSONObject(state.get()).getInt("reserveSoc")==1);
                check(r.hasTargets()&&!r.watchesPower()&&r.deadline()==Long.MAX_VALUE);
                Files.writeString(node,"3,3");
                r.screen(true);r.check(()->false);
                check(Files.readString(node).equals("3,3"));
            }
            try(Closer a=new Closer(new AdvancedRestore(state::set,now::get,node,stock,"new-boot",null,null,null,state.get(),()->{}))){
                check(a.restore.hasTargets()&&!a.restore.enabled()&&!a.restore.watchesPower()&&a.restore.deadline()==Long.MAX_VALUE);
                a.restore.setEnabled(true);
            }
            try(Closer a=new Closer(new AdvancedRestore(state::set,now::get,node,stock,"newer-boot",null,null,null,state.get(),()->{}))){
                AdvancedRestore r=a.restore;
                check(r.enabled()&&r.hasTargets()&&r.watchesPower()&&r.wakeDeadline()==now.get()+20_000);
                r.check(()->false);
                check(Files.readString(node).equals("3,3"));
                now.set(r.wakeDeadline());r.check(()->false);
                check(Files.readString(node).equals("1,3"));
                // Driver already matches: scheduled checks never rewrite it unnecessarily.
                java.nio.file.attribute.FileTime unchanged=java.nio.file.attribute.FileTime.fromMillis(1_000);
                Files.setLastModifiedTime(node,unchanged);
                unchanged=Files.getLastModifiedTime(node);
                r.observePower(false,now.get());r.observePower(true,now.get());
                check(r.wakeDeadline()==now.get()+10_000);
                now.set(r.wakeDeadline());r.check(()->false);
                check(Files.getLastModifiedTime(node).equals(unchanged));
                Files.writeString(node,"3,0");
                r.observePower(false,now.get());now.set(r.wakeDeadline());r.check(()->false);
                check(Files.readString(node).equals("1,0")&&r.hasTargets());
                Files.writeString(node,"4,4");
                r.screen(true);now.set(r.deadline());r.check(()->false);
                check(Files.readString(node).equals("1,4"));
                r.setReserveSoc("stock");
                check(Files.readString(node).equals("3,4")&&!r.hasTargets()&&!new JSONObject(state.get()).has("reserveSoc"));
                // Global reset does not change values the application never opted into restoring.
                Files.writeString(node,"4,4");r.reset();
                check(Files.readString(node).equals("4,4"));
                r.setReserveSoc("2");
                r.reset();
                check(Files.readString(node).equals("3,4")&&!r.watchesPower()&&!new JSONObject(state.get()).has("reserveSoc"));
                r.setReserveSoc("1");
                Files.write(dt,new byte[]{0,0,0,0});check(stock.get()==null);
                r.setReserveSoc("stock");
                check(Files.readString(node).equals("3,4")&&!r.hasTargets()&&!new JSONObject(state.get()).has("reserveSocOriginal"));
                Files.writeString(node,"5,5");
                r.setReserveSoc("1");
                r.setReserveSoc("2");
                check(new JSONObject(state.get()).getInt("reserveSocOriginal")==5);
            }
            try(Closer a=new Closer(new AdvancedRestore(state::set,now::get,node,stock,"next-boot",null,null,null,state.get(),()->{}))){
                AdvancedRestore r=a.restore;
                Files.writeString(node,"0,0");
                check(r.reset().contains("预留电量"));
                check(Files.readString(node).equals("0,0")&&!r.hasTargets()&&!new JSONObject(state.get()).has("reserveSoc"));
                check(new JSONObject(state.get()).getInt("reserveSocOriginal")==5);
            }
            try(Closer a=new Closer(new AdvancedRestore(state::set,now::get,node,stock,"next-boot",null,null,null,state.get(),()->{}))){
                AdvancedRestore r=a.restore;
                Files.writeString(node,"2,2");
                check(!r.reset().contains("预留电量")&&Files.readString(node).equals("5,2"));
                check(!new JSONObject(state.get()).has("reserveSocOriginal"));
                // The factory value takes precedence over a different pre-edit value.
                r.setReserveSoc("1");
                Files.write(dt,new byte[]{0,0,0,3});
                r.setReserveSoc("stock");
                check(Files.readString(node).equals("3,2"));
            }
            Files.delete(dt);
            Files.writeString(node,"1,1");
            try(Closer a=new Closer(new AdvancedRestore(state::set,now::get,node,stock,"legacy",null,null,null,"{\"reserveSoc\":1}",()->{}))){
                AdvancedRestore r=a.restore;
                r.setReserveSoc("2");
                check(r.reset().contains("预留电量")&&Files.readString(node).equals("2,1"));
                check(r.reset().contains("预留电量")&&!r.hasTargets());
                Files.write(dt,new byte[]{0,0,0,3});
                check(!r.reset().contains("预留电量")&&Files.readString(node).equals("3,1"));
            }
            for(String old:new String[]{"{\"enabled\":true}","{\"enabled\":true,\"reserveSoc\":0}","{\"enabled\":true,\"reserveSoc\":1.5}"}){
                try(Closer a=new Closer(new AdvancedRestore(state::set,now::get,node,stock,"last-boot",null,null,null,old,()->{}))){
                    check(!a.restore.hasTargets()&&!a.restore.watchesPower());
                }
            }
        }finally{Files.delete(node);Files.deleteIfExists(dt);Files.delete(root);}
    }

    private static void reserveZeroLifecycle()throws Exception{
        Path node=Files.createTempFile("acol-reserve-zero",".txt");
        java.util.concurrent.atomic.AtomicReference<String> state=new java.util.concurrent.atomic.AtomicReference<>("");
        java.util.concurrent.atomic.AtomicLong now=new java.util.concurrent.atomic.AtomicLong(100);
        try{
            Files.writeString(node,"3,3");
            try(Closer a=new Closer(new AdvancedRestore(state::set,now::get,node,()->3,"boot-a",null,null,null,"",()->{}))){
                a.restore.setReserveSoc("0");
                check(Files.readString(node).equals("0,3")&&new JSONObject(state.get()).getInt("reserveSoc")==0);
            }
            String saved=state.get();
            try(Closer a=new Closer(new AdvancedRestore(state::set,now::get,node,()->3,"boot-a",null,null,null,saved,()->{}))){
                check(a.restore.reserveSnapshot().getBoolean("editable"));
                Files.writeString(node,"3,0");
                check(a.restore.reserveSnapshot().getBoolean("editable")&&!a.restore.reserveSnapshot().getBoolean("zeroVerified"));
                Files.writeString(node,"0,0");
                check(!a.restore.reserveSnapshot().getBoolean("editable"));
            }
            try(Closer a=new Closer(new AdvancedRestore(state::set,now::get,node,()->3,"boot-b",null,null,null,saved,()->{}))){
                AdvancedRestore r=a.restore;
                check(r.hasTargets()&&!r.reserveSnapshot().getBoolean("editable"));
                try{r.setReserveSoc("2");throw new AssertionError("unverified 0 must stay read-only");}
                catch(IOException expected){check(Files.readString(node).equals("0,0"));}
                Files.writeString(node,"3,3");
                now.set(r.wakeDeadline());r.check(()->false);
                check(Files.readString(node).equals("0,3")&&r.reserveSnapshot().getBoolean("editable"));
                r.setReserveSoc("stock");
                check(Files.readString(node).equals("3,3")&&!r.hasTargets());
            }
        }finally{Files.delete(node);}
    }

    private static void reserveBatterySmooth()throws Exception{
        Path root=Files.createTempDirectory("acol-reserve-bs"),node=root.resolve("reserve");
        Path battery=Files.createDirectory(root.resolve("silicon_1"));
        String name="oplus_spec,smooth_strategy_name";
        Path common=root.resolve(name),specific=battery.resolve(name);
        java.util.concurrent.atomic.AtomicReference<String> state=new java.util.concurrent.atomic.AtomicReference<>("");
        try{
            Files.writeString(node,"3,0");
            Files.writeString(specific,"bs\0");
            check(ReserveSoc.usesBs("silicon_1",root.resolve("missing"),root));
            check(!ReserveSoc.usesBs("silicon_2",root));
            ReserveSoc control=new ReserveSoc(node,root);
            check(!control.snapshot("silicon_1",true).getBoolean("editable"));
            check(!control.snapshot("silicon_1",false).getBoolean("editable"));
            check(control.snapshot("silicon_2",false).getBoolean("editable"));
            Files.writeString(common,"bs\0");
            Files.writeString(specific,"other\0");
            check(!ReserveSoc.usesBs("silicon_1",root));
            check(ReserveSoc.usesBs("silicon_2",root));
            String saved=new JSONObject().put("reserveSoc",1).put("reserveSocOriginal",3)
                .put("boot","old").put("appVersionCode",1).toString();
            try(Closer a=new Closer(new AdvancedRestore(state::set,()->100L,node,()->4,"boot",null,null,null,saved,()->{},root))){
                AdvancedRestore restore=a.restore;
                JSONObject reading=restore.reserveSnapshot();
                check(reading.getString("display").equals("3")&&!reading.getBoolean("editable"));
                check(!restore.hasTargets()&&!restore.watchesPower());
                try{restore.setReserveSoc("1");throw new AssertionError("bs manual write");}
                catch(IOException expected){check(Files.readString(node).equals("3,0"));}
                Files.writeString(node,"3,1");
                restore.restoreUpgradeDefaults(2,true);
                check(Files.readString(node).equals("3,1"));
                check(!restore.reset().contains("预留电量")&&Files.readString(node).equals("3,1"));
                check(!new JSONObject(state.get()).has("reserveSoc"));
            }
        }finally{
            Files.deleteIfExists(node);Files.deleteIfExists(common);Files.deleteIfExists(specific);
            Files.delete(battery);Files.delete(root);
        }
    }

    private static void reserveUpgrade()throws Exception{
        Path root=Files.createTempDirectory("acol-reserve-upgrade");
        Path node=root.resolve("reserve"),dt=root.resolve("oplus,reserve_dis_soc");
        java.util.concurrent.atomic.AtomicReference<String> state=new java.util.concurrent.atomic.AtomicReference<>("");
        JSONObject legacy=new JSONObject().put("boot","boot-a").put("appVersionCode",1)
            .put("reserveSoc",1).put("reserveSocOriginal",3).put("enabled",false)
            .put("votes",new JSONObject().put("FV_MIN",4520))
            .put("upgradePending",new org.json.JSONArray().put("FV_MIN"));
        try{
            Files.write(dt,new byte[]{0,0,0,0});
            check(ReserveSoc.stockValue(true,null,root)==0&&ReserveSoc.stock(null,root)==null);
            Files.write(dt,new byte[]{0,0,0,6});
            check(ReserveSoc.stockValue(true,null,root)==null);
            // A temporarily missing proc node must not consume the one-time migration.
            try(Closer a=new Closer(new AdvancedRestore(state::set,()->100L,node,()->4,"boot-a",null,null,null,legacy.toString(),()->{}))){
                a.restore.restoreUpgradeDefaults(2,true);
                JSONObject migrated=new JSONObject(state.get());
                check(migrated.has("legacyReserveSecond"));
                check(migrated.getJSONObject("votes").getInt("FV_MIN")==4520&&!migrated.has("upgradePending"));
            }
            Files.writeString(node,"2,1");
            try(Closer a=new Closer(new AdvancedRestore(state::set,()->100L,node,()->4,"boot-a",null,null,null,state.get(),()->{}))){
                a.restore.restoreUpgradeDefaults(2,false);
                check(Files.readString(node).equals("2,3"));
                JSONObject saved=new JSONObject(state.get());
                check(saved.getInt("reserveSoc")==1&&!saved.has("legacyReserveSecond"));
            }
            Files.writeString(node,"1,1");
            try(Closer a=new Closer(new AdvancedRestore(state::set,()->100L,node,()->4,"boot-a",null,null,null,state.get(),()->{}))){
                a.restore.restoreUpgradeDefaults(3,true);
                check(Files.readString(node).equals("1,1"));
            }
            Files.writeString(node,"1,4");
            try(Closer a=new Closer(new AdvancedRestore(state::set,()->100L,node,()->4,"boot-a",null,null,null,legacy.toString(),()->{}))){
                a.restore.restoreUpgradeDefaults(2,true);
                check(Files.readString(node).equals("1,4"));
            }
            legacy.put("reserveSoc",0).put("reserveZeroTarget",true).put("reserveZeroVerified",true);
            Files.writeString(node,"0,0");
            try(Closer a=new Closer(new AdvancedRestore(state::set,()->100L,node,()->4,"boot-a",null,null,null,legacy.toString(),()->{}))){
                a.restore.restoreUpgradeDefaults(2,true);
                check(Files.readString(node).equals("0,3")&&a.restore.reserveSnapshot().getBoolean("editable"));
            }
        }finally{Files.deleteIfExists(node);Files.deleteIfExists(dt);Files.delete(root);}
    }

    private static final class Closer implements AutoCloseable{
        final AdvancedRestore restore;
        Closer(AdvancedRestore restore){this.restore=restore;}
        public void close(){restore.close();}
    }

    public static void main(String[] args)throws Exception{
        reserveSoc();
        reserveLifecycle();
        reserveZeroLifecycle();
        reserveBatterySmooth();
        reserveUpgrade();
        shutdown();
        gameScreenOff();
        samplerWakeLock();
        waitFailures();
        firstDischargeDelay();
        persistentPowerDisplay();
        accelerationAccess();
        accelerationConfiguration();
        bridgeRouting();
        parallelRecording();
        voocSetting();
        pd20w();
        System.out.println("DaemonBridge: shutdown, command routing, record isolation and ordinary acceleration passed");
    }
}
