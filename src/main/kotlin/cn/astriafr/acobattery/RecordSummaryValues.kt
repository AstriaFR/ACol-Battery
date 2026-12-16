package cn.astriafr.acobattery

import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal val JSONObject.active get()=optInt("active")==1||optBoolean("active")

internal val JSONObject.hasDischargeRecord get()=
    optBoolean("recordingEnabled",true)&&optLong("normalSession")>0&&optInt("state",-1)==0

/** Both screens use the ordinary screen-on average, never instantaneous power. */
internal class DischargeEstimate(live:JSONObject,high:Boolean,average:Double,valid:Boolean){
    val wh=if(valid)ReadingRules.energy(live.optDouble("rm"),live.optDouble("voltage"),high) else Double.NaN
    val minutes=if(average.isFinite()&&average>0&&wh.isFinite())(wh/average*60).roundToInt() else -1
}

/** Same-instant cell mean. Column 4 is already a single-cell equivalent on fallback. */
internal fun finalVoltageMv(cells:Int,last:DoubleArray?):Int? {
    if(last==null||cells !in 1..2||last[6].toInt() and 32!=0)return null
    val a=last[8]
    val b=last[9]
    val mv=when{
        cells==2&&a.isFinite()&&b.isFinite()->(a+b)/2
        cells==1&&a.isFinite()->a
        else->last[4]
    }
    return mv.takeIf{it.isFinite()&&it>0}?.roundToInt()
}

/** Use the same rounded endpoints for the two numbers, their difference and the scale. */
internal class RecordRange(val first:Int?,val last:Int?) {
    val change=if(first!=null&&last!=null)last-first else null

    // Read left to right like the time row. A game can gain charge while plugged in.
    fun stripPercent(pct:Int,charge:Boolean)=if(!charge&&(change?:0)<=0)100-pct else pct

    fun display(column:Int,unit:String):String {
        val value=when(column){0->first;1->last;else->change}?:return "—"
        val sign=when{value<0->"−";column==2&&value>0->"+";else->""}
        val digits=if(abs(value)<1000)abs(value).toString() else String.format(Locale.US,"%,d",abs(value))
        return sign+digits+unit
    }
}

/** A live packet can be newer than the last sample. Completed records never use live readings. */
internal class RecordSummaryValues(record:JSONObject,live:JSONObject?,private val lastSample:DoubleArray?) {
    private val reading=live?.takeIf{record.active}
    private fun level(v:Double)=v.takeIf{it in 0.0..100.0}?.roundToInt()
    private fun capacity(v:Double)=v.takeIf{it.isFinite()&&it>=0}?.roundToInt()
    val levels=RecordRange(level(record.optDouble("pct_start")),
        reading?.let{level(it.optDouble("pct"))}?:level(record.optDouble("pct_end")))
    val capacities=RecordRange(capacity(record.optDouble("rm_start")),
        reading?.let{capacity(it.optDouble("rm"))}?:capacity(record.optDouble("rm_end")))
    val cells=reading?.optInt("cellCount",record.optInt("cell_count"))?:record.optInt("cell_count")
    val protocol=record.takeIf{it.optString("kind")=="charge"&&!it.isNull("charging_protocol")}
        ?.optString("charging_protocol")?.takeIf{it.isNotBlank()}?:"—"

    // A missing live cell must not be filled from a different instant.
    private fun sample(key:String,index:Int)=reading?.optDouble(key)?:lastSample?.getOrNull(index)?:Double.NaN
    val temperature=sample("temp",10)
    private val one=sample("cell1",8)
    private val two=sample("cell2",9)
    private val voltage=sample("voltage",4)
    val separateCells=cells==2&&(one.isFinite()||two.isFinite())
    val voltageText=run {
        fun volts(v:Double)=if(v.isFinite())String.format(Locale.US,"%.3f",v/1000) else "—"
        val mv=if(cells==1&&one.isFinite())one else voltage
        when{
            separateCells->volts(one)+" / "+volts(two)+" V"
            mv.isFinite()->volts(mv)+" V"
            else->"—"
        }
    }
}
