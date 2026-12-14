package cn.astriafr.acobattery

import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Activity boundary shared with startup, maintenance, quick tiles and error pages. */
internal class NativeHost(private val app:MainActivity) {
    @JvmField var activeDarkTheme:Boolean?=null
    @JvmField var tileSettingsPending=false
    @JvmField var pageLoaded=false
    private var foreground=false
    @Volatile private var closed=CountDownLatch(0)
    private var front:Front?=null

    fun showNative(){
        if(app.destroyed)return
        destroy()
        app.startup.initialized=true
        val ui=Front(app)
        front=ui
        ui.start(foreground)
    }
    fun destroy(){
        pageLoaded=false
        front?.let { closed=it.close() }
        front=null;activeDarkTheme=null
    }
    fun awaitClosed(){check(closed.await(15,TimeUnit.SECONDS)){"前台数据仍在写入"}}
    fun openTileSettings(){
        if(!pageLoaded || !tileSettingsPending)return
        tileSettingsPending=false;app.startup.closeErrorPage()
        front?.tab(3)
    }
    fun configuration(){front?.configuration()}
    fun active(value:Boolean){foreground=value;front?.active(value)}
    fun home(){if(pageLoaded)front?.tab(0)}
    fun phase(text:String){front?.phase(text)}
    fun deliver(event:JSONObject){front?.event(event)}
    fun back(){if(front?.back()!=true)app.finish()}
}
