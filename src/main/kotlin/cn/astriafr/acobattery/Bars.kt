package cn.astriafr.acobattery

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.*
import android.view.*
import android.view.animation.AccelerateDecelerateInterpolator
import kotlin.math.*

internal class Bars(val ui:Front,private val select:(Int)->Unit):View(ui.app){
    var dashboard=false
    var dischargeTint=false
        set(value){
            if(field==value)return
            field=value
            updateBarFill(height)
            invalidate()
        }
    private val accent get()=if(dischargeTint)color(if(ui.dark)"61B6AE" else "218A85") else ui.mint
    private var barFill:LinearGradient?=null
    var picked=-1
    var detailOpen=false
    var inspect:((Int)->Unit)?=null
    var preview:(Int)->BarPage?={null}
    var swipe:(Int)->Unit={}
    var idle:()->Unit={}
    var captions:List<View> = emptyList()
    private var page:BarPage?=null
    private var target:BarPage?=null
    private var captionPage:BarPage?=null
    private var animator:ValueAnimator?=null
    private var offset=0f
    private var opacity=1f
    private var downX=0f
    private var downY=0f
    private var held=false
    private var selectedIndex=0
    private var dragging=false
    private var touching=false
    private var panel=false
    private var queued=0
    private var origin=0f
    private var commitTurn:(()->Unit)?=null
    private val plotWidth get()=max(1f,width-ui.unit*22)
    val turning get()=target!=null
    val interacting get()=touching||animator!=null||detailOpen||turning
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
    private val clip=Path()
    private val grid=DashPathEffect(floatArrayOf(ui.unit*3,ui.unit*3),0f)
    private val hold=Runnable{
        if(!touching||dragging||panel)return@Runnable
        held=true;parent.requestDisallowInterceptTouchEvent(true)
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        inspect?.invoke(selectedIndex)
    }
    fun trackPanel(container:View){
        container.setOnTouchListener{_,event->gesture(event,true)}
    }
    fun show(next:BarPage){
        page=next;picked=-1;captionPage=next
        next.bind()
        setOffset(0f)
    }
    private fun setOffset(value:Float){
        offset=value
        val shown=if(abs(value)<.5f)page else target?:preview(if(value>0)1 else -1)?:page
        if(shown!==captionPage){
            captionPage=shown
            shown?.bind?.invoke()
        }
        // Opacity reaches zero on both sides of the handover. The same function
        // runs in reverse if the finger changes direction or a turn is cancelled.
        opacity=captionOpacity(value)
        for(view in captions)if(view.alpha!=opacity)view.alpha=opacity
        invalidate()
    }
    private fun cancelAnimation(){
        animator?.let{it.removeAllListeners();it.cancel()}
        animator=null
    }
    private fun settle(to:Float,done:()->Unit){
        cancelAnimation()
        val from=offset
        fun finish(){
            animator=null
            done()
            if(queued!=0){
                val dir=queued;queued=0
                swipe(dir)
            }
            if(!interacting)idle()
        }
        if(!ValueAnimator.areAnimatorsEnabled()||from==to){
            setOffset(to);finish();return
        }
        val animation=ValueAnimator.ofFloat(from,to)
        animator=animation
        val ms=if(to==0f)210f else 175f+205f*abs(to-from)
        animation.duration=(ms/ValueAnimator.getDurationScale().coerceIn(.25f,1f)).roundToLong()
        animation.interpolator=if(to==0f)travel else AccelerateDecelerateInterpolator()
        animation.addUpdateListener{setOffset(it.animatedValue as Float)}
        animation.addListener(object:AnimatorListenerAdapter(){
            override fun onAnimationEnd(animation:Animator){finish()}
        })
        animation.start()
    }
    fun turn(direction:Int,next:BarPage,commit:()->Unit){
        ui.dismissUsage();picked=-1
        target=next
        commitTurn=commit
        settle(direction.toFloat()){rebase()}
    }
    // The incoming page becomes the origin without shifting either plot a pixel.
    private fun rebase(){
        page=target?:return
        target=null
        val commit=commitTurn
        commitTurn=null
        commit?.invoke()
        setOffset(afterCommit(offset))
    }
    private fun grab(){
        if(turning&&target!==preview(if(offset>0f)1 else -1))return
        cancelAnimation()
        if(turning&&abs(offset)>=.5f)rebase()
        else{target=null;commitTurn=null}
        origin=offset
    }
    fun bounce(){if(!turning)settle(0f){}}
    override fun onDetachedFromWindow(){
        removeCallbacks(hold);cancelAnimation();super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int){
        super.onSizeChanged(w,h,oldw,oldh)
        updateBarFill(h)
    }
    private fun updateBarFill(h:Int){
        barFill=if(dashboard&&h>33*ui.unit){
            val end=if(dischargeTint){if(ui.dark)"499D97" else "409D98"}else{if(ui.dark)"388D7C" else "51B89F"}
            LinearGradient(0f,9*ui.unit,0f,h-24*ui.unit,accent,color(end),Shader.TileMode.CLAMP)
        } else null
    }

