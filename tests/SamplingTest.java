package cn.astriafr.acobattery.daemon;

import java.util.concurrent.atomic.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import cn.astriafr.acobattery.daemon.BatteryService.BatteryInfoUse;

public final class SamplingTest {
    static void check(boolean value){if(!value)throw new AssertionError();}
    static Core.Reading tail(long elapsed){
        Core.Reading r=new Core.Reading();r.elapsed=elapsed;r.rm=5000;r.pct=100;
        r.online=true;Core.applyTail(r,4450,1,1);r.current=-20;r.vmin=r.vmax=4399;r.temp=30;return r;
    }

    static void reuseGameCharge(){
        Core.Reading game=tail(2000),last=tail(1500);
        check(Core.canReuseGameCharge(game,last,2000)&&Core.canReuseGameCharge(game,last,2500));
        check(!Core.canReuseGameCharge(game,last,2501)&&!Core.canReuseGameCharge(game,last,1999));
        check(!Core.canReuseGameCharge(game,game,2200)&&!Core.canReuseGameCharge(game,tail(2050),2200));
        game.gamePartial=true;check(!Core.canReuseGameCharge(game,last,2200));game.gamePartial=false;
        game.online=false;check(!Core.canReuseGameCharge(game,last,2200));
        game.online=true;game.onlineKnown=false;check(!Core.canReuseGameCharge(game,last,2200));
        game.onlineKnown=true;game.error="电流读取失败";check(!Core.canReuseGameCharge(game,last,2200));
        game.error="";game.rm=Double.NaN;check(!Core.canReuseGameCharge(game,last,2200));
        check(!Core.canReuseGameCharge(null,last,2200));
    }

    static void chargeTail(){
        Core.Sampling sampling=new Core.Sampling();
        for(int seconds:new int[]{1,10}){
            long step=seconds*1000L;
            sampling.chargeMs=step;check(sampling.interval(1)==step);
            sampling.sampled(1,500);check(sampling.next==500+step);
            Core.FullGate gate=new Core.FullGate();
            for(long t=0;t<=60000;t+=step)check(gate.update(tail(t),step)==(t==60000));
            check(gate.progress(60000)==1);
        }
        Core.FullGate gate=new Core.FullGate();
        for(long t=0;t<=50000;t+=10000)check(!gate.update(tail(t),10000));
        check(!gate.update(tail(70000),10000)&&gate.progress(70000)==0);

        Core.FullGate changing=new Core.FullGate();
        for(long t=0;t<=30000;t+=2000)check(!changing.update(tail(t),2000));
        check(changing.progress(30000)==.5);
        for(long t=40000;t<60000;t+=10000)check(!changing.update(tail(t),10000));
        check(changing.update(tail(60000),10000));

        for(double[] missing:new double[][]{{Double.NaN,1,1},{4450,Double.NaN,1},{4450,1,Double.NaN},{4450,2,1},{4450,1,-1}}){
            Core.FullGate limited=new Core.FullGate();Core.Reading r=tail(0);
            Core.applyTail(r,missing[0],missing[1],missing[2]);check(r.valid());
            for(long t=0;t<=600000;t+=10000){r.elapsed=t;check(!limited.update(r,10000));}
            for(long t=610000;t<=670000;t+=10000){r=tail(t);check(limited.update(r,10000)==(t==670000));}
        }
        Core.Reading notFull=tail(0);Core.applyTail(notFull,4450,0,0);
        check(!new Core.FullGate().update(notFull));
    }

    static void screenFallback(){
        Core.Sampling sampling=new Core.Sampling();sampling.screenOnMs=180000;sampling.screenOffMs=900000;
        AtomicReference<Boolean> power=new AtomicReference<>(false),display=new AtomicReference<>(true);
        AtomicBoolean denied=new AtomicBoolean();AtomicInteger displayReads=new AtomicInteger(),failures=new AtomicInteger();
        ScreenState state=new ScreenState(sampling,()->{if(denied.get())throw new SecurityException();return power.get();},()->{displayReads.incrementAndGet();return display.get();},error->failures.incrementAndGet());
        check(!state.refresh(100,true)&&state.known&&!sampling.interactive&&displayReads.get()==0&&!sampling.takeScreenSample());
        check(state.quietAt(false)==0&&state.quietAt(true)==Long.MAX_VALUE);
        check(!state.needsPoll(100,state.quietAt(false)));
        check(sampling.interval(0)==900000&&!state.refresh(5100,false)&&state.changedAt==100);
        denied.set(true);check(state.refresh(10100,false)&&sampling.interactive&&sampling.takeScreenSample());
        check(state.quietAt(false)==Long.MAX_VALUE);
        check(sampling.next==10100&&sampling.interval(0)==180000&&state.source.equals("display")&&failures.get()==1);
        check(state.accept(false,15100,false,"broadcast")&&!sampling.interactive);sampling.takeScreenSample();
        long offAt=state.changedAt;
        check(!state.accept(false,20100,false,"broadcast")&&state.changedAt==offAt);
        check(state.quietAt(false)==75100&&state.quietAt(true)==Long.MAX_VALUE&&state.quietAt(false)==75100);
        display.set(null);check(!state.refresh(25100,false)&&!state.available&&state.known&&!sampling.interactive&&state.changedAt==offAt&&!sampling.takeScreenSample());
        denied.set(false);power.set(false);check(!state.refresh(30100,false)&&state.available&&state.changedAt==offAt);
        sampling.fastMs=10000;
        check(state.needsPoll(35100,state.quietAt(false)));
        check(!state.needsPoll(offAt+600000,state.quietAt(false))&&state.needsPoll(offAt+600000,state.quietAt(true)));
        long quiet=state.quietAt(false),sample=offAt+1800000;
        check(ScreenState.allowedDeadline(30000,20000,quiet,sample)==30000);
        check(ScreenState.allowedDeadline(100000,30000,quiet,sample)==sample);
        check(ScreenState.allowedDeadline(30000,100000,quiet,sample)==sample);
        check(ScreenState.allowedDeadline(30000,100000,quiet,Long.MAX_VALUE)==Long.MAX_VALUE);
        check(ScreenState.allowedDeadline(100000,100000,state.quietAt(true),sample)==100000);
        check(state.accept(true,offAt+600000,false,"broadcast")&&sampling.interactive&&sampling.next==offAt+600000);
        check(state.needsPoll(offAt+600000,state.quietAt(false)));
        Core.Sampling unknownSampling=new Core.Sampling();ScreenState unknown=new ScreenState(unknownSampling,()->null,()->null,error->{});
        check(!unknown.refresh(0,true)&&!unknown.known&&unknown.accept(true,5000,false,"broadcast")&&unknownSampling.takeScreenSample()&&unknownSampling.next==5000);
    }

    static void missedScreenOn(){
        Core.Sampling sampling=new Core.Sampling();
        AtomicReference<Boolean> power=new AtomicReference<>(true),display=new AtomicReference<>(true);
        AtomicInteger reads=new AtomicInteger();
        ScreenState state=new ScreenState(sampling,()->{reads.incrementAndGet();return power.get();},display::get,e->{});
        state.refresh(0,true);
        power.set(false);display.set(false);
        check(state.refresh(1000,false)&&sampling.takeScreenSample());
        sampling.sampled(0,1000);
        long due=sampling.next;
        check(!state.recoverWake(90000)&&!sampling.takeScreenSample());
        check(state.changedAt==1000&&sampling.next==due&&!state.needsPoll(90000,state.quietAt(false)));

        // The display event alone must resume sampling even after the quiet cutoff.
        power.set(true);display.set(true);
        check(state.recoverWake(100000)&&sampling.interactive&&sampling.next==100000);
        check(state.quietAt(false)==Long.MAX_VALUE&&sampling.takeScreenSample());
        check(!state.accept(true,101000,false,"broadcast")&&!sampling.takeScreenSample());
        int before=reads.get();
        check(!state.recoverWake(102000)&&reads.get()==before&&state.changedAt==100000);

        // Neither listener delivered the wake. Recheck during an existing sample
        // or foreground connection, including when only the display is available.
        check(state.accept(false,110000,false,"broadcast")&&sampling.takeScreenSample());
        power.set(null);display.set(null);
        check(!state.recoverWake(200000)&&!sampling.interactive&&state.changedAt==110000);
        display.set(false);
        check(!state.recoverWake(210000)&&!sampling.takeScreenSample());
        display.set(true);
        check(state.recoverWake(220000)&&state.source.equals("display")&&sampling.takeScreenSample());
        check(sampling.interactive&&sampling.next==220000&&state.changedAt==220000);
    }

    static Core.Reading electrical(long elapsed){
        Core.Reading r=new Core.Reading();r.elapsed=elapsed;r.online=true;
        r.cellCount=2;r.vmin=4390;r.vmax=4430;r.current=-24;return r;
    }

