package cn.astriafr.acobattery.daemon;

import android.content.Context;
import android.database.Cursor;
import android.os.SystemClock;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.file.Files;
import org.json.*;

/** Android SQLite integration tests: daemon recovery, reboot resume, rollback, game independent clocks and settings/schema upgrade. */
public final class DaemonDatabaseTest {
    static Context context;
    static void check(boolean value){if(!value)throw new AssertionError();}
    static void close(double actual,double expected){if(Math.abs(actual-expected)>1e-9)throw new AssertionError(actual+" != "+expected);}
    static Core.Reading reading(long elapsed,double rm,boolean online){
        Core.Reading r=new Core.Reading();r.elapsed=elapsed;r.wall=1000000+elapsed;r.rm=rm;r.pct=rm/100;
        r.cellCount=2;r.cell1=r.vmin=3900;r.cell2=r.vmax=4000;r.current=online?-1000:300;r.online=online;return r;
    }
    static Main open(File directory)throws Exception{
        Main m=new Main(context,new File(directory,"runtime"),directory);
        Field gauge=Main.class.getDeclaredField("gaugeUpdate");gauge.setAccessible(true);
        gauge.set(m,new GaugeUpdate(directory.toPath().resolve("mock-gauge"),new File(directory,"mock-gauge.state"),m.boot));
        m.performance.close();return m;
    }
    static Main open(File directory,String boot)throws Exception{
        Main m=open(directory);
        Field gauge=Main.class.getDeclaredField("gaugeUpdate");gauge.setAccessible(true);
        gauge.set(m,new GaugeUpdate(directory.toPath().resolve("mock-gauge"),new File(directory,"mock-gauge.state"),boot));
        Field id=Main.class.getDeclaredField("boot");id.setAccessible(true);id.set(m,boot);
        return m;
    }
    static void release(Main m)throws Exception{
        m.usageSettlement.shutdown();
        m.performance.close();
        m.powerIndicator.close();
        m.db.close();
        m.lock.release();
        m.lockFile.close();
    }
    static long scalar(Main m,String sql){try(Cursor c=m.db.rawQuery(sql,null)){check(c.moveToFirst());return c.getLong(0);}}
    static double amount(Main m,String column,String pkg){try(Cursor c=m.db.rawQuery("SELECT "+column+" FROM apps WHERE pkg=?",new String[]{pkg})){return c.moveToFirst()?c.getDouble(0):0;}}
    static JSONArray gameSettings(double power,double performance)throws JSONException{return new JSONArray(new Object[]{5,30,560,1,300,450,50,60,2,15,power,1,2,performance});}
    static void save(Main m,JSONArray values)throws Exception{
        try{m.settingsStore.save(new JSONArray(values.toString()).put(0));}
        catch(UnsatisfiedLinkError hostOnly){check(hostOnly.getMessage().contains("interruptWait"));}
    }

    static void sameBootAndLegacy()throws Exception{
        File dir=Files.createTempDirectory("acol-recovery-normal-").toFile();
        long id;
        Main first=open(dir,"boot-a");
        try{
            first.normalTrack.state=0;first.recorder.begin(first.normalTrack,reading(10000,5000,false));id=first.normalTrack.session;
            first.db.execSQL("INSERT INTO apps(session,pkg,ms,mah,energy_mwh,energy_ms,mah_ms) VALUES(?, 'example.app',180000,30,120,180000,180000)",new Object[]{id});
            first.db.execSQL("DELETE FROM runtime WHERE key='session_progress_v1'");
        }finally{release(first);}
        Main next=open(dir,"boot-a");
        try{
            next.recorder.recover(next.normalTrack,reading(13000,4997,false));
            check(next.normalTrack.session==id&&scalar(next,"SELECT COUNT(*) FROM sessions")==1&&scalar(next,"SELECT active FROM sessions")==1);
            check(scalar(next,"SELECT quality FROM samples ORDER BY x DESC LIMIT 1")==9&&scalar(next,"SELECT COUNT(*) FROM samples WHERE x=3000 AND power IS NULL")==1);
            close(amount(next,"mah","example.app"),30);close(amount(next,"mah",Core.OTHER),0);check(next.deferred.pending(id));
        }finally{release(next);}
        Main twice=open(dir,"boot-a");
        try{
            twice.recorder.recover(twice.normalTrack,reading(16000,4994,false));
            check(twice.normalTrack.session==id&&scalar(twice,"SELECT COUNT(*) FROM samples")==3&&scalar(twice,"SELECT COUNT(*) FROM sessions")==1);
            close(amount(twice,"mah","example.app"),30);check(twice.deferred.pending(id));
        }finally{release(twice);}
    }

