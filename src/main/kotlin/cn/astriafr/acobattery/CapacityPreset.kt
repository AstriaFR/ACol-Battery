package cn.astriafr.acobattery

import org.json.JSONObject

internal class ParameterFieldState(node:JSONObject?,fallbackLimit:Int,interval:Boolean,val managed:Boolean){
    val min=if(interval)500 else node?.optInt("min",0)?:0
    val limit=if(interval)20000 else node?.optInt("max",fallbackLimit)?:fallbackLimit
    val forced=node?.optBoolean("forced")==true
    val raw=node?.optString(if(forced)"forceValue" else "effective")?.toIntOrNull()
    val missing=node==null||node.optBoolean("missing")||node.optBoolean("controlMissing")
    val canEdit=!missing&&node?.opt("forced") is Boolean&&(forced||limit>0)&&!managed
}

// The driver's stepped adjustment can take several updates to reach its target.
internal fun floatDecrementAdjusted(nodes:JSONObject):Boolean {
    val actual=nodes.optJSONObject("FV_DEC")?:return false
    val adjustment=nodes.optJSONObject("DEC_DELTA")?:return false
    if(actual.optBoolean("missing")||adjustment.optBoolean("missing"))return false
    val factory=actual.optInt("factoryMv",-1)
    val live=actual.optInt("effective",-1)
    val delta=adjustment.optInt("effective",0)
    if(factory !in 0..150||live !in 0..150||delta !in -100..100)return false
    val change=factory-live
    return if(delta>0)change in 1..delta else change in delta..-1
}

internal fun reserveSocAdjusted(display:String,stock:Int,zeroVerified:Boolean=false):Boolean {
    val current=display.toIntOrNull()?:return false
    return stock in 1..5&&(current in 1..5||current==0&&zeroVerified)&&current!=stock
}

/** Only include settings which can currently be written by the parameter page. */
internal class CapacityPreset(data:JSONObject,model:String?,profile:JSONObject=data){
    val pending=linkedMapOf<String,Int>()
    private val recommended=linkedMapOf<String,Int?>()
    val summary get()=recommended.values.joinToString("/"){it?.toString()?:"—"}
    companion object { const val RESERVE_SOC="reserveSoc" }
    val hasFloatVoltage get()=recommended["FV_MAX"]!=null

    init {
        val low=data.optBoolean("highDesignCapacity")
        val nodes=data.getJSONObject("nodes")
        val managed=data.optJSONObject("chargeThermal")?.optBoolean("floatVoltageOwned")==true
        // Only the entry snapshot includes the device-tree values.
        val fastDropMv=profile.optInt("fastDropSocMv").takeIf{it in 1..9999}
        val recommendDischargeVoltage=!"PJX110".equals(model?.trim(),ignoreCase=true)&&
            (fastDropMv!=null||data.optString("batteryType").contains("silicon",ignoreCase=true))
        val (termMv,shutdownMv)=when{
            fastDropMv==null->if(low)2600 to 2500 else 2850 to 2750
            low->maxOf(2500,fastDropMv-50) to maxOf(2400,fastDropMv-150)
            else->maxOf(2700,fastDropMv-50) to maxOf(2600,fastDropMv-150)
        }
        val targets=linkedMapOf(
            "GAUGE_TERM_VOLTAGE" to termMv.takeIf{recommendDischargeVoltage},
            "GAUGE_SHUTDOWN_VOLTAGE" to shutdownMv.takeIf{recommendDischargeVoltage},
            "DEC_DELTA" to 40,
            "FV_MAX" to profile.optInt("recommendedFvMax")
        )
        for((key,target) in targets){
            val node=nodes.optJSONObject(key)
            val forced=node?.optBoolean("forced")==true
            if(target==null||node==null||node.optBoolean("missing")||node.optBoolean("controlMissing")||node.isNull("forced")||
                key=="FV_MAX"&&(managed||target<=0)||target !in node.optInt("min")..node.optInt("max")||
                key!="DEC_DELTA"&&(node.optInt("effective")<=0||forced&&node.optInt("forceValue")<=0))recommended[key]=null
            else {
                recommended[key]=target
                if(!forced||node.optInt("forceValue")!=target)pending[key]=target
            }
        }
        val reserve=data.optJSONObject(RESERVE_SOC)
        if(reserve!=null&&reserve.optBoolean("editable")){
            recommended[RESERVE_SOC]=1
            if(reserve.optString("display")!="1")pending[RESERVE_SOC]=1
        }
    }
}

/** Recheck the driver before writing. Never undo earlier votes over a newer external setting. */
internal fun submitPreset(model:String?,api:(String)->JSONObject):String? {
    fun snapshot()=CapacityPreset(api("oplus_votes 1"),model)
    val pending=snapshot().pending
    val keys=pending.keys.sortedBy{it=="FV_MAX"}
    for((index,key) in keys.withIndex()){
        val name=when(key){
            "GAUGE_TERM_VOLTAGE"->"截止电压"
            "GAUGE_SHUTDOWN_VOLTAGE"->"关机电压"
            CapacityPreset.RESERVE_SOC->"预留电量"
            else->key
        }
        try{
            val value=pending.getValue(key)
            if(key=="FV_MAX"&&index>0){
                val latest=snapshot()
                if(!latest.hasFloatVoltage)return "已应用 ${index} 项，浮充上限当前不可修改，已跳过"
                if(key !in latest.pending)continue
                if(latest.pending[key]!=value)return "已应用 ${index} 项，浮充上限推荐值已变化，已跳过"
            }
            api(if(key==CapacityPreset.RESERVE_SOC)"set_reserve_soc $value" else "set_oplus_vote $key $value")
        }catch(error:Exception){
            val remaining=keys.size-index-1
            val suffix=if(remaining>0)"，后续 ${remaining} 项未执行" else ""
            return "已应用 ${index} 项，$name 未能确认生效$suffix\n"+(error.message?:"请检查当前生效值")
        }
    }
    return null
}
