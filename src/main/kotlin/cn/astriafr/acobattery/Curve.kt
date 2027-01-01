package cn.astriafr.acobattery

import android.graphics.*
import android.view.*
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.*

internal data class Signal(val key:String,val index:Int,val name:String,val unit:String,val digits:Int=1,val limit:Double=0.0)
internal val batterySignals=listOf(
    Signal("pct",2,"系统电量","%",0),Signal("rm",1,"剩余容量","mAh",0),
    Signal("voltage",4,"电压","mV"),Signal("current",3,"电流","mA",0),Signal("power",5,"功率","W",2),
    Signal("temp",10,"电池温度","℃"),Signal("energy",11,"剩余能量","Wh",1),Signal("ram",14,"内存","GB",2)
)
internal fun performanceSignals(meta:JSONObject?)=buildList {
    add(Signal("fps",1,"帧率","FPS"))
    val cpuMax=meta?.optJSONArray("clusters")?.objects()?.maxOfOrNull{it.optDouble("maxMHz",0.0)}?:0.0
    fun extra(key:String,name:String,unit:String){
        if(meta==null||meta.isNull(key))return
        val memory=key=="memoryIndex"
        val limit=if(memory)meta.optDouble("memoryTotalGB",0.0) else 0.0
        if(memory&&limit<=0)return
        add(Signal(if(memory)"ram" else key.removeSuffix("Index"),meta.getInt(key),name,unit,if(memory)2 else 1,limit))
    }
    add(Signal("gpuFreq",2,"GPU 频率","MHz",limit=meta?.optDouble("gpuMaxMHz",1.0)?:1.0))
    add(Signal("gpuUsage",3,"GPU 使用率","%"))
    meta?.optJSONArray("clusters")?.objects()?.forEachIndexed { i,cl ->
        val label=cl.optString("label","CPU ${i+1}")
        add(Signal("cpu${i}Freq",8+i*2,"$label 频率","MHz",limit=cpuMax));add(Signal("cpu${i}Usage",9+i*2,"$label 使用率","%"))
    }
    extra("temperatureIndex","最高温度","℃");extra("memoryIndex","RAM 已用","GB");extra("minimumFpsIndex","最低帧率","FPS")
}
private val dayPalette="2457D6 B85C00 9B32B0 087F3E D12C3B 252B35 008AA6 877200 D03F88 5D4B9A 7E4D22 526374 556B1F 1A3768 783C53".split(" ").map(::color)
private val nightPalette="70D6FF FFD166 E78AFF 69E6A4 FF7B89 F3F4F6 4DD9D0 F4A261 FF8FC7 B7A0FF E8D184 A6C7E8 B6E36B 86B7FF FFB0A1".split(" ").map(::color)
internal val Design.historyBlue get()=color(if(dark)"88B6FB" else "4674BE")
private val batteryOrder=listOf("pct","current","voltage","rm","temp","power","energy","ram")
private val axisNames=mapOf("pct" to "电量","rm" to "容量","energy" to "剩余能量(估算)","ram" to "RAM 已用","temp" to "电池温度")
// The initial full scan runs with the page decoder. Only the UI owns it after publication.
internal class CurveBounds(private val signals:List<Signal>,private val kind:String){
    val minima=DoubleArray(signals.size)
    val maxima=DoubleArray(signals.size)
    var gpuRange=1.0
    var scanned=0
    fun scan(data:List<DoubleArray>):Boolean{
        var changed=scanned==0
        if(scanned==0){
            gpuRange=maxOf(1.0,signals.firstOrNull{it.key=="gpuFreq"}?.limit?:1.0)
            minima.fill(Double.POSITIVE_INFINITY);maxima.fill(Double.NEGATIVE_INFINITY)
        }
        for(j in scanned until data.size){
            val row=data[j]
            for(i in signals.indices){
                val s=signals[i]
                if(s.index !in row.indices)continue
                val v=row[s.index]
                if(!v.isFinite()||kind=="discharge"&&s.key=="power"&&v !in 0.0..15.0)continue
                if(s.key=="gpuFreq"&&v*100>=gpuRange*110)gpuRange=maxOf(gpuRange+10,ceil(v/10)*10)
                if(v<minima[i]){minima[i]=v;changed=true}
                if(v>maxima[i]){maxima[i]=v;changed=true}
            }
        }
        if(scanned<data.size&&scanned>0&&data.last().getOrNull(15)!=data[scanned-1].getOrNull(15))changed=true
        scanned=data.size
        return changed
    }
}

private data class TraceWindow(val scale:Double,val offset:Double,val from:Double,val until:Double,
                               val first:Int,val last:Int,val left:Float,val right:Float,val top:Float,
                               val bottom:Float,val zero:Float,val span:Int)

