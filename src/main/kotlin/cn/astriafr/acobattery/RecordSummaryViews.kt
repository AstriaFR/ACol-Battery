package cn.astriafr.acobattery

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.TextView
import kotlin.math.roundToInt

/** Align numbers to the same layout units as the rest of the page, including on narrow windows. */
internal fun Design.summaryNumber(size:Int,align:Int=Gravity.START,minimum:Int=9)=text("—",size,ink,true).apply {
    gravity=align or Gravity.CENTER_VERTICAL
    maxLines=1
    setAutoSizeTextTypeUniformWithConfiguration(dp(minimum),dp(size),1,TypedValue.COMPLEX_UNIT_PX)
}

/** Align visible digits; a sign or the smaller percent suffix must not shift them. */
internal class OverviewNumber(ui:Design,size:Int):TextView(ui.app) {
    val preferredTextSize=ui.dp(size).toFloat()
    private val digitBounds=Rect()
    private var targetDigitTop:Int?=null

    init {
        text="—"
        setTextColor(ui.ink)
        setTextSize(TypedValue.COMPLEX_UNIT_PX,preferredTextSize)
        fontFeatureSettings="tnum"
        typeface=Typeface.create(Typeface.SANS_SERIF,500,false)
        includeFontPadding=false
        if(size>=24)letterSpacing=-.025f
        gravity=Gravity.CENTER
        maxLines=1
    }

    private fun digitTop():Int? {
        val value=text.toString()
        var top:Int?=null
        for(i in value.indices)if(value[i] in '0'..'9'){
            paint.getTextBounds(value,i,i+1,digitBounds)
            top=minOf(top?:digitBounds.top,digitBounds.top)
        }
        return top
    }

    fun referenceDigitTop():Int {
        val font=paint.fontMetrics
        return ((height-font.ascent-font.descent)/2f).roundToInt()+(digitTop()?:font.ascent.roundToInt())
    }

    fun alignDigitTop(top:Int){
        if(targetDigitTop!=top){targetDigitTop=top;invalidate()}
    }

    override fun onDraw(canvas:Canvas){
        val actual=baseline
        val digits=digitTop()
        if(actual<0||digits==null){super.onDraw(canvas);return}
        val shift=(targetDigitTop?:referenceDigitTop())-digits-actual
        val saved=canvas.save()
        canvas.translate(0f,shift.toFloat())
        super.onDraw(canvas)
        canvas.restoreToCount(saved)
    }
}

