package cn.astriafr.acobattery

import android.widget.*
import android.view.Gravity
import android.view.View
import java.util.Locale
import kotlin.math.*
import org.json.JSONObject

private fun Double.display(unit:String="",digits:Int=0):String {
    if(!isFinite())return "—"
    val s=String.format(Locale.US,"%,."+digits+"f",this)
    return (if(digits>0)s.trimEnd('0').trimEnd('.') else s)+if(unit.isBlank())"" else " $unit"
}
private fun Double.qmax(design:Double)=when{this<=0->Double.NaN;design>0&&this>design*1.3->this/2;else->this}
private fun Double.capacity(design:Double)=display("mAh")+if(isFinite()&&this>=0&&design>0)" ("+(this*100/design).f(1)+"%)" else ""
private fun Double.current()=if(abs(this)>=1000)(this/1000).f(2)+" A" else display("mA")
private fun Double.withLimit(limit:Double)=current()+if(limit.isFinite())" / "+limit.current().replace(" ","") else ""
private fun Double.volts()=if(isFinite())(this/1000).f(3)+" V" else "—"
internal fun JSONObject.coefficients()=optJSONArray("coefficients")?.objects().orEmpty().filter{
    it.optDouble("cutoffMv").isFinite()&&it.optDouble("fccOffset").isFinite()&&it.optDouble("sohOffset").isFinite()
}.sortedBy{it.optInt("cutoffMv")}