    static void fastMinuteAnchor()throws Exception{
        File dir=Files.createTempDirectory("acol-recovery-game-").toFile();
        long id;
        Main first=open(dir,"boot-a");
        try{
            first.fastEnabled=true;first.gameTrack.sampling.fastMs=1000;first.gameTrack.state=0;
            first.recorder.begin(first.gameTrack,reading(10000,5000,false));id=first.gameTrack.session;
            first.gameTrack.fastStatsPrevious=reading(30000,4998,false);first.gameTrack.fastStatsNext=70000;
            first.gameTrack.depletion.restore(-4);
            // Persist the injected recovery fixture without exposing a private production method.
            java.lang.reflect.Method checkpoint=TrackRecorder.class.getDeclaredMethod("checkpoint",RecordTrack.class,Core.Reading.class);
            checkpoint.setAccessible(true);
            checkpoint.invoke(first.recorder,first.gameTrack,first.gameTrack.previous);
        }finally{release(first);}
        Main next=open(dir,"boot-a");
        try{
            next.fastEnabled=true;next.gameTrack.sampling.fastMs=1000;
            next.recorder.recover(next.gameTrack,reading(40000,4996,false));
            check(next.gameTrack.session==id&&next.gameTrack.fastStatsPrevious.elapsed==40000&&next.gameTrack.fastStatsNext==70000&&scalar(next,"SELECT fast_seconds FROM sessions")>0);
            close(amount(next,"mah",Core.OTHER),0);next.recorder.sampleFastStats(next.gameTrack,reading(40000,4996,false),true);close(amount(next,"mah",Core.OTHER),0);
        }finally{release(next);}
        Main twice=open(dir,"boot-a");
        try{
            twice.fastEnabled=true;twice.gameTrack.sampling.fastMs=1000;
            twice.recorder.recover(twice.gameTrack,reading(50000,4991,false));check(twice.gameTrack.session==id&&twice.gameTrack.fastStatsNext==70000&&twice.deferred.pending(id));
        }finally{release(twice);}
    }

    static void splitAndTail()throws Exception{
        for(boolean reboot:new boolean[]{false,true}){
            File dir=Files.createTempDirectory("acol-recovery-split-").toFile();
            long old;
            Main first=open(dir,"boot-a");
            try{first.normalTrack.state=0;first.recorder.begin(first.normalTrack,reading(10000,5000,false));old=first.normalTrack.session;}finally{release(first);}
            Main next=open(dir,reboot?"boot-b":"boot-a");
            try{
                next.recorder.recover(next.normalTrack,reading(reboot?1000:11000,4999,true));
                check(next.normalTrack.session!=old&&next.normalTrack.state==1&&scalar(next,"SELECT COUNT(*) FROM sessions WHERE active=1")==1);
            }finally{release(next);}
        }
        File dir=Files.createTempDirectory("acol-recovery-full-").toFile();
        Main first=open(dir,"boot-a");
        try{
            first.normalTrack.state=1;first.recorder.begin(first.normalTrack,reading(10000,5000,true));first.recorder.append(first.normalTrack,reading(13000,5008,true));first.recorder.finish(first.normalTrack,"full_tail_confirmed");
            JSONObject manual=first.store.recordBatteryHistory(new JSONObject().put("cycles",2),1014000);
            check(!manual.getJSONObject("snapshot").has("tailRm"));
            JSONArray trend=first.store.history("battery_history_trend",new JSONArray()).getJSONArray("items");
            check(!trend.getJSONObject(0).has("tailRm")&&!trend.getJSONObject(1).has("tailRm"));
            check(scalar(first,"SELECT COUNT(*) FROM battery_history WHERE snapshot LIKE '%tailRm%'")==0);
            long id=trend.getJSONObject(0).getLong("id");
            JSONObject legacy=new JSONObject().put("tailRm",5008).put("rawFcc",4880).put("qmax",6070).put("recordFcc",5130).put("nearActual",new JSONArray().put("rawFcc"));
            first.db.execSQL("UPDATE battery_history SET snapshot=? WHERE id=?",new Object[]{legacy.toString(),id});
            JSONObject detail=first.store.history("battery_history_detail",new JSONArray().put(id)).getJSONObject("item").getJSONObject("snapshot");
            check(!detail.has("tailRm")&&detail.getInt("mappedFcc")==5008);
            JSONObject card=first.store.history("battery_history",new JSONArray().put(0).put(0)).getJSONArray("items").getJSONObject(1);
            check(!card.has("source_session")&&!card.getJSONObject("snapshot").has("qmax"));
            check(card.getJSONObject("snapshot").getInt("mappedFcc")==5008&&card.getJSONObject("snapshot").getInt("recordFcc")==5130);
            trend=first.store.history("battery_history_trend",new JSONArray()).getJSONArray("items");
            check(trend.getJSONObject(0).getInt("fcc")==5008&&!trend.getJSONObject(0).has("tailRm"));
            check(trend.getJSONObject(0).getInt("recordFcc")==5130&&!trend.getJSONObject(0).has("qmax"));
            check(scalar(first,"SELECT COUNT(*) FROM battery_history WHERE snapshot LIKE '%tailRm%'")==1);
        }finally{release(first);}
        Main next=open(dir,"boot-a");
        try{
            Core.Reading r=reading(14000,5008,true);r.full=true;next.recorder.recover(next.normalTrack,r);
            check(next.normalTrack.session<0&&next.normalTrack.state==2&&scalar(next,"SELECT COUNT(*) FROM sessions WHERE active=1")==0);
        }finally{release(next);}

        File logDir=Files.createTempDirectory("acol-recovery-charge-log-").toFile();
        long loggedId;
        Main logged=open(logDir,"boot-a");
        try{
            logged.normalTrack.state=1;Core.Reading observed=reading(10000,5000,true);Core.applyTail(observed,4490,0,1);
            observed.chargingProtocol="DCP";
            logged.recorder.begin(logged.normalTrack,observed);loggedId=logged.normalTrack.session;
            check("DCP".equals(logged.store.detailRecord(loggedId).getString("charging_protocol")));
            Core.Reading negotiated=reading(11000,5001,true);negotiated.chargingProtocol="UFCS";
            negotiated.chargingPowerMw=66000;
            logged.recorder.observeProtocol(logged.normalTrack,negotiated);
        }finally{release(logged);}
        Main restored=open(logDir,"boot-a");
        try{
            restored.recorder.recover(restored.normalTrack,reading(12000,5001,true));
            check(restored.normalTrack.session==loggedId&&restored.normalTrack.fullGate.progress(12000)==0);
            check("UFCS".equals(restored.store.detailRecord(loggedId).getString("charging_protocol")));
            check(restored.store.detailRecord(loggedId).getInt("charging_power_mw")==66000);
            Core.Reading changed=reading(13000,5200,true);changed.chargingProtocol="USB PD PPS";
            changed.chargingPowerMw=55000;
            restored.recorder.append(restored.normalTrack,changed);
            check("USB PD PPS".equals(restored.normalTrack.liveProtocol)&&restored.normalTrack.livePowerMw==55000);
            restored.recorder.append(restored.normalTrack,reading(14000,5300,false));
            restored.recorder.finish(restored.normalTrack,"unplugged");
            check("UFCS".equals(restored.store.detailRecord(loggedId).getString("charging_protocol")));
            check(restored.store.detailRecord(loggedId).getInt("charging_power_mw")==66000);
            restored.normalTrack.state=0;
            restored.recorder.begin(restored.normalTrack,reading(15000,5300,false));
            check(restored.store.detailRecord(restored.normalTrack.session).isNull("charging_protocol"));
            check(restored.store.detailRecord(restored.normalTrack.session).isNull("charging_power_mw"));
        }finally{release(restored);}
    }

