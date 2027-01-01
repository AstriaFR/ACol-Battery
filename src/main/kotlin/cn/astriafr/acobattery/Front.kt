package cn.astriafr.acobattery

import android.graphics.drawable.ColorDrawable
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.util.Base64
import cn.astriafr.acobattery.common.AppMetadataRequest
import android.os.Handler
import android.os.Looper
import android.view.*
import android.widget.*
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.*
import java.time.*

internal enum class Page(val title:String) {
    HOME("ACol 电池"), RECORDS("记录"), USAGE("使用时间"), SETTINGS("设置"),
    DETAIL("记录详情"), BATTERY("电池信息"), HISTORY("历史记录"),
    TREND("电池健康趋势"), METRICS("游戏记录自定义"), MONITOR("监视器自定义"), ADVANCED("参数设置"),
    COOL("详细档位"), HELP("参数说明"), CHARGE_INFO("充电加速说明"), BATTERY_MORE("更多信息"), QA("常见问题"), LOGS("错误日志"), REPORT("错误日志详情")
}
internal data class Route(val page:Page,val id:Long=0,var scroll:Int=0,var usage:UsageRoute?=null,val report:LogReport?=null){
    var chargeAdvanced:Boolean?=null
    var archive:LogArchive?=null
}
internal data class UsageRoute(var date:LocalDate,val period:Int,val pkg:String?,val label:String,var follow:Boolean)
// Share the remaining viewport after measuring the record tile, captions and any warnings.
internal class HomeScroll(app:MainActivity):ScrollView(app){
    var graph:Bars?=null
    var overview:View?=null
    init{overScrollMode=OVER_SCROLL_NEVER;isSmoothScrollingEnabled=false}
    override fun onMeasure(widthMeasureSpec:Int,heightMeasureSpec:Int){
        super.onMeasure(widthMeasureSpec,heightMeasureSpec)
        val bars=graph?:return
        val meter=overview?:return
        val room=measuredHeight-getChildAt(0).measuredHeight+bars.measuredHeight+meter.measuredHeight
        val overviewHeight=Math.round(room*.38f).coerceIn(bars.ui.dp(96),bars.ui.dp(148))
        val graphHeight=maxOf(bars.ui.dp(80),room-overviewHeight)
        if(overviewHeight==meter.measuredHeight&&graphHeight==bars.measuredHeight)return
        fun resize(view:View,height:Int){
            if(view.measuredHeight==height)return
            view.layoutParams.height=height
            view.forceLayout()
            var parent=view.parent
            while(parent is View&&parent!==this){parent.forceLayout();parent=parent.parent}
        }
        resize(meter,overviewHeight)
        resize(bars,graphHeight)
        super.onMeasure(widthMeasureSpec,heightMeasureSpec)
    }
}
// The performance chart and batches of app rows can arrive after the first layout.
private class DetailScroll(app:MainActivity,target:Int):ScrollView(app){
    private var pendingY=target
    val position get()=maxOf(pendingY,scrollY)

