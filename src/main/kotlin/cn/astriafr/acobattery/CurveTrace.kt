package cn.astriafr.acobattery

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

internal class ScreenSections(val spans:List<LongRange>,transitions:List<Long>){
    val cuts=(transitions+spans.flatMap{listOf(it.first,it.last)}).distinct().sorted()
    private fun after(t:Double):Int {
        var a=0
        var b=spans.size
        while(a<b){
            val i=(a+b)/2
            if(spans[i].first<=t)a=i+1 else b=i
        }
        return a
    }
    // The backend sends [start, end). The wake timestamp is already screen-on.
    fun asleep(t:Double):Boolean {
        val a=after(t)
        return a>0&&t<spans[a-1].last
    }
    fun awakeMillis(from:Long,to:Long):Long {
        if(to<=from)return 0
        var ms=to-from
        var i=max(0,after(from.toDouble())-1)
        while(i<spans.size&&spans[i].first<to){
            val off=spans[i++]
            ms-=max(0L,min(to,off.last)-max(from,off.first))
        }
        return max(0L,ms)
    }
}

internal interface TraceSink {
    fun move(x:Double,y:Double)
    fun line(x:Double,y:Double)
    fun cubic(x1:Double,y1:Double,x2:Double,y2:Double,x:Double,y:Double)
    fun dot(x:Double,y:Double)
}

/** One pair per trace. Include only the visible part of an interval-average step. */
internal class TraceExtrema {
    class Point {
        var time=0.0
        var value=Double.NaN
        var anchor=Double.NaN
        fun set(t:Double,v:Double){time=t;value=v;anchor=v}
    }
    val high=Point()
    val low=Point()
    private var from=0.0
    private var until=0.0
    fun reset(left:Double,right:Double){
        from=left;until=right
        high.value=Double.NEGATIVE_INFINITY;low.value=Double.POSITIVE_INFINITY
    }
    fun add(t:Double,value:Double,start:Double=Double.NaN,includeInMinimum:Boolean=true){
        val x=if(start.isFinite()&&start<t){
            if(start>=until||t<=from)return
            (max(start,from)+min(t,until))*.5
        }else if(t>=from&&t<=until)t else return
        if(value>high.value)high.set(x,value)
        if(includeInMinimum&&value<low.value)low.set(x,value)
    }
}

// Work in elapsed milliseconds and native units. Only the final path goes to pixels.
internal class CurveTrace(private val sink:TraceSink){
    private class Points {
        var x=DoubleArray(64)
        var y=DoubleArray(64)
        var start=DoubleArray(64)
        var size=0
        fun add(t:Double,v:Double,from:Double=Double.NaN){
            if(size==x.size){
                x=x.copyOf(size*2);y=y.copyOf(size*2);start=start.copyOf(size*2)
            }
            x[size]=t;y[size]=v;start[size]=from;size++
        }
    }
    private val samples=Points()
    private val section=Points()
    private var slopes=DoubleArray(64)
    private var tangents=DoubleArray(64)

    fun draw(rows:List<DoubleArray>,first:Int,last:Int,column:Int,key:String,temperature:Boolean,
             discharge:Boolean,gapMask:Int,screen:ScreenSections,extrema:TraceExtrema?=null){
        val continuous=discharge&&(key=="voltage"||key=="power")
        val splitVoltage=continuous&&key=="voltage"&&screen.cuts.isNotEmpty()
        val steppedPower=continuous&&key=="power"
        val rawExtrema=if(splitVoltage||steppedPower)null else extrema
        val across=continuous||key=="tailRm"
        var a=first
        var b=last
        if(across){
            while(a>0&&!rows[a][column].isFinite())a--
            while(b<rows.lastIndex&&!rows[b][column].isFinite())b++
        }
        fun flush(){
            val p=samples
            if(p.size==0)return
            when{
                steppedPower->steps(p,extrema)
                splitVoltage&&p.x[0]<p.x[p.size-1]->voltage(p,screen,extrema)
                else->{
                    if(splitVoltage)extrema?.add(p.x[0],p.y[0])
                    if(temperature)soften(p,extrema)
                    smooth(p,key=="pct")
                }
            }
            if(p.size==1&&!p.start[0].isFinite())sink.dot(p.x[0],p.y[0])
            p.size=0
        }
        samples.size=0
        for(i in a..b){
            val row=rows[i]
            val value=row.getOrNull(column)?:Double.NaN
            if(!across&&(!value.isFinite()||gapMask!=0&&row[6].toInt() and gapMask!=0))flush()
            if(value.isFinite()){
                samples.add(row[0],value,if(continuous&&row[7]>0)row[0]-row[7] else Double.NaN)
                rawExtrema?.add(row[0],value)
            }
        }
        flush()
    }

    private fun steps(p:Points,extrema:TraceExtrema?){
        sink.move(if(p.start[0].isFinite())p.start[0] else p.x[0],p.y[0])
        for(i in 0 until p.size){
            val boundary=if(i>0&&p.start[i].isFinite())max(p.x[i-1],p.start[i]) else p.start[i]
            // This path is only for ordinary discharge power. Keep zero steps
            // in the path and in max selection, but never let them hide the minimum.
            extrema?.add(p.x[i],p.y[i],boundary,includeInMinimum=visiblePowerExtremum(p.y[i]))
            if(i>0&&p.start[i].isFinite()){
                sink.line(boundary,p.y[i-1]);sink.line(boundary,p.y[i])
            }
            sink.line(p.x[i],p.y[i])
        }
    }

