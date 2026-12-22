package cn.astriafr.acobattery

import android.graphics.*
import android.view.Gravity
import android.view.View
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.time.*
import kotlin.math.*

private val onTone=color("FF817A")
private val offTone=color("86B7FF")
private val energyTone=color("EFA96B")
internal fun JSONObject.energy()=if(optLong("energyMs")>0)max(0.0,optDouble("energyMwh",0.0)) else 0.0

private fun Front.putValue(host:LinearLayout,s:String,tone:Int,size:Int){
    host.put(text(s,size,tone,true).apply{setSingleLine()},-2,-2)
}

private fun Front.drainSummary(layout:LinearLayout,stats:List<JSONObject>){
    layout.removeAllViews()
    val total=stats.sumOf{it.energy()}
    val rows=layout.put(box(),-2,0,1f).apply{setPadding(dp(6),0,0,0)}
    val size=if(app.windowManager.currentWindowMetrics.bounds.width()/unit>380)112 else 104
    val parts=FloatArray(2)
    listOf("亮屏耗电","息屏耗电").forEachIndexed{i,label->
        val tone=if(i==0)onTone else offTone
        val a=stats.getOrNull(i)?:JSONObject()
        val value=a.energy()
        parts[i]=if(total>0)(value/total*360).toFloat() else 0f
        if(i>0){rows.space(11);rows.line();rows.space(11)}
        rows.row{
            put(View(app).apply{background=round(tone,5)},8,8)
            put(text("  $label",12,ink,true),-2,0,1f)
            put(text(ratio(value,total),11,tone,true),-2,-2)
        }
        val wh=if(value>0)(value/1000).f(1) else "—"
        val line=rows.put(box(true),20,gap=6)
        line.setPadding(dp(15),0,0,0)
        val power=a.num("avgPower",2)
        fun metric(s:String,unit:String){
            putValue(line,s,ink,13)
            putValue(line," "+unit,muted,12)
        }
        metric(wh,"Wh")
        putValue(line,"  "+rounded(a.optLong("ms"))+"  ",ink,12)
        metric(power,"W")
        line.setOnLongClickListener{usageTip(it,capacityTip(a));true}
    }
    layout.put(Space(app),1,8)
    val ring=object:View(app){
        val p=Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(c:Canvas){
            val w=width.toFloat()
            p.style=Paint.Style.STROKE;p.strokeWidth=.11f*w
            p.color=if(dark)hair else color("EDF1F6")
            c.drawCircle(w/2,w/2,.4f*w,p)
            var a=-90f
            for(i in 0..1){
                p.color=if(i==0)onTone else offTone
                c.drawArc(.1f*w,.1f*w,.9f*w,.9f*w,a,parts[i],false,p)
                a+=parts[i]
            }
        }
    }
    val center=box().apply{gravity=Gravity.CENTER}
    center.row{
        put(text(if(total>0)(total/1000).f(1) else "—",18,ink,true),-2,-2)
        put(text(" Wh",10,muted),-2,-2)
        gravity=Gravity.CENTER
    }
    center.label("合计",9,muted,gap=2).gravity=Gravity.CENTER
    layout.put(FrameLayout(app).apply{
        addView(ring,-1,-1);addView(center,-1,-1)
        setOnLongClickListener{
            val ms=stats.sumOf{it.optLong("avgMs",it.optLong("energyMs"))}
            val mwh=stats.sumOf{it.optDouble("avgMwh",it.energy())}
            usageTip(it,"总时长  "+rounded(stats.sumOf{it.optLong("ms")})+"\n总平均功耗  "+if(ms>0)(mwh*3600/ms).f(2)+" W" else "—")
            true
        }
    },size,size)
}

