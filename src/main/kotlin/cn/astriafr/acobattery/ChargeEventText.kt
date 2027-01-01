package cn.astriafr.acobattery

import org.json.JSONObject
import java.util.Locale

internal enum class EventTone { CONTROL, HEAT, PROTECTION, RECOVERY, EXIT }
internal data class ThermalCut(val fromMa:Int,val toMa:Int)
internal data class ChargeEventText(val time:String,val title:String,val value:String,val detail:String,val tone:EventTone,
    val thermalCut:ThermalCut?=null) {
    fun compactLine()=listOf(time,detail.replace("   ·   ","  "),value).filter{it.isNotEmpty()}.joinToString("  ")
}

/** One consecutive run in the timeline. Only raw "thermal" events may extend it. */
internal class ChargeEventRun(first:ChargeEventText) {
    private val entries=mutableListOf(first)
    val items:List<ChargeEventText> get()=entries
    var expanded=false
        private set
    fun append(next:ChargeEventText):Boolean {
        if(entries.first().thermalCut==null||next.thermalCut==null)return false
        entries.add(next)
        return true
    }
    fun toggle(){if(entries.size>1)expanded=!expanded}
    fun header():ChargeEventText {
        val first=entries.first()
        if(entries.size==1)return first
        val last=entries.last()
        val from=first.thermalCut!!.fromMa
        val to=last.thermalCut!!.toMa
        val value=if(from<=0&&to<=0)"" else "${if(from>0)amps(from) else "—"} → ${if(to>0)amps(to) else "—"} A"
        return first.copy(value=value,detail="${first.time}–${last.time} · ${entries.size} 次 · ${if(expanded)"收起 ▴" else "展开 ▾"}")
    }
}

private fun eventTime(ms:Long):String {
    val seconds=ms.coerceAtLeast(0)/1000
    val tail=String.format(Locale.US,"%02d:%02d",seconds/60%60,seconds%60)
    return if(seconds>=3600)"${seconds/3600}:$tail" else tail
}

private fun amps(ma:Int):String {
    val decimals=(ma%1000).toString().padStart(3,'0').trimEnd('0')
    return if(decimals.isEmpty())"${ma/1000}" else "${ma/1000}.$decimals"
}

private fun protectionTitle(source:String)=when(source){
    "IBUS_OVER_VOTER"->"母线过流保护"
    "IBAT_OVER_VOTER"->"电池过流保护"
    "PPS_IBAT_ABNOR_VOTER"->"电池电流异常"
    "DUAL_CELLS_PROTECTION_VOTER"->"双电芯保护"
    "VBUS_ADJ_RETRY_VOTER"->"母线调压异常"
    "SVOOC_CURR_OCP_VOTER"->"过流保护"
    "BTB_TEMP_OVER_VOTER"->"连接器过温"
    "CP_OFFLINE_VOTER"->"电荷泵离线"
    "CP_FAULT_VOTER"->"电荷泵故障"
    "TIMEOUT_VOTER"->"充电超时"
    "NO_DATA_VOTER"->"驱动数据异常"
    else->if("OCPB" in source)"过流保护" else null
}

private fun limitTitle(source:String)=when(source){
    "ADAPTER_IMAX_VOTER","PR_ADAPTER_LIMIT_VOTER"->"适配器限流"
    "CABLE_MAX_VOTER"->"线缆限流"
    "USBTEMP_VOTER"->"USB 温控限流"
    else->"厂商限流"
}