    static void rebootResume()throws Exception{
        for(boolean online:new boolean[]{false,true}){
            File dir=Files.createTempDirectory("acol-recovery-reboot-").toFile();
            Core.Reading initial=reading(10000,5000,online),before=reading(40000,4990,online);
            long id;
            Main first=open(dir,"boot-a");
            try{first.normalTrack.state=online?1:0;first.recorder.begin(first.normalTrack,initial);first.recorder.append(first.normalTrack,before);id=first.normalTrack.session;}finally{release(first);}
            Core.Reading after=reading(1000,4980,online);after.wall=before.wall+30000;
            long resumedX=before.elapsed-initial.elapsed+after.wall-before.wall;
            Main next=open(dir,"boot-b");
            try{
                next.recorder.recover(next.normalTrack,after);
                check(next.normalTrack.session==id&&next.normalTrack.startWall==initial.wall&&scalar(next,"SELECT COUNT(*) FROM sessions")==1);
                check(scalar(next,"SELECT x FROM samples ORDER BY x DESC LIMIT 1")==resumedX);
                check(scalar(next,"SELECT COUNT(*) FROM samples WHERE (quality&"+Core.REBOOT_GAP+")!=0 AND interval_ms IS NULL")==1);
                if(!online)check(scalar(next,"SELECT power IS NULL FROM samples ORDER BY x DESC LIMIT 1")==1);
            }finally{release(next);}
            Main twice=open(dir,"boot-b");
            try{
                Core.Reading later=reading(after.elapsed+1000,4970,online);later.wall=after.wall+1000;
                twice.recorder.recover(twice.normalTrack,later);check(twice.normalTrack.session==id&&scalar(twice,"SELECT x FROM samples ORDER BY x DESC LIMIT 1")==resumedX+later.elapsed-after.elapsed);
            }finally{release(twice);}
        }
    }

    static void damagedCheckpointAndRollback()throws Exception{
        File dir=Files.createTempDirectory("acol-recovery-rollback-").toFile();
        long id;
        Main first=open(dir,"boot-a");
        try{
            first.normalTrack.state=0;first.recorder.begin(first.normalTrack,reading(10000,5000,false));id=first.normalTrack.session;
            first.db.execSQL("UPDATE runtime SET value='{' WHERE key='session_progress_v1'");
            first.db.execSQL("CREATE TRIGGER fail_update BEFORE UPDATE OF end_elapsed ON sessions BEGIN SELECT RAISE(ABORT,'injected write failure'); END");
        }finally{release(first);}
        Main failed=open(dir,"boot-a");
        try{
            try{failed.recorder.recover(failed.normalTrack,reading(13000,4997,false));throw new AssertionError("expected SQL failure");}catch(RuntimeException expected){}
            check(scalar(failed,"SELECT COUNT(*) FROM samples")==1&&scalar(failed,"SELECT active FROM sessions")==1);
            failed.db.execSQL("DROP TRIGGER fail_update");
        }finally{release(failed);}
        Main retry=open(dir,"boot-a");
        try{
            retry.recorder.recover(retry.normalTrack,reading(13000,4997,false));
            check(retry.normalTrack.session==id&&scalar(retry,"SELECT COUNT(*) FROM samples")==2&&retry.deferred.pending(id));
        }finally{release(retry);}
    }

    static void standaloneGameWaitsForReadings()throws Exception{
        File dir=Files.createTempDirectory("acol-recovery-game-only-").toFile();
        Files.createFile(new File(dir,"recording.disabled").toPath());
        long id;
        // Must keep the real kernel boot ID so Main's constructor recognizes fast_discharge in the same boot.
        Main first=open(dir);
        try{
            first.gameMode.rememberFast(true);
            first.syncGameSampling();first.recorder.begin(first.gameTrack,reading(10000,5000,false));
            id=first.gameTrack.session;
        }finally{release(first);}
        Main next=open(dir);
        try{
            next.recoverWhenReady(reading(11000,Double.NaN,false));
            check(next.fastEnabled&&!next.recordingEnabled&&!next.powerReady&&next.powerRetryAt>11000&&scalar(next,"SELECT COUNT(*) FROM samples")==1);
            next.recoverWhenReady(reading(16000,4998,false));
            check(next.powerReady&&next.gameTrack.session==id&&next.normalTrack.session<0&&scalar(next,"SELECT COUNT(*) FROM sessions")==1);
        }finally{release(next);}
    }

