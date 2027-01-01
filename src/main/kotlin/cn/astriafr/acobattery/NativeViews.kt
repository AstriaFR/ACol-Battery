package cn.astriafr.acobattery

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.graphics.drawable.*
import android.view.*
import android.view.animation.PathInterpolator
import android.widget.*
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.*

internal val ease=PathInterpolator(.2f,.75f,.25f,1f)
private val palette=java.util.concurrent.ConcurrentHashMap<String,Int>()
private val formats=java.util.concurrent.ConcurrentHashMap<String,DateTimeFormatter>()
internal fun color(hex:String)=palette.getOrPut(hex){Color.parseColor("#$hex")}
internal fun Long.stamp(pattern:String="MM/dd  HH:mm")=Instant.ofEpochMilli(this).atZone(ZoneId.systemDefault()).format(formats.getOrPut(pattern){DateTimeFormatter.ofPattern(pattern)})
internal fun Double.f(n:Int=0)=if(isFinite())String.format(Locale.US,"%.${n}f",this) else "—"
internal fun JSONObject.num(key:String,n:Int=0,suffix:String="")=optDouble(key).let { if(it.isFinite()) it.f(n)+suffix else "—" }
internal fun JSONObject.str(key:String)=if(isNull(key))"—" else optString(key).ifBlank{"—"}
internal fun duration(ms:Long):String {
    val sec=(ms.coerceAtLeast(0)+500)/1000
    return when {
        sec>=3600 -> "${sec/3600}小时${sec/60%60}分"
        sec>=60 -> "${sec/60}分${sec%60}秒"
        else -> "${sec}秒"
    }
}
internal fun TextView.update(value:String){if(text!=value)text=value}
internal fun View.press(action:()->Unit) {
    isClickable=true;isFocusable=true
    setOnClickListener { action() }
    val anim=android.animation.StateListAnimator()
    for(down in listOf(true,false)){
        val scale=if(down).97f else 1f
        val set=android.animation.AnimatorSet()
        set.playTogether(android.animation.ObjectAnimator.ofFloat(this,"scaleX",scale),android.animation.ObjectAnimator.ofFloat(this,"scaleY",scale))
        set.duration=85;set.interpolator=PathInterpolator(0f,0f,.58f,1f)
        anim.addState(if(down)intArrayOf(android.R.attr.state_pressed) else intArrayOf(),set)
    }
    stateListAnimator=anim
}
internal val travel=PathInterpolator(.22f,1f,.36f,1f)
internal fun View.slideIn(direction:Int,distance:Float,millis:Long){
    animate().cancel()
    if(!ValueAnimator.areAnimatorsEnabled()){alpha=1f;translationX=0f;return}
    translationX=direction*distance;alpha=.35f
    animate().translationX(0f).alpha(1f).setDuration(millis).setInterpolator(travel).start()
}

internal fun FrameLayout.swap(next:View,direction:Int,tab:Boolean,unit:Float){
    val old=if(childCount>0)getChildAt(childCount-1) else null
    for(i in childCount-1 downTo 0){
        val child=getChildAt(i)
        child.animate().cancel()
        if(child!==old)removeViewAt(i)
    }
    if(old==null||direction==0||!ValueAnimator.areAnimatorsEnabled()||width==0){
        removeAllViews();addView(next);return
    }
    val duration=if(tab)195L else if(direction>0)245L else 220L
    old.importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    old.animate().translationX(-direction*unit*if(tab)23 else 40).alpha(0f)
        .setDuration(duration*2/3).setInterpolator(ease).withEndAction{removeView(old)}.start()
    addView(next)
    next.translationX=direction*unit*if(tab)29 else 54
    next.alpha=if(tab).45f else .22f
    next.animate().alpha(1f).translationX(0f).setDuration(duration).setInterpolator(travel)
        .withEndAction{if(old.parent===this)removeView(old)}.start()
}

// Keep the whole keypad idle during entry. Only a key that is pressed needs an animator.
private class KeypadKey(context:Context):TextView(context){
    override fun setPressed(pressed:Boolean){
        if(pressed==isPressed)return
        super.setPressed(pressed)
        val scale=if(pressed).97f else 1f
        animate().scaleX(scale).scaleY(scale).setDuration(85).setInterpolator(feedback).start()
    }
    companion object{private val feedback=PathInterpolator(0f,0f,.58f,1f)}
}