// A worker owns the entire first layer until publication, including the software
// bitmap used for label placement. Subsequent pan/zoom and hit tests use it on UI.
private class CurvePaths(private val signals:List<Signal>,private val kind:String,colors:List<Int>,
                         unit:Float,showExtrema:Boolean){
    val paths=arrayOfNulls<Path>(signals.size)
    val dots=Array(signals.size){mutableListOf<PointF>()}
    private val sink=object:TraceSink {
        lateinit var path:Path
        var index=0
        var xScale=1.0;var xOffset=0.0
        var yScale=1.0;var yOffset=0.0
        fun x(t:Double)=(t*xScale+xOffset).toFloat()
        fun y(v:Double)=(v*yScale+yOffset).toFloat()
        override fun move(x:Double,y:Double)=path.moveTo(x(x),y(y))
        override fun line(x:Double,y:Double)=path.lineTo(x(x),y(y))
        override fun cubic(x1:Double,y1:Double,x2:Double,y2:Double,x:Double,y:Double)=
            path.cubicTo(x(x1),y(y1),x(x2),y(y2),x(x),y(y))
        override fun dot(x:Double,y:Double){dots[index].add(PointF(x(x),y(y)))}
    }
    private val trace=CurveTrace(sink)
    val extrema=if(showExtrema)CurveExtrema(unit,kind,signals,colors) else null
    val validPath=BooleanArray(signals.size)

    fun prepare(window:TraceWindow,rows:List<DoubleArray>,keys:Set<String>,low:DoubleArray,high:DoubleArray,
                gapMask:Int,screen:ScreenSections)=with(window){
        sink.xScale=scale;sink.xOffset=offset
        for(i in signals.indices){
            val s=signals[i]
            if(validPath[i]||s.key !in keys)continue
            val path=paths[i]?:Path().also{paths[i]=it}
            path.rewind();dots[i].clear()
            sink.path=path;sink.index=i
            sink.yScale=-100.0*(bottom-top)/(span*(high[i]-low[i]))
            sink.yOffset=zero-low[i]*sink.yScale
            trace.draw(rows,first,last,s.index,s.key,s.unit=="℃",kind=="discharge",gapMask,screen,
                extrema?.begin(i,from,until))
            extrema?.bind(i,sink.xScale,sink.xOffset,sink.yScale,sink.yOffset)
            validPath[i]=true
        }
        extrema?.prepare(keys,left,right,top,bottom,paths)
    }
}