    static Core.Reading tailReading(long elapsed,double mv,double current){
        Core.Reading r=reading(elapsed,5000,true);r.cellCount=1;r.vmin=r.vmax=r.cell1=mv;r.cell2=Double.NaN;r.current=current;return r;
    }

    static Core.Reading plateau(long t){
        Core.Reading r=tailReading(t,4400,t<=60000?-60:-3600);
        Core.applyTail(r,4450,1,1);
        r.pct=t<12000?99:100;r.rm=t<12000?5999:t<60000?6000:6100;
        return r;
    }
    static void lockedTailCapacity()throws Exception{
        for(boolean unplug:new boolean[]{false,true}){
            File dir=Files.createTempDirectory("acol-tail-capacity-").toFile();
            Main m=open(dir,"boot-a");
            long id;
            try{
                m.normalTrack.state=1;m.stableOnline=true;
                m.recorder.begin(m.normalTrack,plateau(0));id=m.normalTrack.session;
                m.normalTrack.sampling.sampled(1,0);
                for(long t=3000;t<=60000;t+=3000)m.collectStable(plateau(t),false,t);
                check(m.normalTrack.fullGate.confirmed()&&m.normalTrack.session==id);
                check(m.store.latestRecordFcc()==null&&scalar(m,"SELECT COUNT(*) FROM battery_history")==0);
                if(unplug){
                    for(long t=63000;t<=87000;t+=3000)m.collectStable(plateau(t),false,t);
                    Core.Reading end=plateau(90000);end.online=false;
                    m.recorder.append(m.normalTrack,end);
                    m.recorder.finish(m.normalTrack,"unplugged");
                }else{
                    for(long t=63000;t<120000;t+=3000)m.collectStable(plateau(t),false,t);
                    check(m.normalTrack.session==id&&m.normalTrack.fullGate.confirmed());
                    m.collectStable(plateau(120000),false,120000);
                    check(m.normalTrack.state==2);
                }
                check(scalar(m,"SELECT COUNT(*) FROM sessions WHERE reason='full_tail_confirmed' AND active=0")==1);
                check(scalar(m,"SELECT end_elapsed FROM sessions WHERE id="+id)==(unplug?90000:120000));
                int expected=unplug?6026:6053;
                check(m.store.latestRecordFcc()==expected&&m.store.tailCapacity(id)==expected);
                long history=scalar(m,"SELECT id FROM battery_history WHERE source_session="+id);
                check(m.store.history("battery_history_detail",new JSONArray().put(history)).getJSONObject("item")
                    .getJSONObject("snapshot").getInt("recordFcc")==expected);
                m.db.execSQL("UPDATE battery_history SET snapshot='{}' WHERE id=?",new Object[]{history});
                check(m.store.history("battery_history",new JSONArray().put(0).put(0)).getJSONArray("items")
                    .getJSONObject(0).getJSONObject("snapshot").getInt("recordFcc")==expected);
                check(m.store.history("battery_history_trend",new JSONArray()).getJSONArray("items")
                    .getJSONObject(0).getInt("recordFcc")==expected);
                check(m.store.history("battery_history_detail",new JSONArray().put(history)).getJSONObject("item")
                    .getJSONObject("snapshot").getInt("recordFcc")==expected);
            }finally{release(m);}
        }
    }

    static void completedTailAtStableCurrent()throws Exception{
        File dir=Files.createTempDirectory("acol-recovery-tail-standby-").toFile();Main m=open(dir,"boot-a");
        try{
            m.normalTrack.state=1;m.stableOnline=true;m.recorder.begin(m.normalTrack,tailReading(0,4400,-75));m.normalTrack.sampling.sampled(1,0);
            for(long t=3000;t<=630000;t+=3000)m.collectStable(tailReading(t,4400,-75),false,t);
            check(m.normalTrack.state==2&&m.normalTrack.session<0&&scalar(m,"SELECT COUNT(*) FROM battery_history")==1&&scalar(m,"SELECT COUNT(*) FROM sessions WHERE active=1")==0);
        }finally{release(m);}
        Main recovered=open(dir,"boot-a");
        try{
            recovered.stableOnline=true;recovered.recoverTracks(tailReading(645000,4399,-75));check(recovered.normalTrack.state==2&&recovered.normalTrack.session<0);
            recovered.collectStable(tailReading(660000,4399,-201),false,660000);check(recovered.normalTrack.state==2&&recovered.normalTrack.session<0);
            recovered.collectStable(tailReading(675000,4399,-200),false,675000);
            recovered.collectStable(tailReading(690000,4399,-201),false,690000);check(recovered.normalTrack.state==2&&recovered.normalTrack.session<0);
            recovered.collectStable(tailReading(705000,4399,-201),false,705000);
            check(recovered.normalTrack.state==1&&recovered.normalTrack.session>0&&scalar(recovered,"SELECT COUNT(*) FROM battery_history")==1&&scalar(recovered,"SELECT COUNT(*) FROM sessions WHERE active=1 AND kind='charge'")==1);
        }finally{release(recovered);}
    }