    static void electricalTail(){
        for(int seconds:new int[]{1,10}){
            Core.FullGate gate=new Core.FullGate();long step=seconds*1000L;
            for(long t=0;t<=120000;t+=step)check(gate.update(electrical(t),step)==(t==120000));
            check(gate.deadline()==180000);
        }
        Core.Reading r=electrical(0);check(!r.valid()&&Core.FullGate.electricalCandidate(r));
        r.vmax=4408;check(!Core.FullGate.electricalCandidate(r));
        r.vmax=4410;check(Core.FullGate.electricalCandidate(r));
        r.vmax=4430;
        for(double current:new double[]{-100.001,Double.NaN,Double.POSITIVE_INFINITY,Double.NEGATIVE_INFINITY}){r.current=current;check(!Core.FullGate.electricalCandidate(r));}
        for(double current:new double[]{-100,-99.999,0,500}){r.current=current;check(Core.FullGate.electricalCandidate(r));}
        r.cellCount=0;check(!Core.FullGate.electricalCandidate(r));
        r.cellCount=1;r.vmin=4400;r.current=-200.001;check(!Core.FullGate.electricalCandidate(r));
        r.current=-200;check(Core.FullGate.electricalCandidate(r));
        r.online=false;check(!Core.FullGate.electricalCandidate(r));
        r.online=true;r.onlineKnown=false;check(!Core.FullGate.electricalCandidate(r));

        Core.FullGate gate=new Core.FullGate();
        for(long t=0;t<=50000;t+=10000)check(!gate.update(electrical(t),10000));
        check(!gate.update(electrical(70000),10000)&&gate.progress(70000)==0);
        for(long t=80000;t<=190000;t+=10000)check(gate.update(electrical(t),10000)==(t==190000));
        r=electrical(200000);r.online=false;check(gate.update(r,10000)&&gate.progress(200000)==1);

        gate=new Core.FullGate();
        for(long t=0;t<=50000;t+=10000)check(!gate.update(tail(t),10000));
        for(long t=60000;t<=180000;t+=10000)check(gate.update(electrical(t),10000)==(t==180000));

        gate=new Core.FullGate();
        for(long t=0;t<=120000;t+=10000){
            r=electrical(t);if(t==20000)Core.applyTail(r,4490,0,1);
            check(gate.update(r,10000)==(t==120000));
            if(t==60000)check(gate.progress(t)==.5);
        }
        gate.interrupt();check(gate.progress(130000)==1);
        r=electrical(140000);r.current=-2500;r.vmax=4200;
        check(gate.update(r,10000)&&!gate.complete(179999)&&gate.complete(180000));
        gate.reset();check(gate.progress(180000)==0);
        check(!gate.update(electrical(300000),10000)&&!gate.update(electrical(290000),10000)&&gate.progress(290000)==0);

        for(int cells:new int[]{1,2}){
            for(double charging:new double[]{200.001,200,-500}){
                gate=new Core.FullGate();r=tail(0);r.cellCount=cells;r.current=-charging/cells;
                for(long t=0;t<=60000;t+=10000){
                    r.elapsed=t;check(gate.update(r,10000)==(charging<=200&&t==60000));
                }
                if(charging<=200)check(!gate.complete(119999)&&gate.complete(120000));
            }
        }
    }

    static void resumeAfterTail(){
        RecordTrack track=new RecordTrack(false);track.state=1;track.sampling.next=190000;
        track.fullGate.confirm(60000);
        check(track.sampleDeadline()==120000&&track.wakeDeadline()==120000);
        check(!track.sampleDue(false,119999)&&track.sampleDue(false,120000));
        track.clearSession();check(!track.fullGate.confirmed()&&track.sampleDeadline()==190000);
        Core.FullGate gate=new Core.FullGate();
        Core.Reading r=electrical(0);r.cellCount=1;r.current=-200;check(!gate.resumedCharging(r));
        r.elapsed=15000;check(!gate.resumedCharging(r));
        r.elapsed=16000;r.current=-200.001;check(!gate.resumedCharging(r));
        r.elapsed=30000;r.current=Double.NaN;check(!gate.resumedCharging(r));
        r.elapsed=45000;r.current=-200.001;check(!gate.resumedCharging(r));
        r.elapsed=90000;check(!gate.resumedCharging(r));
        r.elapsed=104999;check(!gate.resumedCharging(r));
        r.elapsed=105000;check(gate.resumedCharging(r));

        gate.interrupt();r.cellCount=2;
        r.elapsed=120000;r.current=-100;check(!gate.resumedCharging(r));
        r.elapsed=135000;r.current=500;check(!gate.resumedCharging(r));
        r.elapsed=150000;r.current=-100.001;r.full=true;check(!gate.resumedCharging(r));
        r.elapsed=165000;r.full=false;check(!gate.resumedCharging(r));
        r.elapsed=180000;r.online=false;check(!gate.resumedCharging(r));
        r.elapsed=195000;r.online=true;check(!gate.resumedCharging(r));
        r.elapsed=210000;check(gate.resumedCharging(r));
    }

    static void legacyCapacity()throws Exception{
        var table=java.util.List.of(new int[]{3000,800,3},new int[]{3150,1000,7});
        var info=new org.json.JSONObject().put("cutoffMv",3150).put("designCapacity",6500)
            .put("fcc",6304).put("soh",99).put("battFcc",5900).put("battSoh",95);
        var calculated=BatteryService.legacyCapacity(info,table);
        check(calculated.getDouble("rawSoh")==93&&calculated.getInt("rawFcc")==5374);
        check(info.getInt("battFcc")==5900&&info.getInt("battSoh")==95);
        info.put("fcc",6500);
        var capped=BatteryService.legacyCapacity(info,table);
        check(capped.isNull("rawFcc")&&capped.getInt("rawFccAbove")==5569);
        info.put("fcc",5728).put("cutoffMv",2850).put("noCompensation",true)
            .put("coefficients",new org.json.JSONArray().put(new org.json.JSONObject()
                .put("cutoffMv",3000).put("fccOffset",800).put("sohOffset",3)));
        var plain=BatteryService.legacyCapacity(info,table);
        check(plain.getInt("fccAbove")==5728&&plain.isNull("rawFcc")&&plain.isNull("rawSoh"));
        info.put("soh",68).put("compensationFloorConfirmed",true).put("compensationCutoffMv",3000).put("noCompensation",false);
        var floor=BatteryService.legacyCapacity(info,table);
        check(floor.getDouble("rawSoh")==66.5&&floor.getInt("rawFcc")==5196);
        check(BatteryService.legacyCapacity(info,java.util.List.of()).length()==0);
    }

