package cn.astriafr.acobattery

import android.content.Intent
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.view.Gravity
import android.widget.*
import org.json.JSONObject
import kotlin.math.*

internal val Boolean.bit get()=if(this)1 else 0
internal fun Front.settings(entering:Boolean){
    fun load(command:String,show:(JSONObject)->Unit){
        request(command){data->
            show(data);contentReady()
            // The main page updates its two rows in place. The editors also lock individual fields.
            if(route.page!=Page.SETTINGS){
                val fast=data.getBoolean("fastEnabled")
                live={packet->
                    val status=packet.optJSONObject("status")
                    if(!busy&&status!=null&&status.optBoolean("fastEnabled",fast)!=fast)reload()
                }
            }
            mode=4
            startWatch()
        }
    }
    when(route.page){
        Page.METRICS->load("game_metrics",::metrics)
        Page.MONITOR->load("monitor_appearance",::monitor)
        Page.ADVANCED->{
            val selected=route.chargeAdvanced
            read({
                val data=api("oplus_votes 1")
                val show=selected?:data.getJSONObject("chargeThermal").optBoolean("advancedEnabled")
                data to if(show)chargeCheck(true) else null
            }){(data,check)->advanced(data,entering,check)}
        }
        Page.HELP->{parameterHelp();contentReady()}
        Page.CHARGE_INFO->chargeInfo()
        Page.COOL->{cooling();contentReady()}
        else->load("settings",::general)
    }
}
private fun Front.changeLimit(limit:Int,approved:Int=0){
    val ticket=generation
    changeSettings({retention.change(limit,approved)}){result->
        val count=result.pending
        if(count==0){
            if(result.removed>0){sweepRecords();message("已删除最旧的 " + result.removed + " 条记录")}
            reload()
        }else{
            val description="将删除最旧的 $count 条已结束记录，收藏不计入上限，也不会被删除"
            prompt("最大记录数量设为 $limit 条？",description,listOf("取消" to {},"继续" to {
                if(!closed&&generation==ticket){
                    prompt("确认删除 $count 条记录？","对应的曲线和应用统计将一并删除，无法恢复",listOf("取消" to {},"删除" to {
                        if(!closed&&generation==ticket)changeLimit(limit,count)
                    }),delaySeconds=3)
                }
            }))
        }
    }
}
private fun Front.general(data:JSONObject){
    val config=data.getJSONObject("settings")
    val keys=listOf("deletePct","hidePct","capacityAh","","voltageMin","voltageMax","tempMin","tempMax","screenOnMinutes","screenOffMinutes","fastSeconds","","chargeSeconds","performanceSeconds","energyWh","gaugeIntervalOverride")
    val names=listOf("自动删除百分比","自动隐藏百分比","默认容量量程","","电压下限","电压上限","温度下限","温度上限","亮屏记录间隔","息屏记录间隔","功耗采样间隔","","充电记录间隔","性能采样间隔","默认能量量程","尝试覆盖电流计采样间隔")
    val units=listOf("%","%","Ah","","V","V","℃","℃","分钟","分钟","秒","","秒","秒","Wh","")
    val border=if(dark)hair else color("D9E8E1")
    fun LinearLayout.group(padY:Int=11,title:String?=null,block:LinearLayout.()->Unit)=card(0) {
        setPadding(dp(16),dp(padY),dp(16),dp(padY))
        background=outline(surface,15,if(dark)hair else color("E2E9E6"))
        if(title!=null){
            row{heading(title,section=true)}
            space(10)
        }
        block()
    }
    fun number(i:Int,prefix:String=""):LinearLayout{
        val name=names[i]
        val v=config.str(keys[i])
        val formatted=when(i) {
            10,13 -> config.num(keys[i],1)
            14 -> if(config.isNull(keys[i]))"未设置" else config.num(keys[i],1)
            else -> v
        }
        val field=box(true).apply {
            background=outline(if(dark)tint else color("F6FAF8"),10,border)
            gravity=Gravity.CENTER
            setPadding(dp(8),0,dp(8),0)
            if(prefix.isNotEmpty())put(buttonText(prefix,12,muted),-2,0,1f)
            put(buttonText(formatted,if(prefix.isEmpty())18 else 16,ink).apply{gravity=Gravity.END or Gravity.CENTER_VERTICAL},-2,if(prefix.isEmpty())0 else -2,if(prefix.isEmpty())1f else 0f)
            put(Space(app),1,5)
            put(buttonText(units[i],12,muted),-2,if(prefix.isEmpty())30 else -2)
            contentDescription=name+" "+formatted+units[i]
        }
        field.press {
            val ranges=listOf("0–40","0–80","0.01–20.00","","0.00–5.00","0.00–5.00","-20–100","-20–100","1–10","1–120","0.5–20.0","","1.0–10.0","0.5–20.0","0.0–100.0")
            val digits=when(i){10,12,13,14->1;2,4,5->2;else->0}
            input(name,formatted.takeUnless{it=="—"||it=="未设置"}.orEmpty(),{confirm("恢复默认？",name){write("reset_setting $i")}},units[i],ranges[i]+" "+units[i]+if(digits==0)"\n整数" else "",digits,i==6||i==7,resetOnEmpty=i==14){value->
                val raw=value.toBigDecimal()
                val bounds=ranges[i].split("–")
                require(raw>=bounds.first().toBigDecimal()&&raw<=bounds.last().toBigDecimal())
                if(i in 4..7)require(if(i%2==0)raw.toDouble()<config.optDouble(keys[i+1]) else raw.toDouble()>config.optDouble(keys[i-1]))
                val encoded=when(i){
                    10,12,13->raw.setScale(1).toPlainString()
                    2,4,5,14->raw.movePointRight(2).intValueExact().toString()
                    6,7->(raw.intValueExact()+20).toString()
                    else->raw.intValueExact().toString()
                }
                if(i==0 && raw.signum()>0){
                    chooseCleanup(value){clean->
                        if(clean)confirm("清理已有记录？","曲线和应用统计将删除，无法恢复"){write("set_setting 0 $encoded 1")}
                        else write("set_setting 0 $encoded 0")
                    }
                }else write("set_setting $i $encoded 0")
            }
        }
        return field
    }
    fun LinearLayout.setting(i:Int){
        row {heading(names[i]);put(number(i),40,116)}
    }
    fun LinearLayout.pair(title:String,i:Int,first:String="下限",second:String="上限"){
        label(title,15,ink,true)
        space(10)
        row {
            put(number(i,first),40,0,1f)
            put(Space(app),1,10)
            put(number(i+1,second),40,0,1f)
        }
    }
    // Tile changes, automatic stops and local writes must update both the label and the next tap.
    val updates=mutableListOf<(JSONObject)->Unit>()
    fun syncSwitches(status:JSONObject){updates.forEach{it(status)}}
    fun LinearLayout.liveRow(key:String,draw:LinearLayout.(Boolean)->Unit){
        val host=put(box())
        var current=data.getBoolean(key)
        host.draw(current)
        updates+={status->
            val next=status.optBoolean(key,current)
            if(next!=current){
                current=next
                host.removeAllViews()
                host.draw(current)
            }
        }
    }
    live={packet->if(!busy)packet.optJSONObject("status")?.let(::syncSwitches)}
    body.group(14){
        toggle("记录总开关",data.optBoolean("recordingEnabled")){start->
            confirm(if(start)"开启记录？" else "停止记录？",
                if(start)"重新读取剩余容量和系统电量，可用后开始记录。退出 App 后后台仍会继续记录" else "补读并结束当前记录，然后暂停记录。短记录仍按自动删除设置处理"){
                write("set_recording "+start.bit)
            }
        }
        val problem=data.optString("recordingProblem")
        val hint=when {
            data.optBoolean("recordingEnabled")->"后台持续记录，退出 App 不停止"
            problem.isNotBlank()->"$problem，记录已关闭。开启时重新检查"
            else->"已停止记录，重新开启后建立新记录"
        }
        put(text(hint,11,muted),18,gap=3)
        space(6)
        toggle("通知栏显示",config.optBoolean("dischargeNotificationEnabled")){on->
            if(on)app.requestDischargeNotificationPermission{allowed->if(allowed&&!closed)write("set_discharge_notification 1") else message("未获得通知权限")}
            else write("set_discharge_notification 0")
        }
        space(7)
        liveRow("powerDisplayEnabled"){enabled->
            toggle("性能监视器",enabled,{open(Page.MONITOR)}){write("set_power_display "+it.bit,::syncSwitches)}
        }
    }
    body.group(14) {
        liveRow("fastEnabled"){fast->
            row {
                minimumHeight=dp(39)
                heading("游戏性能统计",section=true){help("游戏性能统计","game")}
                customize(enabled=!fast){open(Page.METRICS)}
                put(action(if(fast)"关闭" else "开启",true){write("set_fast "+(!fast).bit,::syncSwitches)}.apply{setPadding(0,0,0,0)},34,64)
            }
        }
        space(8);setting(10);space(6)
        toggle(names[15],config.optBoolean(keys[15]),info={help(names[15],"gauge")}){write("set_setting 15 ${it.bit} 0")}
        space(7);setting(13)
    }
    body.group(16,"充放电记录") {
        pair("放电记录间隔",8,"亮屏","息屏")
        space(10);setting(12);space(19)
        row {
            for(i in 0..1){
                if(i!=0)put(Space(app),1,10)
                put(box().apply {label(names[i],14,ink,true);put(number(i),40,gap=10)},-2,0,1f)
            }
        }
        label("普通记录结束后按阈值删除或隐藏\n清理已有记录另行确认",12,muted,gap=8)
        space(12)
        row {
            val name="最大记录数量"
            heading(name)
            val field=put(buttonText("…",16,muted).apply{
                background=outline(if(dark)tint else color("F6FAF8"),10,border)
                gravity=Gravity.CENTER
            },40,116)
            database({api("record_retention").getInt("limit")}){limit->
                val value=if(limit==0)"" else limit.toString()
                val display=if(limit==0)"无上限" else "$limit 条"
                field.update(display)
                field.setTextColor(ink)
                field.contentDescription="$name $display"
                field.press {
                    input(name,value,{changeLimit(0)},"条","30–1000 条\n清空为无上限",digits=0,resetOnEmpty=true){raw->
                        changeLimit(RecordRetentionClient.parse(raw))
                    }
                }
            }
        }
        label("收藏的记录不计入在数量内，也不会自动删除",12,muted,gap=8)
    }
    body.group(16,"图表显示") {
        setting(14);space(10);setting(2)
        label("根据电池实际能量和容量填写，仅影响图表显示",12,muted,gap=8)
        space(18);pair("默认电压量程",4)
        space(18);pair("默认温度量程",6)
        label("超出默认量程后自动扩展",12,muted,gap=8)
        val extrema=put(box(),gap=8)
        fun renderExtrema(){
            extrema.removeAllViews()
            extrema.toggle("图表极值显示",showChartExtrema){enabled->
                changeSettings({saveChartExtrema(enabled)}){renderExtrema()}
            }
        }
        renderExtrema()
        curveStyleControls(this)
    }
    body.group(12,"其他") {
        toggle("首页使用时间仅显示本次放电",homeDischargeOnly){enabled->
            changeSettings({saveHomeDischargeOnly(enabled)}){reload()}
        }
        space(8)
        val cells=listOf("单电芯","双电芯")
        val current=data.getInt("cellCount")-1
        val allowReselect=data.optInt("confirmedCellCount")==0
        options(this,"电池电芯数量",current,items=cells,allowReselect=allowReselect){index->
            val hint=if(index==current)"请确认与设备规格一致。后台将按此计算电流和功率"
                else "请确认与设备规格一致。进行中的记录会结束，后续记录将使用新的电芯数量"
            confirm("设为"+cells[index]+"？",hint){write("set_cell_count "+(index+1))}
        }
        space(6)
        if(current==1){
            toggle("双电芯电流倍增",data.optBoolean("doubleCellCurrent",true)){write("set_double_cell_current "+it.bit)}
            label("默认开启，关闭后电流减半显示，功率不变",12,muted,gap=6)
        }else if(current==0){
            toggle("充电电流减半显示",data.optBoolean("halfChargeCurrent")){write("set_half_charge_current "+it.bit)}
            label("默认关闭，开启后电流减半显示，功率不变",12,muted,gap=6)
        }
        space(12)
        fun pair(left:String,right:String,a:()->Unit,b:()->Unit){
            row {
                for((title,action) in listOf(left to a,right to b)){
                    if(childCount!=0)put(Space(app),1,8)
                    val button=action(title,size=13,click=action).apply{
                        background=outline(surface,10,hair)
                        if(title=="清除所有数据")setTextColor(danger)
                    }
                    if(title=="GitHub 主页"){
                        val tone=if(dark)color("8AB4FF") else color("2762C4")
                        button.setTextColor(tone)
                        button.setPadding(dp(25),button.paddingTop,dp(25),button.paddingBottom)
                        val frame=put(FrameLayout(app),36,0,1f)
                        frame.addView(button,-1,-1)
                        frame.addView(LinkIcon(this@general,tone),FrameLayout.LayoutParams(dp(14),dp(14),Gravity.TOP or Gravity.END).apply{
                            marginEnd=dp(8);topMargin=dp(8)
                        })
                    }else put(button,36,0,1f)
                }
            }
        }
        pair("错误日志","恢复默认设置",{open(Page.LOGS)}){
            val reset:()->Unit={
                homeCache.clearReading()
                changeSettings({
                    api("reset_settings")
                    check(api("set_fast 0").opt("fastEnabled")==false){"后台操作未完成。"}
                    if(!data.optBoolean("recordingEnabled"))api("set_recording 1")
                    saveCurveStyle(CurveStyle())
                    saveChartExtrema(true)
                    saveHomeDischargeOnly(false)
                }){theme(null)}
            }
            prompt("恢复默认设置？","恢复默认设置和跟随系统主题。游戏性能统计与性能监视器将关闭，记录总开关将开启。已有记录和备份会保留",
                listOf("取消" to {}, "确认" to reset),note="不会重置「参数设置」中的手动设置")
        }
        space(7);pair("备份","读取备份",{app.dataTransfer.backup()}){app.dataTransfer.restore()}
        space(7);pair("清除所有数据","GitHub 主页",{app.askClearAllData(1)}){
            runCatching{app.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("https://github.com/AstriaFR/ACol-Battery")))}.onFailure {message("无法打开浏览器")}
        }
    }
    val version=app.packageManager.getPackageInfo(app.packageName,0).versionName.orEmpty()
    body.label("ACol电池 $version  AstriaFR / 雨星衡",11,muted,gap=5).gravity=Gravity.CENTER
}
private fun Front.controlCard(name:String,build:LinearLayout.()->Unit){
    body.card(0){
        background=outline(surface,15,if(dark)hair else color("E2E9E6"))
        setPadding(dp(16),dp(12),dp(16),dp(12))
        put(text(name,16,mint,true),22);space(4);build()
    }
}
private val layers=listOf("单图层","多图层")
internal fun Front.options(host:LinearLayout,title:String,selected:Int,enabled:Boolean=true,items:List<String> = layers,
                           allowReselect:Boolean=false,change:(Int)->Unit){
    host.row {
        minimumHeight=dp(36);heading(title)
        val bar=box(true).apply {background=outline(surface,10,hair);setPadding(dp(2),dp(2),dp(2),dp(2))}
        items.forEachIndexed{i,s->
            bar.put(buttonText(s,13,if(i==selected)mint else muted,true).apply{
                gravity=Gravity.CENTER
                if(i==selected)background=round(tint,8)
                if(enabled&&(i!=selected||allowReselect))press{change(i)}
            },-1,0,1f)
        }
        if(!enabled)bar.alpha=.45f
        put(bar,35,if(items.size==4)186 else 122)
    }
}
private fun Front.metrics(data:JSONObject){
    val editable=!data.getBoolean("fastEnabled")
    val b=data.getInt("battery");val p=data.getInt("performance")
    val labels=listOf(listOf("剩余容量","系统电量","电流","电压","实时功率","电池温度","剩余能量（估算）"),
        listOf("帧率","CPU 各簇使用率","CPU 各簇频率","GPU 使用率","GPU 频率","最低帧率","CPU / GPU 最高温度","RAM 已用"))
    labels.forEachIndexed { group,items->
        controlCard(if(group==0)"功耗曲线" else "性能曲线"){
            val mask=if(group==0)b else p
            for(index in if(group==0)items.indices.toList() else listOf(0,5,2,1,4,3,6,7)){
                val name=items[index]
                val bit=1 shl index
                toggle(name,mask and bit!=0,enabled=editable){on->
                    var next=mask xor bit
                    if(group==0){
                        if(on&&bit==64)next=next or 9
                        if(next and 9!=9)next=next and 64.inv()
                        write("set_game_metrics $next $p")
                    }else write("set_game_metrics $b $next")
                }
                getChildAt(childCount-1).layoutParams.height=dp(36)
                if(group==1&&bit==32)options(this,"帧率采样方式",if(p and 32!=0)0 else data.optBoolean("taskFpsCallback").bit,editable&&p and 32==0){write("set_game_metrics $b $p $it")}
            }
        }
    }
}
private fun Design.settingSlider(name:String,limit:Int,initial:Int)=SeekBar(app).apply{
    max=limit
    keyProgressIncrement=1
    background=null
    thumbTintList=null
    progressTintList=null
    progressBackgroundTintList=null
    val rail=round(if(dark)color("24372E") else color("DEEAE6"),3)
    val fill=ClipDrawable(round(mint,3),Gravity.LEFT,ClipDrawable.HORIZONTAL)
    progressDrawable=LayerDrawable(arrayOf(rail,fill)).apply{
        setId(0,android.R.id.background)
        setId(1,android.R.id.progress)
        for(i in 0..1){
            setLayerHeight(i,dp(6))
            setLayerGravity(i,Gravity.FILL_HORIZONTAL or Gravity.CENTER_VERTICAL)
        }
    }

    val radius=dp(16)
    val halo=StateListDrawable().apply{
        fun glow(alpha:Int)=round((mint and 0xFFFFFF) or (alpha shl 24),16).apply{setSize(radius*2,radius*2)}
        addState(intArrayOf(android.R.attr.state_pressed),glow(48))
        addState(intArrayOf(android.R.attr.state_focused),glow(36))
        addState(intArrayOf(),glow(0))
        setEnterFadeDuration(80)
        setExitFadeDuration(110)
    }
    thumb=LayerDrawable(arrayOf(halo,round(surface,11),round(mint,9),round(surface,5))).apply{
        for(i in 1..3){
            val inset=dp(when(i){1->5;2->7;else->11})
            setLayerInset(i,inset,inset,inset,inset)
        }
    }
    splitTrack=false
    setPadding(radius,0,radius,0)
    thumbOffset=radius
    contentDescription=name
    progress=initial
}