    static void recordPagination()throws Exception{
        File dir=Files.createTempDirectory("acol-history-page-").toFile();
        RecordStore store=new RecordStore(dir);
        try(android.database.sqlite.SQLiteDatabase db=store.db){
            store.upgrade();
            for(int id=1;id<=46;id++)db.execSQL("INSERT INTO sessions(id,kind,active,fast_seconds) VALUES(?,'discharge',?,?)",new Object[]{id,id<=2?1:0,id==1?1:0});
            JSONArray args=new JSONArray().put(1).put(0).put(0).put(0).put(0);
            JSONArray first=store.list(args,0,1).getJSONArray("records");
            check(first.length()==30&&first.getJSONObject(0).getInt("id")==1&&first.getJSONObject(1).getInt("id")==2);
            int last=first.getJSONObject(first.length()-1).getInt("id");check(last==19);
            args.put(1,last).put(1).put(2);
            JSONArray second=store.list(args,0,1).getJSONArray("records");
            check(second.length()==16);for(int i=0;i<second.length();i++)check(second.getJSONObject(i).getInt("id")==18-i);
            args.put(1,1).put(6,0);
            check(store.list(args,0,1).getJSONArray("records").getJSONObject(0).getInt("id")==2);
            // The battery clock lags the independent performance stream. A CSV reader freezes
            // its boundary on page one, before another performance point arrives.
            db.execSQL("UPDATE sessions SET start_elapsed=0,end_elapsed=500 WHERE id=1");
            for(long x:new long[]{0,500,1000,1500})
                db.execSQL("INSERT INTO performance_samples(session,x,data) VALUES(1,?,?)",new Object[]{x,"["+x+"]"});
            JSONObject page=store.performancePoints(1,0,2);
            long end=page.getLong("performanceThrough");
            check(page.getBoolean("more")&&end==1500&&page.getLong("end")==end);
            db.execSQL("UPDATE sessions SET end_elapsed=2500 WHERE id=1");
            check(store.performancePoints(1,0,2).getLong("performanceThrough")==end);
            db.execSQL("INSERT INTO performance_samples(session,x,data) VALUES(1,2000,'[2000]')");
            JSONArray tail=store.performancePoints(1,page.getLong("cursor"),8000).getJSONArray("points");
            check(tail.length()==3&&tail.getJSONArray(1).getLong(0)==end&&tail.getJSONArray(2).getLong(0)>end);
        }
    }

    static void gameSchedule(double power,double performance)throws Exception{
        Main m=open(Files.createTempDirectory("acol-game-clock-").toFile(),"game-test");
        try{
            m.settings=SettingsStore.decode(gameSettings(power,performance));m.fastEnabled=true;m.normalTrack.state=0;m.configureSampling(false);
            long base=SystemClock.elapsedRealtime();m.recorder.begin(m.normalTrack,reading(base,5000,false));m.normalTrack.sampling.sampled(0,base);long ordinary=m.normalTrack.session;
            m.syncGameSampling();m.recorder.begin(m.gameTrack,reading(base,5000,false));m.gameTrack.sampling.sampled(0,base);long game=m.gameTrack.session,stats=m.gameTrack.fastStatsNext;
            m.gameTrack.fastStatsPrevious.wall-=3000;
            int perfCount=1;
            for(int tenth=1;tenth<=600;tenth++){
                long now=base+tenth*100,last=m.performanceCadence.last;
                if(now>=m.normalTrack.sampling.next){m.recorder.append(m.normalTrack,reading(now,5000,false));m.normalTrack.sampling.sampled(0,now);}
                m.collectGame(reading(now,5000,false),false,now);
                if(m.performanceCadence.last!=last)perfCount++;
            }
            check(scalar(m,"SELECT COUNT(*) FROM samples WHERE session="+game)==1+60000/Math.round(power*1000));
            check(scalar(m,"SELECT COUNT(*) FROM samples WHERE session="+ordinary)==1);
            check(perfCount==1+60000/Math.round(performance*1000)&&m.gameTrack.fastStatsNext==stats+60000);
            check(m.store.performancePoints(game,0,8000).getLong("intervalMs")==Math.round(performance*1000));
            m.stopGame(reading(base+60000,5000,false),"fast_stopped");m.fastEnabled=false;m.configureSampling(false);
            check(m.normalTrack.session==ordinary&&m.normalTrack.sampling.next==base+120000&&scalar(m,"SELECT active FROM sessions WHERE id="+ordinary)==1&&scalar(m,"SELECT active FROM sessions WHERE id="+game)==0);
        }finally{release(m);}
    }

    static void gameMissingEndReadings()throws Exception{
        Main m=open(Files.createTempDirectory("acol-game-end-").toFile(),"game-test");
        try{
            m.fastEnabled=true;m.configureSampling(false);
            m.recorder.begin(m.gameTrack,reading(10000,5000,false));
            long id=m.gameTrack.session;
            Core.Reading minute=reading(70000,4900,false);minute.pct=Double.NaN;
            m.recorder.sampleFastStats(m.gameTrack,minute,false);
            check(scalar(m,"SELECT COUNT(*) FROM sessions WHERE id="+id+" AND end_elapsed=70000 AND pct_end=50 AND rm_end=4900")==1);
            Core.Reading next=reading(130000,Double.NaN,false);next.pct=48;
            m.recorder.sampleFastStats(m.gameTrack,next,false);
            check(scalar(m,"SELECT COUNT(*) FROM sessions WHERE id="+id+" AND end_elapsed=130000 AND pct_end=48 AND rm_end=4900")==1);
            Core.Reading invalid=reading(190000,4700,false);invalid.pct=101;
            m.recorder.sampleFastStats(m.gameTrack,invalid,false);
            check(scalar(m,"SELECT COUNT(*) FROM sessions WHERE id="+id+" AND end_elapsed=190000 AND pct_end=48 AND rm_end=4700")==1);
            m.stopGame(reading(195000,Double.NaN,false),"fast_stopped");
            check(scalar(m,"SELECT COUNT(*) FROM sessions WHERE id="+id+" AND active=0 AND end_elapsed=195000 AND pct_end=48 AND rm_end=4700")==1);
            check(scalar(m,"SELECT COUNT(*) FROM samples WHERE session="+id+" AND x=185000 AND pct IS NULL AND rm IS NULL")==1);
        }finally{release(m);}
    }

