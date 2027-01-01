package cn.astriafr.acobattery

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

private fun limitSources(){
    val pps=JSONObject().put("effective",3000).put("source","COOL_DOWN_VOTER")
    val ufcs=JSONObject().put("effective",8000).put("disabledBy","UFCS_DISABLE · DEBUG_FORCE_CLIENT")
    val nodes=JSONObject().put("PPS_CURR",pps).put("UFCS_CURR",ufcs)
        .put("WIRED_ICL",JSONObject().put("effective",0)).put("WIRED_FCC",JSONObject())
        .put("VOOC_CURR",JSONObject().put("missing",true))
    val packet=JSONObject().put("nodes",nodes)
    val rows=currentLimits(packet).associateBy{it.key}
    check(rows.size==4&&rows.getValue("WIRED_ICL").value=="0 mA"&&rows.getValue("WIRED_FCC").value=="—")
    check(rows.getValue("PPS_CURR").let{it.value=="3000 mA"&&it.source.contains("COOL_DOWN_VOTER")})
    check(rows.getValue("UFCS_CURR").let{it.value=="禁用"&&it.source.contains("UFCS_DISABLE")})
    pps.put("effective",1000).put("source","LIMIT_FCL_VOTER").put("fullVote","CHG_FULL_VOTER")
    check(currentLimits(packet).single{it.key=="PPS_CURR"}.let{
        !it.disabled&&it.value=="1000 mA"&&it.source.contains("LIMIT_FCL_VOTER")&&it.source.contains("CHG_FULL_VOTER")
    })
    ufcs.remove("disabledBy")
    packet.put("wireless",JSONObject().put("WLS_FCC",JSONObject().put("ma",1350).put("source","SKIN_VOTER")))
    val next=currentLimits(packet).associateBy{it.key}
    check(next.getValue("UFCS_CURR").value=="8000 mA"&&next.getValue("WLS_FCC").source=="SKIN_VOTER")
    val wls=packet.getJSONObject("wireless").getJSONObject("WLS_FCC")
    fun field()=ParameterFieldState(wls,0,false,false)
    check(!field().canEdit)
    wls.put("forced",false).put("max",10000).put("effective",1350).put("forceValue",1500)
    check(field().canEdit&&field().raw==1350&&field().limit==10000)
    wls.put("forced",true).put("disabledBy","WLS_FASTCHG_DISABLE")
    check(CurrentLimit("WLS_FCC",wls).disabled&&field().canEdit&&field().raw==1500)
    wls.put("controlMissing",true)
    check(!field().canEdit)
}

private fun floatDecrement(){
    val actual=JSONObject()
    val setting=JSONObject()
    val nodes=JSONObject().put("FV_DEC",actual).put("DEC_DELTA",setting)
    fun green(factory:Int?,live:Int?,delta:Int?):Boolean{
        actual.put("factoryMv",factory).put("effective",live)
        setting.put("effective",delta)
        return floatDecrementAdjusted(nodes)
    }
    check(!green(0,20,40)&&!green(20,20,40)&&!green(0,0,40))
    check(green(20,0,40)&&green(40,20,40))
    check(green(0,20,-20)&&!green(20,0,-20))
    check(!green(40,0,10)&&!green(20,0,0)&&!green(0,20,0))
    check(!green(null,0,40)&&!green(20,null,40)&&!green(20,0,null))
}