internal fun Design.percentSlider(controls:LinearLayout,name:String,initial:Int,range:IntProgression,
                                  preview:(Int)->Unit={},commit:(Int)->Unit):(Int)->Unit{
    val caption=controls.put(box(true),22,gap=4)
    caption.heading(name)
    val value=caption.put(text("",15,mint,true),-2,-2)
    fun position(percent:Int)=(percent-range.first)/range.step
    val bar=controls.put(settingSlider(name,position(range.last),position(initial)),40)
    fun update(percent:Int){
        bar.progress=position(percent)
        value.update("$percent%")
        bar.stateDescription=value.text
        preview(percent)
    }
    update(initial)
    bar.setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener{
        private var dragging=false
        override fun onProgressChanged(bar:SeekBar,p:Int,user:Boolean){
            if(!user)return
            val percent=range.first+p*range.step
            update(percent)
            if(!dragging)commit(percent)
        }
        override fun onStartTrackingTouch(bar:SeekBar){dragging=true}
        override fun onStopTrackingTouch(bar:SeekBar){
            dragging=false
            commit(range.first+bar.progress*range.step)
        }
    })
    return ::update
}

private fun Front.monitor(data:JSONObject){
    val values=data.getJSONArray("values")
    val order=data.getString("order")
    val names=listOf("帧率","CPU 图表","CPU 频率","GPU 图表","GPU 频率","功耗","温度","平均电压")
    fun set(i:Int,v:Int){
        require(v>=0)
        write("set_monitor_appearance "+(0 until values.length()).joinToString(" "){if(i==it)"$v" else values.getString(it)})
    }
    controlCard("显示项目"){
        val rows=put(box())
        for(c in order){
            val bit=1 shl (c-'1')
            rows.toggle(names[c-'1'],values.getInt(0) and bit!=0){set(0,values.getInt(0) xor bit)}
            val bar=rows.getChildAt(rows.childCount-1)
            bar.layoutParams.height=dp(36);bar.tag=c
            bar.setOnLongClickListener {
                it.startDragAndDrop(android.content.ClipData.newPlainText("order",c.toString()),android.view.View.DragShadowBuilder(it),it,0)
            }
        }
        rows.setOnDragListener { _,e->
            val bar=e.localState as? android.view.View
            if(bar==null||bar.parent!==rows)false else {
                when(e.action){
                    android.view.DragEvent.ACTION_DRAG_STARTED->bar.alpha=.35f
                    android.view.DragEvent.ACTION_DRAG_LOCATION->{
                        val dest=(e.y/dp(36)).toInt().coerceIn(0,rows.childCount-1)
                        if(rows.indexOfChild(bar)!=dest){rows.removeView(bar);rows.addView(bar,dest)}
                    }
                    android.view.DragEvent.ACTION_DROP->{
                        val updated=(0 until rows.childCount).joinToString(""){rows.getChildAt(it).tag.toString()}
                        if(updated!=order)write("set_monitor_order $updated")
                    }
                    android.view.DragEvent.ACTION_DRAG_ENDED->{bar.alpha=1f;if(!e.result)reload()}
                };true
            }
        }
        options(this,"帧率采样方式",values.getInt(17),enabled=!data.getBoolean("fastEnabled")){set(17,it)}
    }
    controlCard("颜色阈值"){
        val colors=listOf("黄色","橙色","红色")
        row{
            put(Space(app),1,59)
            for(t in colors)put(text(t,12,muted).apply{gravity=Gravity.CENTER},18,0,1f)
        }
        for((offset,title) in listOf(1 to "CPU 图表",7 to "放电功耗",10 to "电池温度")){
            space(7)
            row{
                put(text(title,12,muted),32,59)
                repeat(3){n->
                    val i=offset+n
                    val u=when(offset){1->"%";7->"W";else->"℃"}
                    val low=if(n==0)0 else values.getInt(i-1)+1
                    val high=if(n<2)values.getInt(i+1)-1 else if(offset==1)100 else 999
                    if(n!=0)put(Space(app),1,7)
                    put(action(values.getString(i)+u,size=13){
                        input(title+" "+colors[n],values.getString(i),{write("reset_monitor_threshold $i")},u,"$low–$high $u",0){
                            val v=it.toInt();require(v in low..high);set(i,v)
                        }
                    }.apply{setPadding(0,0,0,0)},32,0,1f)
                }
            }
        }
    }
    controlCard("外观"){
        for((i,name) in listOf(15 to "悬浮窗大小",4 to "白字背景不透明度",14 to "黑字背景不透明度")){
            val range=if(i==15)50..200 step 5 else 0..100
            percentSlider(this,name,values.getInt(i),range){set(i,it)}
        }
        val auto=values.getInt(13)==1
        toggle("跟随状态栏文字颜色",auto){set(13,it.bit)}
        options(this,"文字颜色",if(auto)-1 else 1-values.getInt(5),!auto,listOf("黑色","白色")){set(5,1-it)}
        options(this,"横屏位置",values.getInt(6),true,listOf("顶部","底部")){set(6,it)}
        toggle("自动偏移防烧屏",data.optBoolean("burnInShift")){write("set_monitor_burn_in_shift "+it.bit)}
    }
    body.label("帧率、CPU 和 GPU 跟随性能采样间隔，功耗和电池温度跟随功耗采样间隔",11,muted,gap=10)
}
