package cn.astriafr.acobattery

import kotlin.math.abs

private fun layoutTest(){
    val layout=ExtremaLayout(1f,9f)
    fun label(x:Float=60f,y:Float=45f)=ExtremumLabel(true,0).apply{
        this.x=x;this.y=y;width=30f
    }
    fun place(labels:List<ExtremumLabel>,blocked:IntRange=IntRange.EMPTY){
        val bitmap=layout.pixels(40,30)
        bitmap.fill(0)
        for(y in blocked)for(x in 0 until 40)bitmap[layout.offset+y*layout.stride+x]=1
        layout.arrange(labels,0f,120f,0f,90f)
    }
    val main=label()
    place(listOf(main))
    check(main.top==33f&&main.left==45f)
    place(listOf(main),0..14)
    check(main.top==48f) // The curve above forces the maximum below its point.
    val other=label()
    place(listOf(main,other))
    check(abs(main.top-other.top)>=11f||abs(main.left-other.left)>=32f)
    val crowded=List(18){label(0f,0f)}+label(120f,90f)
    place(crowded,0..29)
    check(crowded.all{it.left>=2&&it.left+it.width<=118&&it.top>=1&&it.top+9<=89})
    check(crowded.all{abs(it.top-it.y)<=25}) // Keep the number nearby even when overlap is unavoidable.
}

fun main(){
    layoutTest()
    check(extremumText("power",0.0,"W",2).isEmpty())
    check(extremumText("power",-0.001,"W",2).isEmpty())
    check(extremumText("power",0.07,"W",2)=="0.07W")
    check(extremumText("ram",7.6,"GB",2)=="7.60GB")
    check(extremumText("minimumFps",42.5,"FPS",1)=="42.5FPS")
    check(extremumText("gpuFreq",900.0,"MHz",1)=="900MHz")
    check(extremumText("cpu1Usage",0.0,"%",1)=="0%")
    check(extremumText("temperature",42.0,"℃",1)=="42.0℃")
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
    plot("ram",listOf(9.2,8.1,Double.NaN,8.7))
    check(marks.high.value==9.2&&marks.low.value==8.1)
    plot("power",listOf(0.0,2.1,0.12,5.0),10.0,30.0)
    check(marks.low.value==0.12&&marks.low.time==20.0)
    plot("power",listOf(Double.NaN,8.0,3.0,10.0),10.0,20.0,true)
    check(marks.high.value==3.0&&marks.high.time==15.0)
    plot("power",listOf(Double.NaN,8.0,3.0,10.0),11.0,15.0,true)
    check(marks.high.value==3.0&&marks.high.time==13.0)
    plot("power",listOf(0.0,0.004,0.08,3.19),discharge=true)
    check(marks.low.value==0.08&&marks.low.time==15.0&&marks.high.value==3.19)
    check(sink.points.any{it.second==0.0}&&sink.points.any{it.second==0.004})
    plot("power",listOf(0.0,-0.0,0.004),discharge=true)
    check(!marks.low.value.isFinite()&&marks.high.value==0.004)
    plot("power",listOf(0.0,0.005,0.08),discharge=true)
    check(marks.low.value==0.005&&extremumText("power",marks.low.value,"W",2)=="0.01W")
    plot("power",listOf(0.0,0.08,3.19))
    check(marks.low.value==0.0&&marks.high.value==3.19)
    plot("voltage",listOf(4100.0,4080.0,4120.0,4090.0),discharge=true,screen=ScreenSections(listOf(3L..22L),emptyList()))
    check(marks.high.value==sink.points.maxOf{it.second}&&marks.low.value==sink.points.minOf{it.second})
    plot("temp",listOf(32.0,32.0,32.0))
    check(marks.high.value==marks.low.value)
    plot("temp",listOf(Double.NaN,Double.NaN))
    check(!marks.high.value.isFinite()&&!marks.low.value.isFinite())
    println("Curve extrema: viewport, steps, gaps, smoothing, signed peaks and unchanged paths passed")
}