    override fun onDraw(c:Canvas){
        val current=page?:return
        val axis=captionPage?:current
        val w=plotWidth
        val base=height-ui.unit*(when{dashboard->24;current.size==7->49;else->30})
        val top=ui.unit*(if(current.size==24)9 else 23)
        val tone=(ui.muted and 0xffffff) or ((255*opacity).roundToInt() shl 24)
        paint.strokeWidth=ui.unit*if(dashboard).7f else .9f;paint.pathEffect=grid
        paint.textSize=ui.unit*10;paint.textAlign=Paint.Align.RIGHT
        val divisions=axis.labels.lastIndex
        for(i in axis.labels.indices){
            val y=top+(base-top)*i/divisions
            if(dashboard&&i==divisions)paint.pathEffect=null
            paint.color=ui.hair
            c.drawLine(0f,y,w,y,paint)
            paint.color=tone;c.drawText(axis.labels[i],width-3*ui.unit,y+ui.unit*3,paint)
        }
        if(axis.size!=24)c.drawText("时",width-3*ui.unit,ui.unit*10,paint)
        c.save();c.clipRect(0f,top,w,base)
        drawPlot(c,current,-offset*w,top,base,picked)
        if(offset!=0f){
            val dir=if(offset>0)1 else -1
            (target?:preview(dir))?.let{drawPlot(c,it,(dir-offset)*w,top,base,-1)}
        }
        c.restore()
        paint.pathEffect=null;paint.textSize=ui.unit*11
        paint.color=tone;paint.textAlign=Paint.Align.CENTER
        for(i in axis.dates.indices){
            val label=axis.dates[i]?:continue
            val x=w*(i+.5f)/axis.size
            if(axis.size==7){
                c.drawText(weekLabels[i],x,base+ui.unit*25,paint)
                c.drawText(label,x,base+ui.unit*42,paint)
            }else c.drawText(label,x.coerceIn(6*ui.unit,max(6*ui.unit,w-6*ui.unit)),height-3*ui.unit,paint)
        }
    }
    private fun drawPlot(c:Canvas,plot:BarPage,left:Float,top:Float,base:Float,selected:Int){
        c.save();c.translate(left,0f)
        val step=plotWidth/plot.size
        val radius=min(step*.29f,ui.unit*3)
        paint.pathEffect=grid;paint.color=ui.hair
        if(!dashboard)for(i in plot.values.indices)if(plot.size!=24||i%3==0||i==23){
            val x=step*(i+.5f)
            c.drawLine(x,top,x,base,paint)
        }
        paint.pathEffect=null
        for(i in plot.values.indices){
            val x=step*(i+.5f)
            if(i==selected){
                paint.color=(accent and 0xffffff) or 0x1A000000
                c.drawRoundRect(x-step*.48f,top,x+step*.48f,base,radius,radius,paint)
            }
            val value=plot.values[i]
            if(value<=0)continue
            val h=(value/plot.maximum).coerceAtMost(1f)*(base-top)
            val r=step*if(dashboard).32f else .29f
            val y=base-max(h,1f)
            paint.color=plot.color?:if(plot.stacks.isNotEmpty())ui.rankColor(3) else if(i==selected)accent else (accent and 0xFFFFFF) or 0xC2000000.toInt()
            if(dashboard&&i!=selected){
                paint.alpha=255
                paint.shader=barFill
            }
            c.drawRoundRect(x-r,y,x+r,base,radius,radius,paint)
            if(dashboard)paint.shader=null
            if(plot.stacks.isNotEmpty()){
                c.save();clip.rewind();clip.addRoundRect(x-r,y,x+r,base,radius,radius,Path.Direction.CW);c.clipPath(clip)
                var bottom=base
                for(j in plot.stacks.indices){
                    val a=bottom-plot.stacks[j][i]*h/value
                    paint.color=ui.rankColor(j);c.drawRect(x-r,a,x+r,bottom,paint);bottom=a
                }
                c.restore()
            }
        }
        c.restore()
    }
    private fun index(x:Float,n:Int)=(x/plotWidth*n).toInt().coerceIn(0,n-1)
    private fun gesture(e:MotionEvent,fromPanel:Boolean):Boolean{
        val n=page?.size?:return false
        val dx=e.x-downX;val dy=e.y-downY
        when(e.actionMasked){
            MotionEvent.ACTION_DOWN->{
                touching=true;panel=fromPanel;held=false;dragging=false
                downX=e.x;downY=e.y;origin=0f
                if(!turning&&animator==null){
                    selectedIndex=index(e.x,n)
                    if(!panel&&inspect!=null)postDelayed(hold,420)
                }
            }
            MotionEvent.ACTION_MOVE->{
                if(held){
                    if(n==24){
                        val next=index(e.x,n)
                        if(next!=selectedIndex){selectedIndex=next;inspect?.invoke(next)}
                    }
                }else{
                    if(abs(dx)>ui.dp(7)||abs(dy)>ui.dp(7))removeCallbacks(hold)
                    if(!dragging&&abs(dx)>ui.dp(7)&&abs(dx)>1.15f*abs(dy)){
                        dragging=true;parent.requestDisallowInterceptTouchEvent(true)
                        ui.dismissUsage();picked=-1;grab()
                    }
                    if(dragging&&!turning){
                        val distance=origin-dx/plotWidth
                        val dir=if(distance>0)1 else -1
                        setOffset(if(preview(dir)!=null)distance.coerceIn(-1f,1f) else distance.coerceIn(-1f,1f)*.09f)
                    }
                }
            }
            MotionEvent.ACTION_CANCEL,MotionEvent.ACTION_UP->{
                removeCallbacks(hold)
                touching=false
                val up=e.actionMasked==MotionEvent.ACTION_UP
                val speed=abs(dx)/max(1L,e.eventTime-e.downTime)
                val commit=up&&dragging&&(abs(dx)>ui.dp(38)||abs(dx)>ui.dp(16)&&speed>ui.unit*.28f)
                if(commit){
                    val dir=if(dx<0)1 else -1
                    if(turning)queued=dir else if(dir*offset<0)bounce() else swipe(dir)
                }else if(!turning){
                    if(dragging||offset!=0f)bounce()
                    else if(up&&!held&&!panel&&abs(dx)<ui.dp(9)&&abs(dy)<ui.dp(9)){
                        performClick()
                        if(detailOpen&&n==24)inspect?.invoke(index(e.x,n)) else select(index(e.x,n))
                    }
                }
                dragging=false;held=false
                if(!interacting)idle()
            }
        }
        return true
    }
    override fun onTouchEvent(e:MotionEvent)=gesture(e,false)
    override fun performClick():Boolean{super.performClick();return true}
    companion object{private val weekLabels=listOf("周一","周二","周三","周四","周五","周六","周日")}
}
