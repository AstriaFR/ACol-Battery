package cn.astriafr.acobattery

import java.util.Locale
import org.json.JSONObject

private fun JSONObject.positive(key:String)=optDouble(key).takeIf{it.isFinite()&&it>0}

internal object ChargerValues {
    class Field(val title:String,val source:String,val value:String)

    fun rows(data:JSONObject):List<Field>{
        val available=data.optJSONObject("available")?:JSONObject()
        fun value(key:String,unit:String)=data.optDouble(key).takeIf{it.isFinite()&&(it>0||key=="adapterMw"&&it==0.0)}?.let{
            val number=String.format(Locale.US,"%.3f",it/1000).trimEnd('0').trimEnd('.')
            "$number $unit"
        }
        val type=data.optString("adapterType","").takeIf{it.isNotBlank()}?.replace('_',' ')?.uppercase(Locale.ROOT)
        val id=data.optString("adapterId","").takeIf{it.isNotBlank()}
        val protocol=data.optString("chargeType","").takeIf{it.isNotBlank()}
        val typeSource=if(type!=null)"adapter_t" else protocol?.let{"charge_type"}
        val mv=value("emarkMv","V")
        val ma=value("emarkMa","A")
        fun field(key:String,title:String,source:String,raw:String,fallbackSource:String=source):Field{
            val shown=raw.ifEmpty{if(available.optBoolean(key))"—" else ""}
            return Field(title,source.ifEmpty{fallbackSource},shown)
        }
        return listOf(
            field("adapterType","充电器类型及 ID",listOfNotNull(typeSource,id?.let{"adapter_id"}).joinToString(" / "),
                listOfNotNull(type?:protocol,id).joinToString(" · "),"charge_type / adapter_id"),
            field("adapterMw","充电器声明功率",when{
                data.has("adapterMw")->"adapter_power"
                data.has("reportedMw")->"adapter_stat / power"
                else->"adapter_power / adapter_stat"
            },
                value("adapterMw","W")?:value("reportedMw","W").orEmpty()),
            field("adapterLimitMa","适配器限流","ADAPTER_IMAX_VOTER",value("adapterLimitMa","A").orEmpty()),
            field("emark","E-Marker 线材规格",listOfNotNull(mv?.let{"vol_max"},ma?.let{"curr_max"}).joinToString(" / "),
                listOfNotNull(mv,ma).joinToString(" / "),"vol_max / curr_max"),
            field("cableLimitMa","线材限流","CABLE_MAX_VOTER",value("cableLimitMa","A").orEmpty()),
            field("inputMohm","输入路径阻抗","input_node / r_mohm",data.positive("inputMohm")?.let{"${it.toInt()} mΩ"}.orEmpty()),
            field("batteryResistanceRaw","电池内阻（原始值）","battery/resistance",data.optDouble("batteryResistanceRaw").takeIf{it.isFinite()&&it>=0}?.toInt()?.toString().orEmpty())
        )
    }
}

internal class BatteryValues(info:JSONObject){
    val design=info.optDouble("designCapacity")
    val direct=info.positive("battFcc")
    val error=info.optDouble("fccErrorPct")
    val full=direct?:info.optDouble("estimatedFcc").takeIf{ReadingRules.validFccEstimate(it,error)}
    val record=info.positive("recordFcc")
    val cutoff=info.optDouble("cutoffMv")
    val floatVoltage=info.optDouble("floatVoltageMv",info.optDouble("floatVoltageMaxMv"))
}

internal class HistoryCardData(item:JSONObject){
    val id=item.getLong("id")
    val wall=item.getLong("completed_wall")
    val cycles="循环 "+(item.optInt("cycles",-1).takeIf{it>=0}?.toString()?:"—")
    val voltage:String
    val columns:List<Column>
    class Column(val title:String,mah:Double?,design:Double,lower:Boolean=false,error:Double=0.0){
        private val prefix=if(lower)"＞" else ""
        val amount=if(mah!=null)prefix+String.format(Locale.US,"%,.0f",mah) else "—"
        val unit=when{
            mah==null->""
            error>1->String.format(Locale.US,"mAh ±%.1f%%",error)
            else->"mAh"
        }
        val ratio=if(mah!=null&&design.isFinite()&&design>0)mah/design else null
        val percent=ratio?.let{prefix+String.format(Locale.US,"%.1f%%",it*100)}.orEmpty()
    }

    init{
        val info=item.optJSONObject("snapshot")?:item
        val v=BatteryValues(info)
        val cutoff=v.cutoff.takeIf{it.isFinite()&&it>0}?.toInt()
        val fv=v.floatVoltage.takeIf{it.isFinite()&&it>0}?.toInt()
        voltage=when{
            cutoff!=null&&fv!=null->"$cutoff–$fv mV"
            cutoff!=null->"截止 $cutoff mV"
            fv!=null->"浮充 $fv mV"
            else->"—"
        }
        val mapped=info.positive("mappedFcc")
        val lower=info.positive("mappedFccAbove")
        val gauge=when{
            mapped!=null->Column("电量计容量·历史",mapped,v.design)
            lower!=null->Column("电量计容量·历史",lower,v.design,lower=true)
            v.direct==null&&v.full!=null->Column("电量计容量·计算",v.full,v.design,error=v.error)
            else->Column("电量计满充容量",v.direct,v.design)
        }
        columns=listOf(gauge,Column("充电记录估算容量",v.record,v.design))
    }
}

internal object HistoryTrend {
    const val CYCLES=1
    const val GAUGE=2
    const val RECORD=3
    const val DESIGN=4
    const val BOUND=5
    const val HEADER="\uFEFF日期,循环次数,电量计满充容量_mAh,充电记录估算满充容量_mAh\r\n"
    fun point(item:JSONObject):DoubleArray{
        val bound=item.positive("fccAbove")
        return doubleArrayOf(item.optDouble("wall"),item.optDouble("cycles"),
            bound?:item.positive("fcc")?:Double.NaN,item.positive("recordFcc")?:Double.NaN,
            item.positive("designCapacity")?:Double.NaN,bound?:Double.NaN)
    }
    fun csv(date:String,row:DoubleArray):String{
        fun cell(i:Int)=if(row[i].isFinite())String.format(Locale.US,"%.0f",row[i]) else ""
        return date+","+cell(CYCLES)+","+(if(row[BOUND]>0)"＞" else "")+cell(GAUGE)+","+cell(RECORD)+"\r\n"
    }
}
