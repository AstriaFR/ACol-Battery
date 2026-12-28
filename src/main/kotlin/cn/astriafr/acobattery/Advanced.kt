package cn.astriafr.acobattery

import org.json.JSONObject
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.*

internal fun Front.bindCurrentLimits(view:android.view.View,key:String?=null){
    view.setOnLongClickListener{
        read({runCatching{currentLimits(api("oplus_votes"))}.getOrNull()}){limits->
            if(limits.isNullOrEmpty()){
                message(if(limits==null)"限流来源读取失败" else "暂无限流来源")
                return@read
            }
            val card=box().apply{setPadding(dp(18),dp(16),dp(18),dp(14))}
            val dialog=modal(card)
            card.row{
                put(text("限流来源",16,ink,true),32,0,1f)
                put(action("关闭",size=12){dialog.dismiss()},32,58)
            }
            val rows=box()
            card.put(ScrollView(app).apply{addView(rows)},-2,-1,1f,gap=6)
            for(limit in limits){
                if(rows.childCount>0)rows.line()
                rows.space(8)
                rows.row{
                    put(text(currentNames.getValue(limit.key),14,if(limit.key==key)mint else ink,true),-2,0,1f)
                    put(text(limit.value,14,if(limit.disabled)muted else ink,true),-2,-2)
                }
                rows.label(limit.key+if(limit.source.isBlank())"" else " · "+limit.source,11,muted,gap=3)
                rows.space(8)
            }
            dialog.show()
        }
        true
    }
}

private data class Field(val name:String,val unit:String="mV",val limit:Int=0,val dischargeVoltage:Boolean=false)
private val overrides=linkedMapOf(
    "GAUGE_TERM_VOLTAGE" to Field("电量计截止电压",dischargeVoltage=true),
    "GAUGE_SHUTDOWN_VOLTAGE" to Field("软件关机电压",dischargeVoltage=true),
    "DEC_DELTA" to Field("浮充降压修正"),"FV_MAX" to Field("浮充电压上限"),"FV_MIN" to Field("浮充电压设定"),
    "GAUGE_UPDATE" to Field("电流计采样间隔","s",20000),"COOL_DOWN" to Field("温控限流档位",""),
    "WIRED_FCC" to Field("普通有线电池电流","mA",6000),"WIRED_ICL" to Field("普通有线输入电流","mA",3000),
    "PPS_CURR" to Field("PPS 电流","mA",7000),"UFCS_CURR" to Field("UFCS 电流","mA",12000)
)
// Each fixed-height reading is one accessible, independently invalidated cell.
private class ReadingCell(ui:Design,private val name:String,private val profile:Boolean,
                          private val divider:Boolean):View(ui.app){
    private val label=TextPaint(Paint.ANTI_ALIAS_FLAG).apply{
        textSize=11f*ui.unit
        color=ui.muted
        fontFeatureSettings="tnum"
    }
    private val number=TextPaint(Paint.ANTI_ALIAS_FLAG).apply{
        typeface=Typeface.create(Typeface.SANS_SERIF,500,false)
        fontFeatureSettings="tnum"
        textAlign=Paint.Align.RIGHT
    }
    private val labelWidth=label.measureText(name)
    private val gap=ui.dp(4).toFloat()
    private val minSize=ui.dp(9).toFloat()
    private val normalSize=12f*ui.unit
    private val textHeight=ui.dp(23).toFloat()
    private val rule=ui.hair
    private var value=""
    private var shown=""
    private var labelEnd=0f

    fun bind(text:String,tone:Int){
        if(value==text&&number.color==tone)return
        number.color=tone
        if(value!=text){
            value=text
            contentDescription="$name $text"
            fit(width)
        }
        invalidate()
    }

    private fun fit(w:Int){
        if(w<=0)return
        number.textSize=normalSize
        if(profile){
            val available=(w-labelWidth-gap).coerceAtLeast(0f)
            while(number.textSize>minSize&&number.measureText(value)>available)
                number.textSize=maxOf(minSize,number.textSize-1f)
            shown=TextUtils.ellipsize(value,number,available,TextUtils.TruncateAt.MIDDLE).toString()
        }else shown=value
        labelEnd=(w-number.measureText(shown)-gap).coerceAtLeast(0f)
    }

    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int){fit(w)}
    override fun onDraw(canvas:Canvas){
        canvas.save()
        canvas.clipRect(0f,0f,labelEnd,textHeight)
        canvas.drawText(name,0f,(textHeight-label.ascent()-label.descent())/2,label)
        canvas.restore()
        canvas.drawText(shown,width.toFloat(),(textHeight-number.ascent()-number.descent())/2,number)
        if(divider){
            val tone=label.color
            label.color=rule
            canvas.drawRect(0f,textHeight,width.toFloat(),height.toFloat(),label)
            label.color=tone
        }
    }
}