internal fun chargeEventText(row:JSONObject):ChargeEventText {
    val time=eventTime(row.optLong("x"))
    val mode=row.optString("mode")
    val from=row.optInt("from_ma")
    val to=row.optInt("to_ma")
    val mv=row.optInt("mv")
    val reason=row.optString("reason")
    val output=if(to>0)"${amps(to)} A" else ""
    val change=if(from>0&&to>0&&from!=to)"${amps(from)} → $output" else output
    fun temps()=listOf("batt" to "电池","skin" to "壳温").mapNotNull{(key,label)->
        if(row.isNull(key))null else label+" "+String.format(Locale.US,"%.1f ℃",row.optInt(key)/10.0)
    }.joinToString("   ·   ")
    fun line(title:String,value:String,detail:String,tone:EventTone)=ChargeEventText(time,title,value,detail,tone)
    val kind=row.optString("kind")
    return when(kind){
        "start"->line(mode.substringBefore(" · ")+"接管","请求 $output",reason.ifEmpty{"最高单芯 $mv mV"},EventTone.CONTROL)
        "thermal"->ChargeEventText(time,"温控降流",change,temps(),EventTone.HEAT,ThermalCut(from,to))
        "thermal_rise"->line("温控回升",change,temps(),EventTone.CONTROL)
        "voltage"->line("电压降流",change,"最高单芯 $mv mV",EventTone.HEAT)
        "voltage_clamp"->line("电压保护降流",change,"最高单芯 $mv mV",EventTone.PROTECTION)
        "limit","fault"->{
            val protection=protectionTitle(reason)
            line(protection?:limitTitle(reason),if(to>0)"上限 $output" else "",reason,
                if(protection!=null)EventTone.PROTECTION else EventTone.HEAT)
        }
        "tfg"->line("TFG 限流","上限 $output",temps(),EventTone.HEAT)
        "cv"->line("进入恒压",change,"最高单芯 $mv mV",EventTone.CONTROL)
        "float"->line("进入浮充","请求 $mv mV","",EventTone.CONTROL)
        "float_exit"->line("退出浮充",if(from>0)"${from}mA退出" else "","",EventTone.EXIT)
        "protocol_full"->{
            val zone=when(reason){
                "CHG_FULL_COOL_VOTER"->"低温"
                "CHG_FULL_WARM_VOTER","WARM_FULL_VOTER"->"高温"
                else->""
            }
            val sample=buildList{
                if(mv>0)add("最高单芯 $mv mV")
                if(!row.isNull("from_ma"))add("电流 $from mA")
            }.joinToString("   ·   ")
            line("$mode 判满标记",zone,if(sample.isEmpty())"" else "判满前   ·   $sample",EventTone.CONTROL)
        }
        "warm","hot"->line("$mode 进入 ${kind.uppercase(Locale.US)}",temps(),"",EventTone.PROTECTION)
        "drop","interruption"->{
            val volts=reason.toIntOrNull()?.let{String.format(Locale.US,"%.2f → %.2f V",it/1000.0,mv/1000.0)}.orEmpty()
            line(if(kind=="drop")"快充跌至 5 V" else "充电中断",volts,"电池电流 $from → $to mA",EventTone.PROTECTION)
        }
        "charge_back","fast_back"->{
            val power=reason.substringAfter(' ',"")
            line(if(kind=="fast_back")"快充恢复" else "充电恢复","历时 ${reason.substringBefore(' ')} 秒",
                if(power.isEmpty())"" else "电池功率 $power W",EventTone.RECOVERY)
        }
        "imbalance"->line("双芯压差过大","$mv mV","电芯电压 $reason mV",EventTone.HEAT)
        "stall"->line("升流响应不足","持续 $reason 秒","请求 ${amps(from)} A   ·   等效实测 $output",EventTone.HEAT)
        "bus"->line("母线保护","$mv mV","电流上限 $output",EventTone.PROTECTION)
        "trip"->line("硬断保护",change,"上限收紧   ·   输入电压 $mv mV",EventTone.PROTECTION)
        "reset"->{
            val peak=if(from>0)"持续峰值 ${amps(from)} A   ·   " else ""
            line("发起重协商",reason,peak+"等效电流 $output",EventTone.RECOVERY)
        }
        "resumed"->line("快充恢复","$mv mV",reason,EventTone.RECOVERY)
        "recovered"->{
            val fraction=if(from>0)"峰值的 ${(to*100L+from/2)/from}%" else output
            line("电流恢复",fraction,"持续峰值 ${amps(from)} A   ·   等效电流 $output",EventTone.CONTROL)
        }
        "exit"->when(reason){
            "温控暂停充电"->line("温控暂停","",temps(),EventTone.PROTECTION)
            "电压保护暂停"->line("电压保护暂停","","最高单芯 $mv mV",EventTone.PROTECTION)
            else->{
                val voter=reason.substringAfterLast(' ')
                val protection=protectionTitle(voter)
                if(protection!=null)line(protection,"退出接管",voter,EventTone.PROTECTION)
                else line("退出接管","",reason,if(reason.contains("保护")||reason.contains("暂停")||
                    reason.contains("超时")||reason.contains("无响应")||reason.contains("掉压")||
                    reason.startsWith("5 V 输入")||reason.startsWith("电压回落，等待快充恢复"))EventTone.PROTECTION else EventTone.EXIT)
            }
        }
        else->line("充电事件","",reason,EventTone.EXIT)
    }
}