private fun capacityPreset(){
    fun state(node:JSONObject?,managed:Boolean=false)=ParameterFieldState(node,3500,false,managed)
    val live=JSONObject().put("effective",3000).put("forced",false)
    check(!state(live).forced&&state(live).raw==3000&&state(live).canEdit)
    live.put("forceValue",2750).put("forced",true).put("min",2400).put("max",3400)
    check(state(live).forced&&state(live).raw==2750&&state(live).min==2400&&state(live).limit==3400)
    check(!state(live,true).canEdit)
    live.put("forced",false).put("effective",3050)
    check(!state(live).forced&&state(live).raw==3050&&state(live).canEdit)
    live.put("controlMissing",true)
    check(state(live).missing&&!state(live).canEdit&&!state(null).canEdit)
    fun node(min:Int,max:Int,current:Int)=JSONObject()
        .put("min",min).put("max",max).put("effective",current).put("forced",false)
    val nodes=JSONObject()
        .put("GAUGE_TERM_VOLTAGE",node(2400,3500,3150))
        .put("GAUGE_SHUTDOWN_VOLTAGE",node(2400,3500,3100))
        .put("DEC_DELTA",node(-100,100,0))
        .put("FV_MAX",node(4450,4560,4510))
    val thermal=JSONObject()
    val packet=JSONObject().put("nodes",nodes).put("chargeThermal",thermal).put("highDesignCapacity",false).put("batteryType","Silicon_p_x24")
    fun preset(data:JSONObject)=CapacityPreset(data,"RMX5010")
    val missing=preset(packet)
    check(!missing.hasFloatVoltage&&missing.pending.values.toList()==listOf(2850,2750,40)&&missing.summary.endsWith("/—"))
    packet.put("highDesignCapacity",true).put("recommendedFvMax",4528)
    val low=preset(packet)
    check(low.pending.values.toList()==listOf(2600,2500,40,4528))
    for((key,value) in low.pending)nodes.getJSONObject(key).put("forced",true).put("forceValue",value)
    val applied=preset(packet)
    check(applied.hasFloatVoltage&&applied.pending.isEmpty()&&applied.summary==low.summary)
    packet.put("recommendedFvMax",4508)
    check(preset(packet).pending==mapOf("FV_MAX" to 4508))
    thermal.put("floatVoltageOwned",true)
    check(preset(packet).pending.isEmpty())
    thermal.put("floatVoltageOwned",false)
    packet.put("recommendedFvMax",4580)
    check(preset(packet).pending.isEmpty())
    for(lowProfile in listOf(false,true)){
        packet.put("highDesignCapacity",lowProfile).put("fastDropSocMv",3000)
        val basedOnFastDrop=preset(packet)
        check(basedOnFastDrop.pending==mapOf("GAUGE_TERM_VOLTAGE" to 2950,"GAUGE_SHUTDOWN_VOLTAGE" to 2850))
        check(basedOnFastDrop.summary.startsWith("2950/2850/"))
    }
    packet.put("highDesignCapacity",false)
    for((mv,term,shutdown) in listOf(
        Triple(2500,2700,2600),Triple(2749,2700,2600),Triple(2750,2700,2600),Triple(2751,2701,2601)
    )){
        val standard=preset(packet.put("fastDropSocMv",mv))
        check(standard.summary.startsWith("$term/$shutdown/"))
        check(standard.pending==mapOf("GAUGE_TERM_VOLTAGE" to term,"GAUGE_SHUTDOWN_VOLTAGE" to shutdown))
    }
    packet.put("highDesignCapacity",true)
    for((mv,term,shutdown) in listOf(
        Triple(2499,2500,2400),Triple(2500,2500,2400),Triple(2549,2500,2400),
        Triple(2550,2500,2400),Triple(2551,2501,2401),Triple(2699,2649,2549),
        Triple(2700,2650,2550),Triple(2701,2651,2551),Triple(2899,2849,2749),
        Triple(2900,2850,2750),Triple(2901,2851,2751)
    )){
        val preset=preset(packet.put("fastDropSocMv",mv))
        check(preset.pending==mapOf("GAUGE_TERM_VOLTAGE" to term,"GAUGE_SHUTDOWN_VOLTAGE" to shutdown))
        check(preset.summary.startsWith("$term/$shutdown/"))
    }
    val matching=preset(packet.put("fastDropSocMv",2650))
    check(matching.summary.startsWith("2600/2500/")&&matching.pending.isEmpty())
    packet.put("fastDropSocMv",3551)
    val outOfRange=preset(packet)
    check(outOfRange.pending==mapOf("GAUGE_SHUTDOWN_VOLTAGE" to 3401))
    check(outOfRange.summary.startsWith("—/3401/"))
    for(invalid in listOf(0,-1,10000)){
        packet.put("fastDropSocMv",invalid)
        check(preset(packet).summary.startsWith("2600/2500/"))
    }
    packet.put("fastDropSocMv",3000).put("recommendedFvMax",4508)
    val otherOnly=mapOf("FV_MAX" to 4508)
    check(preset(packet).pending.keys.containsAll(listOf("GAUGE_TERM_VOLTAGE","GAUGE_SHUTDOWN_VOLTAGE")))
    for(model in listOf("PJX110"," pjx110 ")){
        val excluded=CapacityPreset(packet,model)
        check(excluded.summary=="—/—/40/4508"&&excluded.pending==otherOnly)
    }
    val withFastDrop=otherOnly+mapOf("GAUGE_TERM_VOLTAGE" to 2950,"GAUGE_SHUTDOWN_VOLTAGE" to 2850)
    for(type in listOf(null,"","graphite","unknown")){
        if(type==null)packet.remove("batteryType") else packet.put("batteryType",type)
        packet.put("fastDropSocMv",3000)
        val fast=preset(packet)
        check(fast.summary=="2950/2850/40/4508"&&fast.pending==withFastDrop)
        check(CapacityPreset(packet,"PJX110").pending==otherOnly)
        packet.remove("fastDropSocMv")
        val fallback=preset(packet)
        check(fallback.summary=="—/—/40/4508"&&fallback.pending==otherOnly)
        packet.put("fastDropSocMv",10000)
        check(preset(packet).pending==otherOnly)
    }
    val reserve=JSONObject().put("editable",true).put("display","3")
    packet.put("reserveSoc",reserve).put("recommendedFvMax",4508)
    val reserveKey="reserveSoc"
    val withReserve=CapacityPreset(packet,"PJX110")
    check(withReserve.summary=="—/—/40/4508"&&withReserve.pending==otherOnly)
    reserve.put("display","1")
    check(preset(packet).summary=="—/—/40/4508"&&reserveKey !in preset(packet).pending)
    // A bs profile reports the first field of 3,0 for display only.
    reserve.put("display","3").put("editable",false)
    check(preset(packet).summary=="—/—/40/4508"&&reserveKey !in preset(packet).pending)
    val bsWrites=mutableListOf<String>()
    check(submitPreset("PLQ110"){command->
        if(command=="oplus_votes 1")packet else {bsWrites+=command;JSONObject()}
    }==null)
    check(bsWrites.isNotEmpty()&&bsWrites.none{it.startsWith("set_reserve_soc")})
    check(reserveSocAdjusted("1",3)&&reserveSocAdjusted("3",1))
    check(!reserveSocAdjusted("3",3)&&!reserveSocAdjusted("1",-1))
    check(reserveSocAdjusted("0",3,true)&&!reserveSocAdjusted("0",-1,true))
    reserve.put("display","0").put("editable",true).put("zeroVerified",true)
    check(reserveKey !in preset(packet).pending)
    reserve.put("editable",false).put("zeroVerified",false)
    check(reserveKey !in preset(packet).pending)
    for(unverified in listOf("—","0","3,0","6","bad"))check(!reserveSocAdjusted(unverified,3))
    // Lightweight refreshes have live votes but no device-tree fields.
    packet.put("fastDropSocMv",3000)
    val livePacket=JSONObject(packet.toString())
    livePacket.remove("fastDropSocMv")
    livePacket.remove("recommendedFvMax")
    fun refreshed()=CapacityPreset(livePacket,"RMX5010",packet)
    val expected=preset(packet)
    check(refreshed().summary==expected.summary&&refreshed().pending==expected.pending)
    for((key,value) in expected.pending)livePacket.getJSONObject("nodes").getJSONObject(key)
        .put("forced",true).put("forceValue",value)
    check(refreshed().pending.isEmpty())
    livePacket.getJSONObject("nodes").getJSONObject("DEC_DELTA").put("forced",false)
    check(refreshed().pending==mapOf("DEC_DELTA" to 40))
    val writes=mutableListOf<String>()
    val partial=submitPreset("RMX5010"){command->
        if(command=="oplus_votes 1")packet else {
            writes+=command
            if(writes.size==2)error("write failed")
            JSONObject()
        }
    }
    check(writes.size==2&&partial!=null&&partial.contains("1 项")&&partial.contains("write failed"))
    writes.clear()
    var reads=0
    val skipped=submitPreset("RMX5010"){command->
        if(command=="oplus_votes 1"){
            if(++reads==2)thermal.put("floatVoltageOwned",true)
            packet
        }else{writes+=command;JSONObject()}
    }
    check(reads==2&&skipped!=null&&writes.isNotEmpty()&&writes.none{it.contains("FV_MAX")})
    thermal.put("floatVoltageOwned",false)
    writes.clear()
    reserve.put("display","4").put("editable",true)
    check(submitPreset("RMX5010"){command->
        if(command=="oplus_votes 1")packet else {writes+=command;JSONObject()}
    }==null)
    check(writes.none{it.startsWith("set_reserve_soc")}&&writes.last()=="set_oplus_vote FV_MAX 4508")
    println("Capacity preset: model gate, fast-drop priority, fallback, range, ownership and reserve passed")
}

