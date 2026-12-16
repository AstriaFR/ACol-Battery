package cn.astriafr.acobattery

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF

/** Positions and formatted values are cached alongside the paths, even while scrubbing. */
internal class CurveExtrema(private val chart:Curve) {
    private val u=chart.ui.unit
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply{
        textSize=8f*u
        strokeJoin=Paint.Join.ROUND
        strokeWidth=1.6f*u
    }
    private val height=paint.descent()-paint.ascent()
    private class Label {
        var value=Double.NaN
        var text=""
        var width=0f
        var x=0f
        var y=0f
        val bounds=RectF()
    }
    private class Marks(val low:Label?) {
        val range=TraceExtrema()
        val high=Label()
    }
    private val marks=chart.signals.map { signal->
        when(signal.key){
            "voltage","temp","temperature"->Marks(Label())
            "current","power"->Marks(null)
            else->null
        }
    }
    private val placed=ArrayList<RectF>(6)

    fun begin(index:Int,from:Double,until:Double)=marks[index]?.range?.apply{reset(from,until)}

    fun bind(index:Int,sx:Double,dx:Double,sy:Double,dy:Double){
        val pair=marks[index]?:return
        fun bindPoint(label:Label,point:TraceExtrema.Point){
            label.x=(point.time*sx+dx).toFloat()
            label.y=(point.anchor*sy+dy).toFloat()
            if(point.value==label.value)return
            label.value=point.value
            if(!label.value.isFinite())return
            val value=label.value
            label.text=when(chart.signals[index].key){
                "voltage"->(value/1000).f(3)+"V"
                "current"->(value/1000).f(3).trimEnd('0').trimEnd('.')+"A"
                "power"->value.f(2)+"W"
                else->value.f(1)+"℃"
            }
            label.width=paint.measureText(label.text)
        }
        bindPoint(pair.high,pair.range.high)
        pair.low?.let{bindPoint(it,pair.range.low)}
    }

    fun draw(canvas:Canvas,left:Float,right:Float,top:Float,bottom:Float){
        placed.clear()
        for(i in marks.indices){
            val pair=marks[i]?:continue
            if(chart.signals[i].key !in chart.keys)continue
            val color=chart.colors[i]
            drawLabel(canvas,pair.high,color,true,left,right,top,bottom)
            val low=pair.low?:continue
            if(low.text!=pair.high.text)drawLabel(canvas,low,color,false,left,right,top,bottom)
        }
    }

    private fun drawLabel(c:Canvas,label:Label,tone:Int,above:Boolean,left:Float,right:Float,top:Float,bottom:Float){
        if(!label.value.isFinite()||label.y<top-.5f||label.y>bottom+.5f)return
        val w=label.width
        if(w+4*u>right-left)return
        val rect=label.bounds
        // Try either side of the line before moving a label farther from its point.
        for(attempt in 0..11){
            val up=if(attempt%2==0)above else !above
            val gap=3*u+(attempt/2)*(height+2*u)
            val y=if(up)label.y-gap-height else label.y+gap
            if(y<top+u||y+height>bottom-u)continue
            val x=(label.x-w/2).coerceIn(left+2*u,right-2*u-w)
            rect.set(x-u,y-u,x+w+u,y+height+u)
            if(placed.any{RectF.intersects(it,rect)})continue
            placed.add(rect)
            val baseline=y-paint.ascent()
            paint.color=chart.ui.surface;paint.alpha=180;paint.style=Paint.Style.STROKE
            c.drawText(label.text,x,baseline,paint)
            paint.color=tone;paint.alpha=174;paint.style=Paint.Style.FILL
            c.drawText(label.text,x,baseline,paint)
            c.drawCircle(label.x,label.y,1.15f*u,paint)
            return
        }
    }
}
