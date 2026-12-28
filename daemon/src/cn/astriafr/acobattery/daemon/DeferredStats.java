package cn.astriafr.acobattery.daemon;

import android.database.Cursor;
import android.content.Context;
import android.app.usage.*;
import java.lang.reflect.Method;
import java.io.IOException;
import android.database.sqlite.SQLiteDatabase;
import static cn.astriafr.acobattery.daemon.BatteryService.*;
import android.database.sqlite.SQLiteStatement;
import android.os.SystemClock;
import org.json.*;
import java.util.*;
import java.util.concurrent.*;
import cn.astriafr.acobattery.common.FallbackDiagnostics;
import cn.astriafr.acobattery.common.AppMetadataRequest;

/** Captures raw events and settles attribution on detail reads or before backup. */
final class DeferredStats {
    static final long TAIL_GRACE_MS=60000;
    private static final int ATTRIBUTION_UNAVAILABLE=16;
    static final int SCREEN_INTERVAL_UNCERTAIN=256;
    private static final String CLOCK_ATTRIBUTION_MIGRATION="clock_attribution_v1";
    private static final String APP_COLUMNS="session,pkg,ms,mah,energy_mwh,energy_ms,mah_ms,avg_mwh,avg_ms";
    interface Host {
        boolean activeSession(long id);
        Core.Reading settledReading(long id);
        boolean interactive();long screenSince();double credit(long id);
        void usageError(Throwable error);void observe(Throwable error);void statsChanged();
        default void eventsReady(){}
        default boolean requestsPaused(){return false;}
        default void observedPackage(String pkg){}
    }
    final Context ctx;final RecordStore store;final SQLiteDatabase db;final Host host;
    final LinkedHashMap<String,Long> screenUsageReads=new LinkedHashMap<>(16,.75f,true);
    final Map<Long,Boolean> modes=new ConcurrentHashMap<>();
    private FocusedTask.Lookup focusLookup;
    interface EventReader{List<Core.Event> read(long from,long to)throws Exception;}
    EventReader reader;
    FutureTask<List<Core.Event>> eventRead;
    List<Pending> eventBatch;
    final CaptureSchedule captureSchedule=new CaptureSchedule();
    static final class CaptureSchedule {
        static final long INTERVAL_MS=20*60000L;
        final RetryGate retry=new RetryGate();
        long deadline=Long.MAX_VALUE,remaining=INTERVAL_MS;
        boolean offPending;
        boolean screen(boolean interactive,long now){
            if(interactive==(deadline!=Long.MAX_VALUE))return false;
            if(interactive)deadline=retry.hourly()?retry.deadline(true):now+remaining;
            else{remaining=Math.max(0,deadline-now);deadline=Long.MAX_VALUE;offPending=true;}
            return true;
        }
        boolean due(long now){return !blocked(now)&&(offPending||now>=deadline);}
        boolean blocked(long now){return retry.hourly()&&!retry.ready(now,deadline!=Long.MAX_VALUE);}
        void failed(long now){
            offPending=false;
            schedule(now,retry.failed(now,60000)-now);
        }
        void dispatched(long now){
            // An extra screen-off capture does not spend the remaining interactive time.
            if(!offPending||now>=deadline||deadline==Long.MAX_VALUE&&remaining==0)schedule(now,INTERVAL_MS);
            offPending=false;
        }
        void schedule(long now,long delay){
            if(retry.hourly())delay=Math.max(delay,retry.deadline(true)-now);
            remaining=delay;
            if(deadline!=Long.MAX_VALUE)deadline=now+delay;
        }
    }
    DeferredStats(Context ctx,RecordStore store,Host host){
        this.ctx=ctx;this.store=store;this.db=store.db;this.host=host;
        reader=(from,to)->queryUsage(ctx,from,to);
        db.execSQL("CREATE TABLE IF NOT EXISTS usage_deferred(session INTEGER PRIMARY KEY REFERENCES sessions(id) ON DELETE CASCADE,start_x INTEGER NOT NULL,event_wall INTEGER,event_revision INTEGER NOT NULL DEFAULT 0,computed_x INTEGER NOT NULL DEFAULT -1,computed_wall INTEGER NOT NULL DEFAULT 0,credit REAL NOT NULL DEFAULT 0,timeline TEXT NOT NULL DEFAULT '',dirty INTEGER NOT NULL DEFAULT 0,baseline_credit REAL NOT NULL DEFAULT 0,finalized INTEGER NOT NULL DEFAULT 0,tail_checked INTEGER NOT NULL DEFAULT 0)");
        boolean finalized=false,tailChecked=false;
        try(Cursor c=db.rawQuery("PRAGMA table_info(usage_deferred)",null)){
            while(c.moveToNext()){
                String column=c.getString(1);
                if("finalized".equals(column))finalized=true;
                if("tail_checked".equals(column))tailChecked=true;
            }
        }
        if(!finalized)db.execSQL("ALTER TABLE usage_deferred ADD COLUMN finalized INTEGER NOT NULL DEFAULT 0");
        if(!tailChecked)db.execSQL("ALTER TABLE usage_deferred ADD COLUMN tail_checked INTEGER NOT NULL DEFAULT 0");
        db.execSQL("CREATE TABLE IF NOT EXISTS usage_raw(session INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,x INTEGER NOT NULL,wall INTEGER NOT NULL,rm REAL,voltage REAL,online INTEGER NOT NULL,screen_on INTEGER NOT NULL,quality INTEGER NOT NULL,max_gap INTEGER NOT NULL,discharge_interval INTEGER NOT NULL,PRIMARY KEY(session,x)) WITHOUT ROWID");
        // Nullable evidence keeps samples captured by earlier builds distinguishable.
        boolean since,focus;
        try(Cursor c=db.rawQuery("SELECT * FROM usage_raw LIMIT 0",null)){
            since=c.getColumnIndex("screen_since")>=0;focus=c.getColumnIndex("focus_pkg")>=0;
        }
        if(!since)db.execSQL("ALTER TABLE usage_raw ADD COLUMN screen_since INTEGER");
        if(!focus)db.execSQL("ALTER TABLE usage_raw ADD COLUMN focus_pkg TEXT");
        db.execSQL("CREATE TABLE IF NOT EXISTS usage_events(session INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,time INTEGER NOT NULL,type INTEGER NOT NULL,pkg TEXT NOT NULL,activity TEXT NOT NULL,instance INTEGER NOT NULL,UNIQUE(session,time,type,pkg,activity,instance))");
        db.execSQL("CREATE INDEX IF NOT EXISTS usage_events_time ON usage_events(session,time)");
        db.execSQL("CREATE TABLE IF NOT EXISTS usage_baseline(session INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,pkg TEXT NOT NULL,ms INTEGER NOT NULL,mah REAL NOT NULL,energy_mwh REAL NOT NULL,energy_ms INTEGER NOT NULL,mah_ms INTEGER NOT NULL,PRIMARY KEY(session,pkg)) WITHOUT ROWID");
        db.execSQL("CREATE TABLE IF NOT EXISTS game_app_fps(session INTEGER PRIMARY KEY REFERENCES sessions(id) ON DELETE CASCADE,sample_x INTEGER NOT NULL,app_revision INTEGER NOT NULL,totals TEXT NOT NULL)");
        migratePowerAverages();
        migrateClockAttribution();
    }
    private void migratePowerAverages(){
        // NULL preserves legacy totals when attribution inputs have already been discarded.
        db.beginTransaction();
        try{
            for(String table:new String[]{"apps","usage_baseline"}){
                try(Cursor c=db.rawQuery("SELECT * FROM "+table+" LIMIT 0",null)){
                    if(c.getColumnIndex("avg_ms")>=0)continue;
                }
                db.execSQL("ALTER TABLE "+table+" ADD COLUMN avg_mwh REAL");
                db.execSQL("ALTER TABLE "+table+" ADD COLUMN avg_ms INTEGER");
                if(table.equals("apps"))db.execSQL("UPDATE usage_deferred SET dirty=1,event_revision=event_revision+1"
                    +" WHERE finalized=0 AND computed_x>=start_x AND EXISTS(SELECT 1 FROM usage_raw WHERE session=usage_deferred.session)");
            }
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
    }
    private void migrateClockAttribution(){
        try(Cursor c=db.rawQuery("SELECT 1 FROM runtime WHERE key=?",new String[]{CLOCK_ATTRIBUTION_MIGRATION})){
            if(c.moveToFirst())return;
        }
        db.beginTransaction();
        try{
            // Finalized records no longer retain raw samples for reclassification.
            db.execSQL("UPDATE usage_deferred SET dirty=1,event_revision=event_revision+1 WHERE finalized=0 AND computed_x>=start_x AND session IN (SELECT id FROM sessions WHERE clock_adjusted=1)");
            db.execSQL("INSERT INTO runtime(key,value) VALUES(?,'1')",new Object[]{CLOCK_ATTRIBUTION_MIGRATION});
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
    }
    boolean owns(long id){
        if(id<1)return false;
        Boolean cached=modes.get(id);if(cached!=null)return cached;
        try(Cursor c=db.rawQuery("SELECT 1 FROM usage_deferred WHERE session=?",new String[]{""+id})){
            boolean value=c.moveToFirst();Boolean previous=modes.putIfAbsent(id,value);return previous==null?value:previous;
        }
    }
    boolean pending(long id){
        if(pendingSamples(id))return true;
        try(Cursor c=db.rawQuery("SELECT 1 FROM usage_deferred d JOIN sessions s ON s.id=d.session WHERE d.session=? AND s.active=0 AND d.finalized=0 AND d.tail_checked=0 AND EXISTS(SELECT 1 FROM usage_raw WHERE session=d.session)",new String[]{""+id})){
            return c.moveToFirst();
        }
    }
    boolean pendingSamples(long id){
        if(!owns(id))return false;
        try(Cursor c=db.rawQuery("SELECT dirty,computed_x,(SELECT MAX(x) FROM usage_raw WHERE session=d.session) FROM usage_deferred d WHERE session=? AND finalized=0",new String[]{""+id})){
            return c.moveToFirst()&&(c.getInt(0)!=0||!c.isNull(2)&&c.getLong(1)<c.getLong(2));
        }
    }
    boolean hasLegacyIntervals(long id){
        try(Cursor c=db.rawQuery("SELECT 1 FROM sessions s LEFT JOIN usage_deferred d ON d.session=s.id WHERE s.id=? AND s.kind='discharge' AND s.fast_seconds=0 AND s.clock_adjusted=0 AND (d.session IS NULL OR d.start_x>0)",new String[]{""+id})){
            return c.moveToFirst();
        }
    }
    boolean readyTail(long id,long wallNow){
        try(Cursor c=db.rawQuery("SELECT 1 FROM usage_deferred d JOIN sessions s ON s.id=d.session WHERE d.session=? AND d.finalized=0 AND s.active=0 AND (d.tail_checked=1 OR (SELECT MAX(wall) FROM usage_raw WHERE session=d.session)<=CAST(? AS INTEGER))",new String[]{""+id,""+(wallNow-TAIL_GRACE_MS)})){
            return c.moveToFirst();
        }
    }
    long confirmedEnd(long id,long start,long end){
        try(Cursor c=db.rawQuery("SELECT MAX(start_x,computed_x) FROM usage_deferred WHERE session=? AND finalized=0",new String[]{""+id})){
            return c.moveToFirst()?Math.min(end,start+Math.max(0,c.getLong(0))):end;
        }
    }
    void register(long id,Core.Reading r,long start,boolean baseline){
        if(owns(id))return;
        long x=Math.max(0,r.elapsed-start);
        db.execSQL("INSERT INTO usage_deferred(session,start_x,baseline_credit) VALUES(?,?,?)",new Object[]{id,x,baseline?host.credit(id):0});
        if(baseline)db.execSQL("INSERT INTO usage_baseline("+APP_COLUMNS+") SELECT "+APP_COLUMNS+" FROM apps WHERE session=?",new Object[]{id});
        modes.put(id,true);raw(id,start,r,0,90000);requestCapture();
    }
    void raw(long id,long start,Core.Reading r,int quality,long maxGap){
        raw(id,start,r,quality,maxGap,true);
    }
    private String focusedPackage(){
        try{
            android.app.KeyguardManager guard=ctx.getSystemService(android.app.KeyguardManager.class);
            if(guard==null||guard.isKeyguardLocked())return null;
            if(focusLookup==null)focusLookup=new FocusedTask.Lookup();
            FocusedTask task=focusLookup.read();
            if(task==null||task.userId!=0&&!CloneProfiles.users(ctx).contains(task.userId))return null;
            return CloneProfiles.key(task.userId,task.activity.getPackageName());
        }catch(ReflectiveOperationException|RuntimeException unavailable){return null;}
    }
    void raw(long id,long start,Core.Reading r,int quality,long maxGap,boolean discharge){
        // Preserve the existing main-user attribution boundary without querying usage events.
        if(!host.requestsPaused()){
            try{if((Integer)Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null)!=0)quality|=ATTRIBUTION_UNAVAILABLE;}
            catch(Throwable unavailable){quality|=ATTRIBUTION_UNAVAILABLE;}
        }
        boolean on=host.interactive();
        long since=host.screenSince(),age=SystemClock.elapsedRealtime()-r.elapsed;
        // Never attach the current foreground app to a restored or delayed sample.
        boolean live=since>=0&&since<=r.elapsed&&age>=0&&age<=2000&&(quality&ATTRIBUTION_UNAVAILABLE)==0;
        String focus=live&&on?focusedPackage():null;
        if(focus!=null)host.observedPackage(focus);
        db.execSQL("INSERT OR IGNORE INTO usage_raw(session,x,wall,rm,voltage,online,screen_on,quality,max_gap,discharge_interval,screen_since,focus_pkg) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
            new Object[]{id,Math.max(0,r.elapsed-start),r.wall,nullable(r.rm),nullable(r.voltage()),r.online?1:0,on?1:0,quality,maxGap,discharge?1:0,live?Math.max(0,since-start):null,focus});
    }
    void requestCapture(){captureSchedule.schedule(SystemClock.elapsedRealtime(),0);}
    void rebaseDischargeStart(long id){
        db.execSQL("UPDATE usage_raw SET quality=quality|? WHERE session=? AND x>0 AND (quality&?)=0",
            new Object[]{Core.DISCHARGE_REBASE,id,Core.DISCHARGE_REBASE});
        db.execSQL("UPDATE usage_deferred SET dirty=1,event_revision=event_revision+1 WHERE session=? AND finalized=0",new Object[]{id});
    }
    static final class Pending{
        final long id,from,to,recordStart;
        final boolean checkTail;
        Pending(long id,long from,long to){this(id,from,to,false);}
        Pending(long id,long from,long to,boolean checkTail){this(id,from,to,checkTail,from);}
        Pending(long id,long from,long to,boolean checkTail,long recordStart){
            this.id=id;this.from=from;this.to=to;this.checkTail=checkTail;this.recordStart=recordStart;
        }
    }
    void saveEvents(List<Pending> batch,List<Core.Event> events){
        boolean own=!db.inTransaction();if(own)db.beginTransaction();
        try(SQLiteStatement insert=db.compileStatement("INSERT OR IGNORE INTO usage_events(session,time,type,pkg,activity,instance) VALUES(?,?,?,?,?,?)")){
            for(Pending item:batch){
                long computed;
                try(Cursor c=db.rawQuery("SELECT event_wall,computed_wall FROM usage_deferred WHERE session=? AND finalized=0",new String[]{""+item.id})){
                    if(!c.moveToFirst()||!item.checkTail&&!c.isNull(0)&&c.getLong(0)>item.to)continue;
                    computed=c.getLong(1);
                }
                boolean late=false;
                for(Core.Event event:events){
                    if(event.time<item.from||event.time>item.to)continue;
                    insert.clearBindings();insert.bindLong(1,item.id);insert.bindLong(2,event.time);insert.bindLong(3,event.type);insert.bindString(4,Objects.toString(event.pkg,""));insert.bindString(5,Objects.toString(event.activity,""));insert.bindLong(6,event.instance);
                    if(insert.executeInsert()!=-1){
                        if(event.time<=computed)late=true;
                        if(host!=null&&event.type==1&&event.time>=item.recordStart)host.observedPackage(event.pkg);
                    }
                }
                db.execSQL("UPDATE usage_deferred SET event_wall=MAX(COALESCE(event_wall,0),?),event_revision=event_revision+1,dirty=MAX(dirty,?),tail_checked=MAX(tail_checked,?) WHERE session=?",new Object[]{item.to,late?1:0,item.checkTail?1:0,item.id});
            }
            if(own)db.setTransactionSuccessful();
        }finally{if(own)db.endTransaction();}
    }
    void completeRead(List<Core.Event> events){
        saveEvents(eventBatch,events);eventRead=null;eventBatch=null;captureSchedule.retry.reset();if(host!=null)host.usageError(null);
    }
    static void requireMainUser()throws Exception{
        int user=(Integer)Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null);
        if(user!=0)throw new IllegalStateException("当前用户不是主用户，事件留待重试");
    }
    void capture(boolean force,long only){
        capture(force,only,System.currentTimeMillis());
    }
    void capture(boolean force,long only,long wallNow){
        capture(force,only,wallNow,true);
    }
    void captureAsync(boolean force,long only){
        capture(force,only,System.currentTimeMillis(),false);
    }
    private void capture(boolean force,long only,long wallNow,boolean wait){
        long now=SystemClock.elapsedRealtime();boolean due=force||captureSchedule.due(now);
        if(!force&&captureSchedule.blocked(now))return;
        try{
            // A timed-out Binder read continues in its worker. Consume it once it
            // finishes instead of replacing a useful result with another query.
            if(eventRead!=null){
                if(!eventRead.isDone()&&!wait){
                    if(!force&&now>=captureSchedule.deadline)captureSchedule.schedule(now,60000);
                    return;
                }
                requireMainUser();
                if(!eventRead.isDone())throw new IllegalStateException("前次事件查询尚未返回，暂不重复发起");
                completeRead(eventRead.get());
            }
            if(!due)return;
            List<Pending> pending=new ArrayList<>();long from=Long.MAX_VALUE,to=0;
            String sql="SELECT d.session,d.event_wall,s.active,(SELECT wall FROM usage_raw WHERE session=d.session ORDER BY x LIMIT 1),(SELECT MAX(wall) FROM usage_raw WHERE session=d.session),d.tail_checked FROM usage_deferred d JOIN sessions s ON s.id=d.session WHERE d.finalized=0"+(only>0?" AND d.session=?":"");
            try(Cursor c=db.rawQuery(sql,only>0?new String[]{""+only}:null)){
                while(c.moveToNext()){
                    if(c.isNull(3)||c.isNull(4))continue;
                    long end=c.getLong(4);
                    boolean active=c.getInt(2)!=0;
                    boolean checkTail=!active&&c.getInt(5)==0&&wallNow-end>=TAIL_GRACE_MS;
                    long target=!force&&active?Math.max(wallNow,end):end;
                    long cursor=c.isNull(1)?Math.max(0,c.getLong(3)-86400000L):c.getLong(1);
                    if(target<=cursor&&!checkTail)continue;
                    long begin=c.isNull(1)?cursor:Math.max(0,cursor-5000);
                    // A prior read may cover the timestamp but predate event publication.
                    if(checkTail)begin=Math.min(begin,Math.max(0,end-TAIL_GRACE_MS));
                    pending.add(new Pending(c.getLong(0),begin,target,checkTail,c.getLong(3)));from=Math.min(from,begin);to=Math.max(to,target);
                }
            }
            if(pending.isEmpty()){if(only==0){captureSchedule.retry.reset();captureSchedule.dispatched(now);}return;}
            requireMainUser();
            final long queryFrom=from,queryTo=to;
            eventBatch=pending;eventRead=new FutureTask<List<Core.Event>>(() -> reader.read(queryFrom,queryTo)){
                @Override protected void done(){if(!wait&&host!=null)host.eventsReady();}
            };
            Thread query=new Thread(eventRead,"aco-usage-batch");query.setDaemon(true);query.start();
            if(wait)completeRead(eventRead.get(8,TimeUnit.SECONDS));
            if(only==0)captureSchedule.dispatched(now);
        }catch(Throwable error){
            if(error instanceof ExecutionException||error instanceof CancellationException){eventRead=null;eventBatch=null;}
            if(only==0){
                captureSchedule.failed(now);
            }
            if(host!=null){host.usageError(error);host.observe(error);}
            FallbackDiagnostics.record("应用事件批量读取",error);
        }
    }
    static String encode(Core.Timeline timeline)throws JSONException{
        Core.Timeline.State state=timeline.snapshot();JSONArray resumed=new JSONArray();for(Map.Entry<String,String> entry:state.resumed.entrySet())resumed.put(new JSONArray().put(entry.getKey()).put(entry.getValue()));
        return new JSONObject().put("screen",state.screen).put("locked",state.locked).put("known",state.known).put("interactiveAt",state.interactiveAt).put("resumed",resumed).toString();
    }
    static void decode(Core.Timeline timeline,String json)throws JSONException{
        JSONObject value=new JSONObject(json);Core.Timeline.State state=new Core.Timeline.State();state.screen=value.getBoolean("screen");state.locked=value.getBoolean("locked");state.known=value.getBoolean("known");
        state.interactiveAt=value.optLong("interactiveAt",-1);
        JSONArray resumed=value.getJSONArray("resumed");for(int i=0;i<resumed.length();i++){JSONArray entry=resumed.getJSONArray(i);state.resumed.put(entry.getString(0),entry.getString(1));}timeline.restore(state);
    }
    static final class Sample{
        long x,wall,maxGap,screenSince=-1;
        double rm,voltage;
        boolean online,screen,discharge;
        int quality;
        String focus;
    }
    static Sample sample(Cursor c){
        Sample r=new Sample();r.x=c.getLong(0);r.wall=c.getLong(1);
        r.rm=c.isNull(2)?Double.NaN:c.getDouble(2);r.voltage=c.isNull(3)?Double.NaN:c.getDouble(3);
        r.online=c.getInt(4)!=0;r.screen=c.getInt(5)!=0;r.quality=c.getInt(6);r.maxGap=c.getLong(7);r.discharge=c.getInt(8)!=0;
        if(!c.isNull(9))r.screenSince=c.getLong(9);
        r.focus=c.getString(10);
        return r;
    }
    /** Apply live evidence only to its own interval. Keep lifecycle state for the next split. */
    static Map<String,Long> attributeInterval(Core.Timeline timeline,Sample a,Sample b,List<Core.Event> events,ScreenUsage.Builder spans){
        boolean stable=b.screenSince>=0&&b.screenSince<=a.x;
        if(a.screenSince>=0||stable)timeline.confirmScreen(stable?b.screen:a.screen,a.focus);
        boolean sameFocus=stable&&a.screen&&b.screen&&a.focus!=null&&a.focus.equals(b.focus);
        Core.Event lastScreen=null;
        for(Core.Event event:events){
            switch(event.type){
                case 15:case 16:case 26:case 27:
                    lastScreen=event;
                    sameFocus=false;
                    break;
                case 17:case 18:case 2:case 23:sameFocus=false;break;
                case 1:if(!Objects.equals(event.pkg,a.focus))sameFocus=false;break;
            }
        }
        // A measured transition can fill a missing UsageStats edge. Preserve explicit
        // event boundaries when available, including short off/on cycles within a sample.
        if(b.screenSince>a.x&&b.screenSince<=b.x){
            long edge=a.wall+Math.round((b.screenSince-a.x)*(double)(b.wall-a.wall)/(b.x-a.x));
            boolean on=lastScreen==null?timeline.screenOn():lastScreen.type==15;
            if(on!=b.screen&&(lastScreen==null||lastScreen.time<edge)){
                List<Core.Event> repaired=new ArrayList<>(events);
                int i=0;while(i<repaired.size()&&repaired.get(i).time<=edge)i++;
                repaired.add(i,new Core.Event(edge,b.screen?15:16,null));
                events=repaired;
            }
        }
        Map<String,Long> split=timeline.split(a.wall,b.wall,events,spans);
        // Some ROMs expose the clone task but only publish the base package in UsageStats.
        // Correct just the stable interval, never a lock, screen edge or app switch.
        if(sameFocus&&split.size()==1){
            String owner=split.keySet().iterator().next();
            if(!Core.OTHER.equals(owner)&&(owner.equals(a.focus)
                ||!AppMetadataRequest.packageName(owner).equals(AppMetadataRequest.packageName(a.focus))))return split;
            spans.apps.clear();
            spans.acceptApp(a.wall,b.wall,a.focus);
            split=Collections.singletonMap(a.focus,b.wall-a.wall);
        }
        return split;
    }
    List<Core.Event> events(long id){
        List<Core.Event> list=new ArrayList<>();try(Cursor c=db.rawQuery("SELECT time,type,pkg,activity,instance FROM usage_events WHERE session=? ORDER BY time,rowid",new String[]{""+id})){
            while(c.moveToNext())list.add(new Core.Event(c.getLong(0),c.getInt(1),c.getString(2).isEmpty()?null:c.getString(2),c.getString(3).isEmpty()?null:c.getString(3),c.getInt(4)));
        }return list;
    }
    /** Final results stay queryable without keeping the inputs for a late-event rebuild. */
    void finalizeCalculated(long id){
        if(eventBatch!=null)for(Pending item:eventBatch)if(item.id==id)return;
        boolean own=!db.inTransaction();if(own)db.beginTransaction();
        try(SQLiteStatement mark=db.compileStatement("UPDATE usage_deferred SET finalized=1,credit=0,timeline='',baseline_credit=0 WHERE session=? AND finalized=0 AND tail_checked=1 AND dirty=0 AND EXISTS(SELECT 1 FROM sessions WHERE id=? AND active=0) AND computed_x>=(SELECT MAX(x) FROM usage_raw WHERE session=?) AND event_wall>=(SELECT MAX(wall) FROM usage_raw WHERE session=?)")){
            for(int i=1;i<=4;i++)mark.bindLong(i,id);
            if(mark.executeUpdateDelete()==1){
                String[] args={""+id};
                db.delete("usage_events","session=?",args);
                db.delete("usage_raw","session=?",args);
                db.delete("usage_baseline","session=?",args);
            }
            if(own)db.setTransactionSuccessful();
        }finally{if(own)db.endTransaction();}
    }
    void settleForBackup()throws Exception{
        capture(true,0);
        List<Long> records=new ArrayList<>();
        try(Cursor c=db.rawQuery("SELECT session FROM usage_deferred WHERE finalized=0 ORDER BY session",null)){
            while(c.moveToNext())records.add(c.getLong(0));
        }
        long incomplete=-1;
        for(long id:records){
            commit(plan(id,true));
            if(pendingSamples(id)&&incomplete<0)incomplete=id;
        }
        if(incomplete>0)throw new IOException("记录 "+incomplete+" 的应用耗电尚未结算，未开始数据库整理。请稍后重试备份。");
    }
    static final class UsageTotal{
        long ms,energyMs,mahMs,avgMs;double mah,energy,avgMwh;
        void add(String pkg,long duration,long interval,double loss,double mwh){
            ms+=duration;
            if(Core.finite(loss)){mah+=loss*duration/interval;mahMs+=duration;}
            if(!Core.finite(mwh))return;
            double share=mwh*duration/interval;
            energy+=share;energyMs+=duration;
            // Each slice inherits the interval's power, but uses its own screen state.
            if(Core.includeInPowerAverage(Core.averagePower(mwh,interval),!Core.OFF.equals(pkg))){
                avgMwh+=share;avgMs+=duration;
            }
        }
        void readRow(Cursor c){
            ms+=c.getLong(1);mah+=c.getDouble(2);energy+=c.getDouble(3);
            energyMs+=c.getLong(4);mahMs+=c.getLong(5);
            avgMwh+=c.getDouble(6);avgMs+=c.getLong(7);
        }
        JSONObject json(String pkg,String label)throws JSONException{
            return new JSONObject().put("pkg",pkg).put("label",label).put("ms",ms).put("mah",mah)
                .put("energyMwh",energy).put("energyMs",energyMs).put("mahMs",mahMs)
                .put("avgMwh",avgMwh).put("avgMs",avgMs).put("avgPower",nullable(Core.averagePower(avgMwh,avgMs)));
        }
    }
    static final class Settlement{
        final long id,revision,cursor,start;final boolean dirty;
        long processed=-1,wall;double credit;String timeline;boolean changed;
        long fpsSampleX;String fpsTotals;
        final Map<String,UsageTotal> apps=new LinkedHashMap<>();
        final ScreenUsage.Builder coverage=new ScreenUsage.Builder();
        final Map<Long,Double> gameEnergy=new LinkedHashMap<>();
        Settlement(long id,long revision,long cursor,long start,boolean dirty){
            this.id=id;this.revision=revision;this.cursor=cursor;this.start=start;this.dirty=dirty;changed=dirty;
        }
    }
    /** Prepare a bounded snapshot without holding the sampling mutex or a write transaction. */
    Settlement plan(long id)throws Exception{return plan(id,false);}
    Settlement plan(long id,boolean includeFps)throws Exception{
        long startX,cursor,eventWall,revision,wallStart,endX;double credit,baselineCredit;String saved;boolean dirty,game,clockAdjusted;
        try(Cursor c=db.rawQuery("SELECT d.start_x,d.computed_x,d.event_wall,d.credit,d.timeline,d.dirty,s.fast_seconds,s.start_wall,d.baseline_credit,d.event_revision,(SELECT MAX(x) FROM usage_raw WHERE session=d.session),s.clock_adjusted FROM usage_deferred d JOIN sessions s ON s.id=d.session WHERE d.session=? AND d.finalized=0",new String[]{""+id})){
            if(!c.moveToFirst()||c.isNull(2))return null;
            startX=c.getLong(0);cursor=c.getLong(1);eventWall=c.getLong(2);credit=c.getDouble(3);saved=c.getString(4);dirty=c.getInt(5)!=0;game=c.getDouble(6)>0;wallStart=c.getLong(7);baselineCredit=c.getDouble(8);revision=c.getLong(9);endX=c.isNull(10)?-1:c.getLong(10);
            clockAdjusted=c.getInt(11)!=0;
        }
        Settlement result=new Settlement(id,revision,cursor,wallStart+startX,dirty);
        if(!dirty&&cursor>=endX){
            if(includeFps&&game&&endX>=0)planGameFps(result,wallStart,startX,cursor);
            return result;
        }
        List<Core.Event> events=events(id);Core.Timeline timeline=new Core.Timeline();Core.Depletion depletion=new Core.Depletion();
        boolean ready=cursor>=0&&!saved.isEmpty()&&!dirty;
        if(ready){decode(timeline,saved);depletion.restore(credit);}else{cursor=-1;depletion.restore(baselineCredit);}
        long latestWall=0;
        if(ready&&clockAdjusted)try(Cursor c=db.rawQuery("SELECT MAX(wall) FROM usage_raw WHERE session=? AND x<?",new String[]{""+id,""+cursor})){
            if(c.moveToFirst())latestWall=c.getLong(0);
        }
        int eventIndex=0;Sample previous=null;
        try(Cursor c=db.rawQuery("SELECT x,wall,rm,voltage,online,screen_on,quality,max_gap,discharge_interval,screen_since,focus_pkg FROM usage_raw WHERE session=? AND x>=? AND x<=? ORDER BY x",new String[]{""+id,""+Math.max(startX,cursor),""+endX})){
                while(c.moveToNext()){
                    Sample current=sample(c);if(current.wall>eventWall)break;
                    if(previous==null){
                        previous=current;result.processed=current.x;result.wall=current.wall;
                        latestWall=Math.max(latestWall,current.wall);
                        if(!ready){timeline.seed(current.screen,false);while(eventIndex<events.size()&&events.get(eventIndex).time<=current.wall)timeline.apply(events.get(eventIndex++));}
                        else while(eventIndex<events.size()&&events.get(eventIndex).time<=current.wall)eventIndex++;
                        continue;
                    }
                    long dt=current.x-previous.x;if(dt<=0)continue;
                    boolean clockJump=current.wall<=previous.wall||Math.abs(current.wall-previous.wall-dt)>2000;
                    boolean gap=(current.quality&9)!=0||clockJump;
                    boolean rebooted=(current.quality&Core.REBOOT_GAP)!=0;
                    // Events can reuse earlier timestamps after the clock is set back.
                    boolean overlapping=previous.wall<latestWall;
                    latestWall=Math.max(latestWall,current.wall);
                    boolean unknown=overlapping||((current.quality|previous.quality)&ATTRIBUTION_UNAVAILABLE)!=0;
                    boolean attributable=!gap&&!unknown&&!rebooted;
                    boolean resetTimeline=clockJump||rebooted||overlapping
                        ||(previous.quality&ATTRIBUTION_UNAVAILABLE)!=0&&(current.quality&ATTRIBUTION_UNAVAILABLE)==0;
                    if(resetTimeline){
                        timeline.seed(current.screen,false);
                        if(current.wall<=previous.wall)eventIndex=0;
                    }
                    int first=eventIndex;while(eventIndex<events.size()&&events.get(eventIndex).time<=current.wall)eventIndex++;
                    ScreenUsage.Builder spans=new ScreenUsage.Builder();Map<String,Long> split;
                    if(!attributable){
                        split=Collections.singletonMap(Core.UNATTRIBUTED,dt);
                        if(!clockJump&&!overlapping)for(int i=first;i<eventIndex;i++)timeline.apply(events.get(i));
                        if(gap)depletion.reset();
                    }
                    else split=attributeInterval(timeline,previous,current,events.subList(first,eventIndex),spans);
                    ScreenUsage.Builder mapped=attributable?spans.onRecordClock(previous.wall,current.wall,wallStart+previous.x,wallStart+current.x):null;
                    if(mapped!=null){split=new LinkedHashMap<>();for(ScreenUsage.AppSpan span:mapped.apps)split.put(span.pkg,split.getOrDefault(span.pkg,0L)+span.end-span.start);}
                    boolean discharging=!game||current.discharge;
                    if(discharging&&!rebooted){
                        boolean rebased=(current.quality&Core.DISCHARGE_REBASE)!=0;
                        if(rebased)depletion.reset();
                        double loss=gap||rebased?Double.NaN:depletion.consume(previous.rm,current.rm,dt,current.maxGap);
                        double energy=Core.dischargeEnergyMwh(previous.voltage,current.voltage,loss);
                        for(Map.Entry<String,Long> part:split.entrySet())
                            result.apps.computeIfAbsent(part.getKey(),pkg->new UsageTotal()).add(part.getKey(),part.getValue(),dt,loss,energy);
                        if(mapped!=null){
                            for(ScreenUsage.Span span:mapped.spans)result.coverage.accept(span.start,span.end,span.on);
                            for(ScreenUsage.AppSpan span:mapped.apps)result.coverage.acceptApp(span.start,span.end,span.pkg);
                        }
                        if(game)result.gameEnergy.put(current.x,nullable(energy));
                    }else depletion.reset();
                    previous=current;result.processed=current.x;result.wall=current.wall;result.changed=true;
                }
        }
        if(result.processed>=0){
            result.credit=depletion.checkpoint();result.timeline=encode(timeline);
            if(includeFps&&game)planGameFps(result,wallStart,startX,result.processed);
        }
        return result;
    }
    private GameAppFps savedGameFps(long id){
        try(Cursor c=db.rawQuery("SELECT f.sample_x,f.totals FROM game_app_fps f JOIN sessions s ON s.id=f.session WHERE f.session=? AND f.app_revision=s.app_revision",new String[]{""+id})){
            if(c.moveToFirst())return GameAppFps.restore(c.getLong(0),c.getString(1));
        }catch(JSONException invalid){FallbackDiagnostics.record("应用平均帧率缓存",invalid);}
        return new GameAppFps();
    }
    private void planGameFps(Settlement result,long wallStart,long startX,long through)throws JSONException {
        GameAppFps fps=result.dirty?new GameAppFps():savedGameFps(result.id);
        long from=Math.max(startX,fps.sampleX);
        if(through<=from)return;
        ScreenUsage.Builder coverage=new ScreenUsage.Builder();
        long prefixEnd=Math.min(through,result.cursor);
        // Use already committed attribution for the prefix and this plan's spans
        // for its new intervals. Joining adjacent spans also covers sample windows
        // that cross a settlement checkpoint while the same app stays in front.
        if(!result.dirty&&prefixEnd>from)
            for(ScreenUsage.AppSpan span:screenApps(result.id,wallStart+from,wallStart+prefixEnd))
                coverage.acceptApp(span.start,span.end,span.pkg);
        for(ScreenUsage.AppSpan span:result.coverage.apps)
            coverage.acceptApp(Math.max(span.start,wallStart+from),span.end,span.pkg);
        try(Cursor c=db.rawQuery("SELECT x,data FROM performance_samples WHERE session=? AND x>? AND x<=? ORDER BY x",
                new String[]{""+result.id,""+from,""+through})){
            while(c.moveToNext())fps.sample(c.getLong(0),c.getString(1),wallStart,coverage.apps);
        }
        if(fps.sampleX>from){
            result.fpsSampleX=fps.sampleX;result.fpsTotals=fps.encode();result.changed|=fps.measured;
        }
    }
    void calculate(long id)throws Exception{commit(plan(id));}
    /** Commit only if the record and the event/checkpoint revision still match. */
    void commit(Settlement result){
        if(result==null)return;long id=result.id;
        boolean own=!db.inTransaction();if(own)db.beginTransaction();
        try{
            boolean ended;
            try(Cursor c=db.rawQuery("SELECT s.active FROM usage_deferred d JOIN sessions s ON s.id=d.session WHERE d.session=? AND d.finalized=0 AND d.event_revision=? AND d.computed_x=? AND d.dirty=?",new String[]{""+id,""+result.revision,""+result.cursor,result.dirty?"1":"0"})){
                if(!c.moveToFirst())return;ended=c.getInt(0)==0;
            }
            if(result.dirty){
                db.execSQL("DELETE FROM apps WHERE session=?",new Object[]{id});
                db.execSQL("INSERT INTO apps("+APP_COLUMNS+") SELECT "+APP_COLUMNS+" FROM usage_baseline WHERE session=?",new Object[]{id});
                db.execSQL("DELETE FROM game_app_fps WHERE session=?",new Object[]{id});
                db.execSQL("DELETE FROM screen_spans WHERE session=? AND start_wall>=?",new Object[]{id,result.start});db.execSQL("DELETE FROM screen_app_spans WHERE session=? AND start_wall>=?",new Object[]{id,result.start});
                db.execSQL("UPDATE sessions SET app_revision=app_revision+1 WHERE id=?",new Object[]{id});
            }
            result.apps.forEach((pkg,total)->saveUsage(id,pkg,total));
            saveScreenSpans(id,result.coverage.spans);saveScreenApps(id,result.coverage.apps);
            if(result.fpsTotals!=null)db.execSQL(
                "INSERT INTO game_app_fps(session,sample_x,app_revision,totals) VALUES(?,?,(SELECT app_revision FROM sessions WHERE id=?),?)"
                +" ON CONFLICT(session) DO UPDATE SET sample_x=excluded.sample_x,app_revision=excluded.app_revision,totals=excluded.totals"
                +" WHERE excluded.app_revision<>game_app_fps.app_revision OR excluded.sample_x>game_app_fps.sample_x",
                new Object[]{id,result.fpsSampleX,id,result.fpsTotals});
            for(Map.Entry<Long,Double> sample:result.gameEnergy.entrySet())db.execSQL("UPDATE game_rm_intervals SET energy_mwh=? WHERE session=? AND x=?",new Object[]{sample.getValue(),id,sample.getKey()});
            if(result.processed>=0)db.execSQL("UPDATE usage_deferred SET computed_x=?,computed_wall=?,credit=?,timeline=?,dirty=0 WHERE session=?",new Object[]{result.processed,result.wall,result.credit,result.timeline,id});
            if(ended)finalizeCalculated(id);
            if(own)db.setTransactionSuccessful();
        }finally{if(own)db.endTransaction();}
        if(result.changed&&host!=null)host.statsChanged();
    }
    static final Method USAGE_INSTANCE_ID=usageInstanceMethod();
    static Method usageInstanceMethod() {
        try {return UsageEvents.Event.class.getMethod("getInstanceId");}
        catch(ReflectiveOperationException|SecurityException e){return null;}
    }
    static int usageInstance(UsageEvents.Event event) {
        if(USAGE_INSTANCE_ID!=null)try {return (Integer)USAGE_INSTANCE_ID.invoke(event);}
        catch(ReflectiveOperationException|SecurityException ignored){}
        return 0; // Class name remains the fallback on ROMs without instance IDs.
    }
    static List<Core.Event> queryUsage(Context ctx,long start,long end)throws Exception {
        UsageStatsManager manager=ctx.getSystemService(UsageStatsManager.class);
        if(manager==null)throw new IOException("应用使用统计服务暂不可用");
        UsageEvents events=manager.queryEvents(start,end+1);
        if(events==null)throw new IOException("UsageStats 未返回数据，可能尚未解锁");
        List<Core.Event> list=new ArrayList<>();
        appendEvents(list,events,0);
        for(int user:CloneProfiles.users(ctx)){
            try{
                UsageEvents clone=CloneProfiles.events(ctx,manager,user,start,end+1);
                if(clone==null)continue;
                List<Core.Event> extra=new ArrayList<>();
                appendEvents(extra,clone,user);
                list.addAll(extra);
            }catch(Exception|LinkageError unavailable){
                // A locked or unsupported clone must not invalidate the owner's batch.
            }
        }
        list.sort(Comparator.comparingLong(e2->e2.time));return list;
    }
    static boolean includeUsageEvent(int type,int user){
        // Only the owner supplies device-wide screen, lock and boot edges.
        return type==UsageEvents.Event.ACTIVITY_RESUMED||type==UsageEvents.Event.ACTIVITY_PAUSED
            ||type==UsageEvents.Event.ACTIVITY_STOPPED||user==0&&(
                type==UsageEvents.Event.SCREEN_INTERACTIVE||type==UsageEvents.Event.SCREEN_NON_INTERACTIVE
                ||type==UsageEvents.Event.KEYGUARD_SHOWN||type==UsageEvents.Event.KEYGUARD_HIDDEN
                ||type==UsageEvents.Event.DEVICE_SHUTDOWN||type==UsageEvents.Event.DEVICE_STARTUP);
    }
    private static void appendEvents(List<Core.Event> list,UsageEvents events,int user){
        UsageEvents.Event e=new UsageEvents.Event();
        while(events.hasNextEvent()) {
            events.getNextEvent(e);
            int t=e.getEventType();
            if(!includeUsageEvent(t,user))continue;
            String key=CloneProfiles.key(user,e.getPackageName());
            if(user!=0&&key==null)continue;
            list.add(new Core.Event(e.getTimeStamp(),t,key,e.getClassName(),usageInstance(e)));
        }
    }
    void saveScreenSpans(long id,List<ScreenUsage.Span> spans){
        if(spans.isEmpty())return;
        boolean own=!db.inTransaction();if(own)db.beginTransaction();
        try{
            for(ScreenUsage.Span span:spans)db.execSQL("INSERT OR IGNORE INTO screen_spans(session,start_wall,end_wall,screen_on) VALUES(?,?,?,?)",new Object[]{id,span.start,span.end,span.on?1:0});
            if(own)db.setTransactionSuccessful();
        }finally{if(own)db.endTransaction();}
    }
    List<ScreenUsage.Span> screenSpans(long id,long from,long to){
        List<ScreenUsage.Span> spans=new ArrayList<>();
        try(Cursor c=db.rawQuery("SELECT start_wall,end_wall,screen_on FROM screen_spans WHERE session=? AND end_wall>? AND start_wall<? ORDER BY start_wall,end_wall",new String[]{""+id,""+from,""+to})){
            while(c.moveToNext())spans.add(new ScreenUsage.Span(c.getLong(0),c.getLong(1),c.getInt(2)!=0));
        }
        return ScreenUsage.normalized(spans,from,to);
    }
    /** Read settled screen spans for chart rendering without backfilling UsageStats. */
    JSONObject screenOffSpans(long id)throws Exception{
        JSONArray found=rows("SELECT kind,start_wall,start_elapsed,end_elapsed,app_revision FROM sessions WHERE id=?",new String[]{""+id});
        if(found.length()==0)throw new IOException("记录不存在或已删除");
        JSONObject record=found.getJSONObject(0);
        if(!record.getString("kind").equals("discharge"))throw new IOException("息屏投影仅用于放电记录");
        long start=record.getLong("start_wall"),end=start+Math.max(0,record.getLong("end_elapsed")-record.getLong("start_elapsed"));
        List<ScreenUsage.Span> saved=screenSpans(id,start,end);
        JSONArray intervals=new JSONArray(),transitions=new JSONArray();
        ScreenUsage.Span previous=null;
        for(ScreenUsage.Span span:saved){
            if(!span.on)intervals.put(new JSONArray().put(span.start-start).put(span.end-start));
            if(previous!=null&&previous.end==span.start&&previous.on!=span.on)transitions.put(span.start-start);
            previous=span;
        }
        return new JSONObject().put("ok",true).put("spans",intervals).put("transitions",saved.isEmpty()?JSONObject.NULL:transitions)
            .put("appRevision",record.optLong("app_revision")).put("endElapsed",record.getLong("end_elapsed"));
    }
    /** Dashboard-only: total and calendar-day charts for one ordinary discharge. */
    JSONObject homeDischargeUsage(long selected)throws JSONException{
        long id=0,from=0,to=0;
        boolean usagePending=false;
        ScreenUsage.Hours result=new ScreenUsage.Hours();
        TimeZone zone=TimeZone.getDefault();
        JSONArray days=new JSONArray();
        if(selected!=0){
            String sql="SELECT id,start_wall,start_elapsed,end_elapsed,active FROM sessions "+
                "WHERE kind='discharge' AND fast_seconds=0 AND "+
                (selected<0?"active=0 ORDER BY id DESC LIMIT 1":"id=? AND active=1");
            JSONArray rows=rows(sql,selected<0?null:new String[]{Long.toString(selected)});
            JSONObject record=rows.optJSONObject(0);
            if(record!=null){
                id=record.getLong("id");
                from=record.getLong("start_wall");
                long startElapsed=record.getLong("start_elapsed");
                long endElapsed=record.getLong("end_elapsed");
                if(record.getInt("active")==1){
                    Core.Reading settled=host.settledReading(id);
                    endElapsed=settled==null?startElapsed:Math.min(endElapsed,settled.elapsed);
                }else usagePending=pending(id);
                to=confirmedEnd(id,from,from+Math.max(0,endElapsed-startElapsed));
                if(to>from)for(Map.Entry<Long,ScreenUsage.Hours> entry:
                    ScreenUsage.byDay(screenSpans(id,from,to),from,to,zone).entrySet()){
                    ScreenUsage.Hours daily=entry.getValue();
                    JSONArray bars=new JSONArray();
                    int coveredHours=0;
                    for(int h=0;h<24;h++){
                        if(daily.covered[h]>0)coveredHours|=1<<h;
                        bars.put(daily.on[h]);
                        result.on[h]+=daily.on[h];
                    }
                    result.totalOn+=daily.totalOn;result.totalCovered+=daily.totalCovered;
                    days.put(new JSONObject().put("start",entry.getKey()).put("hours",bars)
                        .put("known",daily.totalCovered>0).put("coveredHours",coveredHours));
                }
            }
        }
        JSONArray hours=new JSONArray();
        for(long on:result.on)hours.put(on);
        return new JSONObject().put("ok",true).put("recordId",id).put("known",result.totalCovered>0)
            .put("usagePending",usagePending).put("settledEnd",to)
            .put("hours",hours).put("unknownMs",Math.max(0,to-from-result.totalCovered))
            .put("days",days).put("totalMs",result.totalOn).put("zone",zone.getID());
    }
    JSONObject screenUsage(long id,long requested,long requestedFrom,long requestedTo,int seed)throws Exception{
        JSONArray found=rows("SELECT start_wall,start_elapsed,end_elapsed,active,kind,clock_adjusted FROM sessions WHERE id=?",new String[]{""+id});
        if(found.length()==0)throw new IOException("记录不存在或已删除");JSONObject record=found.getJSONObject(0);
        if(!record.getString("kind").equals("discharge"))throw new IOException("亮屏使用时长仅用于放电记录");
        TimeZone zone=TimeZone.getDefault();long day=ScreenUsage.midnight(requested,zone),next=ScreenUsage.nextDay(day,zone);
        long recordStart=record.getLong("start_wall"),recordEnd=recordStart+Math.max(0,record.getLong("end_elapsed")-record.getLong("start_elapsed"));
        if(day>recordEnd||next<=recordStart)throw new IOException("日期不在记录范围内");
        long cutoff=recordEnd;
        if(host.activeSession(id)&&record.optInt("active")==1){Core.Reading settled=host.settledReading(id);cutoff=settled==null?recordStart:Math.min(recordEnd,recordStart+settled.elapsed-record.getLong("start_elapsed"));}
        cutoff=confirmedEnd(id,recordStart,cutoff);
        long from=Math.max(Math.max(day,recordStart),requestedFrom>0?requestedFrom:day),to=Math.max(from,Math.min(Math.min(next,cutoff),requestedTo>0?requestedTo:next));
        List<ScreenUsage.Span> spans=screenSpans(id,from,to),missing=ScreenUsage.holes(spans,from,to);
        String key=id+":"+from+":"+to+":"+zone.getID();
        // UsageStats uses wall time. After a clock change only already captured,
        // normalized spans are trustworthy; querying chart timestamps is unsafe.
        if(!owns(id)&&record.optInt("clock_adjusted")==0&&!missing.isEmpty()&&claimUsageRead(key)){
            List<ScreenUsage.Span> extra=Collections.emptyList();
            try{
                int user=(Integer)Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null);
                if(user==0){
                    extra=new ArrayList<>();
                    for(ScreenUsage.Span gap:missing){
                        int state=gap.start==from?seed:0;long queryStart=state==1||state==2?gap.start:Math.max(0,gap.start-86400000L);
                        // Use the last confirmed state; never query a confirmed span again.
                        try(Cursor c=db.rawQuery("SELECT end_wall,screen_on FROM screen_spans WHERE session=? AND end_wall<=? ORDER BY end_wall DESC LIMIT 1",new String[]{""+id,""+gap.start})){
                            if(c.moveToFirst()&&c.getLong(0)>=queryStart){queryStart=c.getLong(0);state=c.getInt(1)!=0?2:1;}
                        }
                        extra.addAll(ScreenUsage.fromEvents(queryUsage(ctx,queryStart,gap.end),gap.start,gap.end,state));
                    }
                }
            }catch(Throwable error){host.observe(error);}
            if(!extra.isEmpty()){saveScreenSpans(id,extra);spans.addAll(extra);spans=ScreenUsage.normalized(spans,from,to);}
        }
        ScreenUsage.Hours hours=ScreenUsage.hours(spans,from,to,zone);JSONArray on=new JSONArray(),covered=new JSONArray(),segments=new JSONArray();
        for(int hour=0;hour<24;hour++){on.put(hours.on[hour]);covered.put(hours.covered[hour]);}
        for(ScreenUsage.Span span:spans)segments.put(new JSONArray().put(span.start).put(span.end).put(span.on?1:0));
        return new JSONObject().put("ok",true).put("dayStart",day).put("dayEnd",next).put("rangeStart",from).put("rangeEnd",to).put("settledEnd",cutoff).put("segments",segments)
            .put("hours",on).put("covered",covered).put("totalMs",hours.totalOn).put("coveredMs",hours.totalCovered).put("unknownMs",Math.max(0,to-from-hours.totalCovered)).put("appRevision",appRevision(id));
    }
    void saveScreenApps(long id,List<ScreenUsage.AppSpan> spans){
        if(spans.isEmpty())return;boolean own=!db.inTransaction();if(own)db.beginTransaction();
        try{
            for(ScreenUsage.AppSpan span:spans)db.execSQL("INSERT OR IGNORE INTO screen_app_spans(session,start_wall,end_wall,pkg) VALUES(?,?,?,?)",new Object[]{id,span.start,span.end,span.pkg});
            if(own)db.setTransactionSuccessful();
        }finally{if(own)db.endTransaction();}
    }
    List<ScreenUsage.AppSpan> screenApps(long id,long from,long to){
        List<ScreenUsage.AppSpan> out=new ArrayList<>();long cursor=from;
        try(Cursor c=db.rawQuery("SELECT start_wall,end_wall,pkg FROM screen_app_spans WHERE session=? AND end_wall>? AND start_wall<? ORDER BY start_wall,end_wall",new String[]{""+id,""+from,""+to})){
            while(c.moveToNext()){long a=Math.max(cursor,c.getLong(0)),b=Math.min(to,c.getLong(1));if(b>a){out.add(new ScreenUsage.AppSpan(a,b,c.getString(2)));cursor=b;}}
        }return out;
    }
    JSONObject intervalApps(long id,long after)throws Exception{
        JSONArray found=rows("SELECT kind,fast_seconds,start_wall,start_elapsed,end_elapsed FROM sessions WHERE id=?",new String[]{""+id});
        if(found.length()==0)throw new IOException("记录不存在或已删除");JSONObject record=found.getJSONObject(0);
        if(!record.getString("kind").equals("discharge")||record.optDouble("fast_seconds")>0)throw new IOException("区间应用仅用于普通放电记录");
        long through=record.getLong("end_elapsed")-record.getLong("start_elapsed");boolean complete=true;
        if(owns(id))try(Cursor c=db.rawQuery("SELECT computed_x FROM usage_deferred WHERE session=?",new String[]{""+id})){c.moveToFirst();long computed=c.getLong(0);complete=computed>=through;through=Math.min(through,computed);}
        List<long[]> intervals=new ArrayList<>();boolean more=false;
        try(Cursor c=db.rawQuery("SELECT x,interval_ms FROM samples WHERE session=? AND x>? AND x<=? AND (interval_ms IS NULL OR interval_ms>=20000) ORDER BY x LIMIT 2001",new String[]{""+id,""+(Math.max(0,after)-1),""+through})){
            while(c.moveToNext()){
                if(intervals.size()==2000){more=true;break;}
                long x=c.getLong(0),dt=c.isNull(1)?0:Math.max(0,c.getLong(1));intervals.add(new long[]{Math.max(0,x-dt),x});
            }
        }
        long start=record.getLong("start_wall"),retryCursor=-1;JSONArray apps=new JSONArray();JSONObject labels=new JSONObject();int offset=0;
        List<ScreenUsage.AppSpan> spans=intervals.isEmpty()?Collections.emptyList():screenApps(id,start+intervals.get(0)[0],start+intervals.get(intervals.size()-1)[1]);
        for(long[] interval:intervals){
            long from=start+interval[0],to=start+interval[1],covered=0;Map<String,Long> totals=new TreeMap<>();
            while(offset<spans.size()&&spans.get(offset).end<=from)offset++;
            for(int i=offset;i<spans.size()&&spans.get(i).start<to;i++){
                ScreenUsage.AppSpan span=spans.get(i);long ms=Math.min(to,span.end)-Math.max(from,span.start);if(ms<=0)continue;
                covered+=ms;if(!span.pkg.equals(Core.OFF))totals.put(span.pkg,totals.getOrDefault(span.pkg,0L)+ms);
            }
            if(covered<to-from){complete=false;if(retryCursor<0)retryCursor=interval[1];}
            String top="";long longest=0;for(Map.Entry<String,Long> entry:totals.entrySet())if(entry.getValue()>longest){top=entry.getKey();longest=entry.getValue();}
            if(longest>0&&!labels.has(top)){
                String label=top.equals(Core.OTHER)?"其他亮屏使用":AppMetadata.label(ctx,top);
                labels.put(top,label);
            }
            apps.put(new JSONArray().put(interval[1]).put(longest>0?top:JSONObject.NULL).put(to<=from?"none":longest>0?"app":covered>=to-from?"off":"missing"));
        }
        return new JSONObject().put("ok",true).put("apps",apps).put("labels",labels).put("cursor",intervals.isEmpty()?after:intervals.get(intervals.size()-1)[1]+1).put("more",more).put("through",through).put("complete",complete)
            .put("retryCursor",retryCursor<0?JSONObject.NULL:retryCursor).put("appRevision",appRevision(id));
    }
    // Only attribute time that contributed to the dashboard's confirmed screen-on bars.
    private JSONObject confirmedAppTimes(long id,long from,long to,List<ScreenUsage.AppSpan> apps)throws JSONException{
        List<ScreenUsage.Span> screen=screenSpans(id,from,to);
        JSONObject times=new JSONObject();
        int first=0;
        for(ScreenUsage.AppSpan app:apps){
            if(Core.OFF.equals(app.pkg))continue;
            while(first<screen.size()&&screen.get(first).end<=app.start)first++;
            long ms=0;
            for(int i=first;i<screen.size()&&screen.get(i).start<app.end;i++){
                ScreenUsage.Span span=screen.get(i);
                if(span.on)ms+=Math.min(span.end,app.end)-Math.max(span.start,app.start);
            }
            if(ms>0)times.put(app.pkg,times.optLong(app.pkg)+ms);
        }
        return times;
    }
    JSONObject hourApps(long id,long requestedFrom,long requestedTo)throws Exception{
        return hourApps(id,requestedFrom,requestedTo,false);
    }
    JSONObject hourApps(long id,long requestedFrom,long requestedTo,boolean confirmedOnly)throws Exception{
        JSONArray found=rows("SELECT start_wall,start_elapsed,end_elapsed,active,kind,clock_adjusted FROM sessions WHERE id=?",new String[]{""+id});
        if(found.length()==0)throw new IOException("记录不存在或已删除");JSONObject record=found.getJSONObject(0);
        if(!record.getString("kind").equals("discharge"))throw new IOException("应用使用时长仅用于放电记录");
        long start=record.getLong("start_wall"),end=start+Math.max(0,record.getLong("end_elapsed")-record.getLong("start_elapsed"));
        if(host.activeSession(id)&&record.optInt("active")==1){Core.Reading settled=host.settledReading(id);end=Math.min(end,settled==null?start:start+settled.elapsed-record.getLong("start_elapsed"));}
        end=confirmedEnd(id,start,end);
        long from=Math.max(start,requestedFrom),to=Math.max(from,Math.min(end,requestedTo));
        if(requestedTo<requestedFrom||requestedTo-requestedFrom>27*3600000L||requestedTo>ScreenUsage.nextDay(requestedFrom,TimeZone.getDefault()))throw new IOException("日期范围无效");
        List<ScreenUsage.AppSpan> spans=screenApps(id,from,to);List<ScreenUsage.Span> coverage=new ArrayList<>();
        for(ScreenUsage.AppSpan span:spans)coverage.add(new ScreenUsage.Span(span.start,span.end,true));
        List<ScreenUsage.Span> holes=ScreenUsage.holes(coverage,from,to);
        String key="apps:"+id+":"+from+":"+to;
        if(!owns(id)&&record.optInt("clock_adjusted")==0&&!holes.isEmpty()&&claimUsageRead(key)){
            try{
                int user=(Integer)Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null);
                if(user==0){
                    long a=holes.get(0).start,b=holes.get(holes.size()-1).end;
                    List<Core.Event> events=queryUsage(ctx,Math.max(0,a-86400000L),b);
                    List<ScreenUsage.Span> known=ScreenUsage.fromEvents(events,a,b);
                    Core.Timeline history=new Core.Timeline();history.seed(false,false);ScreenUsage.Builder captured=new ScreenUsage.Builder();history.split(a,b,events,captured);
                    List<ScreenUsage.AppSpan> extra=new ArrayList<>();
                    for(ScreenUsage.Span gap:holes)for(ScreenUsage.Span confirmed:known){
                        long lo=Math.max(gap.start,confirmed.start),hi=Math.min(gap.end,confirmed.end);if(hi<=lo)continue;
                        for(ScreenUsage.AppSpan span:captured.apps){long x=Math.max(lo,span.start),y=Math.min(hi,span.end);if(y>x)extra.add(new ScreenUsage.AppSpan(x,y,span.pkg));}
                    }
                    if(!extra.isEmpty()){
                        db.beginTransaction();try{
                            saveScreenApps(id,extra);
                            db.execSQL("UPDATE sessions SET app_revision=app_revision+1 WHERE id=?",new Object[]{id});
                            db.setTransactionSuccessful();
                        }finally{db.endTransaction();}
                        if(host!=null)host.statsChanged();
                        spans=screenApps(id,from,to);
                    }
                }
            }catch(Throwable error){FallbackDiagnostics.record("分时应用补读",error);host.observe(error);}
        }
        JSONObject times=confirmedOnly?confirmedAppTimes(id,from,to,spans):null;
        JSONArray segments=new JSONArray();JSONObject labels=new JSONObject();
        for(ScreenUsage.AppSpan span:spans){
            if(times==null)segments.put(new JSONArray().put(span.start).put(span.end).put(span.pkg));
            else if(!times.has(span.pkg))continue;
            if(!labels.has(span.pkg)&&!span.pkg.equals(Core.OFF)){
                String label=span.pkg.equals(Core.OTHER)?"其他亮屏使用":AppMetadata.label(ctx,span.pkg);
                labels.put(span.pkg,label);
            }
        }
        if(times!=null)return new JSONObject().put("ok",true).put("confirmedMs",times).put("labels",labels);
        coverage.clear();for(ScreenUsage.AppSpan span:spans)coverage.add(new ScreenUsage.Span(span.start,span.end,true));
        return new JSONObject().put("ok",true).put("segments",segments).put("labels",labels).put("settledEnd",end)
            .put("complete",ScreenUsage.holes(coverage,from,to).isEmpty()).put("appRevision",appRevision(id));
    }
    long appRevision(long id){
        try(Cursor row=db.rawQuery("SELECT app_revision FROM sessions WHERE id=?",new String[]{""+id})){return row.moveToFirst()?row.getLong(0):0;}
    }
    boolean claimUsageRead(String key){
        long now=SystemClock.elapsedRealtime();
        synchronized(screenUsageReads){
            if(now-screenUsageReads.getOrDefault(key,-60000L)<60000)return false;
            screenUsageReads.put(key,now);
            while(screenUsageReads.size()>64)screenUsageReads.remove(screenUsageReads.keySet().iterator().next());
            return true;
        }
    }
    /** Legacy app totals are immutable; only missing foreground spans may be recovered for tooltips. */
    void legacyIntervalApps(long id)throws Exception{
        JSONArray records=rows("SELECT kind,fast_seconds,start_wall,start_elapsed,end_elapsed,clock_adjusted FROM sessions WHERE id=?",new String[]{""+id});
        if(records.length()==0)return;JSONObject record=records.getJSONObject(0);
        if(!record.getString("kind").equals("discharge")||record.optDouble("fast_seconds")>0||record.optInt("clock_adjusted")!=0)return;
        long from=record.getLong("start_wall"),to=from+record.getLong("end_elapsed")-record.getLong("start_elapsed");
        if(owns(id))try(Cursor c=db.rawQuery("SELECT start_x FROM usage_deferred WHERE session=?",new String[]{""+id})){c.moveToFirst();to=Math.min(to,from+c.getLong(0));}
        if(to<=from)return;
        List<ScreenUsage.Span> coverage=new ArrayList<>();for(ScreenUsage.AppSpan span:screenApps(id,from,to))coverage.add(new ScreenUsage.Span(span.start,span.end,true));
        List<ScreenUsage.Span> holes=ScreenUsage.holes(coverage,from,to);
        if(holes.isEmpty()||!claimUsageRead("legacy-top:"+id))return;
        try{
            int user=(Integer)Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null);if(user!=0)return;
            long a=holes.get(0).start,b=holes.get(holes.size()-1).end;List<Core.Event> events=queryUsage(ctx,Math.max(0,a-86400000L),b);
            List<ScreenUsage.Span> known=ScreenUsage.fromEvents(events,a,b);Core.Timeline timeline=new Core.Timeline();timeline.seed(false,false);
            ScreenUsage.Builder captured=new ScreenUsage.Builder();timeline.split(a,b,events,captured);List<ScreenUsage.AppSpan> extra=new ArrayList<>();
            for(ScreenUsage.Span hole:holes)for(ScreenUsage.Span confirmed:known){long lo=Math.max(hole.start,confirmed.start),hi=Math.min(hole.end,confirmed.end);if(hi<=lo)continue;for(ScreenUsage.AppSpan span:captured.apps){long x=Math.max(lo,span.start),y=Math.min(hi,span.end);if(y>x)extra.add(new ScreenUsage.AppSpan(x,y,span.pkg));}}
            if(!extra.isEmpty()){
                db.beginTransaction();
                try{
                    saveScreenApps(id,extra);
                    db.execSQL("UPDATE sessions SET app_revision=app_revision+1 WHERE id=?",new Object[]{id});
                    db.setTransactionSuccessful();
                }finally{db.endTransaction();}
                if(host!=null)host.statsChanged();
            }
        }catch(Throwable error){FallbackDiagnostics.record("旧记录区间应用补读",error);}
    }
    JSONObject hourlyEnergy(long id,long requested,long requestedFrom)throws Exception{
        JSONArray found=rows("SELECT start_wall,start_elapsed,end_elapsed,active,kind,fast_seconds FROM sessions WHERE id=?",new String[]{""+id});
        if(found.length()==0)throw new IOException("记录不存在或已删除");JSONObject record=found.getJSONObject(0);
        if(!record.getString("kind").equals("discharge"))throw new IOException("分时耗电仅用于放电记录");
        boolean game=record.optDouble("fast_seconds")>0;
        TimeZone zone=TimeZone.getDefault();long day=ScreenUsage.midnight(requested,zone),next=ScreenUsage.nextDay(day,zone);
        long start=record.getLong("start_wall"),end=start+Math.max(0,record.getLong("end_elapsed")-record.getLong("start_elapsed"));
        if(day>end||next<=start)throw new IOException("日期不在记录范围内");
        // The raw game trace can cross midnight before its next RM settlement.
        // Return an empty confirmed range for that day instead of a read error.
        if(game&&host.activeSession(id)&&record.optInt("active")==1){Core.Reading settled=host.settledReading(id);end=Math.max(Math.max(day,start),Math.min(end,settled==null?start:start+settled.elapsed-record.getLong("start_elapsed")));}
        end=Math.max(Math.max(day,start),confirmedEnd(id,start,end));
        long from=Math.max(Math.max(day,start),requestedFrom),to=Math.max(from,Math.min(next,end));
        if(from>Math.min(next,end))throw new IOException("分时耗电读取范围无效");
        JSONObject attribution=hourApps(id,from,to);
        HourlyEnergy hours=new HourlyEnergy(screenApps(id,from,to),from,to,zone);
        if(game)gameHourlyEnergy(hours,id,start,from,to,end);
        else{
        // Include the first sample after midnight: its measured interval may
        // straddle the requested day's end. No graph decimation or 15 W filter.
        long upper=end-start;
        try(Cursor c=db.rawQuery("SELECT x FROM samples WHERE session=? AND x>=? ORDER BY x LIMIT 1",new String[]{""+id,""+(to-start)})){
            if(c.moveToFirst())upper=c.getLong(0);
        }
        try(Cursor c=db.rawQuery("SELECT x,interval_ms,power,quality FROM samples WHERE session=? AND x>? AND x<=? ORDER BY x",new String[]{""+id,""+(from-start),""+upper})){
            while(c.moveToNext()){
                if(c.isNull(1)||c.isNull(2)||(c.getInt(3)&3)!=0)continue;
                long stop=start+c.getLong(0),ms=c.getLong(1);if(ms<=0)continue;
                hours.add(stop-ms,stop,c.getDouble(2));
            }
        }
        }
        JSONArray values=new JSONArray(),covered=new JSONArray(),apps=new JSONArray();JSONObject labels=new JSONObject();
        for(int h=0;h<24;h++){
            values.put(hours.wh[h]);covered.put(hours.covered[h]);JSONArray entries=new JSONArray();
            for(Map.Entry<String,Double> app:hours.apps.get(h).entrySet()){
                String pkg=app.getKey();entries.put(new JSONArray().put(pkg).put(app.getValue()));
                if(!labels.has(pkg)){
                    String label=pkg.equals(Core.OFF)?"息屏":pkg.equals(Core.OTHER)?"其他":AppMetadata.label(ctx,pkg);
                    labels.put(pkg,label);
                }
            }
            apps.put(entries);
        }
        return new JSONObject().put("ok",true).put("rangeStart",from).put("through",to).put("hours",values).put("covered",covered).put("apps",apps).put("labels",labels)
            .put("appRevision",attribution.getLong("appRevision")).put("attributionComplete",attribution.getBoolean("complete"));
    }
    void gameHourlyEnergy(HourlyEnergy hours,long id,long start,long from,long to,long end){
        long exactStart=end-start;
        try(Cursor c=db.rawQuery("SELECT start_x FROM game_rm_intervals WHERE session=? ORDER BY x LIMIT 1",new String[]{""+id})){
            if(c.moveToFirst())exactStart=c.getLong(0);
        }
        // Older records have aggregate app totals but no minute energy history.
        // Reconstruct only their requested day from saved RM/voltage samples.
        long historicalEnd=Math.min(end,start+exactStart);
        if(from<historicalEnd){
            long seed=0;
            try(Cursor c=db.rawQuery("SELECT x FROM samples WHERE session=? AND x<=? ORDER BY x DESC LIMIT 1",new String[]{""+id,""+Math.max(0,from-start-90000)})){
                if(c.moveToFirst())seed=c.getLong(0);
            }
            HourlyEnergy.RmMinutes minute=new HourlyEnergy.RmMinutes(hours,start);
            long upper=Math.min(historicalEnd-start,to-start+90000);
            try(Cursor c=db.rawQuery("SELECT x,rm,voltage,quality FROM samples WHERE session=? AND x>=? AND x<=? ORDER BY x",new String[]{""+id,""+seed,""+upper})){
                while(c.moveToNext())minute.sample(c.getLong(0),c.isNull(1)?Double.NaN:c.getDouble(1),c.isNull(2)?Double.NaN:c.getDouble(2),c.getInt(3));
            }
            minute.finish();
        }
        long upper=end-start;
        try(Cursor c=db.rawQuery("SELECT x FROM game_rm_intervals WHERE session=? AND x>=? ORDER BY x LIMIT 1",new String[]{""+id,""+(to-start)})){
            if(c.moveToFirst())upper=c.getLong(0);
        }
        try(Cursor c=db.rawQuery("SELECT start_x,x,energy_mwh FROM game_rm_intervals WHERE session=? AND x>? AND x<=? ORDER BY x",new String[]{""+id,""+(from-start),""+upper})){
            while(c.moveToNext())if(!c.isNull(2)){
                long a=c.getLong(0),b=c.getLong(1);
                hours.add(start+a,start+b,Core.averagePower(c.getDouble(2),b-a));
            }
        }
    }
    private void saveUsage(long id,String pkg,UsageTotal t){
        db.execSQL("INSERT INTO apps("+APP_COLUMNS+") VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT(session,pkg) DO UPDATE SET "
            +"ms=ms+excluded.ms,mah=mah+excluded.mah,energy_mwh=energy_mwh+excluded.energy_mwh,"
            +"energy_ms=energy_ms+excluded.energy_ms,mah_ms=mah_ms+excluded.mah_ms,"
            +"avg_mwh=COALESCE(avg_mwh,energy_mwh)+excluded.avg_mwh,avg_ms=COALESCE(avg_ms,energy_ms)+excluded.avg_ms",
            new Object[]{id,pkg,t.ms,t.mah,t.energy,t.energyMs,t.mahMs,t.avgMwh,t.avgMs});
    }
    void addUsage(long id,Map<String,Long> split,long dt,double loss,double energy) {
        for(Map.Entry<String,Long> part:split.entrySet()){
            UsageTotal total=new UsageTotal();
            total.add(part.getKey(),part.getValue(),dt,loss,energy);
            saveUsage(id,part.getKey(),total);
        }
        host.statsChanged();
    }

    JSONArray apps(long id)throws Exception {
        JSONArray result=new JSONArray();
        UsageTotal other=new UsageTotal();
        GameAppFps fps=savedGameFps(id);
        try(Cursor c=db.rawQuery("SELECT pkg,ms,mah,energy_mwh,energy_ms,mah_ms,COALESCE(avg_mwh,energy_mwh),COALESCE(avg_ms,energy_ms)"
                +" FROM apps WHERE session=? ORDER BY mah DESC",new String[]{""+id})) {
            while(c.moveToNext()) {
                String pkg=c.getString(0);
                if(pkg.equals(Core.OTHER)||pkg.equals(Core.UNATTRIBUTED)||(!pkg.equals(Core.OFF)&&c.getLong(1)<=60000)){
                    other.readRow(c);continue;
                }
                String label=pkg.equals(Core.OFF)?"息屏待机":AppMetadata.label(ctx,pkg);
                UsageTotal total=new UsageTotal();
                total.readRow(c);
                JSONObject app=total.json(pkg,label);
                Double averageFps=fps.average(pkg);if(averageFps!=null)app.put("avgFps",averageFps);
                result.put(app);
            }
        }
        if(other.ms>0)result.put(other.json(Core.OTHER,"其他"));
        return result;
    }
    JSONArray drainSummary(long id)throws Exception {
        UsageTotal[] totals={new UsageTotal(),new UsageTotal(),new UsageTotal()};
        // Aggregate the original app rows before short apps are merged into Other.
        try(Cursor c=db.rawQuery("SELECT CASE WHEN pkg=? THEN 1 WHEN pkg=? THEN 2 ELSE 0 END,SUM(ms),SUM(mah),SUM(energy_mwh),SUM(energy_ms),SUM(mah_ms),"
                +"SUM(COALESCE(avg_mwh,energy_mwh)),SUM(COALESCE(avg_ms,energy_ms)) FROM apps WHERE session=? GROUP BY 1",
                new String[]{Core.OFF,Core.UNATTRIBUTED,""+id})) {
            while(c.moveToNext())totals[c.getInt(0)].readRow(c);
        }
        return new JSONArray().put(totals[0].json("__screenon__","亮屏耗电"))
            .put(totals[1].json(Core.OFF,"息屏耗电"))
            .put(totals[2].json(Core.UNATTRIBUTED,"其他"));
    }
    JSONArray rows(String sql,String[] args)throws JSONException{return store.rows(sql,args);}
}
