package cn.astriafr.acobattery

import org.json.JSONObject

// The driver table indices start at level 1. Level 0 is protocol specific.
private val bidirectional=listOf(1500,1500,2000,2500,3000,3500,4000,4500,5000,5500,6000,6300,6500,7000,7300,8000,8500,9000,9500,10000,10500,11000,11500,12000,12500,13000,13500,14000,14500,15000)
private val chargePump=listOf(2000,2000,2400,3000,3400,4000,4400,5000,5400,6000,6400,7000,7400,8000,9000,10000,11000,12000,12600,13000,14000,15000,16000,17000,18000,19000,20000)
private val voocTables=listOf(listOf(2000,3000,4000,5000,6000,7000,8000,9000,10000,11000,12000,12600),listOf(2000,2000,2000,3000,4000,5000,6000,7000,8000,9000,10000,11000,12000,12600),bidirectional.take(25),chargePump)
internal data class Column(val title:String,val values:List<Int>,val zero:Int?=null)

internal data class CoolingSection(val title:String,val description:String,val columns:List<Column>){
    fun rows():List<List<String>>{
        val limit=columns.maxOfOrNull{it.values.size}?:return emptyList()
        return List(limit+1){level->
            listOf(level.toString())+columns.map{column->
                val value=if(level==0)column.zero else column.values.getOrNull(level-1)
                value?.takeIf{it>=0}?.toString()?:"—"
            }
        }
    }
}

internal fun coolingSections(data:JSONObject):List<CoolingSection> = buildList{
    fun section(title:String,description:String,vararg cols:Column){
        add(CoolingSection(title,description,cols.toList()))
    }
    fun JSONObject.values(key:String):List<Int>{
        val a=optJSONArray(key)?:return emptyList()
        return List(a.length()){i->
            val number=(a.opt(i) as? Number)?.toDouble()
            if(number!=null&&number>=0&&number%1.0==0.0)number.toInt() else -1
        }
    }
    data.optJSONObject("wired")?.let{wired->
        for((key,title) in listOf("normal" to "普通有线","pdqc" to "PD / QC","vooc" to "VOOC 有线输入")){
            val current=wired.values(key)
            if(current.isEmpty())continue
            val cols=mutableListOf(Column("输入限流（mA）",current))
            val voltages=wired.values("pdqcVoltage").take(current.size)
            if(key=="pdqc"&&voltages.isNotEmpty())cols+=Column("电压档（mV）",voltages)
            section(title,"设备树实读，上限 ${current.size} 档。更高档位按末档处理。",*cols.toTypedArray())
        }
    }
    data.optJSONObject("wireless")?.let{wireless->
        fun wirelessGroup(title:String,vararg modes:Pair<String,String>){
            val columns=modes.mapNotNull{(key,name)->
                // WLS uses the level as the array index. Zero releases its vote.
                wireless.values(key).drop(1).takeIf{it.isNotEmpty()}?.let{Column(name,it)}
            }
            if(columns.isNotEmpty())add(CoolingSection(title,"",columns))
        }
        wirelessGroup("普通无线（mA）","bpp" to "BPP","epp" to "EPP","epp-plus" to "EPP+")
        wirelessGroup("无线快充（mA）","airvooc" to "AIRVOOC","airsvooc" to "AIRSVOOC")
    }
    val missing="未读到可匹配的快充档位配置。"
    data.optJSONObject("vooc")?.let{
        val type=it.optInt("tableType",-1)
        val rows=voocTables.getOrNull(type)
        val max=it.optInt("max")
        val title="VOOC / SUPERVOOC 快充"
        if(it.optInt("dataWidth")==7&&rows!=null&&max>0){
            val suffix=if(type==3)"用于 SUPERVOOC 时，驱动还会换算为协议侧电流。" else ""
            section(title,"设备配置到 $max 档，电流来自公开驱动参考表。$suffix",Column("查表电流（mA）",rows.take(max)))
        }else section(title,missing)
    }
    if(data.optBoolean("pps")||data.optJSONObject("pps")!=null)section("PPS 快充","公开驱动参考值。长表到 ${bidirectional.size} 档，短表到 ${chargePump.size} 档。短表超出范围时按末档处理。驱动还会按电荷泵倍率换算为协议侧电流。",
        Column("长表（mA）",bidirectional,bidirectional.last()),Column("短表（mA）",chargePump,chargePump.last()))
    data.optJSONObject("ufcs")?.let{
        val table=listOf(bidirectional,chargePump).getOrNull(it.optInt("tableType",-1))
        if(table==null)section("UFCS 快充",missing)
        else section("UFCS 快充","按设备配置选用公开驱动参考表，上限 ${table.size} 档。更高档位按末档处理。驱动还会按电荷泵倍率换算为协议侧电流。",Column("查表电流（mA）",table,table.last()))
    }
}