    // Split at actual screen transitions. A late wake-up sample may finish the sleep interval.
    private fun voltage(p:Points,screen:ScreenSections,extrema:TraceExtrema?){
        val s=section
        var from=p.x[0]
        val last=p.x[p.size-1]
        var i=0
        var wasOff=false
        var tailX=Double.NaN
        var tailY=Double.NaN
        for(cut in 0..screen.cuts.size){
            val to=if(cut==screen.cuts.size)last else min(last,screen.cuts[cut].toDouble())
            if(to<=from)continue
            val begin=i
            while(i<p.size&&p.x[i]<to)i++
            val off=screen.asleep((from+to)/2)
            s.size=0
            if(off){
                if(wasOff&&tailX.isFinite())s.add(tailX,tailY)
                val end=if(p.x[i]==to||(p.start[i]+p.x[i])/2<=to)i+1 else i
                for(j in begin until end){
                    if(p.x[j]<=from||(p.start[j]+p.x[j])/2<from)continue
                    val right=min(p.x[j],to)
                    val prev=if(s.size>0)s.x[s.size-1] else Double.NaN
                    val left=if(s.size==0)from else if(p.start[j].isFinite())max(prev,p.start[j]) else prev
                    if(left<right&&(prev.isNaN()||left>prev))s.add(left,p.y[j])
                    if(prev.isNaN()||right>prev)s.add(right,p.y[j])
                }
                if(s.size==0)s.add(from,p.y[if(p.x[begin]==from)begin else max(0,begin-1)])
            }else{
                val end=if(to==last)i+1 else i
                if(begin<end&&from<p.x[begin])s.add(from,p.y[begin])
                for(j in begin until end)s.add(p.x[j],p.y[j])
            }
            if(s.size>0){
                if(s.x[s.size-1]<to)s.add(to,s.y[s.size-1])
                // Screen boundaries can move or suppress a raw voltage point.
                if(extrema!=null)for(j in 0 until s.size)extrema.add(s.x[j],s.y[j])
                if(tailX.isFinite()&&(tailX!=s.x[0]||tailY!=s.y[0]))sink.line(s.x[0],s.y[0])
                smooth(s,false,tailX.isFinite())
                tailX=s.x[s.size-1];tailY=s.y[s.size-1]
            }
            wasOff=off;from=to
            if(to==last)break
        }
    }

    private fun soften(p:Points,extrema:TraceExtrema?){
        var before=p.y[0]
        for(i in 1 until p.size-1){
            val y=p.y[i];val after=p.y[i+1]
            val dt=p.x[i+1]-p.x[i-1]
            if((before-y)*(after-y)>0&&max(abs(before-y),abs(after-y))<=.3+1e-10&&dt>0){
                p.y[i]=(y+before+(after-before)*(p.x[i]-p.x[i-1])/dt)/2
                // Keep the measured number, but position the label on the smoothed line.
                if(extrema!=null){
                    if(extrema.high.time==p.x[i])extrema.high.anchor=p.y[i]
                    if(extrema.low.time==p.x[i])extrema.low.anchor=p.y[i]
                }
            }
            before=y
        }
    }

    private fun plateaus(p:Points){
        if(p.size<3)return
        var a=0;var n=0
        while(a<p.size){
            var b=a
            while(b+1<p.size&&p.y[b+1]==p.y[a])b++
            if(a==0&&b==p.size-1){p.x[1]=p.x[b];p.size=2;return}
            p.x[n]=when{a==0->p.x[a];b==p.size-1->p.x[b];else->(p.x[a]+p.x[b])/2}
            p.y[n++]=p.y[a]
            a=b+1
        }
        p.size=n
    }

    private fun edge(a:Double,b:Double,ha:Double,hb:Double):Double {
        val v=((2*ha+hb)*a-ha*b)/(ha+hb)
        return when{v*a<=0->0.0;a*b<=0&&abs(v)>3*abs(a)->3*a;else->v}
    }

    private fun smooth(p:Points,quantized:Boolean,joined:Boolean=false){
        if(quantized)plateaus(p)
        val n=p.size-1
        val x=p.x;val y=p.y
        if(!joined)sink.move(x[0],y[0])
        if(n<1)return
        if(n>=slopes.size){slopes=DoubleArray(x.size);tangents=DoubleArray(x.size)}
        val d=slopes;val m=tangents
        fun width(i:Int)=max(1e-9,x[i+1]-x[i])
        for(i in 0 until n)d[i]=(y[i+1]-y[i])/width(i)
        m[0]=d[0];m[n]=d[n-1]
        for(i in 1 until n){
            val a=d[i-1];val b=d[i]
            m[i]=when{
                a*b<=0->0.0
                !quantized->2*a*b/(a+b)
                else->{
                    val l=2*width(i)+width(i-1);val r=width(i)+2*width(i-1)
                    (l+r)/(l/a+r/b)
                }
            }
        }
        if(quantized&&n>1){
            m[0]=edge(d[0],d[1],width(0),width(1))
            m[n]=edge(d[n-1],d[n-2],width(n-1),width(n-2))
        }
        for(i in 0 until n){
            if(d[i]==0.0){m[i]=0.0;m[i+1]=0.0;continue}
            val a=m[i]/d[i];val b=m[i+1]/d[i]
            val norm=a*a+b*b
            if(norm>9){val t=3/sqrt(norm);m[i]*=t;m[i+1]*=t}
        }
        for(i in 0 until n){
            val dx=(x[i+1]-x[i])/3
            sink.cubic(x[i]+dx,y[i]+m[i]*dx,x[i+1]-dx,y[i+1]-m[i+1]*dx,x[i+1],y[i+1])
        }
    }
}