internal class Curve(val ui:Front,val signals:List<Signal>,val kind:String,val timeLabel:(Long)->String):View(ui.app){
    val history=kind=="history"
    val colors=signals.mapIndexed{i,s->
        val palette=if(ui.dark)nightPalette else dayPalette
        when{
            history->when(s.key){
                "cycles"->color(if(ui.dark)"FFD166" else "AB681A")
                "fcc"->ui.mint
                else->ui.historyBlue
            }
            kind=="performance"->palette[i%palette.size]
            s.key=="energy"->color(if(ui.dark)"FFB266" else "E58A24")
            else->palette[batteryOrder.indexOf(s.key).coerceAtLeast(0)]
        }
    }
    val captions=signals.map{when{
        it.key=="power"&&kind=="discharge"->"功耗"
        else->axisNames[it.key]?:it.name
    }}
    val labels=Array(signals.size){""}
    var limits=JSONObject()
    var onRange:(()->Unit)?=null
    var onEnergyScale:(()->Unit)?=null
    var energyWh=0.0
        private set
    var inspecting:(()->Unit)?=null
    var axis=-1
    var landscape=false
    var closeLandscape:(()->Unit)?=null
    var reversed=false
    private var left=0f
    private var plotWidth=1f
    private var followLength=0.0
    fun reset(){begin=0.0;span=1.0;paused=false;followLength=0.0;clearPoint()}
    fun toggleFollow():Boolean {
        if(!paused){inspect();return false}
        paused=false
        followLength=if(span<1.0)span*lastDuration else 0.0
        begin=1.0-span;clearPoint()
        return true
    }
    fun clearPoint(){
        if(ui.inspectedChart===this)ui.inspectedChart=null
        cursor=-1;markerX=Float.NaN;invalidate()
    }
    private fun range(i:Int){
        val s=signals[i]
        val min=low[i];val max=high[i]
        fun set(a:Double,b:Double,label:String){low[i]=a;high[i]=maxOf(a+.00001,b);labels[i]=label}
        if(history){
            if(s.index==HistoryTrend.CYCLES){
                val top=maxOf(1000.0,ceil(max/100)*100)
                set(0.0,top,String.format(java.util.Locale.US,"0–%,.0f 次",top))
                return
            }
            val d=rows.lastOrNull{it[HistoryTrend.DESIGN]>0}?.get(HistoryTrend.DESIGN)?:0.0
            val capacities=signals.indices.filter{signals[it].unit=="mAh"}
            val lowest=capacities.minOf{bounds.minima[it]}
            val highest=capacities.maxOf{bounds.maxima[it]}
            if(d<=0&&!highest.isFinite()){set(0.0,1.0,"暂无数据");return}
            var bottom=maxOf(0.0,floor((if(d>0)minOf(lowest,d*.8) else lowest)/100)*100)
            var top=ceil(maxOf(highest,d)/100)*100
            if(top==bottom){bottom=maxOf(0.0,bottom-100);top+=100}
            set(bottom,top,String.format(java.util.Locale.US,"%,.0f–%,.0f ",bottom,top)+s.unit)
            return
        }
        if(kind=="performance"){
            fun peak(match:(Signal)->Boolean)=signals.indices.filter{match(signals[it])}.maxOfOrNull{bounds.maxima[it]}?:0.0
            val full=when{
                s.unit=="%"||s.unit=="℃"->100.0
                s.unit=="FPS"->{
                    val fps=peak{it.unit=="FPS"}
                    listOf(60,90,120,144,165,185,200,240).firstOrNull{fps*100<it*110}?.toDouble()?:(floor(fps/11)+1)*10
                }
                s.key=="gpuFreq"->bounds.gpuRange
                s.key.endsWith("Freq")->if(s.limit>0)s.limit else maxOf(1.0,peak{it.key.startsWith("cpu")&&it.key.endsWith("Freq")})
                else->maxOf(1.0,s.limit)
            }
            set(0.0,full,full.f(s.digits).trimEnd('0').trimEnd('.')+" "+s.unit)
            return
        }
        when(s.key){
            "pct","gpuUsage"->set(0.0,100.0,"100 %")
            "rm"->{val top=maxOf(limits.optDouble("capacityAh",5.0)*1000,max);set(0.0,top,(top/1000).f(2)+" Ah")}
            "energy"->{
                val configured=limits.optDouble("energyWh",0.0)
                energyWh=maxOf(configured,max,0.0)
                set(0.0,energyWh,if(energyWh>0)energyWh.f(1)+" Wh" else "暂无数据")
            }
            "voltage","temp"->{
                val volt=s.key=="voltage"
                val factor=if(volt)1000.0 else 1.0
                val step=if(volt)10.0 else 1.0
                val bottom=floor(minOf(limits.optDouble(s.key+"Min",if(volt)3.0 else 0.0)*factor,min)/step)*step
                val configured=limits.optDouble(s.key+"Max",if(volt)4.5 else 50.0)*factor
                val top=if(max-bottom>=(configured-bottom)*1.1-1e-8)ceil(max/step)*step else configured
                val n=if(volt)2 else 0
                set(bottom,top,(bottom/factor).f(n)+"–"+(top/factor).f(n)+if(volt)" V" else " ℃")
            }
            "current","power"->{
                val ma=s.key=="current"
                val levels=if(ma)listOf(1,2,5,10,20) else listOf(10,20,50,100,200)
                val factor=if(ma)1000.0 else 1.0
                val peak=if(!max.isFinite())0.0 else maxOf(abs(max),abs(min))/factor
                val level=levels.firstOrNull{(it!=levels[2]||kind=="game")&&it*110>peak*100}?:ceil(peak).toInt()
                if(peak==0.0&&kind=="discharge")set(0.0,1.0,"暂无峰值")
                else set(0.0,level*factor,"$level "+if(ma)"A" else "W")
            }
            else->{
                val top=when{!max.isFinite()->1.0;s.unit=="%"->100.0;s.key=="ram"->ceil(maxOf(max,rows.lastOrNull()?.getOrNull(15)?.takeIf{it.isFinite()}?:0.0));else->ceil(max)}
                set(0.0,top,if(max.isFinite())top.f()+" "+s.unit else "暂无数据")
            }
        }
    }
    fun rangeGrowth():Pair<Int,Int>{
        val manual=limits.optInt("manualChartRanges")
        fun grow(key:String,bit:Int,full:Double,cap:Int):Int {
            if(manual and bit!=0||!full.isFinite())return 0
            val next=minOf(cap,ceil(full*100-1e-8).toInt())
            return if(next>(limits.optDouble(key,0.0)*100).roundToInt())next else 0
        }
        val capacity=high.getOrNull(signals.indexOfFirst{it.key=="rm"})?:0.0
        return grow("capacityAh",1,capacity/1000,2000) to grow("energyWh",2,energyWh,10000)
    }
    var rows=listOf<DoubleArray>()
    var keys=setOf<String>()
    var startWall=0L
    var cellCount=0
    private val timeAxis=CurveTimeAxis(this)
    private val inspection=InspectionCard(ui)
    private var scrubbing=false
    private var markerX=Float.NaN
    private val hold=Runnable{
        if(!moved&&isAttachedToWindow){
            scrubbing=true
            parent.requestDisallowInterceptTouchEvent(true)
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            selectPoint(x0,y0)
        }
    }
    private fun hitsCurve(x:Float,y:Float):Boolean {
        val radius=13*ui.unit
        for(i in signals.indices){
            if(signals[i].key !in keys||!layer.validPath[i])continue
            if(layer.dots[i].any{hypot(x-it.x,y-it.y)<=radius})return true
            val points=layer.paths[i]?.approximate(ui.unit*.65f)?:continue
            for(j in 3 until points.size step 3){
                if(points[j]==points[j-3])continue
                val ax=points[j-2];val ay=points[j-1]
                val dx=points[j+1]-ax;val dy=points[j+2]-ay
                if(x<ax-radius||x>ax+dx+radius)continue
                val t=(((x-ax)*dx+(y-ay)*dy)/max(.0001f,dx*dx+dy*dy)).coerceIn(0f,1f)
                if(hypot(x-ax-t*dx,y-ay-t*dy)<=radius)return true
            }
        }
        return false
    }
    private fun selectPoint(touch:Float,y:Float){
        if(rows.isEmpty()||plotWidth<=0||signals.none{it.key in keys})return
        val x=origin+max(1.0,lastDuration)*(begin+span*((touch-left)/plotWidth).coerceIn(0f,1f))
        val i=bound(x).coerceAtMost(rows.lastIndex)
        var point=if(i>0&&x-rows[i-1][0]<=rows[i][0]-x)i-1 else i
        if(kind=="discharge"&&"power" in keys&&rows[i][5].isFinite()&&x<=rows[i][0]&&rows[i][0]-rows[i][7]<=x)point=i
        // A single average can span a screen transition. A drag can cross that
        // boundary without switching to another sample.
        val sameLabel=cursor==point&&inspectionApp(rows[point],inspectedAt)==inspectionApp(rows[point],x)
        inspectedAt=x
        if(sameLabel)return
        ui.inspectedChart=this
        cursor=point;inspect()
        inspectY=y
        inspection.bind(describe(rows[point]),y)
        invalidate()
    }
    override fun onDetachedFromWindow(){
        removeCallbacks(hold);scrubbing=false
        if(ui.inspectedChart===this)ui.inspectedChart=null
        super.onDetachedFromWindow()
    }
    var gapMask=0
    var screen=ScreenSections(emptyList(),emptyList())
        set(v){
            if(field.spans==v.spans&&field.cuts==v.cuts)return
            field=v
            if(kind=="discharge")invalidateTraces() else invalidate()
            refreshInspection()
        }
    private var inspectedAt=Double.NaN
    val intervalNames=mutableMapOf<Long,String?>()
    fun inspectionApp(row:DoubleArray,at:Double=inspectedAt):String? {
        if(kind!="discharge"||screen.asleep(at))return null
        // The sample at wake-up can describe an interval spent entirely asleep.
        val end=row[0]
        if(row[7]>0&&at>=end&&screen.asleep(end-row[7]/2))return null
        return intervalNames[end.toLong()]
    }
    var wallTimes=mutableMapOf<Long,Long>()
    private var inspectY=0f
    fun refreshInspection(){
        if(cursor in rows.indices){inspection.bind(describe(rows[cursor]),inspectY);invalidate()}
    }
    private val pen=Paint(Paint.ANTI_ALIAS_FLAG)
    private val showExtrema=!history&&ui.showChartExtrema
    private var layer=CurvePaths(signals,kind,colors,ui.unit,showExtrema)
    private var lastWindow:TraceWindow?=null
    private var revision=0L
    private val page=ui.generation
    private var preparing=false
    // Retry one stale initial result. Continuous interaction must not starve rendering.
    private var remainingBuilds=2
    private fun invalidateTraces(){
        revision++
        layer.validPath.fill(false)
        invalidate()
    }

