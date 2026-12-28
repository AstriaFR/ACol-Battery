package cn.astriafr.acobattery

import android.graphics.drawable.GradientDrawable
import android.text.Layout
import android.text.TextPaint
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.*
import org.json.JSONObject

private data class SummaryMetric(val label:TextView,val value:TextView)

internal fun Design.recordAccent(kind:String)=when(kind){
    "game","performance"->color(if(dark)"93BFE4" else "3577AC")
    "discharge"->color(if(dark)"E49B92" else "B75F57")
    else->mint
}

internal class DetailHeader(val source:JSONObject,val view:LinearLayout,val star:FavoriteIcon,val wash:Int,
                           val bind:(RecordSummaryValues,Long,Boolean,Boolean,Long)->Unit)

internal fun Front.detailHeader(record:JSONObject):DetailHeader{
    val charge=record.kind=="charge"
    val game=record.kind=="game"
    val accent=recordAccent(record.kind)
    val wash=when{game->color(if(dark)"121E29" else "F1F6FA");charge->tint;else->color(if(dark)"221615" else "FAF3F3")}
    val neutral=if(dark)hair else color("F6F7F9")
    val top=body.put(box().apply{
        setPadding(dp(16),dp(12),dp(16),dp(2))
        background=GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,intArrayOf(wash,surface))
    })
    val star=FavoriteIcon(this).apply{visibility=View.INVISIBLE}
    top.row {
        put(buttonText(" ‹  返回",13,muted,true).apply{press{back()}},32,55)
        put(View(app).apply{background=round(accent,2)},18,4)
        put(text("  "+record.title+"记录",20,ink,true),-2,0,1f)
        put(star,32,32)
        put(Space(app),1,8)
        put(text(record.stateLabel,10,if(record.active)accent else muted,true).apply{
            background=round(if(record.active)wash else neutral,8)
            gravity=Gravity.CENTER;setPadding(dp(7),0,dp(7),0)
        },24,-2)
    }
    top.space(9)
    return DetailHeader(record,top,star,wash,recordOverview(top,record,wash,accent))
}

