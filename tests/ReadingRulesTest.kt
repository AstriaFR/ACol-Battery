package cn.astriafr.acobattery

fun main() {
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
    println("Reading rules: display, estimates, live rebase and shared hourly scale passed")
}
