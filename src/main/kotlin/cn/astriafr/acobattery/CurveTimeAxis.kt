package cn.astriafr.acobattery

import android.graphics.Canvas
import android.graphics.Paint
import java.util.TimeZone
import kotlin.math.*

// A reboot or a clock adjustment can change the wall-clock offset within a recording.
internal class CurveTimeAxis(private val chart:Curve){
    private data class Segment(val from:Double,val until:Double,val shift:Double)
    private data class Tick(val x:Double,val label:String)
    private val elapsed=chart.kind=="charge"
    private val clock=!chart.history&&!elapsed
    private var segments=listOf<Segment>()
    private var grid=listOf<Tick>()
    private var previousWidth=-1f
    private var samples=-1
    private var startLabel=""
    private var endLabel=""
    private fun label(t:Double,shift:Double)=if(clock)(t+shift).toLong().stamp("HH:mm") else chart.timeLabel(t.toLong())

    private fun makeSegments(from:Double,until:Double,first:Int,last:Int):List<Segment>{
        if(!clock)return listOf(Segment(from,until,0.0))
        val out=ArrayList<Segment>()
        var a=from
        var offset=chart.startWall.toDouble()
        for(i in first..last){
            val row=chart.rows[i]
            val t=row[0]
            if(t>=until)break
            val wall=if(chart.kind=="performance")chart.wallTimes[t.toLong()]?.toDouble() else row.getOrNull(13)
            val shift=if(wall!=null&&wall>=0&&wall.isFinite())wall-t else chart.startWall.toDouble()
            if(i==first||t<=from){offset=shift;continue}
            if(abs(shift-offset)<1000)continue
            out.add(Segment(a,t,offset));a=t;offset=shift
        }
        out.add(Segment(a,until,offset))
        return out
    }

    private fun ticks(from:Double,until:Double,width:Float):List<Tick>{
        val span=until-from
        if(chart.history){
            val count=(width/90).toInt().coerceIn(1,4)
            return (1 until count).map{val t=from+span*it/count;Tick(t,label(t,0.0))}
        }
        val steps=mutableListOf(5L,10,15,20,30,60,120,180,240,360,720,1440)
        while(steps.last()*60000.0<span*2)steps.add(steps.last()*2)
        val maxTicks=(width/50).toInt().coerceIn(1,6)
        val target=min(4,maxTicks)
        var best=emptyList<Tick>()
        var score=Int.MAX_VALUE
        val zone=TimeZone.getDefault()
        for(minutes in steps){
            val step=minutes*60000.0
            val points=ArrayList<Tick>()
            for(s in segments){
                val wall=s.from+s.shift
                val tz=if(clock)zone.getOffset(wall.toLong()) else 0
                var x=ceil((wall+tz)/step)*step-tz-s.shift
                while(x<s.until&&points.size<=maxTicks){
                    if(x>from&&x<until)points.add(Tick(x,label(x,s.shift)))
                    x+=step
                }
                if(points.size>maxTicks)break
            }
            if(points.size>maxTicks||(1 until points.size).any{(points[it].x-points[it-1].x)*width/span<45})continue
            val quality=abs(points.size-target)+if(points.size<min(3,maxTicks))3 else 0
            if(quality<score){best=points;score=quality}
            if(score==0)break
        }
        return best
    }

    fun draw(c:Canvas,p:Paint,left:Float,right:Float,top:Float,bottom:Float,from:Double,until:Double,first:Int,last:Int){
        val ui=chart.ui;val u=ui.unit
        val width=right-left
        if(samples!=chart.rows.size||previousWidth!=width||segments.firstOrNull()?.from!=from||segments.lastOrNull()?.until!=until){
            samples=chart.rows.size;previousWidth=width
            segments=makeSegments(from,until,first,last)
            grid=ticks(from,until,width/u)
            startLabel=label(from,segments.first().shift)
            endLabel=label(until,segments.last().shift)
        }
        val start=if(elapsed)left else 3*u
        val end=chart.width-3*u
        val baseline=bottom+16*u
        p.color=ui.muted;p.textAlign=Paint.Align.LEFT
        c.drawText(startLabel,start,baseline,p)
        var occupied=start+p.measureText(startLabel)
        val endLeft=end-p.measureText(endLabel)
        var overlap=false
        for(t in grid){
            val x=left+((t.x-from)*width/(until-from)).toFloat()
            p.color=if(ui.dark)ui.hair else color("EDF0F4")
            c.drawLine(x,top,x,bottom+3*u,p)
            val half=p.measureText(t.label)/2
            val anchor=min(x,right-half)
            if(anchor-half<occupied+4*u)continue
            overlap=anchor+half+4*u>endLeft
            p.color=ui.muted;p.textAlign=Paint.Align.CENTER
            c.drawText(t.label,anchor,baseline-if(overlap)6*u else 0f,p)
            occupied=anchor+half
        }
        p.color=ui.muted;p.textAlign=Paint.Align.RIGHT
        c.drawText(endLabel,end,baseline+if(overlap)6*u else 0f,p)
    }
}