private fun coolingTables(file:File){
    val wls=JSONObject()
    for(key in listOf("bpp","epp","epp-plus","airvooc","airsvooc"))
        wls.put(key,JSONArray("[9999,500,750]"))
    val wireless=coolingSections(JSONObject().put("wireless",wls))
    check(wireless.map{it.columns.size}==listOf(3,2))
    check(wireless.first().rows()[0]==listOf("0","—","—","—"))
    check(wireless.first().rows()[1]==listOf("1","500","500","500"))
    check(wireless.last().rows()[2]==listOf("2","750","750"))
    check(coolingSections(JSONObject().put("wireless",JSONObject())).isEmpty())
    val samples=JSONArray(file.readText())
    var rows=0
    for(sample in samples.objects()){
        val groups=coolingSections(sample.getJSONObject("details"))
        val reference=sample.getJSONArray("groups")
        check(groups.size==reference.length())
        groups.forEachIndexed{i,section->
            val expected=reference.getJSONArray(i).rows().map{row->List(row.length()){row.getString(it)}}
            check(section.rows()==expected){section.title}
            rows+=expected.size
        }
    }
    println("Cooling: "+samples.length()+" cases, $rows rows matched original renderer")
}

private fun hookRows(){
    val protocol=JSONObject().put("compatible",true).put("ok",true)
    check(chargeProtocolLabel(protocol)=="兼容")
    check(chargeProtocolLabel(protocol.put("grade",2)).contains("完整进阶"))
    check(chargeProtocolLabel(protocol.put("grade",1)).contains("部分进阶"))
    check(chargeProtocolLabel(protocol.put("ok",false)).contains("基础回退"))
    check(chargeProtocolLabel(protocol.put("compatible",false).put("reason","ADSP"))=="ADSP")
    val page=JSONObject().put("enabled",false).put("apSvooc",false)
    fun row(name:String)=chargeHooks(page).single{it.name.startsWith(name)}
    check(chargeHooks(page).size==5&&chargeHooks(page).none{it.inUse||it.available!=null})
    check(chargeHooks(page).none{it.name.startsWith("AP")||it.name.startsWith("首帧")})
    val pdoScope=row("PDO").status
    val ladderScope=row("Ladder").status
    page.put("enabled",true).put("type",8).put("mask",3).put("armed",2)
    check(chargeHooks(page).count{it.available==true}==2&&chargeHooks(page).count{it.available!=null}==4)
    check(!row("Ladder").inUse&&row("Full").inUse&&!row("Warm").inUse)
    check(row("Ladder").status!=ladderScope&&row("Warm").status!=row("Ladder").status)
    check(row("PDO").status==pdoScope)
    page.put("pps55Supported",true)
    check(row("PPS").available==null&&!row("PPS").inUse)
    page.put("pps55Enabled",true)
    check(row("PPS").available==false)
    page.put("mask",11).put("armed",11).put("pps55Limit",5000)
    check(row("PPS").available==true&&!row("PPS").inUse)
    page.put("pps55Active",true)
    check(row("PPS").inUse&&row("PPS").status.contains("5000"))
    page.put("pps55Limit",3000)
    check(!row("PPS").inUse)
    page.put("type",15).put("pps55Limit",5000)
    check(!row("PPS").inUse&&row("PPS").available==null)
    page.remove("pps55Supported")
    page.put("type",15).put("mask",31).put("armed",15).put("pdoHits",4).put("pdoRecovered",3)
    check(chargeHooks(page).count{it.available==true}==5)
    check(row("Ladder").inUse&&row("PDO").inUse&&row("Warm").inUse&&!row("TFG").inUse)
    check(row("PDO").status.contains("4")&&row("PDO").status.contains("3"))
    page.put("tfgLimit",1600).put("blocked",22).put("ladderHits",90).put("patched",12)
    check(row("TFG").status.contains("1600")&&row("Full").status.contains("22")&&row("Ladder").status.contains("90"))
    page.put("apSvooc",true).put("type",14).put("armed",8).put("initSent",1).put("initOrig",3700)
    check(chargeHooks(page).size==7&&row("首帧").status.contains("3700"))
    check(row("PDO").status==pdoScope&&row("Ladder").status==ladderScope&&!row("AP").inUse)
    page.put("armed",7).put("apSeen",52)
    check(row("AP").inUse&&row("AP").status.contains("52"))
    page.put("recovering",true)
    check(chargeHooks(page).none{it.inUse})
    page.put("recovering",false).put("enabled",false)
    check(chargeHooks(page).none{it.inUse})
}

fun main(args:Array<String>){
    hookRows()
    limitSources()
    floatDecrement()
    capacityPreset()
    coolingTables(File(args.single()))
}