    private fun prepareTraces(window:TraceWindow):Boolean{
        if(lastWindow!=window){
            lastWindow=window
            revision++
            layer.validPath.fill(false)
        }
        if(preparing)return false
        if(!history&&page==ui.generation&&remainingBuilds>0&&rows.size>=200&&keys.isNotEmpty()){
            remainingBuilds--
            preparing=true
            val version=revision
            val visible=keys.toSet()
            // Watch updates append samples. A discharge rebase can also rewrite earlier samples.
            val samples=if(kind=="discharge"&&liveSamples)rows.map{it.copyOf()} else ArrayList(rows)
            val lower=low;val upper=high
            val mask=gapMask;val sections=screen
            val pending=CurvePaths(signals,kind,colors,ui.unit,showExtrema)
            ui.read({
                runCatching{
                    if(!ui.closed&&ui.generation==page)
                        pending.prepare(window,samples,visible,lower,upper,mask,sections)
                }
            }){result->
                preparing=false
                if(result.isFailure){
                    remainingBuilds=0
                    android.util.Log.w("ACol","曲线预绘制失败",result.exceptionOrNull())
                }else if(version==revision&&visible==keys){
                    layer=pending
                    remainingBuilds=0
                }
                invalidate()
            }
            return false
        }
        remainingBuilds=0
        layer.prepare(window,rows,keys,low,high,gapMask,screen)
        return true
    }
    private var low=DoubleArray(0)
    private var high=DoubleArray(0)
    private var begin=0.0;private var span=1.0
    private var cursor=-1
    private var moved=false
    private var x0=0f;private var y0=0f;private var previous=0.0
    private var pinchWidth=0f
    private var pinchAt=0.0
    private var pinchSpan=1.0
    private val origin get()=if(history)rows.firstOrNull()?.get(0)?:0.0 else 0.0
    var liveSamples=false
    var recordDuration=0L
    private var lastDuration=0.0
    private var paused=false
    private fun inspect(){
        if(!paused){paused=true;inspecting?.invoke()}
    }
    private fun distance(e:MotionEvent)=hypot(e.getX(0)-e.getX(1),e.getY(0)-e.getY(1)).coerceAtLeast(1f)
    private fun anchor(e:MotionEvent)=(((e.getX(0)+e.getX(1))*.5f-left)/plotWidth).coerceIn(0f,1f)
    private var bounds=CurveBounds(signals,kind)
    private var lastLimits:JSONObject?=null
    private var ticks=emptyArray<String>()
    private var tickAxis=Int.MIN_VALUE
    private var tickReverse=false
    fun update(data:List<DoubleArray>,enabled:Set<String>,corrected:Boolean=false,initial:CurveBounds?=null){
        val duration=if(history&&data.isNotEmpty())data.last()[0]-data.first()[0] else max(recordDuration.toDouble(),data.lastOrNull()?.get(0)?:0.0)
        if(paused&&duration>lastDuration&&lastDuration>0){
            // Keep the inspected interval fixed as new samples arrive.
            begin*=lastDuration/duration;span*=lastDuration/duration
        }
        if(!paused&&followLength>0&&duration>0){
            span=min(1.0,followLength/duration);begin=1.0-span
        }
        lastDuration=duration
        // Samples are append-only during a watch. Keep measured extremes separate from axis padding.
        if(initial!=null)bounds=initial
        else if(corrected||rows!==data||data.size<bounds.scanned)bounds.scanned=0
        rows=data;keys=enabled
        val appended=bounds.scanned!=data.size
        val changed=bounds.scan(data)||initial!=null||limits!==lastLimits
        if(appended||initial!=null||corrected)invalidateTraces()
        lastLimits=limits
        if(changed){
            val previousLow=low;val previousHigh=high
            low=bounds.minima.copyOf();high=bounds.maxima.copyOf()
            val previousEnergy=energyWh
            signals.indices.forEach{range(it)}
            if(!appended&&initial==null&&(!previousLow.contentEquals(low)||!previousHigh.contentEquals(high)))invalidateTraces()
            if(previousEnergy!=energyWh)onEnergyScale?.invoke()
            tickAxis=Int.MIN_VALUE
            onRange?.invoke()
        }
        if(cursor !in rows.indices)cursor=-1
        if(corrected)refreshInspection()
        invalidate()
    }
    private fun bound(x:Double):Int {
        var a=0;var b=rows.size
        while(a<b){val m=(a+b)/2;if(rows[m][0]<x)a=m+1 else b=m}
        return a
    }
    override fun onDraw(c:Canvas){
        val u=ui.unit
        val showAxisTitle=!landscape || axis>=0
        val top=if(showAxisTitle)22*u else 8*u
        val bottom=height-25*u
        val hi=if(history)100 else 110;val lo=if(reversed)-hi else 0
        val tick=10
        val actual=signals.getOrNull(axis)
        val axisUnit=when(actual?.key){"current"->"A";"voltage"->"V";"rm"->"Ah";else->actual?.unit.orEmpty()}
        fun scaleText(v:Int):String{
            if(axis<0)return v.toString()
            val d=low[axis]+(high[axis]-low[axis])*v/100
            val scaled=if(!history&&axisUnit in listOf("A","V","Ah"))d/1000 else d
            return scaled.f(when{history||actual?.key=="pct"->0;actual?.unit=="℃"->1;else->2})
        }
        pen.textSize=10*u;pen.style=Paint.Style.FILL;pen.textAlign=Paint.Align.LEFT
        if(tickAxis!=axis||tickReverse!=reversed){
            ticks=Array((hi-lo)/tick+1){scaleText(lo+it*tick)}
            val gutter=if(!history&&kind!="performance"&&!reversed)
                (-110..110 step 10).maxOf{pen.measureText(scaleText(it))} else ticks.maxOf{pen.measureText(it)}
            left=maxOf(34*u,ceil(gutter)+9*u)
            tickAxis=axis;tickReverse=reversed
        }
        val right=width-8*u
        plotWidth=right-left
        if(plotWidth<=0||bottom<=top)return
        fun ordinate(v:Float)=bottom-(v-lo)/(hi-lo)*(bottom-top)
        val start=origin;val total=max(1.0,lastDuration)
        val from=start+total*begin;val until=from+total*span
        val scale=plotWidth/(until-from)
        fun x(time:Double)=left+((time-from)*scale).toFloat()
        c.drawColor(if(ui.dark)Color.BLACK else Color.WHITE)
        pen.color=if(axis<0)ui.muted else colors[axis]
        if(showAxisTitle)c.drawText(if(axis<0)"量程 %" else captions[axis]+" "+axisUnit,3*u,12*u,pen)
        if("screenOff" in keys){
            pen.color=if(ui.dark)0x25FFFFFF else 0x1A707780
            for(period in screen.spans){
                if(kind=="discharge"&&period.last-period.first<limits.optDouble("screenOnMinutes",2.0)*60000)continue
                if(period.first>until||period.last<from)continue
                c.drawRect(maxOf(left,x(period.first.toDouble())),top,minOf(right,x(period.last.toDouble())),bottom,pen)
            }
        }
        pen.textAlign=Paint.Align.RIGHT
        for(i in lo..hi step tick){
            val compact=reversed&&(bottom-top)/22<11*u
            val y=ordinate(i.toFloat())
            val major=i==0||abs(i)==100
            pen.strokeWidth=u*if(major).9f else if(abs(i)==50).8f else .55f
            pen.color=if(ui.dark){if(major)ui.muted else ui.hair}else color(when{major->"8493A6";abs(i)==50->"A9B8C9";else->"E5EAF0"})
            c.drawLine(left-3*u,y,right,y,pen)
            pen.color=if(major)ui.ink else ui.muted
            pen.isFakeBoldText=major
            if(!compact||i%20==0)c.drawText(ticks[(i-lo)/tick],left-6*u,y+3*u,pen)
        }
        pen.isFakeBoldText=false
        pen.strokeWidth=.85f*u;pen.color=if(ui.dark)ui.muted else color("95A2B1")
        c.drawLine(left,top,left,bottom,pen);c.drawLine(right,top,right,bottom,pen)
        if(rows.isEmpty()||signals.none{it.key in keys}){
            pen.color=ui.muted;pen.textAlign=Paint.Align.CENTER;pen.textSize=12*u
            c.drawText(if(rows.isEmpty())"该区间暂无数据" else "勾选上方指标显示曲线",(left+right)/2,(top+bottom)/2,pen)
            if(rows.isEmpty())return
        }
        val first=max(0,bound(from)-1)
        val last=min(rows.lastIndex,bound(Math.nextUp(until)))
        timeAxis.draw(c,pen,left,right,top,bottom,from,until,first,last)
        val offset=left-from*scale
        val window=TraceWindow(scale,offset,from,until,first,last,left,right,top,bottom,ordinate(0f),hi-lo)
        if(!prepareTraces(window))return
        val style=ui.curveStyle
        val performance=kind=="performance"
        val dotRadius=1.5f*u*style.widthScale(performance)
        c.save();c.clipRect(left,top-2*u,right,bottom+2*u)
        pen.style=Paint.Style.STROKE;pen.strokeJoin=Paint.Join.MITER;pen.strokeCap=Paint.Cap.ROUND
        for(i in signals.indices){
            val s=signals[i]
            if(s.key !in keys)continue
            pen.color=colors[i]
            style.applyTo(pen,u,performance)
            val path=layer.paths[i]?:continue
            c.drawPath(path,pen)
            if(layer.dots[i].isNotEmpty()){
                pen.style=Paint.Style.FILL
                for(pt in layer.dots[i])c.drawCircle(pt.x,pt.y,dotRadius,pen)
                pen.style=Paint.Style.STROKE
            }
        }
        c.restore()
        layer.extrema?.draw(c,ui.surface,style)
        if(cursor in rows.indices){
            markerX=x(rows[cursor][0]).coerceIn(left,right)
            inspection.render(c,markerX,top,bottom,width)
        }else markerX=Float.NaN
    }
    override fun onTouchEvent(e:MotionEvent):Boolean{
        if(rows.isEmpty())return false
        if(e.actionMasked==MotionEvent.ACTION_MOVE&&!moved&&!scrubbing&&e.pointerCount==1&&hypot(e.x-x0,e.y-y0)>ui.dp(14)){
            removeCallbacks(hold)
            if(e.eventTime-e.downTime>=180)hold.run()
        }
        when(e.actionMasked){
            MotionEvent.ACTION_DOWN->{
                x0=e.x;y0=e.y;previous=begin;moved=false
                scrubbing=cursor>=0&&abs(e.x-markerX)<ui.dp(14)
                if(scrubbing)parent.requestDisallowInterceptTouchEvent(true)
                else postDelayed(hold,350)
            }
            MotionEvent.ACTION_CANCEL->{removeCallbacks(hold);scrubbing=false}
            MotionEvent.ACTION_POINTER_DOWN->{
                removeCallbacks(hold);scrubbing=false;clearPoint()
                moved=true;parent.requestDisallowInterceptTouchEvent(true)
                if(e.pointerCount==2){
                    pinchWidth=distance(e);pinchSpan=span;pinchAt=begin+anchor(e)*span
                }
            }
            MotionEvent.ACTION_POINTER_UP->{
                previous=begin
                val leftOver=if(e.actionIndex==0)1 else 0
                x0=e.getX(leftOver);y0=e.getY(leftOver)
                if(e.pointerCount>2)pinchWidth=0f
            }
            MotionEvent.ACTION_MOVE->if(scrubbing&&e.pointerCount==1){
                selectPoint(e.x,e.y)
            }else if(e.pointerCount==2&&pinchWidth>0){
                cursor=-1;inspect()
                val minimum=if(kind=="discharge")60000.0 else 1000.0
                span=(pinchSpan*pinchWidth/distance(e)).coerceIn(min(1.0,minimum/max(1.0,lastDuration)),1.0)
                begin=(pinchAt-anchor(e)*span).coerceIn(0.0,1-span)
                invalidate()
            }else if(e.pointerCount==1&&abs(e.x-x0)>ui.dp(6)&&abs(e.x-x0)>abs(e.y-y0)){
                parent.requestDisallowInterceptTouchEvent(true);moved=true;cursor=-1
                inspect()
                begin=(previous+(x0-e.x)*span/plotWidth).coerceIn(0.0,1-span);invalidate()
            }
            MotionEvent.ACTION_UP->{
                removeCallbacks(hold)
                if(!moved){
                    performClick()
                    if(scrubbing||hitsCurve(e.x,e.y))selectPoint(e.x,e.y) else clearPoint()
                }
                scrubbing=false
            }
        }
        return true
    }
    override fun performClick():Boolean{super.performClick();return true}
}