    static void gameChargingReuse()throws Exception{
        Main m=open(Files.createTempDirectory("acol-game-charge-").toFile(),"game-test");
        try{
            m.settings=SettingsStore.decode(gameSettings(0.5,5));m.recordingEnabled=true;m.fastEnabled=true;m.stableOnline=true;m.normalTrack.state=1;m.configureSampling(false);
            long base=SystemClock.elapsedRealtime()+10000;
            Core.Reading first=reading(base,5000,true);m.recorder.begin(m.normalTrack,first);m.normalTrack.sampling.sampled(1,base);m.collectGame(first,false,base);
            long charge=m.normalTrack.session,game=m.gameTrack.session;
            Core.Reading cached=reading(base+1600,5000,true);cached.current=-350;cached.chargingProtocol="SUPERVOOC";
            m.collectGame(cached,false,cached.elapsed);m.collectStable(null,false,base+2000);
            check("SUPERVOOC".equals(m.store.detailRecord(charge).getString("charging_protocol")));
            check(m.store.detailRecord(game).isNull("charging_protocol"));
            check(m.normalTrack.previous==cached&&m.gameTrack.previous==cached&&m.normalTrack.sampling.next==base+4000&&m.gameTrack.sampling.next==base+2100);
            check(scalar(m,"SELECT COUNT(*) FROM samples WHERE session="+charge)==2&&scalar(m,"SELECT COUNT(*) FROM samples WHERE session="+game)==2);
        }finally{release(m);}
    }

    static void settingsAndSchemaUpgrade()throws Exception{
        JSONObject decodedLegacy=SettingsStore.decode(new JSONArray("[5,30,560,1,300,450,50,60,2,15,7,1,2]"));
        check(decodedLegacy.getDouble("performanceSeconds")==decodedLegacy.getDouble("fastSeconds"));
        for(int index:new int[]{10,13})for(Object bad:new Object[]{0,0.4,20.1,1.05}){
            JSONArray v=gameSettings(10,10);v.put(index,bad);
            try{SettingsStore.decode(v);throw new AssertionError("Invalid sampling interval accepted");}catch(java.io.IOException expected){}
        }
        for(Object invalid:new Object[]{0,0.9,10.1,1.05}){
            JSONArray v=new JSONArray("[5,30,560,1,300,450,50,60,2,15,10,1,10]");v.put(12,invalid);
            try{SettingsStore.decode(v);throw new AssertionError("Invalid charging interval accepted");}catch(java.io.IOException expected){}
        }

        File directory=Files.createTempDirectory("acol-settings-upgrade-").toFile();Main m=open(directory,"game-test");long id;
        try{
            m.settings=SettingsStore.decode(gameSettings(10,2));m.fastEnabled=true;m.normalTrack.state=0;m.configureSampling(false);
            long now=SystemClock.elapsedRealtime();m.recorder.begin(m.normalTrack,reading(now,5000,false));m.normalTrack.sampling.sampled(0,now);id=m.normalTrack.session;
            m.syncGameSampling();m.recorder.begin(m.gameTrack,reading(now,5000,false));m.gameTrack.sampling.sampled(0,now);
            long powerNext=m.gameTrack.sampling.next,stats=m.gameTrack.fastStatsNext,game=m.gameTrack.session;
            m.cellProfile.count=2;
            check(m.cellProfile.doubleCellCurrent);
            check(!m.cellProfile.setDoubleCurrent(new JSONObject(),new JSONArray().put(0)).getBoolean("doubleCellCurrent"));
            check(m.normalTrack.session==id&&m.gameTrack.session==game&&m.gameTrack.sampling.next==powerNext);
            save(m,gameSettings(10,5));check(m.normalTrack.session==id&&m.gameTrack.sampling.next==powerNext&&m.gameTrack.fastStatsNext==stats);
            long perfNext=m.performanceCadence.next;
            save(m,gameSettings(3,5));check(m.normalTrack.session==id&&m.performanceCadence.next==perfNext&&m.gameTrack.sampling.next==now+3000);
            save(m,new JSONArray("[5,30,560,1,300,450,50,60,2,15,3,1,2]"));check(m.settings.getInt("performanceSeconds")==5);
            m.db.execSQL("ALTER TABLE sessions DROP COLUMN performance_seconds");
            m.db.execSQL("ALTER TABLE sessions DROP COLUMN charging_protocol");
            m.db.execSQL("ALTER TABLE sessions DROP COLUMN charging_power_mw");m.db.setVersion(10);
        }finally{release(m);}
        m=open(directory,"game-test");
        try{
            check(m.settings.getInt("performanceSeconds")==5&&!m.settings.getBoolean("gaugeIntervalOverride")&&scalar(m,"SELECT performance_seconds FROM sessions WHERE fast_seconds>0")==3);
            check(scalar(m,"SELECT COUNT(*) FROM sessions WHERE charging_protocol IS NOT NULL")==0);
            check(scalar(m,"SELECT COUNT(*) FROM sessions WHERE charging_power_mw IS NOT NULL")==0);
            check(!m.cellProfile.doubleCellCurrent);
        }finally{release(m);}
    }

