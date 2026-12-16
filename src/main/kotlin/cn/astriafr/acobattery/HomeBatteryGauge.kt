package cn.astriafr.acobattery

import android.graphics.*
import android.view.View
import java.util.Locale
import kotlin.math.*

internal val Design.homeCoral get()=color(if(dark)"F1A397" else "B65B50")

internal enum class HomePowerState(val label:String,val mintBackground:Boolean=false){
    CHARGING("充电中",true),FULL("已充满",true),DISCHARGING("放电中"),
    CONNECTED("已连接",true),IDLE("未充电"),UNKNOWN("");

    val powerLabel get()=when(this){
        CHARGING,FULL,CONNECTED->"功率"
        DISCHARGING,IDLE,UNKNOWN->"功耗"
    }

    companion object {
        fun from(current:Double,connected:Boolean?,full:Boolean)=when{
            connected==true&&full->FULL
            current>0->CHARGING
            current<0->DISCHARGING
            connected==true->CONNECTED
            connected==false->IDLE
            else->UNKNOWN
        }
    }
}

/** Only the arc and its readings redraw on a new battery level. */
internal class HomeBatteryGauge(private val ui:Design):View(ui.app){
    private val ink=Paint(Paint.ANTI_ALIAS_FLAG).apply{
        color=ui.ink
        typeface=Typeface.create(Typeface.SANS_SERIF,500,false)
        fontFeatureSettings="tnum"
    }
    private val arc=Paint(Paint.ANTI_ALIAS_FLAG).apply{
        style=Paint.Style.STROKE;strokeWidth=8f;strokeCap=Paint.Cap.ROUND
    }
    private val track=color(if(ui.dark)"233D32" else "D5EBE3")
    private val neutralTrack=color(if(ui.dark)"23363A" else "DFECEC")
    private val teal=LinearGradient(12f,96f,105f,25f,color(if(ui.dark)"57CCBC" else "147E77"),
        color(if(ui.dark)"7BE4CC" else "27B59B"),Shader.TileMode.CLAMP)
    private val green=LinearGradient(12f,96f,105f,25f,ui.mint,
        color(if(ui.dark)"66E590" else "16C67A"),Shader.TileMode.CLAMP)
    private var percent="—"
    private var capacity="—"
    private var status=HomePowerState.UNKNOWN
    private var level=Double.NaN

    fun bind(pct:Double,rm:Double,state:HomePowerState){
        val value=pct.takeIf{it in 0.0..100.0}?.roundToInt()?.toString()?:"—"
        val remaining=if(rm.isFinite()&&rm>=0)String.format(Locale.US,"%,d mAh",rm.toLong()) else "—"
        if(value==percent&&remaining==capacity&&state==status)return
        percent=value;capacity=remaining;status=state
        level=if(value=="—")Double.NaN else pct
        contentDescription="剩余电量 "+percent+(if(level.isFinite())"%" else "")+"，"+capacity+"，"+status.label
        invalidate()
    }

    override fun onDraw(c:Canvas){
        val size=min(width,height).toFloat()
        c.save()
        c.translate((width-size)/2,(height-size)/2+size*.03f)
        c.scale(size/124f,size/124f)
        arc.color=if(status.mintBackground)track else neutralTrack
        c.drawArc(7f,5f,117f,115f,120f,300f,false,arc)
        if(level>0){
            val sweep=3f*level.toFloat()
            arc.shader=if(status.mintBackground)green else teal
            c.drawArc(7f,5f,117f,115f,120f,sweep,false,arc)
            arc.shader=null
            val angle=Math.toRadians(120.0+sweep)
            ink.color=ui.surface
            c.drawCircle(62f+55f*cos(angle).toFloat(),60f+55f*sin(angle).toFloat(),1.8f,ink)
        }
        ink.color=ui.ink;ink.textAlign=Paint.Align.LEFT
        ink.textSize=16f
        val suffix=if(level.isFinite())ink.measureText("%")+2 else 0f
        ink.textSize=if(percent.length>=3)35f else 40f
        val w=ink.measureText(percent)
        val x=62f-(w+suffix)/2
        c.drawText(percent,x,64f,ink)
        if(suffix>0){
            ink.textSize=16f
            c.drawText("%",x+w+2f,63f,ink)
        }
        ink.textAlign=Paint.Align.CENTER;ink.color=ui.muted;ink.textSize=11.5f
        if(ink.measureText(capacity)>81f)ink.textSize*=81f/ink.measureText(capacity)
        c.drawText(capacity,62f,81f,ink)
        c.restore()
    }
}