    override fun onLayout(changed:Boolean,l:Int,t:Int,r:Int,b:Int){
        super.onLayout(changed,l,t,r,b)
        if(pendingY<=0)return
        scrollTo(0,pendingY)
        if(scrollY>=pendingY)pendingY=0
    }
    override fun dispatchTouchEvent(event:MotionEvent):Boolean{
        if(event.actionMasked==MotionEvent.ACTION_DOWN)pendingY=0
        return super.dispatchTouchEvent(event)
    }
    override fun dispatchGenericMotionEvent(event:MotionEvent):Boolean{
        if(event.actionMasked==MotionEvent.ACTION_SCROLL)pendingY=0
        return super.dispatchGenericMotionEvent(event)
    }
    override fun dispatchKeyEvent(event:KeyEvent):Boolean{
        if(event.action==KeyEvent.ACTION_DOWN)pendingY=0
        return super.dispatchKeyEvent(event)
    }
}
internal class Front(app:MainActivity):Design(app) {
    val store=FrontStore(app)
    val homeCache=HomeCache()
    val retention=RecordRetentionClient(store,::api)
    private val migration=LegacyImport(app)
    private val io=Executors.newSingleThreadExecutor()
    private val calls=Executors.newFixedThreadPool(3)
    private val iconWorker=Executors.newSingleThreadExecutor()
    private val main=Handler(Looper.getMainLooper())
    @Volatile var closed=false
    @Volatile var generation=0
    @Volatile var foreground=false
    private var ready=false
    private val stack=mutableListOf(Route(Page.HOME))
    val route get()=stack.last()
    var inspectedChart:Curve?=null
    private val root=object:LinearLayout(app){
        init { orientation=VERTICAL }
        override fun dispatchTouchEvent(event:MotionEvent):Boolean{
            if(event.actionMasked==MotionEvent.ACTION_DOWN)inspectedChart?.let{chart->
                val bounds=android.graphics.Rect()
                if(!chart.getGlobalVisibleRect(bounds)||!bounds.contains(event.rawX.toInt(),event.rawY.toInt()))chart.clearPoint()
            }
            return super.dispatchTouchEvent(event)
        }
    }
    private val stage=FrameLayout(app)
    lateinit var scroll:ScrollView
    private lateinit var pagePanel:LinearLayout
    fun fixed(v:View,height:Int){pagePanel.addView(v,pagePanel.indexOfChild(scroll),LinearLayout.LayoutParams(-1,dp(height)))}
    var reveal:RecordTile?=null
    private lateinit var statusText:TextView
    private lateinit var nav:LinearLayout
    lateinit var body:LinearLayout
    private var manual:Boolean?=null
    private var themeStep="auto"
    @Volatile var curveStyle=CurveStyle()
        private set
    fun saveCurveStyle(style:CurveStyle){
        store.save(CurveStyle.KEY,style.encode())
        curveStyle=style
    }
    @Volatile var showChartExtrema=true
        private set
    fun saveChartExtrema(enabled:Boolean){
        store.chartExtrema=enabled
        showChartExtrema=enabled
    }
    @Volatile var homeDischargeOnly=false
        private set
    fun saveHomeDischargeOnly(enabled:Boolean){
        store.homeDischargeOnly=enabled
        homeDischargeOnly=enabled
    }
    var live:((JSONObject)->Unit)?=null
    var wirelessHelpAvailable=false
    var shellHelpAvailable=false
    var refresh:(()->Unit)?=null
    var usageRefresh:((LocalDate)->Unit)?=null
    var mode=-1
    var after=-1L
    private var stream=""
    private var pid=0
    var busy=false
        private set
    var applyingPreset=false
        private set
    val filter=Filter()
    fun usageTitle():String {
        val u=route.usage?:return "使用时间"
        return (if(u.pkg!=null)"应用" else "")+when(u.period){1->"周使用时间";2->"月使用时间";else->"使用时间"}
    }
    fun openUsage(date:LocalDate,period:Int=0,pkg:String?=null,label:String=""){
        saveScroll()
        val u=UsageRoute(date,period,pkg,label,date==LocalDate.now())
        stack.add(Route(Page.USAGE,usage=u));render(1)
    }
    fun start(active:Boolean) {
        foreground=active
        root.setBackgroundColor(paper)
        root.gravity=Gravity.CENTER
        root.put(ProgressBar(app),36,36)
        val title=root.put(text("正在加载…",15,muted),-2,-2,gap=14)
        app.mount(root)
        io.execute {
            try {
                migration.run(store)
                curveStyle=CurveStyle.decode(store.pref(CurveStyle.KEY))
                showChartExtrema=store.chartExtrema
                homeDischargeOnly=store.homeDischargeOnly
                val pref=store.pref("acol.theme.preference")?.let { runCatching{JSONObject(it)}.getOrNull() }
                main.post {
                    if(closed)return@post
                    manual=if(pref==null)app.getSharedPreferences("display",0).all["manualDark"] as? Boolean
                           else if(pref.optString("step") in listOf("same","reverse"))pref.optBoolean("dark") else null
                    themeStep=pref?.optString("step")?:when(manual){null->"auto";app.systemDark()->"same";else->"reverse"}
                    if(app.browser.tileSettingsPending){stack[0]=Route(Page.SETTINGS);app.browser.tileSettingsPending=false}
                    ready=true;app.browser.pageLoaded=true
                    if(app.startup.rootReady)syncRecords()
                    compose();app.startup.showStartupNotice();scheduleSync()
                }
            } catch(e:Exception){
                main.post {
                    if(!closed){
                        title.text="前台数据初始化失败\n"+e.message.orEmpty()
                        root.put(action("重试"){app.browser.showNative()},-2,-2,gap=16)
                    }
                }
            }
        }
    }
    var expanded=false
    fun configuration(){if(ready&&!expanded)compose()}
    fun theme(choice:Boolean?){
        manual=choice
        themeStep=when(choice){null->"auto";app.systemDark()->"same";else->"reverse"}
        val step=themeStep
        val prefs=app.getSharedPreferences("display",0).edit()
        if(choice==null)prefs.remove("manualDark") else prefs.putBoolean("manualDark",choice)
        prefs.apply()
        database({store.save("acol.theme.preference",JSONObject().put("step",step).put("dark",choice==true).toString())}){}
        compose()
    }
    private fun compose(){
        measureWindow()
        dark=manual?:app.systemDark()
        app.browser.activeDarkTheme=dark
        app.window.setBackgroundDrawable(ColorDrawable(paper));app.applySystemBarAppearance(dark)
        app.contentFrame.setBackgroundColor(paper)
        root.removeAllViews();stage.removeAllViews();root.gravity=Gravity.TOP;root.setBackgroundColor(paper)
        root.put(stage,0,-1,1f)
        nav=box(true)
        val rail=FrameLayout(app).apply {
            background=outline(surface,18,hair)
            setPadding(dp(6),dp(6),dp(6),dp(6))
            clipToPadding=false
            clipChildren=false
        }
        indicator=View(app).apply{background=round(tint,13)}
        rail.addView(indicator,FrameLayout.LayoutParams(1,-1,Gravity.LEFT))
        rail.addView(nav)
        nav.addOnLayoutChangeListener{_,_,_,_,_,_,_,_,_->moveIndicator(false)}
        for(i in listOf(0,1,3)){
            val col=box().apply {gravity=Gravity.CENTER;press {if(route.page.ordinal!=i)tab(i) else if(i==0)scroll.scrollTo(0,0) else scroll.smoothScrollTo(0,0)}}
            col.put(NavMark(app,i),21,21)
            col.put(buttonText(listOf("首页","记录","","设置")[i],10,muted,true).apply { gravity=Gravity.CENTER },15,-1,gap=2)
            nav.addView(col,LinearLayout.LayoutParams(0,-1,1f).apply{if(i!=0)marginStart=dp(4)})
        }
        footer=object:LinearLayout(app){
            private val shadow=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(canvas:android.graphics.Canvas){
                super.onDraw(canvas)
                if(dark)return
                // Keep the falloff inside the footer instead of clipping a platform shadow.
                for(i in 1..5){
                    val spread=unit*.5f*i
                    shadow.color=0x02203A5C
                    val r=unit*18+spread
                    canvas.drawRoundRect(rail.left-spread,rail.top-spread,rail.right+spread,rail.bottom+spread,r,r,shadow)
                }
            }
        }.apply{
            orientation=LinearLayout.VERTICAL
            setWillNotDraw(false);clipToPadding=false
            setPadding(gutter+dp(10),dp(3),gutter+dp(10),dp(8))
            put(rail,60)
        }
        root.put(footer)
        render()
    }
    private lateinit var indicator:View
    private lateinit var footer:LinearLayout
    lateinit var header:LinearLayout
    fun updateHomeNavPalette(discharge:Boolean){
        if(route.page!=Page.HOME)return
        val col=nav.getChildAt(0) as LinearLayout
        val tone=if(discharge)homeBlue else mint
        (col.getChildAt(0) as NavMark).tone=tone
        (col.getChildAt(1) as TextView).setTextColor(tone)
        indicator.background=round(if(discharge)homeBlueWash else tint,13)
    }
    private fun moveIndicator(animate:Boolean){
        val target=nav.getChildAt(when(route.page){Page.RECORDS->1;Page.SETTINGS->2;else->0})?:return
        if(target.width<=0)return
        if(indicator.layoutParams.width!=target.width)
            indicator.layoutParams=indicator.layoutParams.apply{width=target.width}
        val offset=target.left.toFloat()
        indicator.animate().cancel()
        if(animate)indicator.animate().translationX(offset).setDuration(180).setInterpolator(ease).start()
        else indicator.translationX=offset
    }
    fun tab(i:Int){
        if(i==2){openUsage(LocalDate.now());return}
        val direction=i.compareTo(stack.first().page.ordinal)
        stack.clear();stack.add(Route(Page.entries[i]));render(direction)
    }
    fun open(page:Page,id:Long=0,report:LogReport?=null,preview:JSONObject?=null){
        saveScroll()
        stack.add(Route(page,id,report=report));render(1,preview=preview)
    }
    fun back():Boolean{
        if(!ready)return false
        if(hourDetails!=null){dismissUsage();return true}
        reveal?.let{it.hideDelete();return true}
        if(stack.size>1){stack.removeAt(stack.lastIndex);render(-1);return true}
        if(route.page!=Page.HOME){tab(0);return true}
        return false
    }
    private var refreshCover:View?=null
    private var loadingContent=false
    private fun clearCover(){
        refreshCover?.let{stage.overlay.remove(it)}
        refreshCover=null
    }
    private fun saveScroll(){
        if(!loadingContent)route.scroll=(scroll as? DetailScroll)?.position?:scroll.scrollY
    }
    fun reload(top:Boolean=false){
        if(top)route.scroll=0 else saveScroll()
        render(reloading=true)
    }
    // Finish the initial load in the same UI callback that populates the page.
    fun contentReady(){
        if(!loadingContent)return
        val y=route.scroll
        if(y<=0&&refreshCover==null){loadingContent=false;return}
        scroll.addOnLayoutChangeListener(object:View.OnLayoutChangeListener{
            override fun onLayoutChange(v:View,l:Int,t:Int,r:Int,b:Int,ol:Int,ot:Int,or:Int,ob:Int){
                v.removeOnLayoutChangeListener(this)
                if(v!==scroll||closed)return
                if(y>0&&v !is DetailScroll)v.scrollTo(0,y)
                loadingContent=false
                clearCover()
            }
        })
        scroll.requestLayout()
    }
    private fun render(direction:Int=0,reloading:Boolean=false,preview:JSONObject?=null){
        if(!reloading)clearCover()
        val previous=if(reloading&&refreshCover==null&&pagePanel.isLaidOut)pagePanel else null
        loadingContent=true
        dismissUsage()
        reveal=null;generation++;pendingNames.clear();stopWatch();live=null;refresh=null;usageRefresh=null;busy=false;mode=-1;after=-1
        val current=route
        val page=current.page
        val footerWasVisible=footer.visibility==View.VISIBLE
        footer.visibility=if(stack.size==1)View.VISIBLE else View.GONE
        for(i in 0..2){
            val col=nav.getChildAt(i) as LinearLayout
            val icon=col.getChildAt(0) as NavMark
            val marked=icon.idInBar==page.ordinal
            val tone=if(marked)mint else muted
            icon.tone=tone
            (col.getChildAt(1) as TextView).setTextColor(tone)
            col.isSelected=marked
        }
        indicator.background=round(tint,13)
        moveIndicator(direction!=0)
        reveal=null
        val panel=box();pagePanel=panel
        panel.setBackgroundColor(if(page==Page.DETAIL)surface else paper)
        header=box(true)
        val bar=header
        bar.setPadding(gutter+dp(16),dp(8),gutter+dp(16),0)
        if(page==Page.SETTINGS){
            bar.setPadding(gutter+dp(16),dp(5),gutter+dp(16),0)
            bar.put(text("设置",27,ink,true).apply{setPadding(0,dp(6),0,0)},-1,0,1f)
            val themeIcon=FrameLayout(app).apply{translationX=-dp(4).toFloat()}
            val green=color("168255")
            themeIcon.addView(NavMark(app,if(dark)8 else 2).apply{tone=if(dark)mint else green},
                FrameLayout.LayoutParams(dp(23),dp(23),Gravity.CENTER))
            if(manual==null)themeIcon.addView(text("A",8,android.graphics.Color.WHITE,true).apply{
                background=round(green);gravity=Gravity.CENTER
            },FrameLayout.LayoutParams(dp(13),dp(13),Gravity.RIGHT or Gravity.BOTTOM))
            themeIcon.contentDescription=if(manual==null)"主题：跟随系统" else if(dark)"主题：手动暗色" else "主题：手动亮色"
            themeIcon.press { theme(when(themeStep){"auto"->!app.systemDark();"reverse"->app.systemDark();else->null}) }
            bar.put(themeIcon,38,38);bar.put(Space(app),1,9)
            bar.put(action("参数设置"){open(Page.ADVANCED)},38,82)
            panel.put(bar,57)
        } else if(page==Page.RECORDS){
            bar.setPadding(gutter+dp(16),dp(12),gutter+dp(16),0)
            panel.put(bar,82)
        } else if(page!=Page.HOME&&page!=Page.DETAIL){
            val edge=dp(when(page){Page.MONITOR,Page.METRICS,Page.COOL->20;Page.ADVANCED->16;else->14})+gutter
            bar.setPadding(edge,dp(11),edge,dp(10))
            bar.put(action("返回"){back()}.apply{background=outline(surface,10,hair)},37,55)
            bar.put(Space(app),1,8)
            val title=if(page==Page.USAGE)usageTitle() else page.title
            bar.put(text(title,22,ink,true),-1,0,1f)
            when(page){
                Page.ADVANCED->bar.put(action("恢复默认"){resetVotes()},37,82)
                Page.MONITOR->bar.put(action("恢复默认"){confirm("恢复默认？"){write("reset_monitor_appearance")}},37,82)
                Page.BATTERY->bar.put(action("历史记录",size=13){open(Page.HISTORY)}.apply {background=outline(surface,10,hair)},36,74)
                else->Unit
            }
            if(page in listOf(Page.HISTORY,Page.TREND))bar.put(app.homeIconButton{tab(0)},37,37)
            panel.put(bar,58)
        }
        statusText=if(page==Page.HOME)text("",10,danger).apply{
            gravity=Gravity.CENTER
            setPadding(dp(7),0,dp(7),0)
            isSingleLine=true
            ellipsize=android.text.TextUtils.TruncateAt.END
            visibility=View.GONE
        }else text("",13,danger).apply{
            setPadding(dp(20),dp(4),dp(20),dp(6))
            visibility=View.GONE
            panel.put(this)
        }
        scroll=if(page==Page.HOME)HomeScroll(app) else {
            val view=if(page==Page.DETAIL)DetailScroll(app,current.scroll) else ScrollView(app)
            view.apply {
                isVerticalScrollBarEnabled=true;isScrollbarFadingEnabled=false;scrollBarSize=dp(3)
                verticalScrollbarThumbDrawable=round(if(dark)color("556558") else color("B4BFCA"),2)
                verticalScrollbarTrackDrawable=ColorDrawable(0);overScrollMode=View.OVER_SCROLL_IF_CONTENT_SCROLLS
            }
        }
        body=box()
        val inset=gutter+dp(when(page){Page.HOME,Page.USAGE->14;Page.METRICS,Page.MONITOR,Page.COOL->20;Page.DETAIL,Page.TREND->0;else->16})
        body.setPadding(inset,0,inset,dp(when(page){Page.HOME,Page.BATTERY->8;Page.DETAIL->12;Page.SETTINGS->4;Page.COOL->6;else->18}))
        scroll.addView(body)
        panel.put(scroll,0,-1,1f)
        panel.setBackgroundColor(if(page==Page.DETAIL)surface else paper)
        stage.swap(panel,direction,stack.size==1&&footerWasVisible,unit)
        // An overlay retains the last frame without routing input to obsolete controls.
        if(previous!=null){
            previous.alpha=1f;previous.translationX=0f
            stage.overlay.add(previous)
            refreshCover=previous
        }
        when(page){
            Page.LOGS->logList()
            Page.REPORT->{logReport(requireNotNull(current.report));contentReady()}
            Page.HOME->{homePage(statusText);contentReady()}
            Page.RECORDS->records()
            Page.DETAIL->detail(preview)
            Page.USAGE->usagePage()
            Page.BATTERY,Page.BATTERY_MORE,Page.QA,Page.HISTORY,Page.TREND->battery()
            else->settings(entering=direction>0)
        }
        if(!app.startup.rootReady)phase(app.startup.connectionStatus)
        else watch()
    }
    fun phase(s:String){
        if(!ready||closed)return
        if(s.isNotBlank())clearCover()
        statusText.update(s);statusText.visibility=if(s.isBlank())View.GONE else View.VISIBLE
        if(app.startup.rootReady && s.isEmpty()){
            syncRecords()
            watch()
            if(mode<0||mode==6)reload()
        }
    }
    private fun syncRecords(){
        // Bind the database generation before any page queues a read of stars.
        database({retention.sync()}){}
        sweepRecords()
    }
    private var sweepToken=0L
    private var lastList:Long?=null
    fun sweepRecords(){
        if(closed||!ready||!app.startup.rootReady)return
        val ticket=++sweepToken
        fun batch(after:Long){
            if(closed||ticket!=sweepToken)return
            io.execute {
                val next=runCatching{retention.sweepBatch(after)}.getOrElse {
                    if(!closed)android.util.Log.w("ACol","记录缓存清理稍后重试",it)
                    return@execute
                }
                if(next>0)main.post {batch(next)}
            }
        }
        batch(0L)
    }
    fun fail(error:Throwable,liveFailure:Boolean=false){
        if(closed)return
        if(route.page==Page.HOME&&!liveFailure){
            android.util.Log.w("ACol","首页辅助数据加载失败",error)
            return
        }
        clearCover()
        statusText.text=if(route.page==Page.HOME)"实时数据读取失败，点按重试" else error.message?:"操作未能完成，请重试。"
        statusText.visibility=View.VISIBLE
        statusText.press { if(app.startup.rootReady)reload() else {app.browser.destroy();app.startup.showInitialization();app.startup.initialize()} }
    }
    var usagePopup:PopupWindow?=null
    var hourDetails:HourDetails?=null
    var detailEpoch=0
        private set
    fun dismissUsage(){
        detailEpoch++
        usagePopup?.dismiss()
        hourDetails?.let{
            hourDetails=null
            it.graph.detailOpen=false
            (it.parent as? ViewGroup)?.removeView(it)
            val stamp=generation
            val bars=it.graph
            bars.post{if(foreground&&stamp==generation&&bars.isAttachedToWindow&&!bars.interacting)bars.idle()}
        }
    }
    var explanationChanged:((JSONObject)->Unit)?=null
    private val appNames=android.util.LruCache<String,String>(512)
    private val pendingNames=linkedMapOf<TextView,String>()
    private fun String.realName(pkg:String)=trim().takeUnless{it.isEmpty()||it=="null"||it==pkg}
    // Only the RPC and icon workers wait for cache reads. Keep SQLite work on the store queue.
    private fun <T> cachedMetadata(load:()->T):T?=runCatching{
        if(closed)return null
        io.submit(Callable{if(closed)null else load()}).get()
    }.getOrNull()
    private fun rememberApp(pkg:String,label:String?,png:ByteArray?=null){
        if(closed)return
        try{io.execute{runCatching{store.saveApp(pkg,label,png)}}}
        catch(_:RejectedExecutionException){ /* The activity closed during lookup. */ }
    }

