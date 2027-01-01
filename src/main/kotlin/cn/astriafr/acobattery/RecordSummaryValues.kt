package cn.astriafr.acobattery

import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal val JSONObject.active get()=optInt("active")==1||optBoolean("active")
internal val JSONObject.kind get()=if(optDouble("fast_seconds")>0)"game" else getString("kind")

internal val JSONObject.hasDischargeRecord get()=
    optBoolean("recordingEnabled",true)&&optLong("normalSession")>0&&optInt("state",-1)==0

/** Home follows the daemon's average-power snapshot. Detail uses the live sample clock. */
internal class EstimateRefresh {
    private var session=-1L
    private var last=-1L
    private var next=0L
    private var lastSnapshot:Long?=null
    private var usable=false
    private var high=false

    fun reset(){session=-1L}

    fun due(id:Long,now:Long,age:Long,valid:Boolean,profile:Boolean,snapshot:Long?=null):Boolean{
        if(session==id&&valid==usable&&profile==high&&now>=last&&snapshot==lastSnapshot&&
            (snapshot!=null||now<next))return false
        session=id
        last=now
        lastSnapshot=snapshot
        next=now+if(age<60_000)3_000 else 15_000
        usable=valid
        high=profile
        return true
    }
}

/** Limit Wh text updates, not the underlying battery samples or the runtime estimate. */
internal class LiveWhRefresh {
    private data class Scope(val id:Long,val available:Int,val high:Boolean)
    private var scope:Scope?=null
    private var last=0L

    fun reset(){scope=null}

    fun due(now:Long,id:Long,available:Int,high:Boolean):Boolean{
        val current=Scope(id,available,high)
        if(current==scope&&now>=last&&now-last<15_000L)return false
        scope=current
        last=now
        return true
    }
}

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
internal class RecordRange(val first:Int?,val last:Int?,private val tenths:Boolean=false) {
    val change=if(first!=null&&last!=null)last-first else null

    // Read left to right like the time row. A game can gain charge while plugged in.
    fun stripPercent(pct:Int,charge:Boolean)=if(!charge&&(change?:0)<=0)100-pct else pct

    fun display(column:Int,unit:String):String {
        val value=when(column){0->first;1->last;else->change}?:return "—"
        val sign=when{value<0->"−";column==2&&value>0->"+";else->""}
        val digits=when{
            tenths->String.format(Locale.US,"%.1f",abs(value)/10.0)
            abs(value)<1000->abs(value).toString()
            else->String.format(Locale.US,"%,d",abs(value))
        }
        return sign+digits+unit
    }
}

/** Live adapter details are independent of measured battery power and the session peak. */
internal class LiveCharge(reading:JSONObject){
    private val handshake=reading.optJSONObject("handshake")?.takeIf{it.optInt("mw") in 100..300000}
    private val source=handshake?.optString("source")
    val receiver=reading.optBoolean("wirelessRx")||source=="wireless"
    val showUsbMeasurements=run {
        val mv=reading.optDouble("usbInputVoltage")
        !receiver&&!reading.optBoolean("wirelessOverlap")&&reading.optDouble("usbInputCurrent").isFinite()&&
            (reading.optString("targetInputCurrentSource")=="WIRED_ICL"||mv>0&&mv<=5400)
    }
    val showTargetInput=!showUsbMeasurements&&reading.optDouble("targetInputCurrent").isFinite()
    val reverse=when(reading.optString("wirelessTx")){
        "enable"->"等待连接"
        "charging"->"正在反充"+(reading.optInt("wirelessTxMw").takeIf{it>0}?.let{" · "+units(it)+" W"}?:"")
        else->null
    }
    val sourceLabel=when(source){
        "reference"->"驱动参考"
        "profile"->"协议档位"
        "wireless"->"无线档位"
        else->""
    }
    val powerLabel=if(receiver)"无线档位功率" else when(source){
        "reference"->"驱动参考功率"
        else->"协商功率"
    }
    val protocol=run {
        val name=if(reading.isNull("chargingProtocol"))"" else reading.optString("chargingProtocol")
        val usb=reading.optDouble("usbInputVoltage")
        when{
            reading.optBoolean("wirelessOverlap")->"有线 / 无线接入"
            reading.optBoolean("wirelessHolding")->"无线连接保持"
            receiver->reading.optString("wirelessProtocol","").ifBlank{
                if(reading.optBoolean("wirelessRx")&&name.isNotBlank())name else "无线充电"
            }
            name.isBlank()->"—"
            usb>0&&usb<5400&&name in listOf("USB PD PPS","VOOC","SUPERVOOC","UFCS")->"$name(5V)"
            else->name
        }
    }
    private fun units(value:Int)=java.math.BigDecimal.valueOf(value.toLong(),3).stripTrailingZeros().toPlainString()
    val watts=handshake?.let{units(it.getInt("mw"))}
    val pair=handshake?.let{
        val mv=it.optInt("mv");val ma=it.optInt("ma")
        if(mv>0&&ma>0)units(mv)+"V"+units(ma)+"A" else null
    }
    val fullPower get()=watts?.let{(pair?.plus(" ")?:"")+it+"W"}?:"—"
}