internal open class Design(val app:MainActivity) {
    var dark=app.launchDark()
    val paper get()=color(if(dark)"000000" else "F6F8FB")
    val surface get()=color(if(dark)"070A08" else "FFFFFF")
    val ink get()=color(if(dark)"E8F1EA" else "182638")
    val muted get()=color(if(dark)"9AAC9F" else "607185")
    val mint get()=color(if(dark)"75DFA4" else "078267")
    val homeBlue get()=mint
    val homeBlueWash get()=color(if(dark)"102329" else "EAF5F5")
    val homeBlueBorder get()=color(if(dark)"264049" else "D1E7E7")
    val tint get()=color(if(dark)"0D2016" else "EAF7F2")
    val danger get()=color(if(dark)"FF817A" else "C4443F")
    val hair get()=color(if(dark)"1B2920" else "E1E7EF")
    // Scale phones to 360 layout units and center the reading column on larger screens.
    var unit=app.resources.displayMetrics.density
        private set
    var gutter=0
        private set
    fun measureWindow(){
        val metrics=app.resources.displayMetrics
        val width=app.windowManager.currentWindowMetrics.bounds.width()
        unit=if(width<600*metrics.density)width/360f else metrics.density
        gutter=maxOf(0,(width-dp(480))/2)
    }
    fun px(n:Float)=(unit*n).roundToInt()
    fun dp(n:Int)=px(n.toFloat())
    fun TextView.cssSize(n:Float)=setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,unit*n)
    fun round(fill:Int,r:Int=20)=GradientDrawable().apply { setColor(fill);cornerRadius=dp(r).toFloat() }
    fun outline(fill:Int,r:Int,stroke:Int)=round(fill,r).apply {setStroke(app.resources.displayMetrics.density.toInt().coerceAtLeast(1),stroke)}
    fun box(row:Boolean=false)=LinearLayout(app).apply {
        orientation=if(row)LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        gravity=if(row)Gravity.CENTER_VERTICAL else Gravity.START
    }
    fun <T:View> LinearLayout.put(v:T,h:Int=-2,w:Int=-1,weight:Float=0f,gap:Int=0):T {
        addView(v,LinearLayout.LayoutParams(if(w>0)dp(w) else w,if(h>0)dp(h) else h,weight).apply { topMargin=dp(gap) })
        return v
    }
    fun LinearLayout.space(n:Int=12){put(Space(app),n)}
    fun text(s:String,size:Int=15,c:Int=ink,bold:Boolean=false)=TextView(app).styled(s,size,c,bold)
    private fun TextView.styled(s:String,size:Int,c:Int,bold:Boolean)=apply {
        text=s;cssSize(size.toFloat());setTextColor(c);fontFeatureSettings="tnum"
        typeface=Typeface.create(Typeface.SANS_SERIF,if(bold)500 else 400,false)
        includeFontPadding=false;setLineSpacing(dp(2).toFloat(),1f)
        gravity=Gravity.CENTER_VERTICAL
        if(size>=24)letterSpacing=-.025f
    }
    fun LinearLayout.label(s:String,size:Int=15,c:Int=ink,bold:Boolean=false,gap:Int=0)=put(text(s,size,c,bold),gap=gap)
    fun LinearLayout.line()=put(View(app).apply {setBackgroundColor(hair)},1)
    fun LinearLayout.card(pad:Int=15,fill:Int=surface,build:LinearLayout.()->Unit):LinearLayout {
        val card=box().apply { background=outline(fill,15,hair);setPadding(dp(pad),dp(pad),dp(pad),dp(pad)) }
        put(card,gap=10);card.build();return card
    }
    fun LinearLayout.row(build:LinearLayout.()->Unit)=put(box(true).apply(build))
    fun buttonText(s:String,size:Int,c:Int=ink,bold:Boolean=false)=ButtonText.fit(text(s,size,c,bold))
    fun action(title:String,selected:Boolean=false,size:Int=14,click:()->Unit)=buttonText(title,size,mint,true).apply {
        gravity=Gravity.CENTER
        setPadding(dp(10),dp(5),dp(10),dp(5))
        minHeight=dp(36);background=outline(if(selected)tint else surface,10,if(dark)color("28563A") else color("C7E8DC"));press(click)
    }
    fun dangerButton(title:String,action:()->Unit)=action(title,click=action).apply{
        setTextColor(danger);background=outline(surface,10,hair)
    }
    fun LinearLayout.buttons(labels:List<String>,selected:Int=-1,choose:(Int)->Unit){
        val bar=box(true)
        labels.forEachIndexed { index,title ->
            if(index!=0)bar.put(Space(app),1,6)
            bar.put(action(title,index==selected){choose(index)}.apply { setPadding(dp(3),dp(6),dp(3),dp(6)) },-2,0,1f)
        }
        put(bar,gap=10)
    }
    fun LinearLayout.item(name:String,value:String="",accent:Int=ink,click:(()->Unit)?=null):TextView {
        val bar=box(true).apply { minimumHeight=dp(41);setPadding(0,dp(7),0,dp(7)) }
        bar.put(text(name,15,if(click!=null)accent else muted),-2,0,1f)
        val t=bar.put(text(value,15,accent,true).apply { gravity=Gravity.END or Gravity.CENTER_VERTICAL; maxWidth=(app.resources.displayMetrics.widthPixels*.48f).toInt() },-2,-2)
        if(click!=null){bar.put(text("  ›",21,muted),-2,-2);bar.press(click)}
        put(bar)
        return t
    }
    fun switchView(checked:Boolean)=FrameLayout(app).apply {
        background=round(if(checked)mint else color(if(dark)"324037" else "CBD6D0"),12)
        val thumb=View(app).apply {background=round(Color.WHITE,9);elevation=dp(1).toFloat()}
        addView(thumb,FrameLayout.LayoutParams(dp(18),dp(18),Gravity.CENTER_VERTICAL or Gravity.START).apply{
            marginStart=dp(if(checked)21 else 3)
        })
    }
    fun LinearLayout.heading(name:String,section:Boolean=false,info:(()->Unit)?=null){
        val title=box(true)
        val label=if(section)buttonText(name,16,mint,true).apply{isAccessibilityHeading=true}
            else buttonText(name,15,ink,true)
        title.put(label,-2,-2)
        if(info!=null){
            title.put(Space(app),1,6)
            title.put(InfoIcon(this@Design).apply{
                contentDescription=name+"说明";press(info)
            },18,18)
        }
        put(title,-2,0,1f)
    }
    fun LinearLayout.customize(enabled:Boolean=true,click:()->Unit){
        put(action("自定义",size=11,click=click).apply {
            isEnabled=enabled
            if(!enabled)alpha=.45f
            setPadding(0,0,0,0);minHeight=0;background=outline(surface,8,if(dark)hair else color("BFE9DB"))
        },25,51)
        put(Space(app),1,8)
    }
    fun LinearLayout.toggle(name:String,checked:Boolean,custom:(()->Unit)?=null,info:(()->Unit)?=null,enabled:Boolean=true,
                            beforeSwitch:(LinearLayout.()->Unit)?=null,change:(Boolean)->Unit){
        val bar=box(true)
        bar.heading(name,info=info)
        if(custom!=null)bar.customize(click=custom)
        beforeSwitch?.invoke(bar)
        bar.put(switchView(checked),24,42).alpha=if(enabled)1f else .45f
        bar.isEnabled=enabled
        if(enabled)bar.press{change(!checked)}
        bar.accessibilityDelegate=object:View.AccessibilityDelegate(){
            @Suppress("DEPRECATION")
            override fun onInitializeAccessibilityNodeInfo(host:View,node:android.view.accessibility.AccessibilityNodeInfo){
                super.onInitializeAccessibilityNodeInfo(host,node)
                node.className=Switch::class.java.name;node.isCheckable=true;node.isChecked=checked
            }
        }
        put(bar,37)
    }
    fun confirm(title:String,message:String="",done:()->Unit) {
        prompt(title,message,listOf("取消" to {},(if(title.contains("删除"))"删除" else "确认") to done))
    }
    fun message(s:String)=Toast.makeText(app,s,Toast.LENGTH_LONG).show()
    fun input(title:String,value:String,reset:(()->Unit)?=null,unitLabel:String="",range:String="",digits:Int=2,signed:Boolean=false,resetOnEmpty:Boolean=false,done:(String)->Unit) {
        val sheet=android.app.Dialog(app,if(dark)android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar)
        val host=box()
        host.setPadding(dp(15),dp(14),dp(15),dp(26))
        host.background=round(surface).apply {val r=dp(18).toFloat();cornerRadii=floatArrayOf(r,r,r,r,0f,0f,0f,0f)}
        val error=text("",11,danger).apply{visibility=View.GONE}
        var draft=value;var fresh=true
        fun padKey(label:String,size:Int,color:Int,bold:Boolean=false)=KeypadKey(app).styled(label,size,color,bold).apply{
            maxLines=1
            gravity=Gravity.CENTER
        }
        host.label(title,14,ink,true)
        host.space(6)
        host.row{
            fun key(name:String,w:Int,c:Int,click:()->Unit){
                put(padKey(name,12,c,true).apply{
                    background=if(name=="确认")round(mint,10) else outline(surface,10,hair)
                    isFocusable=true
                    setOnClickListener{click()}
                },32,w)
            }
            if(reset!=null)key("恢复默认",70,mint){sheet.dismiss();reset()}
            put(text(range,10,muted).apply{gravity=Gravity.END or Gravity.CENTER_VERTICAL;setPadding(0,0,dp(8),0)},-2,0,1f)
            key("取消",46,ink){sheet.dismiss()}
            put(Space(app),1,8)
            key("确认",46,surface){
                runCatching {
                    if(draft.isBlank()&&resetOnEmpty&&reset!=null)reset()
                    else {require(draft.toDoubleOrNull()?.isFinite()==true);done(draft)}
                    sheet.dismiss()
                }.onFailure {error.update(if(draft.toDoubleOrNull()==null)"请输入完整数值。" else "数值无效");error.visibility=View.VISIBLE}
            }
        }
        val result=text(draft.ifBlank{"—"},29,ink,true).apply{gravity=Gravity.END or Gravity.CENTER_VERTICAL}
        host.space(12)
        host.row{
            background=outline(tint,10,if(dark)hair else color("C7E8DC"))
            put(result,61,0,1f);put(text("  $unitLabel",12,muted),-2,-2);put(Space(app),1,13)
        }
        host.put(error,gap=6)
        host.space(4)
        val keys=listOf("−","清空","⌫","1","2","3","4","5","6","7","8","9","00","0",".")
        keys.chunked(3).forEachIndexed{index,row->
            host.space(6)
            host.row{
                // All keys share a fixed height. Skip the extra baseline pass on weighted children.
                isBaselineAligned=false
                row.forEachIndexed{i,label->
                    if(i>0)put(Space(app),1,6)
                    val button=padKey(label,if(label=="清空")13 else 21,ink).apply{
                        background=outline(if(index==0)paper else surface,9,hair)
                    }
                    val enabled=!(label=="−"&&!signed||label=="."&&digits==0)
                    button.isFocusable=enabled
                    if(!enabled)button.alpha=.25f
                    else button.setOnClickListener {
                        error.visibility=View.GONE
                        when(label){
                            "清空"->draft=""
                            "⌫"->draft=draft.dropLast(1)
                            "−"->draft=if(fresh)"-" else if(draft.startsWith("-"))draft.drop(1) else "-$draft"
                            "."->if(fresh)draft="0." else if('.' !in draft)draft+=if(draft==""||draft=="-")"0." else "."
                            else->{
                                if(fresh)draft=""
                                for(c in label)if(draft.length<8&&('.' !in draft||draft.substringAfter('.').length<digits))draft+=c
                            }
                        }
                        fresh=false;result.update(draft.ifBlank{"—"})
                    }
                    put(button,44,0,1f)
                }
            }
        }
        showKeypad(sheet,host)
    }
}

