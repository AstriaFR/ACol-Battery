package cn.astriafr.acobattery

import org.json.JSONObject

private fun recordSummary(){
    val usb=JSONObject().put("usbInputVoltage",9000).put("targetInputCurrentSource","WIRED_ICL")
    check(!LiveCharge(usb).showUsbMeasurements)
    usb.put("chargingProtocol","USB PD").put("usbInputCurrent",2250)
    check(LiveCharge(usb).showUsbMeasurements)
    for(vote in listOf("PPS_CURR","UFCS_CURR","VOOC_CURR")){
        usb.put("targetInputCurrentSource",vote).put("usbInputVoltage",5401)
        check(!LiveCharge(usb).showUsbMeasurements)
    }
    usb.put("usbInputVoltage",5400).put("usbInputCurrent",0).put("targetInputCurrentSource","WIRED_ICL")
    usb.put("targetInputCurrent",3000)
    check(LiveCharge(usb).showUsbMeasurements&&!LiveCharge(usb).showTargetInput)
    usb.remove("targetInputCurrentSource")
    check(LiveCharge(usb).showUsbMeasurements)
    usb.put("usbInputVoltage",5401)
    check(!LiveCharge(usb).showUsbMeasurements)
    usb.put("usbInputVoltage",5000).put("wirelessRx",true)
    check(!LiveCharge(usb).showUsbMeasurements&&LiveCharge(usb).showTargetInput)
    usb.remove("targetInputCurrent")
    check(!LiveCharge(usb).showTargetInput)
    usb.put("wirelessRx",false).put("wirelessOverlap",true)
    check(!LiveCharge(usb).showUsbMeasurements)
    val adapter=JSONObject().put("chargingProtocol","USB PD PPS").put("usbInputVoltage",11000)
    val profile=JSONObject().put("source","profile").put("mw",55000).put("mv",11000).put("ma",5000)
    adapter.put("handshake",profile)
    with(LiveCharge(adapter)){
        check(protocol=="USB PD PPS"&&fullPower=="11V5A 55W")
        check(watts=="55"&&pair=="11V5A"&&powerLabel=="协商功率"&&sourceLabel=="协议档位")
    }
    profile.put("source","contract").put("mw",29970).put("mv",9000).put("ma",3330)
    check(LiveCharge(adapter).fullPower=="9V3.33A 29.97W")
    adapter.put("chargingProtocol","SUPERVOOC").put("handshake",JSONObject().put("mw",120000).put("source","profile"))
    with(LiveCharge(adapter)){check(protocol=="SUPERVOOC"&&pair==null&&fullPower=="120W")}
    adapter.remove("handshake")
    adapter.put("usbInputVoltage",5000).put("power",13.5)
    with(LiveCharge(adapter)){check(protocol=="SUPERVOOC(5V)"&&watts==null&&fullPower=="—")}
    adapter.put("handshake",JSONObject().put("source","reference").put("mw",18000))
    check(LiveCharge(adapter).powerLabel=="驱动参考功率")
    adapter.put("handshake",JSONObject().put("source","wireless").put("mw",15000))
    with(LiveCharge(adapter)){check(protocol=="无线充电"&&powerLabel=="无线档位功率"&&watts=="15")}
    val receiver=JSONObject().put("wirelessRx",true).put("wirelessProtocol","Qi EPP+")
    with(LiveCharge(receiver)){check(protocol=="Qi EPP+"&&watts==null&&this.receiver&&powerLabel=="无线档位功率")}
    receiver.remove("wirelessProtocol")
    receiver.put("chargingProtocol","AIRVOOC")
    check(LiveCharge(receiver).protocol=="AIRVOOC")
    check(LiveCharge(receiver.put("wirelessHolding",true)).protocol=="无线连接保持")
    val tx=JSONObject().put("wirelessTx","enable").put("wirelessTxMw",3500)
    check(LiveCharge(tx).reverse=="等待连接")
    with(LiveCharge(tx.put("wirelessTx","charging"))){check(reverse=="正在反充 · 3.5 W"&&!this.receiver)}
    check(LiveCharge(JSONObject().put("wirelessOverlap",true)).protocol=="有线 / 无线接入")
    with(LiveCharge(JSONObject())){check(protocol=="—"&&fullPower=="—")}
    check(ChargeProtocolText.format(null,55000)=="—")
    check(ChargeProtocolText.format("—",55000)=="—")
    check(ChargeProtocolText.format("USB PD PPS",55000)=="PPS 55W")
    check(ChargeProtocolText.format("SUPERVOOC",0)=="SVOOC")
    check(ChargeProtocolText.compact("SVOOC 120W")=="SVOOC120W")
    check(ChargeProtocolText.compact("Qi EPP+ 15W")=="Qi EPP+15W")
    check(ChargeProtocolText.compact("AIRSUPERVOOC 50W")=="AirSVOOC50W")
    check(ChargeProtocolText.format("无线快充 PD_65W",65000)=="无线 PD 65W")
    val record=JSONObject().put("kind","discharge").put("cell_count",2).put("active",1)
        .put("pct_start",96).put("pct_end",74).put("rm_start",5216).put("rm_end",4000)
    val last=DoubleArray(16){Double.NaN}.apply{
        this[4]=4125.0;this[8]=4124.0;this[9]=4126.0;this[10]=32.1
    }
    val reading=JSONObject().put("pct",73).put("rm",3966).put("cell1",4119).put("cell2",4123).put("temp",31.7)
    fun summary()=RecordSummaryValues(record,reading,listOf(last),false)
    val now=summary()
    fun positions(levels:RecordRange,charge:Boolean=false)=
        listOf(levels.first,levels.last).map{it?.let{pct->levels.stripPercent(pct,charge)}}
    check(now.levels.first==96&&now.levels.last==73&&now.levels.change==-23)
    check(positions(now.levels)==listOf(4,27))
    check(now.capacities.change==-1250&&now.capacities.display(2," mAh")=="−1,250 mAh")
    check(now.voltageText=="4.119 / 4.123 V"&&now.temperature==31.7)
    reading.remove("cell2")
    check(summary().voltageText=="4.119 / — V")
    reading.remove("cell1");reading.put("voltage",4121)
    check(summary().voltageText=="4.121 V"&&!summary().separateCells)
    reading.put("pct",101).put("rm",-1)
    check(summary().levels.last==74&&summary().capacities.last==4000)
    record.put("active",0)
    reading.put("pct",4).put("rm",190)
    val ended=summary()
    check(ended.levels.last==74&&ended.capacities.last==4000)
    check(positions(ended.levels)==listOf(4,26))
    check(ended.voltageText=="4.124 / 4.126 V"&&ended.temperature==32.1)
    check(finalVoltageMv(2,last)==4125)
    last[9]=4127.0
    check(finalVoltageMv(2,last)==4126&&finalVoltageMv(1,last)==4124)
    check(finalVoltageMv(2,null)==null&&finalVoltageMv(0,last)==null)
    record.put("kind","charge").put("pct_start",24).put("pct_end",100).put("cell_count",1)
    last[8]=Double.NaN;last[9]=Double.NaN
    check(finalVoltageMv(2,last)==4125&&finalVoltageMv(1,last)==4125)
    check(finalVoltageMv(2,DoubleArray(16){Double.NaN})==null)
    check(summary().voltageText=="4.125 V"&&summary().protocol=="—")
    record.put("charging_protocol","SUPERVOOC")
    check(summary().levels.display(2,"%")=="+76%"&&summary().protocol=="SVOOC")
    record.put("charging_power_mw",120000)
    check(summary().protocol=="SVOOC 120W")
    record.put("charging_protocol","USB PD PPS").put("charging_power_mw",55000)
    check(summary().protocol=="PPS 55W")
    record.put("charging_protocol","Qi EPP+").put("charging_power_mw",15000)
    check(summary().protocol=="Qi EPP+ 15W")
    record.put("charging_protocol","AIRSUPERVOOC").put("charging_power_mw",50000)
    check(summary().protocol=="AIRSUPERVOOC 50W")
    record.put("charging_power_mw",JSONObject.NULL)
    check(summary().protocol=="AIRSUPERVOOC")
    record.put("charging_protocol","USB PD").put("charging_power_mw",19800)
    check(summary().protocol=="USB PD 19.8W")
    record.put("charging_power_mw",JSONObject.NULL)
    check(summary().protocol=="USB PD")
    check(positions(summary().levels,true)==listOf(24,100))
    record.put("kind","discharge").put("fast_seconds",1).put("pct_start",JSONObject.NULL)
    check(summary().levels.change==null&&summary().protocol=="—")
    record.put("pct_start",100)
    check(summary().levels.display(2,"%")=="0%")
    record.put("pct_start",33.6).put("pct_end",33.4)
    check(summary().levels.change==-1)
    check(positions(summary().levels)==listOf(66,67))
    record.put("kind","game").put("pct_start",100).put("pct_end",0)
    check(positions(summary().levels)==listOf(0,100))
    record.put("pct_start",21).put("pct_end",88)
    check(positions(summary().levels)==listOf(21,88))
    record.put("pct_end",21)
    check(positions(summary().levels)==listOf(79,79))
    record.put("pct_end",101)
    check(positions(summary().levels)==listOf(79,null))
    record.put("pct_start",JSONObject.NULL)
    check(positions(summary().levels)==listOf(null,null))
}

