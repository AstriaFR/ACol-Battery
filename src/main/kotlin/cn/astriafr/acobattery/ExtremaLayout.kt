package cn.astriafr.acobattery

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil

/** Power labels have two decimals, so magnitudes below half a hundredth display as zero. */
internal fun visiblePowerExtremum(value:Double)=value.isFinite()&&abs(value)>=.005

internal fun extremumText(key:String,value:Double,unit:String,digits:Int):String {
    if(!value.isFinite())return ""
    fun format(v:Double,n:Int)=String.format(Locale.US,"%.${n}f",v)
    return when(key){
        "voltage"->format(value/1000,3)+"V"
        "current"->format(value/1000,3).trimEnd('0').trimEnd('.')+"A"
        "power"->if(visiblePowerExtremum(value))format(value,2)+"W" else ""
        else->{
            val number=format(value,digits)
            (if(unit=="MHz"||unit=="FPS"||unit=="%")number.removeSuffix(".0") else number)+unit
        }
    }
}

/** Screen coordinates, shared by the placement pass and subsequent cursor redraws. */
internal class ExtremumLabel(val above:Boolean,val color:Int) {
    var text=""
    var value=Double.NaN
    var width=0f
    var x=0f
    var y=0f
    var left=Float.NaN
    var top=0f
}

/** A summed-area table over a reduced copy of the visible curves. Each candidate costs four lookups. */
internal class ExtremaLayout(private val unit:Float,private val height:Float) {
    val cell=3f*unit
    var stride=0
        private set
    val offset get()=stride+1
    private var rows=0
    private var ink=IntArray(0)

    fun pixels(width:Int,height:Int):IntArray {
        stride=width+1
        rows=height
        val size=stride*(rows+1)
        if(ink.size<size)ink=IntArray(size)
        return ink
    }

    // The first row and column are reserved for a zero border.
    private fun integrate(){
        ink.fill(0,0,stride)
        for(y in 1..rows){
            var sum=0
            ink[y*stride]=0
            for(i in y*stride+1 until (y+1)*stride){
                if(ink[i]!=0)sum++
                ink[i]=ink[i-stride]+sum
            }
        }
    }

    private fun coverage(x:Float,y:Float,width:Float):Int {
        val l=(x/cell).toInt().coerceIn(0,stride-1)
        val t=(y/cell).toInt().coerceIn(0,rows)*stride
        val r=ceil((x+width)/cell).toInt().coerceIn(l,stride-1)
        val b=ceil((y+height)/cell).toInt().coerceIn(0,rows)*stride
        return ink[b+r]-ink[b+l]-ink[t+r]+ink[t+l]
    }

    fun arrange(labels:List<ExtremumLabel>,left:Float,right:Float,top:Float,bottom:Float){
        integrate()
        for(i in labels.indices){
            val tag=labels[i]
            tag.left=Float.NaN
            val w=tag.width
            if(w+4*unit>right-left)continue
            var best=Float.POSITIVE_INFINITY
            // Search both sides, with small horizontal steps first. Clamp at the plot edges.
            search@for(row in 0..1)for(side in 0..1){
                val above=(side==0)==tag.above
                val gap=3*unit+row*(height+2*unit)
                val y=if(above)tag.y-gap-height else tag.y+gap
                if(y<top+unit||y+height>bottom-unit)continue
                for(col in 0..4){
                    val offset=((col+1)/2)*(w*.25f+unit)*(if(col%2==0)1 else -1)
                    val x=(tag.x-w/2+offset).coerceIn(left+2*unit,right-2*unit-w)
                    val distance=abs(x+w/2-tag.x)+gap-3*unit+side*3*unit
                    if(distance>=best)continue
                    var score=distance+coverage(x-left,y-top,w)*4*unit
                    if(score>=best)continue
                    for(j in labels.indices){
                        val other=labels[j]
                        if(j<i&&other.left<x+w+2*unit&&other.left+other.width>x-2*unit&&
                            other.top<y+height+2*unit&&other.top+height>y-2*unit){
                            score+=200*unit
                        }
                        if(other.x>x-2*unit&&other.x<x+w+2*unit&&other.y>y-2*unit&&other.y<y+height+2*unit)
                            score+=35*unit
                    }
                    if(score<best){
                        best=score;tag.left=x;tag.top=y
                        if(score==0f)break@search
                    }
                }
            }
        }
    }
}
