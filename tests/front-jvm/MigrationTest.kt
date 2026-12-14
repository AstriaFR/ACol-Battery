package cn.astriafr.acobattery

import android.content.Context
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONObject

fun main(args:Array<String>){
    val context=Context(File(args[0]))
    FrontStoreTest.run(context)
    val name="front-test-bridge.db"
    val trace=JSONObject(File(args[1]).readText())
    val parts=trace.getJSONArray("parts")
    val count=trace.getLong("finished")
    FrontStore(context,"front-test-empty-profile.db").use{db->
        db.importOnce {0L}
        check(runCatching{db.verifyProfileRetirement()}.isFailure)
        db.cleanupLegacy{check(it==0L)}
        db.verifyProfileRetirement()
    }
    fun transfer(db:FrontStore,limit:Int,expected:Long)=db.importOnce {stream->
        for(i in 0 until limit){
            val item=parts.getJSONArray(i)
            stream.part(item.getString(0),item.getBoolean(1))
        }
        expected
    }
    FrontStore(context,name).use{db->
        check(runCatching{transfer(db,parts.length()-1,count)}.isFailure)
        check(!db.migrated()&&db.stars().isEmpty())
        db.cleanupLegacy{error("Uncommitted source must survive")}
        check(runCatching{transfer(db,parts.length(),count+1)}.isFailure)
        check(!db.migrated()&&db.stars().isEmpty())
        transfer(db,parts.length(),count)
        check(db.stars()==setOf(23L,25L))
        check(db.pref("acol.theme.preference")=="{\"dark\":true}")
        check(db.pref("unrelated")==null)
        check(db.pref("acol.boundary")!!.endsWith("😀"))
        val zone=ZoneId.of("Asia/Shanghai")
        val date=LocalDate.of(2025,12,31)
        val usage=db.usage(zone,date,1)
        check(usage.bars[6]==600000L&&usage.apps.single().ms==600000L)
        check(db.usage(zone,date,1,6).apps.single().label=="示例")
        check(db.usage(zone,date.minusDays(1),1).deleted)
        for(source in listOf("charge-integral","record-energy","interval-app","screen-time")){
            check(db.cached(23,"acol.$source.cache","23:10")!=null)
        }
        var attempted=false
        check(runCatching {db.cleanupLegacy{attempted=true;error("Blocked")}}.isFailure)
        check(attempted&&db.pref("native.cleanup.1")==null)
        check(runCatching{db.verifyProfileRetirement()}.isFailure)
        db.star(23,false)
    }
    FrontStore(context,name).use{db->
        db.importOnce {error("Second launch attempted to import again")}
        db.cleanupLegacy{check(count==it)}
        check(db.pref("native.cleanup.1")==count.toString())
        db.verifyProfileRetirement()
        db.save("native.cleanup.1","0")
        check(runCatching{db.verifyProfileRetirement()}.isFailure)
        db.save("native.cleanup.1",count.toString())
        db.cleanupLegacy{error("Already cleaned")}
        check(db.usage(ZoneId.of("Asia/Shanghai"),LocalDate.of(2025,12,31),1).bars[6]==600000L)
        check(db.stars()==setOf(25L)&&db.pref("native.import.1")==count.toString())
    }
    println("FrontStore + JS bridge: $count entries, "+parts.length()+" chunks, rollback, retry and reopen passed")
}
