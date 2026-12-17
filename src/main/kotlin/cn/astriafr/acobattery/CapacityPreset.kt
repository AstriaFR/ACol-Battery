package cn.astriafr.acobattery

import org.json.JSONObject

/** Only include settings which can currently be written by the parameter page. */
internal class CapacityPreset(data:JSONObject){
    val pending=linkedMapOf<String,Int>()
    private val recommended=linkedMapOf<String,Int?>()
    val summary get()=recommended.values.joinToString("/"){it?.toString()?:"—"}
    val hasFloatVoltage get()=recommended["FV_MAX"]!=null

    init {
        val low=data.optBoolean("highDesignCapacity")
        val nodes=data.getJSONObject("nodes")
        val managed=data.optJSONObject("chargeThermal")?.optBoolean("floatVoltageOwned")==true
        val fastDropMv=data.optInt("fastDropSocMv").takeIf{it in 1..9999}
        val (termMv,shutdownMv)=when{
            fastDropMv==null->if(low)2600 to 2500 else 2850 to 2750
            fastDropMv<=2500->2500 to 2450
            fastDropMv<=2700->(fastDropMv+50) to (fastDropMv-50)
            fastDropMv<2900->fastDropMv to (fastDropMv-100)
            else->(fastDropMv-50) to (fastDropMv-150)
        }
        val targets=linkedMapOf(
            "GAUGE_TERM_VOLTAGE" to termMv,
            "GAUGE_SHUTDOWN_VOLTAGE" to shutdownMv,
            "DEC_DELTA" to 40,
            "FV_MAX" to data.optInt("recommendedFvMax")
        )
        for((key,target) in targets){
            val node=nodes.optJSONObject(key)
            val forced=node?.optBoolean("forced")==true
            if(node==null||node.optBoolean("missing")||node.optBoolean("controlMissing")||node.isNull("forced")||
                key=="FV_MAX"&&(managed||target<=0)||target !in node.optInt("min")..node.optInt("max")||
                key!="DEC_DELTA"&&(node.optInt("effective")<=0||forced&&node.optInt("forceValue")<=0))recommended[key]=null
            else {
                recommended[key]=target
                if(!forced||node.optInt("forceValue")!=target)pending[key]=target
            }
        }
    }
}
