package cn.astriafr.acobattery

import android.view.View
import android.widget.*
import cn.astriafr.acobattery.common.AppMetadataRequest
import org.json.JSONArray
import org.json.JSONObject
import java.time.*

internal data class Filter(var kind:Int=0,var month:YearMonth?=null,var small:Boolean=false,var favorites:Boolean=false,var selected:YearMonth=YearMonth.now())
private val types=listOf("全部","充电","放电","游戏")
internal val JSONObject.rank get()=if(!active)2 else if(kind=="game")0 else 1
internal val JSONObject.title get()=when(kind){"game"->"游戏";"charge"->"充电";else->"放电"}
internal val JSONObject.elapsed get()=getLong("end_elapsed")-getLong("start_elapsed")
internal val JSONObject.flow get()=num("pct_start",0,"%")+" → "+num("pct_end",0,"%")
private data class Batch(val rows:List<JSONObject>,val version:Long,val total:Int,val all:Int)

internal fun Front.records(){
    val f=filter.copy()
    var month=f.selected
    fun apply(){reload(true)}
    val title=box()
    title.label("记录",27,ink,true)
    val counter=title.label("",11,muted,true,2)
    header.put(title,-2,0,1f);title.translationY=-dp(2).toFloat()
    val star=FavoriteIcon(this,true).apply{
        bind(f.favorites)
        contentDescription=if(f.favorites)"取消仅看收藏" else "仅看收藏记录"
        press{filter.favorites=!f.favorites;apply()}
    }
    header.put(star,38,38);header.put(Space(app),1,8)
    val dates=box(true)
    dates.background=outline(if(dark)tint else color("F5FAF7"),15,if(dark)hair else color("D1E6D8"))
    dates.put(Space(app),1,7)
    fun stepper(year:Boolean){
        val col=box()
        fun value()=(if(year)month.year%100 else month.monthValue).toString().padStart(2,'0')
        val value=text(value(),21,ink).apply{gravity=android.view.Gravity.CENTER}
        fun arrow(by:Int)=NavMark(app,if(by==1)5 else 6).apply{
            tone=muted;contentDescription=if(by==1)"增加" else "减少"
            press {
                month=if(year)month.withYear((month.year+by).coerceIn(2000,2100)) else month.withMonth((month.monthValue+11+by)%12+1)
                filter.selected=month
                value.update(value())
            }
        }
        col.put(arrow(1),16);col.put(value,26);col.put(arrow(-1),16)
        dates.put(col,58,36)
        dates.put(Space(app),1,1)
        dates.put(text(if(year)"年" else "月",10,if(dark)muted else color("779486")),-2,15)
    }
    stepper(true);stepper(false)
    dates.put(Space(app),1,8)
    dates.put(android.view.View(app).apply{setBackgroundColor(hair)},44,1)
    val funnel=box().apply {
        gravity=android.view.Gravity.CENTER
        if(f.month!=null)background=round(tint,12)
        put(NavMark(app,4).apply{tone=mint},17,17)
        put(buttonText("筛选",10,mint,true).apply{gravity=android.view.Gravity.CENTER},17)
        press {filter.month=if(f.month==month)null else month;apply()}
    }
    dates.put(funnel,44,48)
    header.put(dates,68,174)
    val tools=box(true).apply{setPadding(gutter+dp(16),dp(6),gutter+dp(16),0)}
    val typesBar=box(true).apply {background=round(tint,13);setPadding(dp(2),dp(2),dp(2),dp(2))}
    types.forEachIndexed { i,label->
        val button=buttonText(label,14,if(i==f.kind)mint else muted,true).apply{
            gravity=android.view.Gravity.CENTER
            if(i==f.kind)background=outline(surface,11,if(dark)hair else color("C7E8DC"))
            press {filter.kind=i;apply()}
        }
        if(i>0)typesBar.put(Space(app),1,4)
        typesBar.put(button,38,0,1f)
    }
    tools.put(typesBar,41,0,1f)
    tools.put(Space(app),1,8)
    val option=box(true)
    val tick=CheckIcon(this).apply{bind(f.small,mint)}
    option.put(tick,13,13);option.put(Space(app),1,6)
    val small=option.put(buttonText("",11,muted),-1,0,1f)
    fun threshold(p:Int){small.update("显示 ≤$p%")}
    threshold(10)
    option.press {filter.small=!f.small;apply()}
    tools.put(option,41,79)
    fixed(tools,56)
    body.space(7)
    val list=body.put(box())
    val next=body.put(buttonText("正在加载…",15,muted),gap=18)
    next.minHeight=dp(48)
    var last:JSONObject?=null;var version=0L;var count=0;var loading=false
    var failed=false
    var retryWhenLive=false
    var favorites=emptySet<Long>()
    val activeRows=mutableMapOf<Long,RecordTile>()
    fun load(stars:Set<Long>,retry:Boolean=false){
        if(loading)return
        loading=true;failed=false;retryWhenLive=false
        next.isClickable=false
        next.update("正在加载…")
        val cursor=last
        val query="list ${if(f.small)1 else 0} ${cursor?.getLong("id")?:0} ${f.month?.year?:0} ${f.month?.monthValue?:0} ${f.kind}"
        fun fetchBatch():Batch?{
            var rev=version;var total=0;var all=0
            val result=mutableListOf<JSONObject>()
            // ID 0 matches no session but still returns the current list version and total.
            val groups=if(f.favorites)stars.chunked(200).ifEmpty{listOf(listOf(0L))} else listOf(emptyList())
            for(ids in groups){
                val param=if(f.favorites||cursor!=null)" $rev ${cursor?.rank?:0}" else ""
                val data=api(query+param+(if(f.favorites)" "+ids.joinToString(",") else ""))
                if(data.optBoolean("listChanged"))return null
                rev=data.getLong("listVersion");total+=data.getInt("total");all=data.optInt("totalRecords",total)
                result+=data.getJSONArray("records").objects()
            }
            return Batch(result.sortedWith(compareBy<JSONObject>{it.rank}.thenByDescending{it.getLong("id")}).take(30),rev,total,all)
        }
        read({runCatching{fetchBatch()}}){result->
            loading=false
            val batch=result.getOrElse{error->
                failed=true
                retryWhenLive=!retry&&error is java.io.IOException
                next.update("重试")
                next.press{if(retryWhenLive)load(stars,true) else reload()}
                if(!retryWhenLive)fail(error)
                contentReady()
                return@read
            }
            if(batch==null){reload();return@read}
            version=batch.version
            val notes=mutableMapOf<Long,RecordNote>()
            for(r in batch.rows){
                val id=r.getLong("id")
                val tile=RecordTile(this)
                tile.bind(r,id in stars)
                list.put(tile,71,gap=if(count==0)0 else 8).layoutParams.height=px(70.7f)
                if(f.favorites){
                    val bar=recordNote(id)
                    list.put(bar.view,gap=2)
                    notes[id]=bar
                }
                if(r.active)activeRows[id]=tile
                last=r;count++
            }
            if(notes.isNotEmpty())database({store.notePreviews(notes.keys)}){saved->
                notes.forEach{(id,bar)->bar.bind(saved[id].orEmpty())}
            }
            counter.update("${batch.total}/共${batch.all}条")
            next.update(when{count==0->"暂无记录";count<batch.total->"加载更多   $count / ${batch.total}";else->""})
            if(count<batch.total&&batch.rows.isNotEmpty())next.press{load(stars)} else {next.isClickable=false;if(count>0)next.visibility=android.view.View.GONE}
            if(cursor==null)contentReady()
        }
    }
    scroll.setOnScrollChangeListener { _,_,y,_,_->
        reveal?.hideDelete()
        if(y>0&&next.isClickable&&!loading&&!failed&&body.height-y-scroll.height<=dp(60))load(favorites)
    }
    database({store.stars()}){favorites=it;load(it)}
    mode=6
    live={packet->
        val s=packet.optJSONObject("status")
        if(version>0 && s!=null&&s.optLong("listVersion",version)!=version)reload()
        else {
            threshold(s?.optInt("hideThresholdPct",10)?:10)
            // The subscription can reconnect after an interrupted list RPC. Retry this cursor only once.
            if(retryWhenLive&&s!=null)load(favorites,true)
            packet.optJSONArray("records")?.objects()?.forEach {r->activeRows[r.optLong("id")]?.bind(r,r.optLong("id") in favorites)}
        }
    }
}

