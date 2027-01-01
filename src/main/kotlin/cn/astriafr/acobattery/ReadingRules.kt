package cn.astriafr.acobattery

import java.time.LocalDate
import java.util.Locale
import kotlin.math.*

internal object ReadingRules {
    data class GaugeSoc(val percent:Double,val label:String)
    fun batterySoc(rm:Double,battFcc:Double,gaugeSoc:Int):GaugeSoc?=when{
        battFcc.isFinite()&&battFcc>0&&rm in 0.0..battFcc -> {
            val percent=rm*100/battFcc
            GaugeSoc(percent,String.format(Locale.US,"%.1f%%",percent))
        }
        gaugeSoc in 0..100 -> GaugeSoc(gaugeSoc.toDouble(),"$gaugeSoc%")
        else -> null
    }
    fun validFccEstimate(mah:Double,error:Double)=mah.isFinite()&&mah>0&&error>0&&error<=3
    fun estimatedFcc(mah:Double,design:Double,error:Double):String {
        if(!validFccEstimate(mah,error))return "-"
        fun percent(n:Double)=String.format(Locale.US,"%.1f%%",n)
        val ratio=if(design.isFinite()&&design>0)"("+percent(mah*100/design)+")" else ""
        val uncertainty=if(error>1)"(±"+percent(error)+")" else ""
        return "${mah.roundToInt()}mAh$ratio$uncertainty"
    }
    const val HALF_CHARGE_CURRENT=1024
    private const val DISCHARGE_REBASE=128
    // Rebased discharge records mark the entire prefix after x=0, up to the new RM peak.
    fun initialSample(rows:List<DoubleArray>):DoubleArray? {
        var index=0
        while(index<rows.lastIndex && rows[index+1][6].toInt() and DISCHARGE_REBASE!=0)index++
        return rows.getOrNull(index)
    }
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
    // A charging plot shows the higher of the two simultaneously measured cells.
    // Keep summary/export/raw rows unchanged and fall back to recorded voltage when a cell is absent.
    fun chargeVoltagePoint(row:DoubleArray):DoubleArray{
        val first=row.getOrNull(8)?:Double.NaN
        val second=row.getOrNull(9)?:Double.NaN
        if(first !in 2200.0..4800.0||second !in 2200.0..4800.0)return row
        return row.copyOf().also{it[4]=maxOf(first,second)}
    }
    // CSV starts with an unscaled sample, just like the plot. Strip internal quality bits only after scaling.
    fun prepareBatteryExport(row:DoubleArray,cells:Int,kind:String,high:Boolean) {
        display(row,cells,kind,high)
        for(index in intArrayOf(4,8,9))row[index]/=1000.0
        val internalFlags=HALF_CHARGE_CURRENT or (if(kind=="game")768 else 512)
        row[6]=(row[6].toInt() and internalFlags.inv()).toDouble()
    }
    // Only transform the display buffer. Preserve unclassified/disabled samples.
    fun display(row:DoubleArray,cells:Int,kind:String,high:Boolean) {
        val flags=row[6].toInt()
        if(cells==2 && flags and (32 or 512)==0)row[3]*=2
        if(cells==1 && flags and (32 or HALF_CHARGE_CURRENT)==HALF_CHARGE_CURRENT)row[3]/=2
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
        var peak=max(2.0,current)
        var date=first
        while(date<=last){
            if(date!=day)peak=max(peak,loadPeak(date))
            date=date.plusDays(1)
        }
        // Three or four equal intervals, each a multiple of 0.5 Wh.
        maximum=min(ceil(peak/1.5)*1.5,ceil(peak/2.0)*2.0)
        return maximum
    }
}