    static void batteryLogCapacity()throws Exception{
        var service=new BatteryService(null);
        var log=ChargingLog.sample(null,"/",path->path.endsWith("_head")?
            ",fcc_ma,batt_soh,batt_rm,batt_fcc,batt_qmax":",300,93,2200,5374,5999").data();
        var dashboard=service.batteryInfo(BatteryInfoUse.DASHBOARD,false,Double.NaN,log);
        check(dashboard.getInt("battFcc")==5374&&dashboard.getInt("qmax")==5999);
        check(!dashboard.has("coefficients")&&!dashboard.has("serial")&&!dashboard.has("legacyCapacity"));
        var more=service.batteryInfo(BatteryInfoUse.MORE,false,Double.NaN,log);
        check(more.has("coefficients")&&more.has("serial")&&more.has("legacyCapacity"));
        check(!more.has("rawSoh")&&!more.has("rawFcc")&&!more.has("qmax"));
        var direct=service.batteryInfo(BatteryInfoUse.HISTORY,false,Double.NaN,log);
        check(!direct.has("legacyCapacity")&&!direct.has("serial"));
        check(direct.getInt("battFcc")==5374&&direct.getInt("battSoh")==93&&direct.isNull("rawFccAbove"));
        check(!direct.has("qmax"));
        log.remove("batt_fcc");
        var partial=service.batteryInfo(BatteryInfoUse.HISTORY,false,Double.NaN,log);
        check(partial.isNull("battFcc")&&partial.getDouble("rawSoh")==93);
        for(String invalid:new String[]{"0","-1","","null","NaN","2147483648"}){
            log.put("batt_fcc",invalid);log.put("batt_soh","101");
            var bad=service.batteryInfo(BatteryInfoUse.HISTORY,false,Double.NaN,log);
            check(bad.isNull("battFcc")&&bad.isNull("battSoh"));
        }
        log.remove("batt_soh");log.put("batt_fcc","5828");
        check(service.batteryInfo(BatteryInfoUse.DASHBOARD,false,Double.NaN,log).getInt("battFcc")==5828);
    }
    static void gaugeFccRound()throws Exception{
        var log=new java.util.HashMap<String,String>();
        log.put("ui_soc","91");
        check(BatteryService.gaugeSoc("",log)==-1);
        log.put("batt_soc","42");log.put("batt_rm","2520");
        check(BatteryService.gaugeSoc("40",log)==40&&BatteryService.gaugeSoc("101",log)==42);
        check(BatteryService.gaugeSoc("0",log)==0&&BatteryService.gaugeSoc("100",log)==100);
        check(BatteryService.gaugeRm(Double.NaN,log)==2520&&BatteryService.gaugeRm(2600,log)==2600);
        check(GaugeFcc.estimate(960,16)==null&&GaugeFcc.estimate(1020,17).mah==6000);
        check(GaugeFcc.estimate(0,50)==null&&GaugeFcc.estimate(5900,101)==null);
        var saved=new AtomicReference<String>();
        var round=new GaugeFcc("boot","",saved::set);
        check(round.foreground(0,0,0,false)==null);
        var first=round.foreground(1,2520,42,false);
        check(first.mah==6000&&Math.abs(first.errorPct()-50.0/42)<1e-8);
        check(round.foreground(2,1300,20,false)==first);
        check(round.foreground(3,4800,80,false).mah==6000);
        check(round.foreground(4,3800,69,true).mah==6000);
        check(round.foreground(5,4270,70,true).mah==6100);
        check(round.foreground(6,4340,70,true).mah==6100);
        check(round.foreground(7,4402,71,true).mah==6200);
        check(round.foreground(8,4402,71,false).mah==6000);
        check(!round.unplug(0,75)&&!round.unplug(1,25)&&round.deadline()==Long.MAX_VALUE);
        check(round.unplug(1000,76)&&!round.unplug(2000,76)&&round.deadline()==31000);
        var restore=new GaugeFcc("boot",saved.get(),saved::set);
        check(restore.deadline()==31000&&restore.cached().mah==6000);
        check(new GaugeFcc("other",saved.get(),saved::set).deadline()==Long.MAX_VALUE);
        restore.reconnect();
        check(restore.deadline()==Long.MAX_VALUE&&restore.cached().mah==6000);
        var offline=new PowerInputs.Result(false,false);
        check(restore.unplug(2000,100));
        restore.settle(31999,offline,()->{throw new AssertionError();});
        restore.settle(32000,offline,()->GaugeFcc.estimate(6400,100));
        restore.settle(32001,offline,()->{throw new AssertionError();});
        restore=new GaugeFcc("boot",saved.get(),saved::set);
        check(restore.foreground(32001,6410,100,false).mah==6400);
        check(restore.foreground(32002,6420,100,true).mah==6400);
        var falling=new GaugeFcc("boot",saved.get(),ignored->{});
        check(falling.foreground(32003,6237,99,false).mah==6300);
        check(falling.foreground(32004,6240,99,false).mah==6300&&falling.cached().mah==6300);
        check(restore.foreground(32002,4500,75,false).mah==6400);
        check(restore.foreground(32003,5500,89,false).mah==6400);
        check(restore.foreground(32004,0,90,false).mah==6400);
        check(restore.foreground(32005,5580,90,false).mah==6200);
        check(restore.foreground(32006,5600,90,false).mah==6200);
        restore=new GaugeFcc("boot",saved.get(),saved::set);
        check(restore.foreground(32007,5700,90,false).mah==6200);
        check(restore.foreground(32008,6300,100,false).mah==6300);
        check(restore.foreground(32009,6400,100,false).mah==6300);
        check(restore.foreground(32010,6076,98,false).mah==6200);
        check(restore.foreground(32011,4600,80,false).mah==6300);
        check(restore.unplug(33000,80));
        restore.settle(63000,new PowerInputs.Result(true,false),()->{throw new AssertionError();});
        check(restore.cached().mah==6300);
        check(restore.unplug(64000,76));
        restore.settle(94000,offline,()->GaugeFcc.estimate(4500,75));
        check(restore.cached().mah==6000&&restore.cached().soc==75);
        check(restore.foreground(93999,5580,90,true).mah==6000);
        var service=new BatteryService(null,restore);
        var info=service.batteryInfo(BatteryInfoUse.DASHBOARD,false,Double.NaN,log);
        check(info.getInt("estimatedFcc")==6000&&info.isNull("battFcc"));
        var live=new Core.Reading();live.elapsed=94001;live.rmSource="android";live.rm=8888;
        log.put("prop_status","1");log.put("batt_soc","70");log.put("batt_rm","4340");
        service.foregroundFcc(info,log,live,ChargingLog.isCharging(log));
        check(info.getInt("gaugeSoc")==70&&info.getInt("estimatedFcc")==6200&&restore.cached().mah==6000);
        log.put("batt_fcc","6100");
        info=service.batteryInfo(BatteryInfoUse.DASHBOARD,false,Double.NaN,log);
        live.rm=4100;
        service.foregroundFcc(info,log,live,true);
        check(info.getInt("battFcc")==6100&&info.isNull("estimatedFcc")&&!info.has("gaugeSoc"));
        live.rm=Double.NaN;
        service.foregroundFcc(info,log,live,true);
        check(info.getInt("gaugeSoc")==70&&info.isNull("estimatedFcc"));
        check(restore.unplug(95000,95));
        restore.settle(125000,offline,()->null);
        check(new GaugeFcc("boot",saved.get(),saved::set).cached()==null);
    }
    static void optionalChargingLog(){
        Core.Reading r=new Core.Reading();r.online=false;
        check(ChargingLog.apply(r,null,"/vendor/",path->{throw new AssertionError("Read while unplugged");})==null);
        r.online=true;r.onlineKnown=false;
        check(ChargingLog.apply(r,null,"/vendor/",path->{throw new AssertionError("Read while power is unknown");})==null);
        r.onlineKnown=true;r.temp=30;AtomicInteger headerReads=new AtomicInteger();
        ChargingLog.Reader reader=path->{
            if(path.endsWith("battery_log_head")){headerReads.incrementAndGet();return ",fv_mv,batt_full,mmi_chg,batt_temp";}
            if(path.endsWith("battery_log_content"))return ",4490,1,1,367";
            throw new AssertionError("Unexpected tail interface: "+path);
        };
        String[] header=ChargingLog.apply(r,null,"/vendor/",reader);
        check(r.full&&r.enabled&&r.vendorLogRead&&r.fv==4490&&headerReads.get()==1);
        ChargingLog.apply(r,header,"/vendor/",reader);check(headerReads.get()==1);
        Core.Reading unplugged=new Core.Reading();unplugged.temp=30;unplugged.tempSource="bcc";
        for(String invalid:new String[]{"","bad","2550"}){
            ChargingLog.Sample sample=ChargingLog.sample(header,"/vendor/",path->",4490,1,1,"+invalid);
            Core.preferBatteryLogTemperature(unplugged,sample.temperature());
            check(unplugged.temp==30&&unplugged.tempSource.equals("bcc"));
        }
        ChargingLog.Sample sample=ChargingLog.sample(header,"/vendor/",reader);
        Core.preferBatteryLogTemperature(unplugged,sample.temperature());
        sample.applyCharging(unplugged);
        check(unplugged.temp==36.7&&unplugged.tempSource.equals("batt_temp")&&!unplugged.full&&!unplugged.vendorLogRead);
        Core.preferBatteryLogTemperature(r,sample.temperature());
        check(r.temp==36.7&&r.tempSource.equals("batt_temp")&&r.full&&r.vendorLogRead);
        ChargingLog.apply(r,new String[]{"stale"},"/vendor/",reader);check(r.full&&headerReads.get()==2);
        r=electrical(0);ChargingLog.apply(r,null,"/vendor/",path->{throw new java.io.IOException("missing vendor interface");});
        check(!r.full&&!r.enabled&&!r.vendorLogRead&&!Core.finite(r.fv)&&r.error.isEmpty());
        // A usable protocol does not depend on tail detection or acceleration.
        ChargingLog.Sample charging=ChargingLog.sample(null,"/vendor/",path->
            path.endsWith("_head")?"batt_temp, charge_type":"380, 14");
        charging.applyCharging(r);
        check("SUPERVOOC".equals(r.chargingProtocol)&&!r.vendorLogRead);
        r.online=false;charging.applyCharging(r);check(r.chargingProtocol==null);
        r.online=true;r.onlineKnown=false;charging.applyCharging(r);check(r.chargingProtocol==null);
        r.onlineKnown=true;
        for(String type:new String[]{"0","-1","16","bad",""}){
            ChargingLog.sample(null,"/vendor/",path->path.endsWith("_head")?"charge_type":type).applyCharging(r);
            check(r.chargingProtocol==null);
        }
        ChargingLog.sample(null,"/vendor/",path->path.endsWith("_head")?
            "charge_type,wired_online,wired_vbus_mv,mmi_chg":"0,1,5020,0").applyCharging(r);
        check(r.chargingProtocol==null&&r.wiredVbusMv==5020&&r.chargePaused);
        ChargingLog.sample(null,"/vendor/",path->path.endsWith("_head")?
            "charge_type,wired_online,wired_vbus_mv,mmi_chg":"0,0,5020,1").applyCharging(r);
        check(!Core.finite(r.wiredVbusMv)&&!r.chargePaused);
    }

    private static void removeFixture(Path root)throws java.io.IOException{
        try(var files=Files.walk(root)){
            for(Path file:files.sorted(java.util.Comparator.reverseOrder()).toArray(Path[]::new))Files.delete(file);
        }
    }

    static void powerInputFallback()throws Exception{
        Path root=Files.createTempDirectory("power-input-test-");
        try{
            Path usb=Files.createDirectory(root.resolve("usb")),node=usb.resolve("online");
            Files.write(node,"0".getBytes(StandardCharsets.UTF_8));
            PowerInputs inputs=new PowerInputs(root.toFile(),path->{try{return new String(Files.readAllBytes(Paths.get(path)),StandardCharsets.UTF_8).trim();}catch(Exception ignored){return "";}});
            AtomicInteger calls=new AtomicInteger();
            PowerInputs.Result normal=inputs.online(()->{calls.incrementAndGet();return true;});
            check(!normal.online&&!normal.systemFallback&&calls.get()==0);
            Files.write(node,"1".getBytes(StandardCharsets.UTF_8));normal=inputs.online(()->{calls.incrementAndGet();return false;});
            check(normal.online&&!normal.systemFallback&&calls.get()==0);
            Files.write(node,"unknown".getBytes(StandardCharsets.UTF_8));
            check(!inputs.allOffline());
            PowerInputs.Result fallback=inputs.online(()->{calls.incrementAndGet();return true;});check(fallback.online&&fallback.systemFallback);
            fallback=inputs.online(()->false);check(!fallback.online&&fallback.systemFallback);
            check(!inputs.online(()->null).known);
            Files.write(node,"2".getBytes(StandardCharsets.UTF_8));normal=inputs.online(()->{throw new AssertionError("PPS fell back");});check(normal.known&&normal.online&&!normal.systemFallback);
            check(!inputs.allOffline());
            Files.write(node,"3".getBytes(StandardCharsets.UTF_8));check(!inputs.online(()->null).known);
            PowerInputs.Result unknown=inputs.resolve(()->{throw new SecurityException("denied");});check(!unknown.known&&unknown.diagnostics.contains("denied"));
            Path wireless=Files.createDirectory(root.resolve("wireless"));Files.write(wireless.resolve("scope"),"Device".getBytes(StandardCharsets.UTF_8));Files.write(wireless.resolve("online"),"1".getBytes(StandardCharsets.UTF_8));inputs.invalidate();
            Files.write(node,"0".getBytes(StandardCharsets.UTF_8));check(!inputs.online(()->true).online);
            check(inputs.allOffline());
            Files.delete(node);fallback=inputs.online(()->true);check(fallback.online&&fallback.systemFallback);
            check(!inputs.allOffline());
        }finally{removeFixture(root);}
    }

    static void systemPowerFallback()throws Exception{
        String off="AC powered: false\nUSB powered: false\nWireless powered: false\n";
        check(Boolean.FALSE.equals(SystemPower.dump(off)));
        check(Boolean.TRUE.equals(SystemPower.dump(off+"Dock powered: true\n")));
        check(Boolean.TRUE.equals(SystemPower.dump(off.replace("USB powered: false","USB powered: true"))));
        for(String bad:new String[]{"","USB powered: false",off+"USB powered: true",off+"Dock powered: unknown",off+"DUMP TIMEOUT"})check(SystemPower.dump(bad)==null);
        for(String raw:new String[]{"0","1","15"})check(SystemPower.plugged(raw)!=null);
        for(String raw:new String[]{"-1","16","bad"})check(SystemPower.plugged(raw)==null);
        SystemPower reader=new SystemPower();AtomicInteger dumps=new AtomicInteger();
        PowerInputs.Result value=reader.read(0,()->null,()->{dumps.incrementAndGet();return off;});check(value.known&&!value.online&&value.source.equals("battery_service"));
        reader.read(500,()->{throw new AssertionError("Cache missed");},()->null);check(dumps.get()==1);
        value=reader.read(1000,()->{throw new SecurityException("no app");},()->"partial");check(!value.known&&value.diagnostics.contains("no app"));
        reader.invalidate();value=reader.read(1001,()->"2",()->{throw new AssertionError("Broadcast was valid");});check(value.known&&value.online&&value.source.equals("android"));
        reader.invalidate();value=reader.read(1002,()->null,()->{throw new java.io.IOException("timeout");});check(!value.known&&value.diagnostics.contains("timeout"));
    }