private fun Design.plotTools()=box(true).apply{
    setPadding(dp(2),dp(2),dp(2),dp(2))
    background=round(if(dark)color("131C18") else color("F1F5F8"),11)
}

private fun Design.plotTool(tools:LinearLayout,label:String,dense:Boolean=false,click:()->Unit):TextView{
    if(tools.childCount>0)tools.put(View(app).apply{setBackgroundColor(hair)},13,1)
    val width=if(label.length==4)if(dense)54 else 60 else if(dense)34 else 39
    return tools.put(buttonText(label,11,ink,true).apply{
        gravity=Gravity.CENTER
        press(click)
    },-1,width)
}

private fun Design.styleFollow(button:TextView,kind:String,on:Boolean){
    val accent=recordAccent(kind)
    val fill=when{
        !on->surface
        kind!="charge"->(accent and 0xffffff) or (if(dark)0x38000000 else 0x20000000)
        else->color(if(dark)"193D2D" else "D9F1E9")
    }
    button.isSelected=on
    button.setTextColor(if(on)accent else ink)
    button.background=if(on)round(fill,9) else null
}

private fun legendKey(kind:String)=when(kind){
    "performance"->"acol.performance.selection"
    "history"->"battery_curves.legend.history.capacity"
    else->"battery_curves.legend.$kind"
}

