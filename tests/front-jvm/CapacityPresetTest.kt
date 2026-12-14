package cn.astriafr.acobattery

import org.json.JSONObject

fun main(){
    fun node(min:Int,max:Int,current:Int)=JSONObject()
        .put("min",min).put("max",max).put("effective",current).put("forced",false)
    val nodes=JSONObject()
        .put("GAUGE_TERM_VOLTAGE",node(2500,3500,3150))
        .put("GAUGE_SHUTDOWN_VOLTAGE",node(2500,3500,3100))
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
    println("Capacity preset: both profiles, visibility, missing data, range and ownership passed")
}
