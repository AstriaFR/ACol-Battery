package cn.astriafr.acobattery

import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject

/** Test the production pager against delayed I/O and a manually advanced animation. */
internal class Bars {
    val ui get()=this
    var preview:(Int)->BarPage?={null}
    var swipe:(Int)->Unit={}
    var idle:()->Unit={}
    var turning=false
    val interacting get()=turning
    val pending=ArrayDeque<()->Unit>()
    var visible:BarPage?=null
    lateinit var finish:()->Unit
    fun <T> database(work:()->T,done:(T)->Unit){pending.addLast{done(work())}}
    fun fail(t:Throwable){throw t}
    fun invalidate(){}
    fun bounce(){}
    fun show(page:BarPage){visible=page}
    fun turn(direction:Int,next:BarPage,commit:()->Unit){
        check(!turning&&direction in listOf(-1,1))
        turning=true
        finish={turning=false;show(next);commit();idle()}
    }
}

private fun homeReturn(){
    val cache=HomeCache()
    val status=JSONObject().put("session",7).put("normalSession",7).put("reading",JSONObject().put("pct",76))
    val packet=JSONObject().put("status",status).put("activeRecord",JSONObject().put("id",7)).put("screenOnAvgPower",1.2)
    cache.remember(packet)
    cache.favorite(7,true)
    cache.remember(JSONObject().put("status",status))
    cache.observeStatus(JSONObject().put("session",7))
    check(cache.packet===packet&&cache.favorite(7))
    cache.observeStatus(JSONObject().put("session",8))
    check(cache.packet==null&&!cache.favorite(7))
    cache.remember(packet)
    cache.observeStatus(JSONObject().put("normalSession",9).put("session",7))
    check(cache.packet==null)

    val zone=ZoneId.of("Asia/Shanghai")
    val date=LocalDate.of(2026,12,17)
    fun hours(ms:Long)=FrontStore.PeriodData(Usage(LongArray(24){ms},emptyList(),false,1,true),emptyList(),emptySet(),emptyList())
    cache.rememberDay(zone,date,hours(500))
    check(cache.day(zone,date.plusDays(1))==null&&cache.day(ZoneId.of("UTC"),date)==null)
    val graph=Bars()
    val pager=BarPager<LocalDate,FrontStore.PeriodData>(graph,adjacent={_,_->null},
        fetch={_->{hours(900)}},prepare={_,data->BarPage(data.usage.bars){}},selected={})
    pager.reset(date,cache.day(zone,date))
    check(graph.visible!!.values.first()==500L)
    graph.pending.removeFirst().invoke()
    check(graph.visible!!.values.first()==900L)
    cache.rememberDay(zone,date.minusDays(1),hours(600))
    cache.forgetDays(zone,date.minusDays(7),date)
    check(cache.day(zone,date.minusDays(1))==null&&cache.day(zone,date)!=null)
    println("Home: warm first frame, live refresh, session, timezone and deleted day checks passed")
}

fun main(args:Array<String>){
    homeReturn()
    val frames=(0..60).map{captionOpacity(it/60f)}
    check(frames.first()==1f&&frames[30]==0f&&frames.last()==1f)
    check(frames.count{it>0f&&it<1f}>50)
    for(i in 0..60)check(captionOpacity(-i/60f)==frames[i])
    for(dir in listOf(-1,1))for(step in 50..100){
        val old=dir*step/100f
        val new=afterCommit(old)
        check(kotlin.math.abs((dir-old)-(-new))<.00001f)
        check(kotlin.math.abs(captionOpacity(old)-captionOpacity(new))<.00001f)
    }
    val today=LocalDate.of(2028,3,1)
    val feb=today.adjacentPeriod(2,-1,today)!!
    check(feb.periodLength(2)==29&&feb.adjacentPeriod(2,1,today)==today)
    check(today.adjacentPeriod(0,1,today)==null)
    check(today.periodStart(1).plusDays(7).dayOfWeek.value==1)
    check(LocalDate.of(2028,3,1).periodStart(1)==LocalDate.of(2028,2,28))
    check(LocalDate.of(2028,3,5).periodStart(1)==LocalDate.of(2028,2,28))
    val graph=Bars()
    val reads=mutableListOf<Int>()
    val visits=mutableListOf<Int>()
    val pager=BarPager<Int,Int>(graph,adjacent={k,dir->(k+dir).takeIf{it in 0..4}},
        fetch={key->{reads.add(key);key}},
        prepare={_,value->BarPage(LongArray(24){value.toLong()}){}},selected={visits.add(it)})
    pager.reset(2)
    fun resolve(){graph.pending.removeFirst().invoke()}
    resolve();resolve();resolve()
    check(reads==listOf(2,1,3))
    val cached=graph.visible
    pager.invalidate(2)
    check(graph.visible===cached&&graph.preview(1)!=null)
    resolve()
    val first=graph.visible
    val right=graph.preview(1)
    graph.swipe(1)
    check(graph.turning&&graph.visible===first&&graph.pending.isEmpty())
    graph.finish()
    check(graph.visible===right&&graph.preview(-1)===first)
    graph.swipe(1) // still loading the new neighbor
    check(!graph.turning&&graph.visible===right)
    resolve();check(graph.turning);graph.finish()
    check(visits==listOf(3,4)&&graph.preview(1)==null)
    graph.swipe(-1);graph.finish()
    check(graph.visible===right)
    pager.reset(0)
    while(graph.pending.isNotEmpty())resolve()
    check(graph.visible!!.values[0]==0L&&graph.preview(-1)==null)
    // A live peak changes before the previous day's prefetched page is delivered.
    val hours=Bars()
    var peak=0.15
    val yesterday=today.minusDays(1)
    var axis=RecordEnergyScale(yesterday,today)
    val hourly=BarPager<LocalDate,Double>(hours,
        adjacent={day,dir->day.plusDays(dir.toLong()).takeIf{it in yesterday..today}},
        fetch={day->
            val snapshot=axis
            val current=peak
            val fetch={snapshot.axis(day,if(day==yesterday).3 else current){if(it==yesterday).3 else current}}
            fetch
        },
        prepare={_,max->BarPage(LongArray(24),ticks=listOf(max.toString())){}},selected={})
    hourly.reset(today)
    hours.pending.removeFirst().invoke()
    peak=3.0
    axis=RecordEnergyScale(yesterday,today)
    hourly.reset(today)
    while(hours.pending.isNotEmpty())hours.pending.removeFirst().invoke()
    check(hours.visible!!.labels.first()=="3.0")
    hourly.move(-1);hours.finish()
    check(hours.visible!!.labels.first()=="3.0")
    println("Pager: neighbor reuse, deferred turn, stale callbacks, month boundary and opacity passed")
    val samples=JSONArray(File(args[0],"cooling.json").readText())
    var rows=0
    for(sample in samples.objects()){
        val groups=coolingSections(sample.getJSONObject("details"))
        val reference=sample.getJSONArray("groups")
        check(groups.size==reference.length())
        groups.forEachIndexed{i,section->
            val expected=reference.getJSONArray(i).rows().map{row->List(row.length()){row.getString(it)}}
            check(section.rows()==expected){section.title}
            rows+=expected.size
        }
    }
    println("Cooling: "+samples.length()+" cases, $rows rows matched original renderer")
}
