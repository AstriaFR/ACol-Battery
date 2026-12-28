package cn.astriafr.acobattery

import android.view.Gravity
import android.view.View
import org.json.JSONObject

internal fun Front.cooling(){
    val lineHeight=px(13f*1.65f)
    fun note(s:String,gap:Int=0)=body.label(s,13,muted,gap=gap).apply{
        val padding=maxOf(0,lineHeight-paint.fontMetricsInt.run{descent-ascent})
        setPadding(0,padding/2,0,padding-padding/2)
        setLineHeight(lineHeight)
    }
    note("0 档取消降温降流，PPS、UFCS 在 0 档使用表内最高电流。其他充电限制继续生效。「恢复默认」会撤销手动设置，由系统选档。",8)
    note("每张表只列到对应协议的配置上限。电流为档位对应的限制值，实际电流还受充电器、电池状态和温度影响。",8)
    val status=note("正在读取…",8)
    read({runCatching{coolingSections(api("cool_down_details").optJSONObject("details")?:JSONObject())}}){result->
        val groups=result.getOrElse{status.update(it.message?:"未读到档位配置。");return@read}
        if(groups.isEmpty()){status.update("未读到档位配置。");return@read}
        status.visibility=View.GONE
        for(group in groups){
            body.put(text(group.title,13,mint,true),-2,gap=12).layoutParams.height=lineHeight
            if(group.description.isNotBlank())note(group.description,3)
            if(group.columns.isEmpty())continue
            val header=listOf("档位")+group.columns.map{it.title}
            val weights=when(header.size){
                2->floatArrayOf(24f,76f)
                3->floatArrayOf(14f,45f,41f)
                else->FloatArray(header.size){if(it==0)16f else 84f/group.columns.size}
            }
            fun row(cells:List<String>,heading:Boolean){
                val line=body.put(box(true),-2)
                line.layoutParams.height=px(27.8f)
                if(heading)line.setBackgroundColor(surface)
                for((i,value) in cells.withIndex()){
                    line.put(text(value,12,ink,heading||i==0).apply{gravity=Gravity.CENTER},-1,0,weights[i])
                }
                body.line()
            }
            row(header,true)
            group.rows().forEach{row(it,false)}
        }
    }
}