/** The summary stays attached while watch packets update only changed fields. */
internal fun Front.summary(record:JSONObject,high:Boolean,samples:List<DoubleArray>,preview:DetailHeader?):(JSONObject,JSONObject?)->Unit {
    val lastSample=samples.lastOrNull()
    val id=record.getLong("id")
    val start=record.getLong("start_wall")
    val charge=record.kind=="charge"
    val game=record.kind=="game"
    val accent=recordAccent(record.kind)
    val header=preview?.takeIf{
        val source=it.source
        source.kind==record.kind&&source.active==record.active&&source.stateLabel==record.stateLabel&&source.optLong("start_wall")==start
    }?:run{
        preview?.let{body.removeView(it.view)}
        detailHeader(record)
    }
    val wash=header.wash
    val noteBar=recordNote(id).also{it.view.visibility=View.GONE}
    header.view.put(noteBar.view,gap=7)
    val star=header.star
    database({(id in store.stars()) to store.note(id)}){(initial,note)->
        noteBar.bind(note)
        var marked=initial
        fun draw(){
            noteBar.view.visibility=if(marked)View.VISIBLE else View.GONE
            star.bind(marked)
            star.visibility=View.VISIBLE
            star.contentDescription=if(marked)"取消收藏" else "收藏记录"
        }
        draw()
        star.press {
            database({
                val error=runCatching{retention.toggle(id)}.exceptionOrNull()
                (id in store.stars()) to error
            }){(saved,error)->
                marked=saved
                homeCache.favorite(id,saved)
                draw()
                if(error!=null)fail(error)
            }
        }
    }
    val end=record.optLong("end_wall").takeIf{it>0}
        ?:lastSample?.getOrNull(13)?.toLong()?.takeIf{it>0}?:start+record.elapsed

    val sheet=body.put(box()).apply{setPadding(dp(16),0,dp(16),dp(10))}
    fun LinearLayout.pair(shade:Int=surface)=put(box(true).apply{
        if(shade!=surface)background=round(shade,12)
    })
    fun LinearLayout.metric(mark:SummaryMark,name:String):SummaryMetric {
        val plug=mark==SummaryMark.PLUG
        val cell=put(box(),-2,0,if(plug)1.14f else 1f).apply{setPadding(dp(12),dp(7),dp(4),dp(6))}
        val label=text(name,11,muted)
        cell.row {
            put(SummaryIcon(this@summary,mark,accent),14,14)
            put(Space(app),1,5)
            put(label,16)
        }
        return SummaryMetric(label,cell.put(summaryNumber(17,minimum=if(plug)7 else 9),23,gap=1))
    }
    val sensors=if(record.active)sheet.pair() else null
    val voltage=sensors?.metric(SummaryMark.VOLTAGE,"")
    val temp=sensors?.metric(SummaryMark.TEMPERATURE,"电池温度")?.value
    val electrical=if(record.active){sheet.line();sheet.pair()}else null
    val current=electrical?.metric(SummaryMark.CURRENT,"电流")?.value
    val power=electrical?.metric(SummaryMark.POWER,"实时功率")?.value

    val protocol=if(!charge)null else if(record.active){
        val strip=sheet.pair(wash).apply{setPadding(dp(12),0,dp(12),0)}
        strip.put(SummaryIcon(this,SummaryMark.PLUG,accent),16,16)
        strip.put(text("  充电协议",12,ink,true),37,-2)
        strip.put(summaryNumber(15,Gravity.END),37,0,1f)
    }else{
        val row=sheet.pair(wash)
        val name=row.metric(SummaryMark.PLUG,"充电协议").value
        val cells=record.optInt("cell_count")
        val finalVoltage=row.metric(SummaryMark.VOLTAGE,"最终电压").value
        finalVoltage.measurement(finalVoltageMv(cells,lastSample)?.let{"$it mV"}?:"—",ink,"mV")
        val integral=row.metric(SummaryMark.INTEGRAL,"电流积分").value
        val length=record.elapsed
        val key="$id:$start:$length:$cells"
        val source="acol.charge-integral.cache"
        fun showIntegral(result:JSONObject){
            val field=if(result.has("displayMah"))"displayMah" else "mah"
            integral.measurement(result.num(field,0," mAh"),ink,"mAh")
        }
        database({
            // Refresh pre-compensation dual-cell entries once, in place.
            store.cached(id,source,key)?.let{JSONObject(it)}?.takeIf{cells!=2||it.has("displayMah")}
        }){cached->
            if(cached!=null)showIntegral(cached)
            else request("charge_integral $id $start $length"){result->
                showIntegral(result)
                database({store.cache(id,source,key,result.toString())}){}
            }
        }
        name
    }
    val estimates=if(!charge&&record.active)sheet.pair(if(dark)color("101A20") else color("F4F7FA")) else null
    val energy=estimates?.metric(SummaryMark.ENERGY,"估算剩余能量")?.value
    val screen=estimates?.metric(SummaryMark.SCREEN,"估算亮屏时长")?.value
    body.line()

    var average=Double.NaN
    val estimateRefresh=EstimateRefresh()
    val whRefresh=LiveWhRefresh()
    fun update(r:JSONObject,pkt:JSONObject?){
        // The detail page is rebuilt with the final sample when recording stops.
        if(r.active!=record.active)return
        val status=pkt?.optJSONObject("status")
        val live=status?.optJSONObject("reading")
        val profile=status?.optBoolean("highDesignCapacity",high)?:high
        val values=RecordSummaryValues(r,live,samples,profile)
        val elapsed=if(r.active&&live!=null)maxOf(r.elapsed,live.optLong("elapsed")-r.getLong("start_elapsed")) else r.elapsed
        header.bind(values,elapsed,live!=null,profile,end)
        protocol?.measurement(values.protocol,if(values.protocol=="—")muted else accent,"W")
        voltage?.let { (label,value) ->
            label.update(if(values.separateCells)"电芯 1 / 2 电压" else "电池电压")
            value.measurement(values.voltageText,ink,"V")
        }
        fun unit(v:Double,n:Int,u:String)=if(v.isFinite())v.f(n)+" "+u else "—"
        temp?.measurement(unit(values.temperature,1,"℃"),ink,"℃")
        if(!r.active||live==null)return
        val ma=live.optDouble("displayCurrent",live.optDouble("current")*(if(values.cells==2)2 else 1))
        if(charge)current?.measurement(unit(ma/1000,2,"A"),signColor(ma),"A")
        else current?.measurement(unit(ma,0,"mA"),signColor(ma),"mA")
        power?.measurement(live.num("power",2," W"),signColor(live.optDouble("power")),"W")
        if(energy==null||screen==null)return
        average=pkt.optJSONArray("drainSummary")?.optJSONObject(0)?.optDouble("avgPower")?:average
        val canEstimate=values.cells>0&&live.optDouble("rm")>=0&&live.optDouble("voltage")>0&&
            (!game||(live.optBoolean("onlineKnown",true)&&!live.optBoolean("online",true)))
        val updateWh=whRefresh.due(android.os.SystemClock.elapsedRealtime(),id,if(canEstimate)1 else 0,profile)
        val updateRuntime=estimateRefresh.due(id,live.optLong("elapsed"),elapsed,canEstimate,profile)
        if(updateWh||updateRuntime){
            val estimate=DischargeEstimate(live,profile,average,canEstimate)
            if(updateWh)bindEstimateEnergy(energy,estimate.wh)
            if(updateRuntime)bindEstimateRuntime(screen,estimate)
        }
    }
    update(record,null)
    return ::update
}

private fun Design.signColor(value:Double)=when{value>0->mint;value<0->danger;else->ink}

