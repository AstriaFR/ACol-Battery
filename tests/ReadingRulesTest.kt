package cn.astriafr.acobattery

import org.json.JSONObject

private fun recordSummary(){
    val record=JSONObject().put("kind","discharge").put("cell_count",2).put("active",1)
        .put("pct_start",96).put("pct_end",74).put("rm_start",5216).put("rm_end",4000)
    val last=DoubleArray(16){Double.NaN}.apply{
        this[4]=4125.0;this[8]=4124.0;this[9]=4126.0;this[10]=32.1
    }
    val reading=JSONObject().put("pct",73).put("rm",3966).put("cell1",4119).put("cell2",4123).put("temp",31.7)
    fun summary()=RecordSummaryValues(record,reading,last)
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
    check(summary().levels.display(2,"%")=="+76%"&&summary().protocol=="SUPERVOOC")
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

fun main() {
    homeEstimates()
    recordSummary()
    for (cells in 0..2) for (kind in listOf("charge","game","discharge"))
        for (quality in listOf(0,32,256,512,544,768)) for (online in listOf(0.0,1.0,Double.NaN)) {
            val p=DoubleArray(16){ Double.NaN }
            p[1]=5000.0;p[3]=1200.0;p[4]=4000.0;p[5]=-4.0;p[6]=quality.toDouble();p[12]=online
            ReadingRules.display(p,cells,kind,false)
            check(p[3]==if(cells==2&&quality and 544==0)2400.0 else 1200.0)
            val missing=kind=="charge"||cells==0||quality and 32!=0||kind=="game"&&(online!=0.0||quality and 256!=0)
            if(missing)check(p[11].isNaN()) else check(p[11]==18.2)
        }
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
