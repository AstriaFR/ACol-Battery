package cn.astriafr.acobattery

import org.json.JSONArray

internal fun FrontStore.importOnce(receive:(ImportStream)->Long)=atomic {
    if(migrated())return@atomic
    val stream=ImportStream(this)
    stream.finish(receive(stream))
}

/** One stream per SQLite transaction. The completion marker is the final write. */
internal class ImportStream(private val store:FrontStore) {
    private val buffer=StringBuilder()
    private var count=0L

    fun part(text:String,last:Boolean) {
        require(text.length<=49152 && buffer.length+text.length<=32*1024*1024)
        buffer.append(text)
        if(!last)return
        val entries=JSONArray(buffer.toString())
        buffer.setLength(0)
        for(i in 0 until entries.length()){
            val entry=entries.getJSONArray(i)
            store.importRow(entry.getString(0),entry.getJSONObject(1))
            count++
        }
    }

    fun finish(expected:Long) {
        check(buffer.isEmpty() && expected==count){"旧数据传输不完整"}
        store.completeImport(count)
    }
}