// Hand drawn at 24dp. No dependency on platform glyphs or emoji fonts.
internal class NavMark(context:Context,val idInBar:Int):View(context) {
    var tone=0
        set(value){field=value;invalidate()}
    private val pen=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.STROKE;strokeWidth=1.85f;strokeCap=Paint.Cap.ROUND;strokeJoin=Paint.Join.ROUND }
    override fun onDraw(c:Canvas) {
        c.save();val size=if(idInBar in 5..6)minOf(width,height)*.5f else minOf(width,height).toFloat()
        c.translate((width-size)/2,(height-size)/2);c.scale(size/24f,size/24f);pen.color=tone
        when(idInBar){
            0->c.drawPath(Path().apply {
                moveTo(4f,10.7f);lineTo(12f,4f);lineTo(20f,10.7f);lineTo(20f,20f)
                lineTo(14f,20f);lineTo(14f,14.4f);lineTo(10f,14.4f);lineTo(10f,20f);lineTo(4f,20f);close()
            },pen)
            1->{c.drawLine(5f,6.5f,19f,6.5f,pen);c.drawLine(5f,12f,19f,12f,pen);c.drawLine(5f,17.5f,14f,17.5f,pen)}
            2->{pen.strokeWidth=1.8f;c.drawCircle(12f,12f,4f,pen);repeat(8){c.drawLine(12f,2f,12f,4f,pen);c.rotate(45f,12f,12f)}}
            5,6->{
                c.translate(12f,12f);c.scale(1.5f,1.5f);c.translate(-12f,-12f)
                if(idInBar==6)c.rotate(180f,12f,12f)
                c.drawLine(7f,14.5f,12f,9.5f,pen);c.drawLine(12f,9.5f,17f,14.5f,pen)
            }
            8->{pen.strokeWidth=1.8f;c.drawPath(moonPath,pen)}
            4->c.drawPath(Path().apply{moveTo(4f,5f);lineTo(20f,5f);lineTo(13.5f,12.5f);lineTo(13.5f,19f);lineTo(10.5f,17.5f);lineTo(10.5f,12.5f);close()},pen)
            else->for(i in 0..1){val y=7f+i*10;val x=if(i==1)9f else 15f;c.drawLine(4f,y,x-2,y,pen);c.drawCircle(x,y,2f,pen);c.drawLine(x+2,y,20f,y,pen)}
        }
        c.restore()
    }
}