/** Shared by the record summary and the expanded charging notification. */
internal object ChargeProtocolText {
    @JvmStatic fun format(protocol:String?,mw:Long):String {
        val name=when(protocol){
            null,"—"->return "—"
            "USB PD PPS"->"PPS"
            "SUPERVOOC"->"SVOOC"
            "无线快充 PD_65W"->if(mw in 100L..300000L)"无线 PD" else "无线 PD_65W"
            else->protocol.takeIf{it.isNotBlank()}?:return "—"
        }
        if(mw !in 100L..300000L)return name
        val watts=String.format(Locale.US,"%.1f",mw/1000.0).removeSuffix(".0")
        return "$name ${watts}W"
    }

    @JvmStatic fun compact(detail:String):String = detail
        .replace("AIRSUPERVOOC","AirSVOOC")
        .replaceFirst(Regex(" (?=\\d+(?:\\.\\d+)?W$)"),"")
}

/** A live packet can be newer than the last sample. Completed records never use live readings. */
internal class RecordSummaryValues(record:JSONObject,live:JSONObject?,samples:List<DoubleArray>,high:Boolean) {
    private val lastSample=samples.lastOrNull()
    private val reading=live?.takeIf{record.active}
    private fun level(v:Double)=v.takeIf{it in 0.0..100.0}?.roundToInt()
    private fun capacity(v:Double)=v.takeIf{it.isFinite()&&it>=0}?.roundToInt()
    val levels=RecordRange(level(record.optDouble("pct_start")),
        reading?.let{level(it.optDouble("pct"))}?:level(record.optDouble("pct_end")))
    private val startRm=record.optDouble("rm_start")
    private val liveRm=reading?.optDouble("rm")?.takeIf{it.isFinite()&&it>=0}
    private val endRm=liveRm?:record.optDouble("rm_end")
    val capacities=RecordRange(capacity(startRm),capacity(endRm))
    val cells=reading?.optInt("cellCount",record.optInt("cell_count"))?:record.optInt("cell_count")
    // Quantize both displayed endpoints before subtracting; all three use integer tenths of Wh.
    val energyTenths=if(record.kind=="charge")null else run {
        fun storedVoltage(row:DoubleArray?)=if(row!=null&&record.optInt("cell_count")>0&&row[6].toInt() and 32==0)
            row[4] else Double.NaN
        fun estimate(rm:Double,mv:Double)=ReadingRules.energy(rm,mv,high).takeIf{it.isFinite()}?.let{
            val hundredths=(it*100).roundToInt()
            ((hundredths.toLong()+5)/10).toInt()
        }
        val startMv=storedVoltage(ReadingRules.initialSample(samples))
        val endMv=when{
            liveRm==null->storedVoltage(lastSample)
            cells>0->reading?.optDouble("voltage")?:Double.NaN
            else->Double.NaN
        }
        RecordRange(estimate(startRm,startMv),estimate(endRm,endMv),tenths=true)
    }
    val protocol=if(record.optString("kind")=="charge"&&!record.isNull("charging_protocol"))
        ChargeProtocolText.format(record.optString("charging_protocol"),record.optLong("charging_power_mw")) else "—"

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