// A cache hit must identify the same record, local day, time zone and attribution revision.
private fun Front.hourly(record:JSONObject,day:Long,until:Long,zone:ZoneId,energy:Boolean):JSONObject{
    val id=record.getLong("id")
    val start=record.getLong("start_wall")
    val from=max(day,start)
    val rev=record.optLong("app_revision")
    val offset=-zone.rules.getOffset(Instant.ofEpochMilli(day)).totalSeconds/60
    val key="$id:$start:$day:${zone.id}:$offset"
    val source=if(energy)"acol.record-energy.cache" else "acol.screen-time.cache"
    fun cached(k:String)=store.cached(id,source,k)?.let{runCatching{JSONObject(it)}.getOrNull()}?.takeIf{it.optLong("revision")==rev}
    cached(key)?.let{
        if(it.optInt("schema")==2&&!it.optBoolean("partial")&&it.optLong("through")>=until&&it.optJSONArray("hours")?.length()==24)return it
    }
    if(!energy){
        // A legacy entry spans several days. Keep it intact for subsequent day changes.
        val entry=cached("$id:$start")
        val spans=entry?.optJSONArray("spans")
        if(spans!=null){
            val hours=LongArray(24)
            var covered=from
            for(i in 0 until spans.length()){
                val row=spans.optJSONArray(i)?:continue
                if(row.optLong(0)>covered||covered==until)break
                val stop=minOf(until,row.optLong(1))
                while(covered<stop){
                    val date=Instant.ofEpochMilli(covered).atZone(zone)
                    val next=min(stop,date.withMinute(0).withSecond(0).withNano(0).plusHours(1).toInstant().toEpochMilli())
                    if(row.optInt(2)==1)hours[date.hour]+=next-covered
                    covered=next
                }
            }
            if(covered>=until)return JSONObject().put("hours",JSONArray(hours.toList()))
        }
    }
    val result=api(if(energy)"hour_energy $id $day $from" else "screen_usage $id $day $from $until 0")
    val through=result.optLong(if(energy)"through" else "rangeEnd")
    val valid=if(energy)result.optBoolean("attributionComplete",true) else result.optLong("unknownMs")==0L
    if(through>=until&&valid&&result.optJSONArray("hours")?.length()==24){
        result.put("key",key).put("recordId",id).put("schema",2).put("through",through).put("revision",result.optLong("appRevision",rev))
        store.cache(id,source,key,result.toString())
    }
    return result
}

