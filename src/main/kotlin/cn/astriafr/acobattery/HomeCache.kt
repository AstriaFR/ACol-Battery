package cn.astriafr.acobattery

import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId

/** Main-thread snapshots for the first frame after navigation. Never retain views or callbacks. */
internal class HomeCache {
    var packet:JSONObject?=null
        private set
    private var starredId:Long?=null
    private val days=linkedMapOf<Pair<ZoneId,LocalDate>,FrontStore.PeriodData>()

    fun remember(data:JSONObject){
        val status=data.optJSONObject("status")?:return
        if(status.optJSONObject("reading")==null)return
        val id=status.optLong("session")
        if(id>0&&data.optJSONObject("activeRecord")?.optLong("id")!=id)return
        if(starredId!=id)starredId=null
        packet=data
    }

    fun observeStatus(status:JSONObject){
        val previous=packet?.optJSONObject("status")?:return
        if(status.has("session")&&status.optLong("session")!=previous.optLong("session")||
            status.has("normalSession")&&status.optLong("normalSession")!=previous.optLong("normalSession")||
            status.has("recordingEnabled")&&status.optBoolean("recordingEnabled")!=previous.optBoolean("recordingEnabled")||
            status.has("cellCount")&&status.optInt("cellCount")!=previous.optInt("cellCount"))clearReading()
    }

    fun clearReading(){
        packet=null
        starredId=null
    }

    fun favorite(id:Long)=starredId==id
    fun favorite(id:Long,on:Boolean){
        if(packet?.optJSONObject("activeRecord")?.optLong("id")==id)starredId=if(on)id else null
    }

    fun day(zone:ZoneId,date:LocalDate)=days[zone to date]
    fun rememberDay(zone:ZoneId,date:LocalDate,data:FrontStore.PeriodData){
        val key=zone to date
        days.remove(key)
        days[key]=data
        if(days.size>4)days.remove(days.keys.first())
    }
    fun forgetDays(zone:ZoneId,start:LocalDate,end:LocalDate){
        days.keys.removeAll{(z,date)->z==zone&&date>=start&&date<end}
    }
}

/** Keep diagnostics off the dashboard unless live battery data or recording is affected. */
internal fun JSONObject.homeWarning():String {
    if(!optBoolean("frameworkHealthy",true))return "系统服务已断开，正在恢复"
    if(!optBoolean("recorderReady",true))return ""
    val recording=optBoolean("recordingEnabled",true)
    if(!recording&&optString("recordingProblem").isNotBlank())return "记录已暂停 · "+optString("recordingProblem")
    val reading=optJSONObject("reading")
    if(recording||optBoolean("fastEnabled")){
        if(optString("readingRecoveryProblem").isNotBlank())return "采样暂停 · "+optString("readingRecoveryProblem")
        if(!optBoolean("powerStateAvailable",true)||reading?.optBoolean("onlineKnown",true)==false)
            return "充电连接状态待确认，采样暂停"
    }
    if(reading!=null&&reading.optString("error").isNotBlank()){
        val rm=reading.optDouble("rm")
        if(!rm.isFinite()||rm<0||reading.optDouble("pct") !in 0.0..100.0)return "电池数据读取失败"
    }
    return ""
}
