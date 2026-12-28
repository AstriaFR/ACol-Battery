package cn.astriafr.acobattery

import android.graphics.*
import android.graphics.drawable.ColorDrawable
import android.view.*
import android.widget.*
import android.text.TextUtils
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToLong

// Clip the actual drawable too. A square launcher icon may have no mask of its own.
internal class UsageIcon(val ui:Design,private val radius:Int):ImageView(ui.app){
    private val mask=Path()
    var cloneBadge=false
    private val badge by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply{strokeJoin=Paint.Join.ROUND} }
    init{
        scaleType=ScaleType.CENTER_CROP
        background=ui.round(color(if(ui.dark)"101813" else "EEF3F8"),radius)
    }
    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int){
        super.onSizeChanged(w,h,oldw,oldh)
        val corner=ui.dp(radius).toFloat()
        mask.rewind();mask.addRoundRect(0f,0f,w.toFloat(),h.toFloat(),corner,corner,Path.Direction.CW)
    }
    override fun onDraw(canvas:Canvas){
        canvas.save();canvas.clipPath(mask);super.onDraw(canvas);canvas.restore()
        if(!cloneBadge)return
        // Draw over the icon at display size, leaving the cached PNG untouched.
        val s=minOf(width,height)/40f
        canvas.save()
        canvas.translate(width-8f*s,height-8f*s)
        canvas.scale(s,s)
        badge.style=Paint.Style.FILL
        badge.color=ui.surface
        canvas.drawCircle(0f,0f,8f,badge)
        badge.color=color("087D65")
        canvas.drawCircle(0f,0f,7f,badge)
        badge.color=Color.WHITE
        badge.style=Paint.Style.STROKE
        badge.strokeWidth=1.2f
        canvas.drawRoundRect(-1.5f,-1.5f,3.6f,3.6f,1f,1f,badge)
        canvas.drawLine(-3.7f,-3.7f,1.4f,-3.7f,badge)
        canvas.drawLine(-3.7f,-3.7f,-3.7f,1.4f,badge)
        canvas.restore()
    }
}
internal fun Design.iconFallback(pkg:String,label:String):Bitmap{
    val n=dp(40)
    val out=Bitmap.createBitmap(n,n,Bitmap.Config.ARGB_8888)
    val canvas=Canvas(out)
    val p=Paint(Paint.ANTI_ALIAS_FLAG).apply{color=if(dark)color("ADC2B3") else color("75879A")}
    if(pkg=="__screenoff__"||pkg=="__other__"){
        val size=dp(23).toFloat()
        canvas.translate((n-size)/2,(n-size)/2);canvas.scale(size/24,size/24)
        p.style=Paint.Style.STROKE;p.strokeWidth=1.7f;p.strokeJoin=Paint.Join.ROUND
        if(pkg=="__screenoff__"){
            canvas.drawPath(moonPath,p)
        }else for(i in 0..1)for(j in 0..1)canvas.drawRect(5.5f+i*9,5.5f+j*9,9.5f+i*9,9.5f+j*9,p)
    }else{
        val glyph=if(label.isEmpty())"?" else label.substring(0,label.offsetByCodePoints(0,1))
        p.textSize=dp(16).toFloat();p.typeface=Typeface.DEFAULT_BOLD;p.textAlign=Paint.Align.CENTER
        canvas.drawText(glyph,n*.5f,(n-p.ascent()-p.descent())*.5f,p)
    }
    return out
}
internal fun Front.usageTip(anchor:View,label:String){
    dismissUsage()
    val tip=text(label,11,ink).apply{
        setPadding(dp(11),dp(8),dp(11),dp(8));background=outline(surface,10,hair)
        setLineHeight(dp(17));measure(0,0)
    }
    val coords=IntArray(2)
    anchor.getLocationInWindow(coords)
    val popup=PopupWindow(tip,-2,-2,false).apply{
        animationStyle=0
        enterTransition=null
        exitTransition=null
        elevation=dp(3).toFloat();isOutsideTouchable=true;setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    }
    usagePopup=popup
    popup.setOnDismissListener{if(usagePopup===popup)usagePopup=null}
    val x=coords[0]+anchor.width/2-tip.measuredWidth-dp(12)
    popup.showAtLocation(anchor,Gravity.TOP or Gravity.LEFT,maxOf(dp(8),x),maxOf(dp(8),coords[1]-tip.measuredHeight))
    tip.postDelayed({popup.dismiss()},3500)
}
internal fun capacityTip(row:JSONObject):String{
    val mah=row.optDouble("mah")
    val ms=row.optLong("mahMs")
    if(!mah.isFinite()||ms<=0)return "暂无 mAh 统计"
    return String.format(Locale.US,"%,d mAh\n平均 %,d mA",mah.roundToLong(),(mah*3600000/ms).roundToLong())
}
internal fun ratio(value:Double,total:Double):String=
    if(total>0)(value*100/total).f(1).removeSuffix(".0")+"%" else "—"