internal fun Front.loadLegend(kind:String):DetailPart<JSONArray?>{
    val key=legendKey(kind)
    val result=DetailPart<JSONArray?>()
    database({
        val raw=store.pref(key)
        val saved=raw?.let{runCatching{JSONArray(it)}.getOrNull()}
        val extra=when(kind){
            "history"->"cycles"
            "game","discharge"->"temp"
            else->null
        }
        val flag="battery_curves.${kind}_${extra}_default_v1"
        if(extra!=null&&store.pref(flag)!="1"){
            if(saved!=null&&(0 until saved.length()).none{saved.optString(it)==extra}){
                saved.put(extra);store.save(key,saved.toString())
            }
            store.save(flag,"1")
        }
        saved
    },result::publish)
    return result
}

internal fun Front.plot(rows:List<DoubleArray>,signals:List<Signal>,kind:String,export:(()->Unit)?=null,active:Boolean=false,
                        container:LinearLayout=body,initial:CurveBounds?=null,duration:Long=0,
                        settings:DetailPart<JSONObject>?=null,legendData:DetailPart<JSONArray?>?=null,
                        clock:(Long)->String):Curve {
    val chart=Curve(this,signals,kind,clock)
    val history=chart.history
    val perf=kind=="performance"
    val battery=!history&&!perf
    chart.gapMask=when(kind){"discharge"->64;"charge","game"->3;else->0}
    val key=legendKey(kind)
    val selected=when(kind) {
        "performance"->signals.filter{it.key.endsWith("Freq")}.map{it.key}.toSet()
        "charge"->setOf("current","voltage","power","temp")
        "discharge","game"->setOf("rm","pct","voltage","power","temp","energy")
        else->signals.map {it.key}.toSet()
    }.toMutableSet()
    val keys=signals.map{it.key}+if(kind=="discharge"||kind=="game")listOf("screenOff") else emptyList()
    val title=when(kind){"history"->"健康趋势";"performance"->"性能曲线";"charge"->"充电曲线";else->"放电曲线"}
    val host=container.put(box())
    val header=host.put(box(true),38,gap=8).apply{setPadding(dp(16),0,dp(16),0)}
    val heading=header.put(box(),-2,0,1f)
    heading.put(text(title,14,ink,true).apply{setSingleLine()},20)
    if(battery){
        val plan=when(kind){"charge"->"充电原始采样";"game"->"游戏性能统计 · 实时功率";else->"按屏幕状态记录"}
        heading.put(text(if(active)plan else "已结束 · $plan",10,muted).apply{
            maxLines=1
            setAutoSizeTextTypeUniformWithConfiguration(px(8.5f),dp(10),1,android.util.TypedValue.COMPLEX_UNIT_PX)
        },15)
    }
    header.put(Space(app),1,6)
    val actions=header.put(plotTools(),36,-2)
    host.space(4)
    val legend=box().apply{setPadding(dp(16),dp(12),dp(16),dp(8))}
    val normalHeight=if(history)360 else ((app.windowManager.currentWindowMetrics.bounds.width()/unit)*.94f).roundToInt().coerceIn(320,480)
    host.put(chart,normalHeight)
    host.put(legend)
    val hint=if(history)"暂无电池历史数据" else "长按图例切换实际刻度；双指缩放、横向拖图、上下滑动页面"
    if(!perf&&(!history||rows.isEmpty()))host.label(hint,11,muted,gap=3).setPadding(dp(16),0,dp(16),dp(8))
    val cells=mutableListOf<LinearLayout>()
    var touched=false
    fun paintLegend(){
        chart.keys=selected
        cells.forEachIndexed{i,bar->
            val tone=chart.colors.getOrNull(i)?:muted
            val checked=keys[i] in selected
            val bg=(tone and 0xffffff) or (if(dark)0x28000000 else 0x14000000)
            bar.background=if(chart.axis==i)outline(bg,8,tone) else round(bg,8)
            bar.alpha=if(checked)1f else .65f
            (bar.getChildAt(0) as CheckIcon).bind(checked,tone)
            val scale=chart.labels.getOrNull(i).orEmpty()
            (bar.getChildAt(3) as TextView).update(scale)
            bar.isSelected=checked
        }
        chart.invalidate()
    }
    fun save(){
        touched=true;paintLegend()
        val data=JSONArray(selected.toList()).toString()
        database({store.save(key,data)}){}
    }
    for(pair in keys.indices.chunked(2)){
        if(legend.childCount>0)legend.space(5)
        legend.row {
            pair.forEachIndexed{j,i->
                if(j==1)put(Space(app),1,8)
                val tone=chart.colors.getOrNull(i)?:muted
                val bar=box(true).apply{
                    setPadding(dp(7),0,dp(7),0)
                    put(CheckIcon(chart.ui),13,13)
                    put(Space(app),1,4)
                    put(buttonText(chart.captions.getOrNull(i)?:"息屏投影",11,tone,true),-1,0,1f)
                    put(text("",10,tone).apply{letterSpacing=-.015f;gravity=Gravity.END or Gravity.CENTER_VERTICAL},-2,-2)
                    press {
                        if(!selected.add(keys[i])){selected.remove(keys[i]);if(chart.axis==i)chart.axis=-1}
                        chart.clearPoint();save()
                    }
                    if(i<signals.size)setOnLongClickListener{
                        chart.axis=if(chart.axis==i)-1 else i
                        selected.add(keys[i]);chart.clearPoint();save();true
                    }
                }
                cells+=put(bar,29,0,1f)
            }
            if(pair.size==1)put(Space(app),1,0,1f)
        }
    }
    val toolbar=mutableListOf<TextView>()
    fun TextView.highlight(on:Boolean){
        isSelected=on
        setTextColor(if(on)mint else ink)
        background=if(on)round(if(dark)color("193D2D") else color("D9F1E9"),9) else null
    }
    fun tool(label:String,click:()->Unit):TextView{
        val dense=active&&(kind=="game"||kind=="charge")
        return plotTool(actions,label,dense,click).also{if(label!="反向"&&label!="导出")toolbar.add(it)}
    }
    var follow:TextView?=null
    fun following(on:Boolean){
        follow?.let{
            it.update(if(on)"实时跟随" else "回到实时")
            styleFollow(it,kind,on)
        }
    }
    if(active){
        follow=tool("实时跟随"){following(chart.toggleFollow())}
        chart.inspecting={following(false)}
        following(true)
    }
    if(kind=="charge"||kind=="game"){
        lateinit var reverse:TextView
        reverse=tool("反向"){
            chart.reversed=!chart.reversed;chart.invalidate()
            val h=dp(if(chart.reversed)normalHeight*2-47 else normalHeight)
            if(!expanded)chart.layoutParams=chart.layoutParams.apply{height=h}
            reverse.highlight(chart.reversed)
        }
    }
    if(export!=null)tool("导出",export)
    tool("复位"){chart.reset();if(active)following(true)}
    tool("横屏全屏"){if(!expanded)expandPlot(chart,title,toolbar,cells,normalHeight,follow)}
    var bound=false
    (legendData?:loadLegend(kind)).receive{saved->
        if(saved!=null&&!touched){
            selected.clear()
            for(i in 0 until saved.length())if(saved.optString(i) in keys)selected.add(saved.optString(i))
            if(bound)paintLegend()
        }
    }
    fun grow(){
        val (capacity,energy)=chart.rangeGrowth()
        if(capacity>0||energy>0)request("grow_chart_ranges $capacity $energy"){response->
            response.optJSONObject("settings")?.let{chart.limits=it;chart.update(rows,selected)}
        }
    }
    var configured=false
    if(battery)(settings?:loadDetailPart{api("settings")}).receive{packet->
        configured=true
        chart.limits=packet.optJSONObject("settings")?:JSONObject()
        if(bound){chart.update(rows,selected);grow()}
    }
    chart.liveSamples=active
    chart.recordDuration=duration
    chart.onRange=::paintLegend
    chart.update(rows,selected,initial=initial)
    bound=true
    if(configured)grow()
    return chart
}

