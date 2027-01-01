package cn.astriafr.acobattery

import android.graphics.Canvas
import android.graphics.Paint
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout

private class EventDot(private val ui:Design,private val tone:Int,private val first:Boolean):View(ui.app){
    private val pen=Paint(Paint.ANTI_ALIAS_FLAG)
    var last=true
        set(value){field=value;invalidate()}
    override fun onDraw(canvas:Canvas){
        val x=width/2f
        val y=ui.dp(18).toFloat()
        pen.color=ui.hair
        pen.strokeWidth=ui.unit
        if(!first)canvas.drawLine(x,0f,x,y,pen)
        if(!last)canvas.drawLine(x,y,x,height.toFloat(),pen)
        pen.color=ui.surface
        canvas.drawCircle(x,y,6*ui.unit,pen)
        pen.color=tone
        pen.alpha=38
        canvas.drawCircle(x,y,6*ui.unit,pen)
        pen.alpha=255
        canvas.drawCircle(x,y,3.2f*ui.unit,pen)
    }
}

private class TimelineRow(val run:ChargeEventRun,val dot:EventDot,val refresh:()->Unit)

private fun Front.eventRow(parent:LinearLayout,item:ChargeEventText,previous:EventDot?):TimelineRow{
    val run=ChargeEventRun(item)
    val tone=when(item.tone){
        EventTone.CONTROL->mint
        EventTone.HEAT->color(if(dark)"F5BD78" else "AA570B")
        EventTone.PROTECTION->danger
        EventTone.RECOVERY->color(if(dark)"8EBFFF" else "3465B8")
        EventTone.EXIT->muted
    }
    previous?.last=false
    val dot=EventDot(this,tone,previous==null)
    var refresh:()->Unit={}
    parent.row {
        gravity=Gravity.TOP
        put(text(item.time,11,muted,true).apply{gravity=Gravity.CENTER_VERTICAL or Gravity.END},36,50)
        put(dot,-1,26)
        put(box().apply{
            setPadding(0,dp(8),0,dp(9))
            val head=put(box())
            val title=head.put(box(true))
            title.put(text(item.title,13,ink,true),20,0,1f)
            val value=title.put(text(item.value,13,tone,true),20,-2)
            value.visibility=if(item.value.isEmpty())View.GONE else View.VISIBLE
            val detail=head.label(item.detail,11,muted,gap=2)
            detail.visibility=if(item.detail.isEmpty())View.GONE else View.VISIBLE
            if(item.thermalCut!=null){
                val children=put(box()).apply{visibility=View.GONE}
                var rendered=0
                var pending=false
                fun renderChildren(){
                    if(!run.expanded||pending)return
                    val end=minOf(rendered+16,run.items.size)
                    while(rendered<end){
                        val child=run.items[rendered++]
                        children.put(text("",11,muted).apply{
                            val compact=child.compactLine()
                            text=android.text.SpannableString(compact).apply{
                                setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD),0,child.time.length,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                                if(child.value.isNotEmpty())setSpan(android.text.style.ForegroundColorSpan(tone),length-child.value.length,length,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            }
                            maxLines=1
                            setHorizontallyScrolling(false)
                            setAutoSizeTextTypeUniformWithConfiguration(px(8f),px(11f),1,android.util.TypedValue.COMPLEX_UNIT_PX)
                            gravity=Gravity.CENTER_VERTICAL
                        },20,gap=2)
                    }
                    if(rendered<run.items.size){
                        pending=true
                        afterPageFrame{pending=false;renderChildren()}
                    }
                }
                refresh={
                    if(run.items.size>1){
                        val summary=run.header()
                        value.update(summary.value)
                        value.visibility=if(summary.value.isEmpty())View.GONE else View.VISIBLE
                        detail.update(summary.detail)
                        detail.visibility=View.VISIBLE
                        if(!head.isClickable){
                            head.isFocusable=true
                            head.setOnClickListener{run.toggle();refresh()}
                        }
                        children.visibility=if(run.expanded)View.VISIBLE else View.GONE
                        if(run.expanded)renderChildren() else if(rendered>0){
                            children.removeAllViews()
                            rendered=0
                        }
                    }
                }
            }
        },-2,0,1f)
    }
    return TimelineRow(run,dot,refresh)
}

/** The detail scroll owns the entire timeline. A live watch only appends new events. */
internal fun Front.chargeEventList(id:Long):(Long)->Unit {
    val block=body.put(box()).apply{
        visibility=View.GONE
        setPadding(dp(16),dp(10),dp(16),dp(4))
        line()
        space(8)
    }
    val header=block.put(box(true))
    header.put(text("充电事件",15,ink,true).apply{isAccessibilityHeading=true},36,-2)
    header.put(View(app),1,7)
    val count=header.put(text("",11,mint,true).apply{
        background=round(tint,7);gravity=Gravity.CENTER
        setPadding(dp(7),0,dp(7),0)
    },21,-2)
    var tail:TimelineRow?=null
    var total=0
    var cursor=0L
    var loaded=-1L
    var wanted=-1L
    var loading=false
    fun load(){
        if(loading)return
        loading=true
        val requested=wanted
        val after=cursor
        read({runCatching{
            val packet=api("charge_events $id $after")
            val events=packet.getJSONArray("events").objects().map{it.getLong("seq") to chargeEventText(it)}
            Triple(packet.optLong("chargeEventRevision"),packet.optBoolean("more"),events)
        }}){result->
            val (revision,more,events)=result.getOrElse{loading=false;loaded=requested;return@read}
            var offset=0
            fun append(){
                // Spread long histories across frames without interrupting the enclosing scroll.
                val end=minOf(offset+16,events.size)
                while(offset<end){
                    val (seq,item)=events[offset++]
                    if(seq<=cursor)continue
                    val row=tail
                    if(row!=null&&row.run.append(item))row.refresh()
                    else tail=eventRow(block,item,row?.dot)
                    total++
                    cursor=seq
                }
                if(total>0){
                    count.update("$total 条")
                    block.visibility=View.VISIBLE
                }
                if(offset<events.size){afterPageFrame(::append);return}
                loaded=revision
                loading=false
                if(more&&cursor>after||wanted!=requested&&wanted>loaded)load()
            }
            append()
        }
    }
    load()
    return {revision->
        wanted=revision
        if(revision>=0&&revision!=loaded)load()
    }
}
