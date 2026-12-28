package cn.astriafr.acobattery.daemon;

import android.content.Context;
import android.database.Cursor;
import android.os.Looper;
import android.os.SystemClock;
import java.io.File;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.*;

/** Android/SQLite integration in an explicitly isolated directory; no production records. */
public final class DeferredStatsTest {
    static void check(boolean value,String why){if(!value)throw new AssertionError(why);}
    static long base,wall;
    static Core.Reading reading(long x,double rm,boolean online){Core.Reading r=new Core.Reading();r.elapsed=base+x;r.wall=wall+x;r.rm=rm;r.pct=80;r.current=online?-300:300;r.cell1=r.cell2=r.vmin=r.vmax=4000;r.online=online;return r;}
    static long count(Main m,String sql){try(Cursor c=m.db.rawQuery(sql,null)){c.moveToFirst();return c.getLong(0);}}
    static double amount(Main m,long id,String field){try(Cursor c=m.db.rawQuery("SELECT SUM("+field+") FROM apps WHERE session=?",new String[]{""+id})){c.moveToFirst();return c.getDouble(0);}}
    static void near(double a,double b,String why){check(Math.abs(a-b)<1e-7,why+": "+a+" != "+b);}
    static void close(Main m)throws Exception{m.usageSettlement.shutdown();m.performance.close();m.powerIndicator.close();m.db.close();m.lock.release();m.lockFile.close();}
    static Main open(Context ctx,File dir)throws Exception{Main m=new Main(ctx,new File(dir,"runtime"),dir);m.performance.close();m.normalTrack.sampling.interactive=true;return m;}
    static void ordinary(Context ctx,File dir)throws Exception{
        Main m=open(ctx,dir);List<Core.Event> events=new ArrayList<>(Arrays.asList(new Core.Event(wall,15,null),new Core.Event(wall,18,null),new Core.Event(wall,1,"a","A",1),new Core.Event(wall+60000,1,"b","B",2)));
        AtomicInteger reads=new AtomicInteger();m.deferred.reader=(a,b)->{reads.incrementAndGet();return events;};m.normalTrack.state=0;m.recorder.begin(m.normalTrack,reading(0,5000,false));long id=m.normalTrack.session;
        m.recorder.append(m.normalTrack,reading(120000,4990,false));check(count(m,"SELECT COUNT(*) FROM apps")==0,"no background attribution");check(count(m,"SELECT COUNT(*) FROM usage_raw")==2,"normal raw cadence");
        JSONObject initial=m.server.dispatch(new JSONObject().put("action","detail").put("args",new JSONArray().put(id)));
        check(initial.getBoolean("usagePending")&&initial.getJSONArray("apps").length()==0&&reads.get()==0,"first detail exposes pending accounting without blocking on event queries");
        m.deferred.capture(false,0);check(reads.get()==0,"screen off defers the initial batch");
        m.deferred.captureSchedule.screen(true,SystemClock.elapsedRealtime());
        m.deferred.capture(false,0);check(reads.get()==1,"initial batch read");m.deferred.capture(false,0);check(reads.get()==1,"no repeated event query before the 20-minute deadline");
        check(count(m,"SELECT COUNT(*) FROM apps")==0,"capture never calculates");m.deferred.capture(true,id);m.deferred.calculate(id);near(amount(m,id,"mah"),10,"first RM interval");near(amount(m,id,"ms"),120000,"usage duration");
        JSONObject settled=m.server.dispatch(new JSONObject().put("action","settle_usage").put("args",new JSONArray().put(id)));
        check(!settled.getBoolean("usagePending")&&settled.getJSONArray("apps").length()>0,"settlement completion returns ready totals");
        m.deferred.calculate(id);near(amount(m,id,"mah"),10,"cached result is idempotent");
        m.recorder.append(m.normalTrack,reading(240000,4980,false));m.deferred.capture(true,id);
        DeferredStats.Settlement stale=m.deferred.plan(id);
        m.db.execSQL("UPDATE usage_deferred SET event_revision=event_revision+1 WHERE session=?",new Object[]{id});
        m.deferred.commit(stale);near(amount(m,id,"mah"),10,"outdated event snapshot cannot write totals");
        m.deferred.calculate(id);near(amount(m,id,"mah"),20,"incremental result");
        near(amount(m,id,"energy_mwh"),Core.dischargeEnergyMwh(4000,4000,20),"energy formula preserved");
        check(m.deferred.intervalApps(id,0).getJSONArray("apps").getJSONArray(1).getString(1).equals("a"),"top app tie resolved deterministically");
        long revision=m.deferred.appRevision(id);m.db.execSQL("INSERT INTO usage_events VALUES(?,?,?,?,?,?)",new Object[]{id,wall+30000,1,"c","C",3});m.db.execSQL("UPDATE usage_deferred SET dirty=1 WHERE session=?",new Object[]{id});
        check(m.deferred.pending(id),"late-event repair is pending even without new RM samples");
        m.deferred.calculate(id);near(amount(m,id,"mah"),20,"late-event rebuild does not double count");check(m.deferred.appRevision(id)==revision+1,"repair invalidates frontend cache");
        check(count(m,"SELECT COUNT(*) FROM usage_events")>0&&count(m,"SELECT finalized FROM usage_deferred")==0,"active result retains inputs for later repair");
        close(m);m=open(ctx,dir);m.deferred.calculate(id);near(amount(m,id,"mah"),20,"persistent calculation cache");
        m.db.execSQL("UPDATE sessions SET pct_end=60 WHERE id=?",new Object[]{id});
        m.normalTrack.session=id;m.normalTrack.state=0;m.recorder.finish(m.normalTrack,"plugged");
        m.deferred.reader=(a,b)->Collections.singletonList(new Core.Event(wall+230000,1,"tail","Tail",4));
        long end=wall+240000;
        check(!m.deferred.readyTail(id,end+DeferredStats.TAIL_GRACE_MS-1),"tail check scheduled too early");
        check(m.deferred.readyTail(id,end+DeferredStats.TAIL_GRACE_MS),"tail check missing at grace boundary");
        m.deferred.capture(true,id,end+DeferredStats.TAIL_GRACE_MS-1);m.deferred.calculate(id);
        check(count(m,"SELECT finalized FROM usage_deferred")==0&&m.deferred.pending(id),"already calculated record awaits a second read");
        long beforeTail=m.deferred.appRevision(id);
        m.deferred.capture(true,id,end+DeferredStats.TAIL_GRACE_MS);m.deferred.calculate(id);
        check(m.deferred.appRevision(id)==beforeTail+1,"late tail event repairs the saved attribution");
        check(count(m,"SELECT finalized FROM usage_deferred")==1&&!m.deferred.pending(id),"tail recheck allows finalization");
        check(count(m,"SELECT COUNT(*) FROM usage_events")==0&&count(m,"SELECT COUNT(*) FROM usage_raw")==0,"finalization releases inputs");
        m.deferred.saveEvents(Collections.singletonList(new DeferredStats.Pending(id,wall,wall+240000)),events);
        m.deferred.calculate(id);near(amount(m,id,"mah"),20,"stale capture cannot change finalized results");
        check(count(m,"SELECT COUNT(*) FROM usage_events")==0,"stale capture cannot restore deleted inputs");
        check(m.deferred.intervalApps(id,0).getJSONArray("apps").length()==3,"finalized intervals remain available");close(m);
    }
    static void game(Context ctx,File dir)throws Exception{
        wall=System.currentTimeMillis()-600000;
        Main m=open(ctx,dir);m.normalTrack.state=0;m.fastEnabled=true;m.syncGameSampling();
        m.recorder.begin(m.gameTrack,reading(0,5000,false));for(int i=1;i<=6;i++)m.recorder.append(m.gameTrack,reading(i*10000,5000-i,false));long id=m.gameTrack.session;
        check(count(m,"SELECT COUNT(*) FROM usage_raw WHERE session="+id)==2,"game stats only minute snapshots");check(count(m,"SELECT COUNT(*) FROM apps WHERE session="+id)==0,"game attribution deferred");
        m.db.execSQL("INSERT INTO usage_events VALUES(?,?,?,?,?,?)",new Object[]{id,wall,15,"","",0});m.db.execSQL("INSERT INTO usage_events VALUES(?,?,?,?,?,?)",new Object[]{id,wall,1,"game","Main",1});
        m.db.execSQL("UPDATE usage_deferred SET event_wall=? WHERE session=?",new Object[]{wall+60000,id});m.deferred.calculate(id);near(amount(m,id,"mah"),6,"game minute RM");
        // A charging endpoint must not suppress the following explicitly discharged interval.
        m.deferred.raw(id,base,reading(120000,5010,true),0,90000,false);m.deferred.raw(id,base,reading(180000,5005,false),0,90000,true);
        m.db.execSQL("UPDATE sessions SET active=0 WHERE id=?",new Object[]{id});
        DeferredStats backup=new DeferredStats(ctx,m.store,null);backup.reader=(a,b)->Collections.emptyList();backup.settleForBackup();
        near(amount(m,id,"mah"),11,"backup finishes game stats with charge gains excluded");
        check(count(m,"SELECT finalized FROM usage_deferred")==1&&count(m,"SELECT COUNT(*) FROM usage_events")==0,"backup marks complete and removes game events");
        backup.settleForBackup();near(amount(m,id,"mah"),11,"repeated backup does not recalculate finalized records");close(m);
    }
    static void gameFps(Context ctx,File dir,boolean backupFirst)throws Exception{
        wall=System.currentTimeMillis()-600000;
        Main m=open(ctx,dir);
        try{
            m.fastEnabled=true;
            m.syncGameSampling();m.recorder.begin(m.gameTrack,reading(0,5000,false));
            long id=m.gameTrack.session;
            m.deferred.raw(id,base,reading(120000,4990,false),0,180000,true);
            m.deferred.saveEvents(Collections.singletonList(new DeferredStats.Pending(id,wall,wall+120000)),Arrays.asList(
                new Core.Event(wall,15,null),new Core.Event(wall,18,null),new Core.Event(wall,1,"game.fps","Main",1)));
            putFps(m,id,30000,60,1000);
            putFps(m,id,32000,90,2000);
            m.deferred.calculate(id);
            check(count(m,"SELECT COUNT(*) FROM game_app_fps")==0,"non-view settlement must skip FPS");
            if(!backupFirst){
                m.deferred.commit(m.deferred.plan(id,true));
                near(m.deferred.apps(id).getJSONObject(0).getDouble("avgFps"),80,"foreground uses retained attribution");
                m.deferred.commit(m.deferred.plan(id,true));
                check(count(m,"SELECT sample_x FROM game_app_fps")==32000,"an unchanged view must retain the checkpoint");
            }
            m.deferred.raw(id,base,reading(180000,5000,true),0,90000,false);
            m.deferred.raw(id,base,reading(240000,4990,false),0,90000,true);
            putFps(m,id,130000,1,1000);
            putFps(m,id,200000,120,1000);
            m.db.execSQL("UPDATE sessions SET active=0 WHERE id=?",new Object[]{id});
            m.deferred.saveEvents(Collections.singletonList(new DeferredStats.Pending(id,wall+120000,wall+240000,true)),Collections.emptyList());
            if(backupFirst)m.deferred.settleForBackup();
            else m.deferred.commit(m.deferred.plan(id,true));
            check(count(m,"SELECT COUNT(*) FROM usage_raw")==0&&m.deferred.plan(id,true)==null,"finalization removes the raw inputs");
            near(m.deferred.apps(id).getJSONObject(0).getDouble("avgFps"),90,"final average persists and excludes charging intervals");
        }finally{close(m);}
    }
    static void putFps(Main m,long id,long x,int fps,long duration){
        String row="["+x+","+fps+",null,null,null,null,0,"+duration+"]";
        m.db.execSQL("INSERT INTO performance_samples(session,x,data) VALUES(?,?,?)",new Object[]{id,x,row});
    }
    static void baseline(Context ctx,File dir)throws Exception{
        Main m=open(ctx,dir);m.normalTrack.state=0;m.recorder.begin(m.normalTrack,reading(0,5000,false));long id=m.normalTrack.session;
        m.db.execSQL("DELETE FROM usage_deferred WHERE session=?",new Object[]{id});m.db.execSQL("DELETE FROM usage_raw WHERE session=?",new Object[]{id});m.deferred.modes.remove(id);
        m.db.execSQL("INSERT INTO apps(session,pkg,ms,mah,energy_mwh,energy_ms,mah_ms) VALUES(?,?,?,?,?,?,?)",new Object[]{id,"legacy",120000,10,40,120000,120000});
        m.deferred.register(id,reading(120000,4990,false),base,true);m.deferred.raw(id,base,reading(240000,4980,false),0,180000);
        m.db.execSQL("INSERT INTO usage_events VALUES(?,?,?,?,?,?)",new Object[]{id,wall+120000,15,"","",0});m.db.execSQL("INSERT INTO usage_events VALUES(?,?,?,?,?,?)",new Object[]{id,wall+120000,1,"new","Main",1});
        m.db.execSQL("UPDATE usage_deferred SET event_wall=? WHERE session=?",new Object[]{wall+240000,id});m.deferred.calculate(id);near(amount(m,id,"mah"),20,"legacy baseline preserved");
        m.db.execSQL("UPDATE usage_deferred SET dirty=1 WHERE session=?",new Object[]{id});m.deferred.calculate(id);near(amount(m,id,"mah"),20,"baseline restored during repair");
        long cursor=count(m,"SELECT computed_x FROM usage_deferred WHERE session="+id);check(cursor==240000,"persistent cursor");close(m);
    }
    static void legacyAndFailure(Context ctx,File dir)throws Exception{
        Main m=open(ctx,dir);
        m.db.execSQL("INSERT INTO sessions(kind,start_wall,start_elapsed,end_elapsed,active,fast_seconds) VALUES('discharge',?,?,?,0,0)",new Object[]{wall,base,base+120000});long old=count(m,"SELECT MAX(id) FROM sessions");
        m.db.execSQL("INSERT INTO samples(session,x,quality,interval_ms) VALUES(?,0,0,NULL),(?,120000,0,120000)",new Object[]{old,old});
        m.db.execSQL("INSERT INTO apps(session,pkg,ms,mah,energy_mwh,energy_ms,mah_ms) VALUES(?,?,?,?,?,?,?)",new Object[]{old,"old.saved",120000,123,456,120000,120000});m.deferred.saveScreenApps(old,Collections.singletonList(new ScreenUsage.AppSpan(wall,wall+120000,"old.saved")));
        check(m.deferred.intervalApps(old,0).getJSONArray("apps").getJSONArray(1).getString(1).equals("old.saved"),"old record top app available");near(amount(m,old,"mah"),123,"completed legacy totals unchanged");check(!m.deferred.owns(old),"legacy record not converted");
        m.db.execSQL("DELETE FROM screen_app_spans WHERE session=?",new Object[]{old});
        m.deferred.screenUsageReads.put("legacy-top:"+old,SystemClock.elapsedRealtime()); // Keep the test independent of real historical UsageStats.
        m.deferred.saveScreenApps(old,Collections.singletonList(new ScreenUsage.AppSpan(wall,wall+60000,"old.saved")));
        JSONObject partial=m.deferred.intervalApps(old,0);check(!partial.getBoolean("complete")&&partial.getLong("retryCursor")==120000,"partially covered legacy intervals remain retryable");
        m.deferred.saveScreenApps(old,Collections.singletonList(new ScreenUsage.AppSpan(wall+60000,wall+120000,"recovered")));
        check(m.deferred.intervalApps(old,partial.getLong("retryCursor")).getBoolean("complete"),"recovered legacy interval can become complete");near(amount(m,old,"mah"),123,"tooltip recovery never rewrites legacy totals");
        JSONObject identities=m.server.dispatch(new JSONObject().put("action","cache_records").put("args",new JSONArray().put(old).put(999999)));
        check(identities.getJSONArray("records").length()==1&&identities.getJSONArray("records").getJSONArray(0).getLong(0)==old&&identities.getJSONArray("records").getJSONArray(0).getLong(1)==wall,"cache GC returns the full existing record identity");
        m.normalTrack.state=0;m.recorder.begin(m.normalTrack,reading(0,5000,false));long id=m.normalTrack.session;m.recorder.append(m.normalTrack,reading(120000,4990,false));m.deferred.reader=(a,b)->{throw new java.io.IOException("simulated unavailable usage service");};
        try{m.deferred.settleForBackup();throw new AssertionError("backup accepted pending usage");}catch(java.io.IOException expected){}
        check(count(m,"SELECT COUNT(*) FROM apps WHERE session="+id)==0&&count(m,"SELECT COUNT(*) FROM usage_raw WHERE session="+id)==2,"failed capture stays pending with its inputs");
        check(!m.deferred.intervalApps(id,0).getBoolean("complete"),"pending intervals are never cached as final empty results");
        check(m.deferred.pending(id),"failed first event read remains pending for foreground retry");
        CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);AtomicInteger calls=new AtomicInteger();
        m.deferred.reader=(a,b)->{
            calls.incrementAndGet();entered.countDown();
            if(!release.await(5,TimeUnit.SECONDS))throw new IllegalStateException("test event reader did not resume");
            return Arrays.asList(new Core.Event(wall,15,null),new Core.Event(wall,18,null),new Core.Event(wall,1,"recovered","Main",1));
        };
        JSONObject settle=new JSONObject().put("action","settle_usage").put("args",new JSONArray().put(id));
        synchronized(m.mutex){check(m.server.dispatch(settle).getBoolean("settling"),"settlement responds before event read");}
        try{
            check(entered.await(2,TimeUnit.SECONDS),"background event reader entered");
            synchronized(m.mutex){
                check(m.server.dispatch(settle).getBoolean("usagePending"),"duplicate request returns last committed data");
                check(m.usageSettlement.queued.size()==1&&calls.get()==1,"requests coalesce while the sampler mutex stays available");
            }
        }finally{release.countDown();}
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
        for(;;){
            synchronized(m.mutex){if(!m.usageSettlement.queued.contains(id))break;}
            check(System.nanoTime()<deadline,"asynchronous settlement finishes");Thread.sleep(20);
        }
        JSONObject recovered;
        synchronized(m.mutex){recovered=m.server.dispatch(settle);}
        check(!recovered.getBoolean("usagePending")&&recovered.getJSONArray("apps").length()>0,"retry completes without another battery sample");
        m.recorder.append(m.normalTrack,reading(240000,4980,false));
        long beforeLate=m.deferred.appRevision(id);
        m.deferred.eventBatch=Collections.singletonList(new DeferredStats.Pending(id,wall+115000,wall+240000));
        m.deferred.eventRead=new java.util.concurrent.FutureTask<>(()->Arrays.asList(new Core.Event(wall+119000,1,"late","Main",1),new Core.Event(wall+150000,1,"late","Main",1)));
        m.deferred.eventRead.run();
        m.deferred.reader=(a,b)->{throw new AssertionError("completed event read must not be replaced");};
        m.deferred.capture(true,id);m.deferred.calculate(id);
        check(!m.deferred.pending(id)&&m.deferred.eventRead==null&&m.usageError.isEmpty(),"read finishing after timeout is consumed on retry");near(amount(m,id,"mah"),20,"completed slow query retains all RM intervals");
        check(m.deferred.appRevision(id)==beforeLate+1,"completed read checks the current calculation cursor when detecting late events");
        m.deferred.eventBatch=Collections.singletonList(new DeferredStats.Pending(id,wall,wall+240000));
        m.deferred.eventRead=new java.util.concurrent.FutureTask<>(()->Collections.singletonList(new Core.Event(wall,1,"deleted","Main",1)));m.deferred.eventRead.run();
        m.store.deleteSession(id);m.deferred.capture(true,id);
        check(m.deferred.eventRead==null&&m.usageError.isEmpty(),"completed queries for deleted records cannot violate foreign keys");close(m);
    }
    static void slowHomeRead(Context ctx,File dir)throws Exception{
        Main m=open(ctx,dir);
        CountDownLatch release=new CountDownLatch(1);
        AtomicInteger calls=new AtomicInteger();
        try{
            m.recordingEnabled=m.powerReady=m.stableOnline=true;
            m.screenState.available=true;
            m.deferred.captureSchedule.screen(true,SystemClock.elapsedRealtime());
            long from=System.currentTimeMillis()-3600000;
            m.db.execSQL("INSERT INTO sessions(id,kind,start_wall,start_elapsed,end_elapsed,active,fast_seconds) VALUES(1,'discharge',?,0,120000,0,0)",new Object[]{from});
            m.db.execSQL("INSERT INTO usage_deferred(session,start_x) VALUES(1,0)");
            for(int x=0;x<=120000;x+=60000)m.db.execSQL("INSERT INTO usage_raw(session,x,wall,rm,voltage,online,screen_on,quality,max_gap,discharge_interval,screen_since) VALUES(1,?,?,?,3900,0,1,0,180000,1,0)",new Object[]{x,from+x,4050-x/6000});
            m.deferred.reader=(a,b)->{
                calls.incrementAndGet();
                check(release.await(20,TimeUnit.SECONDS),"slow reader was never released");
                return Collections.emptyList();
            };
            JSONObject home=new JSONObject().put("action","home_discharge_usage");
            check(m.server.dispatch(home).getBoolean("settling"),"home starts settlement");
            // Let the worker finish its bounded wait while the shared read remains in flight.
            m.usageSettlement.worker.submit(()->{}).get(12,TimeUnit.SECONDS);
            synchronized(m.mutex){
                JSONObject waiting=m.server.dispatch(home);
                check(waiting.getBoolean("settling")&&!waiting.getBoolean("retryDeferred")
                    &&m.usageSettlement.queued.isEmpty(),"timeout neither backs off nor queues another waiter");
                release.countDown();
                m.deferred.eventRead.get(3,TimeUnit.SECONDS);
                m.deferred.captureAsync(false,0);
                check(m.server.dispatch(home).getBoolean("settling"),"late success immediately permits calculation");
            }
            m.usageSettlement.worker.submit(()->{}).get(4,TimeUnit.SECONDS);
            JSONObject result=m.server.dispatch(home);
            check(result.getBoolean("known")&&!result.getBoolean("usagePending")&&result.getLong("totalMs")==120000
                &&calls.get()==1,"home settles the original result exactly once without opening detail");
        }finally{release.countDown();close(m);}
    }
    static void clockAdjustments(Context ctx,File dir)throws Exception{
        Main m=open(ctx,dir);
        try{
            m.normalTrack.state=0;m.recorder.begin(m.normalTrack,reading(0,5000,false));long id=m.normalTrack.session;
            m.recorder.append(m.normalTrack,reading(120000,4990,false));
            m.normalTrack.sampling.interactive=false;
            Core.Reading forward=reading(240000,4990,false);forward.wall+=600000;m.recorder.append(m.normalTrack,forward);
            Core.Reading stable=reading(360000,4980,false);stable.wall+=600000;m.recorder.append(m.normalTrack,stable);
            m.db.execSQL("UPDATE usage_deferred SET event_wall=? WHERE session=?",new Object[]{stable.wall,id});
            m.deferred.calculate(id);
            JSONArray drain=m.deferred.drainSummary(id);
            near(drain.getJSONObject(0).getDouble("mah"),10,"clock jump preserves earlier screen-on drain");
            near(drain.getJSONObject(1).getDouble("mah"),10,"stable screen-off interval after a clock jump");

            Core.Reading backward=reading(480000,4980,false);backward.wall=wall+180000;m.recorder.append(m.normalTrack,backward);
            m.deferred.calculate(id); // Settle the jump separately to check the saved cursor.
            Core.Reading overlap=reading(600000,4970,false);overlap.wall=wall+300000;m.recorder.append(m.normalTrack,overlap);
            m.deferred.saveEvents(Collections.singletonList(new DeferredStats.Pending(id,wall,stable.wall)),
                Collections.singletonList(new Core.Event(wall+210000,15,null)));
            m.deferred.calculate(id);
            drain=m.deferred.drainSummary(id);
            near(drain.getJSONObject(0).getDouble("mah"),10,"overlapping timestamps must not become screen-on drain");
            near(drain.getJSONObject(1).getDouble("mah"),10,"a repeated timestamp cannot confirm screen-off drain either");
            near(amount(m,id,"mah"),30,"ambiguous intervals retain measured drain in app totals");
            near(drain.getJSONObject(2).getDouble("mah"),10,"unclassified drain remains separate in the summary");
            double summaryEnergy=0;
            for(int i=0;i<drain.length();i++)summaryEnergy+=drain.getJSONObject(i).getDouble("energyMwh");
            near(summaryEnergy,amount(m,id,"energy_mwh"),"summary and app energy totals match");
        }finally{close(m);}
    }
    public static void main(String[] args)throws Exception{
        File root=new File(args[0]);check(root.getPath().startsWith("/data/local/tmp/acol-deferred-test-")&&!root.exists(),"new isolated directory required");
        Looper.prepareMainLooper();Class<?> at=Class.forName("android.app.ActivityThread");Object thread=at.getMethod("systemMain").invoke(null);Context ctx=(Context)at.getMethod("getSystemContext").invoke(thread);
        base=SystemClock.elapsedRealtime();wall=System.currentTimeMillis();ordinary(ctx,new File(root,"ordinary"));game(ctx,new File(root,"game"));
        gameFps(ctx,new File(root,"game-fps"),false);gameFps(ctx,new File(root,"game-fps-backup"),true);
        wall=System.currentTimeMillis();baseline(ctx,new File(root,"baseline"));legacyAndFailure(ctx,new File(root,"legacy-failure"));clockAdjustments(ctx,new File(root,"clock-adjustments"));
        slowHomeRead(ctx,new File(root,"slow-home"));
        System.out.println("PASS: raw-only background, screen-aware event cadence, foreground incremental/idempotent/persistent accounting, late-event repair, game charge boundaries, active legacy baseline, slow home read");System.exit(0);
    }
}
