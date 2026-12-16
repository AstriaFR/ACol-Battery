package cn.astriafr.acobattery

import kotlin.math.abs

fun main(){
    val sink=object:TraceSink {
        val points=mutableListOf<Pair<Double,Double>>()
        override fun move(x:Double,y:Double){points.add(x to y)}
        override fun line(x:Double,y:Double)=move(x,y)
        override fun cubic(x1:Double,y1:Double,x2:Double,y2:Double,x:Double,y:Double)=move(x,y)
        override fun dot(x:Double,y:Double)=move(x,y)
    }
    val trace=CurveTrace(sink)
    val marks=TraceExtrema()
    val none=ScreenSections(emptyList(),emptyList())
    fun plot(key:String,values:List<Double>,from:Double=0.0,until:Double=30.0,
             discharge:Boolean=false,screen:ScreenSections=none){
        val rows=values.mapIndexed{i,v->doubleArrayOf(i*10.0,v,0.0,0.0,0.0,0.0,0.0,if(i>0)10.0 else Double.NaN)}
        fun render(bounds:TraceExtrema?):List<Pair<Double,Double>>{
            sink.points.clear()
            trace.draw(rows,0,rows.lastIndex,1,key,key=="temp",discharge,3,screen,bounds)
            return sink.points.toList()
        }
        marks.reset(from,until)
        check(render(null)==render(marks))
    }
    plot("voltage",listOf(4500.0,4000.0,3900.0,3800.0),5.0,25.0)
    check(marks.high.value==4000.0&&marks.low.value==3900.0)
    plot("temp",listOf(30.0,30.2,30.0))
    check(marks.high.value==30.2&&abs(marks.high.anchor-30.1)<1e-6)
    check(marks.low.value==30.0&&marks.low.time==0.0)
    plot("current",listOf(-900.0,Double.NaN,-50.0,-60.0))
    check(marks.high.value==-50.0&&marks.high.time==20.0)
    plot("power",listOf(Double.NaN,8.0,3.0,10.0),10.0,20.0,true)
    check(marks.high.value==3.0&&marks.high.time==15.0)
    plot("power",listOf(Double.NaN,8.0,3.0,10.0),11.0,15.0,true)
    check(marks.high.value==3.0&&marks.high.time==13.0)
    plot("voltage",listOf(4100.0,4080.0,4120.0,4090.0),discharge=true,screen=ScreenSections(listOf(3L..22L),emptyList()))
    check(marks.high.value==sink.points.maxOf{it.second}&&marks.low.value==sink.points.minOf{it.second})
    plot("temp",listOf(32.0,32.0,32.0))
    check(marks.high.value==marks.low.value)
    plot("temp",listOf(Double.NaN,Double.NaN))
    check(!marks.high.value.isFinite()&&!marks.low.value.isFinite())
    println("Curve extrema: viewport, steps, gaps, smoothing, signed peaks and unchanged paths passed")
}