/** The three columns share the same reading order for percentage and capacity. */
private fun Design.recordOverview(parent:LinearLayout,record:JSONObject,wash:Int,accent:Int):(RecordSummaryValues,Long,Boolean,Boolean,Long)->Unit {
    val panel=parent.put(box()).apply{
        background=round(wash,16)
        setPadding(dp(8),dp(12),dp(8),dp(8))
    }
    val columns=panel.put(box(true).apply{isBaselineAligned=false})
    val showEnergy=record.kind!="charge"
    val headings=listOf("初始电量",if(record.active)"当前电量" else "结束电量","电量变化")
    val fields=headings.mapIndexed { index,title->
        if(index==1)columns.put(text("→",18,muted).apply{gravity=Gravity.CENTER},26,20,gap=21).apply{
            (layoutParams as LinearLayout.LayoutParams).gravity=Gravity.TOP
        }
        if(index==2){
            columns.put(Space(app),1,9)
            columns.put(View(app).apply{setBackgroundColor(muted);alpha=.22f},if(showEnergy)64 else 49,1)
            columns.put(Space(app),1,10)
        }
        val block=columns.put(box(),-2,0,1f).apply{
            (layoutParams as LinearLayout.LayoutParams).gravity=Gravity.TOP
        }
        block.put(text(title,11,muted,true).apply{gravity=Gravity.CENTER},16)
        val pct=block.put(OverviewNumber(this@recordOverview,25),36).apply{
            if(index==2)translationY=-this@recordOverview.dp(1).toFloat()
        }
        val mah=block.put(OverviewNumber(this@recordOverview,12),17)
        val wh=if(showEnergy)block.put(OverviewNumber(this@recordOverview,11),15) else null
        Triple(pct,mah,wh)
    }
    // Treat percentage, capacity, and energy as three independent rows.
    val numberRows=listOf(fields.map{it.first},fields.map{it.second},fields.mapNotNull{it.third}).filter{it.isNotEmpty()}
    val measure=TextPaint()
    fun alignOverviewNumbers(){
        for(row in numberRows){
            if(row.any{it.width<=0||it.height<=0})continue
            val first=row.first()
            val preferred=first.preferredTextSize
            measure.set(first.paint)
            measure.textSize=preferred
            val scale=row.minOf { view->
                val available=(view.width-view.totalPaddingLeft-view.totalPaddingRight).coerceAtLeast(1)
                val needed=Layout.getDesiredWidth(view.text,measure)
                if(needed<=available)1f else (available-1).coerceAtLeast(1)/needed
            }
            val shared=preferred*scale
            row.forEach{if(it.textSize!=shared)it.setTextSize(TypedValue.COMPLEX_UNIT_PX,shared)}
            val top=first.referenceDigitTop()
            row.forEach{it.alignDigitTop(top)}
        }
    }
    columns.addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_->alignOverviewNumbers() }
    val inset=panel.put(box()).apply{setPadding(dp(6),0,dp(6),0)}
    val scale=inset.put(RecordLevelStrip(this,wash,record.kind=="charge"),14,gap=6)
    val time=inset.put(box(true),22,gap=4)
    val start=record.getLong("start_wall")
    val from=start.stamp("yyyy/MM/dd HH:mm")
    fun finish(end:Long):String{
        val to=end.stamp("yyyy/MM/dd HH:mm")
        return when{
            from.take(10)==to.take(10)->to.takeLast(5)
            from.take(4)==to.take(4)->to.drop(5)
            else->to
        }
    }
    time.put(SummaryIcon(this,SummaryMark.TIME,muted),14,14)
    time.put(Space(app),1,5)
    val interval=time.put(summaryNumber(11),22,0,1f).apply{setTextColor(muted)}
    time.put(Space(app),1,5)
    val length=time.put(summaryNumber(12,Gravity.END),22,80)
    val whRefresh=LiveWhRefresh()
    val recordId=record.optLong("id")
    return {values,elapsed,ready,profile,end->
        val levels=values.levels
        val capacities=values.capacities
        val levelTone=signColor(levels.change?.toDouble()?:0.0)
        val capacityTone=signColor(capacities.change?.toDouble()?:0.0)
        val energy=values.energyTenths
        val energyTone=signColor(energy?.change?.toDouble()?:0.0)
        val energyAvailability=(if(energy?.first!=null)1 else 0)+(if(energy?.last!=null)2 else 0)
        val updateWh=energy!=null&&(!record.active||whRefresh.due(android.os.SystemClock.elapsedRealtime(),recordId,energyAvailability+(if(ready)4 else 0),profile))
        fields.forEachIndexed { i,(pct,mah,wh)->
            pct.measurement(levels.display(i,"%"),if(i==2)levelTone else ink,"%")
            mah.measurement(capacities.display(i," mAh"),if(i==2)capacityTone else muted,"mAh")
            if(updateWh)wh?.measurement(energy.display(i," Wh"),if(i==2)energyTone else muted,"Wh")
        }
        alignOverviewNumbers()
        scale.bind(levels,if(levels.change==null||levels.change==0)accent else levelTone)
        val until=when{!record.active&&end>0->finish(end);ready->"现在";else->"正在读取"}
        interval.update("$from  →  $until")
        length.update(duration(elapsed))
    }
}