internal fun Front.appUsageRow(a:JSONObject,sum:Double,energyWh:Double,game:Boolean):LinearLayout{
    val small=app.windowManager.currentWindowMetrics.bounds.width()<=dp(380)
    val size=if(small)40 else 44
    val row=box(true).apply{setPadding(0,dp(11),0,dp(11))}
    val pkg=a.optString("pkg")
    val label=a.optString("label").takeUnless{it.isBlank()||it=="null"}?:pkg
    val icon=row.put(UsageIcon(this,if(small)11 else 13),size,size)
    appIcon(pkg,icon,label)
    row.put(Space(app),1,13)
    val info=row.put(box(),-2,0,1f)
    val heading=info.put(box(true))
    val share=ratio(a.energy(),sum)
    val title=heading.put(text(label,if(small)14 else 15,ink,true).apply{
        setSingleLine();ellipsize=TextUtils.TruncateAt.END
    },-2,0,1f)
    val percent=heading.put(text(share,10,mint,true),-2,-2)
    bindAppName(title,pkg,label)
    // Keep the percentage next to short names, and reserve its width even for very long names.
    heading.addOnLayoutChangeListener{_,_,_,_,_,_,_,_,_->
        val w=title.paint.measureText(title.text.toString())
        percent.translationX=minOf(0f,w+dp(7)-title.width)
    }
    title.addTextChangedListener(object:android.text.TextWatcher{
        override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int){}
        override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int){
            percent.translationX=minOf(0f,title.paint.measureText(s.toString())+dp(7)-title.width)
        }
        override fun afterTextChanged(s:android.text.Editable?){}
    })
    title.setPadding(0,0,dp(7),0)
    val meta=buildString{
        append(rounded(a.optLong("ms")))
        val watts=a.optDouble("avgPower")
        if(watts.isFinite()){
            append("  平均").append(watts.f(2)).append("W")
            if(energyWh>0)append("  约").append((100*watts/energyWh).f(1)).append("%/h")
        }
        if(game&&a.optDouble("avgFps").isFinite()){
            append(if(watts.isFinite())"  " else "  平均")
            append(a.num("avgFps",1,"FPS"))
        }
    }
    info.label(meta,11,muted,gap=3).apply{setLineHeight(dp(15));breakStrategy=android.text.Layout.BREAK_STRATEGY_SIMPLE}
    row.put(Space(app),1,13)
    val wh=if(a.optDouble("energyMwh").isFinite()&&a.optLong("energyMs")>0)(a.energy()/1000).f(1) else "—"
    val amount=row.put(box(true),-1,-2)
    amount.minimumWidth=dp(if(small)64 else 70)
    amount.gravity=Gravity.END or Gravity.CENTER_VERTICAL
    amount.put(text(wh,if(small)18 else 20,ink,true).apply{letterSpacing=-.02f},-2,-2)
    amount.put(Space(app),1,3)
    amount.put(text("Wh",10,muted).apply{translationY=dp(3).toFloat()},-2,-2)
    amount.contentDescription="$wh Wh，$share，长按查看 mAh 统计"
    amount.setOnLongClickListener{usageTip(it,capacityTip(a));true}
    return row
}
