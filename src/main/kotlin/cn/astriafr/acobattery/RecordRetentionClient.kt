package cn.astriafr.acobattery

import org.json.JSONObject
import java.util.UUID

internal data class RetentionResult(val pending:Int=0,val removed:Int=0)

// Keep the snapshot, daemon call and local commit together, even across Activity recreation.
internal class RecordRetentionClient(private val store:FrontStore,private val api:(String)->JSONObject) {
    companion object {
        private val lock=Any()
        fun parse(value:String)=value.toInt().also { require(it in 30..1000) }
    }
    private var generation:String?=null
    private fun favorites(reconnect:Boolean=false):Set<Long>{
        check(store.migrated()){"收藏数据尚未正常导入，无法同步"}
        val current=api("record_retention").getString("generation")
        check(reconnect || generation==null || generation==current){"记录库已变化，请重新打开页面"}
        store.bindRecords(current)
        generation=current
        check(generation!="" || store.pref("battery_curves.favorites.v1")==null){"收藏数据尚未正常导入，无法同步"}
        return store.stars()
    }
    // One bounded request per turn on the frontend I/O queue. Never infer a
    // deletion from a failed RPC, a filtered list, or a different database.
    fun sweepBatch(after:Long):Long=synchronized(lock){
        val current=generation?:return@synchronized 0L
        val ids=store.derivedIds(after)
        if(ids.isEmpty())return@synchronized 0L
        val reply=api("cache_records "+ids.joinToString(" "))
        check(reply.getBoolean("ok") && reply.getString("generation")==current)
        val found=reply.getJSONArray("ids")
        val kept=(0 until found.length()).map{found.getLong(it)}.toSet()
        check(kept.size==found.length() && ids.containsAll(kept))
        store.removeDerived(ids-kept)
        if(ids.size<12)0L else ids.last()
    }
    private fun snapshot(ids:Set<Long>):String{
        if(ids.isEmpty())return "-"
        check(ids.size<=100000){"收藏数量超出同步范围"}
        val csv=ids.joinToString(",")
        if(csv.length<=5800)return csv
        // Large snapshots are staged, but only the final command can replace the mirror.
        val token=UUID.randomUUID().toString().replace("-","")
        var offset=0
        var start=0
        while(start<csv.length){
            val end=if(csv.length-start<=5800)csv.length else csv.lastIndexOf(',',start+5800)
            val part=csv.substring(start,end)
            val reply=api("stage_record_favorites $token $offset $part")
            offset+=part.count{it==','}+1
            check(reply.getInt("staged")==offset){"收藏同步不完整，请重试"}
            start=end+1
        }
        return "@$token:$offset"
    }
    private fun mirror(ids:Set<Long>,added:Long?=null){
        val requiredId=if(added==null)"" else " $added"
        check(api("sync_record_favorites "+snapshot(ids)+requiredId).getBoolean("ready")){"收藏同步未完成"}
    }
    fun sync()=synchronized(lock){mirror(favorites(reconnect=true))}
    fun toggle(id:Long)=synchronized(lock){
        val ids=favorites()
        if(id in ids){
            store.star(id,false)
            mirror(ids-id)
        }else{
            mirror(ids+id,id)
            store.star(id,true)
        }
    }
    fun change(limit:Int,approved:Int=0):RetentionResult=synchronized(lock){
        require((limit==0||limit in 30..1000)&&approved>=0)
        val ids=favorites()
        if(limit!=0&&approved==0){
            val count=api("preview_record_retention $limit "+snapshot(ids)).getInt("remove")
            if(count>0)return@synchronized RetentionResult(pending=count)
        }
        val reply=api("set_record_retention $limit $approved "+snapshot(ids))
        if(reply.getBoolean("needsConfirmation")){
            val count=reply.getInt("remove")
            check(count>approved)
            RetentionResult(pending=count)
        }else{
            check(reply.getInt("limit")==limit)
            RetentionResult(removed=reply.getInt("removed"))
        }
    }
}