// Measure real label widths, including live range changes. Only overflow scrolls.
private fun Front.plotHeader(title:TextView,tools:LinearLayout,cells:List<LinearLayout>,cellHeight:Int):View {
    val inline=box(true)
    val overflow=box(true)
    val first=box(true)
    val second=HorizontalScrollView(app).apply{
        isHorizontalScrollBarEnabled=false
        addView(overflow)
    }
    val gap=dp(4)
    val h=dp(cellHeight)
    val toolHeight=32
    title.setPadding(0,0,dp(7),0)
    first.put(title,-2,-2)
    first.put(inline,-2,0,1f)
    first.put(tools,toolHeight,-2)
    for(cell in cells)overflow.addView(cell,LinearLayout.LayoutParams(-2,h).apply{rightMargin=gap})
    return object:LinearLayout(app){
        init{
            orientation=VERTICAL
            put(first,maxOf(toolHeight,cellHeight))
            put(second,cellHeight,gap=4)
        }
        override fun onMeasure(widthMeasureSpec:Int,heightMeasureSpec:Int){
            val free=MeasureSpec.makeMeasureSpec(0,MeasureSpec.UNSPECIFIED)
            val fixed=MeasureSpec.makeMeasureSpec(h,MeasureSpec.EXACTLY)
            title.measure(free,fixed)
            tools.measure(free,MeasureSpec.makeMeasureSpec(dp(toolHeight),MeasureSpec.EXACTLY))
            var remaining=MeasureSpec.getSize(widthMeasureSpec)-title.measuredWidth-tools.measuredWidth
            var count=0
            for(cell in cells){
                cell.measure(free,fixed)
                remaining-=cell.measuredWidth+gap
                if(remaining<0)break
                count++
            }
            while(inline.childCount>count){
                val cell=inline.getChildAt(inline.childCount-1)
                inline.removeView(cell)
                overflow.addView(cell,0)
            }
            while(inline.childCount<count){
                val cell=overflow.getChildAt(0)
                overflow.removeView(cell)
                inline.addView(cell)
            }
            second.visibility=if(count==cells.size)GONE else VISIBLE
            super.onMeasure(widthMeasureSpec,heightMeasureSpec)
        }
    }
}

