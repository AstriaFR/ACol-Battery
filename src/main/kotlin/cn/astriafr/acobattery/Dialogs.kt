package cn.astriafr.acobattery

import android.animation.ValueAnimator
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.*
import android.widget.*
import org.json.JSONObject
import kotlin.math.*

private val Design.copyData:JSONObject get()=app.assets.open("frontend-help.json").bufferedReader().use{JSONObject(it.readText())}

internal fun Design.modal(card:LinearLayout,limit:Int=400):Dialog{
    val dialog=Dialog(app,android.R.style.Theme_Material_NoActionBar)
    val overlay=FrameLayout(app).apply{
        setBackgroundColor(if(dark)0xB0000000.toInt() else 0x5520354C)
        val edge=dp(15)
        setPadding(edge,edge,edge,edge)
        setOnApplyWindowInsetsListener{view,insets->
            val bars=insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            view.setPadding(edge+bars.left,edge+bars.top,edge+bars.right,edge+bars.bottom)
            insets
        }
        setOnClickListener{dialog.dismiss()}
    }
    card.isClickable=true
    card.background=outline(surface,16,hair)
    card.elevation=dp(7).toFloat()
    val bounds=app.windowManager.currentWindowMetrics
    val bars=bounds.windowInsets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
    val width=min(dp(limit),bounds.bounds.width()-bars.left-bars.right-dp(32))
    overlay.addView(card,FrameLayout.LayoutParams(width,-2,Gravity.CENTER))
    dialog.setContentView(overlay)
    dialog.window?.apply{
        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
        attributes=attributes.apply{blurBehindRadius=dp(7);windowAnimations=0}
        val light=WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        insetsController?.setSystemBarsAppearance(if(dark)0 else light,light)
    }
    dialog.setOnShowListener{
        if(ValueAnimator.areAnimatorsEnabled()){
            card.alpha=0f;card.scaleX=.97f;card.scaleY=.97f;card.translationY=dp(7).toFloat()
            card.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f).setDuration(165).setInterpolator(ease).start()
        }
    }
    return dialog
}

internal fun Design.prompt(title:String,description:String,actions:List<Pair<String,()->Unit>>,delaySeconds:Int=0,note:String=""){
    val card=box().apply{setPadding(dp(20),dp(20),dp(20),dp(20))}
    val dialog=modal(card)
    card.label(title,16,ink,true)
    if(description.isNotBlank()){
        val paragraph=text(description,13,muted).apply{setLineHeight(dp(23))}
        card.put(ScrollView(app).apply{
            addView(if(note.isBlank())paragraph else box().apply{
                put(paragraph)
                label(note,13,mint,gap=6)
            })
        },-2,-1,1f,gap=12)
    }
    card.space(18)
    card.row{
        gravity=Gravity.END or Gravity.CENTER_VERTICAL
        actions.forEachIndexed{i,(label,click)->
            if(i==1)put(Space(app),1,0,1f) else if(i>0)put(Space(app),1,8)
            var remaining=if(i==actions.lastIndex)delaySeconds else 0
            put(action(label){if(remaining==0&&dialog.isShowing){dialog.dismiss();click()}}.apply{
                if(remaining>0){
                    fun tick(){
                        isEnabled=remaining==0
                        alpha=if(isEnabled)1f else .5f
                        update(if(isEnabled)label else "$label ($remaining s)")
                        if(!isEnabled)postDelayed({if(dialog.isShowing){remaining--;tick()}},1000)
                    }
                    tick()
                }
                if(i==actions.lastIndex){
                    background=round(if(label=="删除"||label=="清理")danger else mint,10)
                    setTextColor(if(dark)Color.BLACK else Color.WHITE)
                }
            },42,-2)
        }
    }
    dialog.show()
}
internal fun Design.chooseCleanup(value:String,done:(Boolean)->Unit){
    prompt("自动删除百分比 $value%","清理已有记录？",listOf("取消" to {},"否" to {done(false)},"是" to {done(true)}))
}
internal fun Design.help(title:String,key:String)=prompt(title,copyData.getString(key),listOf("知道了" to {}))