internal fun Front.energyPanel(initial:JSONObject,chart:Curve):(JSONObject?)->Unit{
    val id=initial.getLong("id")
    val zone=ZoneId.systemDefault()
    val start=initial.getLong("start_wall")
    fun local(wall:Long)=Instant.ofEpochMilli(wall).atZone(zone).toLocalDate()
    val first=local(start)
    var record=initial
    var end=start+initial.elapsed
    var last=local(max(start,end-1))
    var date=last
    var energy=true
    var scale=RecordEnergyScale(first,last)
    var sort=0
    var data=JSONObject()
    var apps=listOf<JSONObject>()
    var token=0
    var refreshing=0
    var nextRefresh=0L
    body.line()
    val panel=body.put(box()).apply{setPadding(dp(16),dp(2),dp(16),dp(2))}
    val summary=panel.put(box(true),gap=10)
    panel.space(10);panel.line();panel.space(8)
    val heading=panel.put(box(true))
    val total=heading.put(text("—",22,ink,true).apply{setPadding(dp(20),0,0,0)},32,0,1f)
    fun step(s:String)=heading.put(buttonText(s,21,mint).apply{background=round(if(dark)tint else color("EEF3F0"),8);gravity=Gravity.CENTER},28,28)
    val previous=step("‹")
    val dayLabel=heading.put(text("",14,ink),32,54).apply{gravity=Gravity.CENTER}
    val forward=step("›")
    val hint=text("",12,muted)
    lateinit var graph:Bars
    val detailsByHour=mutableMapOf<Int,List<HourLine>>()
    var detailScreen=chart.screen
    var selection=0
    fun select(h:Int,details:Boolean){
        val selected=++selection
        graph.picked=h;graph.invalidate()
        val amount=data.optJSONArray("hours")?.optDouble(h,0.0)?:0.0
        val value=if(energy)amount.f(1)+" Wh" else rounded(amount.toLong())
        val title=h.toString().padStart(2,'0')+":00—"+(h+1).toString().padStart(2,'0')+":00   "+value
        hint.update(title)
        if(!details)return
        val epoch=detailEpoch
        fun show(list:List<HourLine>){
            detailsByHour[h]=list
            if(epoch==detailEpoch&&selected==selection)hourPopup(graph,h,list,if(data.optJSONArray("covered")?.optLong(h)==0L)"该小时暂无已确认数据" else "暂无统计")
        }
        if(detailScreen!==chart.screen){detailScreen=chart.screen;detailsByHour.clear()}
        if(!energy&&amount<=0){show(emptyList());return}
        detailsByHour[h]?.let{show(it);return}
        if(energy){
            val names=data.optJSONObject("labels")
            val entries=data.optJSONArray("apps")?.optJSONArray(h)?.rows().orEmpty()
            show(entries.sortedByDescending{it.optDouble(1)}.filter{it.optDouble(1)>=.015}.map{
                val pkg=it.getString(0);HourLine(names?.optString(pkg,pkg)?:pkg,it.getDouble(1).f(1)+" Wh",pkg=pkg)
            })
        }else{
            val a=max(start,date.atTime(h,0).atZone(zone).toInstant().toEpochMilli())
            val b=min(end,date.atStartOfDay().plusHours(h+1L).atZone(zone).toInstant().toEpochMilli())
            if(a>=b){show(emptyList());return}
            val current=token
            request("hour_apps $id $a $b"){result->
                if(token!=current)return@request
                val labels=result.optJSONObject("labels")
                val times=mutableMapOf<String,Long>()
                for(row in result.optJSONArray("segments")?.rows().orEmpty()){
                    val pkg=row.getString(2)
                    if(pkg=="__screenoff__")continue
                    val ms=chart.screen.awakeMillis(max(a,row.getLong(0))-start,min(b,row.getLong(1))-start)
                    if(ms>0)times[pkg]=(times[pkg]?:0L)+ms
                }
                show(times.entries.sortedByDescending{it.value}.map{(pkg,ms)->HourLine(labels?.optString(pkg,pkg)?:pkg,rounded(ms),pkg=pkg)})
            }
        }
    }
    graph=panel.put(Bars(this){select(it,false)},171,gap=8)
    graph.inspect={select(it,true)}
    panel.put(hint,22,gap=7).setPadding(dp(10),0,0,0)
    val controls=panel.put(box(true)).apply{setPadding(dp(10),0,dp(10),0)}
    controls.put(Space(app),1,0,1f)
    val dots=List(2){controls.put(text("●",7,muted).apply{gravity=Gravity.CENTER},28,20)}
    val right=controls.put(box(true),-2,0,1f).apply{gravity=Gravity.END}
    val order=right.put(action("↓  功耗",size=12){},30,-2).apply{setPadding(dp(8),0,dp(8),0)}
    val list=panel.put(box(),gap=5).apply{setPadding(dp(10),0,dp(10),0)}
    panel.label(when(initial.optString("stats_basis")){
        "current_integral"->"能量按电压、电流积分，按前台时长分摊；占比按 Wh 计算。≤1 分钟归入其他"
        "rm_minute"->"仅统计放电区间，按 RM 变化和平均电压计算 Wh，每分钟结算并按使用时段分摊。≤1 分钟归入其他"
        else->"按放电能量与使用时段分摊；占比按 Wh 计算。≤1 分钟归入其他。平均功耗仅统计有效数据"
    },10,muted,gap=5).setLineHeight(dp(17))
    var pending=true
    fun drawApps(){
        list.removeAllViews()
        val sum=apps.sumOf{it.energy()}
        order.update("↓  "+listOf("功耗","功率","时长")[sort])
        order.isEnabled=apps.isNotEmpty()
        order.setTextColor(if(sort==0)muted else mint)
        order.background=outline(if(sort==0)surface else tint,8,hair)
        if(apps.isEmpty())list.label(if(pending)"正在读取耗电统计…" else "暂无统计",13,muted,gap=10)
        fun value(a:JSONObject)=when(sort){
            1->a.optDouble("avgPower",-1.0)
            2->a.optDouble("ms",-1.0)
            else->if(sum>0)a.energy() else a.optDouble("mah",0.0)
        }
        for(a in apps.sortedWith(compareByDescending<JSONObject>{value(it)}.thenByDescending{it.energy()})){
            list.line()
            list.put(appUsageRow(a,sum,chart.energyWh,record.kind=="game"))
        }
    }
    order.press{sort=(sort+1)%3;drawApps()}
    scroll.setOnScrollChangeListener{_,_,_,_,_->dismissUsage()}
    chart.onEnergyScale={if(apps.isNotEmpty())drawApps()}
    data class HourKey(val day:LocalDate,val power:Boolean)
    fun switch(key:HourKey)=key.copy(power=!key.power)
    data class HourPage(val result:JSONObject,val maximum:Double)
    fun prepareHourly(key:HourKey,page:HourPage):BarPage{
        val result=page.result
        val values=result.getJSONArray("hours")
        val raw=DoubleArray(24){values.optDouble(it,0.0)}
        val tone=if(key.power)energyTone else mint
        val maximum=page.maximum
        val ticks=if(key.power)List(4){(maximum*(3-it)/3).f(1)} else null
        val bars=LongArray(24){if(key.power)(raw[it]*3600000/maximum).toLong() else raw[it].toLong()}
        val amount=if(key.power)raw.sum().f(1)+" Wh" else rounded(raw.sum().toLong())
        val label=key.day.wall(zone).stamp("MM/dd")
        return BarPage(bars,color=tone,ticks=ticks){
            ++token;++selection;detailsByHour.clear()
            data=result
            total.update(amount);dayLabel.update(label)
            previous.isEnabled=key.day>first;forward.isEnabled=key.day<last
            previous.alpha=if(previous.isEnabled)1f else .3f
            forward.alpha=if(forward.isEnabled)1f else .3f
            hint.update(if(key.power)"每小时耗电 · 左右滑动切换亮屏时长" else "亮屏时长 · 左右滑动切换耗电")
            dots.forEachIndexed{i,v->v.setTextColor(if((i==0)==key.power)tone else hair)}
        }
    }
    graph.captions=listOf(total,dayLabel,hint)
    val pager=BarPager<HourKey,HourPage>(graph,
        adjacent={key,_->switch(key)},
        extra={key->listOf(key.day.minusDays(1),key.day.plusDays(1))
            .filter{it in first..last}.map{HourKey(it,key.power)}},
        fetch={key->
            val ticket=generation
            val through=end
            val axis=scale
            val snapshot=record
            val read={
                fun load(day:LocalDate):JSONObject{
                    check(!closed&&generation==ticket)
                    val until=min(through,day.plusDays(1).wall(zone))
                    return hourly(snapshot,day.wall(zone),until,zone,key.power)
                }
                fun peak(data:JSONObject):Double{
                    val values=data.getJSONArray("hours")
                    return (0..23).maxOf{values.optDouble(it,0.0)}
                }
                val result=load(key.day)
                val maximum=if(key.power)axis.axis(key.day,peak(result)){peak(load(it))} else 1.0
                HourPage(result,maximum)
            }
            read
        },
        prepare=::prepareHourly,
        selected={key->date=key.day;energy=key.power}
    )
    previous.press{if(date>first)pager.move(-1,HourKey(date.minusDays(1),energy))}
    forward.press{if(date<last)pager.move(1,HourKey(date.plusDays(1),energy))}
    dots.forEachIndexed{i,v->v.press{if(energy!=(i==0))pager.move(if(i==1)1 else -1)}}
    var version=-1L
    var epoch=""
    var revision=record.optLong("app_revision")
    var statsKey=""
    var nextHourly=0L
    fun accept(result:JSONObject){
        val fresh=result.optJSONObject("record")
        val v=result.optLong("statsVersion",version)
        val key=result.optString("statsEpoch",epoch)
        val rev=result.optLong("appRevision",fresh?.optLong("app_revision",revision)?:revision)
        if(key==epoch&&(v<version||rev<revision))return
        val changed=key!=epoch||rev!=revision
        version=v;epoch=key;revision=rev
        val follow=date==last
        if(fresh!=null&&fresh.elapsed>=record.elapsed)record=fresh
        if(record.optLong("app_revision")!=rev)record=JSONObject(record.toString()).put("app_revision",rev)
        end=start+record.elapsed;last=local(max(start,end-1))
        val rollover=follow&&date!=last
        if(follow)date=last
        val hadPending=pending
        pending=result.optBoolean("usagePending",pending)
        val list=result.optJSONArray("apps")
        if(list!=null){
            val summaryRows=result.optJSONArray("drainSummary")
            val signature="$epoch:$version:$revision:$pending:$list:$summaryRows"
            if(signature!=statsKey){
                statsKey=signature
                drainSummary(summary,summaryRows?.objects().orEmpty())
                apps=list.objects()
                drawApps()
            }
        }else if(hadPending!=pending&&apps.isEmpty())drawApps()
        val now=android.os.SystemClock.elapsedRealtime()
        if(graph.interacting)nextHourly=0L
        else if(changed||rollover||now>=nextHourly||hadPending&&!pending){
            scale=RecordEnergyScale(first,last)
            pager.reset(HourKey(date,energy));nextHourly=now+60000
        }
    }
    fun refreshStats(){
        val ticket=++refreshing
        nextRefresh=android.os.SystemClock.elapsedRealtime()+60000
        request("settle_usage $id"){result->
            if(ticket!=refreshing)return@request
            accept(result)
            if(result.optBoolean("settling")||pending)later(if(result.optBoolean("settling"))750 else 3000){
                if(ticket==refreshing)refreshStats()
            }
        }
    }
    drawApps()
    refreshStats()
    return {packet->
        if(packet!=null)accept(packet)
        if(packet==null||android.os.SystemClock.elapsedRealtime()>=nextRefresh)refreshStats()
    }
}