private fun JSONArray.sample(record:JSONObject?,high:Boolean):DoubleArray{
    val row=DoubleArray(maxOf(16,length())){optDouble(it)}
    if(record!=null)ReadingRules.display(row,record.optInt("cell_count"),record.kind,high)
    return row
}
private fun JSONArray.samples(record:JSONObject?=null,high:Boolean=false)=List(length()){getJSONArray(it).sample(record,high)}
// CSV export uses samples() directly and keeps the original charge-positive current.
private fun List<DoubleArray>.forPlot(kind:String):List<DoubleArray> = when(kind){
    "charge"->map(ReadingRules::chargeVoltagePoint)
    "discharge"->filter{!it[7].isFinite()||it[7]>=20000}.onEach{if(it[5] !in 0.0..15.0)it[5]=Double.NaN}
    "game"->onEach{it[3] = -it[3]}
    else->this
}
private fun JSONObject.copyWalls(into:MutableMap<Long,Long>){
    optJSONArray("wallTimes")?.rows()?.forEach{into[it.getLong(0)]=it.getLong(1)}
}
private fun JSONObject.snapshotEndExclusive()=optLong("performanceThrough",getLong("end"))+1L

private data class Dataset(val record:JSONObject,val rows:MutableList<DoubleArray>,val signals:List<Signal>,
                      val high:Boolean,var cursor:Long,val profile:JSONObject?,val interval:Long,
                      val walls:MutableMap<Long,Long>,val plotted:MutableList<DoubleArray>,
                      val bounds:CurveBounds,val liveSnapshot:Boolean)