    // Called on a worker. One unknown or uninstalled package must not discard a whole batch.
    fun resolveNames(packages:Collection<String>):Map<String,String>{
        val result=mutableMapOf<String,String>()
        val missing=packages.distinct().filter{pkg->
            if(!AppMetadataRequest.validKey(pkg))return@filter false
            val cached=appNames.get(pkg)
            if(cached!=null)result[pkg]=cached
            cached==null
        }
        for(batch in missing.chunked(AppMetadataRequest.LABEL_BATCH)){
            if(closed)break
            val base=batch.associateWith{AppMetadataRequest.packageName(it)}
            val saved=cachedMetadata{store.savedNames((batch+base.values).distinct())}.orEmpty()
            val unknown=batch.filterNot{it in saved}.map{base.getValue(it)}.distinct().filterNot{it in saved}
            val root=if(unknown.isEmpty())null else runCatching{api("app_labels "+unknown.joinToString(" ")).getJSONObject("labels")}.getOrNull()
            for(pkg in batch){
                val plain=base.getValue(pkg)
                val raw=saved[pkg]?:saved[plain]?:root?.optString(plain)?.realName(plain)?:runCatching{
                    val pm=app.packageManager
                    pm.getApplicationLabel(pm.getApplicationInfo(plain,0)).toString().realName(plain)
                }.getOrNull()?:continue
                val name=AppMetadataRequest.displayName(pkg,raw)
                if(pkg !in saved)rememberApp(pkg,name)
                appNames.put(pkg,name)
                result[pkg]=name
            }
        }
        return result
    }
    fun bindAppName(target:TextView,pkg:String,label:String){
        target.tag=pkg
        pendingNames.remove(target)
        if(!AppMetadataRequest.validKey(pkg)){target.update(label);return}
        val known=label.realName(pkg)?.let{AppMetadataRequest.displayName(pkg,it)}
        if(known!=null&&appNames.put(pkg,known)!=known)rememberApp(pkg,known)
        val display=known?:appNames.get(pkg)
        target.update(display?:AppMetadataRequest.displayName(pkg,pkg))
        if(display!=null)return
        if(pendingNames.isEmpty())main.post{
            val rows=pendingNames.toMap()
            pendingNames.clear()
            if(rows.isNotEmpty())read({resolveNames(rows.values)}){names->
                rows.forEach{(view,key)->if(view.tag==key)names[key]?.let{view.update(it)}}
            }
        }
        pendingNames[target]=pkg
    }
    private val icons=android.util.LruCache<String,Bitmap>(80)
    private fun decodeIcon(bytes:ByteArray):Bitmap {
        require(bytes.size in 1..AppMetadataRequest.MAX_PNG_BYTES)
        val bounds=BitmapFactory.Options().apply{inJustDecodeBounds=true}
        BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
        require(bounds.outWidth==AppMetadataRequest.SIZE&&bounds.outHeight==AppMetadataRequest.SIZE)
        return checkNotNull(BitmapFactory.decodeByteArray(bytes,0,bytes.size))
    }
    private fun localIcon(pkg:String):Bitmap {
        val size=AppMetadataRequest.SIZE
        val pm=app.packageManager
        val info=pm.getApplicationInfo(pkg,0)
        require(info.icon!=0)
        val icon=pm.getResourcesForApplication(info).getDrawable(info.icon,null).mutate()
        val bitmap=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888)
        icon.setBounds(0,0,size,size)
        icon.draw(Canvas(bitmap))
        return bitmap
    }
    private fun loadIcon(pkg:String):Bitmap?{
        icons.get(pkg)?.let{return it}
        val plain=AppMetadataRequest.packageName(pkg)
        val saved=cachedMetadata{store.savedIcon(pkg)?:if(plain!=pkg)store.savedIcon(plain) else null}
        val disk=saved?.let{runCatching{decodeIcon(it)}.getOrNull()}
        val bitmap=disk?:runCatching{
            val bytes=Base64.decode(api("app_icon $plain").getString("png"),Base64.NO_WRAP)
            decodeIcon(bytes).also{rememberApp(pkg,null,bytes)}
        }.recoverCatching{
            localIcon(plain).also{image->
                val out=java.io.ByteArrayOutputStream()
                if(image.compress(Bitmap.CompressFormat.PNG,100,out))rememberApp(pkg,null,out.toByteArray())
            }
        }.getOrNull()?:return null
        icons.put(pkg,bitmap)
        return bitmap
    }
    fun appIcon(pkg:String,target:UsageIcon,label:String){
        target.cloneBadge=AppMetadataRequest.cloneUser(pkg)>0
        fun fallback(){target.setImageBitmap(iconFallback(pkg,label))}
        if(!AppMetadataRequest.validKey(pkg)){fallback();return}
        icons.get(pkg)?.let{target.setImageBitmap(it);return}
        val stamp=generation
        task(iconWorker,{
            if(closed||stamp!=generation)return@task null
            // Adjacent usage pages often queue the same package before the first lookup finishes.
            loadIcon(pkg)
        }){bitmap->if(bitmap!=null)target.setImageBitmap(bitmap)else fallback()}
    }
    fun api(command:String):JSONObject {
        check(!closed && app.startup.rootReady) { app.startup.connectionStatus.ifBlank{"正在连接后台…"} }
        return checkNotNull(app.startup.root).api(command)
    }
    private fun <T> task(pool:ExecutorService,work:()->T,done:(T)->Unit){
        val ticket=generation
        if(closed)return
        pool.execute {
            val result=runCatching { work() }
            main.post {
                if(!closed&&ticket==generation)result.mapCatching(done).onFailure { busy=false;fail(it) }
            }
        }
    }
    fun <T> database(work:()->T,done:(T)->Unit)=task(io,work,done)
    fun <T> changeSettings(work:()->T,done:(T)->Unit){
        if(busy)return
        busy=true
        database(work){busy=false;done(it)}
    }
    fun <T> read(work:()->T,done:(T)->Unit)=task(calls,work,done)
    fun request(command:String,done:(JSONObject)->Unit)=read({api(command)},done)
    fun applyCapacityPreset(){
        if(busy||applyingPreset)return
        // The root calls can outlive a page render. Keep the guard until all writes finish.
        applyingPreset=true
        calls.execute {
            val result=runCatching{submitPreset(android.os.Build.MODEL,::api)}
            main.post {
                applyingPreset=false
                if(closed)return@post
                if(route.page==Page.ADVANCED)reload()
                result.getOrElse{it.message?:"无法读取推荐参数"}?.let{message(it)}
            }
        }
    }
    fun write(command:String,done:(JSONObject)->Unit={reload()}){
        if(busy||applyingPreset&&route.page==Page.ADVANCED)return
        busy=true
        when(command.substringBefore(' ')){
            "set_recording","set_fast","set_cell_count","set_double_cell_current","set_half_charge_current"->homeCache.clearReading()
            "delete"->if(homeCache.packet?.optJSONObject("activeRecord")?.optLong("id")==command.substringAfter(' ').toLongOrNull())homeCache.clearReading()
        }
        request(command){busy=false;if(it.optInt("removed")>0)sweepRecords();done(it)}
    }
    fun later(delay:Long,action:()->Unit){
        val ticket=generation
        main.postDelayed({if(!closed&&generation==ticket&&foreground)action()},delay)
    }
    // After the next traversal, not inside the current frame's input/animation callbacks.
    fun afterPageFrame(action:()->Unit){
        val ticket=generation
        app.window.decorView.postOnAnimation{
            if(!closed&&ticket==generation)main.post {
                if(!closed&&ticket==generation)runCatching(action).onFailure{fail(it)}
            }
        }
    }
    fun startWatch()=watch()
    private fun watch(){
        if(mode<0||!foreground||!ready||closed||stream.isNotEmpty()||!app.startup.rootReady)return
        val session=app.startup.root?:return
        app.startup.takeInitialStatus().takeIf { it.isNotBlank() && mode==5 && homeCache.packet==null }?.let { live?.invoke(JSONObject().put("status",JSONObject(it))) }
        val id=UUID.randomUUID().toString();stream=id
        val args=when{
            mode==6->"0 -1 6 1 1 1"
            mode==0->"${route.id} $after 0 1 1 0 1"
            mode==1&&route.page==Page.BATTERY_MORE->"0 -1 1 1 1 0"
            else->"0 -1 $mode 1 0 0"
        }
        calls.execute {
            try {
                session.request(JSONObject().put("id",id).put("stream",true).put("command","/data/adb/aco_battery_app/runtime/bin/curve-client watch $args"))
            }catch(e:Exception){main.post {if(stream==id){stream="";fail(e,liveFailure=true)}}}
        }
    }
    private fun stopPid(value:Int){
        val session=app.startup.root?:return
        if(value>1&&!calls.isShutdown)calls.execute {runCatching {session.api("stop_watch $value")}}
    }
    private fun stopWatch(){stream="";stopPid(pid);pid=0}
    fun event(msg:JSONObject){
        if(closed)return
        val id=msg.optString("id")
        when(msg.optString("event")){
            "stdout" -> runCatching {
                val data=JSONObject(msg.getString("data"))
                val token=data.optInt("streamPid")
                if(token>1){if(id==stream)pid=token else stopPid(token)}
                else if(id==stream&&foreground){
                    if(!data.optBoolean("ok"))error(data.optString("error"))
                    val version=data.optJSONObject("status")?.optLong("listVersion",-1L)?:data.optLong("listVersion",-1L)
                    if(version>=0 && lastList!=version){
                        if(lastList!=null)sweepRecords()
                        lastList=version
                    }
                    if(mode!=5)data.optJSONObject("status")?.let(homeCache::observeStatus)
                    live?.invoke(data)
                }
            }.onFailure {if(id==stream)fail(it,liveFailure=true)}
            "exit","error" -> if(stream==id) {stopWatch();later(800){watch()}}
            "disconnected" -> {stream="";pid=0;homeCache.clearReading()}
        }
    }
    private var syncGeneration=0
    private val sync=Runnable { syncDate(0,syncGeneration) }
    private fun scheduleSync(){
        main.removeCallbacks(sync)
        if(ready&&foreground&&!closed)main.postDelayed(sync,600)
    }
    private var syncing=false
    private val attemptedIcons=mutableSetOf<String>()
    private val iconBacklog=ArrayDeque<String>()
    private var warmingIcon=false
    private fun warmNextIcon(){
        if(warmingIcon||closed||!foreground||!app.startup.rootReady)return
        val pkg=iconBacklog.removeFirstOrNull()?:return
        warmingIcon=true
        iconWorker.execute{
            if(!closed)loadIcon(pkg)
            main.post{
                warmingIcon=false
                if(!closed)main.postDelayed(::warmNextIcon,120)
            }
        }
    }
    private fun syncDate(index:Int,ticket:Int){
        if(ticket!=syncGeneration||closed||!foreground)return
        if(syncing){scheduleSync();return}
        if(!app.startup.rootReady){scheduleSync();return}
        val zone=ZoneId.systemDefault()
        val today=LocalDate.now(zone)
        syncing=true
        io.execute {
            val changed=runCatching { store.collect(zone,today.minusDays(index.toLong()),::api) }
            val missing=if(index==9)runCatching{store.missingIcons()}.getOrDefault(emptyList()) else emptyList()
            main.post {
                syncing=false
                if(ticket!=syncGeneration||closed||!foreground)return@post
                if(changed.getOrNull()==true){
                    usageRefresh?.invoke(today.minusDays(index.toLong()))
                }
                if(index==0&&changed.isFailure&&route.page==Page.USAGE)fail(changed.exceptionOrNull()!!)
                if(index<9)main.postDelayed({syncDate(index+1,ticket)},110)
                else{
                    for(pkg in missing)if(AppMetadataRequest.validKey(pkg)&&attemptedIcons.add(pkg))iconBacklog.addLast(pkg)
                    warmNextIcon()
                    main.postDelayed(sync,30000)
                }
            }
        }
    }
    fun active(value:Boolean){
        foreground=value
        if(!ready)return
        if(value){watch();scheduleSync();sweepRecords();refresh?.invoke()}
        else {syncGeneration++;stopWatch();main.removeCallbacks(sync);dismissUsage()}
    }
    fun close():CountDownLatch {
        dismissUsage()
        clearCover()
        closed=true;generation++;pendingNames.clear();migration.close();main.removeCallbacksAndMessages(null)
        stopWatch();calls.shutdownNow();iconWorker.shutdownNow()
        val latch=CountDownLatch(1)
        io.execute {try{store.close()}finally{latch.countDown()}}
        io.shutdown()
        return latch
    }
}