private fun homeEstimates(){
    val status=JSONObject().put("state",0).put("normalSession",9).put("recordingEnabled",true)
    check(status.hasDischargeRecord)
    status.put("gameSession",10).put("session",10)
    check(status.hasDischargeRecord)
    check(!status.put("normalSession",-1).hasDischargeRecord)
    check(!status.put("normalSession",11).put("state",1).hasDischargeRecord)
    check(!status.put("state",2).hasDischargeRecord)
    check(!status.put("state",0).put("recordingEnabled",false).hasDischargeRecord)
    check(!JSONObject().hasDischargeRecord)

    val refresh=EstimateRefresh()
    fun due(now:Long,session:Long=1,valid:Boolean=true,snapshot:Long?=null)=
        refresh.due(session,now,now,valid,false,snapshot)
    check(due(0)&&!due(2999)&&due(3000))
    check(due(60000)&&!due(74999)&&due(75000))
    check(due(75100,valid=false)&&due(75200)&&due(75300,session=2))
    check(due(76000,snapshot=75900)&&!due(77000,snapshot=75900)&&due(78000,snapshot=77900))
    refresh.reset()
    check(due(78100,snapshot=77900))
    val whRefresh=LiveWhRefresh()
    check(whRefresh.due(0,1,1,false))
    for(t in 1000L..14_999L step 1000L)check(!whRefresh.due(t,1,1,false))
    check(!whRefresh.due(14_999,1,1,false)&&whRefresh.due(15_000,1,1,false))
    check(whRefresh.due(15_001,1,0,false)&&whRefresh.due(15_002,1,1,false))
    check(whRefresh.due(15_003,2,1,false)&&whRefresh.due(15_004,2,1,true))
    whRefresh.reset()
    check(whRefresh.due(15_005,2,1,true))
    val live=JSONObject().put("voltage",4000).put("rm",5000).put("power",-8.0)
    fun estimate(avg:Double,valid:Boolean=true)=DischargeEstimate(live,false,avg,valid)
    check(estimate(2.0).let{it.wh==18.2&&it.minutes==546})
    check(DischargeEstimate(live,true,2.0,true).wh==17.825)
    check(estimate(Double.NaN).let{it.wh==18.2&&it.minutes<0})
    check(estimate(0.0).minutes<0&&estimate(-1.0).minutes<0)
    check(estimate(2.0,false).let{it.wh.isNaN()&&it.minutes<0})
    live.put("rm",0)
    check(estimate(2.0).minutes==0)
    live.remove("voltage")
    check(estimate(2.0).let{it.wh.isNaN()&&it.minutes<0})
}