private fun Front.fetch(id:Long,perf:Boolean,ticket:Int):Dataset {
    fun page(cursor:Long,end:Long):JSONObject{
        check(ticket==generation&&!closed)
        val result=if(perf)api("performance $id $cursor 2400") else api("export_points $id $cursor $end")
        check(ticket==generation&&!closed)
        return result
    }
    var cursor=0L
    var packet=page(cursor,0)
    val end=packet.snapshotEndExclusive()
    val record=packet.optJSONObject("record")?:JSONObject()
    val kind=if(perf)"performance" else record.kind
    val profile=packet.optJSONObject("meta")
    val interval=packet.optLong("intervalMs")
    val liveSnapshot=if(perf)packet.optBoolean("active") else record.active
    val high=packet.optBoolean("highDesignCapacity")
    val signals=if(perf)performanceSignals(profile) else batterySignals.filter {
        when(it.key){"current"->kind!="discharge";"energy"->kind!="charge";"ram"->kind=="discharge";else->true}
    }
    val rows=ArrayList<DoubleArray>()
    val walls=mutableMapOf<Long,Long>()
    while(true){
        if(perf)packet.copyWalls(walls)
        val points=packet.getJSONArray("points")
        rows.ensureCapacity(rows.size+points.length())
        for(i in 0 until points.length()){
            val point=points.getJSONArray(i)
            if(point.optDouble(0)>=end)break
            rows.add(point.sample(if(perf)null else record,high))
        }
        val more=if(perf)packet.optBoolean("more") else !packet.isNull("nextAfter")
        if(!more)break
        val next=if(perf)packet.getLong("cursor") else packet.getLong("nextAfter")+1
        check(next>cursor)
        if(next>=end)break
        cursor=next
        packet=page(cursor,end)
    }
    check(ticket==generation&&!closed)
    val after=rows.lastOrNull()?.get(0)?.toLong()?.plus(1)?:0L
    // A discharge rebase must still update the same sample arrays in both lists.
    val plotted=if(kind=="discharge"||kind=="charge")rows.forPlot(kind).toMutableList() else rows.apply{
        if(kind=="game")forPlot(kind)
    }
    val bounds=CurveBounds(signals,kind).apply{scan(plotted)}
    return Dataset(record,rows,signals,high,after,profile,interval,walls,plotted,bounds,liveSnapshot)
}