    static void usageCaptureCadence(){
        DeferredStats.CaptureSchedule schedule=new DeferredStats.CaptureSchedule();
        long minute=60000L;
        check(schedule.deadline==Long.MAX_VALUE);
        check(!schedule.screen(false,0)&&!schedule.due(0));
        schedule.screen(true,10*minute);check(schedule.deadline==30*minute);
        schedule.screen(false,18*minute);check(schedule.due(18*minute)&&schedule.remaining==12*minute);
        schedule.dispatched(18*minute);
        check(!schedule.screen(false,90*minute)&&!schedule.due(90*minute));
        schedule.screen(true,350*minute);check(schedule.deadline==362*minute);
        check(!schedule.due(362*minute-1)&&schedule.due(362*minute));
        schedule.dispatched(362*minute);check(schedule.deadline==382*minute);
        // A previous read was still running at screen-off. The pending flush survives wakeup.
        schedule.screen(false,370*minute);schedule.screen(true,390*minute);
        check(schedule.due(390*minute));schedule.dispatched(390*minute);
        check(schedule.deadline==402*minute&&!schedule.due(390*minute));
        schedule.screen(false,402*minute);schedule.dispatched(402*minute);
        schedule.screen(true,430*minute);check(schedule.deadline==450*minute);
        schedule.screen(false,450*minute);schedule.schedule(460*minute,0);check(schedule.deadline==Long.MAX_VALUE);
        schedule.screen(true,470*minute);check(schedule.deadline==470*minute);
        for(int i=0;i<=5;i++)schedule.failed((470+i)*minute);
        schedule.screen(false,476*minute);
        check(!schedule.due(536*minute));
        schedule.screen(true,500*minute);
        schedule.schedule(501*minute,0);
        check(!schedule.due(534*minute)&&schedule.due(535*minute));
    }

    static void usbInputMeasurements()throws Exception{
        Path root=Files.createTempDirectory("acol-usb-");
        try{
            Path usb=Files.createDirectories(root.resolve("sys/class/power_supply/usb"));
            Path online=Files.writeString(usb.resolve("online"),"1");
            Path voltage=Files.writeString(usb.resolve("voltage_now"),"4942000");
            Path current=Files.writeString(usb.resolve("current_now"),"494000");
            Files.writeString(usb.resolve("current_max"),"500000");
            var live=new ChargingHandshake(root).new Live();
            var log=new java.util.HashMap<String,String>();
            log.put("wired_online","1");
            class Probe {
                boolean wired;
                org.json.JSONObject read()throws Exception{
                    var r=new org.json.JSONObject();
                    wired=live.append(r,1000,0,1,"0".equals(log.get("wired_online")),Double.NaN,log);
                    return r;
                }
            }
            Probe probe=new Probe();
            var r=probe.read();
            check(probe.wired);
            check(r.getDouble("usbInputVoltage")==4942&&r.getDouble("usbInputCurrent")==494);
            check(Math.abs(r.getDouble("usbInputWatts")-2.441348)<1e-8&&!r.has("handshake"));
            Files.writeString(current,"0");
            check(probe.read().getDouble("usbInputWatts")==0);
            Files.writeString(current,"-100000");
            check(!probe.read().has("usbInputCurrent"));
            Files.writeString(current,"2147483647");
            check(!probe.read().has("usbInputWatts"));
            Files.delete(current);
            log.put("wired_ibus_ma","1250");
            check(!probe.read().has("usbInputCurrent"));
            log.put("wired_vbus_mv","4900");
            r=probe.read();
            check(r.getBoolean("usbInputFromLog")&&r.getDouble("usbInputVoltage")==4900);
            check(r.getDouble("usbInputCurrent")==1250&&r.getDouble("usbInputWatts")==6.125);
            Files.writeString(voltage,"9000000");
            check(!probe.read().has("usbInputWatts"));
            Files.writeString(current,"2250000");
            r=probe.read();
            check(!r.has("usbInputFromLog")&&r.getDouble("usbInputWatts")==20.25);
            var home=new org.json.JSONObject();
            live.append(home,1500,0,1,false,9000,null);
            check(!home.has("usbInputWatts")&&!home.has("usbInputCurrent"));
            log.put("wired_online","0");
            check(!probe.read().has("usbInputWatts")&&!probe.wired);
            log.put("wired_online","1");
            Files.writeString(online,"0");
            check(!probe.read().has("usbInputCurrent")&&!probe.wired);
        }finally{removeFixture(root);}
    }

    static void chargingHandshake()throws Exception{
        Path root=Files.createTempDirectory("acol-handshake-");
        try{
            ChargingHandshake reader=new ChargingHandshake(root);
            Path battery=Files.createDirectories(root.resolve("sys/class/oplus_chg/battery"));
            Path common=Files.createDirectories(battery.resolveSibling("common"));
            Path cpa=common.resolve("cpa_power");
            Path supply=Files.createDirectories(root.resolve("sys/class/power_supply/ucsi-source-psy-test"));
            check(reader.wired(0,5000)==null&&reader.wired(8,9000)==null&&reader.wireless()==null);
            Files.writeString(supply.resolve("usb_type"),"C [PD] PD_PPS");
            Files.writeString(supply.resolve("online"),"1");
            Files.writeString(supply.resolve("voltage_now"),"9000000");
            Files.writeString(supply.resolve("current_now"),"2200000");
            Files.writeString(supply.resolve("current_max"),"3000000");
            Files.writeString(cpa,"18000");
            var fixed=reader.wired(6,8910);
            check(fixed.getInt("mw")==19800&&fixed.getInt("ma")==2200);
            check(reader.wired(0,8910).getInt("mw")==19800);
            check(reader.wired(6,5000)==null&&reader.wired(12,4900)==null);
            check(reader.wired(11,8970).getString("source").equals("reference"));
            check(reader.recordPower(11,8970)==0&&reader.recordPower(6,8910)==19800);
            Files.writeString(supply.resolve("usb_type"),"[C] PD PD_PPS");
            Files.writeString(supply.resolve("voltage_now"),"5000000");
            check(reader.wired(5,4950).getInt("mw")==15000);
            Files.writeString(supply.resolve("online"),"0");
            Files.writeString(cpa,"2500");
            check(reader.wired(1,5000).getInt("mw")==2500);
            Files.writeString(cpa,"80000");
            check(!reader.wired(14,9700).has("mv"));
            Files.writeString(battery.resolve("battery_type"),"silicon_p_x24");
            Path ing=battery.resolve("ppschg_ing"),watts=battery.resolve("ppschg_power");
            Files.writeString(ing,"1");Files.writeString(watts,"55");
            Path pps=Files.createDirectories(root.resolve("proc/device-tree/soc/oplus,pps_charge/silicon_p_x24"));
            byte[] target=java.nio.ByteBuffer.allocate(4).putInt(11000).array();
            Files.write(pps.resolve("oplus,target_vbus_mv"),target);
            Path votes=Files.createDirectories(root.resolve("proc/oplus-votable/PPS_CURR")).resolve("status");
            Files.writeString(votes,"PPS_CURR: BASE_MAX_VOTER:\ten=1 v=5000\nPPS_CURR: effective=DEBUG_FORCE_CLIENT type=Min v=1000");
            var profile=reader.wired(8,9250);
            check(profile.getInt("mv")==11000&&profile.getInt("ma")==5000&&profile.getInt("mw")==55000);
            RecordTrack track=new RecordTrack(false);
            track.state=1;track.session=7;
            Core.Reading sample=new Core.Reading();sample.elapsed=1000;sample.online=true;
            ChargingLog.Sample log=new ChargingLog.Sample(new String[0],java.util.Map.of(
                "charge_type","8","wired_online","1","wired_vbus_mv","9250"));
            log.applyCharging(sample);
            track.sampleHandshake(sample,reader);
            check(track.preferProtocol(sample)&&track.livePowerMw==55000&&"USB PD PPS".equals(track.liveProtocol));
            track.chargingPowerMw=sample.chargingPowerMw;track.chargingProtocol=sample.chargingProtocol;
            sample.elapsed=2000;track.sampleHandshake(sample,reader);
            check(!track.preferProtocol(sample)&&track.livePowerMw==55000);
            check(reader.wired(8,5000)==null&&reader.wired(15,9250)==null);
            Files.writeString(watts,"33");
            sample.elapsed=4100;track.sampleHandshake(sample,reader);
            check(!track.preferProtocol(sample)&&track.livePowerMw==33000);
            sample.chargingType=14;sample.chargingProtocol="SUPERVOOC";sample.elapsed=4200;
            track.sampleHandshake(sample,reader);
            check(track.preferProtocol(sample)&&track.livePowerMw==80000);
            sample.online=false;check(!track.preferProtocol(sample));
            track.clearSession();check(track.chargingPowerMw==0&&track.liveProtocol==null);
            check(!reader.wired(8,9250).has("ma"));
            Files.writeString(ing,"0");Files.writeString(watts,"0");
            check(reader.wired(8,5000)==null);
            Files.writeString(ing,"4");Files.writeString(watts,"120");
            Path ufcs=Files.createDirectories(root.resolve("sys/firmware/devicetree/base/soc/oplus,ufcs_charge"));
            Files.write(ufcs.resolve("oplus,target_vbus_mv"),target);
            Path uv=Files.createDirectories(root.resolve("proc/oplus-votable/UFCS_CURR")).resolve("status");
            Files.writeString(uv,"UFCS_CURR: BASE_MAX_VOTER: en=1 v=10950");
            check(reader.wired(15,9200).getInt("ma")==10950);
            Files.writeString(watts,"55");
            Files.writeString(uv,"UFCS_CURR: BASE_MAX_VOTER: en=1 v=10950\nUFCS_CURR: CABLE_MAX_VOTER: en=1 v=5000");
            check(reader.wired(15,9200).getInt("ma")==5000);
            Files.writeString(uv,"UFCS_CURR: BASE_MAX_VOTER: en=0 v=10950");
            check(!reader.wired(15,9200).has("ma"));
            Path tcpm=Files.createDirectories(supply.resolveSibling("tcpm-source-psy-test"));
            Files.writeString(tcpm.resolve("usb_type"),"C PD [PD_PPS]");
            Files.writeString(tcpm.resolve("online"),"2");
            Files.writeString(tcpm.resolve("voltage_now"),"8820000");
            Files.writeString(tcpm.resolve("current_now"),"3500000");
            check(reader.wired(8,8720).getInt("mw")==30870);
            Files.writeString(common.resolve("adapter_power"),"50000");
            check(reader.wireless()==null);
            Files.writeString(Files.createDirectory(supply.resolveSibling("wireless")).resolve("online"),"1");
            check(reader.wireless().getInt("mw")==50000);
            Path usb=Files.createDirectories(supply.resolveSibling("usb"));
            Files.writeString(usb.resolve("online"),"1");
            Files.writeString(usb.resolve("voltage_now"),"9000000");
            var cache=reader.new Live();
            class Probe {
                org.json.JSONObject get(long now,int type,int mv)throws Exception{
                    var reading=new org.json.JSONObject();
                    cache.append(reading,now,0,type,false,mv,null);
                    return reading;
                }
                int power(long now)throws Exception{
                    return get(now,14,9000).getJSONObject("handshake").getInt("mw");
                }
            }
            Probe probe=new Probe();
            Files.writeString(cpa,"65000");
            check(probe.power(0)==65000);
            Files.writeString(cpa,"80000");
            check(probe.power(2999)==65000&&probe.power(3000)==80000);
            check(probe.power(60000)==80000);
            Files.writeString(cpa,"100000");
            check(probe.power(74999)==80000&&probe.power(75000)==100000);
            var changed=probe.get(75100,15,9000);
            check("UFCS".equals(changed.getString("chargingProtocol"))&&changed.getJSONObject("handshake").getInt("mw")==55000);
            Files.writeString(usb.resolve("voltage_now"),"5000000");
            check(!probe.get(75200,15,5000).has("handshake"));
            Files.writeString(usb.resolve("online"),"0");
            var wireless=probe.get(75300,15,5000);
            check("无线充电".equals(wireless.getString("chargingProtocol"))&&wireless.getJSONObject("handshake").getInt("mw")==50000);
            Files.writeString(supply.resolveSibling("wireless").resolve("online"),"0");
            check(!probe.get(75400,15,5000).has("handshake"));
            Files.writeString(usb.resolve("voltage_now"),"9000000");
            Files.writeString(usb.resolve("online"),"1");
            Files.writeString(cpa,"45000");
            check(probe.power(75500)==45000);
        }finally{removeFixture(root);}
    }