private fun summaryEnergy(){
    fun point(mv:Int,flags:Int=0)=DoubleArray(16).apply{this[4]=mv.toDouble();this[6]=flags.toDouble()}
    val record=JSONObject().put("kind","discharge").put("cell_count",2)
        .put("rm_start",5000).put("rm_end",1000)
    val live=JSONObject().put("rm",2000).put("voltage",4000)
    val rows=mutableListOf(point(4000),point(3000))
    fun energy(high:Boolean=false)=RecordSummaryValues(record,live,rows,high).energyTenths
    fun labels(high:Boolean=false)=(0..2).map{energy(high)!!.display(it," Wh")}
    check((0..2).map{RecordRange(13,2,tenths=true).display(it," Wh")}==
        listOf("1.3 Wh","0.2 Wh","−1.1 Wh"))
    check(RecordRange(2,13,tenths=true).display(2," Wh")=="+1.1 Wh")
    check(RecordRange(2,2,tenths=true).display(2," Wh")=="0.0 Wh")
    check(labels()==listOf("18.2 Wh","3.0 Wh","−15.2 Wh"))
    record.put("active",1)
    check(labels()==listOf("18.2 Wh","7.3 Wh","−10.9 Wh"))
    check(labels(true)==listOf("17.8 Wh","7.1 Wh","−10.7 Wh"))
    rows.add(1,point(3900,128))
    rows.add(2,point(4450,128))
    check(labels().first()=="19.4 Wh")
    live.remove("voltage")
    check(labels()==listOf("19.4 Wh","—","—"))
    record.put("active",0).put("kind","charge")
    check(energy()==null)
    record.put("fast_seconds",1).put("rm_start",1000).put("rm_end",5000).put("cell_count",1)
    rows.clear()
    rows.add(point(3000))
    rows.add(point(4000).apply{this[12]=1.0})
    check(labels()==listOf("3.0 Wh","18.2 Wh","+15.2 Wh"))
    rows[0][6]=32.0
    check(labels()==listOf("—","18.2 Wh","—"))
    rows.clear()
    check(labels()==listOf("—","—","—"))
}

