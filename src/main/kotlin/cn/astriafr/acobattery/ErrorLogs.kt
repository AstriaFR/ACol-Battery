package cn.astriafr.acobattery

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Space
import cn.astriafr.acobattery.common.ErrorLogStore
import cn.astriafr.acobattery.common.ErrorReport
import java.io.File
import org.json.JSONObject

internal data class LogReport(val raw:String,val summary:String)
internal data class LogEntry(val id:String,val time:Long,val title:String,val backend:Boolean){
    val source get()=if(backend)"后台" else "应用"
}
internal data class LogPage(val entries:List<LogEntry>,val more:Boolean,val warning:String)

// One archive per list route. Only the serial IO executor touches the cursors.
// Returning from a report restores the loaded pages without rereading either store.
internal class LogArchive(private val ui:Front){
    private val local=ErrorLogStore(File(ui.app.filesDir,"error-logs"))
    private val entries=mutableListOf<LogEntry>()
    private val seen=hashSetOf<Pair<Boolean,String>>()
    private val warnings=mutableListOf<String>()
    private inner class Source(val backend:Boolean){
        var offset=0
        var done=false
        val queue=ArrayDeque<LogEntry>()
        fun peek():LogEntry?{
            if(queue.isEmpty()&&!done){
                try{
                    val data=if(backend)ui.api("error_logs $offset") else local.list(offset,40)
                    val items=data.getJSONArray("items")
                    for(i in 0 until items.length()){
                        val item=items.getJSONObject(i)
                        queue.addLast(LogEntry(item.getString("id"),item.optLong("time"),item.optString("title","错误报告"),backend))
                    }
                    val next=data.optInt("next",offset+items.length())
                    done=!data.optBoolean("more")||next<=offset||queue.isEmpty()
                    offset=next
                }catch(e:Exception){
                    done=true
                    warnings+=(if(backend)"后台日志暂不可读：" else "日志列表读取失败：")+e.message
                }
            }
            return queue.firstOrNull()
        }
        val more get()=!done||queue.isNotEmpty()
    }
    private var device=Source(false)
    private var server=Source(true)
    fun page(append:Boolean):LogPage{
        if(append||entries.isEmpty()){
            val limit=entries.size+40
            while(entries.size<limit){
                val a=device.peek()
                val b=server.peek()
                if(a==null&&b==null)break
                val item=(if(b==null||a!=null&&a.time>=b.time)device else server).queue.removeFirst()
                if(seen.add(item.backend to item.id))entries.add(item)
            }
        }
        return LogPage(entries.toList(),device.more||server.more,warnings.joinToString("\n"))
    }
    fun detail(item:LogEntry):LogReport{
        val report=try{
            if(item.backend)ui.api("error_log "+item.id).getString("report") else local.read(item.id)
        }catch(e:Exception){"报告读取失败："+e.message}
        val raw=buildString{
            append("来源：").append(item.source)
            if(report!=item.title&&!report.startsWith(item.title+"\n"))append(" · ").append(item.title)
            append('\n')
            if(!report.startsWith("时间：")&&!report.contains("\n时间："))
                append("时间：").append(item.time.stamp("yyyy-MM-dd HH:mm:ss Z")).append('\n')
            append(report)
        }
        return LogReport(raw,ErrorReport.concise(raw))
    }
    fun clear():String{
        val errors=mutableListOf<String>()
        try{
            val result=ui.api("clear_error_logs")
            check(result.optBoolean("ok")){result.optString("error","后台清理失败")}
        }catch(e:Exception){errors+="后台日志清理失败："+e.message}
        try{local.clear()}catch(e:Exception){errors+="应用日志清理失败："+e.message}
        device=Source(false);server=Source(true)
        entries.clear();seen.clear();warnings.clear()
        return errors.joinToString("；").ifEmpty{"错误日志已清理"}
    }
}

internal fun Front.logList(){
    val current=route
    val archive=current.archive?:LogArchive(this).also{current.archive=it}
    val entries=body.put(box())
    val status=body.put(text("",13,muted).apply{
        gravity=Gravity.CENTER;setPadding(dp(12),dp(16),dp(12),dp(16))
    },gap=10)
    val more=body.put(action("加载更多"){},42,gap=10)
    val clear=header.put(dangerButton("清理"){},36,58)
    header.put(app.homeIconButton{tab(0)},37,37)
    var loading=false
    fun pending(label:String){
        loading=true
        more.visibility=View.GONE
        clear.isEnabled=false;clear.alpha=.45f
        status.visibility=View.VISIBLE;status.update(label)
    }
    fun load(append:Boolean){
        pending("正在读取日志列表…")
        database({archive.page(append)}){page->
            loading=false
            clear.isEnabled=true;clear.alpha=1f
            for(item in page.entries.drop(entries.childCount)){
                entries.card(13){
                    val shade=if(item.backend)color(if(dark)"92BBEF" else "356AA6") else mint
                    row{
                        put(text(item.source,11,shade,true).apply{
                            gravity=Gravity.CENTER;background=round((shade and 0xffffff) or 0x18000000,6)
                        },21,38)
                        put(Space(app),1,8)
                        put(text(item.time.stamp("yyyy/MM/dd HH:mm:ss"),12,muted),-2,0,1f)
                        put(text("›",19,muted),-2,-2)
                    }
                    label(item.title,15,ink,true,gap=7).apply{maxLines=2;ellipsize=TextUtils.TruncateAt.END}
                    press{
                        if(!loading){
                            pending("正在读取报告…")
                            database({archive.detail(item)}){open(Page.REPORT,report=it)}
                        }
                    }
                }
            }
            val message=page.warning.ifEmpty{if(page.entries.isEmpty())"暂无错误日志" else ""}
            status.update(message)
            status.visibility=if(message.isEmpty())View.GONE else View.VISIBLE
            status.background=outline(surface,14,hair)
            more.visibility=if(page.more)View.VISIBLE else View.GONE
            if(!append)contentReady()
        }
    }
    more.press{if(!loading)load(true)}
    clear.press{
        if(!loading)prompt("清理错误日志？","将清除应用和后台保存的错误日志",listOf("取消" to {},"清理" to {
            pending("正在清理日志…")
            database({archive.clear()}){message(it);reload(true)}
        }))
    }
    load(false)
}

internal fun Front.logReport(report:LogReport){
    header.put(action("复制原文",size=13){
        app.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("ACol 错误报告",report.raw))
        message("错误信息已复制")
    }.apply{setPadding(0,0,0,0)},36,74)
    header.put(app.homeIconButton{tab(0)},37,37)
    body.card(14){
        label(report.summary,12,ink).apply{
            typeface=Typeface.MONOSPACE;setLineHeight(dp(20));setTextIsSelectable(true)
        }
    }
}