    static void alternateBatteryAndGaugeFallback()throws Exception{
        Path root=Files.createTempDirectory("acol-battery-supplies-");
        try{
            Path accessory=Files.createDirectory(root.resolve("accessory"));
            Files.write(accessory.resolve("type"),"Battery".getBytes(StandardCharsets.UTF_8));
            Files.write(accessory.resolve("scope"),"Device".getBytes(StandardCharsets.UTF_8));
            Path main=Files.createDirectory(root.resolve("main_battery"));
            Files.write(main.resolve("type"),"Battery".getBytes(StandardCharsets.UTF_8));
            check(main.toFile().equals(BatteryService.discoverAlternateBattery(root.toFile())));
            Files.writeString(accessory.resolve("number_of_serial_cells"),"2");
            Files.writeString(main.resolve("voltage_now"),"4050000");
            check(BatteryService.detectCellCount("",root.toFile(),false)==0);
            Files.writeString(main.resolve("voltage_min_design"),"3000000");
            Files.writeString(main.resolve("voltage_max_design"),"4400000");
            check(BatteryService.detectCellCount("",root.toFile(),false)==1);
            check(BatteryService.detectCellCount("",root.toFile(),true)==0);
            Files.writeString(main.resolve("number_of_serial_cells"),"2");
            check(BatteryService.detectCellCount("",root.toFile(),true)==2);
            check(BatteryService.detectCellCount("0,1",root.toFile(),true)==1);
            Files.writeString(main.resolve("number_of_serial_cells"),"3");
            check(BatteryService.detectCellCount("",root.toFile(),false)==0);
            Files.delete(main.resolve("number_of_serial_cells"));
            Files.writeString(main.resolve("voltage_now"),"7400000");
            Files.writeString(main.resolve("voltage_min_design"),"6000000");
            Files.writeString(main.resolve("voltage_max_design"),"8800000");
            check(BatteryService.detectCellCount("",root.toFile(),false)==2);
            Files.write(main.resolve("present"),"0".getBytes(StandardCharsets.UTF_8));
            Path first=Files.createDirectory(root.resolve("pack_a"));Files.write(first.resolve("type"),"Battery".getBytes(StandardCharsets.UTF_8));
            check(first.toFile().equals(BatteryService.discoverAlternateBattery(root.toFile())));
            Path second=Files.createDirectory(root.resolve("pack_b"));Files.write(second.resolve("type"),"Battery".getBytes(StandardCharsets.UTF_8));
            check(BatteryService.discoverAlternateBattery(root.toFile())==null);
        }finally{removeFixture(root);}

        Core.Reading r=new Core.Reading();r.cellCount=1;
        BatteryService.applyGaugeFallback(r,2000,400000,115,true,true,node->node.equals("voltage_now")?"9990000":"-900",node->node.equals("voltage_now")?"4050000":"335");
        check(r.displayVoltage()==4050&&r.temp==33.5&&r.current==-400);
        Core.Reading primary=new Core.Reading();primary.cellCount=1;
        java.util.function.Function<String,String> noNode=node->{throw new AssertionError("unexpected battery node: "+node);};
        BatteryService.applyGaugeFallback(primary,4100,300000,31.5,true,true,noNode,noNode);
        check(primary.displayVoltage()==4100&&primary.temp==31.5);
        Core.Reading charging=new Core.Reading();charging.cellCount=2;
        BatteryService.applyGaugeFallback(charging,8200,1400000,Double.NaN,true,false,noNode,noNode);
        check(charging.chargingCurrent()==1400&&charging.compensatedCurrent()==2800&&charging.currentSource.equals("android"));
        Core.Reading bcc=new Core.Reading();bcc.cellCount=1;
        Core.applyBcc(bcc,"0,0,0,0,0,0,4100,300,-174,0,0,0,0,0,0,0,0,0,0");
        BatteryService.applyGaugeFallback(bcc,4100,1400000,30,true,true,noNode,noNode);
        check(bcc.chargingCurrent()==174&&bcc.currentSource.equals("bcc"));
        Core.Reading zero=new Core.Reading();zero.cellCount=1;
        BatteryService.applyGaugeFallback(zero,4000,0,30,true,true,noNode,noNode);
        check(zero.current==0&&zero.currentSource.equals("android"));
        Core.Reading missing=new Core.Reading();missing.cellCount=1;
        for(double invalid:new double[]{Double.NaN,Long.MIN_VALUE,30000001}){
            BatteryService.applyGaugeFallback(missing,4000,invalid,30,true,true,noNode,noNode);
            check(Double.isNaN(missing.current)&&Double.isNaN(missing.power())&&missing.currentSource.isEmpty());
        }
    }

    static void batteryLogCurrent(){
        java.util.function.Function<String,String> noNode=node->{throw new AssertionError("unexpected node: "+node);};
        var sample=ChargingLog.sample(null,"/",path->path.endsWith("_head")
            ?",wired_ibus_ma,ibat_ma,wired_online":",494,-192,1");
        Core.Reading charging=new Core.Reading();charging.cellCount=2;
        ChargingLog.applyCurrent(charging,sample.data());
        BatteryService.applyGaugeFallback(charging,8200,0,30,true,true,noNode,noNode);
        check(charging.chargingCurrent()==192&&charging.compensatedCurrent()==384&&"ibat_ma".equals(charging.currentSource));
        Core.Reading discharging=new Core.Reading();
        ChargingLog.applyCurrent(discharging,java.util.Map.of("wired_online","0","ibat_ma","87"));
        check(discharging.chargingCurrent()==-87);
        for(String raw:new String[]{"-174","0"}){
            Core.Reading bcc=new Core.Reading();bcc.cellCount=1;
            Core.applyBcc(bcc,"0,0,0,0,0,0,4100,300,"+raw+",0,0,0,0,0,0,0,0,0,0");
            ChargingLog.applyCurrent(bcc,sample.data());
            check(bcc.current==Integer.parseInt(raw)&&"bcc".equals(bcc.currentSource));
        }
        Core.Reading zero=new Core.Reading();
        ChargingLog.applyCurrent(zero,java.util.Map.of("ibat_ma","0"));
        Core.applySystem(zero,4100,1500000,30);
        check(zero.current==0&&"ibat_ma".equals(zero.currentSource));
        for(String bad:new String[]{"","NaN","-30001","30001","2147483647","bad"}){
            Core.Reading fallback=new Core.Reading();
            ChargingLog.applyCurrent(fallback,java.util.Map.of("ibat_ma",bad,"wired_ibus_ma","494"));
            Core.applySystem(fallback,4100,1500000,30);
            check(fallback.chargingCurrent()==1500&&"android".equals(fallback.currentSource));
        }
        Core.Reading missing=new Core.Reading();
        ChargingLog.applyCurrent(missing,java.util.Map.of("wired_ibus_ma","494","fcc_ma","300"));
        check(Double.isNaN(missing.current)&&missing.currentSource.isEmpty());
    }

