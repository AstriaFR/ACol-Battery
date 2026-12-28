package cn.astriafr.acobattery

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import kotlin.math.ceil

/** Cache both the measured text and its position while the inspection cursor moves. */
internal class CurveExtrema(private val u:Float,private val kind:String,
                            private val signals:List<Signal>,colors:List<Int>) {
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply{
        textSize=8f*u
        strokeJoin=Paint.Join.ROUND
    }
    private val layout=ExtremaLayout(u,paint.descent()-paint.ascent())
    private val maskPaint=Paint().apply{
        color=Color.WHITE
        style=Paint.Style.STROKE
        strokeWidth=0f
    }
    private var mask:Bitmap?=null
    private val maskCanvas=Canvas()
    private class Marks(color:Int,both:Boolean) {
        val range=TraceExtrema()
        val high=ExtremumLabel(true,color)
        val low=if(both)ExtremumLabel(false,color) else null
    }
    private val marks=signals.mapIndexed { i,signal->
        if(kind=="performance")Marks(colors[i],true) else when(signal.key){
            "voltage","temp","power","ram"->Marks(colors[i],true)
            "current"->Marks(colors[i],false)
            else->null
        }
    }
    private val active=BooleanArray(marks.size)
    private val labels=ArrayList<ExtremumLabel>(marks.size*2)
    private var dirty=true

    fun begin(index:Int,from:Double,until:Double)=marks[index]?.range?.apply{reset(from,until)}

    fun bind(index:Int,sx:Double,dx:Double,sy:Double,dy:Double){
        dirty=true // Even an unmarked curve changes the available space.
        val pair=marks[index]?:return
        val signal=signals[index]
        fun bindPoint(label:ExtremumLabel,point:TraceExtrema.Point){
            label.x=(point.time*sx+dx).toFloat()
            label.y=(point.anchor*sy+dy).toFloat()
            if(point.value==label.value)return
            label.value=point.value
            label.text=extremumText(signal.key,point.value,signal.unit,signal.digits)
            label.width=paint.measureText(label.text)
        }
        bindPoint(pair.high,pair.range.high)
        pair.low?.let{bindPoint(it,pair.range.low)}
    }

    private fun arrange(left:Float,right:Float,top:Float,bottom:Float,paths:Array<Path?>){
        labels.clear()
        fun add(label:ExtremumLabel){
            if(label.text.isNotEmpty()&&label.y>=top-.5f&&label.y<=bottom+.5f)labels.add(label)
        }
        for(i in marks.indices){
            if(!active[i])continue
            val pair=marks[i]?:continue
            add(pair.high)
            pair.low?.let{if(it.text!=pair.high.text)add(it)}
        }
        if(labels.isEmpty())return

        // Reuse the actual fitted paths, including steps, breaks, and screen-off sections.
        val cols=ceil((right-left)/layout.cell).toInt().coerceAtLeast(1)
        val rows=ceil((bottom-top)/layout.cell).toInt().coerceAtLeast(1)
        val bitmap=mask?.takeIf{it.width==cols&&it.height==rows}
            ?:Bitmap.createBitmap(cols,rows,Bitmap.Config.ARGB_8888).also{
                mask=it;maskCanvas.setBitmap(it)
            }
        bitmap.eraseColor(Color.TRANSPARENT)
        maskCanvas.save()
        maskCanvas.scale(1f/layout.cell,1f/layout.cell)
        maskCanvas.translate(-left,-top)
        for(i in paths.indices)if(active[i])paths[i]?.let{maskCanvas.drawPath(it,maskPaint)}
        maskCanvas.restore()
        val pixels=layout.pixels(cols,rows)
        bitmap.getPixels(pixels,layout.offset,layout.stride,0,0,cols,rows)
        layout.arrange(labels,left,right,top,bottom)
    }

    fun prepare(keys:Set<String>,left:Float,right:Float,top:Float,bottom:Float,paths:Array<Path?>){
        for(i in active.indices){
            val enabled=signals[i].key in keys
            if(active[i]!=enabled){active[i]=enabled;dirty=true}
        }
        if(dirty){
            arrange(left,right,top,bottom,paths)
            dirty=false
        }
    }

    fun draw(canvas:Canvas,surface:Int,style:CurveStyle){
        val scale=style.widthScale(kind=="performance")
        paint.strokeWidth=1.6f*u*scale
        val radius=1.15f*u*scale
        for(i in labels.indices){
            val label=labels[i]
            if(!label.left.isFinite())continue
            val baseline=label.top-paint.ascent()
            paint.color=surface;paint.alpha=style.alpha;paint.style=Paint.Style.STROKE
            canvas.drawText(label.text,label.left,baseline,paint)
            paint.color=label.color;paint.alpha=style.alpha;paint.style=Paint.Style.FILL
            canvas.drawText(label.text,label.left,baseline,paint)
            canvas.drawCircle(label.x,label.y,radius,paint)
        }
    }
}
