package cn.astriafr.acobattery

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId

internal fun LocalDate.wall(zone: ZoneId) = atStartOfDay(zone).toInstant().toEpochMilli()
internal fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }
internal fun JSONArray.rows() = (0 until length()).map { getJSONArray(it) }
internal data class AppTime(val pkg:String, val label:String, val ms:Long)
internal data class Usage(val bars:LongArray, val apps:List<AppTime>, val deleted:Boolean, val days:Int, val cached:Boolean)

// UI operations run on one I/O executor. The private provider uses its own short-lived WAL connection.
internal class FrontStore(ctx:Context, name:String="acol-front.db"):
    SQLiteOpenHelper(ctx.applicationContext, name, null, 2) {
    init { setWriteAheadLoggingEnabled(true) }
    override fun onCreate(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE prefs(k TEXT PRIMARY KEY,v TEXT NOT NULL) WITHOUT ROWID")
        db.execSQL("CREATE TABLE stars(id INTEGER PRIMARY KEY CHECK(id>0))")
        db.execSQL("CREATE TABLE days(z TEXT,d INTEGER,until_ms INTEGER,screen INTEGER,covered INTEGER,deleted INTEGER,seed TEXT,PRIMARY KEY(z,d)) WITHOUT ROWID")
        db.execSQL("CREATE TABLE hours(z TEXT,d INTEGER,h INTEGER CHECK(h BETWEEN 0 AND 23),screen INTEGER,covered INTEGER,PRIMARY KEY(z,d,h)) WITHOUT ROWID")
        // h=-1 is the pre-aggregated day, used by week/month and app rankings.
        db.execSQL("CREATE TABLE apps(z TEXT,d INTEGER,h INTEGER CHECK(h BETWEEN -1 AND 23),pkg TEXT,label TEXT,ms INTEGER CHECK(ms>=0),PRIMARY KEY(z,d,h,pkg)) WITHOUT ROWID")
        db.execSQL("CREATE INDEX app_period ON apps(z,h,d)")
        db.execSQL("CREATE TABLE derived(id INTEGER,source TEXT,k TEXT,data TEXT,PRIMARY KEY(id,source,k)) WITHOUT ROWID")
        createAppCache(db)
    }
    private fun createAppCache(db:SQLiteDatabase){
        db.execSQL("CREATE TABLE IF NOT EXISTS app_cache(pkg TEXT PRIMARY KEY,label TEXT NOT NULL DEFAULT '',png BLOB) WITHOUT ROWID")
    }
    private fun seedAppNames(db:SQLiteDatabase){
        db.execSQL("""INSERT OR IGNORE INTO app_cache(pkg,label)
            SELECT pkg,trim(label) FROM apps WHERE substr(pkg,1,2)<>'__' AND trim(label) NOT IN ('','null',pkg)
            ORDER BY d DESC,h DESC""")
    }
    override fun onUpgrade(db:SQLiteDatabase,old:Int,new:Int) {
        check(old==1&&new==2)
        createAppCache(db)
        seedAppNames(db)
    }
    private val db get()=writableDatabase
    fun atomic(block:()->Unit) {
        val connection=db
        connection.beginTransaction()
        try { block(); connection.setTransactionSuccessful() } finally { connection.endTransaction() }
    }
    private fun exec(sql:String,vararg args:Any)=db.execSQL(sql,args)
    private fun query(sql:String,vararg args:Any)=db.rawQuery(sql,args.map { it.toString() }.toTypedArray())
    fun pref(key:String)=query("SELECT v FROM prefs WHERE k=?",key).use { if(it.moveToFirst()) it.getString(0) else null }
    fun save(key:String,value:String)=exec("INSERT OR REPLACE INTO prefs VALUES(?,?)",key,value)
    fun saveApp(pkg:String,label:String?,png:ByteArray?=null){
        if(pkg.isBlank()||pkg.startsWith("__"))return
        val name=label?.trim()?.takeUnless{it.isEmpty()||it==pkg||it=="null"}
        if(png!=null&&png.isNotEmpty()){
            exec("""INSERT INTO app_cache(pkg,label,png) VALUES(?,?,?) ON CONFLICT(pkg) DO UPDATE SET
                label=COALESCE(NULLIF(excluded.label,''),label),png=excluded.png
                WHERE png IS NOT excluded.png OR (excluded.label<>'' AND label<>excluded.label)""",pkg,name.orEmpty(),png)
        }else if(name!=null){
            exec("INSERT INTO app_cache(pkg,label) VALUES(?,?) ON CONFLICT(pkg) DO UPDATE SET label=excluded.label WHERE label<>excluded.label",pkg,name)
        }
    }
    fun savedNames(packages:List<String>):Map<String,String>{
        if(packages.isEmpty())return emptyMap()
        val params=packages.joinToString(","){"?"}
        return query("SELECT pkg,label FROM app_cache WHERE pkg IN ($params) AND label<>''",*packages.toTypedArray())
            .use{c->buildMap{while(c.moveToNext())put(c.getString(0),c.getString(1))}}
    }
    fun savedIcon(pkg:String):ByteArray?=query("SELECT png FROM app_cache WHERE pkg=? AND png IS NOT NULL",pkg)
        .use{if(it.moveToFirst())it.getBlob(0) else null}
    fun missingIcons()=query("SELECT pkg FROM app_cache WHERE png IS NULL")
        .use{c->buildList{while(c.moveToNext())add(c.getString(0))}}
    var chartExtrema:Boolean
        get()=pref("battery_curves.extrema")!="0"
        set(value)=save("battery_curves.extrema",if(value)"1" else "0")
    var homeDischargeOnly:Boolean
        get()=pref("home.usage.discharge_only")=="1"
        set(value)=save("home.usage.discharge_only",if(value)"1" else "0")
    // The empty suffix is the existing legacy namespace. A rebuilt backend can
    // reuse numeric IDs, so select a new namespace without erasing the old one.
    private val binding="native.record.generation"
    private fun suffix(id:String):String {
        if(id.isEmpty())return ""
        require(id.matches(Regex("[a-f0-9]{32}")))
        return "_"+id
    }
    private var bound:String?=null
    private val scope:String get()=bound?:suffix(pref(binding).orEmpty()).also{bound=it}
    fun bindRecords(generation:String) {
        val next=suffix(generation)
        if(scope==next)return
        atomic {
            exec("CREATE TABLE IF NOT EXISTS stars$next(id INTEGER PRIMARY KEY CHECK(id>0))")
            exec("CREATE TABLE IF NOT EXISTS derived$next(id INTEGER,source TEXT,k TEXT,data TEXT,PRIMARY KEY(id,source,k)) WITHOUT ROWID")
            save(binding,generation)
        }
        bound=next
    }
    fun stars()=query("SELECT id FROM stars$scope ORDER BY id").use { c->buildSet { while(c.moveToNext())add(c.getLong(0)) } }
    fun star(id:Long,on:Boolean)=exec(if(on)"INSERT OR IGNORE INTO stars$scope VALUES(?)" else "DELETE FROM stars$scope WHERE id=?",id)
    fun forget(id:Long)=atomic { star(id,false);exec("DELETE FROM derived$scope WHERE id=?",id) }
    fun cache(id:Long,source:String,key:String,value:String)=exec("INSERT OR REPLACE INTO derived$scope VALUES(?,?,?,?)",id,source,key,value)
    fun cached(id:Long,source:String,key:String)=query("SELECT data FROM derived$scope WHERE id=? AND source=? AND k=?",id,source,key)
        .use { if(it.moveToFirst()) it.getString(0) else null }
    fun note(id:Long)=cached(id,"record.note","text").orEmpty()
    fun notePreviews(ids:Set<Long>):Map<Long,String>{
        if(ids.isEmpty())return emptyMap()
        val params=ids.joinToString(","){"?"}
        return query("SELECT id,data FROM derived$scope WHERE source='record.note' AND k='text' AND id IN ($params)",*ids.toTypedArray()).use{c->
            buildMap{while(c.moveToNext())put(c.getLong(0),c.getString(1))}
        }
    }
    fun saveNote(id:Long,value:String){
        check(query("SELECT 1 FROM stars$scope WHERE id=?",id).use{it.moveToFirst()}){"记录未收藏"}
        if(value.isBlank())exec("DELETE FROM derived$scope WHERE id=? AND source='record.note' AND k='text'",id)
        else cache(id,"record.note","text",value)
    }
    fun derivedIds(after:Long)=query("SELECT DISTINCT id FROM derived$scope WHERE id>? ORDER BY id LIMIT 12",after).use { c->
        buildList { while(c.moveToNext())add(c.getLong(0)) }
    }
    fun removeDerived(ids:List<Long>) {
        if(ids.isNotEmpty())atomic { ids.forEach { exec("DELETE FROM derived$scope WHERE id=?",it) } }
    }

    private fun app(z:String,d:Long,h:Int,p:String,label:String,ms:Long,delta:Boolean=false) {
        require(ms>=0L && p.isNotEmpty())
        if(ms==0L)return
        if(delta) exec("INSERT INTO apps VALUES(?,?,?,?,?,?) ON CONFLICT(z,d,h,pkg) DO UPDATE SET ms=ms+excluded.ms,label=excluded.label",z,d,h,p,label,ms)
        else exec("INSERT OR IGNORE INTO apps VALUES(?,?,?,?,?,?)",z,d,h,p,label,ms)
    }

    // Source order matters: summaries (including tombstones), current detail, then v1 days.
    fun importRow(source:String,v:JSONObject) {
        if(source=="prefs"){
            val k=v.getString("key"); val text=v.getString("value")
            if(k=="battery_curves.favorites.v1"){
                // Preserve the source in case the old preference is damaged.
                val ids=runCatching{JSONArray(text)}.getOrNull()?:return save(k,text)
                for(i in 0 until ids.length()){
                    val number=(ids.opt(i) as? Number)?.toDouble()?:continue
                    if(number in 1.0..9007199254740991.0 && number%1.0==0.0)star(number.toLong(),true)
                }
            } else save(k,text)
            return
        }
        if(source.endsWith(".cache")){
            cache(v.getLong("recordId"),source,v.getString("key"),v.toString())
            return
        }
        val z=v.getString("zone")
        val d=v.getLong("dayStart")
        if(source=="summaries"){
            val deleted=v.optBoolean("deleted")
            exec("INSERT INTO days VALUES(?,?,?,?,?,?,?)",z,d,v.getLong("through"),if(deleted)0L else v.getLong("onMs"),v.getLong("coveredMs"),if(deleted)1 else 0,"0")
            return
        }
        val deleted=query("SELECT deleted FROM days WHERE z=? AND d=?",z,d).use { if(it.moveToFirst()) it.getInt(0) else null }
        if(deleted==1 || (source=="days" && deleted!=null))return
        if(source=="days"){
            addUsage(z,d,v)
            return
        }
        check(deleted!=null) { "缺少使用时间摘要 $z $d" }
        fun addRow(h:Int,row:JSONObject) {
            val pkg=row.getString("pkg")
            app(z,d,h,pkg,row.optString("label",pkg),row.getLong("ms"))
        }
        when(source){
            "hours" -> {
                val hours=v.getJSONArray("hours").objects()
                require(hours.size==24)
                hours.forEachIndexed { h,row -> exec("INSERT INTO hours VALUES(?,?,?,?,?)",z,d,h,row.getLong("onMs"),row.getLong("coveredMs")) }
            }
            "day_apps","hour_apps" -> v.getJSONArray("apps").objects().forEach { addRow(if(source=="day_apps")-1 else v.getInt("hour"),it) }
            "app_totals" -> addRow(-1,v)
            "app_hours" -> {
                val p=v.getString("pkg");val values=v.getJSONArray("ms")
                require(values.length()==24)
                for(h in 0..23)app(z,d,h,p,v.optString("label",p),values.getLong(h))
            }
            "progress" -> exec("UPDATE days SET seed=? WHERE z=? AND d=? AND until_ms=?",v.optString("state","0"),z,d,v.getLong("through"))
            else -> error(source)
        }
    }

    fun completeImport(count:Long) {
        check(db.inTransaction() && !migrated() && count>=0)
        seedAppNames(db)
        verifyImport()
        save("native.import.1",count.toString())
    }
    private fun verifyImport(){
        query("PRAGMA quick_check").use { check(it.moveToFirst() && it.getString(0)=="ok") }
        query("SELECT 1 FROM days WHERE screen<0 OR covered<screen OR until_ms<d LIMIT 1").use { check(!it.moveToFirst()) }
        query("""SELECT 1 FROM hours JOIN days USING(z,d)
            GROUP BY z,d HAVING MIN(hours.screen)<0 OR MIN(hours.covered-hours.screen)<0
            OR SUM(hours.screen)<>days.screen OR SUM(hours.covered)<>days.covered LIMIT 1""").use {
            check(!it.moveToFirst()){"旧版使用时间汇总与小时数据不一致"}
        }
    }
    fun cleanupLegacy(remove:(Long)->Unit){
        val count=pref("native.import.1")?.toLongOrNull()?:return
        if(count<0||pref("native.cleanup.1")!=null)return
        check(!db.inTransaction())
        verifyImport()
        remove(count)
        save("native.cleanup.1",count.toString())
    }
    fun verifyProfileRetirement(){
        val count=checkNotNull(pref("native.import.1")?.toLongOrNull())
        check(count>=0 && pref("native.cleanup.1")==count.toString() && !db.inTransaction())
        verifyImport()
    }
    fun migrated()=pref("native.import.1")!=null

    fun delete(zone:ZoneId,first:LocalDate,end:LocalDate)=atomic {
        require(end<=LocalDate.now(zone) && first<end)
        val z=zone.id
        for(t in listOf("hours","apps"))exec("DELETE FROM $t WHERE z=? AND d>=? AND d<?",z,first.wall(zone),end.wall(zone))
        var date=first
        while(date<end){
            exec("INSERT OR REPLACE INTO days VALUES(?,?,?,0,0,1,'0')",z,date.wall(zone),date.plusDays(1).wall(zone))
            date=date.plusDays(1)
        }
    }
    private fun cursor(z:String,d:Long)=query("SELECT until_ms,seed,deleted FROM days WHERE z=? AND d=?",z,d).use {
        if(!it.moveToFirst()) d to "0" else if(it.getInt(2)==1)null else it.getLong(0) to it.getString(1)
    }
    // Local marker only. A checkpoint from the old startup rule may say "off"
    // indefinitely, even when the day is already marked completely covered.
    private val usageVersion="2:"
    private val seedFormat=Regex("[A-Za-z0-9_-]{1,4096}")
    private fun retainsHours(z:String,d:Long,data:JSONObject):Boolean {
        val hours=data.getJSONArray("hours")
        require(hours.length()==24)
        query("SELECT h,screen,covered FROM hours WHERE z=? AND d=?",z,d).use { rows->
            while(rows.moveToNext()){
                val hour=hours.getJSONObject(rows.getInt(0))
                if(hour.getLong("onMs")<rows.getLong(1)||hour.getLong("coveredMs")<rows.getLong(2))return false
            }
        }
        return true
    }
    fun collect(zone:ZoneId,date:LocalDate,read:(String)->JSONObject):Boolean {
        val d=date.wall(zone);val end=date.plusDays(1).wall(zone);val z=zone.id
        val checkpoint=cursor(z,d)?:return false
        val (from,state)=checkpoint
        val to=minOf(end,System.currentTimeMillis()-5000)
        if(from>to)return false
        fun fetch(start:Long,until:Long,seed:String):JSONObject {
            val data=read("daily_usage $start $until "+(seed.takeIf { it.matches(seedFormat) }?:"0"))
            require(data.getLong("dayStart")==d && data.getLong("dayEnd")==end && data.getLong("from")==start && data.getLong("through")==until)
            return data
        }
        // Compare exactly the old interval. Missing system history must not
        // erase existing hours, and a retry must not credit the interval twice.
        val replay=if(from>d&&!state.startsWith(usageVersion))fetch(d,from,"0") else null
        val checked=replay?.takeIf { it.has("startupScreenRecovered") }
        val affected=checked?.optBoolean("startupScreenRecovered")==true
        val complete=checked?.takeIf { retainsHours(z,d,it) }
        val replacement=complete?.takeIf { affected }
        val token=when {
            // A checkpoint between SCREEN_INTERACTIVE and DEVICE_STARTUP needs
            // the new event timestamp even if the first interval was correct.
            checked!=null&&(affected||complete!=null) -> checked.optString("state","0")
            from>d -> state.removePrefix(usageVersion)
            else -> cursor(z,date.minusDays(1).wall(zone))?.takeIf { it.first==from&&it.second.startsWith(usageVersion) }
                ?.second?.removePrefix(usageVersion)?:"0"
        }
        val delta=if(from<to)fetch(from,to,token) else null
        if(delta==null&&replay==null)return false
        atomic {
            check(cursor(z,d)==checkpoint)
            if(replacement!=null){
                for(t in listOf("hours","apps","days"))exec("DELETE FROM $t WHERE z=? AND d=?",z,d)
                addUsage(z,d,replacement,usageVersion)
            }else if(delta==null&&checked!=null){
                exec("UPDATE days SET seed=? WHERE z=? AND d=?",usageVersion+token,z,d)
            }
            if(delta!=null)addUsage(z,d,delta,if(delta.has("startupScreenRecovered"))usageVersion else "")
        }
        return replacement!=null||delta!=null
    }
    private fun addUsage(z:String,d:Long,data:JSONObject,version:String="") {
        val hours=data.getJSONArray("hours").objects()
        require(hours.size==24)
        val labels=data.optJSONObject("labels")
        labels?.keys()?.forEach{key->val pkg=key.toString();saveApp(pkg,labels.optString(pkg))}
        var on=0L;var covered=0L
        hours.forEachIndexed { h,row ->
            val screen=row.getLong("onMs");val span=row.getLong("coveredMs")
            require(screen in 0..span)
            on+=screen;covered+=span
            if(span>0)exec("INSERT INTO hours VALUES(?,?,?,?,?) ON CONFLICT(z,d,h) DO UPDATE SET screen=screen+excluded.screen,covered=covered+excluded.covered",z,d,h,screen,span)
            row.optJSONArray("apps")?.rows()?.forEach {
                val p=it.getString(0);val ms=it.getLong(1);val label=labels?.optString(p,p)?:p
                app(z,d,h,p,label,ms,true);app(z,d,-1,p,label,ms,true)
            }
        }
        exec("INSERT INTO days VALUES(?,?,?,?,?,0,?) ON CONFLICT(z,d) DO UPDATE SET until_ms=excluded.until_ms,screen=screen+excluded.screen,covered=covered+excluded.covered,seed=excluded.seed",z,d,data.getLong("through"),on,covered,version+data.optString("state","0"))
    }
    data class PeriodData(val usage:Usage,val complete:List<Int>,val known:Set<Int>,val stacks:List<LongArray>)
    fun periodData(zone:ZoneId,first:LocalDate,n:Int,pkg:String?):PeriodData{
        val usage=usage(zone,first,n)
        val bars=usage.bars
        val days=(0..n).map{first.plusDays(it.toLong()).wall(zone)}
        val index=days.withIndex().associate{it.value to it.index}
        val complete=mutableListOf<Int>()
        val known=mutableSetOf<Int>()
        val today=LocalDate.now(zone).wall(zone)
        val z=zone.id
        query("SELECT d,covered,until_ms FROM days WHERE z=? AND d>=? AND d<? AND deleted=0 AND covered>0",z,days.first(),days.last()).use{c->
            while(c.moveToNext()){
                val pos=index[c.getLong(0)]?:continue
                known.add(pos)
                val end=days[pos+1]
                if(end<=today&&c.getLong(2)>=end&&c.getLong(1)>=end-days[pos])complete+=pos
            }
        }
        val ranks=if(pkg!=null)listOf(pkg) else usage.apps.filterNot{it.pkg.startsWith("__")}.take(3).map{it.pkg}
        val stacks=mutableListOf<LongArray>()
        if(n<=7)for(p in ranks){
            val vector=LongArray(bars.size)
            val sql=if(n==1)"SELECT h,ms FROM apps WHERE z=? AND d>=? AND d<? AND pkg=? AND h>=0" else
                "SELECT d,ms FROM apps WHERE z=? AND d>=? AND d<? AND pkg=? AND h=-1"
            query(sql,z,days.first(),days.last(),p).use{c->
                while(c.moveToNext()){
                    val i=if(n==1)c.getInt(0) else index[c.getLong(0)]?:continue
                    vector[i]=c.getLong(1)
                }
            }
            if(pkg!=null)vector.copyInto(bars) else stacks+=vector
        }
        return PeriodData(usage,complete,known,stacks)
    }
    fun usage(zone:ZoneId,first:LocalDate,n:Int,hour:Int=-1,includeApps:Boolean=true):Usage {
        val z=zone.id;val start=first.wall(zone);val end=first.plusDays(n.toLong()).wall(zone)
        val bars=LongArray(if(n==1)24 else n)
        var deleted=false;var valid=0;var cached=false
        val indexes=(0 until n).associateBy { first.plusDays(it.toLong()).wall(zone) }
        val today=LocalDate.now(zone).wall(zone)
        query("SELECT d,screen,deleted,until_ms,covered FROM days WHERE z=? AND d>=? AND d<?",z,start,end).use {
            while(it.moveToNext()){
                if(it.getInt(2)==1){if(n==1)deleted=true;continue}
                if(it.getLong(0)>today||it.getLong(4)<=0)continue
                if(it.getLong(3)>it.getLong(0))cached=true
                if(n>1)indexes[it.getLong(0)]?.let { i->bars[i]=it.getLong(1) }
                valid++
            }
        }
        if(n==1)query("SELECT h,screen FROM hours WHERE z=? AND d=?",z,start).use { while(it.moveToNext())bars[it.getInt(0)]=it.getLong(1) }
        if(!includeApps)return Usage(bars,emptyList(),deleted,valid,cached)
        val avg=n>7
        val last=if(avg)minOf(end,today+1) else end
        val apps=ArrayList<AppTime>()
        val source=if(avg)"apps JOIN days USING(z,d)" else "apps"
        val known=if(avg)"AND deleted=0 AND covered>0" else ""
        query("SELECT pkg,MAX(label),SUM(ms) FROM $source WHERE z=? AND h=? AND d>=? AND d<? $known GROUP BY pkg ORDER BY SUM(ms) DESC,pkg",z,hour,start,last).use {
            while(it.moveToNext()){
                val ms=if(avg)(it.getLong(2)+valid/2)/maxOf(1,valid) else it.getLong(2)
                if(!avg||ms>=120000)apps.add(AppTime(it.getString(0),it.getString(1),ms))
            }
        }
        return Usage(bars,apps,deleted,valid,cached)
    }
}