internal fun Front.batteryExplanation(info:JSONObject){
    val copy=copyData
    val card=box().apply{setPadding(dp(20),dp(20),dp(20),dp(20))}
    val dialog=modal(card,440)
    val pager=object:FrameLayout(app){
        var onPage:(Int)->Unit={}
        var x0=0f;var y0=0f
        override fun dispatchTouchEvent(event:MotionEvent):Boolean{
            when(event.actionMasked){
                MotionEvent.ACTION_DOWN->{x0=event.x;y0=event.y}
                MotionEvent.ACTION_UP->{
                    val dx=event.x-x0
                    if(abs(dx)>dp(40)&&abs(dx)>abs(event.y-y0)*1.25f)onPage(if(dx<0)1 else 0)
                }
            }
            return super.dispatchTouchEvent(event)
        }
    }
    card.put(pager,-2,-1,1f)
    val pages=listOf(box(),box())
    val pagesScroll=pages.map{content->
        ScrollView(app).apply{isVerticalScrollBarEnabled=false;addView(content);pager.addView(this,-1,-2)}
    }
    pages[0].label("两个原始值怎么算？",16,ink,true)
    pages[0].label(copy.getString("health"),13,muted,gap=12).setLineHeight(dp(23))
    val table=pages[1]
    table.label("截止电压与补偿关系",16,ink,true)
    val content=table.put(box(),gap=12)
    val columns=listOf("cutoffMv","fccOffset","sohOffset")
    fun redraw(packet:JSONObject){
        content.removeAllViews()
        val rows=packet.coefficients()
        val voltage=packet.optDouble("compensationCutoffMv",packet.optDouble("cutoffMv"))
        val selected=rows.lastOrNull{it.optInt("cutoffMv")>0&&it.optInt("cutoffMv")<=voltage}
        if(rows.isEmpty())content.label(if(packet.length()==0)"正在读取补偿关系表…" else "未读到本机的补偿关系表。",13,muted)
        else{
            content.row{
                for((name,unit) in listOf("截止电压" to "mV","容量偏移" to "mAh","健康度偏移" to "%")){
                    val column=put(box(),50,0,1f).apply{gravity=Gravity.CENTER}
                    column.label(name,12,ink,true).gravity=Gravity.CENTER
                    column.label(unit,11,muted,gap=3).gravity=Gravity.CENTER
                }
            }
            for(row in rows){
                content.row{
                    if(row===selected)setBackgroundColor(hair)
                    for(key in columns){
                        val s=String.format(java.util.Locale.US,"%,d",row.getLong(key))
                        put(text(s,13).apply{gravity=Gravity.CENTER},37,0,1f)
                    }
                }
                content.line()
            }
        }
        content.label(copy.getString("relationship"),11,muted,gap=2).setLineHeight(dp(18))
    }
    redraw(info)
    fun JSONObject.tableKey()=optJSONArray("coefficients")?.toString().orEmpty()+"|"+optDouble("compensationCutoffMv",optDouble("cutoffMv"))
    var fingerprint=info.tableKey()
    explanationChanged={packet->
        val key=packet.tableKey()
        if(key!=fingerprint){fingerprint=key;redraw(packet)}
    }
    dialog.setOnDismissListener{explanationChanged=null}
    val footer=card.put(box(true),42,gap=18)
    fun arrow(glyph:String,idx:Int)=footer.put(buttonText(glyph,20,muted).apply{
        background=outline(surface,9,hair);gravity=Gravity.CENTER
        contentDescription=if(idx==0)"上一页" else "下一页"
        press{pager.onPage(idx)}
    },32,30)
    val back=arrow("‹",0)
    val count=footer.put(text("1 / 2",12,muted).apply{gravity=Gravity.CENTER},32,37)
    val next=arrow("›",1)
    footer.put(Space(app),1,0,1f)
    footer.put(action("知道了"){dialog.dismiss()}.apply{
        background=round(mint,10);setTextColor(if(dark)Color.BLACK else Color.WHITE)
    },42,72)
    var current=-1
    pager.onPage={index->
        if(index!=current){
            pagesScroll.forEachIndexed{i,view->
                view.visibility=if(index==i)View.VISIBLE else View.INVISIBLE
                view.importantForAccessibility=if(index==i)View.IMPORTANT_FOR_ACCESSIBILITY_AUTO else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
            val shown=pagesScroll[index];shown.scrollTo(0,0)
            if(current>=0)shown.slideIn(if(index==1)1 else -1,unit*7,135)
            count.update("${index+1} / 2")
            back.isEnabled=index!=0;back.alpha=if(index==0).34f else 1f
            next.isEnabled=index!=1;next.alpha=if(index==1).34f else 1f
            current=index
        }
    }
    pager.onPage(0)
    dialog.show()
}
