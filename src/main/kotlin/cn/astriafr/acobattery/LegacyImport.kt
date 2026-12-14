package cn.astriafr.acobattery

import android.annotation.SuppressLint
import android.webkit.*
import cn.astriafr.acobattery.common.WebViewProfile
import java.io.ByteArrayInputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** A single bounded producer/consumer stream. The database transaction never leaves its I/O thread. */
internal class LegacyImport(private val app:MainActivity) {
    // WebView.destroy() does not close all process-wide Chromium handles.
    private companion object { @Volatile var webStarted=false }
    private data class Part(val text:String="",val last:Boolean=false,val count:Long?=null,val error:String?=null)
    private val queue=ArrayBlockingQueue<Part>(6)
    @Volatile private var closed=false
    private var web:WebView?=null
    private fun offer(item:Part):Boolean {
        while(!closed)if(queue.offer(item,1,TimeUnit.SECONDS))return true
        return false
    }
    @JavascriptInterface fun part(text:String,last:Boolean)=text.length<=49152 && offer(Part(text,last))
    @JavascriptInterface fun finish(count:Long){offer(Part(count=count))}
    @JavascriptInterface fun fail(message:String){offer(Part(error=message.take(200)))}

    @SuppressLint("SetJavaScriptEnabled")
    private fun start(script:String) {
        if(closed || app.destroyed)return
        try {
            webStarted=true
            val view=web?:WebView(app)
            web=view
            view.settings.apply {
                javaScriptEnabled=true;domStorageEnabled=true
                allowFileAccess=false;allowContentAccess=false;blockNetworkLoads=true
            }
            view.webViewClient=object:WebViewClient(){
                override fun shouldOverrideUrlLoading(view:WebView,request:WebResourceRequest)=true
                override fun shouldInterceptRequest(view:WebView,request:WebResourceRequest)=
                    WebResourceResponse("text/plain","UTF-8",ByteArrayInputStream(byteArrayOf()))
                override fun onRenderProcessGone(view:WebView,detail:RenderProcessGoneDetail):Boolean {
                    web=null;view.destroy();queue.offer(Part(error="WebView"));return true
                }
            }
            view.addJavascriptInterface(this,"FrontImport")
            view.loadDataWithBaseURL("https://aco.local/webroot/index.html",
                "<meta charset=utf-8><meta http-equiv=Content-Security-Policy content=\"default-src 'none';script-src 'unsafe-inline'\"><script>$script</script>",
                "text/html","utf-8",null)
        } catch(t:Throwable) { queue.offer(Part(error=t.toString())) }
    }
    private fun receive():Part{
        val item=queue.poll(45,TimeUnit.SECONDS)?:error("WebView 超时")
        check(!closed)
        item.error?.let {error(it)}
        return item
    }
    fun run(store:FrontStore) {
        val script by lazy {app.assets.open("import-v3.js").bufferedReader().use{it.readText()}}
        try{
            val needsWebView by lazy { WebViewProfile.needsImport(app.dataDir) }
            if(!store.migrated()){
                store.importOnce {stream->
                    if(!needsWebView)return@importOnce 0L
                    val source=script
                    app.runOnUiThread{start(source)}
                    var expected:Long?=null
                    while(expected==null){
                        val item=receive()
                        expected=item.count
                        if(expected==null)stream.part(item.text,item.last)
                    }
                    expected
                }
            }
            // This runs after COMMIT, including upgrades from the first native release.
            // A failed cleanup must never undo the import or prevent normal startup.
            try{
                store.cleanupLegacy {count->
                    if(!needsWebView)return@cleanupLegacy
                    val source="const cleanupCount=$count;\n"+script
                    app.runOnUiThread{start(source)}
                    check(receive().count==count)
                }
                if(!webStarted && !closed){
                    WebViewProfile.retire(app.dataDir){store.verifyProfileRetirement()}
                }
            }catch(e:Exception){
                if(!closed)android.util.Log.w("ACol","旧版数据清理未完成，下次启动重试",e)
            }
        }finally{app.runOnUiThread{close()}}
    }
    fun close(){
        closed=true
        queue.offer(Part(error="cancelled"))
        web?.apply { removeJavascriptInterface("FrontImport");stopLoading();destroy() }
        web=null
    }
}