internal fun protocolWarmNote(data:JSONObject,ppsCharging:Boolean):String?{
    val ufcs=data.optInt("ufcsWarmDeciC")
    val pps=data.optInt("ppsWarmDeciC")
    val usePps=pps>0&&(ppsCharging||ufcs<=0)
    val boundary=if(usePps)pps else ufcs
    if(boundary<=0)return null
    val protocol=if(usePps)"PPS" else "UFCS"
    val warm=(boundary/10.0).f(1).removeSuffix(".0")
    return "还可能受到系统温控限制而降流，$protocol 暖区界限为 ${warm}℃。"
}

internal fun Front.advanced(data:JSONObject,entering:Boolean){
    val nodes=data.getJSONObject("nodes")
    val thermal=data.getJSONObject("chargeThermal")
    // The help button is available before the wireless card is attached.
    wirelessHelpAvailable=(data.optJSONObject("wireless")?.length()?:0)>0
    val sections=ArrayDeque<()->Unit>()
    fun section(build:LinearLayout.()->Unit){
        sections.addLast{body.card(13,build=build)}
    }
    val fields=overrides+mapOf("TARGET_TERM_VOLTAGE" to Field("厂商截止"),"TARGET_SHUTDOWN_VOLTAGE" to Field("厂商关机"),"FV_DEC" to Field("FV_DEC"),"VOOC_CURR" to Field("VOOC_CURR","mA"))
    val modes=listOf("","CHG_DISABLE","WIRED_CHARGE_SUSPEND","PLC")
    val modeNames=listOf("无","暂停","禁止","旁路")
    fun modeIndex(n:JSONObject)=modes.indexOfFirst{n.optJSONObject(it)?.optBoolean("forced")==true}.coerceAtLeast(0)
    val accents=mapOf("GAUGE_TERM_VOLTAGE" to "截止电压","GAUGE_SHUTDOWN_VOLTAGE" to "关机电压","GAUGE_UPDATE" to "电流采样间隔","mode" to "限制充电")
    val effective=mutableMapOf<String,ReadingCell>()
    fun show(key:String,v:Int)=if(key=="GAUGE_UPDATE")(v/1000.0).f(1).removeSuffix(".0") else v.toString()
    fun paintReadings(n:JSONObject){
        for((key,value) in effective){
            val node=n.optJSONObject(key)
            val missing=node==null||node.optBoolean("missing")
            val disabled=node?.optString("disabledBy","")?.isNotBlank()==true
            val highlight=if(key=="FV_DEC")floatDecrementAdjusted(n) else node?.optBoolean("forced")==true
            value.bind(when{
                key=="mode"->if(modes.drop(1).none{n.has(it)})"接口缺失" else modeNames[modeIndex(n)]
                missing->"接口缺失"
                disabled->"禁用"
                node.isNull("effective")->"—"
                else->(show(key,node.getInt("effective"))+" "+fields.getValue(key).unit).trim()
            },if(highlight&&!disabled)mint else ink)
        }
    }
    val fastDropMv=data.optInt("fastDropSocMv").takeIf{it>0}
    val reserve=data.optJSONObject("reserveSoc")
    val reserveStock=data.optInt("reserveSocStock",-1)
    fun reserveColor(value:String,packet:JSONObject)=
        if(reserveSocAdjusted(value,reserveStock,packet.optJSONObject("reserveSoc")?.optBoolean("zeroVerified")==true))mint else ink
    fun reserveText(packet:JSONObject)=packet.optJSONObject("reserveSoc")?.optString("display")?.takeIf{it.isNotBlank()}?:"—"
    fun regionText(packet:JSONObject)=if(packet.isNull("currentTempRegion"))"—" else packet.getString("currentTempRegion")
    val profile=mapOf("预留电量" to reserveText(data),"欠压电压" to (fastDropMv?.let{"$it mV"}?:"—"),
        "当前温区" to regionText(data),"电池类型" to data.str("batteryType"))
    val profileViews=mutableMapOf<String,ReadingCell>()
    val voltageKeys=listOf("GAUGE_TERM_VOLTAGE","TARGET_TERM_VOLTAGE","GAUGE_SHUTDOWN_VOLTAGE","TARGET_SHUTDOWN_VOLTAGE",
        "DEC_DELTA","FV_DEC","FV_MAX","FV_MIN","预留电量","欠压电压")
    val otherKeys=listOf("WIRED_FCC","WIRED_ICL","PPS_CURR","UFCS_CURR","VOOC_CURR","COOL_DOWN","mode","GAUGE_UPDATE","当前温区","电池类型")
    body.card(12){
        setPadding(dp(12),dp(9),dp(12),dp(12))
        row{
            put(text("当前生效值",15,mint,true),-2,0,1f)
            put(action("参数说明",size=12){open(Page.HELP)}.apply{setPadding(0,0,0,0)},24,70)
        }
        space(3)
        fun LinearLayout.grid(group:List<String>,capacity:Boolean){
            group.chunked(2).forEachIndexed{i,pair->
                if(i>0)space(2)
                row{
                    pair.forEachIndexed{j,key->
                        if(j==1)put(Space(app),1,10)
                        val name=accents[key]?:fields[key]?.takeIf{key.startsWith("TARGET")}?.name?:key
                        val fixed=profile[key]
                        val cell=put(ReadingCell(this@advanced,name,fixed!=null,!capacity||i*2+2<group.size),24,0,1f)
                        if(key in currentNames)bindCurrentLimits(cell,key)
                        if(fixed==null)effective[key]=cell else{
                            profileViews[key]=cell
                            cell.bind(fixed,if(key=="预留电量")reserveColor(fixed,data) else ink)
                        }
                    }
                }
            }
        }
        val capacity=put(FrameLayout(app))
        capacity.addView(box().apply{grid(voltageKeys,true);space(4)},-1,-2)
        capacity.addView(android.view.View(app).apply{setBackgroundColor(mint)},
            FrameLayout.LayoutParams(dp(2),-1,Gravity.CENTER_HORIZONTAL))
        put(android.view.View(app).apply{setBackgroundColor(mint)},2)
        space(4)
        grid(otherKeys,false)
    }
    paintReadings(nodes)
    fun pdState(packet:JSONObject):Pair<Boolean,Boolean>{
        val pd=packet.optJSONObject("pd20w")
        val active=pd?.optBoolean("enabled")==true
        return active to (active||pd?.optBoolean("available")==true)
    }
    val pd=pdState(data)
    fun ufcsDisabled(n:JSONObject):Boolean?{
        val node=n.optJSONObject("UFCS_DISABLE")?:return null
        if(node.optBoolean("missing")||node.optBoolean("controlMissing")||node.opt("forced") !is Boolean)return null
        return node.optBoolean("forced")&&node.optLong("forceValue",-1)>0
    }
    val ufcs=ufcsDisabled(nodes)
    val enabled=thermal.optBoolean("enabled")
    val temperatureControl=thermal.optBoolean("temperatureControl",true)
    val stableMode=thermal.optBoolean("stableMode")
    val managesCoolDown=thermal.optBoolean("managesCoolDown",enabled)
    val available=thermal.optBoolean("available")
    val startIssue=thermal.optString("startIssue")
    val fieldPainters=mutableListOf<(JSONObject)->Unit>()
    fun LinearLayout.field(key:String){
        val field=overrides.getValue(key)
        val interval=key=="GAUGE_UPDATE"
        val managed=key=="COOL_DOWN"&&managesCoolDown||key=="FV_MAX"&&thermal.optBoolean("floatVoltageOwned")
        fun state(n:JSONObject)=ParameterFieldState(n.optJSONObject(key),field.limit,interval,managed)
        var latest=state(nodes)
        row{
            minimumHeight=dp(if(key=="COOL_DOWN")40 else 46)
            val name=put(box(),-2,0,1f)
            name.label(field.name,14,ink,true);name.label(key,10,muted)
            val v=put(buttonText("",14,ink).apply{gravity=Gravity.CENTER;background=outline(surface,10,hair)},34,108)
            fun paint(n:JSONObject){
                val s=state(n)
                latest=s
                v.update(when{
                    s.missing->"接口缺失"
                    s.forced&&s.raw!=null->(show(key,s.raw)+" "+field.unit).trim()
                    else->"厂商策略"
                })
                v.setTextColor(if(s.forced||s.canEdit)mint else muted)
                v.alpha=if(s.managed).4f else 1f
                v.isClickable=s.canEdit
                v.isFocusable=s.canEdit
            }
            fieldPainters+=::paint
            v.press{
                val s=latest
                if(!s.canEdit)return@press
                val (min,limit,raw)=Triple(s.min,s.limit,s.raw)
                val range=if(limit>0)show(key,min)+"–"+show(key,limit)+" "+field.unit else ""
                input(field.name,if(raw!=null)show(key,raw) else "",{
                    val restore={write("set_oplus_vote $key stock")}
                    if(field.dischargeVoltage)confirm("恢复默认？",field.name,restore) else restore()
                },field.unit,range,if(interval)1 else 0,key=="DEC_DELTA"){s->
                    val value=if(interval)s.toBigDecimal().movePointRight(3).intValueExact() else s.toInt()
                    require(limit>0&&value in min..limit&&(!interval||value%100==0))
                    write("set_oplus_vote $key $value")
                }
            }
            paint(nodes)
        }
    }
    lateinit var reserveButton:TextView
    lateinit var paintPreset:(JSONObject)->Unit
    var reserveDisplay=reserveText(data)
    section{
        label("常规解容",16,mint,true)
        row{
            val summary=put(text("",12,muted),30,0,1f)
            val slot=put(FrameLayout(app),30,108)
            lateinit var applyButton:TextView
            applyButton=action("一键应用",size=11){
                applyCapacityPreset()
                if(applyingPreset)applyButton.apply{isEnabled=false;alpha=.45f}
            }.apply{
                minHeight=0;setPadding(0,0,0,0)
            }
            slot.addView(applyButton,FrameLayout.LayoutParams(dp(68),dp(26),Gravity.CENTER))
            paintPreset={packet->
                val preset=CapacityPreset(packet,android.os.Build.MODEL,data)
                summary.update("推荐  "+preset.summary)
                applyButton.isEnabled=!applyingPreset&&preset.pending.isNotEmpty()
                applyButton.alpha=if(applyButton.isEnabled)1f else .45f
            }
            paintPreset(data)
        }
        field("GAUGE_TERM_VOLTAGE");field("GAUGE_SHUTDOWN_VOLTAGE")
        val cutoffMv=if(data.optBoolean("highDesignCapacity"))2500 else 2700
        val note="进入超级省电取决于电量计截止电压\n截止电压可继续下调，可能直接关机，推荐${cutoffMv}mV"
        label(note,11,muted,gap=3).setLineSpacing(0f,1.35f)
        space(6);line();field("DEC_DELTA");line();field("FV_MAX")
        data.optJSONObject("fullChargeThreshold")?.let{threshold->
            val normal=threshold.getInt("normalMv")
            val boundary=(threshold.getInt("boundaryDeciC")/10.0).f(1).removeSuffix(".0")
            val drop=threshold.getInt("dropMv")
            label("常规温区下的电压判满阈值:"+normal+"mV，"+boundary+"℃以上会低"+drop+"mV",11,muted,gap=3)
            space(6)
        }
        line()
        row{
            minimumHeight=dp(46)
            put(text("预留电量",14,ink,true),-2,0,1f)
            val editable=reserve?.optBoolean("editable")==true
            reserveButton=put(buttonText(reserveDisplay,14,if(editable)mint else muted).apply{
                gravity=Gravity.CENTER;background=outline(surface,10,hair)
            },34,108)
            if(editable)reserveButton.press{
                input("预留电量",reserveDisplay,reset={write("set_reserve_soc stock")},range="0–5",digits=0){s->
                    require(s.length==1&&s[0] in '0'..'5')
                    write("set_reserve_soc $s")
                }
            }
        }
    }
    val status=text("",11,mint)
    val values=mutableListOf<TextView>()
    val voltageTitle=buttonText("最高电芯电压",10,muted)
    var lastReadingAt=-1L
    fun readings(t:JSONObject){
        val at=t.optLong("readingAt")
        if(at<lastReadingAt)return
        lastReadingAt=at
        status.update("●  "+when{
            t.optBoolean("recovering")->t.optString("status")
            !t.optBoolean("available",available)->t.optString("unavailableReason",thermal.optString("unavailableReason"))
            !t.optBoolean("enabled",enabled)&&t.optString("startIssue").isNotEmpty()->t.optString("startIssue")
            else->t.optString("status")
        })
        if(values.isEmpty())return
        fun v(key:String,scale:Int,digits:Int,unit:String)=if(t.isNull(key))"—" else (t.optDouble(key)/scale).f(digits)+" "+unit
        values[0].update(v("batteryTemperature",10,1,"℃")+" / "+v("shellTemperature",10,1,"℃"))
        val target=t.optInt("targetCellMv")>0
        voltageTitle.update(if(target)"最高电芯电压/目标电压" else "最高电芯电压")
        val measured=v("highestCellMv",1000,3,"V")
        values[1].update(if(target)measured+" / "+v("targetCellMv",1000,3,"V") else measured)
        values[2].update(v("batteryCurrent",1000,2,"A")+" / "+v("setCurrent",1000,2,"A"))
        values[3].update(v("batteryPower",1,2,"W"))
    }
    var warmLabel:TextView?=null
    var ppsCharging=thermal.optBoolean("ppsCharging")
    fun LinearLayout.chargeControls(){
        val showTarget=available&&temperatureControl&&!thermal.isNull("target")
        fun warmNote(){
            if(!thermal.has("temperatureControl"))return
            val note=protocolWarmNote(data,ppsCharging)?:return
            warmLabel=label(note,11,muted)
        }
        if(enabled&&thermal.has("temperatureControl")){
            toggle("额外温度控制",temperatureControl){write("set_charge_thermal temperature "+it.bit)}
            if(!showTarget)warmNote()
        }
        if(enabled&&available){
            val params=listOf("target","originalMaxCurrent","thirdPartyMaxCurrent","originalVoltage","thirdPartyVoltage")
            val titles=listOf("目标温度","原厂适配器最大电流","第三方适配器最大电流","原厂适配器电压","第三方适配器电压")
            fun voltageRange(key:String)=4400..thermal.getInt(key+"Max")
            val limits=listOf(400..470,3000..12000,3000..7000,voltageRange(params[3]),voltageRange(params[4]))
            fun applyValue(i:Int,v:Int){
                val step=when(i){0->10;1,2->100;else->1}
                val range=limits[i]
                require(v in range&&(range.last-v)%step==0)
                request("oplus_votes"){fresh->
                    val t=fresh.getJSONObject("chargeThermal")
                    check(t.optBoolean("enabled")==enabled&&t.optBoolean("available")&&(i<3||!t.optBoolean("voltageLocked")))
                    check(i!=0||!t.optBoolean("targetLocked")){"充电加速运行中，暂不能调整目标温度"}
                    val args=params.take(i+1).joinToString(" "){key->
                        when(key){
                            params[i]->v.toString()
                            "originalVoltage"->"keep"
                            else->t.getString(key)
                        }
                    }
                    write("set_charge_thermal "+enabled.bit+" "+args)
                }
            }
            for(i in params.indices){
                val key=params[i]
                if(i==0&&!temperatureControl||thermal.isNull(key))continue
                val raw=thermal.getInt(key)
                val u=if(i==0)"℃" else if(i<3)"A" else "mV"
                val digits=if(i in 1..2)1 else 0
                val value=when(i){0->(raw/10).toString();1,2->(raw/1000.0).f(digits);else->raw.toString()}
                row{
                    minimumHeight=dp(40);put(text(titles[i],14,ink,true),-2,0,1f)
                    if(i==0){
                        val stepper=put(box(true),34,108)
                        stepper.background=outline(surface,10,hair)
                        for(by in listOf(-10,0,10)){
                            val b=stepper.put(buttonText(when(by){0->"$value $u";10->"+";else->"−"},14,if(by==0)ink else mint,true).apply{gravity=Gravity.CENTER},32,if(by==0)48 else 30)
                            if(by!=0){
                                b.isEnabled=!thermal.optBoolean("targetLocked")&&raw+by in limits[0]
                                if(b.isEnabled)b.press{applyValue(0,raw+by)}else b.alpha=.4f
                            }
                        }
                    }else{
                        val control=put(action("$value $u"){
                            val range=limits[i]
                            val hint=if(i>=3)"${range.first}–${range.last} $u" else (range.first/1000.0).f(digits)+"–"+(range.last/1000.0).f(digits)+" $u"
                            input(titles[i],value,{write("set_charge_thermal reset $key")},u,hint,digits){s->
                                applyValue(i,if(i>=3)s.toInt() else s.toBigDecimal().movePointRight(3).intValueExact())
                            }
                        }.apply{background=outline(surface,10,hair)},34,108)
                        if(i>=3&&thermal.optBoolean("voltageLocked")){control.isEnabled=false;control.alpha=.5f}
                    }
                }
                if(i==0){
                    label("最高温度可能会达到比目标高1-2℃",11,muted)
                    warmNote()
                }
            }
            if(!thermal.isNull("originalVoltage") || !thermal.isNull("thirdPartyVoltage")){
                label("设置过高时充电会中断",11,muted,gap=-7)
                if(thermal.has("stableMode")){
                    toggle("稳定模式",stableMode){write("set_charge_thermal stable "+it.bit)}
                    label("默认下出现问题可尝试开启",11,muted)
                }
            }
        }
        field("COOL_DOWN")
        if(enabled){
            line()
            toggle("普通充电加速",pd.first,enabled=pd.second){write("set_pd20w "+it.bit)}
            label("提高PD,QC等普通充电和浮充的速度",11,muted)
            val wiredIssue=data.optJSONObject("pd20w")?.optString("reason").orEmpty()
            if(wiredIssue.isNotBlank())label(wiredIssue,11,muted)
        }
        field("WIRED_FCC");field("WIRED_ICL")
    }
    val wirelessHost=box()
    section{
        row {
            val heading=put(box(),-2,0,1f)
            heading.label("充电加速",16,mint,true);heading.put(status,18)
            val toggle=put(switchView(enabled),24,42)
            if((enabled||available&&startIssue.isEmpty())&&thermal.has("target"))toggle.press{
                write("set_charge_thermal "+(!enabled).bit)
            }else toggle.alpha=.45f
        }
        if(enabled)for(pair in listOf("电池温度 / 壳温",null,"电池电流 / 设定电流","充电功率").chunked(2)){
            space(6)
            row{
                for(name in pair){
                    if(childCount>0)put(Space(app),1,6)
                    val cell=put(box(),47,0,1f)
                    if(values.size==2)bindCurrentLimits(cell)
                    cell.background=outline(paper,8,hair);cell.setPadding(dp(8),dp(6),dp(6),0)
                    cell.put(if(name==null)voltageTitle else buttonText(name,10,muted),14)
                    values+=cell.put(buttonText("",13,ink),18,gap=2)
                }
            }
        }
        readings(thermal)
        if(enabled&&available&&entering)sections.addFirst{chargeControls()} else chargeControls()
        body.put(wirelessHost)
        if(enabled){
            mode=7
            live={packet->packet.optJSONObject("chargeThermal")?.let(::readings)}
            startWatch()
        }
    }
    var wirelessState:String?=null
    fun paintWireless(packet:JSONObject){
        val wls=packet.optJSONObject("wireless")
        wirelessHelpAvailable=wls!=null&&wls.length()>0
        val state=wls?.toString()
        if(state==wirelessState)return
        wirelessState=state
        wirelessHost.removeAllViews()
        if(!wirelessHelpAvailable||wls==null)return
        wirelessHost.card(13){
            label("无线充电",16,mint,true)
            fun current(key:String,title:String){
                val node=wls.optJSONObject(key)?:return
                val limit=CurrentLimit(key,node)
                row{
                    bindCurrentLimits(this,key)
                    minimumHeight=dp(46)
                    val name=put(box(),-2,0,1f)
                    name.label(title,14,ink,true)
                    val source=if(limit.disabled)"" else node.optString("source")
                    name.label(key+if(source.isBlank())"" else " · $source",10,muted)
                    put(text(limit.value,14,ink,true).apply{gravity=Gravity.CENTER},34,108)
                }
            }
            current("WLS_NOR_ICL","普通无线输入电流")
            current("WLS_NOR_FCC","普通无线电池电流")
            current("WLS_FCC","无线快充目标电流")
            fun reason(key:String,title:String){
                val sources=wls.optString(key)
                if(sources.isBlank())return
                val causes=sources.split(", ").mapNotNull{source->
                    when(source){
                        "CHG_FULL_VOTER"->"已充满"
                        "CHG_LIMIT_CHG_VOTER"->"充电限制"
                        "COOL_DOWN_VOTER"->"温控限流"
                        "SKIN_VOTER"->"壳温"
                        "CEP_VOTER","STARTUP_CEP_VOTER"->"功率反馈"
                        "BATT_VOL_VOTER"->"电池电压"
                        "BATT_CURR_VOTER"->"电池电流"
                        "QUIET_VOTER"->"静音模式"
                        "HW_ERR_VOTER"->"硬件异常"
                        else->null
                    }
                }.distinct().joinToString("、")
                label(if(causes.isEmpty())title else "$title · $causes",14,ink,true,gap=5)
                label(sources,11,muted,gap=2)
            }
            reason("fastReason","无线快充受限")
            reason("rxReason","无线接收已禁用")
            fun control(key:String,title:String){
                val checked=wls.opt(key) as? Boolean?:return
                toggle(title,checked){write("set_wireless $key "+it.bit)}
            }
            control("rx","允许无线接收")
            control("quiet","无线静音模式")
        }
    }
    if(wirelessHelpAvailable)sections.addLast{paintWireless(data)}
    lateinit var paintMode:(JSONObject)->Unit
    var pollId=0
    fun poll(){
        val check=++pollId
        request("oplus_votes"){fresh->
            if(check!=pollId||applyingPreset)return@request
            if(busy){
                later(2000){if(check==pollId)poll()}
                return@request
            }
            val t=fresh.getJSONObject("chargeThermal")
            val voltageChanged=listOf("originalVoltage","thirdPartyVoltage","originalVoltageMax","thirdPartyVoltageMax",
                "originalVoltageDefault","thirdPartyVoltageDefault")
                .any{t.optInt(it)!=thermal.optInt(it)}
            val updatedNodes=fresh.getJSONObject("nodes")
            val floatChanged=t.optBoolean("floatVoltageOwned")!=thermal.optBoolean("floatVoltageOwned")||
                updatedNodes.optJSONObject("FV_MAX")?.optInt("forceValue")!=nodes.optJSONObject("FV_MAX")?.optInt("forceValue")
            val reserveEditable=fresh.optJSONObject("reserveSoc")?.optBoolean("editable")==true
            val initialReserveEditable=reserve?.optBoolean("editable")==true
            if(fresh.optBoolean("advancedAutoRestore")!=data.optBoolean("advancedAutoRestore")||
                reserveEditable!=initialReserveEditable||t.optBoolean("managesCoolDown",t.optBoolean("enabled"))!=managesCoolDown||
                t.optString("startIssue")!=startIssue||fresh.str("batteryType")!=data.str("batteryType")||floatChanged||voltageChanged||pdState(fresh)!=pd||ufcsDisabled(updatedNodes)!=ufcs||
                t.optBoolean("stableMode")!=stableMode||t.optBoolean("temperatureControl",true)!=temperatureControl||t.optBoolean("enabled")!=enabled||t.optBoolean("targetLocked")!=thermal.optBoolean("targetLocked")||t.optBoolean("voltageLocked")!=thermal.optBoolean("voltageLocked")||t.optBoolean("available")!=available)reload()
            else {
                reserveDisplay=reserveText(fresh)
                reserveButton.update(reserveDisplay)
                profileViews["预留电量"]?.bind(reserveDisplay,reserveColor(reserveDisplay,fresh))
                profileViews["当前温区"]?.bind(regionText(fresh),ink)
                paintPreset(fresh)
                paintMode(updatedNodes)
                paintWireless(fresh)
                if(ppsCharging!=t.optBoolean("ppsCharging")){
                    ppsCharging=t.optBoolean("ppsCharging")
                    warmLabel?.update(protocolWarmNote(data,ppsCharging).orEmpty())
                }
                paintReadings(updatedNodes)
                fieldPainters.forEach{it(updatedNodes)}
                readings(t)
                later(2000){if(check==pollId)poll()}
            }
        }
    }
    section{
        label("其他",16,mint,true)
        space(10)
        val modeHost=put(box())
        var previous:List<Boolean?>?=null
        paintMode={current->
            val flags=modes.map{current.optJSONObject(it)?.opt("forced") as? Boolean}
            if(flags!=previous){
                previous=flags
                modeHost.removeAllViews()
                val selected=modeIndex(current)
                if(flags.all{it==null})modeHost.item("限制充电","接口缺失")
                else options(modeHost,"限制充电",selected,true,modeNames,allowReselect=selected==0){n->
                    if(n==0||flags[n]!=null)write("set_charging_mode $n")
                    else message("接口缺失")
                }
            }
        }
        paintMode(nodes)
        label("均依然会显示为充电状态",11,muted,gap=5)
        space(7);line();field("GAUGE_UPDATE");line();space(4)
        toggle("自动恢复参数",data.optBoolean("advancedAutoRestore")){write("set_advanced_auto_restore "+it.bit)}
        label("开启后会自动检查参数是否失效并恢复",11,muted)
        space(7);line()
        if(ufcs!=null){
            row{
                minimumHeight=dp(46)
                val label=put(box(),-2,0,1f)
                label.label("禁用 UFCS",14,ink,true);label.label("UFCS_DISABLE",10,muted)
                put(switchView(ufcs),24,42)
                press{write("set_oplus_vote UFCS_DISABLE "+if(ufcs)"stock" else "1")}
            }
        }else item("禁用 UFCS","接口缺失")
    }
    section{
        fun warning(s:String){
            val split=s.indexOf('，').coerceAtLeast(0)
            val value=android.text.SpannableString(s)
            value.setSpan(android.text.style.ForegroundColorSpan(danger),0,split,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            label("",11,muted).text=value
        }
        field("PPS_CURR");field("UFCS_CURR")
        warning("不建议直接修改，会因触发电压或温度保护而中断充电")
        space(7);line()
        field("FV_MIN");warning("不建议强行设定，可能导致无法充满")
    }

    // Only stage a fresh push. Reloads and back navigation restore the complete
    // layout in one pass so that scrolling and hit targets stay aligned.
    fun attachNext(){
        do{
            sections.removeFirst().invoke()
        }while(!entering&&sections.isNotEmpty())
        if(sections.isNotEmpty()){
            afterPageFrame(::attachNext)
            return
        }
        // All field painters and buttons referenced by poll() are now bound.
        later(2000){if(pollId==0)poll()}
        refresh=::poll
        if(!entering)contentReady()
    }
    if(entering){
        contentReady()
        afterPageFrame(::attachNext)
    }else attachNext()
}
internal fun Front.resetVotes(){
        confirm("恢复默认？","参数设置"){write("reset_oplus_votes"){reply->
            val errors=reply.optString("failed")
            if(errors.isNotBlank())message("未能恢复默认：$errors")
            reload()
        }}
}

