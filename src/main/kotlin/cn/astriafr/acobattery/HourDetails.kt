package cn.astriafr.acobattery

import android.graphics.Rect
import android.text.TextUtils
import android.view.*
import android.widget.*

internal data class HourLine(val label:String,val value:String,val rank:Int=-1,val pkg:String="")
internal fun hourLabel(i:Int)=i.toString().padStart(2,'0')+":00—"+(i+1).toString().padStart(2,'0')+":00"

// Keep a single view in the activity's frame for the entire scrub. Changing hours
// never starts a window transition or redirects the pointer that owns the gesture.
internal class HourDetails(val ui:Front,val graph:Bars):FrameLayout(ui.app){
    private val card=ui.box()
    private val title=ui.text("",12,ui.ink,true)
    private val list=ui.box()
    private val scroller=ScrollView(context)
    private val items=mutableListOf<Pair<TextView,TextView>>()
    private val hit=Rect()
    init{
        val frame=ui.app.contentFrame
        val point=IntArray(2)
        graph.getLocationInWindow(point)
        val origin=IntArray(2)
        frame.getLocationInWindow(origin)
        val top=point[1]-origin[1]-frame.paddingTop
        val left=point[0]-origin[0]-frame.paddingLeft
        val width=minOf(ui.dp(232),graph.width)
        val room=frame.height-frame.paddingTop-frame.paddingBottom
        val limit=minOf(ui.dp(230),room/3)
        val above=top>ui.dp(100)
        val maxHeight=if(above)minOf(limit,top-ui.dp(6)) else limit
        val base=if(above)top else minOf(room-ui.dp(6),top+graph.height+maxHeight)
        card.background=ui.outline(ui.surface,11,ui.hair)
        card.elevation=ui.dp(6).toFloat()
        card.isClickable=true
        card.setPadding(ui.dp(12),ui.dp(10),ui.dp(12),ui.dp(10))
        with(ui){
            card.put(title,18)
            scroller.addView(list)
            card.put(scroller,-2,-1,1f,gap=5)
        }
        // The bottom edge stays fixed as the number of apps changes.
        addView(card,LayoutParams(width,-2,Gravity.LEFT or Gravity.BOTTOM).apply{
            leftMargin=left+(graph.width-ui.dp(22)-width)/2
            bottomMargin=room-base
            topMargin=maxOf(0,base-maxHeight)
        })
    }
    fun bind(hour:Int,rows:List<HourLine>,empty:String){
        title.update(hourLabel(hour))
        val count=maxOf(1,rows.size)
        with(ui){
            while(items.size<count){
                val row=list.put(box(true),24)
                val name=row.put(text("",12).apply{setSingleLine();ellipsize=TextUtils.TruncateAt.END},-1,0,1f)
                row.put(Space(app),1,10)
                val value=row.put(text("",12,ink,true),-1,-2)
                items+=name to value
            }
            items.forEachIndexed{i,(name,value)->
                val row=list.getChildAt(i)
                row.visibility=if(i<count)VISIBLE else GONE
                if(i>=count)return@forEachIndexed
                val item=rows.getOrNull(i)
                val tone=when{item==null->muted;item.rank in 0..2->rankColor(item.rank);else->ink}
                bindAppName(name,item?.pkg.orEmpty(),item?.label?:empty);name.setTextColor(tone)
                value.update(item?.value.orEmpty());value.setTextColor(tone)
            }
        }
        scroller.scrollTo(0,0)
    }
    override fun dispatchTouchEvent(event:MotionEvent):Boolean{
        if(event.actionMasked==MotionEvent.ACTION_DOWN){
            card.getHitRect(hit)
            if(!hit.contains(event.x.toInt(),event.y.toInt())){
                graph.getGlobalVisibleRect(hit)
                if(!hit.contains(event.rawX.toInt(),event.rawY.toInt()))ui.dismissUsage()
                return false
            }
        }
        return super.dispatchTouchEvent(event)
    }
}

internal fun Front.hourPopup(graph:Bars,hour:Int,rows:List<HourLine>,empty:String){
    if(!foreground||!graph.isAttachedToWindow||graph.picked!=hour)return
    val tip=hourDetails?.takeIf{it.graph===graph}?:run{
        dismissUsage()
        HourDetails(this,graph).also{
            graph.detailOpen=true
            hourDetails=it
            app.contentFrame.addView(it,-1,-1)
        }
    }
    tip.bind(hour,rows,empty)
}