// Account for skipped SOH values when checking the low-cutoff capacity bound.
private fun JSONObject.limited(first:JSONObject?):Boolean {
    if(first==null||optBoolean("compensationFloorConfirmed")||optInt("cutoffMv")>=first.optInt("cutoffMv"))return false
    val design=optDouble("designCapacity");val fcc=optDouble("fcc");val soh=optDouble("soh")
    val offset=first.optInt("fccOffset")
    if(!(design>0&&fcc>0&&soh>0&&offset>0))return false
    fun adjust(n:Int)=min(100,n+n*first.optInt("sohOffset")/100)
    val base=(100 downTo 1).firstOrNull{adjust(it)<=soh}?:return false
    val a=adjust(base);val b=adjust(base+1)
    val part=if(soh==a.toDouble())0.0 else if(b>soh)(soh-a)/(b-a) else return false
    val expected=(design-offset*base/100-(offset*(base+1)/100-offset*base/100)*part).roundToInt()
    return expected>0&&abs(fcc-expected)<expected*.005
}
private fun Front.batteryCards(snapshot:JSONObject?=null):(JSONObject)->Unit {
    val saved=snapshot!=null
    val values=mutableMapOf<String,TextView>()
    val labels=mutableMapOf<String,TextView>()
    lateinit var measurements:LinearLayout
    lateinit var targetInput:LinearLayout
    lateinit var reverse:LinearLayout
    fun LinearLayout.optional(block:LinearLayout.()->Unit)=put(box().apply{
        setPadding(0,dp(5),0,0)
        block()
        visibility=android.view.View.GONE
    })
    var last=JSONObject()
    fun LinearLayout.field(key:String,title:String){
        if(childCount>0)space(if(saved)9 else 5)
        labels[key]=put(text(title,if(saved)14 else 13,muted).apply{if(!saved)cssSize(12.6f)},if(saved)21 else 19)
        values[key]=put(text("—",if(saved)19 else 17,ink,true),if(saved)28 else 25,gap=1)
    }
    fun group(block:LinearLayout.()->Unit){
        val card=body.card(if(saved)12 else 8,build=block)
        if(!saved&&body.childCount>1)(card.layoutParams as LinearLayout.LayoutParams).topMargin=px(3.67f)
    }
    if(!saved)group {
        field("cycles","循环计数（cycle_count）")
        field("rm","当前剩余电量")
        field("qmax","电池最大化学容量（batt_qmax）")
        field("designCapacity","电池设计容量")
    }
    group {
        if(saved){
            label(snapshot.getLong("completed_wall").stamp("yyyy/MM/dd HH:mm"),16,ink,true)
            label("循环次数："+snapshot.num("cycles"),13,muted,gap=6)
            space(7)
            if(snapshot.optJSONObject("snapshot")?.isNull("tailRm")==false)field("tailRm","尾充剩余电量（RM）")
            field("qmax","电池最大化学容量（batt_qmax）")
        }
        field("fcc","满充容量（battery_fcc）");field("rawFcc","原始满充容量（计算值）")
        field("soh","电池健康（battery_soh）");field("rawSoh","原始电池健康（计算值）")
        field("cutoffMv","电量计截止电压（GAUGE_TERM_VOLTAGE）");field("floatVoltageMv","浮充电压（FV_MIN）")
        if(!saved){
            label("某些数值可能会与实际有偏差，可参考充电记录电流积分",11,muted,gap=6)
            val note=put(box(true),gap=4)
            note.put(text("修改截止电压后可能会不准确，需完成完整循环校准",11,muted),-2,-2)
            note.put(Space(app),1,4)
            note.put(InfoIcon(this@batteryCards),13,13)
            note.contentDescription="修改截止电压后可能会不准确，需完成完整循环校准。查看原始值计算说明"
            note.press{batteryExplanation(last)}
        }
    }
    if(!saved){
        group {
            field("voltage","电池电压（bcc_parms）");field("batteryCurrent","电池电流（bcc_parms）")
            field("power","电池功率");field("protocol","充电协议（charge_type）")
            field("handshake","握手功率")
            field("usb","USB 输入电压（usb/voltage_now）")
            measurements=optional{
                field("inputCurrent","USB 输入电流（usb/current_now）")
                field("inputPower","USB 输入功率")
            }
            targetInput=optional{field("input","目标输入电流")}
            reverse=optional{field("tx","无线反充")}
            space(5)
            row {
                val temperatures=put(box(),-2,0,1f)
                temperatures.field("temperature","电池温度 / 壳温")
                put(action("参数设置",size=11){open(Page.ADVANCED)}.apply{
                    setPadding(dp(7),0,dp(7),0);background=outline(surface,9,if(dark)hair else color("D9E8E1"))
                },31,64)
            }
        }
        group {field("serial","电池序列号（battery_sn）");field("manufactureDate","电池生产日期（battery_manu_date）");field("batteryType","电池类型（battery_type）")}
    }
    fun update(key:String,s:String){values[key]?.update(s)}
    fun info(i:JSONObject){
        if(explanationChanged!=null&&last!=i)explanationChanged?.invoke(i)
        last=i
        val design=i.optDouble("designCapacity")
        val cutoff=i.optDouble("cutoffMv")
        val rows=i.coefficients().filter{it.optInt("cutoffMv")>0}
        val tier=rows.lastOrNull{it.optInt("cutoffMv")<=cutoff}
        val plain=i.optBoolean("noCompensation",!saved&&cutoff>0&&rows.isNotEmpty()&&(tier==null||tier.optInt("fccOffset")==0&&tier.optInt("sohOffset")==0))
        val above=if(!plain)i.optDouble("rawFccAbove") else if(!saved&&i.limited(rows.firstOrNull()))i.optDouble("fcc") else i.optDouble("fccAbove")
        val ref=if(plain)"fcc" else "rawFcc"
        val marked=if(saved)i.optJSONArray("nearActual")?.let{a->(0 until a.length()).map{a.getString(it)}}.orEmpty() else listOf(ref)
        update("qmax",i.optDouble("qmax").qmax(design).capacity(design))
        for(key in listOf("fcc","rawFcc")){
            val v=i.optDouble(key)
            val bound=key==ref&&above>0&&(saved||cutoff>0)
            val green=bound||key in marked&&v>0&&(saved||cutoff>0)
            update(key,when{plain&&key=="rawFcc"->"——";bound->"＞"+above.display("mAh");green->v.capacity(design);else->v.display("mAh")})
            values[key]?.setTextColor(if(green)mint else ink)
        }
        update("cycles",i.optDouble("cycles").display())
        update("soh",i.optDouble("soh").display("%"));update("rawSoh",if(plain)"——" else i.optDouble("rawSoh").display("%",2))
        update("cutoffMv",cutoff.display("mV"));update("floatVoltageMv",i.optDouble("floatVoltageMv",i.optDouble("floatVoltageMaxMv")).display("mV"))
        for(key in listOf("tailRm","designCapacity"))update(key,i.optDouble(key).display("mAh"))
        for(key in listOf("serial","manufactureDate","batteryType"))update(key,i.str(key))
    }
    if(snapshot!=null)info(snapshot.optJSONObject("snapshot")?:snapshot)
    return {packet->
        val r=packet.optJSONObject("status")?.optJSONObject("reading")?:JSONObject()
        fun source(key:String,label:String,src:String){labels[key]?.update(label+if(src.isBlank())"" else "（$src）")}
        source("rm","当前剩余电量",when(val s=r.optString("rmSource")){"android"->"CHARGE_COUNTER";"battery_rm","charge_now"->s;else->""})
        update("rm",r.optDouble("rm").display("mAh"))
        val dual=r.optInt("cellCount")==2
        val a=r.optDouble("cell1");val b=r.optDouble("cell2");val mv=r.optDouble("voltage")
        source("voltage","电池电压",if(r.optString("voltageSource")=="android")"系统电压" else "bcc_parms")
        update("voltage",if(dual&&a.isFinite()&&b.isFinite())(a/1000).f(3)+" / "+b.volts()+"　"+(a+b).volts() else mv.volts())
        val limit=r.optDouble("batteryCurrentLimit")
        val currentSource=when(r.optString("currentSource")){"android"->"CURRENT_NOW";"ibat_ma"->"ibat_ma";else->"bcc_parms"}
        val charge=LiveCharge(r)
        val limitSource=if(charge.receiver)"WLS_NOR_FCC" else "WIRED_FCC"
        source("batteryCurrent","电池电流",currentSource+if(limit.isFinite())" / $limitSource" else "")
        update("batteryCurrent",r.optDouble("displayCurrent",r.optDouble("current")).withLimit(limit))
        val watts=r.optDouble("power",mv*r.optDouble("current")*(if(dual)2 else 1)/1000000)
        update("power",if(watts.isFinite())watts.f(if(abs(watts)<10)2 else if(abs(watts)<100)1 else 0)+"W" else "—")
        if(!saved){
            measurements.visibility=if(charge.receiver||charge.showUsbMeasurements)android.view.View.VISIBLE else android.view.View.GONE
            targetInput.visibility=if(charge.showUsbMeasurements)android.view.View.GONE else android.view.View.VISIBLE
            reverse.visibility=if(charge.reverse!=null)android.view.View.VISIBLE else android.view.View.GONE
        }
        charge.reverse?.let{update("tx",it)}
        source("protocol","充电协议",if(charge.receiver||r.optBoolean("wirelessOverlap"))"" else "charge_type")
        update("protocol",charge.protocol)
        val targetMa=r.optDouble("targetInputCurrent")
        val targetSource=r.optString("targetInputCurrentSource","")
        if(charge.receiver){
            source("handshake","无线档位功率","adapter_power")
            source("usb","无线接收电压","VOUT")
            update("usb",r.optDouble("wirelessMv").volts())
            source("inputCurrent","无线接收电流","IOUT")
            source("inputPower","无线接收功率","")
            update("inputCurrent",r.optDouble("wirelessMa").current())
            update("inputPower",r.optDouble("wirelessWatts").display("W",2))
        }else{
            val fromLog=r.optBoolean("usbInputFromLog")
            source("handshake","握手功率",charge.sourceLabel)
            source("usb","USB 输入电压",if(fromLog)"wired_vbus_mv" else "usb/voltage_now")
            val usbSource=if(fromLog)"wired_ibus_ma" else "usb/current_now"
            source("inputCurrent","USB 输入电流",usbSource+if(targetMa.isFinite()&&targetSource.isNotBlank())" / $targetSource" else "")
            source("inputPower","USB 输入功率","")
            update("usb",r.optDouble("usbInputVoltage").volts())
            update("inputCurrent",r.optDouble("usbInputCurrent").withLimit(targetMa))
            update("inputPower",r.optDouble("usbInputWatts").display("W",2))
        }
        update("handshake",charge.fullPower)
        source("input","目标输入电流",targetSource)
        update("input",targetMa.current())
        update("temperature",r.num("temp",1," ℃")+" / "+r.num("shellTemp",1," ℃"))
        packet.optJSONObject("batteryInfo")?.let(::info)
    }
}
private fun Front.exportHistory(points:List<DoubleArray>){
    read({
        val file=app.chartExport
        val token=file.begin("电池健康趋势.csv")
        check(token.isNotEmpty())
        try{
            check(file.append(token,"\uFEFF日期,循环次数,Qmax_mAh,满充容量_mAh,尾充剩余电量_mAh\r\n"))
            for(batch in points.chunked(128)){
                val csv=batch.joinToString(""){r->
                    fun cell(i:Int)=if(r[i].isFinite())r[i].f() else ""
                    r[0].toLong().stamp("yyyy-MM-dd HH:mm:ss.SSS")+","+cell(1)+","+cell(6)+","+(if(r[7]>0)"＞" else "")+cell(3)+","+cell(5)+"\r\n"
                }
                check(file.append(token,csv))
            }
            check(!closed&&file.finish(token))
        }catch(t:Throwable){file.cancel(token);throw t}
    }){}
}
internal fun Front.deleteSnapshot(id:Long){
    confirm("删除此历史记录？","将删除这条电池快照，充放电记录不受影响。删除后无法恢复"){write("battery_history_delete $id"){if(route.page==Page.HISTORY)reload() else back()}}
}
internal data class HistoryPosition(val oldest:Long,val anchor:Long,val index:Int)

