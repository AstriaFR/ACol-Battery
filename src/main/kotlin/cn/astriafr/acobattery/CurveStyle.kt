package cn.astriafr.acobattery

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import android.widget.LinearLayout
import org.json.JSONObject

internal data class CurveStyle(val opacityPercent:Int=70,val widthPercent:Int=100){
    val alpha=(255*opacityPercent+50)/100
    fun widthScale(performance:Boolean=false)=(widthPercent/100f)*(if(performance).8f else 1f)
    fun applyTo(pen:Paint,unit:Float,performance:Boolean=false){
        pen.alpha=alpha
        pen.strokeWidth=unit*.72f*widthScale(performance)
    }
    fun encode()=JSONObject().put("opacityPercent",opacityPercent).put("widthPercent",widthPercent).toString()
    companion object{
        const val KEY="battery_curves.style.v2"
        val opacityRange=40..100 step 5
        val widthRange=50..150 step 5
        fun decode(raw:String?):CurveStyle{
            val defaults=CurveStyle()
            val json=raw?.let{runCatching{JSONObject(it)}.getOrNull()}?:return defaults
            fun percent(key:String,range:IntProgression,fallback:Int):Int{
                val value=json.optInt(key,fallback)
                if(value !in range.first..range.last)return fallback
                return range.first+(value-range.first+range.step/2)/range.step*range.step
            }
            return CurveStyle(percent("opacityPercent",opacityRange,defaults.opacityPercent),
                percent("widthPercent",widthRange,defaults.widthPercent))
        }
    }
}

internal fun Front.curveStyleControls(controls:LinearLayout){
    var draft=curveStyle
    fun save(){
        // Snapshot both values before queuing the write on the serial database worker.
        val style=draft
        database({saveCurveStyle(style)}){}
    }
    controls.space(10)
    val header=controls.row{heading("图表曲线样式")}
    val preview=controls.put(object:View(app){
        private val pen=Paint(Paint.ANTI_ALIAS_FLAG).apply{style=Paint.Style.STROKE;strokeCap=Paint.Cap.ROUND}
        private val path=Path()
        override fun onDraw(canvas:Canvas){
            val x=dp(10).toFloat()
            val w=width-2*x
            val h=height.toFloat()
            pen.color=hair;pen.strokeWidth=unit*.55f
            for(i in 1..3)canvas.drawLine(x,h*i/4,x+w,h*i/4,pen)
            pen.color=if(dark)color("70D6FF") else color("2457D6")
            draft.applyTo(pen,unit)
            path.rewind();path.moveTo(x,h*.72f)
            path.cubicTo(x+w*.28f,h*.73f,x+w*.32f,h*.18f,x+w*.62f,h*.36f)
            path.cubicTo(x+w*.8f,h*.46f,x+w*.84f,h*.16f,x+w,h*.18f)
            canvas.drawPath(path,pen)
            pen.color=mint
            draft.applyTo(pen,unit,performance=true)
            path.rewind();path.moveTo(x,h*.42f)
            path.lineTo(x+w*.24f,h*.28f);path.lineTo(x+w*.42f,h*.69f)
            path.lineTo(x+w*.66f,h*.55f);path.lineTo(x+w*.82f,h*.8f);path.lineTo(x+w,h*.63f)
            canvas.drawPath(path,pen)
        }
    }.apply{background=outline(if(dark)Color.BLACK else Color.WHITE,10,hair)},60,gap=8)

    val resetOpacity=percentSlider(controls,"曲线不透明度",draft.opacityPercent,CurveStyle.opacityRange,{
        draft=draft.copy(opacityPercent=it)
        preview.invalidate()
    }){save()}
    val resetWidth=percentSlider(controls,"曲线粗细",draft.widthPercent,CurveStyle.widthRange,{
        draft=draft.copy(widthPercent=it)
        preview.invalidate()
    }){save()}
    header.put(action("恢复默认",size=12){
        val defaults=CurveStyle()
        resetOpacity(defaults.opacityPercent);resetWidth(defaults.widthPercent);save()
    }.apply{contentDescription="恢复图表曲线默认样式"},32,82)
}
