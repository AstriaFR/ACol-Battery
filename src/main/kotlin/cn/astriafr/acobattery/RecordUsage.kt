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
private const val ENERGY_METRIC="record.usage.energy"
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

internal fun Front.energyPanel(initial:JSONObject,chart:Curve,initialStats:DetailPart<JSONObject>?,
                               updateOverlays:(JSONObject,Long)->Unit):(JSONObject?)->Unit{
    val id=initial.getLong("id")
    val zone=ZoneId.systemDefault()
    val start=initial.getLong("start_wall")
    fun local(wall:Long)=Instant.ofEpochMilli(wall).atZone(zone).toLocalDate()
    val first=local(start)
    var record=initial
    var end=start+initial.elapsed
    var last=local(max(start,end-1))
    var date=last
    var shownDay=last
    val display=app.getSharedPreferences("display",0)
    var energy=display.getBoolean(ENERGY_METRIC,true)
    fun selectMetric(power:Boolean){
        if(energy==power)return
        energy=power
        display.edit().putBoolean(ENERGY_METRIC,power).apply()
    }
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
    heading.setPadding(dp(10),0,dp(10),0)
    val total=heading.put(buttonText("—",22,ink,true),32,0,1f)
    val dayLabel=heading.put(text("",14,ink,true),32,-2)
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
            val a=max(start,shownDay.atTime(h,0).atZone(zone).toInstant().toEpochMilli())
            val b=min(end,shownDay.atStartOfDay().plusHours(h+1L).atZone(zone).toInstant().toEpochMilli())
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
    val selector=controls.put(box(true).apply{
        background=round(if(dark)color("131C18") else color("F1F5F8"),11)
        setPadding(dp(3),dp(3),dp(3),dp(3))
    },36,126)
    val metrics=listOf("能量","时长").map{label->
        selector.put(buttonText(label,13,muted,true).apply{gravity=Gravity.CENTER},-1,0,1f)
    }
    fun highlight(power:Boolean){
        metrics.forEachIndexed{i,button->
            val active=power==(i==0)
            button.isSelected=active
            button.background=if(active)round(surface,8) else null
            button.setTextColor(when{
                !active->muted
                power->if(dark)energyTone else color("A45311")
                else->mint
            })
        }
    }
    highlight(energy)
    val right=controls.put(box(true),-2,0,1f).apply{gravity=Gravity.END}
    val order=right.put(action("↓  功耗",size=12){},30,-2).apply{setPadding(dp(8),0,dp(8),0)}
    val list=panel.put(box(),gap=5).apply{setPadding(dp(10),0,dp(10),0)}
    panel.label(when(initial.optString("stats_basis")){
        "current_integral"->"能量按电压、电流积分，按前台时长分摊；占比按 Wh 计算。≤1 分钟归入其他"
        "rm_minute"->"仅统计放电区间，按 RM 变化和平均电压计算 Wh，每分钟结算并按使用时段分摊。≤1 分钟归入其他"
        else->"按放电能量与使用时段分摊；占比按 Wh 计算。≤1 分钟归入其他。平均功耗仅统计有效数据"
    },10,muted,gap=5).setLineHeight(dp(17))
    var pending=true
    val page=generation
    var sorted=emptyList<JSONObject>()
    var sum=0.0
    var built=0
    var restoreRows=0
    var queued=false
    fun appendApps(){
        if(page!=generation||queued||built>=sorted.size)return
        queued=true
        afterPageFrame{
            queued=false
            // The panel is a direct child of the scroll body. Keep one viewport ahead.
            val bottom=panel.top+list.top+list.height
            if(built<restoreRows||bottom<=scroll.scrollY+scroll.height*2){
                val stop=minOf(built+6,sorted.size)
                while(built<stop){
                    list.line()
                    list.put(appUsageRow(sorted[built++],sum,chart.energyWh,record.kind=="game"))
                }
                if(built>=restoreRows)list.minimumHeight=0
                appendApps()
            }
        }
    }
    list.addOnLayoutChangeListener{_,_,_,_,_,_,_,_,_->appendApps()}
    panel.addOnLayoutChangeListener{_,_,_,_,_,_,_,_,_->appendApps()}
    fun drawApps(){
        // Preserve the scroll extent while a sort or live settlement replaces visible rows.
        restoreRows=minOf(apps.size,maxOf(restoreRows,built))
        list.minimumHeight=if(restoreRows>0)list.height else 0
        list.removeAllViews()
        sum=apps.sumOf{it.energy()}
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
        sorted=apps.sortedWith(compareByDescending<JSONObject>{value(it)}.thenByDescending{it.energy()})
        built=0
        appendApps()
    }
    order.press{sort=(sort+1)%3;drawApps()}
    scroll.setOnScrollChangeListener{_,_,_,_,_->dismissUsage();appendApps()}
    chart.onEnergyScale={if(apps.isNotEmpty())drawApps()}
    data class HourKey(val day:LocalDate,val power:Boolean)
    data class HourPage(val result:JSONObject,val maximum:Double)
    fun prepareHourly(key:HourKey,page:HourPage):BarPage{
        val result=page.result
        val values=result.getJSONArray("hours")
        val raw=DoubleArray(24){values.optDouble(it,0.0)}
        val tone=if(key.power)energyTone else mint
        val maximum=page.maximum
        val ticks=if(key.power){
            val divisions=if(maximum%1.5==0.0)3 else 4
            List(divisions+1){(maximum*(divisions-it)/divisions).f(1)}
        }else null
        val bars=LongArray(24){if(key.power)(raw[it]*3600000/maximum).toLong() else raw[it].toLong()}
        val amount=if(key.power)raw.sum().f(1)+" Wh" else rounded(raw.sum().toLong())
        val label="${key.day.monthValue}月${key.day.dayOfMonth}日  周"+"一二三四五六日"[key.day.dayOfWeek.value-1]
        return BarPage(bars,color=tone,ticks=ticks){
            ++token;++selection;detailsByHour.clear()
            data=result
            shownDay=key.day
            total.update(amount);dayLabel.update(label)
            val metric=if(key.power)"每小时耗电" else "亮屏时长"
            hint.update(if(first<last)"$metric · 左右滑动切换日期" else metric)
            highlight(key.power)
        }
    }
    graph.captions=listOf(total,dayLabel,hint)
    val pager=BarPager<HourKey,HourPage>(graph,
        adjacent={key,step->
            key.day.plusDays(step.toLong()).takeIf{it in first..last}?.let{key.copy(day=it)}
        },
        extra={key->listOf(key.copy(power=!key.power))},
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
        selected={key->date=key.day;selectMetric(key.power)}
    )
    metrics.forEachIndexed{i,button->
        button.press{
            if(!pager.selectInPlace{it.copy(power=i==0)}){
                // The first settlement may not have produced a page yet.
                selectMetric(i==0)
                highlight(energy)
            }
        }
    }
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
        if(!record.active)updateOverlays(record,version)
        if(changed||rollover||now>=nextHourly||hadPending&&!pending){
            // BarPager defers the reset until idle, even if this is the last settlement reply.
            scale=RecordEnergyScale(first,last)
            pager.reset(HourKey(date,energy));nextHourly=now+60000
        }
    }
    fun refreshStats(prefetched:DetailPart<JSONObject>?=null){
        val ticket=++refreshing
        nextRefresh=android.os.SystemClock.elapsedRealtime()+60000
        val stats=prefetched?:loadDetailPart{api("settle_usage $id")}
        stats.receive{result->
            if(ticket!=refreshing)return@receive
            accept(result)
            if(result.optBoolean("settling")||pending)later(if(result.optBoolean("settling"))750 else 3000){
                if(ticket==refreshing)refreshStats()
            }
        }
    }
    drawApps()
    refreshStats(initialStats)
    return {packet->
        if(packet!=null)accept(packet)
        if(packet==null||android.os.SystemClock.elapsedRealtime()>=nextRefresh)refreshStats()
    }
}