// Rotate the plot only. Keep the Activity, watch and current zoom alive.
private fun Front.expandPlot(chart:Curve,heading:String,toolbar:List<TextView>,cells:List<LinearLayout>,height:Int,follow:TextView?){
    chart.clearPoint()
    val host=chart.parent as LinearLayout
    val pos=host.indexOfChild(chart)
    val oldScroll=scroll.scrollY
    val params=chart.layoutParams
    val placeholder=Space(app)
    val dlg=android.app.Dialog(app,android.R.style.Theme_Material_NoActionBar_Fullscreen)
    val content=box().apply{setBackgroundColor(surface);setPadding(dp(8),dp(6),dp(8),dp(6))}
    // Measure the plot in its final orientation before laying out the first frame.
    val frame=object:FrameLayout(app){
        override fun onMeasure(widthMeasureSpec:Int,heightMeasureSpec:Int){
            val w=MeasureSpec.getSize(widthMeasureSpec)
            val h=MeasureSpec.getSize(heightMeasureSpec)
            content.layoutParams.width=max(w,h)
            content.layoutParams.height=min(w,h)
            content.pivotX=0f;content.pivotY=0f
            content.rotation=if(h>w)90f else 0f
            content.translationX=if(h>w)w.toFloat() else 0f
            super.onMeasure(widthMeasureSpec,heightMeasureSpec)
        }
    }
    val tools=plotTools()
    val title=text(heading,12,ink,true)
    val mirrors=mutableListOf<Pair<TextView,TextView>>()
    for(button in toolbar){
        val exit=button.text=="横屏全屏"
        val copy=plotTool(tools,if(exit)"退出" else button.text.toString()){
            if(exit)dlg.dismiss() else button.performClick()
        }
        if(button===follow)styleFollow(copy,chart.kind,button.isSelected)
        if(!exit)mirrors+=button to copy
    }
    val sync=ViewTreeObserver.OnPreDrawListener{
        for((button,copy) in mirrors)if(copy.text!=button.text){
            copy.update(button.text.toString())
            if(button===follow)styleFollow(copy,chart.kind,button.isSelected)
        }
        true
    }
    content.viewTreeObserver.addOnPreDrawListener(sync)
    val parents=cells.map{Triple(it.parent as LinearLayout,(it.parent as ViewGroup).indexOfChild(it),it.layoutParams)}
    val labelParams=cells.map{it.getChildAt(2).layoutParams}
    for((i,cell) in cells.withIndex()){
        parents[i].first.removeView(cell)
        cell.getChildAt(2).layoutParams=LinearLayout.LayoutParams(-2,-2)
        val scale=cell.getChildAt(3)
        if(chart.signals.getOrNull(i)?.key=="pct")scale.visibility=View.GONE
        else if(i<chart.signals.size)scale.setPadding(dp(4),0,0,0)
    }
    chart.landscape=true
    content.put(plotHeader(title,tools,cells,if(chart.history)34 else 28))
    host.removeView(chart);host.addView(placeholder,pos,params)
    content.put(chart,0,-1,1f,gap=4)
    frame.addView(content)
    expanded=true
    chart.closeLandscape={dlg.dismiss()}
    dlg.setContentView(frame)
    dlg.window?.apply{
        setWindowAnimations(0)
        setBackgroundDrawable(android.graphics.drawable.ColorDrawable(surface))
        insetsController?.hide(WindowInsets.Type.systemBars())
    }
    dlg.setOnDismissListener {
        chart.closeLandscape=null
        if(content.viewTreeObserver.isAlive)content.viewTreeObserver.removeOnPreDrawListener(sync)
        content.removeView(chart);host.removeView(placeholder)
        params.height=dp(if(chart.reversed)height*2-47 else height)
        chart.clearPoint()
        chart.landscape=false
        host.addView(chart,pos,params)
        parents.forEachIndexed{i,(parent,index,layout)->
            val cell=cells[i]
            (cell.parent as? ViewGroup)?.removeView(cell)
            cell.getChildAt(2).layoutParams=labelParams[i]
            cell.getChildAt(3).apply{visibility=View.VISIBLE;setPadding(0,0,0,0)}
            parent.addView(cell,index,layout)
        }
        expanded=false
        if(host.isAttachedToWindow)scroll.post{if(host.isAttachedToWindow)scroll.scrollTo(0,oldScroll)}
    }
    dlg.show()
}
