package cn.astriafr.acobattery

import org.json.JSONObject

fun main(){
    fun node(min:Int,max:Int,current:Int)=JSONObject()
        .put("min",min).put("max",max).put("effective",current).put("forced",false)
    val nodes=JSONObject()
        .put("GAUGE_TERM_VOLTAGE",node(2400,3500,3150))
        .put("GAUGE_SHUTDOWN_VOLTAGE",node(2400,3500,3100))
        .put("DEC_DELTA",node(-100,100,0))
        .put("FV_MAX",node(4450,4560,4510))
    val thermal=JSONObject()
    val packet=JSONObject().put("nodes",nodes).put("chargeThermal",thermal).put("highDesignCapacity",false)
    val missing=CapacityPreset(packet)
    check(!missing.hasFloatVoltage&&missing.pending.values.toList()==listOf(2850,2750,40)&&missing.summary.endsWith("/—"))
    packet.put("highDesignCapacity",true).put("recommendedFvMax",4528)
    val low=CapacityPreset(packet)
    check(low.pending.values.toList()==listOf(2600,2500,40,4528))
    for((key,value) in low.pending)nodes.getJSONObject(key).put("forced",true).put("forceValue",value)
    val applied=CapacityPreset(packet)
    check(applied.hasFloatVoltage&&applied.pending.isEmpty()&&applied.summary==low.summary)
    packet.put("recommendedFvMax",4508)
    check(CapacityPreset(packet).pending==mapOf("FV_MAX" to 4508))
    thermal.put("floatVoltageOwned",true)
    check(CapacityPreset(packet).pending.isEmpty())
    thermal.put("floatVoltageOwned",false)
    packet.put("recommendedFvMax",4580)
    check(CapacityPreset(packet).pending.isEmpty())
    for(lowProfile in listOf(false,true)){
        packet.put("highDesignCapacity",lowProfile).put("fastDropSocMv",3000)
        val basedOnFastDrop=CapacityPreset(packet)
        check(basedOnFastDrop.pending==mapOf("GAUGE_TERM_VOLTAGE" to 2950,"GAUGE_SHUTDOWN_VOLTAGE" to 2850))
        check(basedOnFastDrop.summary.startsWith("2950/2850/"))
    }
    for((mv,term,shutdown) in listOf(
        Triple(2499,2500,2450),Triple(2500,2500,2450),Triple(2501,2551,2451),
        Triple(2699,2749,2649),Triple(2700,2750,2650),Triple(2701,2701,2601),
        Triple(2899,2899,2799),Triple(2900,2850,2750),Triple(2901,2851,2751)
    )){
        val preset=CapacityPreset(packet.put("fastDropSocMv",mv))
        check(preset.pending==mapOf("GAUGE_TERM_VOLTAGE" to term,"GAUGE_SHUTDOWN_VOLTAGE" to shutdown))
        check(preset.summary.startsWith("$term/$shutdown/"))
    }
    val matching=CapacityPreset(packet.put("fastDropSocMv",2550))
    check(matching.summary.startsWith("2600/2500/")&&matching.pending.isEmpty())
    packet.put("fastDropSocMv",3551)
    val outOfRange=CapacityPreset(packet)
    check(outOfRange.pending==mapOf("GAUGE_SHUTDOWN_VOLTAGE" to 3401))
    check(outOfRange.summary.startsWith("—/3401/"))
    for(invalid in listOf(0,-1,10000)){
        packet.put("fastDropSocMv",invalid)
        check(CapacityPreset(packet).summary.startsWith("2600/2500/"))
    }
    println("Capacity preset: fast-drop priority, fallback, range, and ownership passed")
}
