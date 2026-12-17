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