    static void performanceAndMemoryMetrics(){
        long[] before={100,50},busy={120,50},mostlyIdle={120,65};
        check(PerformanceCollector.coreUsage(before,busy)==100&&PerformanceCollector.coreUsage(before,mostlyIdle)==25);
        check(Double.isNaN(PerformanceCollector.coreUsage(null,busy))&&Double.isNaN(PerformanceCollector.coreUsage(before,before))&&Double.isNaN(PerformanceCollector.coreUsage(before,new long[]{120,80})));
        java.util.Map<Integer,long[]> previous=java.util.Map.of(0,before,1,before),current=java.util.Map.of(0,busy,1,mostlyIdle),retained=java.util.Map.of(0,busy);
        check(PerformanceCollector.cpuUsage(java.util.List.of(0,1),java.util.Set.of(0,1),previous,current)==62.5);
        check(PerformanceCollector.cpuUsage(java.util.List.of(0,1),java.util.Set.of(0),previous,retained)==50);
        check(PerformanceCollector.cpuUsage(java.util.List.of(0,1),java.util.Set.of(2),previous,java.util.Map.of())==0);
        check(Double.isNaN(PerformanceCollector.cpuUsage(java.util.List.of(0,1),java.util.Set.of(0,1),previous,retained)));

        java.util.regex.Pattern packageName=PerformanceCollector.layerPackagePattern("game.demo");
        for(String layer:new String[]{"SurfaceView[game.demo/Game]#1","VRI-game.demo/.Game#2","game.demo:remote#3","game.demo"})check(packageName.matcher(layer).find());
        for(String layer:new String[]{"SurfaceView[game.demo.overlay/Overlay]#1","SurfaceView[other.game.demo/Activity]#2","VRI-game.demo_tools/.Game#3","VRI-gameXdemo/.Game#4"})check(!packageName.matcher(layer).find());

        String activity="game.demo/.SplashActivity",video="a21 SurfaceView["+activity+"]",ui="VRI-"+activity+"#7",buffer=video+"(BLAST)#4";
        String layers=String.join("\n",
            "RequestedLayerState{Task=22#1}",
            "RequestedLayerState{ActivityRecord{132 u0 "+activity+" t22}#2 parentId=1}",
            "RequestedLayerState{"+video+"#3 parentId=2}",
            "RequestedLayerState{Background for "+video+"#5 parentId=3}",
            "RequestedLayerState{"+buffer+" parentId=3}",
            "RequestedLayerState{a21 Splash Screen game.demo#8 parentId=2}",
            "RequestedLayerState{Task=33#12}",
            "RequestedLayerState{VRI-"+activity+"#13 parentId=12}",
            "RequestedLayerState{"+ui+" parentId=2}");
        java.util.List<String> candidates=PerformanceCollector.frameLayerCandidates(layers,22,"game.demo");
        check(candidates.size()==3&&candidates.subList(0,2).containsAll(java.util.List.of(ui,buffer)));

        long now=20_000_000_000L,window=1_500_000_000L;
        long[] auxiliary={now-1_000_000},main=new long[72],faster=new long[72];
        for(int i=0;i<main.length;i++){main[i]=now-2_000_000L-(main.length-1-i)*8_333_333L;faster[i]=now-3_000_000L-(faster.length-1-i)*4_166_667L;}
        check(PerformanceCollector.bestFrameHistory(new long[][]{auxiliary,main},now,window)==1);
        check(Math.abs(PerformanceCollector.frameRate(main,now,window)-120)<0.001);
        check(PerformanceCollector.bestFrameHistory(new long[][]{main,faster},now,window)==1);
        check(PerformanceCollector.frameRate(main,now+window,window)==0);
        check(PerformanceCollector.bestFrameHistory(new long[][]{{},{}},now,window)==-1);

        long[] frames=new long[62];frames[0]=10_000_000_000L;frames[1]=frames[0]+10_000_000L;frames[2]=frames[1]+500_000_000L;
        for(int i=3;i<frames.length;i++)frames[i]=frames[i-1]+(i==20?50_000_000L:10_000_000L);
        long fNow=frames[frames.length-1];
        check(PerformanceCollector.minimumFrameRate(frames,fNow,window,0)==20);
        check(PerformanceCollector.minimumFrameRate(frames,fNow,window,frames[20])==100);
        check(Double.isNaN(PerformanceCollector.minimumFrameRate(frames,fNow,window,fNow)));
        long[] filtered=PerformanceCollector.frameTimes("8333333\n0 0 0\n0 10000000000 0\n0 10000000000 0\n0 10010000000 0\n0 9223372036854775807 0",fNow);
        check(PerformanceCollector.minimumFrameRate(filtered,fNow,window,0)==100);

        try(PerformanceCollector collector=new PerformanceCollector((id,start,wall,row,meta)->{},(sample,fps)->{})){
            collector.setTaskFpsCallback(false,false);
            check(collector.setTaskFpsCallback(true,false)&&collector.setTaskFpsCallback(true,true));
            check(!collector.setTaskFpsCallback(false,true)&&!collector.setTaskFpsCallback(true,true));
            check(collector.setTaskFpsCallback(true,false)&&collector.setTaskFpsCallback(true,true));
        }

        GameMetrics onlyUsage=new GameMetrics(GameMetrics.BATTERY_TEMP,MonitorAppearance.GPU_CHART);
        GameMetrics restored=GameMetrics.load(onlyUsage.encode());
        check(restored.battery(GameMetrics.BATTERY_TEMP)&&restored.performance(MonitorAppearance.GPU_CHART)&&!restored.recordsFps());
        check(new GameMetrics(0,GameMetrics.MINIMUM_FPS).recordsFps());
        check(!new GameMetrics(GameMetrics.CAPACITY|GameMetrics.ENERGY,0).battery(GameMetrics.ENERGY));
        check(Double.isNaN(GameMetrics.selected(restored.battery,GameMetrics.WATTS,9)));
        try{new GameMetrics(128,0);throw new AssertionError("Unknown battery metric accepted");}catch(IllegalArgumentException expected){}

        check(PerformanceCollector.temperatureCelsius("-12000\n",true)==-12&&PerformanceCollector.temperatureCelsius("900",true)==0.9);
        check(PerformanceCollector.temperatureCelsius("-8",false)==-8&&PerformanceCollector.temperatureCelsius("48000",false)==48);
        check(Double.isNaN(PerformanceCollector.temperatureCelsius("unavailable",true)));

        MemoryStats memory=MemoryStats.parse("MemTotal: 1000 kB\nMemFree: 100 kB\nMemAvailable: 250 kB\n");
        check(memory!=null&&memory.totalBytes==1000L*1024&&memory.usedBytes==750L*1024);
        check(MemoryStats.parse("MemTotal: 100 kB\nMemAvailable: 100 kB\n").usedBytes==0);
        for(String invalid:new String[]{"","MemTotal: 100 kB","MemTotal: 100 kB\nMemAvailable: 101 kB","MemTotal: 100 kB\nMemAvailable: -1 kB","MemTotal: bad kB\nMemAvailable: 0 kB","MemTotal: 9223372036854775807 kB\nMemAvailable: 0 kB"})
            check(MemoryStats.parse(invalid)==null);
    }

    static void monitorSize()throws Exception{
        for(int size=50;size<=200;size+=5){
            MonitorAppearance selected=MonitorAppearance.parse(MonitorAppearance.DEFAULT.values().put(15,size));
            check(selected.sizePercent==size);
            check(MonitorAppearance.load(selected.appearanceValues().toString(),false).sizePercent==size);
        }
        for(int size:new int[]{45,49,51,199,201,205}){
            try{
                MonitorAppearance.parse(MonitorAppearance.DEFAULT.values().put(15,size));
                throw new AssertionError("Accepted invalid monitor size: "+size);
            }catch(IllegalArgumentException expected){}
        }
    }

    static void monitorPosition(){
        MonitorPosition p=new MonitorPosition();
        long start=123456789L,minute=60_000L;
        for(int mode=0;mode<3;mode++){
            boolean landscape=mode!=0,bottom=mode==2;
            for(int room:new int[]{0,1,2,5,6,401}){
                float anchor=landscape?Math.round(room/2f):room/2f;
                float edge=bottom?900:0;
                p.place(room,900,landscape,bottom,false,start);
                check(p.x==anchor&&p.y==edge);
                float lastX=anchor,lastY=edge;
                boolean left=false,right=false;
                for(int i=0;i<=120;i++){
                    long now=start+i*minute;
                    p.place(room,900,landscape,bottom,true,now);
                    check(p.anchorX==anchor&&p.x>=0&&p.x<=room&&p.y>=0&&p.y<=900);
                    check(Math.abs(p.x-anchor)<=3&&Math.abs(p.y-edge)<=3);
                    check(Math.abs(p.x-lastX)<=1&&Math.abs(p.y-lastY)==(i==0?0:1));
                    if(i%12==0)check(p.x==anchor&&p.y==edge);
                    if(landscape)check(p.x==Math.round(p.x));
                    left|=p.x<anchor;right|=p.x>anchor;
                    lastX=p.x;lastY=p.y;
                    p.place(room,900,landscape,bottom,true,now+minute-1);
                    check(p.x==lastX&&p.y==lastY);
                }
                if(room>=2)check(left&&right);
            }
        }
        // Recompute from the new bounds, then turn off or hide while away from the anchor.
        p.reset();
        p.place(401,900,false,false,true,start);
        p.place(401,900,false,false,true,start+minute);
        check(p.x==201.5f&&p.y==1);
        p.place(0,1,true,true,true,start+5*minute);
        check(p.x==0&&p.y==0);
        p.place(401,900,true,true,false,start+5*minute);
        check(p.x==201&&p.y==900);
        p.place(401,900,true,true,true,start+6*minute);
        check(p.x==201&&p.y==900);
        p.place(401,900,true,true,true,start+7*minute);
        check(p.x!=201&&p.y!=900);
        p.reset();
        p.place(401,900,true,true,true,start+1000*minute);
        check(p.x==201&&p.y==900);
    }