    static void halfChargeCurrent()throws Exception{
        File dir=Files.createTempDirectory("acol-half-current-").toFile();
        Main m=open(dir,"half-test");
        try{
            m.cellProfile.count=1;
            check(!m.cellProfile.halveCharging());
            m.cellProfile.setHalfCurrent(new JSONObject(),new JSONArray().put(1));
            m.normalTrack.state=1;
            for(int i=0;i<3;i++){
                if(i==2)m.cellProfile.setHalfCurrent(new JSONObject(),new JSONArray().put(0));
                Core.Reading r=reading(10000+i*1000,4500+i,true);
                r.cellCount=1;r.vmin=r.vmax=r.cell1=4000;r.cell2=Double.NaN;
                r.current=i==1?1800:-3600;
                m.cellProfile.applyDisplayMode(r);
                if(i==0)m.recorder.begin(m.normalTrack,r);else m.recorder.append(m.normalTrack,r);
            }
            long id=m.normalTrack.session;
            check(scalar(m,"SELECT COUNT(*) FROM samples WHERE (quality&1024)!=0")==2);
            check(scalar(m,"SELECT COUNT(*) FROM samples WHERE x=1000 AND current=-1800 AND power=-7.2")==1);
            JSONObject page=new JSONObject();
            m.store.rawPoints(page,id,0,2000,-1);
            JSONArray negative=page.getJSONArray("points").getJSONArray(1);
            close(negative.getDouble(3),-1800);close(negative.getDouble(5),-7.2);
            check((negative.getInt(6)&Core.HALF_CHARGE_CURRENT)!=0);
            Core.Reading resumed=m.recorder.lastSample(id,10000,1010000,1);
            check(!resumed.halfChargeCurrent);close(resumed.chargingCurrent(),3600);
            JSONObject summary=new JSONObject();
            m.store.signalRanges(summary,id,0,2000,true,false);
            JSONArray range=summary.getJSONObject("ranges").getJSONArray("displayCurrent");
            close(range.getDouble(0),-900);close(range.getDouble(1),3600);
            m.db.execSQL("UPDATE sessions SET active=0 WHERE id=?",new Object[]{id});
            JSONObject integral=m.store.chargeIntegral(id,1010000,2000);
            close(integral.getDouble("mah"),.5);close(integral.getDouble("displayMah"),.5);
            m.cellProfile.setHalfCurrent(new JSONObject(),new JSONArray().put(1));
        }finally{release(m);}
        m=open(dir,"half-test");
        try{
            m.cellProfile.count=1;check(m.cellProfile.halveCharging());
            m.cellProfile.count=2;check(!m.cellProfile.halveCharging());
        }finally{release(m);}
    }

    static void firstDischargeAfterUnplug()throws Exception{
        File dir=Files.createTempDirectory("acol-unplug-delay-").toFile();
        Main m=open(dir,"unplug-delay");
        long charge;
        try{
            m.normalTrack.state=1;
            m.recorder.begin(m.normalTrack,reading(10000,4970,true));
            charge=m.normalTrack.session;
            m.saveDischargeDelay(false,13000);
            m.recorder.append(m.normalTrack,reading(13000,4980,false));
            m.recorder.finish(m.normalTrack,"unplugged");
            check(scalar(m,"SELECT end_elapsed FROM sessions WHERE id="+charge)==13000);
        }finally{release(m);}
        m=open(dir,"unplug-delay");
        try{
            m.recordingEnabled=true;
            m.stableOnline=false;
            Core.Reading early=reading(22000,4979,false);
            m.restoreDischargeDelay(early);
            m.recorder.recover(m.normalTrack,early);
            m.collectStable(early,true,22000);
            check(m.normalTrack.session<0&&scalar(m,"SELECT COUNT(*) FROM sessions")==1);
            m.collectStable(reading(23000,4978,false),false,23000);
            check(m.normalTrack.session>0&&m.normalTrack.session!=charge);
            check(scalar(m,"SELECT start_elapsed FROM sessions WHERE kind='discharge'")==23000);
            check(scalar(m,"SELECT COUNT(*) FROM samples WHERE session="+m.normalTrack.session+" AND x=0")==1);
        }finally{release(m);}
    }

    static void persistentDisplayToggles()throws Exception{
        File dir=Files.createTempDirectory("acol-display-toggle-").toFile();
        Main m=open(dir);
        try{
            check(!m.powerIndicator.state.enabled&&!m.settings.optBoolean(RecordNotification.SETTING));
            m.savePowerDisplayEnabled(true);
            m.settingsStore.setDischargeNotification(new JSONArray().put(1));
        }finally{release(m);}
        m=open(dir);
        try{
            check(m.powerIndicator.state.enabled&&m.settings.optBoolean(RecordNotification.SETTING));
            m.settingsStore.setDischargeNotification(new JSONArray().put(0));
        }finally{release(m);}
        m=open(dir);
        try{
            check(m.powerIndicator.state.enabled&&!m.settings.optBoolean(RecordNotification.SETTING));
            m.settingsStore.setDischargeNotification(new JSONArray().put(1));
            m.settingsStore.reset();
            check(!m.powerIndicator.state.enabled&&!m.settings.optBoolean(RecordNotification.SETTING));
        }finally{release(m);}
        m=open(dir);
        try{
            check(!m.powerIndicator.state.enabled&&!m.settings.optBoolean(RecordNotification.SETTING));
        }finally{release(m);}
    }

