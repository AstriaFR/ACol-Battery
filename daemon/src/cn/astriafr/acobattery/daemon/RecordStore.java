package cn.astriafr.acobattery.daemon;
import android.database.Cursor;
import android.database.sqlite.*;
import org.json.*;
import java.io.*;
import java.util.*;
import cn.astriafr.acobattery.common.*;
import static cn.astriafr.acobattery.daemon.BatteryService.*;
/** One shared connection: lifecycle transactions remain owned by the recorder. */
final class RecordStore {
    static final int SCHEMA_VERSION=17;
    private static final int RECORD_PAGE_SIZE=30;
    long chargeEventRevision;
    static final String SAMPLING_DEFAULTS_MIGRATION="sampling_defaults_14184";
    final SQLiteDatabase db;
    final RecordRetention retention;
    long rangeId=-1,rangeEnd=-1,rangeCount;
    JSONObject rangeValues;
    RecordStore(File data)throws Exception{
        DatabaseRebuild.checkPending(data);
        db=SafeDatabase.openRecords(new File(data,"records.db"));
        db.execSQL("PRAGMA foreign_keys=ON");
        RecordRetention.initRuntime(db);
        db.execSQL("CREATE TABLE IF NOT EXISTS sessions(id INTEGER PRIMARY KEY AUTOINCREMENT,kind TEXT NOT NULL,start_wall INTEGER,start_elapsed INTEGER,boot TEXT,end_elapsed INTEGER,pct_start REAL,pct_end REAL,rm_start REAL,rm_end REAL,active INTEGER NOT NULL,reason TEXT,missed INTEGER DEFAULT 0,anomalies INTEGER DEFAULT 0)");
        db.execSQL("CREATE TABLE IF NOT EXISTS samples(session INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,x INTEGER NOT NULL,rm REAL,pct REAL,current REAL,voltage REAL,power REAL,quality INTEGER NOT NULL,interval_ms INTEGER,PRIMARY KEY(session,x)) WITHOUT ROWID");
        db.execSQL("CREATE TABLE IF NOT EXISTS charge_events(seq INTEGER PRIMARY KEY,session INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,x INTEGER NOT NULL,kind TEXT NOT NULL,mode TEXT,reason TEXT,from_ma INTEGER,to_ma INTEGER,mv INTEGER,batt INTEGER,skin INTEGER)");
        db.execSQL("CREATE INDEX IF NOT EXISTS charge_events_session ON charge_events(session,seq)");
        db.execSQL("CREATE TABLE IF NOT EXISTS apps(session INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,pkg TEXT NOT NULL,ms INTEGER NOT NULL,mah REAL NOT NULL,energy_mwh REAL NOT NULL DEFAULT 0,energy_ms INTEGER NOT NULL DEFAULT 0,mah_ms INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(session,pkg)) WITHOUT ROWID");
        db.execSQL("CREATE TABLE IF NOT EXISTS screen_spans(session INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,start_wall INTEGER NOT NULL,end_wall INTEGER NOT NULL,screen_on INTEGER NOT NULL,PRIMARY KEY(session,start_wall,end_wall)) WITHOUT ROWID");
        db.execSQL("CREATE TABLE IF NOT EXISTS screen_app_spans(session INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,start_wall INTEGER NOT NULL,end_wall INTEGER NOT NULL,pkg TEXT NOT NULL,PRIMARY KEY(session,start_wall,end_wall)) WITHOUT ROWID");
        db.execSQL("CREATE TABLE IF NOT EXISTS game_rm_intervals(session INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,x INTEGER NOT NULL,start_x INTEGER NOT NULL,energy_mwh REAL,PRIMARY KEY(session,x)) WITHOUT ROWID");
        retention=new RecordRetention(db);
        db.execSQL("CREATE TABLE IF NOT EXISTS performance_samples(session INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,x INTEGER NOT NULL,data TEXT NOT NULL,PRIMARY KEY(session,x)) WITHOUT ROWID");
        db.execSQL("CREATE TABLE IF NOT EXISTS performance_profiles(session INTEGER PRIMARY KEY REFERENCES sessions(id) ON DELETE CASCADE,meta TEXT NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS battery_history(id INTEGER PRIMARY KEY AUTOINCREMENT,source_session INTEGER UNIQUE NOT NULL,completed_wall INTEGER NOT NULL,cycles INTEGER,snapshot TEXT)");
        db.execSQL("CREATE TABLE IF NOT EXISTS battery_history_deleted(source_session INTEGER PRIMARY KEY) WITHOUT ROWID");
    }
    static String runtimeValue(SQLiteDatabase db,String key){
        try(Cursor c=db.rawQuery("SELECT value FROM runtime WHERE key=?",new String[]{key})){return c.moveToFirst()?c.getString(0):"";}
    }
    void upgrade()throws IOException{
        SafeDatabase.requireSupportedVersion(db);
        correctDischargePower();
        ensureSampleColumns();
        db.execSQL("UPDATE sessions SET "
            +"pct_start=COALESCE(pct_start,(SELECT pct FROM samples WHERE session=sessions.id AND pct BETWEEN 0 AND 100 ORDER BY x LIMIT 1)),"
            +"pct_end=COALESCE(pct_end,(SELECT pct FROM samples WHERE session=sessions.id AND pct BETWEEN 0 AND 100 ORDER BY x DESC LIMIT 1)) "
            +"WHERE fast_seconds=0 AND (pct_start IS NULL OR pct_end IS NULL) "
            +"AND EXISTS(SELECT 1 FROM samples WHERE session=sessions.id AND pct BETWEEN 0 AND 100)");
    }
    static void markSamplingDefaultsMigrated(SQLiteDatabase db){
        db.execSQL("INSERT OR IGNORE INTO runtime(key,value) VALUES(?,'1')",new Object[]{SAMPLING_DEFAULTS_MIGRATION});
    }
    void correctDischargePower() {
        db.beginTransaction();
        try {
            if(db.getVersion()==3) {
                db.execSQL("UPDATE samples SET power=power/2 WHERE session IN (SELECT id FROM sessions WHERE kind='discharge') AND power IS NOT NULL");
                db.execSQL("UPDATE apps SET energy_mwh=energy_mwh/2 WHERE session IN (SELECT id FROM sessions WHERE kind='discharge')");
                System.err.println("Corrected existing discharge power and app energy by factor 0.5");
            }
            if(db.getVersion()<4)db.setVersion(4);
            db.setTransactionSuccessful();
        } finally {db.endTransaction();}
    }
    void ensureSampleColumns() {
        db.beginTransaction();
        try {
            Set<String> columns=new HashSet<>();
            try(Cursor c=db.rawQuery("PRAGMA table_info(samples)",null)) {while(c.moveToNext())columns.add(c.getString(1));}
            for(String name:new String[]{"cell1","cell2","temp"})if(!columns.contains(name))db.execSQL("ALTER TABLE samples ADD COLUMN "+name+" REAL");
            if(!columns.contains("online"))db.execSQL("ALTER TABLE samples ADD COLUMN online INTEGER");
            if(!columns.contains("wall"))db.execSQL("ALTER TABLE samples ADD COLUMN wall INTEGER");
            for(String name:new String[]{"memory_used","memory_total"})if(!columns.contains(name))db.execSQL("ALTER TABLE samples ADD COLUMN "+name+" REAL");
            Set<String> performanceColumns=new HashSet<>();
            try(Cursor c=db.rawQuery("PRAGMA table_info(performance_samples)",null)){while(c.moveToNext())performanceColumns.add(c.getString(1));}
            if(!performanceColumns.contains("wall"))db.execSQL("ALTER TABLE performance_samples ADD COLUMN wall INTEGER");
            Set<String> sessionColumns=new HashSet<>();
            try(Cursor c=db.rawQuery("PRAGMA table_info(sessions)",null)){while(c.moveToNext())sessionColumns.add(c.getString(1));}
            if(!sessionColumns.contains("cell_count"))db.execSQL("ALTER TABLE sessions ADD COLUMN cell_count INTEGER NOT NULL DEFAULT 2");
            if(!sessionColumns.contains("charging_protocol"))db.execSQL("ALTER TABLE sessions ADD COLUMN charging_protocol TEXT");
            if(!sessionColumns.contains("charging_power_mw"))db.execSQL("ALTER TABLE sessions ADD COLUMN charging_power_mw INTEGER");
            if(!sessionColumns.contains("tail_cycles"))db.execSQL("ALTER TABLE sessions ADD COLUMN tail_cycles INTEGER");
            if(!sessionColumns.contains("tail_float_voltage_max_mv"))db.execSQL("ALTER TABLE sessions ADD COLUMN tail_float_voltage_max_mv INTEGER");
            if(!sessionColumns.contains("fast_seconds"))db.execSQL("ALTER TABLE sessions ADD COLUMN fast_seconds INTEGER NOT NULL DEFAULT 0");
            if(!sessionColumns.contains("performance_seconds")){
                db.execSQL("ALTER TABLE sessions ADD COLUMN performance_seconds INTEGER NOT NULL DEFAULT 0");
                db.execSQL("UPDATE sessions SET performance_seconds=fast_seconds WHERE fast_seconds>0");
            }
            if(!sessionColumns.contains("stats_basis"))db.execSQL("ALTER TABLE sessions ADD COLUMN stats_basis TEXT NOT NULL DEFAULT 'rm'");
            if(!sessionColumns.contains("app_revision"))db.execSQL("ALTER TABLE sessions ADD COLUMN app_revision INTEGER NOT NULL DEFAULT 0");
            if(!sessionColumns.contains("clock_adjusted"))db.execSQL("ALTER TABLE sessions ADD COLUMN clock_adjusted INTEGER NOT NULL DEFAULT 0");
            Set<String> appColumns=new HashSet<>();
            try(Cursor c=db.rawQuery("PRAGMA table_info(apps)",null)){while(c.moveToNext())appColumns.add(c.getString(1));}
            if(!appColumns.contains("mah_ms")){
                db.execSQL("ALTER TABLE apps ADD COLUMN mah_ms INTEGER NOT NULL DEFAULT 0");
                db.execSQL("UPDATE apps SET mah_ms=ms");
            }
            if(db.getVersion()<SCHEMA_VERSION)db.setVersion(SCHEMA_VERSION);
            db.setTransactionSuccessful();
        } finally {db.endTransaction();}
    }
    void backfillHistory(){
        // Existing tail records have dates/cycles only. Never fill them with today's battery values.
        db.execSQL("INSERT OR IGNORE INTO battery_history(source_session,completed_wall,cycles,snapshot) SELECT id,start_wall+(end_elapsed-start_elapsed),tail_cycles,NULL FROM sessions WHERE kind='charge' AND reason='full_tail_confirmed' AND start_wall IS NOT NULL AND end_elapsed>=start_elapsed AND NOT EXISTS(SELECT 1 FROM battery_history_deleted WHERE source_session=sessions.id)");
    }
    JSONObject recordBatteryHistory(JSONObject info,long wall)throws Exception {
        JSONObject snapshot=BatteryHistorySnapshot.capture(info);
        snapshot.put("recordFcc",jsonValue(latestRecordFcc()));
        boolean available=false;
        for(String key:new String[]{"cycles","battFcc","estimatedFcc","recordFcc","battSoh","fcc","soh","cutoffMv","floatVoltageMv"})if(!snapshot.isNull(key)){available=true;break;}
        if(!available)throw new IOException("当前电池信息暂不可用，请稍后重试。");
        Integer cycles=integer(snapshot.opt("cycles").toString());long id;
        db.beginTransaction();try{
            // Positive source IDs belong to automatic charge-session snapshots.
            // Negative IDs identify independent manual snapshots without a schema migration.
            long source;
            try(Cursor c=db.rawQuery("SELECT COALESCE(MIN(source_session),0) FROM battery_history",null)){
                c.moveToFirst();source=Math.min(0,c.getLong(0))-1;
            }
            try(SQLiteStatement insert=db.compileStatement("INSERT INTO battery_history(source_session,completed_wall,cycles,snapshot) VALUES(?,?,?,?)")){
                insert.bindLong(1,source);insert.bindLong(2,wall);
                if(cycles==null)insert.bindNull(3);else insert.bindLong(3,cycles);
                insert.bindString(4,snapshot.toString());id=insert.executeInsert();
            }
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
        return new JSONObject().put("id",id).put("completed_wall",wall).put("cycles",jsonValue(cycles)).put("snapshot",snapshot);
    }
    JSONObject performancePoints(long id,long cursor,int requestedLimit)throws Exception{
        JSONObject out=new JSONObject().put("ok",true);long end,through;
        // Keep the profile and the latest eligible sample in the same SQLite read snapshot.
        try(Cursor c=db.rawQuery("SELECT s.end_elapsed-s.start_elapsed,s.active,s.performance_seconds,p.meta,"
            +"(SELECT MAX(x) FROM performance_samples WHERE session=s.id) "
            +"FROM sessions s LEFT JOIN performance_profiles p ON p.session=s.id WHERE s.id=?",new String[]{""+id})){
            if(!c.moveToFirst())throw new IOException("记录不存在或已删除");
            through=c.isNull(4)?-1:c.getLong(4);
            // The battery clock can lead or lag performance. Keep the session duration
            // but give paginated exports the last performance point of this snapshot.
            end=Math.max(c.getLong(0),through);
            out.put("active",c.getInt(1)!=0).put("intervalMs",Math.round(c.getDouble(2)*1000))
                .put("meta",c.isNull(3)?JSONObject.NULL:new JSONObject(c.getString(3)));
        }
        JSONArray points=new JSONArray(),walls=new JSONArray();long after=Math.max(0,cursor)-1;boolean more=false;
        int limit=Math.max(1,Math.min(8000,requestedLimit));
        try(Cursor c=db.rawQuery("SELECT x,data,wall FROM performance_samples WHERE session=? AND x>? AND x<=? ORDER BY x LIMIT ?",
            new String[]{""+id,""+after,""+through,""+(limit+1)})){
            while(c.moveToNext()){
                if(points.length()==limit){more=true;break;}
                points.put(new JSONArray(c.getString(1)));after=c.getLong(0);
                if(!c.isNull(2))walls.put(new JSONArray().put(after).put(c.getLong(2)));
            }
        }
        return out.put("points",points).put("wallTimes",walls).put("end",end).put("performanceThrough",through)
            .put("cursor",after+1).put("more",more);
    }
    Integer tailCapacity(long id){
        return tailCapacities(Collections.singleton(id)).get(id);
    }
    // Older snapshots may need a tail integral. Read the missing sessions in one indexed query.
    private Map<Long,Integer> tailCapacities(Collection<Long> ids){
        if(ids.isEmpty())return Collections.emptyMap();
        String[] args=new String[ids.size()];
        int index=0;
        for(long id:ids)args[index++]=Long.toString(id);
        String sql="SELECT s.x,s.pct,s.rm,s.current,s.quality,h.cell_count,h.id FROM sessions h JOIN samples s ON s.session=h.id "+
            "WHERE h.id IN ("+String.join(",",Collections.nCopies(args.length,"?"))+") AND h.kind='charge' AND h.active=0 AND h.reason='full_tail_confirmed' "+
            "AND s.x BETWEEN (SELECT MIN(x) FROM samples WHERE session=h.id AND x>=0 AND pct=100) "+
            "AND h.end_elapsed-h.start_elapsed ORDER BY h.id,s.x";
        Map<Long,Integer> result=new HashMap<>();
        try(Cursor c=db.rawQuery(sql,args)){
            Core.TailCapacity estimate=null;
            long session=0;
            while(c.moveToNext()){
                if(estimate==null||session!=c.getLong(6)){
                    if(estimate!=null)result.put(session,estimate.mah());
                    session=c.getLong(6);
                    estimate=new Core.TailCapacity(c.getInt(5));
                }
                estimate.sample(c.getLong(0),c.getDouble(1),c.getDouble(2),
                    c.isNull(3)?Double.NaN:c.getDouble(3),c.getInt(4));
            }
            if(estimate!=null)result.put(session,estimate.mah());
        }
        return result;
    }
    private long lastTailId=-1;
    private Integer lastTailFcc;
    synchronized Integer latestRecordFcc(){
        // Manual snapshots never become the source of a later estimate.
        try(Cursor c=db.rawQuery("SELECT s.id,b.snapshot FROM sessions s LEFT JOIN battery_history b ON b.source_session=s.id "+
                "WHERE s.kind='charge' AND s.active=0 AND s.reason='full_tail_confirmed' ORDER BY s.id DESC LIMIT 1",null)){
            if(!c.moveToFirst())return null;
            long id=c.getLong(0);
            if(id!=lastTailId){
                String text=c.getString(1);
                JSONObject saved=text==null||text.isEmpty()||"null".equals(text)?new JSONObject():new JSONObject(text);
                lastTailFcc=saved.has("recordFcc")?integer(saved.optString("recordFcc")):tailCapacity(id);
                lastTailId=id;
            }
            return lastTailFcc;
        }catch(Exception e){
            FallbackDiagnostics.record("读取充电记录估算满充容量",e);
            return null;
        }
    }
    JSONObject chargeIntegral(long id,long startWall,long duration)throws Exception{
        int cells;
        try(Cursor c=db.rawQuery("SELECT cell_count FROM sessions WHERE id=? AND kind='charge' AND active=0 AND start_wall=? AND end_elapsed-start_elapsed=CAST(? AS INTEGER)",
            new String[]{""+id,""+startWall,""+duration})){
            if(!c.moveToFirst())throw new IOException("已结束的充电记录不可用。");
            cells=c.getInt(0);
        }
        Core.ChargingIntegral integral=new Core.ChargingIntegral(cells);
        try(Cursor c=db.rawQuery("SELECT x,current,quality FROM samples WHERE session=? AND x>=0 AND x<=? ORDER BY x",
            new String[]{""+id,""+duration})){
            while(c.moveToNext())integral.sample(c.getLong(0),c.isNull(1)?Double.NaN:c.getDouble(1),c.getInt(2));
        }
        return new JSONObject().put("ok",true).put("mah",jsonValue(nullable(integral.value())))
            .put("displayMah",jsonValue(nullable(integral.displayValue())));
    }
    /** Charging is transmitted without decimation. Pages limit IPC size, not data fidelity. */
    void rawPoints(JSONObject out,long id,long from,long to,long after)throws Exception {
        JSONArray result=new JSONArray();boolean more=false;long last=-1;
        try(Cursor c=db.rawQuery("SELECT x,rm,pct,current,voltage,power,quality,interval_ms,cell1,cell2,temp,online,wall,memory_used,memory_total FROM samples WHERE session=? AND x>=? AND x<=? AND x>? ORDER BY x LIMIT 12001",
            new String[]{""+id,""+from,""+to,""+after})) {
            while(c.moveToNext()) {
                if(result.length()==12000){more=true;break;}
                result.put(rawPoint(c));last=c.getLong(0);
            }
        }
        out.put("points",result).put("nextAfter",more?last:JSONObject.NULL);
    }
    private static JSONArray rawPoint(Cursor c)throws JSONException {
        JSONArray row=new JSONArray();
        for(int i=0;i<11;i++)row.put(c.isNull(i)?JSONObject.NULL:(i==0||i==6||i==7?c.getLong(i):c.getDouble(i)));
        // Index 11 is reserved for frontend-derived remaining energy.
        row.put(JSONObject.NULL).put(c.isNull(11)?JSONObject.NULL:c.getInt(11)).put(c.isNull(12)?JSONObject.NULL:c.getLong(12));
        return row.put(c.isNull(13)?JSONObject.NULL:c.getDouble(13)).put(c.isNull(14)?JSONObject.NULL:c.getDouble(14));
    }
    JSONArray nearestSample(long id,long from,long to,long x)throws JSONException {
        long target=Math.max(from,Math.min(to,x));
        JSONArray nearest=null;
        String columns="SELECT x,rm,pct,current,voltage,power,quality,interval_ms,cell1,cell2,temp,online,wall,memory_used,memory_total FROM samples WHERE session=?";
        try(Cursor c=db.rawQuery(columns+" AND x>=? AND x<=? ORDER BY x DESC LIMIT 1",new String[]{""+id,""+from,""+target})){
            if(c.moveToFirst())nearest=rawPoint(c);
        }
        try(Cursor c=db.rawQuery(columns+" AND x>? AND x<=? ORDER BY x LIMIT 1",new String[]{""+id,""+target,""+to})){
            if(c.moveToFirst()&&(nearest==null||c.getLong(0)-target<target-nearest.getLong(0)))nearest=rawPoint(c);
        }
        return nearest;
    }
    /** Full-record bounds keep vertical scales stable when the time window changes. */
    void signalRanges(JSONObject out,long id,long from,long to,boolean charge)throws Exception {
        signalRanges(out,id,from,to,charge,true);
    }
    void signalRanges(JSONObject out,long id,long from,long to,boolean charge,boolean cache)throws Exception {
        if(cache&&rangeId==id&&rangeValues!=null){
            long count=rangeCount;
            if(from>0||to<rangeEnd)try(Cursor c=db.rawQuery("SELECT COUNT(*) FROM samples WHERE session=? AND x>=? AND x<=?",new String[]{""+id,""+from,""+to})){
                c.moveToFirst();count=c.getLong(0);
            }
            out.put("rawCount",rangeCount).put("windowCount",count).put("ranges",rangeValues);
            return;
        }
        String[] keys={"rm","pct","displayCurrent","voltage","power","temp","memory_used","memory_total"};
        StringBuilder sql=new StringBuilder("SELECT COUNT(*),SUM(CASE WHEN x>=? AND x<=? THEN 1 ELSE 0 END),MAX(x)");
        for(String key:keys) {
            String value=key.equals("displayCurrent")?"current*CASE WHEN cell_count=2 AND (quality&"
                +(Core.UNCLASSIFIED_CELLS|Core.UNSCALED_CURRENT)+")=0 THEN 2 WHEN cell_count=1 AND (quality&"
                +(Core.UNCLASSIFIED_CELLS|Core.HALF_CHARGE_CURRENT)+")="+Core.HALF_CHARGE_CURRENT+" THEN 0.5 ELSE 1 END":key;
            if(!charge) {
                String allowed="(interval_ms IS NULL OR interval_ms>=20000)";
                if(key.equals("power"))allowed+=" AND power>=0 AND power<=15";
                value="CASE WHEN "+allowed+" THEN "+value+" END";
            }
            sql.append(",MIN(").append(value).append("),MAX(").append(value).append(")");
        }
        sql.append(" FROM samples JOIN sessions ON sessions.id=samples.session WHERE samples.session=?");JSONObject ranges=new JSONObject();
        try(Cursor c=db.rawQuery(sql.toString(),new String[]{""+from,""+to,""+id})) {
            c.moveToFirst();out.put("rawCount",c.getLong(0)).put("windowCount",c.getLong(1));
            for(int i=0;i<keys.length;i++) {
                JSONArray bounds=new JSONArray();
                for(int j=0;j<2;j++){int column=3+i*2+j;bounds.put(c.isNull(column)?JSONObject.NULL:c.getDouble(column));}
                ranges.put(keys[i].equals("memory_used")?"ram":keys[i].equals("memory_total")?"ramTotal":keys[i],bounds);
            }
            if(cache){rangeId=id;rangeEnd=c.isNull(2)?-1:c.getLong(2);rangeCount=c.getLong(0);rangeValues=ranges;}
        }
        out.put("ranges",ranges);
    }
    JSONArray rows(String sql,String[] args)throws JSONException {
        JSONArray result=new JSONArray();
        try(Cursor c=db.rawQuery(sql,args)) {
            String[] keys=c.getColumnNames();
            while(c.moveToNext()) {
                JSONObject row=new JSONObject();
                for(int i=0;i<keys.length;i++) {
                    if(c.isNull(i))row.put(keys[i],JSONObject.NULL);
                    else if(c.getType(i)==Cursor.FIELD_TYPE_INTEGER)row.put(keys[i],c.getLong(i));
                    else if(c.getType(i)==Cursor.FIELD_TYPE_FLOAT)row.put(keys[i],c.getDouble(i));
                    else row.put(keys[i],c.getString(i));
                }
                result.put(row);
            }
        }return result;
    }
    void restoreWarmEvents(long session,ChargeWarmEvents warm){
        try(Cursor c=db.rawQuery("SELECT CASE WHEN kind='hot' THEN 'HOT' ELSE mode END FROM charge_events WHERE session=? AND kind IN ('warm','hot')",new String[]{""+session})){
            while(c.moveToNext())warm.restore(c.getString(0));
        }
    }
    boolean inFloat(long session){
        try(Cursor c=db.rawQuery("SELECT kind FROM charge_events WHERE session=? AND kind IN ('float','float_exit') ORDER BY seq DESC LIMIT 1",new String[]{""+session})){
            return c.moveToFirst()&&"float".equals(c.getString(0));
        }
    }
    // Read committed curve samples, including those recorded before a collector restart.
    private int floatExitCurrent(long session,long exitX){
        String sql="SELECT s.current,h.cell_count,s.quality FROM samples s JOIN sessions h ON h.id=s.session "+
            "WHERE s.session=? AND s.x>=(SELECT x FROM charge_events WHERE session=? AND kind='float' ORDER BY seq DESC LIMIT 1) "+
            "AND s.x<? AND s.online=1 AND s.current>0 ORDER BY s.x DESC";
        double peak=0;
        int count=0;
        try(Cursor c=db.rawQuery(sql,new String[]{""+session,""+session,""+exitX})){
            while(count<3&&c.moveToNext()){
                double ma=Core.sampleCurrent(c.getDouble(0),c.getInt(1),c.getInt(2));
                if(!Core.finite(ma)||ma<=10)continue;
                peak=Math.max(peak,ma);
                count++;
            }
        }
        return (int)Math.round(peak);
    }
    private static final class ProtocolSample {
        Long ma,mv;
    }
    // Select one complete frame from the two latest valid samples before the vote.
    private ProtocolSample protocolFullSample(long session,long x){
        String sql="SELECT s.x,s.cell1,s.cell2,s.current,s.quality,h.cell_count,s.online "+
            "FROM samples s JOIN sessions h ON h.id=s.session WHERE s.session=? AND s.x<=? ORDER BY s.x DESC";
        ProtocolSample sample=new ProtocolSample();
        try(Cursor c=db.rawQuery(sql,new String[]{""+session,""+x})){
            if(!c.moveToNext()||c.getLong(0)!=x||c.getInt(6)!=1)return sample;
            int valid=0;
            double best=0;
            while(valid<2&&(c.getInt(4)&(1|Core.REBOOT_GAP))==0&&c.moveToNext()&&c.getInt(6)==1){
                int quality=c.getInt(4),cells=c.getInt(5);
                if((quality&Core.UNCLASSIFIED_CELLS)!=0||c.isNull(1)||c.isNull(3))continue;
                double mv=c.getDouble(1),raw=c.getDouble(3);
                if(!Core.cellVoltage(mv)||!Core.validGaugeCurrent(raw))continue;
                if(cells==2){
                    if(c.isNull(2)||!Core.cellVoltage(c.getDouble(2)))continue;
                    mv=Math.max(mv,c.getDouble(2));
                }else if(cells!=1)continue;
                valid++;
                if(mv<=best)continue;
                best=mv;
                sample.mv=Math.round(mv);
                sample.ma=Math.round(Core.sampleCurrent(raw,cells,quality));
            }
            return sample;
        }
    }
    void appendEvents(RecordTrack track,List<ChargeEvents.Event> events){
        if(events.isEmpty()||track.game||track.state!=1||track.session<=0)return;
        db.beginTransaction();
        try{
            for(ChargeEvents.Event e:events){
                // Control can run just before the first battery reading on a new connection.
                long x=e.at-track.startElapsed;
                if(x < -1000)continue;
                Number fromMa=e.fromMa,mv=e.mv;
                if("float_exit".equals(e.kind))fromMa=floatExitCurrent(track.session,x);
                if("protocol_full".equals(e.kind)){
                    ProtocolSample sample=protocolFullSample(track.session,x);
                    fromMa=sample.ma;mv=sample.mv;
                }
                db.execSQL("INSERT INTO charge_events(session,x,kind,mode,reason,from_ma,to_ma,mv,batt,skin) VALUES(?,?,?,?,?,?,?,?,?,?)",
                    new Object[]{track.session,Math.max(0,x),e.kind,e.mode,e.reason,fromMa,e.toMa,mv,
                        e.battery==ChargeEvents.UNKNOWN?null:e.battery,e.skin==ChargeEvents.UNKNOWN?null:e.skin});
            }
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
        chargeEventRevision++;
    }
    JSONObject chargeEvents(long id,long after)throws JSONException{
        // Keep socket replies bounded. A sequence cursor retains simultaneous events.
        JSONArray events=rows("SELECT seq,x,kind,mode,reason,from_ma,to_ma,mv,batt,skin FROM charge_events WHERE session=? AND seq>? ORDER BY seq LIMIT 128",
            new String[]{""+id,""+after});
        return new JSONObject().put("ok",true).put("events",events).put("more",events.length()==128)
            .put("chargeEventRevision",chargeEventRevision);
    }
    JSONObject detailRecord(long id)throws JSONException {
        JSONArray records=rows("SELECT sessions.*,ABS(pct_end-pct_start) AS delta_pct,"+
            "CASE WHEN active=0 THEN (SELECT wall FROM samples WHERE session=sessions.id "+
            "AND x<=sessions.end_elapsed-sessions.start_elapsed ORDER BY x DESC LIMIT 1) END AS end_wall "+
            "FROM sessions WHERE id=?",new String[]{""+id});
        return records.optJSONObject(0);
    }
    void updateRanges(long session,long startElapsed,int state,boolean gameContext,Core.Reading previous,Core.Reading r,double recordedPower,int metrics)throws Exception {
        long x=r.elapsed-startElapsed;if(rangeId!=session||x<=rangeEnd||rangeValues==null)return;
        JSONObject next=new JSONObject(rangeValues.toString());
        String[] keys={"rm","pct","displayCurrent","voltage","power","temp","ram","ramTotal"};
        double[] values={GameMetrics.selected(metrics,GameMetrics.CAPACITY,r.rm),GameMetrics.selected(metrics,GameMetrics.LEVEL,r.pct),
            state==1||gameContext?GameMetrics.selected(metrics,GameMetrics.CURRENT,r.compensatedCurrent()):Double.NaN,
            GameMetrics.selected(metrics,GameMetrics.VOLTAGE,r.displayVoltage()),recordedPower,GameMetrics.selected(metrics,GameMetrics.BATTERY_TEMP,r.temp),
            state==0&&!gameContext?r.memoryUsedGB:Double.NaN,state==0&&!gameContext?r.memoryTotalGB:Double.NaN};
        if(state==0&&!gameContext) {
            if(previous!=null&&r.elapsed-previous.elapsed<20000)Arrays.fill(values,Double.NaN);
            else if(recordedPower>15||recordedPower<0)values[4]=Double.NaN;
        }
        for(int i=0;i<keys.length;i++)if(Core.finite(values[i])) {
            JSONArray bounds=next.getJSONArray(keys[i]);
            bounds.put(0,bounds.isNull(0)?values[i]:Math.min(bounds.getDouble(0),values[i]));
            bounds.put(1,bounds.isNull(1)?values[i]:Math.max(bounds.getDouble(1),values[i]));
        }
        rangeValues=next;rangeCount++;rangeEnd=x;
    }

    JSONObject cacheRecords(JSONArray p)throws Exception{JSONObject o=new JSONObject().put("ok",true);
        if(p.length()<1||p.length()>12)throw new IOException("缓存检查参数无效");
        String[] ids=new String[p.length()];StringJoiner placeholders=new StringJoiner(",");
        for(int i=0;i<ids.length;i++){long id=p.getLong(i);if(id<1)throw new IOException("缓存记录无效");ids[i]=""+id;placeholders.add("?");}
        JSONArray existing=new JSONArray(),identities=new JSONArray();try(Cursor c=db.rawQuery("SELECT id,start_wall FROM sessions WHERE id IN ("+placeholders+")",ids)){while(c.moveToNext()){existing.put(c.getLong(0));identities.put(new JSONArray().put(c.getLong(0)).put(c.isNull(1)?JSONObject.NULL:c.getLong(1)));}}
        return o.put("ids",existing).put("records",identities).put("generation",retention.generation());
    }
    JSONObject list(JSONArray p,int hidePct,long settingsVersion)throws Exception{JSONObject o=new JSONObject().put("ok",true);
        boolean all=p.optString(0,"0").equals("1"),favorites=p.length()==8;
        boolean continuation=p.length()>5&&(!favorites||p.getLong(1)!=0);
        long expected=p.length()>5?p.getLong(5):0;
        o.put("listVersion",settingsVersion);
        if((continuation||favorites&&expected!=0)&&expected!=settingsVersion)return o.put("listChanged",true);
        int year=p.optInt(2,0),month=p.optInt(3,0);long from=0,to=0;
        if(year>=1970&&year<=9999&&month>=1&&month<=12){
            Calendar c=Calendar.getInstance();c.clear();c.set(year,month-1,1,0,0,0);from=c.getTimeInMillis();c.add(Calendar.MONTH,1);to=c.getTimeInMillis();
        }
        String filter=RecordFilter.where(all,hidePct,p.optInt(4,0),from,to);
        String[] filterArgs=new String[0];
        if(favorites){
            String ids=p.getString(7);
            if(!RecordFilter.validFavoriteIds(ids))throw new IOException("收藏记录参数无效");
            filterArgs=ids.split(",");
            filter+=(filter.isEmpty()?" WHERE ":" AND ")+"id IN ("+String.join(",",Collections.nCopies(filterArgs.length,"?"))+")";
        }
        String select="SELECT *,ABS(pct_end-pct_start) AS delta_pct FROM sessions";
        int count=filterArgs.length;
        String[] pageArgs=Arrays.copyOf(filterArgs,count+(continuation?3:1));
        if(continuation){
            long before=p.getLong(1);int rank=p.getInt(6);
            if(before<=0||rank<0||rank>2)throw new IOException("记录分页游标无效");
            String pageFilter=filter+(filter.isEmpty()?" WHERE ":" AND ")+RecordOrder.AFTER;
            pageArgs[count]=""+rank;pageArgs[count+1]=""+rank;pageArgs[count+2]=""+before;
            o.put("records",rows(select+pageFilter+RecordOrder.SQL+" LIMIT "+RECORD_PAGE_SIZE,pageArgs));
        }else{
            int offset=Math.max(0,Math.min(1_000_000,p.optInt(1,0)));
            pageArgs[count]=""+offset;
            o.put("records",rows(select+filter+RecordOrder.SQL+" LIMIT "+RECORD_PAGE_SIZE+" OFFSET ?",pageArgs));
        }
        try(Cursor c=db.rawQuery("SELECT COUNT(*) FROM sessions"+filter,filterArgs)){c.moveToFirst();o.put("total",c.getInt(0));}
        try(Cursor c=db.rawQuery("SELECT COUNT(*) FROM sessions",null)){c.moveToFirst();o.put("totalRecords",c.getInt(0));}return o;
    }
    private JSONArray historyItems(JSONArray items)throws JSONException{
        Map<Long,JSONObject> missing=new LinkedHashMap<>();
        for(int i=0;i<items.length();i++){
            JSONObject item=items.getJSONObject(i);
            long source=item.optLong("source_session");
            item.remove("source_session");
            String text=item.optString("snapshot","");
            JSONObject saved=new JSONObject();
            if(!text.isEmpty()&&!"null".equals(text)){
                try{saved=new JSONObject(text);}
                catch(JSONException invalid){FallbackDiagnostics.record("读取电池历史记录",invalid);}
            }
            if(source>0&&!saved.has("recordFcc"))missing.put(source,saved);
            BatteryHistorySnapshot.prepareDetail(saved);
            item.put("snapshot",saved);
        }
        Map<Long,Integer> estimates=tailCapacities(missing.keySet());
        for(Map.Entry<Long,JSONObject> row:missing.entrySet())
            row.getValue().put("recordFcc",jsonValue(estimates.get(row.getKey())));
        return items;
    }
    JSONObject history(String action,JSONArray p)throws Exception{JSONObject o=new JSONObject().put("ok",true);
        if(action.equals("battery_history_trend")){
            long after=Math.max(0,p.optLong(0,0)),through=p.optLong(1,0);
            if(through==0)try(Cursor c=db.rawQuery("SELECT COALESCE(MAX(id),0) FROM battery_history",null)){c.moveToFirst();through=c.getLong(0);}
            JSONArray values=rows("SELECT id,source_session,completed_wall,cycles,snapshot FROM battery_history WHERE id>? AND id<=? ORDER BY id LIMIT 201",
                new String[]{""+after,""+through});
            boolean more=values.length()>200;
            if(more)values.remove(200);
            historyItems(values);
            long last=after;
            for(int i=0;i<values.length();i++){
                JSONObject item=values.getJSONObject(i),saved=item.getJSONObject("snapshot");
                last=item.getLong("id");
                item.remove("snapshot");
                item.put("wall",item.remove("completed_wall"));
                item.put("fcc",saved.has("mappedFcc")?saved.get("mappedFcc"):jsonValue(BatteryHistorySnapshot.trustedFcc(saved)))
                    .put("fccAbove",jsonValue(saved.opt("mappedFccAbove")))
                    .put("recordFcc",jsonValue(saved.opt("recordFcc")))
                    .put("designCapacity",jsonValue(saved.opt("designCapacity")));
            }
            return o.put("items",values).put("through",through).put("nextAfter",more?last:JSONObject.NULL);
        }
        if(action.equals("battery_history")){
            String sql="SELECT id,source_session,completed_wall,cycles,snapshot FROM battery_history";
            if(p.length()<2){
                int offset=Math.max(0,Math.min(1_000_000,p.optInt(0,0)));
                JSONArray items=rows(sql+" ORDER BY id DESC LIMIT 20 OFFSET ?",new String[]{""+offset});
                try(Cursor count=db.rawQuery("SELECT COUNT(*) FROM battery_history",null)){count.moveToFirst();o.put("total",count.getInt(0));}
                return o.put("items",historyItems(items));
            }
            long cursor=Math.max(0,p.optLong(0,0));boolean newer=p.getInt(1)==1;
            String[] args=cursor>0||newer?new String[]{""+cursor}:null;
            if(newer)sql+=" WHERE id>? ORDER BY id";
            else sql+=(cursor>0?" WHERE id<?":"")+" ORDER BY id DESC";
            JSONArray items=rows(sql+" LIMIT 21",args);
            boolean more=items.length()>20;if(more)items.remove(20);
            return o.put("items",historyItems(items)).put("more",more);
        }
        if(action.equals("battery_history_detail")){
            long historyId=p.optLong(0,0);if(historyId<1)throw new IOException("历史记录 ID 无效");
            JSONArray items=rows("SELECT id,source_session,completed_wall,cycles,snapshot FROM battery_history WHERE id=?",new String[]{""+historyId});
            if(items.length()==0)throw new IOException("电池历史记录不存在");
            return o.put("item",historyItems(items).getJSONObject(0));
        }
        if(action.equals("battery_history_delete")){
            long historyId=p.optLong(0,0);if(historyId<1)throw new IOException("历史记录 ID 无效");
            db.beginTransaction();try{
                // Keep only the source ID to prevent legacy backfill from recreating deleted snapshots.
                db.execSQL("INSERT OR IGNORE INTO battery_history_deleted(source_session) SELECT source_session FROM battery_history WHERE id=? AND source_session>0",new Object[]{historyId});
                db.execSQL("DELETE FROM battery_history WHERE id=?",new Object[]{historyId});
                db.setTransactionSuccessful();
            }finally{db.endTransaction();}
            return o;
        }
        throw new IOException("未知电池历史操作");
    }
    void deleteSession(long id){db.execSQL("DELETE FROM sessions WHERE id=?",new Object[]{id});}
}