    static void monitorTint()throws Exception{
        String black="    DarkIconDispatcher: \n      mIconTint: 0xe6000000\n      mContrastTint: 0xccffffff\n      mDarkIntensity: 1.0f\n      mTintAreas: ";
        check(MonitorTint.statusBlack(black+"[]\n",400,200));
        check(!MonitorTint.statusBlack(black.replace("0xe6000000","0xffffffff")+"[]",400,200));
        check(!MonitorTint.statusBlack(black+"[Rect(0, 0 - 500, 96)]",400,200));
        check(MonitorTint.statusBlack(black+"[Rect(0, 0 - 50, 96), Rect(200, 0 - 501, 100)]",400,200));
        check(!MonitorTint.statusBlack(black+"[Rect(0, 1 - 800, 100)]",400,200));
        for(String unknown:new String[]{"Permission denied",black,black+"[invalid]",black+"[]\n"+black+"[]",
                black.replace("0xe6000000","0x00000000")+"[]",black+"[Rect(0, 0 - 9999999999999, 96)]"})
            check(MonitorTint.statusBlack(unknown,400,200)==null);

        MonitorAppearance manual=MonitorAppearance.DEFAULT;
        MonitorAppearance auto=MonitorAppearance.parse(manual.values().put(13,1));
        AtomicBoolean theme=new AtomicBoolean(false);
        AtomicReference<Boolean> status=new AtomicReference<>(true);
        java.util.concurrent.Semaphore redraws=new java.util.concurrent.Semaphore(0);
        try(MonitorTint tint=new MonitorTint((x,w)->status.get(),theme::get,redraws::release)){
            tint.blackText(auto,400,200);
            check(redraws.tryAcquire(3,java.util.concurrent.TimeUnit.SECONDS)&&tint.blackText(auto,400,200));
            status.set(null); // Dropping the source must drop its old color, even without a broadcast.
            check(redraws.tryAcquire(3,java.util.concurrent.TimeUnit.SECONDS)&&!tint.blackText(auto,400,200));
            theme.set(true);
            check(redraws.tryAcquire(3,java.util.concurrent.TimeUnit.SECONDS)&&tint.blackText(auto,400,200));
            check(tint.blackText(manual,400,200)==manual.blackText);
            theme.set(false);status.set(false);
            check(!redraws.tryAcquire(750,java.util.concurrent.TimeUnit.MILLISECONDS));
        }
    }

    static void powerRetries(){
        for(boolean interactive:new boolean[]{false,true}){
            RetryGate power=new RetryGate();
            long now=0;
            for(long delay:new long[]{5000,10000,20000,40000,80000}){
                long next=power.powerFailed(now,interactive,5000);
                check(next-now==(interactive?5000:delay)&&!power.hourly());
                now=next;
            }
            for(int i=0;i<3;i++){
                long next=power.powerFailed(now,interactive,5000);
                check(next-now==3600000L&&power.deadline(false)==Long.MAX_VALUE);
                check(!power.ready(next-1,true)&&!power.ready(next+1,false)&&power.ready(next,true));
                now=next;
            }
            power.reset();
            check(power.powerFailed(now,false,1000)==now+5000);
        }
    }

    static void protocolVoteRecovery()throws Exception{
        String prefix="UFCS_CURR: effective=";
        AccelerationVotes.CurrentVotes empty=AccelerationVotes.parseCurrentVotes(prefix+"none type=Min v=-22");
        check(!empty.forced&&empty.permitsControl(false)&&!empty.permitsControl(true));
        for(int ma:new int[]{-22,0,900,1000,6000}){
            AccelerationVotes.CurrentVotes driver=AccelerationVotes.parseCurrentVotes(prefix+"DRIVER type=Min v="+ma);
            check(!driver.forced&&driver.permitsControl(true)==(ma>=1000)&&driver.permitsControl(false)==(ma>=1000));
        }
        for(int ma:new int[]{799,800,900,999,1000}){
            AccelerationVotes.CurrentVotes forced=AccelerationVotes.parseCurrentVotes(prefix+"DEBUG_FORCE_CLIENT type=Min v="+ma);
            check(forced.forced&&forced.permitsControl(true)==(ma>=800)&&forced.permitsControl(false)==(ma>=1000));
        }
        check(AccelerationVotes.parseCurrentVotes(prefix+"DEBUG_FORCE_CLIENT type=Min v=6000").forced);
        check(AccelerationVotes.hasUsbCoolDownVote("COOL_DOWN: USB_VOTER: en=1 v=2"));
        check(!AccelerationVotes.hasUsbCoolDownVote("COOL_DOWN: USB_VOTER: en=0 v=2"));
    }

    static void chargingStandby(){
        check(ChargingThermal.connection(null,null,null,false)==null);
        check(Boolean.TRUE.equals(ChargingThermal.connection(false,true,null,false)));
        check(Boolean.TRUE.equals(ChargingThermal.connection(false,false,true,true)));
        check(Boolean.FALSE.equals(ChargingThermal.connection(false,false,null,false)));
        check(ChargingThermal.connection(false,null,null,true)==null);
        check(Boolean.FALSE.equals(ChargingThermal.connection(false,null,false,true)));
        check(!ChargingThermal.fastCheck(false,false,true,0));
        check(ChargingThermal.fastCheck(true,false,true,2));
        check(!ChargingThermal.fastCheck(true,false,true,3));
        check(ChargingThermal.fastCheck(true,false,false,3));
        check(ChargingThermal.fastCheck(false,true,true,3));
        check(ChargingThermal.fastCheck(true,true,true,3));
        check(ChargingThermal.readingDelay(1000,true,true)==0); // completed sample
        check(ChargingThermal.readingDelay(300,true,true)==0); // event between samples
        check(ChargingThermal.readingDelay(25,true,true)==75); // burst
        check(ChargingThermal.readingDelay(1000,false,true)==250);
        check(ChargingThermal.readingDelay(1250,false,true)==0); // stalled controller
        check(ChargingThermal.readingDelay(0,false,false)==1000);
        check(ChargingThermal.readingDelay(1000,false,false)==0);
        java.util.Map<String,String> log=new java.util.HashMap<>();
        log.put("wired_online","0");log.put("prop_status","2");
        check(ChargingThermal.confirmedOffline(false,log));
        check(!ChargingThermal.confirmedOffline(null,log));
        check(!ChargingThermal.confirmedOffline(true,log));
        for(String wired:new String[]{null,"1","2","?"}){
            log.put("wired_online",wired);
            check(!ChargingThermal.confirmedOffline(false,log));
        }
        log.put("wired_online","0");
        for(String status:new String[]{null,"1","3","4","?"}){
            log.put("prop_status",status);
            check(!ChargingThermal.confirmedOffline(false,log));
        }
        log.put("prop_status","1");
        check(ChargingLog.isCharging(log)); // wireless, no wired protocol reported
        log.put("wired_online","1");
        for(String type:new String[]{"0","1","8","13","14","15","99"}){
            log.put("charge_type",type);
            check(ChargingLog.isCharging(log));
        }
        log.put("wired_online","0");
        log.put("batt_full","1");
        check(!ChargingLog.isCharging(log));
        log.put("prop_status","2");
        check(!ChargingThermal.confirmedOffline(false,log));
        check(ChargingThermal.pollInterval(false,true)==60000);
        check(ChargingThermal.pollInterval(false,false)==15000);
        check(ChargingThermal.pollInterval(true,true)==1000);
        check(ChargingThermal.pollInterval(true,false)==1000);
        check(!ChargingThermal.fullCheckDue(59999,60000,false,true,true));
        check(ChargingThermal.fullCheckDue(60000,60000,false,true,true));
        check(ChargingThermal.fullCheckDue(1,60000,false,true,false)); // screen on / listener lost
        check(ChargingThermal.fullCheckDue(1,60000,true,true,true)); // topology change
        check(ChargingThermal.fullCheckDue(1,0,false,true,true)); // settings changed
    }

    private static void shellTemperatureSources(){
        ShellTemperature.Reading sample=ShellTemperature.select(ShellTemperature.parseProc(" 30989\n"),"360",()->{
            throw new AssertionError("valid Horae temperature must skip the emulated zone");
        });
        check(sample.control==309&&sample.curve==309);
        sample=ShellTemperature.select(ShellTemperature.parseProc("42200"),"330",()->360);
        check(sample.control==422&&sample.curve==422&&sample.proc==422);
        for(String bad:new String[]{null,"","unavailable","0","-1","125001","-40001","99999999999"}){
            sample=ShellTemperature.select(ShellTemperature.parseProc(bad),"317",()->360);
            check(sample.control==360&&sample.curve==317&&sample.proc==null);
        }
        sample=ShellTemperature.select(null,"394",()->360);
        check(sample.control==394&&sample.curve==394);
        sample=ShellTemperature.select(null,null,()->367);
        check(sample.control==367&&sample.curve==367);
        sample=ShellTemperature.select(null,"354",()->null);
        check(sample.control==354&&sample.curve==354);
        sample=ShellTemperature.select(null,"bad",()->null);
        check(sample.control==null&&sample.curve==null);
    }

    private static void shellSamplerZones()throws Exception{
        Path root=Files.createTempDirectory("acol-shell-sampler");
        Path skin=root.resolve("thermal_zone0"),back=root.resolve("thermal_zone1");
        try{
            Files.createDirectories(skin);
            Files.createDirectories(back);
            Files.write(skin.resolve("type"),"skin".getBytes(StandardCharsets.UTF_8));
            Files.write(skin.resolve("temp"),"41000".getBytes(StandardCharsets.UTF_8));
            Files.write(back.resolve("type"),"shell_back".getBytes(StandardCharsets.UTF_8));
            Files.write(back.resolve("temp"),"37000".getBytes(StandardCharsets.UTF_8));
            ShellTemperature.Sampler controller=new ShellTemperature.Sampler(root);
            ShellTemperature.Sampler display=new ShellTemperature.Sampler(root);
            check(controller.read(0,"390",320).control==320);
            check(display.read(0,"390",320).control==320);
            check(controller.read(1,"350",null).control==370);
            check(display.read(1,"350",null).control==370);
            check(display.read(2,"390",null).control==390);
            check(display.read(2,"390",null).curve==390);
            Files.write(back.resolve("temp"),"bad".getBytes(StandardCharsets.UTF_8));
            check(display.read(3,"355",null).control==355);
            check(display.read(4,"bad",null).control==null);
            Files.write(back.resolve("temp"),"38000".getBytes(StandardCharsets.UTF_8));
            check(controller.read(4,"350",null).control==380);
            check(display.read(4,"350",null).control==350);
            check(display.read(60001,"350",null).control==380);
        }finally{
            for(Path zone:new Path[]{skin,back}){
                Files.deleteIfExists(zone.resolve("type"));
                Files.deleteIfExists(zone.resolve("temp"));
                Files.deleteIfExists(zone);
            }
            Files.deleteIfExists(root);
        }
    }