internal fun TextView.measurement(value:String,tone:Int,unit:String=""){
    if(currentTextColor!=tone)setTextColor(tone)
    if(text.toString()==value)return
    text=if(unit.isEmpty()||!value.endsWith(unit))value else SpannableString(value).apply{
        setSpan(RelativeSizeSpan(if(unit=="%").58f else .78f),length-unit.length,length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
}

internal fun Design.bindEstimateEnergy(energy:TextView,wh:Double){
    energy.measurement(if(wh.isFinite())wh.f(1)+" Wh" else "—",ink,"Wh")
}

internal fun Design.bindEstimateRuntime(screen:TextView,estimate:DischargeEstimate){
    val wh=estimate.wh
    val minutes=estimate.minutes
    screen.update(when{
        minutes<0->"—"
        minutes==0&&wh>0->"少于 1 分钟"
        minutes<60->"$minutes 分钟"
        else->duration(minutes*60000L)
    })
}

/** The pale portion is the common charge. Only the interval between the two readings is saturated. */
internal class RecordLevelStrip(private val ui:Design,private val fill:Int,private val charge:Boolean):View(ui.app){
    private val pen=Paint(Paint.ANTI_ALIAS_FLAG).apply{strokeCap=Paint.Cap.ROUND}
    private var levels=RecordRange(null,null)
    private var tone=ui.muted
    fun bind(levels:RecordRange,color:Int){
        if(this.levels.first==levels.first&&this.levels.last==levels.last&&tone==color)return
        this.levels=levels;tone=color
        invalidate()
    }
    override fun onDraw(canvas:Canvas){
        val u=ui.unit
        val y=height/2f
        val left=5*u
        val right=width-left
        fun x(pct:Int)=left+(right-left)*levels.stripPercent(pct,charge)/100
        pen.color=ui.muted;pen.alpha=if(ui.dark)52 else 32;pen.strokeWidth=4*u
        canvas.drawLine(left,y,right,y,pen)
        val first=levels.first
        val last=levels.last
        val a=first?.let(::x)
        val b=last?.let(::x)
        pen.color=tone
        if(first!=null&&last!=null){
            pen.alpha=if(ui.dark)95 else 68
            canvas.drawLine(x(0),y,x(minOf(first,last)),y,pen)
            pen.color=tone
            canvas.drawLine(x(first),y,x(last),y,pen)
        }
        if(a!=null){
            canvas.drawCircle(a,y,4*u,pen)
            pen.color=fill;canvas.drawCircle(a,y,2.4f*u,pen)
        }
        if(b!=null){
            pen.color=fill;canvas.drawCircle(b,y,5*u,pen)
            pen.color=tone;canvas.drawCircle(b,y,3.6f*u,pen)
        }
    }
}

/** Monoline marks drawn once per field, independent of the system emoji font. */
internal enum class SummaryMark { TIME, VOLTAGE, TEMPERATURE, CURRENT, POWER, ENERGY, SCREEN, PLUG, INTEGRAL }
internal class SummaryIcon(ui:Design,mark:SummaryMark,tone:Int):View(ui.app){
    fun tint(tone:Int){
        if(pen.color!=tone){pen.color=tone;invalidate()}
    }
    private val pen=Paint(Paint.ANTI_ALIAS_FLAG).apply{
        color=tone;strokeWidth=1.6f;style=Paint.Style.STROKE
        strokeCap=Paint.Cap.ROUND;strokeJoin=Paint.Join.ROUND
    }
    private val path=Path().apply{
        when(mark){
            SummaryMark.TIME->{
                addCircle(10f,10f,8f,Path.Direction.CW)
                moveTo(10f,5.5f);lineTo(10f,10f);lineTo(13.5f,12f)
            }
            SummaryMark.VOLTAGE->{
                addRoundRect(1.5f,4f,18.5f,16f,3f,3f,Path.Direction.CW)
                moveTo(6.5f,7f);lineTo(10f,13f);lineTo(13.5f,7f)
            }
            SummaryMark.TEMPERATURE->{
                moveTo(7.5f,10.5f);lineTo(7.5f,4f);cubicTo(7.5f,.6f,12.5f,.6f,12.5f,4f)
                lineTo(12.5f,10.5f);arcTo(5.7f,9.7f,14.3f,18.3f,-54f,288f,false);close()
                moveTo(10f,8f);lineTo(10f,14.5f)
            }
            SummaryMark.CURRENT->{
                moveTo(1f,10f);lineTo(5f,10f);lineTo(8f,3f);lineTo(12f,17f);lineTo(15f,10f);lineTo(19f,10f)
            }
            SummaryMark.POWER->{
                moveTo(11.5f,1.5f);lineTo(3f,11f);lineTo(9f,11f);lineTo(8f,18.5f)
                lineTo(17f,8.5f);lineTo(11f,8.5f);close()
            }
            SummaryMark.ENERGY->{
                addRoundRect(1f,5f,16.3f,15f,2f,2f,Path.Direction.CW)
                moveTo(19f,8.5f);lineTo(19f,11.5f)
                moveTo(4f,8f);lineTo(4f,12f);moveTo(7f,8f);lineTo(7f,12f)
            }
            SummaryMark.SCREEN->{
                addRoundRect(2f,3f,18f,14f,2.4f,2.4f,Path.Direction.CW)
                moveTo(10f,14f);lineTo(10f,17f);moveTo(6f,17f);lineTo(14f,17f)
            }
            SummaryMark.PLUG->{
                moveTo(7f,2f);lineTo(7f,6f);moveTo(13f,2f);lineTo(13f,6f)
                moveTo(3f,6f);lineTo(17f,6f);moveTo(5f,6f);lineTo(5f,10f)
                cubicTo(5f,16.5f,15f,16.5f,15f,10f);lineTo(15f,6f);moveTo(10f,15f);lineTo(10f,18f)
            }
            SummaryMark.INTEGRAL->{
                moveTo(2f,3f);lineTo(2f,17f);lineTo(18f,17f)
                moveTo(5f,12f);cubicTo(9f,12f,8f,5f,12f,5f);lineTo(17f,5f)
                moveTo(10f,11f);lineTo(10f,14f);moveTo(14f,8f);lineTo(14f,14f)
            }
        }
    }
    override fun onDraw(canvas:Canvas){
        canvas.save();canvas.scale(width/20f,height/20f);canvas.drawPath(path,pen);canvas.restore()
    }
}