private fun fpsMethod(sources:Int)=when(sources){
    0->"帧率：暂无有效采样"
    1->"帧率：单图层，SurfaceFlinger 前台图层实际呈现时间。静止画面可为 0，不代表屏幕刷新率"
    2->"帧率：多图层，WindowManager 任务帧率回调（TaskFpsCallback）"
    3->"帧率：混合，使用过 SurfaceFlinger 单图层呈现时间和 WindowManager 多图层任务帧率回调"
    else->"帧率：旧记录未区分 SurfaceFlinger 单图层和 WindowManager 多图层来源"
}

// Both publication and consumption happen on the main thread. A slow auxiliary
// request never holds up the first chart, and an early response is applied only once.
internal class DetailPart<T>{
    private var ready:(()->T)?=null
    private var listener:((T)->Unit)?=null
    fun publish(value:T){
        val next=listener
        listener=null
        if(next==null)ready={value} else next(value)
    }
    fun receive(next:(T)->Unit){
        val result=ready
        ready=null
        if(result==null)listener=next else next(result())
    }
}

internal fun <T> Front.loadDetailPart(load:()->T):DetailPart<T>{
    val ticket=generation
    val result=DetailPart<T>()
    read({check(!closed&&ticket==generation);load()},result::publish)
    return result
}

private fun Front.loadSections(id:Long)=loadDetailPart{
    runCatching{
        val pkt=api("screen_off_spans $id")
        val transitions=pkt.optJSONArray("transitions")
        val spans=pkt.optJSONArray("spans")?.rows().orEmpty().map{it.getLong(0)..it.getLong(1)}
        ScreenSections(spans,List(transitions?.length()?:0){transitions!!.getLong(it)})
    }.getOrNull()
}