internal fun Front.battery(){
    when(route.page){
        Page.BATTERY->{mode=1;live=batteryCards();contentReady()}
        Page.HISTORY->{
            body.space(10)
            body.row{
                put(action("历史趋势"){open(Page.TREND)}.apply{background=outline(surface,10,hair)},41,0,1f)
                put(Space(app),1,10)
                put(action("手动记录"){confirm("是否手动记录电池信息？","尾充完成时会自动记录较精确的数值"){write("battery_history_record")}}.apply{background=outline(surface,10,hair)},41,0,1f)
            }
            val list=body.put(box())
            val viewport=scroll
            val more=body.put(text("正在加载…",14,mint),gap=12)
            more.minHeight=dp(45);more.gravity=Gravity.CENTER
            val position=route.history
            val rowHeight=dp(62)
            val gap=px(8.5f)
            var latest=0L
            var oldest=0L
            var hasMore=false
            var loading=false
            var retryAt=0L
            fun footer(){
                more.update(when{
                    loading->"正在加载…"
                    retryAt>0->"读取失败"
                    list.childCount==0->"暂无电池历史记录"
                    else->""
                })
            }
            fun add(item:JSONObject,head:Boolean){
                val id=item.getLong("id");latest=maxOf(id,latest)
                if(oldest==0L||id<oldest)oldest=id
                val row=box(true).apply{
                    background=outline(surface,10,hair);setPadding(dp(14),0,dp(14),0)
                    put(text(item.getLong("completed_wall").stamp("yyyy/MM/dd")+"  ·  循环次数："+item.num("cycles"),15),-2,0,1f)
                    put(text("›",22,muted),-2,-2)
                    press{
                        route.history=HistoryPosition(oldest,id,list.indexOfChild(this))
                        open(Page.SNAPSHOT,id)
                    }
                    setOnLongClickListener{deleteSnapshot(id);true}
                }
                list.addView(row,if(head)0 else -1,LinearLayout.LayoutParams(-1,rowHeight).apply{topMargin=gap})
            }
            var epoch=0
            var checking=false
            fun checkHead(){
                if(checking)return
                checking=true
                val token=++epoch
                val cursor=latest
                read({runCatching{api("battery_history $cursor 1")}}){result->
                    checking=false
                    result.onSuccess{data->
                        val count=list.childCount
                        data.getJSONArray("items").objects().sortedBy{it.getLong("id")}.forEach{
                            if(it.getLong("id")>latest)add(it,true)
                        }
                        val inserted=list.childCount-count
                        if(inserted>0&&scroll.scrollY>0){
                            // Wait for the longer list before scrolling, especially at the old bottom.
                            scroll.addOnLayoutChangeListener(object:View.OnLayoutChangeListener{
                                override fun onLayoutChange(v:View,l:Int,t:Int,r:Int,b:Int,ol:Int,ot:Int,or:Int,ob:Int){
                                    v.removeOnLayoutChangeListener(this)
                                    if(v===scroll&&!closed&&v.scrollY>0)v.scrollBy(0,inserted*(rowHeight+gap))
                                }
                            })
                        }
                        footer()
                    }.onFailure{fail(it)}
                    later(5000){if(epoch==token)checkHead()}
                }
            }
            fun fetch(initial:Boolean=false){
                if(loading||closed||viewport!==scroll)return
                if(!initial){
                    if(!hasMore||!foreground||viewport.height==0||list.isLayoutRequested)return
                    if(list.bottom-viewport.scrollY-viewport.height>2*(rowHeight+gap))return
                    if(android.os.SystemClock.elapsedRealtime()<retryAt)return
                }
                val before=if(initial)0L else oldest
                loading=true
                retryAt=0L
                footer()
                val ticket=generation
                read({runCatching{
                    val rows=mutableListOf<JSONObject>()
                    var cursor=before
                    var next:Boolean
                    do{
                        check(!closed&&ticket==generation)
                        val data=api("battery_history $cursor 0")
                        val page=data.getJSONArray("items").objects()
                        rows+=page
                        next=data.optBoolean("more")&&page.isNotEmpty()
                        if(next)cursor=page.last().getLong("id")
                    }while(before==0L&&next&&position!=null&&cursor>position.oldest)
                    rows to next
                }}){result->
                    loading=false
                    val (rows,next)=result.getOrElse{
                        if(initial)fail(it) else{
                            retryAt=android.os.SystemClock.elapsedRealtime()+5000
                            footer()
                            later(5000){if(retryAt>0)fetch()}
                        }
                        return@read
                    }
                    rows.forEach{add(it,false)}
                    hasMore=next
                    footer()
                    if(initial){
                        // Keep the selected row at the same offset if newer snapshots arrived.
                        if(position!=null){
                            val index=rows.indexOfFirst{it.getLong("id")==position.anchor}
                            if(index>=0)route.scroll=maxOf(0,route.scroll+(index-position.index)*(rowHeight+gap))
                            route.history=null
                        }
                        contentReady()
                        refresh={checkHead();fetch()}
                        val token=++epoch
                        later(5000){if(epoch==token)checkHead()}
                    }
                }
            }
            viewport.setOnScrollChangeListener{_,_,_,_,_->fetch()}
            // Recheck after restoring the scroll position or filling a tall viewport.
            viewport.addOnLayoutChangeListener{_,_,_,_,_,_,_,_,_->fetch()}
            fetch(initial=true)
        }
        Page.SNAPSHOT->request("battery_history_detail "+route.id){batteryCards(it.getJSONObject("item"));contentReady()}
        else->read({
            val entries=mutableListOf<DoubleArray>()
            var after=0L;var through=0L
            while(!closed){
                val data=api("battery_history_trend $after $through")
                for(item in data.getJSONArray("items").objects()){
                    val design=item.optDouble("designCapacity")
                    entries+=doubleArrayOf(item.optDouble("wall"),item.optDouble("cycles"),item.optDouble("qmax").qmax(design),item.optDouble("fccAbove").takeIf{it>0}?:item.optDouble("fcc"),design,item.optDouble("tailRm"),item.optDouble("qmax"),item.optDouble("fccAbove"))
                }
                if(data.isNull("nextAfter"))break
                through=data.getLong("through")
                after=data.getLong("nextAfter").also{check(it>after)}
            }
            entries.filter {it[0].isFinite()}.sortedBy {it[0]}
        }){points->
            plot(points,listOf(Signal("cycles",1,"循环次数","次",0),Signal("qmax",2,"Qmax","mAh",0),Signal("fcc",3,"满充容量","mAh",0),Signal("tailRm",5,"尾充电量","mAh",0)),"history",{exportHistory(points)}){it.stamp("yyyy/M/d")}
            contentReady()
        }
    }
}