private fun historyCards(){
    val data=JSONObject().put("battFcc",5760).put("recordFcc",6041).put("designCapacity",6500)
        .put("qmax",6200).put("cutoffMv",2700).put("floatVoltageMv",4530)
    val item=JSONObject().put("id",5).put("completed_wall",1234L).put("cycles",558).put("snapshot",data)
    with(HistoryCardData(item)){
        check(voltage=="2700–4530 mV"&&columns.size==2)
        check(columns[0].amount=="5,760"&&columns[0].percent=="88.6%")
        check(columns[1].amount=="6,041"&&columns[1].percent=="92.9%")
    }
    fun cardFor(gauge:Int,record:Int,design:Int=6500):HistoryCardData{
        val row=JSONObject().put("battFcc",gauge).put("recordFcc",record).put("designCapacity",design)
        return HistoryCardData(JSONObject().put("id",1).put("completed_wall",1L).put("snapshot",row))
    }
    check(cardFor(6041,5760).columns.map{it.amount}==listOf("6,041","5,760"))
    check(cardFor(6500,6650).columns.map{it.percent}==listOf("100.0%","102.3%"))
    check(cardFor(6000,6000).columns.all{it.percent=="92.3%"})
    check(cardFor(0,6100).columns.first().amount=="—")
    check(cardFor(6000,0).columns.last().amount=="—")
    check(cardFor(6000,6100,0).columns.all{it.percent.isEmpty()})
    data.remove("battFcc")
    data.put("estimatedFcc",6482).put("fccErrorPct",1.2)
    check(HistoryCardData(item).columns[0].unit=="mAh ±1.2%")
    data.put("mappedFcc",6040)
    check(HistoryCardData(item).columns[0].amount=="6,040")
    data.remove("mappedFcc")
    data.put("mappedFccAbove",5600)
    check(HistoryCardData(item).columns[0].amount=="＞5,600")
    data.remove("floatVoltageMv")
    check(HistoryCardData(item).voltage=="截止 2700 mV")
    item.put("snapshot",JSONObject().put("qmax",6100))
    check(HistoryCardData(item).columns.all{it.amount=="—"&&it.ratio==null})
    val saved=JSONObject().put("cycles",558).put("qmax",6250).put("fcc",5760).put("recordFcc",6041)
    check(HistoryTrend.point(saved)[HistoryTrend.CYCLES]==558.0)
    check(HistoryTrend.point(JSONObject().put("cycles",0))[HistoryTrend.CYCLES]==0.0)
    check(HistoryTrend.point(JSONObject())[HistoryTrend.CYCLES].isNaN())
    check(HistoryTrend.csv("date",HistoryTrend.point(saved))=="date,558,5760,6041\r\n")
    saved.remove("recordFcc")
    check(HistoryTrend.csv("date",HistoryTrend.point(saved.put("fccAbove",5710)))=="date,558,＞5710,\r\n")
    check(!HistoryTrend.HEADER.contains("Qmax"))
}