    static void chargerDetails()throws Exception{
        ChargerDetails.Capabilities caps=new ChargerDetails.Capabilities();
        ChargerDetails d=new ChargerDetails(caps);
        java.util.Map<String,String> nodes=new java.util.HashMap<>();
        java.util.Map<String,String> log=new java.util.HashMap<>();
        nodes.put("/sys/class/power_supply/battery/resistance","85000");
        nodes.put("/proc/oplus-votable/UFCS_CURR/status","UFCS_CURR: ADAPTER_IMAX_VOTER: en=1, v=6000\n"+
            "UFCS_CURR: CABLE_MAX_VOTER: en=1 v=5000\nUFCS_CURR: MAX_VOTER: en=1 v=4000");
        nodes.put("/proc/oplus-votable/PPS_CURR/status","PPS_CURR: CABLE_MAX_VOTER: en=0 v=3000\n"+
            "UFCS_CURR: ADAPTER_IMAX_VOTER: en=1 v=9000");
        java.util.function.Function<String,String> read=p->nodes.getOrDefault(p,"");
        d.transition(true,15,5000,12000);
        String stat="OPLUS_CHG[TRACK]([oplus_chg_track_stats_emit_adapter][5092]): adapter_stat session:101 "+
            "stat[power_mode:wired adapter_t:ufcs_oplus last_adapter_t:unknow adapter_id:0x4642 emark_power:132000 power:100000]";
        for(String prefix:new String[]{"6,120,4999999,-;","14,121,6000000,-;"}){
            byte[] bytes=(prefix+stat).getBytes(StandardCharsets.US_ASCII);
            d.message(bytes,bytes.length);
            check(!d.values(log,read,true).has("adapterId"));
        }
        byte[] bytes=("6,122,5000000,-;"+stat).getBytes(StandardCharsets.US_ASCII);
        d.message(bytes,bytes.length);
        d.accept("OPLUS_CHG[UFCS] emark: cable_type=oplus, hw_ver=170, curr_max=12000 mA, vol_max=20000mV,");
        d.accept("OPLUS_CHG[UFCS] mos_node_impedance: r_mohm = 320, iin = 5000");
        d.accept("OPLUS_CHG[UFCS] input_node_impedance: r_mohm = 200, iin = 1799");
        d.accept("OPLUS_CHG[UFCS] input_node_impedance: r_mohm = 500, iin = 5000");
        check(!d.values(log,read,true).has("inputMohm"));
        for(int r:new int[]{93,88,41})d.accept("OPLUS_CHG[UFCS] ufcs_input_node: r_mohm="+r+", iin=1800");
        org.json.JSONObject v=d.values(log,read,true);
        check(v.getString("adapterType").equals("ufcs_oplus")&&v.getString("adapterId").equals("0x4642"));
        check(v.getInt("reportedMw")==100000&&v.getInt("adapterLimitMa")==6000&&v.getInt("cableLimitMa")==5000);
        check(v.getInt("emarkMv")==20000&&v.getInt("emarkMa")==12000&&v.getInt("inputMohm")==88);
        check(v.getInt("batteryResistanceRaw")==85000);
        for(int i=0;i<32;i++)d.accept("OPLUS_CHG[UFCS] input_node: r_mohm=120, iin=3000");
        check(d.values(log,read,true).getInt("inputMohm")==120);
        d.accept(stat.replace("session:101","session:102"));
        check(!d.values(log,read,true).has("inputMohm")&&!d.values(log,read,true).has("emarkMv"));
        d.accept("OPLUS_CHG[ADSP] PD_SOURCECAP_DONE");
        check(!d.values(log,read,true).has("adapterId"));
        d.accept("OPLUS_CHG[UFCS] oplus_ufcs_set_adapter_id set adapter_id=17986");
        check(d.values(log,read,true).getString("adapterId").equals("0x4642"));
        d.transition(true,8,5000,14000);
        log.put("adapter_id","0x69");
        nodes.put("/sys/class/oplus_chg/common/adapter_power","55000");
        v=d.values(log,read,true);
        check(v.getInt("adapterMw")==55000&&!v.has("adapterId")&&!v.has("cableLimitMa")&&!v.has("adapterLimitMa"));
        d.transition(true,14,5000,14500);
        check(d.values(log,read,true).getString("adapterId").equals("0x69"));
        d.transition(false,0,15000,15000);
        v=d.values(log,read,true);
        check(v.length()==3&&v.getInt("batteryResistanceRaw")==85000&&v.getInt("adapterMw")==55000);
        // No session cache after disconnect, but valid current driver readings remain visible.
        d.accept(stat);
        d.accept("OPLUS_CHG[UFCS] emark: cable_type=oplus, curr_max=12000 mA, vol_max=20000mV,");
        v=d.values(log,read,true);
        check(!v.has("adapterType")&&!v.has("adapterId")&&!v.has("reportedMw")&&!v.has("emarkMa")&&!v.has("inputMohm"));
        d.transition(false,15,16000,16000);
        v=d.values(log,read,true);
        check(v.has("chargeType")&&v.getInt("adapterLimitMa")==6000&&v.getInt("cableLimitMa")==5000);
        d.transition(false,0,17000,17000);
        nodes.clear();log.clear();
        check(d.values(log,read,true).length()==0);
        log.put("charge_type","0");
        nodes.put("/sys/class/oplus_chg/common/adapter_power","0");
        nodes.put("/proc/oplus-votable/UFCS_CURR/status","UFCS_CURR: ADAPTER_IMAX_VOTER: en=0 v=0\nUFCS_CURR: CABLE_MAX_VOTER: en=0 v=0");
        v=d.values(log,read,true,p->p.equals("/dev/kmsg")||nodes.containsKey(p));
        org.json.JSONObject available=v.getJSONObject("available");
        check(v.getInt("adapterMw")==0&&available.optBoolean("adapterType")&&available.optBoolean("adapterMw"));
        check(available.optBoolean("adapterLimitMa")&&available.optBoolean("cableLimitMa")&&!v.has("adapterLimitMa")&&!v.has("cableLimitMa"));
        check(available.optBoolean("emark")&&available.optBoolean("inputMohm")&&!available.optBoolean("batteryResistanceRaw"));
        check(!v.has("adapterId")&&!v.has("reportedMw")&&!v.has("emarkMa")&&!v.has("inputMohm"));
        v=d.values(log,read,true,p->p.endsWith("/battery/resistance"));
        check(v.getJSONObject("available").optBoolean("batteryResistanceRaw")&&!v.has("batteryResistanceRaw"));
        // Capability flags survive reopening, but no old session values do.
        ChargerDetails reopened=new ChargerDetails(caps);
        java.util.function.Predicate<String> present=p->p.equals("/dev/kmsg")||nodes.containsKey(p);
        v=reopened.values(log,read,true,present);
        check(v.getJSONObject("available").optBoolean("emark")&&v.getJSONObject("available").optBoolean("inputMohm")&&!v.has("emarkMa")&&!v.has("inputMohm"));
        nodes.put("/proc/oplus-votable/UFCS_CURR/status","temporary read error");
        v=reopened.values(log,read,true,present);
        check(v.getJSONObject("available").optBoolean("adapterLimitMa")&&v.getJSONObject("available").optBoolean("cableLimitMa")&&!v.has("adapterLimitMa"));
        nodes.put("/proc/oplus-votable/UFCS_CURR/status","UFCS_CURR: MAX_VOTER: en=1 v=9000");
        v=reopened.values(log,read,true,present);
        check(!v.getJSONObject("available").optBoolean("adapterLimitMa")&&!v.getJSONObject("available").optBoolean("cableLimitMa"));
        ChargerDetails fresh=new ChargerDetails();
        v=fresh.values(log,read,true,present);
        check(!v.getJSONObject("available").optBoolean("emark")&&!v.getJSONObject("available").optBoolean("inputMohm"));
        // A transient log-content read failure must not hide a supported driver field.
        java.util.Map<String,String> noLog=java.util.Collections.emptyMap();
        v=fresh.values(noLog,read,true,p->p.endsWith("battery_log_head")||p.endsWith("battery_log_content"));
        check(v.getJSONObject("available").optBoolean("adapterType")&&!v.has("chargeType"));
        // Unknown plug time must not accept older kernel messages.
        fresh.transition(true,15,0,20000);
        byte[] older=("6,200,19999999,-;"+stat).getBytes(StandardCharsets.US_ASCII);
        fresh.message(older,older.length);
        check(!fresh.values(log,read,true).has("adapterId"));
        byte[] current=("6,201,20000000,-;"+stat).getBytes(StandardCharsets.US_ASCII);
        fresh.message(current,current.length);
        check(fresh.values(log,read,true).has("adapterId"));
    }

    static void batteryProfileCache(){
        BatteryService.MoreProfileCache cache=new BatteryService.MoreProfileCache();
        java.util.concurrent.atomic.AtomicInteger reads=new java.util.concurrent.atomic.AtomicInteger();
        BatteryService.BatteryProfile first=new BatteryService.BatteryProfile("type","serial","date",java.util.Collections.singletonList(new int[]{2700,20,1}));
        BatteryService.BatteryProfile incomplete=new BatteryService.BatteryProfile("type","","",java.util.Collections.emptyList());
        java.util.function.Supplier<BatteryService.BatteryProfile> loader=()->reads.incrementAndGet()==1?first:incomplete;
        check(cache.get(1000,loader)==first&&cache.get(60999,loader)==first&&reads.get()==1);
        check(cache.get(61000,loader)==incomplete&&cache.get(70999,loader)==incomplete&&reads.get()==2);
        check(cache.get(71000,loader)==incomplete&&reads.get()==3);
    }

    public static void main(String[] args)throws Exception{
        chargerDetails();
        batteryProfileCache();
        shellTemperatureSources();
        shellSamplerZones();
        protocolVoteRecovery();
        powerRetries();chargingStandby();
        monitorSize();monitorPosition();monitorTint();
        reuseGameCharge();chargeTail();electricalTail();resumeAfterTail();optionalChargingLog();batteryLogCapacity();legacyCapacity();gaugeFccRound();
        screenFallback();missedScreenOn();powerInputFallback();systemPowerFallback();usageCaptureCadence();
        chargingHandshake();usbInputMeasurements();alternateBatteryAndGaugeFallback();batteryLogCurrent();performanceAndMemoryMetrics();
        System.out.println("Sampling: charge reuse, tail rules, fallbacks, battery discovery and performance/memory metrics passed");
    }
}
