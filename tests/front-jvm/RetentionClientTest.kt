package cn.astriafr.acobattery

import android.content.Context
import java.io.File
import org.json.JSONObject

fun main(args:Array<String>){
    val context=Context(File(args[0]))
    for(n in listOf("0","29","1001","30.1","-30",""))check(runCatching{RecordRetentionClient.parse(n)}.isFailure)
    for(n in listOf(30,1000))check(RecordRetentionClient.parse(n.toString())==n)
    FrontStore(context,"front-test-retention.db").use{db->
        val commands=mutableListOf<String>()
        var handle:(String)->JSONObject={error("Unexpected command: $it")}
        var identity=""
        var reads=0
        val client=RecordRetentionClient(db){command->
            if(command=="record_retention"){reads++;JSONObject().put("generation",identity)}
            else {commands.add(command);handle(command)}
        }
        check(runCatching{client.sync()}.isFailure&&commands.isEmpty()&&reads==0)
        db.importOnce{0L}
        handle={JSONObject().put("ready",true)}
        client.sync()
        check(commands.single()=="sync_record_favorites -"&&reads==1)
        handle={
            check(it=="sync_record_favorites 23 23"&&23L !in db.stars())
            JSONObject().put("ready",true)
        }
        client.toggle(23)
        check(db.stars()==setOf(23L))
        check(runCatching{db.saveNote(24,"not starred")}.isFailure)
        db.saveNote(23,"充电记录\n100% ⚡")
        check(db.note(23)=="充电记录\n100% ⚡")
        check(db.notePreviews(setOf(23L,24L))==mapOf(23L to db.note(23)))
        db.bindRecords("a".repeat(32))
        check(db.note(23).isEmpty())
        db.bindRecords("")
        check(db.note(23)=="充电记录\n100% ⚡")
        handle={error("Record already deleted")}
        check(runCatching{client.toggle(24)}.isFailure&&db.stars()==setOf(23L))

        commands.clear()
        identity="0123456789abcdef0123456789abcdef"
        check(runCatching{client.change(30,4)}.isFailure&&commands.isEmpty())
        check(runCatching{client.toggle(23)}.isFailure&&db.stars()==setOf(23L)&&commands.isEmpty())
        identity=""
        handle={JSONObject().put("remove",4)}
        check(client.change(30).pending==4)
        check(commands.single()=="preview_record_retention 30 23")
        handle={JSONObject().put("remove",5).put("needsConfirmation",true)}
        check(client.change(30,4).pending==5)
        check(commands.last()=="set_record_retention 30 4 23")
        handle={JSONObject().put("needsConfirmation",false).put("limit",30).put("removed",5)}
        check(client.change(30,5).removed==5)
        check(commands.last()=="set_record_retention 30 5 23")
        commands.clear()
        handle={JSONObject().put("needsConfirmation",false).put("limit",0).put("removed",0)}
        check(client.change(0)==RetentionResult())
        check(commands.single()=="set_record_retention 0 0 23")
        handle={
            check(it=="sync_record_favorites -"&&db.stars().isEmpty())
            JSONObject().put("ready",true)
        }
        client.toggle(23)

        check(db.note(23).isNotEmpty())
        db.star(23,true)
        db.saveNote(23," ")
        check(db.note(23).isEmpty())
        db.saveNote(23,"new")
        db.forget(23)
        check(db.note(23).isEmpty())
        val source=(1000000000000L..1000000001499L).toList()
        db.atomic{source.forEach{db.star(it,true)}}
        val received=mutableListOf<Long>()
        var token=""
        handle={command->
            val parts=command.split(' ')
            if(parts[0]=="stage_record_favorites"){
                if(token=="")token=parts[1]
                check(parts[1]==token&&parts[2].toInt()==received.size&&parts[3].length<=5800)
                received+=parts[3].split(',').map{it.toLong()}
                JSONObject().put("staged",received.size)
            }else{
                check(command=="sync_record_favorites @$token:"+source.size)
                JSONObject().put("ready",true)
            }
        }
        client.sync()
        check(received==source)
        commands.clear()
        handle={JSONObject().put("staged",0)}
        check(runCatching{client.change(30)}.isFailure&&commands.single().startsWith("stage_record_favorites "))
    }
    val generation="0123456789abcdef0123456789abcdef"
    FrontStore(context,"front-test-rebuild.db").use{db->
        db.importOnce{0L}
        db.star(1,true)
        db.cache(1,"sample","key","legacy")
        db.save("theme","dark")
        fun connect(id:String,expected:String)=RecordRetentionClient(db){command->
            if(command=="record_retention")JSONObject().put("generation",id)
            else {check(command=="sync_record_favorites $expected");JSONObject().put("ready",true)}
        }.also{it.sync()}
        connect("","1")
        check(db.cached(1,"sample","key")=="legacy")
        val client=connect(generation,"-")
        check(db.stars().isEmpty() && db.cached(1,"sample","key")==null && db.pref("theme")=="dark")
        check(client.sweepBatch(0L)==0L)
        db.star(2,true)
        for(id in 1L..25L)db.cache(id,"sample","key","new")
        connect(generation,"2")
        connect("","1")
        check(db.cached(1,"sample","key")=="legacy")
        check(runCatching{db.bindRecords("not-a-generation")}.isFailure)
        check(db.stars()==setOf(1L))
        connect(generation,"2")
    }
    FrontStore(context,"front-test-rebuild.db").use{db->
        check(db.stars()==setOf(2L))
        var answer="different"
        val client=RecordRetentionClient(db){cmd->
            when(cmd){
                "record_retention"->JSONObject().put("generation",generation)
                "sync_record_favorites 2"->JSONObject().put("ready",true)
                else->{
                    val ids=cmd.removePrefix("cache_records ").split(" ").map{it.toLong()}
                    check(ids.size in 1..12)
                    JSONObject().put("ok",true).put("generation",answer).put("ids",org.json.JSONArray(ids.filter{it%2==0L}))
                }
            }
        }
        client.sync()
        check(runCatching{client.sweepBatch(0L)}.isFailure)
        check(db.cached(1,"sample","key")=="new")
        answer=generation
        var next=0L
        do{next=client.sweepBatch(next)}while(next!=0L)
        for(id in 1L..25L)check((db.cached(id,"sample","key")=="new")== (id%2==0L))
        check(db.stars()==setOf(2L))
    }
    println("Record retention client, rebuild isolation and stale cache sweep OK")
}
