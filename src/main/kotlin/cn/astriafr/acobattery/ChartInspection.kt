package cn.astriafr.acobattery

import android.graphics.*
import java.util.Locale
import kotlin.math.*

/** Draw in the chart's own coordinates, including in the rotated full-screen host. */
internal class InspectionCard(private val ui:Design){
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
    private val guide=DashPathEffect(floatArrayOf(ui.unit*3,ui.unit*4),0f)
    private var lines=listOf<String>()
    private var w=0f
    private var step=0f
    private var textSize=0f
    private var anchorY=0f
    fun bind(value:List<String>,y:Float){
        lines=value;anchorY=y
    }
    fun render(canvas:Canvas,x:Float,top:Float,bottom:Float,width:Int){
        if(lines.isEmpty())return
        val u=ui.unit
        paint.color=ui.ink;paint.strokeWidth=u;paint.pathEffect=guide;paint.style=Paint.Style.STROKE
        canvas.drawLine(x,top,x,bottom,paint);paint.pathEffect=null
        val pad=11*u
        step=min(18*u,(bottom-2*pad)/lines.size)
        textSize=min(11.5f*u,step*.78f)
        paint.textSize=textSize
        w=min(width-8*u,lines.maxOf{paint.measureText(it)}+2*pad)
        val h=step*lines.size+pad*1.55f
        val start=if(x+w+15*u<width)x+12*u else x-w-12*u
        val left=start.coerceIn(4*u,max(4*u,width-w-4*u))
        val y=(anchorY-h*.8f).coerceIn(2*u,max(2*u,bottom-h))
        paint.style=Paint.Style.FILL;paint.color=ui.surface;paint.alpha=239
        canvas.drawRoundRect(left,y,left+w,y+h,9*u,9*u,paint)
        paint.color=if(ui.dark)color("34483A") else color("CAD6E3");paint.style=Paint.Style.STROKE;paint.strokeWidth=u*.8f
        canvas.drawRoundRect(left,y,left+w,y+h,9*u,9*u,paint)
        paint.color=ui.ink;paint.style=Paint.Style.FILL
        var baseline=y+pad*.77f+(step-paint.descent()-paint.ascent())/2
        for(line in lines){
            val available=w-2*pad
            val shown=if(paint.measureText(line)<=available)line else line.take(paint.breakText(line,true,max(0f,available-paint.measureText("…")),null))+"…"
            canvas.drawText(shown,left+pad,baseline,paint);baseline+=step
        }
    }
}
internal fun timerLabel(ms:Long,tenths:Boolean):String{
    val s=ms/1000
    val whole=if(s>=3600)String.format(Locale.US,"%d:%02d:%02d",s/3600,s/60%60,s%60) else String.format(Locale.US,"%d:%02d",s/60,s%60)
    return if(tenths)whole+"."+(ms/100%10) else whole
}

internal fun Curve.describe(row:DoubleArray):List<String> = buildList{
    val x=row[0].toLong()
    val fast=kind=="game"||kind=="charge"||kind=="performance"
    val battery=kind=="charge"||kind=="discharge"||kind=="game"
    val stamp=if(history)x else if(kind=="performance")wallTimes[x]?:startWall+x else if(battery&&row.size>13&&row[13].isFinite()&&row[13]>0)row[13].toLong() else if(startWall>0)startWall+x else 0L
    val flags=if(battery)row[6].toInt() else 0
    val quality=when{
        flags and 64!=0->" · 重启衔接"
        flags and 8!=0->" · 后台衔接"
        flags and (32 or 128 or 256 or 512 or ReadingRules.HALF_CHARGE_CURRENT).inv()!=0->" · 数据异常"
        else->""
    }
    if(stamp>0)add("时间  "+stamp.stamp(when{history->"yyyy/MM/dd HH:mm:ss.S";fast->"MM/dd HH:mm:ss.S";else->"MM/dd HH:mm:ss"}))
    if(!history)add("计时  "+timerLabel(x,fast)+quality)
    if(kind=="discharge"&&row[7].isFinite())add("区间  "+duration(row[7].toLong()))
    for(s in signals){
        if(s.key !in keys&&(!battery||s.key=="ram"))continue
        val v=row.getOrNull(s.index)?:Double.NaN
        fun value(n:Double,digits:Int)=if(n.isFinite())n.f(digits) else "缺失"
        when(s.key){
            "voltage"->{
                fun voltage(mv:Double)=if(mv.isFinite())(mv/1000).f(3)+"V" else "缺失"
                val pair=cellCount==2&&(row[8].isFinite()||row[9].isFinite())
                add((if(!pair&&cellCount==2&&v.isFinite())"电芯均压  " else "电压  ")+if(pair)voltage(row[8])+" / "+voltage(row[9]) else voltage(v))
            }
            "power","current"->{
                val title=when{
                    s.key=="power"->if(kind=="discharge")"平均功耗" else "实时功率"
                    kind=="charge"->"充电电流"
                    else->"电流"
                }
                val number=if(kind=="game")-v else v
                val display=if(kind=="game"&&number.isFinite()){
                    (when{number>0->"+";number<0->"−";else->""})+kotlin.math.abs(number).f(s.digits)
                }else value(number,s.digits)
                add("$title  "+display+" "+s.unit)
                if(kind=="discharge"&&s.key=="power")add("放电速率(估算)  "+if(energyWh>0&&v.isFinite())(-100*v/energyWh).f(2)+"%/h" else "缺失")
            }
            "fcc"->add("满充容量  "+(if(row.getOrNull(7)?.let{it>0}==true)"＞" else "")+value(v,0)+" mAh")
            "tailRm"->add("尾充剩余电量  "+value(v,0)+" mAh")
            "rm"->add("剩余容量  "+value(v,0))
            "energy"->add("剩余能量  "+value(v,if(v<2)2 else 1)+" Wh")
            else->add(s.name+"  "+value(v,s.digits)+" "+s.unit)
        }
    }
    inspectionApp(row)?.let{add(it)}
}