internal fun Front.detail(preview:JSONObject?){
    val id=route.id
    val ticket=generation
    val hint=preview?.takeIf{it.optLong("id")==id&&it.has("start_wall")}
    val battery=loadDetailPart{fetch(id,false,ticket)}
    val settings=loadDetailPart{api("settings")}
    val legend=hint?.let{loadLegend(it.kind)}
    val finished=hint?.takeUnless{it.active}
    val performance=if(hint?.kind=="game")loadDetailPart{fetch(id,true,ticket)} else null
    var perfLegend=if(hint?.kind=="game")loadLegend("performance") else null
    val stats=if(finished!=null&&finished.kind!="charge")loadDetailPart{api("settle_usage $id")} else null
    val header=hint?.let{r->
        detailHeader(r).also{
            val end=r.optLong("end_wall")
            it.bind(RecordSummaryValues(r,null,emptyList(),false),r.elapsed,false,false,end)
        }
    }
    val loading=body.label("正在加载…",15,muted,gap=12).apply{setPadding(dp(16),0,dp(16),0)}
    fun showChart(data:Dataset,summary:(JSONObject,JSONObject?)->Unit){
        body.removeView(loading)
        val record=data.record
        val kind=record.kind
        val origin=record.optLong("start_wall")
        val plotted=data.plotted
        val chart=plot(plotted,data.signals,kind,{export(id,false,data.signals)},record.active,
            initial=data.bounds,duration=record.elapsed,settings=settings,legendData=legend?.takeIf{hint.kind==kind}){
            if(kind=="charge")"${it/3600000}:"+((it/60000)%60).toString().padStart(2,'0') else (origin+it).stamp("HH:mm")
        }
        chart.startWall=origin
        chart.cellCount=record.optInt("cell_count")
        var overlayKey=""
        var appsCursor=0L
        var revision=-1L
        var loadingOverlay=false
        var latestRecord=record
        var latestVersion=-1L
        fun overlayKeyFor(r:JSONObject,version:Long)="${r.optLong("app_revision")}:$version:${r.elapsed/60000}:${r.active}"
        fun overlays(r:JSONObject,version:Long){
            if(kind=="charge")return
            latestRecord=r;latestVersion=version
            val rev=r.optLong("app_revision")
            val key=overlayKeyFor(r,version)
            if(loadingOverlay||key==overlayKey)return
            loadingOverlay=true
            fun finishedRead(success:Boolean){
                loadingOverlay=false
                if(success)overlayKey=key
                if(overlayKeyFor(latestRecord,latestVersion)!=key)overlays(latestRecord,latestVersion)
            }
            val from=if(rev!=revision)0L else appsCursor
            loadSections(id).receive{sections->
                if(sections!=null)chart.screen=sections
                if(kind=="game"){
                    finishedRead(sections!=null)
                    return@receive
                }
                // Preload names by interval. Dragging the marker never issues a request.
                read({
                    runCatching{
                        val names=mutableMapOf<Long,String?>()
                        var cursor=from;var retry=Long.MAX_VALUE
                        do{
                            check(ticket==generation&&!closed)
                            val page=api("interval_apps $id $cursor")
                            val labels=page.optJSONObject("labels")
                            val rows=page.optJSONArray("apps")?.rows().orEmpty()
                            val missing=rows.mapNotNull{row->
                                if(row.optString(2)!="app"||row.isNull(1))return@mapNotNull null
                                val pkg=row.getString(1)
                                val label=labels?.optString(pkg).orEmpty()
                                pkg.takeIf{label.isBlank()||label=="null"||label==pkg}
                            }
                            val resolved=resolveNames(missing)
                            for(row in rows){
                                val pkg=if(row.isNull(1))"" else row.getString(1)
                                names[row.getLong(0)]=when {
                                    row.optString(2)!="app"||pkg.isBlank()||pkg=="__screenoff__"->null
                                    else->AppMetadataRequest.displayName(pkg,
                                        resolved[pkg]?:labels?.optString(pkg)?.takeUnless{it.isBlank()||it=="null"}?:pkg)
                                }
                            }
                            retry=minOf(retry,page.optLong("retryCursor",Long.MAX_VALUE))
                            val next=page.getLong("cursor")
                            if(!page.optBoolean("more")){cursor=next;break}
                            check(next>cursor)
                            cursor=next
                        }while(!closed)
                        names to minOf(cursor,retry)
                    }.getOrNull()
                }){result->
                    if(result!=null){
                        if(revision!=rev)chart.intervalNames.clear()
                        revision=rev;appsCursor=result.second
                        chart.intervalNames.putAll(result.first);chart.refreshInspection()
                    }
                    finishedRead(sections!=null&&result!=null)
                }
            }
        }
        // Finished records use the settlement reply as the read barrier for screen and app spans.
        if(record.active)overlays(record,-1L)
        var refreshPerf:(()->Unit)?=null
        var attachPerformance:(()->Unit)?=null
        if(kind=="game"){
            val panel=body.put(box())
            val perfData=performance?:loadDetailPart{fetch(id,true,ticket)}
            fun showPerformance(perf:Dataset){
                val graph=plot(perf.rows,perf.signals,"performance",{export(id,true,perf.signals)},record.active,panel,
                    initial=perf.bounds,legendData=perfLegend){(origin+it).stamp("HH:mm:ss")}
                perfLegend=null
                graph.startWall=origin;graph.wallTimes=perf.walls
                val notes=panel.put(box(),gap=4).apply{setPadding(dp(16),0,dp(16),dp(8))}
                val info=notes.put(box(true))
                val source=notes.label("",11,muted,gap=8).apply{visibility=View.GONE;setLineHeight(dp(17))}
                val text=info.put(text("",10,muted).apply{setLineHeight(dp(15))},-2,0,1f)
                fun hint(){
                    text.update(if(perf.rows.isNotEmpty())"每 "+(perf.interval/1000.0).f(1)+" 秒采样 · CPU 使用率取相邻区间，GPU 取驱动当前值，温度取 CPU/GPU 最高值 · 长按图例显示实际刻度"
                        else if(record.active)"等待下一次游戏模式采样；不可用指标留空" else "此记录没有性能采样数据")
                }
                hint()
                var displayedSources:Int?=null
                fun showMethod(meta:JSONObject){
                    val sources=meta.optInt("fpsSources",-1)
                    if(displayedSources==sources)return
                    source.text=buildList{
                        if(!meta.isNull("method"))add(meta.getString("method").replace("；帧率按前台画面最近的实际呈现帧计算",""))
                        add("CPU 频率："+meta.optJSONArray("clusters")?.objects().orEmpty().joinToString("；"){it.optString("frequencySource","不可用")})
                        add("GPU 频率："+meta.optString("gpuFrequencySource","不可用"))
                        add("GPU 负载："+meta.optString("gpuUsageSource","不可用"))
                        add("CPU/GPU 温度："+meta.optJSONArray("temperatureSources")?.objects().orEmpty().joinToString("；"){it.str("label")+"（"+it.str("path")+"）"}.ifEmpty{"未发现可读取的温度节点"})
                        if(!meta.isNull("memoryIndex"))add("RAM：/proc/meminfo，已用 = MemTotal − MemAvailable；量程 = MemTotal；1 GB = 1,000,000,000 字节")
                        add(fpsMethod(sources))
                    }.joinToString("\n")
                    val initial=displayedSources==null
                    displayedSources=sources
                    if(!initial)return
                    info.put(Space(app),1,6)
                    info.put(action("读取方式",size=10){
                        source.visibility=if(source.visibility==View.GONE)View.VISIBLE else View.GONE
                    }.apply{setPadding(0,0,0,0);setTextColor(ink);background=outline(surface,8,hair)},28,55)
                }
                perf.profile?.let(::showMethod)
                if(record.active){
                    var epoch=0
                    fun poll(){
                        val token=++epoch
                        val cursor=perf.cursor
                        read({
                            val packet=api("performance $id $cursor 1200")
                            packet to packet.getJSONArray("points").samples()
                        }){(packet,next)->
                            if(epoch!=token)return@read
                            packet.copyWalls(perf.walls)
                            perf.cursor=packet.getLong("cursor")
                            perf.rows+=next
                            val meta=packet.optJSONObject("meta")
                            // The profile is stored atomically with the first performance sample.
                            // A parallel read can arrive earlier. Keep the cursor and all rows.
                            if(perf.profile==null&&meta!=null&&!expanded){
                                val signals=performanceSignals(meta)
                                graph.clearPoint()
                                panel.removeAllViews()
                                showPerformance(perf.copy(profile=meta,signals=signals,bounds=CurveBounds(signals,"performance")))
                                return@read
                            }
                            meta?.let(::showMethod)
                            if(next.isNotEmpty()){graph.update(perf.rows,graph.keys);hint()}
                            later(if(packet.optBoolean("more"))50 else 1000){if(epoch==token)poll()}
                        }
                    }
                    refreshPerf=::poll;poll()
                }
            }
            attachPerformance={
                perfData.receive{perf->
                    // The performance request can precede the final battery snapshot. A closed
                    // record has no polling loop to recover samples written between the two.
                    if(!record.active&&perf.liveSnapshot)
                        loadDetailPart{fetch(id,true,ticket)}.receive(::showPerformance)
                    else afterPageFrame{showPerformance(perf)}
                }
            }
        }
        fun showRemaining(){
            val updateEnergy=if(kind!="charge")energyPanel(record,chart,stats,::overlays) else null
            val note=body.label("",10,muted,gap=7).apply{setPadding(dp(16),0,dp(16),dp(3))}
            fun sampleCount(r:JSONObject){
                note.update(String.format(java.util.Locale.US,"%,d 个采样点 · 缺样 %d · 异常 %d",data.rows.size,r.optInt("missed"),r.optInt("anomalies")))
            }
            sampleCount(record)
            val events=if(kind=="charge")chargeEventList(id) else null
            contentReady()
            refresh={refreshPerf?.invoke();updateEnergy?.invoke(null)}
            if(record.active){
                mode=0;after=data.cursor-1
                live={pkt->
                    if(pkt.has("record")&&pkt.isNull("record")){
                        // A short session can be pruned in the same transaction that ends it.
                        chart.closeLandscape?.invoke()
                        dismissUsage()
                        back()
                        message("记录不存在或已删除")
                    }
                    pkt.optJSONObject("record")?.let { r->
                        overlays(r,pkt.optLong("statsVersion",latestVersion))
                        val more=pkt.optJSONArray("points")?.samples(r,data.high).orEmpty().filter{it[0]>after}
                        if(more.isNotEmpty()){
                            val corrected=kind=="discharge"&&ReadingRules.reconcileRebase(data.rows,more)
                            val visible=more.forPlot(kind)
                            data.rows+=more;after=more.last()[0].toLong()
                            if(plotted!==data.rows)plotted+=visible
                            chart.recordDuration=r.elapsed;chart.update(plotted,chart.keys,corrected)
                        }
                        summary(r,pkt)
                        sampleCount(r)
                        if(r.active)events?.invoke(pkt.optLong("chargeEventRevision",-1L))
                        if(!r.active)reload() else updateEnergy?.invoke(pkt)
                    }
                }
                startWatch()
            }
            attachPerformance?.invoke()
        }
        if(route.scroll>0||kind=="charge")showRemaining() else afterPageFrame(::showRemaining)
    }
    battery.receive{data->
        val update=summary(data.record,data.high,data.rows,header)
        if(route.scroll>0)showChart(data,update) else {
            loading.bringToFront()
            afterPageFrame{showChart(data,update)}
        }
    }
}
internal fun Front.export(id:Long,perf:Boolean,signals:List<Signal>){
    read({
        val file=app.chartExport
        val token=file.begin("ACol-$id-"+(if(perf)"performance" else "battery")+".csv")
        check(token.isNotEmpty())
        val buffer=StringBuilder("\uFEFF")
        fun flush(){if(buffer.isNotEmpty()){check(file.append(token,buffer.toString()));buffer.setLength(0)}}
        try {
            buffer.append(if(perf)"系统时间,计时_ms,"+signals.joinToString(","){it.name+"_"+it.unit} else
                "系统时间,计时_ms,剩余容量_mAh,系统电量_%,电流_mA_补偿后,电池电压_V,图表功率_W,电芯1_V,电芯2_V,电池温度_℃,剩余能量估算_Wh,连接充电,内存已用_GB,内存总量_GB,采样间隔_ms,质量标记")
            buffer.append("\r\n")
            var cursor=0L;var end=0L
            while(!closed){
                val page=api(if(perf)"performance $id $cursor" else "export_points $id $cursor $end")
                if(end==0L)end=page.snapshotEndExclusive()
                val record=page.optJSONObject("record")
                val walls=page.optJSONArray("wallTimes")?.rows()?.associate{it.getLong(0) to it.getLong(1)}
                val high=page.optBoolean("highDesignCapacity")
                for(row in page.getJSONArray("points").samples()){
                    val x=row[0].toLong();if(x>=end)break
                    val wall=if(perf)walls?.get(x) else row[13].takeIf{it.isFinite()}?.toLong()?:record!!.getLong("start_wall")+x
                    buffer.append(wall?.stamp("yyyy-MM-dd HH:mm:ss.SSS").orEmpty()).append(',').append(x)
                    if(!perf){
                        val batteryRecord=checkNotNull(record)
                        ReadingRules.prepareBatteryExport(row,batteryRecord.optInt("cell_count"),batteryRecord.kind,high)
                    }
                    val indices=if(perf)signals.map{it.index} else listOf(1,2,3,4,5,8,9,10,11,12,14,15,7,6)
                    for(i in indices){
                        buffer.append(',')
                        val v=row.getOrNull(i)?:continue
                        if(v.isFinite())buffer.append(if(v==v.toLong().toDouble())v.toLong().toString() else v.toString())
                    }
                    buffer.append("\r\n");if(buffer.length>48000)flush()
                }
                if(if(perf)!page.optBoolean("more") else page.isNull("nextAfter"))break
                val next=if(perf)page.getLong("cursor") else page.getLong("nextAfter")+1
                check(next>cursor);cursor=next;if(cursor>=end)break
            }
            flush();check(!closed&&file.finish(token))
        } catch(t:Throwable){file.cancel(token);throw t}
    }){}
}

