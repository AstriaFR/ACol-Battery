package cn.astriafr.acobattery

import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.*
import org.json.JSONObject
import kotlin.math.roundToInt

/** The summary stays attached while watch packets update only changed fields. */
internal fun Front.summary(record:JSONObject,high:Boolean):(JSONObject,JSONObject?)->Unit {
    val id=record.getLong("id")
    val start=record.getLong("start_wall")
    val end=record.optLong("end_wall").takeIf{it>0}?:start+record.elapsed
    val charge=record.kind=="charge"
    val game=record.kind=="game"
    val accent=when{game->color("528AB8");charge->mint;else->color(if(dark)"E49B92" else "B75F57")}
    val wash=when{game->color(if(dark)"121E29" else "F1F6FA");charge->tint;else->color(if(dark)"221615" else "FAF3F3")}
    val neutral=if(dark)hair else color("F6F7F9")
    val top=body.put(box().apply{
        setPadding(dp(16),dp(12),dp(16),dp(8))
        background=GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,intArrayOf(wash,surface))
    })
    val noteBar=recordNote(id).also{it.view.visibility=View.GONE}
    top.row {
        put(text(" ‹  返回",13,muted,true).apply{press{back()}},32,55)
        put(View(app).apply{background=round(accent,2)},18,4)
        put(text("  "+record.title+"记录",20,ink,true),-2,0,1f)
        val star=put(FavoriteIcon(this@summary),32,32)
        database({(id in store.stars()) to store.note(id)}){(initial,note)->
            noteBar.bind(note)
            var marked=initial
            fun draw(){
                noteBar.view.visibility=if(marked)View.VISIBLE else View.GONE
                star.bind(marked)
                star.contentDescription=if(marked)"取消收藏" else "收藏记录"
            }
            draw()
            star.press {
                database({
                    val error=runCatching{retention.toggle(id)}.exceptionOrNull()
                    (id in store.stars()) to error
                }){(saved,error)->
                    marked=saved
                    draw()
                    if(error!=null)fail(error)
                }
            }
        }
        put(Space(app),1,8)
        put(text(record.stateLabel,10,if(record.active)accent else muted,true).apply{
            background=round(if(record.active)wash else neutral,8)
            gravity=Gravity.CENTER;setPadding(dp(7),0,dp(7),0)
        },24,-2)
    }
    top.space(10)
    top.row {
        background=round(wash,10)
        for(i in 0..1){
            val block=box().apply{setPadding(dp(10),dp(8),0,dp(8))}
            block.label(if(i==0)"●  开始时间" else "○  结束时间",9,muted)
            block.label(if(i==1&&record.active)"记录中" else (if(i==0)start else end).stamp("yyyy/MM/dd HH:mm"),11,ink,true,4)
            put(block,49,0,1f)
        }
    }
    top.put(noteBar.view,gap=6)
    val sheet=body.put(box()).apply{setPadding(dp(16),dp(4),dp(16),dp(11))}
    val fields=mutableMapOf<String,TextView>()
    fun block(fill:Int,vararg names:String){
        if(fields.isNotEmpty())sheet.space(6)
        sheet.row {
            background=round(fill,11)
            for(name in names){
                val cell=box().apply {setPadding(dp(8),dp(9),dp(6),dp(9))}
                val size=if(!record.active&&name!="记录时长")22 else 18
                fields[name]=cell.put(text("—",size,ink,true).apply {
                    setSingleLine()
                    setAutoSizeTextTypeUniformWithConfiguration(10,size,1,TypedValue.COMPLEX_UNIT_SP)
                },27)
                cell.label(name,9,muted,gap=7)
                put(cell,-2,0,1f)
            }
        }
    }
    if(record.active){
        block(wash,"电量","剩余容量","电流")
        val readings=mutableListOf<String>()
        if(record.optInt("cell_count")==2)readings.addAll(listOf("电芯 1","电芯 2")) else readings.add("电压")
        readings.add("温度")
        if(charge)readings.add("功率")
        block(color(if(dark)"101C26" else "EFF5FA"),*readings.toTypedArray())
        if(!charge)block(neutral,"实时功率","估算剩余能量","估算亮屏时长")
    }else block(wash,"结束电量","容量变化","记录时长")
    val meta=sheet.label("",11,muted,gap=6)
    if(charge&&!record.active){
        val integral=meta
        val length=record.elapsed
        val key="$id:$start:$length:"+record.optInt("cell_count")
        database({
            val source="acol.charge-integral.cache"
            store.cached(id,source,key)?.let {JSONObject(it)}?:api("charge_integral $id $start $length").also {store.cache(id,source,key,it.toString())}
        }){result->
            if(!result.isNull("mah")){
                val line=android.text.SpannableStringBuilder(integral.text)
                line.append("    电流积分："+result.num("mah",0,"mAh"))
                integral.text=line
            }
        }
    }
    body.line()
    var average=Double.NaN
    fun update(r:JSONObject,pkt:JSONObject?){
        val status=pkt?.optJSONObject("status")
        val reading=status?.optJSONObject("reading")?:JSONObject()
        val cells=reading.optInt("cellCount",r.optInt("cell_count"))
        val rm=reading.optDouble("rm",r.optDouble("rm_end"))
        val delta=rm-r.optDouble("rm_start")
        val change=if(delta.isFinite())(if(delta>0)"+" else "")+String.format(java.util.Locale.US,"%,.0f",delta) else "—"
        fun field(key:String,value:String,tone:Int=ink){
            fields[key]?.let{it.update(value);if(it.currentTextColor!=tone)it.setTextColor(tone)}
        }
        field("结束电量",r.num("pct_end",0,"%"))
        field("记录时长",duration(r.elapsed))
        field("容量变化",change,if(delta>0)mint else danger)
        val prefix=if(r.active)(if(status==null)"正在读取" else "实时")+" · "+duration(maxOf(r.elapsed,reading.optLong("elapsed")-r.optLong("start_elapsed"))) else r.stateLabel
        val header=android.text.SpannableStringBuilder("$prefix    ")
        val pos=header.length
        header.append(r.num("rm_start")+" → "+rm.f())
        header.setSpan(android.text.style.ForegroundColorSpan(if(delta>0)mint else danger),pos,header.length,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if(r.active)header.append("    容量变化 $change")
        if(meta.text.toString()!=header.toString())meta.text=header
        if(!r.active)return
        field("电量",if(reading.isNull("pct"))r.num("pct_end",0,"%") else reading.num("pct",0,"%"))
        field("剩余容量",rm.f())
        fun unit(v:Double,n:Int,u:String)=if(v.isFinite())v.f(n)+" "+u else "—"
        val ma=reading.optDouble("displayCurrent",reading.optDouble("current")*(if(cells==2)2 else 1))
        field("电流",if(charge)unit(ma/1000,2,"A") else unit(ma,0,"mA"),if(ma>0)mint else danger)
        field("电芯 1",unit(reading.optDouble("cell1")/1000,3,"V"))
        field("电芯 2",unit(reading.optDouble("cell2")/1000,3,"V"))
        field("电压",unit(reading.optDouble("voltage")/1000,3,"V"))
        field("温度",reading.num("temp",1," ℃"))
        field(if(charge)"功率" else "实时功率",reading.num("power",2," W"),if(reading.optDouble("power")>0)mint else danger)
        average=pkt?.optJSONArray("drainSummary")?.optJSONObject(0)?.optDouble("avgPower")?:average
        val canEstimate=cells>0&&(!game||(reading.optBoolean("onlineKnown",true)&&!reading.optBoolean("online",true)))
        val wh=if(canEstimate)ReadingRules.energy(reading.optDouble("rm"),reading.optDouble("voltage"),status?.optBoolean("highDesignCapacity",high)?:high) else Double.NaN
        field("估算剩余能量",unit(wh,if(wh<2)2 else 1,"Wh"))
        val minutes=if(average>0&&wh.isFinite())(wh/average*60).roundToInt() else -1
        field("估算亮屏时长",when{minutes<0->"—";minutes==0&&wh>0->"少于 1 分钟";minutes<60->"$minutes 分钟";else->duration(minutes*60000L)})
    }
    update(record,null)
    return ::update
}