fun main() {
    historyCards()
    val charger=JSONObject().put("adapterType","ufcs_oplus").put("adapterId","0x4642")
        .put("adapterMw",65500).put("adapterLimitMa",6000).put("emarkMv",20000).put("emarkMa",5000)
        .put("cableLimitMa",3250).put("inputMohm",88).put("batteryResistanceRaw",85000)
    check(ChargerValues.rows(charger).map{it.value}==listOf("UFCS OPLUS · 0x4642","65.5 W","6 A","20 V / 5 A","3.25 A","88 mΩ","85000"))
    val partial=ChargerValues.rows(JSONObject().put("emarkMa",5000)).single{it.value.isNotEmpty()}
    check(partial.source=="curr_max"&&partial.value=="5 A")
    val fallback=ChargerValues.rows(JSONObject().put("chargeType","USB PD PPS").put("reportedMw",55000))
    check(fallback.first().source=="charge_type"&&fallback.first().value=="USB PD PPS"&&fallback[1].value=="55 W")
    check(ChargerValues.rows(JSONObject()).all{it.value.isEmpty()})
    val available=JSONObject().put("adapterType",true).put("adapterMw",true).put("adapterLimitMa",true)
        .put("emark",true).put("cableLimitMa",true).put("inputMohm",true)
    val unpluggedRows=ChargerValues.rows(JSONObject().put("available",available).put("adapterMw",0))
    check(unpluggedRows.map{it.value}==listOf("—","0 W","—","—","—","—",""))
    check(ChargerValues.rows(JSONObject().put("available",JSONObject().put("batteryResistanceRaw",true))).last().value=="—")
    check(ReadingRules.batterySoc(4786.0,5760.0,83)?.label=="83.1%")
    check(ReadingRules.batterySoc(0.0,6000.0,1)?.label=="0.0%")
    check(ReadingRules.batterySoc(6000.0,6000.0,99)?.label=="100.0%")
    check(ReadingRules.batterySoc(6010.0,6000.0,100)?.label=="100%")
    check(ReadingRules.batterySoc(4150.0,Double.NaN,67)?.label=="67%")
    check(ReadingRules.batterySoc(Double.NaN,Double.NaN,0)?.percent==0.0)
    check(ReadingRules.batterySoc(6100.0,6000.0,-1)==null)
    check(ReadingRules.batterySoc(4100.0,0.0,101)==null)
    check(ReadingRules.batterySoc(Double.NaN,6000.0,-1)==null)
    check(ReadingRules.estimatedFcc(6482.0,6875.0,50.0/42)=="6482mAh(94.3%)(±1.2%)")
    check(ReadingRules.estimatedFcc(6000.0,6500.0,1.0)=="6000mAh(92.3%)")
    check(ReadingRules.estimatedFcc(6000.0,Double.NaN,3.0)=="6000mAh(±3.0%)")
    check(ReadingRules.estimatedFcc(6000.0,6500.0,3.001)=="-")
    check(ReadingRules.estimatedFcc(Double.NaN,6500.0,0.6)=="-")
    homeEstimates()
    recordSummary()
    summaryEnergy()
    for (cells in 0..2) for (kind in listOf("charge","game","discharge"))
        for (quality in listOf(0,32,256,512,544,768,1024,1056,1280)) for (online in listOf(0.0,1.0,Double.NaN)) {
            val p=DoubleArray(16){ Double.NaN }
            p[1]=5000.0;p[3]=1200.0;p[4]=4000.0;p[5]=-4.0;p[6]=quality.toDouble();p[12]=online
            ReadingRules.display(p,cells,kind,false)
            check(p[3]==when{
                cells==2&&quality and 544==0->2400.0
                cells==1&&quality and 1056==1024->600.0
                else->1200.0
            })
            check(p[5]==-4.0)
            val missing=kind=="charge"||cells==0||quality and 32!=0||kind=="game"&&(online!=0.0||quality and 256!=0)
            if(missing)check(p[11].isNaN()) else check(p[11]==18.2)
        }
    val reverse=DoubleArray(16).apply{this[3]=-801.0;this[6]=1024.0;this[12]=1.0}
    ReadingRules.display(reverse,1,"game",false)
    check(reverse[3]==-400.5)
    for ((raw, flags, expected) in listOf(
        Triple(-1801.0,1024,-900.5),Triple(3601.0,1024,1800.5),Triple(-1801.0,0,-1801.0),
        Triple(-1801.0,1024 or 32,-1801.0),Triple(-1801.0,1024 or 8,-900.5)
    )){
        val sample=DoubleArray(16){Double.NaN}.apply{
            this[3]=raw;this[4]=4000.0;this[5]=-7.204;this[6]=flags.toDouble();this[7]=1000.0;this[12]=1.0
        }
        val plot=sample.copyOf().also{ReadingRules.display(it,1,"charge",false)}
        val csv=sample.copyOf().also{ReadingRules.prepareBatteryExport(it,1,"charge",false)}
        check(csv[3]==expected && plot[3]==expected && sample[3]==raw)
        check(csv[4]==4.0 && csv[5]==-7.204 && csv[7]==1000.0 && csv[12]==1.0)
        check(csv[6].toInt()==flags and 1024.inv())
    }
    val chargeCells=DoubleArray(16){Double.NaN}.apply{
        this[4]=4450.0;this[8]=4440.0;this[9]=4460.0;this[5]=10.0
    }
    val highChargeVoltage=ReadingRules.chargeVoltagePoint(chargeCells)
    check(highChargeVoltage[4]==4460.0&&chargeCells[4]==4450.0&&highChargeVoltage[5]==10.0)
    val swappedChargeVoltage=chargeCells.copyOf().apply{this[8]=4460.0;this[9]=4440.0}
    check(ReadingRules.chargeVoltagePoint(swappedChargeVoltage)[4]==4460.0)
    val partialChargeVoltage=chargeCells.copyOf().apply{this[9]=Double.NaN}
    check(ReadingRules.chargeVoltagePoint(partialChargeVoltage)[4]==4450.0)
    val invalidChargeVoltage=chargeCells.copyOf().apply{this[9]=9000.0}
    check(ReadingRules.chargeVoltagePoint(invalidChargeVoltage)[4]==4450.0)
    val exportChargeVoltage=chargeCells.copyOf().also{ReadingRules.prepareBatteryExport(it,2,"charge",false)}
    check(exportChargeVoltage[4]==4.45&&chargeCells[4]==4450.0)
    check(ReadingRules.energy(5000.0,4000.0,true)==17.825)
    check(ReadingRules.energy(5000.0,2800.0,true)==13.9)
    check(ReadingRules.energy(Double.NaN,4000.0,true).isNaN())
    check(ReadingRules.energy(0.0,3000.0,false)==0.0)
    fun sample(x:Long,power:Double,quality:Int)=DoubleArray(16).also{
        it[0]=x.toDouble();it[5]=power;it[6]=quality.toDouble()
    }
    val previous=listOf(sample(0,Double.NaN,0),sample(120000,.24,4))
    val rebound=sample(240000,Double.NaN,128)
    val valid=sample(360000,2.2,0)
    check(!ReadingRules.reconcileRebase(previous,listOf(valid))&&previous[1][5]==.24)
    check(ReadingRules.reconcileRebase(previous,listOf(rebound,valid)))
    check(previous[0][6]==0.0&&previous[1][6]==132.0&&previous[1][5].isNaN())
    check(valid[5]==2.2&&valid[6]==0.0)
    val first=java.time.LocalDate.of(2028,2,28)
    val last=first.plusDays(2)
    val peaks=mapOf(first to .3,first.plusDays(1) to 3.0,last to .15)
    for(start in peaks.keys){
        val axis=RecordEnergyScale(first,last)
        val max=axis.axis(start,peaks.getValue(start),peaks::getValue)
        check(max==3.0)
        for(day in peaks.keys)check(axis.axis(day,peaks.getValue(day)){error("reread")}==max)
    }
    check(RecordEnergyScale(first,first).axis(first,0.0){error("another day")}>0)
    println("Reading rules: record summary, display, estimates, live rebase and shared hourly scale passed")
}
