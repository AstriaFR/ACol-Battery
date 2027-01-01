package cn.astriafr.acobattery

import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import org.json.JSONObject

/** Test the production pager against delayed I/O and a manually advanced animation. */
internal class Bars {
    val ui get()=this
    var preview:(Int)->BarPage?={null}
    var swipe:(Int)->Unit={}
    var idle:()->Unit={}
    var turning=false
    var dragging=false
    val interacting get()=turning||dragging
    var dismissed=0
    fun dismissUsage(){dismissed++}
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

private fun homeWarnings(){
    val reading=JSONObject().put("pct",68).put("rm",3100).put("error","温度读取失败，保留缺口")
    val status=JSONObject().put("reading",reading).put("capabilities",0).put("screenStateAvailable",false)
        .put("usageError","unavailable").put("error","定时唤醒失败")
    check(status.homeWarning().isEmpty())
    reading.remove("rm")
    check(status.homeWarning()=="电池数据读取失败")
    reading.put("rm",3100)
    check(status.put("powerStateAvailable",false).homeWarning().contains("采样暂停"))
    check(status.put("recorderReady",false).homeWarning().isEmpty())
    status.put("recorderReady",true).put("recordingEnabled",false)
    check(status.homeWarning().isEmpty())
    check(status.put("recordingProblem","未读到剩余容量").homeWarning().contains("记录已暂停"))
    check(status.put("frameworkHealthy",false).homeWarning()=="系统服务已断开，正在恢复")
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

private fun paging(){
    val frames=(0..60).map{captionOpacity(it/60f)}
    check(frames.first()==1f&&frames[30]==0f&&frames.last()==1f)
    check(frames.count{it>0f&&it<1f}>50)
    for(i in 0..60)check(captionOpacity(-i/60f)==frames[i])
    for(dir in listOf(-1,1))for(step in 50..100){
        val old=dir*step/100f
        val new=afterCommit(old)
        check(abs((dir-old)-(-new))<.00001f)
        check(abs(captionOpacity(old)-captionOpacity(new))<.00001f)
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
    hours.swipe(-1);hours.finish()
    check(hours.visible!!.labels.first()=="3.0")
    // The last settlement can arrive while the finger is down or the day is turning.
    hours.dragging=true
    peak=4.5
    axis=RecordEnergyScale(yesterday,today)
    hourly.reset(yesterday)
    check(hours.pending.isEmpty())
    hours.dragging=false
    hours.idle()
    while(hours.pending.isNotEmpty())hours.pending.removeFirst().invoke()
    check(hours.visible!!.labels.first()=="4.5")
    hours.swipe(1)
    peak=6.0
    axis=RecordEnergyScale(yesterday,today)
    hourly.reset(yesterday)
    hours.finish()
    while(hours.pending.isNotEmpty())hours.pending.removeFirst().invoke()
    check(hours.visible!!.labels.first()=="6.0"&&hours.preview(1)==null)
    // A pending metric selection must receive the final snapshot on the selected metric.
    val metrics=Bars()
    var snapshot=1L
    var power=true
    val selector=BarPager<Boolean,Long>(metrics,adjacent={_,_->null},extra={listOf(!it)},
        fetch={key->
            val captured=if(key)snapshot else -snapshot
            val read={captured}
            read
        },prepare={_,n->BarPage(longArrayOf(n)){}},selected={power=it})
    selector.reset(true)
    metrics.pending.removeFirst().invoke()
    check(selector.selectInPlace{false}&&metrics.dismissed==1&&power)
    snapshot=2
    selector.reset(true)
    while(metrics.pending.isNotEmpty())metrics.pending.removeFirst().invoke()
    check(!power&&!metrics.turning&&metrics.visible!!.values.single()==-2L)
    check(selector.selectInPlace{true}&&power&&metrics.visible!!.values.single()==2L)
    println("Pager: neighbor reuse, deferred turn, stale callbacks, month boundary and opacity passed")
}

private fun layoutTest(){
    val layout=ExtremaLayout(1f,9f)
    fun label(x:Float=60f,y:Float=45f)=ExtremumLabel(true,0).apply{
        this.x=x;this.y=y;width=30f
    }
    fun place(labels:List<ExtremumLabel>,blocked:IntRange=IntRange.EMPTY){
        val bitmap=layout.pixels(40,30)
        bitmap.fill(0)
        for(y in blocked)for(x in 0 until 40)bitmap[layout.offset+y*layout.stride+x]=1
        layout.arrange(labels,0f,120f,0f,90f)
    }
    val main=label()
    place(listOf(main))
    check(main.top==33f&&main.left==45f)
    place(listOf(main),0..14)
    check(main.top==48f) // The curve above forces the maximum below its point.
    val other=label()
    place(listOf(main,other))
    check(abs(main.top-other.top)>=11f||abs(main.left-other.left)>=32f)
    val crowded=List(18){label(0f,0f)}+label(120f,90f)
    place(crowded,0..29)
    check(crowded.all{it.left>=2&&it.left+it.width<=118&&it.top>=1&&it.top+9<=89})
    check(crowded.all{abs(it.top-it.y)<=25}) // Keep the number nearby even when overlap is unavoidable.
}

private fun curveTrace(){
    check(extremumText("power",0.0,"W",2).isEmpty())
    check(extremumText("power",-0.001,"W",2).isEmpty())
    check(extremumText("power",0.07,"W",2)=="0.07W")
    check(extremumText("ram",7.6,"GB",2)=="7.60GB")
    check(extremumText("minimumFps",42.5,"FPS",1)=="42.5FPS")
    check(extremumText("gpuFreq",900.0,"MHz",1)=="900MHz")
    check(extremumText("cpu1Usage",0.0,"%",1)=="0%")
    check(extremumText("temperature",42.0,"℃",1)=="42.0℃")
    val sink=object:TraceSink {
        val points=mutableListOf<Pair<Double,Double>>()
        override fun move(x:Double,y:Double){points.add(x to y)}
        override fun line(x:Double,y:Double)=move(x,y)
        override fun cubic(x1:Double,y1:Double,x2:Double,y2:Double,x:Double,y:Double)=move(x,y)
        override fun dot(x:Double,y:Double)=move(x,y)
    }
    val trace=CurveTrace(sink)
    val marks=TraceExtrema()
    val none=ScreenSections(emptyList(),emptyList())
    fun plot(key:String,values:List<Double>,from:Double=0.0,until:Double=30.0,
             discharge:Boolean=false,screen:ScreenSections=none){
        val rows=values.mapIndexed{i,v->doubleArrayOf(i*10.0,v,0.0,0.0,0.0,0.0,0.0,if(i>0)10.0 else Double.NaN)}
        fun render(bounds:TraceExtrema?):List<Pair<Double,Double>>{
            sink.points.clear()
            trace.draw(rows,0,rows.lastIndex,1,key,key=="temp",discharge,3,screen,bounds)
            return sink.points.toList()
        }
        marks.reset(from,until)
        check(render(null)==render(marks))
    }
    plot("voltage",listOf(4500.0,4000.0,3900.0,3800.0),5.0,25.0)
    check(marks.high.value==4000.0&&marks.low.value==3900.0)
    plot("temp",listOf(30.0,30.2,30.0))
    check(marks.high.value==30.2&&abs(marks.high.anchor-30.1)<1e-6)
    check(marks.low.value==30.0&&marks.low.time==0.0)
    plot("current",listOf(-900.0,Double.NaN,-50.0,-60.0))
    check(marks.high.value==-50.0&&marks.high.time==20.0)
    plot("ram",listOf(9.2,8.1,Double.NaN,8.7))
    check(marks.high.value==9.2&&marks.low.value==8.1)
    plot("power",listOf(0.0,2.1,0.12,5.0),10.0,30.0)
    check(marks.low.value==0.12&&marks.low.time==20.0)
    plot("power",listOf(Double.NaN,8.0,3.0,10.0),10.0,20.0,true)
    check(marks.high.value==3.0&&marks.high.time==15.0)
    plot("power",listOf(Double.NaN,8.0,3.0,10.0),11.0,15.0,true)
    check(marks.high.value==3.0&&marks.high.time==13.0)
    plot("power",listOf(0.0,0.004,0.08,3.19),discharge=true)
    check(marks.low.value==0.08&&marks.low.time==15.0&&marks.high.value==3.19)
    check(sink.points.any{it.second==0.0}&&sink.points.any{it.second==0.004})
    plot("power",listOf(0.0,-0.0,0.004),discharge=true)
    check(!marks.low.value.isFinite()&&marks.high.value==0.004)
    plot("power",listOf(0.0,0.005,0.08),discharge=true)
    check(marks.low.value==0.005&&extremumText("power",marks.low.value,"W",2)=="0.01W")
    plot("power",listOf(0.0,0.08,3.19))
    check(marks.low.value==0.0&&marks.high.value==3.19)
    plot("voltage",listOf(4100.0,4080.0,4120.0,4090.0),discharge=true,screen=ScreenSections(listOf(3L..22L),emptyList()))
    check(marks.high.value==sink.points.maxOf{it.second}&&marks.low.value==sink.points.minOf{it.second})
    plot("temp",listOf(32.0,32.0,32.0))
    check(marks.high.value==marks.low.value)
    plot("temp",listOf(Double.NaN,Double.NaN))
    check(!marks.high.value.isFinite()&&!marks.low.value.isFinite())
    println("Curve extrema: viewport, steps, gaps, smoothing, signed peaks and unchanged paths passed")
}

private fun thermalTimeline(){
    fun event(kind:String,sec:Int,from:Int=0,to:Int=0)=chargeEventText(JSONObject()
        .put("kind",kind).put("x",sec*1000L).put("from_ma",from).put("to_ma",to)
        .put("batt",418).put("skin",414))
    val start=event("start",9)
    val steps=listOf(652,659,666,672,694,702,721,729,738,747)
    val currents=listOf(6000,5800,5600,5400,5200,5100,5000,4900,4800,4700,4600)
    val cuts=steps.mapIndexed{i,s->event("thermal",s,currents[i],currents[i+1])}
    val group=ChargeEventRun(cuts.first())
    group.toggle()
    check(group.header()==cuts.first()&&!group.expanded)
    check(!ChargeEventRun(start).append(cuts.first()))
    cuts.subList(1,5).forEach{check(group.append(it))}
    check(!group.expanded&&"5 次" in group.header().detail&&group.header().value=="6 → 5.1 A")
    group.toggle()
    // Page boundary / live update: extend the same open run with the next batch.
    cuts.drop(5).forEach{check(group.append(it))}
    check(group.expanded&&group.items==cuts&&group.items.all{"41.8" in it.detail&&"41.4" in it.detail})
    check(group.header().detail=="10:52–12:27 · 10 次 · 收起 ▴"&&group.header().value=="6 → 4.6 A")
    group.toggle()
    check(!group.expanded&&"展开" in group.header().detail&&group.items==cuts)
    for(kind in listOf("start","cv","thermal_rise","limit","voltage","tfg","exit","unknown")){
        val other=event(kind,820)
        check(!group.append(other)&&!ChargeEventRun(other).append(cuts.last()))
    }
    val next=ChargeEventRun(cuts.last())
    check(next.header()==cuts.last()&&next.items.size==1)
    check(ChargeEventRun(event("thermal",1,0,5000)).apply{append(event("thermal",2,5000,4800))}.header().value=="— → 4.8 A")
}

private fun chargeEvents(){
    val row=JSONObject().put("x",3659000L).put("mode","进阶 · UFCS").put("kind","thermal")
        .put("from_ma",8500).put("to_ma",8350).put("batt",422).put("skin",370)
    val cut=chargeEventText(row)
    check(cut.time=="1:00:59"&&cut.value=="8.5 → 8.35 A")
    check(cut.detail=="电池 42.2 ℃   ·   壳温 37.0 ℃"&&"UFCS" !in cut.toString());
    check(cut.compactLine()=="1:00:59  电池 42.2 ℃  壳温 37.0 ℃  8.5 → 8.35 A")
    row.put("skin",JSONObject.NULL).put("x",53123)
    check(chargeEventText(row).time=="00:53"&&"壳温" !in chargeEventText(row).detail)
    row.put("kind","limit").put("reason","ADAPTER_IMAX_VOTER")
    check(chargeEventText(row).detail=="ADAPTER_IMAX_VOTER")
    for(voter in listOf("DUAL_CELLS_PROTECTION_VOTER","VBUS_ADJ_RETRY_VOTER","OCPB_OPLUS_STG_VOTER")){
        val event=chargeEventText(row.put("reason",voter))
        check(event.tone==EventTone.PROTECTION&&event.detail==voter)
    }
    check(chargeEventText(row.put("reason","PR_ADAPTER_LIMIT_VOTER")).title=="适配器限流")
    row.put("kind","recovered").put("from_ma",8000).put("to_ma",7680)
    check("96%" in chargeEventText(row).value&&"7.68 A" in chargeEventText(row).detail)
    row.put("kind","trip").put("mv",4930).put("from_ma",5000).put("to_ma",4250)
    check(chargeEventText(row).tone==EventTone.PROTECTION&&"4930" in chargeEventText(row).detail)
    row.put("mode","基础 · PPS").put("kind","voltage").put("mv",4545).put("from_ma",5900).put("to_ma",5500)
    val voltage=chargeEventText(row)
    check(voltage.value=="5.9 → 5.5 A"&&"4545 mV" in voltage.detail&&"PPS" !in voltage.toString())
    check(chargeEventText(row.put("kind","voltage_clamp")).tone==EventTone.PROTECTION)
    val rise=chargeEventText(row.put("kind","thermal_rise").put("from_ma",5500).put("to_ma",5600).put("skin",376))
    check(rise.value=="5.5 → 5.6 A"&&"42.2" in rise.detail&&"37.6" in rise.detail&&rise.tone==EventTone.CONTROL)
    val floatEntry=chargeEventText(JSONObject().put("kind","float").put("x",65000).put("mv",4530))
    check(floatEntry.time=="01:05"&&floatEntry.title=="进入浮充"&&floatEntry.value=="请求 4530 mV")
    check(floatEntry.detail.isEmpty()&&floatEntry.tone==EventTone.CONTROL)
    val floatExit=JSONObject().put("kind","float_exit").put("x",98000).put("from_ma",160)
    val exit=chargeEventText(floatExit)
    check(exit.time=="01:38"&&exit.title=="退出浮充"&&exit.value=="160mA退出"&&exit.detail.isEmpty())
    check(chargeEventText(floatExit.put("from_ma",0)).value.isEmpty())
    val full=JSONObject().put("kind","protocol_full").put("x",123000).put("mode","PPS")
        .put("reason","CHG_FULL_COOL_VOTER").put("mv",4512).put("from_ma",3040)
    val mark=chargeEventText(full)
    check(mark.title=="PPS 判满标记"&&mark.time=="02:03"&&mark.value=="低温")
    check("判满前" in mark.detail&&"最高单芯 4512 mV" in mark.detail&&"电流 3040 mA" in mark.detail)
    val warm=chargeEventText(JSONObject().put("kind","warm").put("mode","全局").put("batt",441))
    check(warm.title=="全局 进入 WARM"&&warm.value=="电池 44.1 ℃"&&warm.tone==EventTone.PROTECTION)
    val fault=JSONObject().put("kind","hot").put("mode","全局")
    check(chargeEventText(fault).title=="全局 进入 HOT")
    fault.put("kind","fault").put("reason","CP_OFFLINE_VOTER")
    check(chargeEventText(fault).title=="电荷泵离线"&&chargeEventText(fault).tone==EventTone.PROTECTION)
    fault.put("kind","limit").put("reason","IBUS_OVER_VOTER").put("to_ma",2000)
    check(chargeEventText(fault).tone==EventTone.PROTECTION&&chargeEventText(fault).value=="上限 2 A")
    fault.put("kind","drop").put("reason","9020").put("mv",5020).put("from_ma",4400).put("to_ma",-70)
    check(chargeEventText(fault).value=="9.02 → 5.02 V"&&chargeEventText(fault).detail.endsWith("4400 → -70 mA"))
    fault.put("kind","fast_back").put("reason","15 39.2")
    check(chargeEventText(fault).value=="历时 15 秒"&&chargeEventText(fault).detail=="电池功率 39.2 W")
    fault.put("kind","stall").put("reason","21").put("to_ma",3000)
    check(chargeEventText(fault).detail.contains("4.4 A")&&chargeEventText(fault).tone==EventTone.HEAT)
    fault.put("kind","imbalance").put("reason","4100 / 4250").put("mv",150)
    check(chargeEventText(fault).value=="150 mV"&&chargeEventText(fault).detail.endsWith("4100 / 4250 mV"))
    full.put("mv",JSONObject.NULL).put("from_ma",JSONObject.NULL).put("reason","WARM_FULL_VOTER")
    check(chargeEventText(full).detail.isEmpty()&&chargeEventText(full).value=="高温")
    check(chargeEventText(full.put("from_ma",0)).detail.endsWith("电流 0 mA"))
    check(chargeEventText(full.put("from_ma",-40)).detail.endsWith("电流 -40 mA"))
    println("Control events: elapsed time, charge current, temperature, limits and recovery passed")
}

fun main(){
    thermalTimeline()
    chargeEvents()
    homeWarnings()
    homeReturn()
    paging()
    layoutTest()
    curveTrace()
}
