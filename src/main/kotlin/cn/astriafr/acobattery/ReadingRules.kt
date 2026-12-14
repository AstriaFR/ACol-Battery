package cn.astriafr.acobattery

import java.time.LocalDate
import kotlin.math.*

internal object ReadingRules {
    private const val DISCHARGE_REBASE=128
    // TrackRecorder invalidates all earlier intervals when unplugged RM reaches a new peak.
    // The incremental watch only includes the new samples, never those rewritten rows.
    fun reconcileRebase(previous:List<DoubleArray>,incoming:List<DoubleArray>):Boolean {
        if(incoming.none{it[6].toInt() and DISCHARGE_REBASE!=0})return false
        for(sample in previous)if(sample[0]>0){
            sample[5]=Double.NaN
            sample[6]=(sample[6].toInt() or DISCHARGE_REBASE).toDouble()
        }
        return true
    }
    private val normal=intArrayOf(3875,3855,3820,3795,3768,3742,3718,3692,3665,3640,3612,3582,3550,3520,3490,3460,3430,3400,3370,3340,3310,3280,3250,3210,3180,3150,3120,3080,3040,3000)
    private val tail=intArrayOf(2925,2850,2780,2700)
    private fun interp(values:IntArray,d:Int,step:Int):Int {
        val i=d/step
        return if(d%step==0)values[i] else (values[i]+(values[i+1]-values[i])*(d%step).toDouble()/step).roundToInt()
    }
    fun energy(rm:Double,mv:Double,high:Boolean):Double {
        if(!rm.isFinite()||!mv.isFinite()||rm<0||mv<=0)return Double.NaN
        val cv=(mv/10).roundToInt()
        val mean=when {
            cv>=300 -> interp(normal,(445-cv).coerceAtLeast(0),5)-if(high)75 else 0
            high&&cv>=270 -> interp(tail,300-cv,10)
            else -> cv*10
        }
        return rm*mean/1_000_000
    }
    // Only transform the display buffer. Preserve unclassified/disabled samples.
    fun display(row:DoubleArray,cells:Int,kind:String,high:Boolean) {
        val flags=row[6].toInt()
        if(cells==2 && flags and (32 or 512)==0)row[3]*=2
        val charging=row[12]==1.0 || (!row[12].isFinite()&&row[5]<0)
        if(kind!="charge" && cells>0 && flags and 32==0 && !(kind=="game" && (charging||flags and 256!=0)))
            row[11]=energy(row[1],row[4],high)
    }
}

/** One scale for an entire record snapshot, shared by the pager's sequential I/O tasks. */
internal class RecordEnergyScale(private val first:LocalDate,private val last:LocalDate){
    private var maximum=0.0
    fun axis(day:LocalDate,current:Double,loadPeak:(LocalDate)->Double):Double{
        if(maximum>0)return maximum
        var peak=max(.03,current)
        var date=first
        while(date<=last){
            if(date!=day)peak=max(peak,loadPeak(date))
            date=date.plusDays(1)
        }
        val step=10.0.pow(floor(log10(peak/3)))
        maximum=ceil(peak/(3*step))*3*step
        return maximum
    }
}
