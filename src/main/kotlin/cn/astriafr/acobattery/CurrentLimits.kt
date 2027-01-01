package cn.astriafr.acobattery

import org.json.JSONObject

internal val currentNames=linkedMapOf(
    "WIRED_FCC" to "普通有线电池电流","WIRED_ICL" to "普通有线输入电流",
    "PPS_CURR" to "PPS","UFCS_CURR" to "UFCS","VOOC_CURR" to "VOOC / SUPERVOOC",
    "WLS_NOR_ICL" to "普通无线输入电流","WLS_NOR_FCC" to "普通无线电池电流","WLS_FCC" to "无线快充"
)

internal class CurrentLimit(val key:String,node:JSONObject,thermal:JSONObject?=null){
    private val block=node.optString("disabledBy","")
    val disabled=block.isNotBlank()
    private val ma=node.optLong(if(key.startsWith("WLS_"))"ma" else "effective",-1)
    val value=when{
        disabled->"禁用"
        node.optBoolean("missing")->"接口缺失"
        ma<0->"—"
        else->"$ma mA"
    }
    private val voterText=if(disabled)block else when(val voter=node.optString("source","")){
        "","none"->""
        "DEBUG_FORCE_CLIENT"->"强制覆盖 · $voter"
        "COOL_DOWN_VOTER"->"温控限流 · $voter"
        "BATT_TEMP_VOTER"->"电池温度 · $voter"
        "LED_ON_VOTER"->"亮屏限流 · $voter"
        "SLOW_CHG_VOTER"->"慢充 · $voter"
        "SPEC_VOTER"->"规格限制 · $voter"
        "MAX_VOTER"->"最大电流 · $voter"
        else->voter
    }
    val source=node.optString("fullVote","").let{full->
        val advanced=thermal?.takeIf{!disabled&&it.optString("advancedNode")==key&&it.optInt("advancedOutput")>0}
        listOfNotNull(voterText,if(full.isNotBlank())"判满投票 · $full" else null,
            advanced?.let{it.optString("advancedSource")+" · "+it.optInt("advancedOutput")+" mA"}
        ).filter{it.isNotBlank()}.joinToString("\n")
    }
}

internal fun currentLimits(packet:JSONObject):List<CurrentLimit> = currentNames.keys.mapNotNull{key->
    val group=if(key.startsWith("WLS_"))"wireless" else "nodes"
    packet.optJSONObject(group)?.optJSONObject(key)?.takeUnless{it.optBoolean("missing")}?.let{CurrentLimit(key,it,packet.optJSONObject("chargeThermal"))}
}