    static void homeDischargeUsage()throws Exception{
        Main m=open(Files.createTempDirectory("acol-home-discharge-").toFile());
        java.util.TimeZone previous=java.util.TimeZone.getDefault();
        try{
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"));
            long hour=3600000L,day=24*hour,wall=20000*day+23*hour;
            String sql="INSERT INTO sessions(id,kind,start_wall,start_elapsed,boot,end_elapsed,active,fast_seconds) VALUES(?,?,?,?,?,?,?,?)";
            m.db.execSQL(sql,new Object[]{1,"discharge",wall,0,m.boot,26*hour,0,0});
            m.db.execSQL(sql,new Object[]{2,"discharge",wall,0,m.boot,26*hour,0,1});
            m.db.execSQL(sql,new Object[]{3,"charge",wall,0,m.boot,26*hour,0,0});
            m.db.execSQL(sql,new Object[]{4,"discharge",wall,0,m.boot,2*hour,1,0});
            m.deferred.saveScreenSpans(1,java.util.Arrays.asList(
                new ScreenUsage.Span(wall,wall+2*hour,true),new ScreenUsage.Span(wall+24*hour,wall+25*hour,true)));
            m.deferred.saveScreenSpans(4,java.util.Collections.singletonList(new ScreenUsage.Span(wall,wall+2*hour,true)));
            JSONObject req=new JSONObject().put("action","home_discharge_usage");
            m.recordingEnabled=true;m.powerReady=true;m.stableOnline=true;
            JSONObject charging=m.server.dispatch(req);
            check(charging.getLong("recordId")==1&&charging.getBoolean("known")&&charging.getJSONArray("hours").length()==24);
            check(charging.getJSONArray("hours").getLong(23)==2*hour&&charging.getJSONArray("hours").getLong(0)==hour);
            check(charging.getJSONArray("days").getJSONObject(0).getInt("coveredHours")==1<<23);
            check(charging.getJSONArray("days").getJSONObject(1).getInt("coveredHours")==((1<<23)|1));
            m.deferred.saveScreenApps(1,java.util.Arrays.asList(
                new ScreenUsage.AppSpan(wall,wall+hour/2,"test.first"),
                new ScreenUsage.AppSpan(wall+hour/2,wall+2*hour,"test.next"),
                new ScreenUsage.AppSpan(wall+24*hour,wall+25*hour,"test.later")));
            m.deferred.saveScreenApps(4,java.util.Collections.singletonList(new ScreenUsage.AppSpan(wall,wall+2*hour,"test.active")));
            JSONObject apps=new JSONObject().put("action","hour_apps");
            JSONArray args=new JSONArray().put(charging.getLong("recordId")).put(wall).put(wall+hour);
            apps.put("args",args);
            check(m.server.dispatch(apps).getJSONArray("segments").length()==2);
            args.put(1);
            JSONObject times=m.server.dispatch(apps).getJSONObject("confirmedMs");
            check(times.length()==2&&times.getLong("test.first")==hour/2&&times.getLong("test.next")==hour/2);
            args.put(1,wall+24*hour).put(2,wall+25*hour);
            check(m.server.dispatch(apps).getJSONObject("confirmedMs").getLong("test.later")==hour);
            // App spans may cover unconfirmed gaps or time the screen was off.
            long a=wall+2*hour;
            m.deferred.saveScreenSpans(1,java.util.Arrays.asList(
                new ScreenUsage.Span(a,a+10000,true),new ScreenUsage.Span(a+10000,a+20000,false),
                new ScreenUsage.Span(a+30000,a+60000,true)));
            m.deferred.saveScreenApps(1,java.util.Arrays.asList(
                new ScreenUsage.AppSpan(a,a+20000,"test.partial"),new ScreenUsage.AppSpan(a+20000,a+30000,"test.gap"),
                new ScreenUsage.AppSpan(a+30000,a+40000,Core.OFF),new ScreenUsage.AppSpan(a+40000,a+hour,"test.partial")));
            args.put(1,a).put(2,a+hour);
            times=m.server.dispatch(apps).getJSONObject("confirmedMs");
            check(times.length()==1&&times.getLong("test.partial")==30000);
            m.candidate=reading(0,5000,false);
            check(m.server.dispatch(req).getLong("recordId")==0);
            m.candidate=null;m.stableOnline=false;m.normalTrack.state=0;
            check(m.server.dispatch(req).getLong("recordId")==0);
            m.normalTrack.session=4;m.normalTrack.previous=reading(hour,5000,false);
            JSONObject discharging=m.server.dispatch(req);
            check(discharging.getLong("recordId")==4&&discharging.getBoolean("known"));
            check(discharging.getJSONArray("hours").getLong(23)==hour&&discharging.getJSONArray("hours").getLong(0)==0);
            check(discharging.getLong("settledEnd")==wall+hour);
            args.put(0,discharging.getLong("recordId")).put(1,wall).put(2,wall+hour);
            times=m.server.dispatch(apps).getJSONObject("confirmedMs");
            check(times.length()==1&&times.getLong("test.active")==hour);
            args.put(1,wall+hour).put(2,wall+2*hour);
            check(m.server.dispatch(apps).getJSONObject("confirmedMs").length()==0);
            m.powerReady=false;
            check(!m.server.dispatch(req).getBoolean("known"));
        }finally{
            java.util.TimeZone.setDefault(previous);
            release(m);
        }
    }

    public static void main(String[] args)throws Exception{
        context=Admin.context();
        homeDischargeUsage();
        persistentDisplayToggles();
        firstDischargeAfterUnplug();
        halfChargeCurrent();
        if(args.length==1&&"half-current".equals(args[0])){
            System.out.println("Single-cell current: SQLite and persistence passed");
            System.exit(0);
        }
        recordPagination();lockedTailCapacity();completedTailAtStableCurrent();sameBootAndLegacy();fastMinuteAnchor();splitAndTail();
        rebootResume();damagedCheckpointAndRollback();standaloneGameWaitsForReadings();
        gameSchedule(20,0.5);gameSchedule(0.5,1.1);gameMissingEndReadings();gameChargingReuse();settingsAndSchemaUpgrade();
        System.out.println("DaemonDatabase: SQLite recovery, reboot resume, rollback, game clocks, charging reuse and schema upgrade passed");
        System.exit(0);
    }
}
