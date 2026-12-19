package cn.astriafr.acobattery

import android.content.Context
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Run on a worker. Never opens or deletes the real front-end database. */
object FrontStoreTest {
    @JvmStatic fun run(context:Context) {
        val name="front-test-"+UUID.randomUUID()+".db"
        val zone=ZoneId.of("Asia/Shanghai")
        val today=LocalDate.now(zone)
        val d=today.minusDays(2)
        val start=d.wall(zone)
        val end=d.plusDays(1).wall(zone)
        fun row()=JSONObject().put("zone",zone.id).put("dayStart",start).put("through",end)
        fun hours(ms:Long)=JSONArray().apply {
            repeat(24){ h->
                val list=JSONArray()
                if(h==3)list.put(JSONArray().put("test.pkg").put(ms))
                put(JSONObject().put("onMs",if(h==3)ms else 0L).put("coveredMs",3600000L).put("apps",list))
            }
        }
        try {
            FrontStore(context,name).use { db->
                check(runCatching {
                    db.atomic {
                        db.star(123,true);db.importRow("summaries",row().put("onMs",99L).put("coveredMs",10L))
                        db.completeImport(2)
                    }
                }.isFailure)
                check(!db.migrated()&&db.stars().isEmpty())
                check(runCatching {
                    db.atomic {
                        db.importRow("summaries",row().put("onMs",800000L).put("coveredMs",86400000L))
                        db.importRow("hours",row().put("hours",hours(900000)))
                        db.completeImport(2)
                    }
                }.isFailure)
                check(!db.migrated()&&!db.usage(zone,d,1).cached)
                db.atomic {
                    db.importRow("prefs",JSONObject().put("key","battery_curves.favorites.v1").put("value","[4,7,7,0,-1,2.5,null,\"8\"]"))
                    db.importRow("prefs",JSONObject().put("key","acol.theme.preference").put("value","night"))
                    db.importRow("summaries",row().put("onMs",900000L).put("coveredMs",86400000L))
                    db.importRow("hours",row().put("hours",hours(900000)))
                    val a=row().put("pkg","test.pkg").put("ms",900000L).put("label","测试")
                    db.importRow("day_apps",row().put("apps",JSONArray().put(a)))
                    db.importRow("app_totals",a)
                    db.importRow("hour_apps",row().put("hour",3).put("apps",JSONArray().put(a)))
                    db.importRow("days",row().put("hours",hours(4000)))
                    db.importRow("days",row().put("dayStart",d.minusDays(1).wall(zone)).put("through",start).put("hours",hours(60000)))
                    db.importRow("acol.charge-integral.cache",JSONObject().put("recordId",7L).put("key","7:1").put("mah",50))
                    db.completeImport(10)
                }
                db.chartExtrema=false
            }
            FrontStore(context,name).use { db->
                check(!db.chartExtrema)
                db.chartExtrema=true
                check(db.chartExtrema)
                check(db.migrated()&&db.stars()==setOf(4L,7L))
                check(db.pref("acol.theme.preference")=="night")
                check(db.cached(7,"acol.charge-integral.cache","7:1")!=null)
                check(db.usage(zone,d,1).bars.sum()==900000L)
                check(db.usage(zone,d,1,3).apps.single().ms==900000L)
                check(db.usage(zone,d.minusDays(1),7).apps.single().ms==960000L)
                val day=db.periodData(zone,d,1,null)
                check(day.complete==listOf(0)&&day.stacks.single()[3]==900000L)
                val week=db.periodData(zone,d.minusDays(1),7,null)
                check(week.complete==listOf(0,1)&&week.known==setOf(0,1))
                check(week.stacks.single().sum()==960000L)
                val byApp=db.periodData(zone,d,1,"test.pkg")
                check(byApp.usage.bars[3]==900000L&&byApp.stacks.isEmpty())
                check(db.periodData(zone,d,1,"other.pkg").usage.bars.sum()==0L)
                check(db.usage(zone,d,1,includeApps=false).apps.isEmpty())
                val month=db.periodData(zone,d.minusDays(1),31,null)
                check(month.usage.apps.single().ms==480000L&&month.complete==listOf(0,1))
                val yesterday=d.plusDays(1)
                check(db.collect(zone,yesterday) {
                    row().put("dayStart",end).put("dayEnd",today.wall(zone)).put("from",end).put("through",today.wall(zone)).put("hours",hours(500L)).put("startupScreenRecovered",false)
                })
                check(!db.collect(zone,yesterday){error("reread")})
                check(db.usage(zone,yesterday,1).apps.single().ms==500L)
                // An old checkpoint with full coverage can still have frozen screen time.
                val partial=d.minusDays(3)
                val midnight=partial.wall(zone)
                val until=midnight+4*3600000L
                fun segment(from:Long,to:Long,ms:Long,state:String):JSONObject {
                    val entries=hours(ms)
                    repeat(24){ h->
                        val left=midnight+h*3600000L
                        entries.getJSONObject(h).put("coveredMs",(minOf(to,left+3600000L)-maxOf(left,from)).coerceAtLeast(0))
                    }
                    return row().put("dayStart",midnight).put("dayEnd",partial.plusDays(1).wall(zone))
                        .put("hours",entries).put("state",state).put("from",from).put("through",to).put("startupScreenRecovered",false)
                }
                db.importRow("days",segment(midnight,until,100,"old"))
                val repaired=segment(midnight,until,500,"awake").put("startupScreenRecovered",true)
                check(runCatching {
                    db.collect(zone,partial){cmd->
                        if(cmd=="daily_usage $midnight $until 0")repaired else error("interrupted")
                    }
                }.isFailure)
                check(db.usage(zone,partial,1).bars.sum()==100L)
                val finish=partial.plusDays(1).wall(zone)
                check(db.collect(zone,partial){cmd->
                    when(cmd){
                        "daily_usage $midnight $until 0" -> repaired
                        "daily_usage $until $finish awake" -> segment(until,finish,0,"next")
                        else -> error(cmd)
                    }
                })
                check(db.usage(zone,partial,1).bars.sum()==500L&&db.usage(zone,partial,1).apps.single().ms==500L)
                check(!db.collect(zone,partial){error("already repaired")})
                check(!db.collect(zone,d.minusDays(1)){
                    row().put("dayStart",d.minusDays(1).wall(zone)).put("dayEnd",start).put("from",d.minusDays(1).wall(zone))
                        .put("through",start).put("hours",hours(40000)).put("startupScreenRecovered",true)
                })
                check(db.usage(zone,d.minusDays(1),1).bars.sum()==60000L)
                check(!db.collect(zone,d.minusDays(1)){error("repeated incomplete replay")})
                check(!db.collect(zone,d){
                    row().put("dayEnd",end).put("from",start).put("hours",hours(1200000)).put("startupScreenRecovered",false)
                })
                check(db.usage(zone,d,1).bars.sum()==900000L)
                db.delete(zone,d,yesterday)
                check(db.usage(zone,d,1).deleted&&db.usage(zone,d,1).apps.isEmpty())
                check(!db.collect(zone,d){error("deleted day resurrected")})
                check(runCatching {db.delete(zone,today,today.plusDays(1))}.isFailure)
                db.forget(7)
                check(db.cached(7,"acol.charge-integral.cache","7:1")==null&&db.stars()==setOf(4L))
            }
        } finally {context.deleteDatabase(name)}
    }
}
