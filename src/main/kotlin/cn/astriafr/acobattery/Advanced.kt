package cn.astriafr.acobattery

import org.json.JSONObject
import android.view.Gravity
import android.widget.*

private data class Field(val name:String,val unit:String="mV",val limit:Int=0,val dischargeVoltage:Boolean=false)
private val overrides=linkedMapOf(
    "GAUGE_TERM_VOLTAGE" to Field("电量计截止电压",dischargeVoltage=true),
    "GAUGE_SHUTDOWN_VOLTAGE" to Field("软件关机电压",dischargeVoltage=true),
    "DEC_DELTA" to Field("浮充降压修正"),"FV_MAX" to Field("浮充电压上限"),"FV_MIN" to Field("浮充电压设定"),
    "GAUGE_UPDATE" to Field("电流计采样间隔","s",20000),"COOL_DOWN" to Field("温控限流档位",""),
    "WIRED_FCC" to Field("普通有线电池电流","mA",6000),"WIRED_ICL" to Field("普通有线输入电流","mA",3000),
    "PPS_CURR" to Field("PPS 电流","mA",7000),"UFCS_CURR" to Field("UFCS 电流","mA",12000),
    "VOOC_CURR" to Field("VOOC 电流","mA",12000)
)
internal fun Front.advanced(data:JSONObject){
    val nodes=data.getJSONObject("nodes")
    val thermal=data.getJSONObject("chargeThermal")
    val fields=overrides+mapOf("TARGET_TERM_VOLTAGE" to Field("厂商截止"),"TARGET_SHUTDOWN_VOLTAGE" to Field("厂商关机"),"FV_DEC" to Field("FV_DEC"))
    val modes=listOf("","CHG_DISABLE","WIRED_CHARGE_SUSPEND","PLC")
    val modeNames=listOf("无","暂停","禁止","旁路")
    fun modeIndex(n:JSONObject)=modes.indexOfFirst{n.optJSONObject(it)?.optBoolean("forced")==true}.coerceAtLeast(0)
    val accents=mapOf("GAUGE_TERM_VOLTAGE" to "截止电压","GAUGE_SHUTDOWN_VOLTAGE" to "关机电压","GAUGE_UPDATE" to "电流采样间隔","mode" to "限制充电")
    val effective=mutableMapOf<String,TextView>()
    fun show(key:String,v:Int)=if(key=="GAUGE_UPDATE")(v/1000.0).f(1).removeSuffix(".0") else v.toString()
    fun paintReadings(n:JSONObject){
        for((key,value) in effective){
            val node=n.optJSONObject(key)
            val missing=node==null||node.optBoolean("missing")
            val highlight=if(key=="FV_DEC"){
                val mv=node?.optInt("effective",-1)?:-1
                val factory=node?.optInt("factoryMv",-1)?:-1
                !missing&&mv>=0&&factory>=0&&mv!=factory
            }else node?.optBoolean("forced")==true
            value.setTextColor(if(highlight)mint else ink)
            value.update(when{
                key=="mode"->if(modes.drop(1).none{n.has(it)})"接口缺失" else modeNames[modeIndex(n)]
                missing->"接口缺失"
                node.isNull("effective")->"—"
                else->(show(key,node.getInt("effective"))+" "+fields.getValue(key).unit).trim()
            })
        }
    }
    val fastDropMv=data.optInt("fastDropSocMv").takeIf{it>0}
    val profile=mapOf("归零电压" to (fastDropMv?.let{"$it mV"}?:"-"),"电池类型" to data.str("batteryType"))
    val voltageKeys=listOf("GAUGE_TERM_VOLTAGE","TARGET_TERM_VOLTAGE","GAUGE_SHUTDOWN_VOLTAGE","TARGET_SHUTDOWN_VOLTAGE")+
        profile.keys+listOf("DEC_DELTA","FV_DEC","FV_MAX","FV_MIN")
    val otherKeys=listOf("WIRED_FCC","WIRED_ICL","PPS_CURR","UFCS_CURR","VOOC_CURR","COOL_DOWN","mode","GAUGE_UPDATE")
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
                        val cell=put(box(),24,0,1f)
                        val values=cell.put(box(true),23)
                        val name=accents[key]?:fields[key]?.takeIf{key.startsWith("TARGET")}?.name?:key
                        val fixed=profile[key]
                        if(fixed==null){
                            values.put(text(name,11,muted).apply{setSingleLine()},-1,0,1f)
                            effective[key]=values.put(text("",12,ink,true).apply{setSingleLine()},-1,-2)
                        }else{
                            values.put(text(name,11,muted),-1,-2)
                            values.put(text(fixed,12,ink,true).apply{
                                gravity=Gravity.END or Gravity.CENTER_VERTICAL
                                setPadding(dp(4),0,0,0)
                                setSingleLine()
                                ellipsize=android.text.TextUtils.TruncateAt.MIDDLE
                                setAutoSizeTextTypeUniformWithConfiguration(dp(9),dp(12),1,android.util.TypedValue.COMPLEX_UNIT_PX)
                            },-1,0,1f)
                        }
                        if(!capacity||i*2+2<group.size)cell.line()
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
    val available=thermal.optBoolean("available")
    val startIssue=thermal.optString("startIssue")
    val lowProfile=data.optBoolean("highDesignCapacity")
    fun LinearLayout.field(key:String){
        val field=overrides.getValue(key)
        val node=nodes.optJSONObject(key)
        val interval=key=="GAUGE_UPDATE"
        val min=if(interval)500 else node?.optInt("min",0)?:0
        val limit=if(interval)20000 else node?.optInt("max",field.limit)?:field.limit
        val forced=node?.optBoolean("forced")==true
        val source=if(forced)"forceValue" else "effective"
        val raw=node?.takeUnless{it.isNull(source)}?.optInt(source)
        val missing=node==null||node.optBoolean("missing")||node.optBoolean("controlMissing")
        val managed=key=="COOL_DOWN"&&enabled&&temperatureControl||key=="FV_MAX"&&thermal.optBoolean("floatVoltageOwned")
        val canEdit=!missing&&!node.isNull("forced")&&(forced||limit>0)&&!managed
        row{
            minimumHeight=dp(if(key=="COOL_DOWN")40 else 46)
            val name=put(box(),-2,0,1f)
            name.label(field.name,14,ink,true);name.label(key,10,muted)
            val label=when{missing->"接口缺失";forced&&raw!=null->(show(key,raw)+" "+field.unit).trim();else->"厂商策略"}
            val v=put(buttonText(label,14,if(forced||canEdit)mint else muted).apply{gravity=Gravity.CENTER;background=outline(surface,10,hair)},34,108)
            if(managed)v.alpha=.4f
            if(canEdit)v.press{
                val range=if(limit>0)show(key,min)+"–"+show(key,limit)+" "+field.unit else ""
                input(field.name,if(raw!=null)show(key,raw) else "",{
                    val restore={write("set_oplus_vote $key stock")}
                    if(field.dischargeVoltage)confirm("恢复默认？",field.name,restore) else restore()
                },field.unit,range,if(interval)1 else 0,key=="DEC_DELTA"){s->
                    val value=if(interval)s.toBigDecimal().movePointRight(3).intValueExact() else s.toInt()
                    require(limit>0&&value in min..limit&&(!interval||value%100==0))
                    val submit={write("set_oplus_vote $key $value")}
                    if(field.dischargeVoltage&&value<2700&&!lowProfile){
                        confirm("低电压风险确认",field.name+"   $s "+field.unit+
                            "\n设置低于 2700 mV 的电压可能会对电池造成损伤。是否仍要应用？",submit)
                    }else submit()
                }
            }
        }
    }
    body.card(13){
        label("常规解容",16,mint,true)
        val preset=CapacityPreset(data)
        row{
            put(text("推荐  "+preset.summary,12,muted),30,0,1f)
            val slot=put(FrameLayout(app),30,108)
            slot.addView(action("一键应用",size=11){
                read({
                    for((key,value) in preset.pending){
                        if(key!="FV_MAX")api("set_oplus_vote $key $value")
                    }
                    // Check again in case charging acceleration took ownership before FV_MAX is written.
                    if(preset.hasFloatVoltage){
                        val fresh=CapacityPreset(api("oplus_votes 1"))
                        fresh.pending["FV_MAX"]?.let{api("set_oplus_vote FV_MAX $it")}
                    }
                }){reload()}
            }.apply{
                minHeight=0;setPadding(0,0,0,0)
                if(preset.pending.isEmpty()){isEnabled=false;alpha=.45f}
            },FrameLayout.LayoutParams(dp(68),dp(26),Gravity.CENTER))
        }
        field("GAUGE_TERM_VOLTAGE");field("GAUGE_SHUTDOWN_VOLTAGE")
        val note="进入超级省电取决于电量计截止电压"+(fastDropMv?.let{"\n关机实际还受到内核的快速归零电压限制：${it}mV"}?:"")
        label(note,11,muted,gap=3).setLineSpacing(0f,1.35f)
        space(6);line();field("DEC_DELTA");line();field("FV_MAX")
        data.optJSONObject("fullChargeThreshold")?.let{threshold->
            val normal=threshold.getInt("normalMv")
            val boundary=(threshold.getInt("boundaryDeciC")/10.0).f(1).removeSuffix(".0")
            val drop=threshold.getInt("dropMv")
            label("常规温区下的电压判满阈值:"+normal+"mV，"+boundary+"℃以上会低"+drop+"mV",11,muted,gap=3)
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
    body.card(13){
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
                    cell.background=outline(paper,8,hair);cell.setPadding(dp(8),dp(6),dp(6),0)
                    cell.put(if(name==null)voltageTitle else buttonText(name,10,muted),14)
                    values+=cell.put(buttonText("",13,ink),18,gap=2)
                }
            }
        }
        readings(thermal)
        val showTarget=available&&temperatureControl&&!thermal.isNull("target")
        fun warmNote(){
            if(thermal.has("temperatureControl")&&!data.isNull("warmBoundaryDeciC")){
                val warm=(data.getInt("warmBoundaryDeciC")/10.0).f(1).removeSuffix(".0")
                label("还可能受到系统温控限制而降流，暖区界限：${warm}℃。",11,muted)
            }
        }
        if(thermal.has("temperatureControl")){
            toggle("额外温度控制",temperatureControl){write("set_charge_thermal temperature "+it.bit)}
            if(!showTarget)warmNote()
        }
        if(available){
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
                            input(titles[i],value,null,u,hint,digits){s->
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
            }
        }
        field("COOL_DOWN")
        line()
        toggle("PD20W",pd.first,enabled=pd.second){write("set_pd20w "+it.bit)}
        label("启用临时9V2.2A快充，90%电量自动关闭",11,muted)
    }
    if(enabled){
        mode=7
        live={packet->packet.optJSONObject("chargeThermal")?.let(::readings)}
        startWatch()
    }
    var pollId=0
    fun poll(){
        val check=++pollId
        request("oplus_votes"){fresh->
            if(check!=pollId)return@request
            val t=fresh.getJSONObject("chargeThermal")
            val voltageChanged=listOf("originalVoltage","thirdPartyVoltage","originalVoltageMax","thirdPartyVoltageMax",
                "originalVoltageDefault","thirdPartyVoltageDefault")
                .any{t.optInt(it)!=thermal.optInt(it)}
            val updatedNodes=fresh.getJSONObject("nodes")
            val floatChanged=t.optBoolean("floatVoltageOwned")!=thermal.optBoolean("floatVoltageOwned")||
                updatedNodes.optJSONObject("FV_MAX")?.optInt("forceValue")!=nodes.optJSONObject("FV_MAX")?.optInt("forceValue")
            if(t.optString("startIssue")!=startIssue||fresh.str("batteryType")!=data.str("batteryType")||floatChanged||voltageChanged||pdState(fresh)!=pd||ufcsDisabled(updatedNodes)!=ufcs||
                t.optBoolean("temperatureControl",true)!=temperatureControl||t.optBoolean("enabled")!=enabled||t.optBoolean("targetLocked")!=thermal.optBoolean("targetLocked")||t.optBoolean("voltageLocked")!=thermal.optBoolean("voltageLocked")||t.optBoolean("available")!=available)reload()
            else {paintReadings(fresh.getJSONObject("nodes"));readings(t);later(2000){if(check==pollId)poll()}}
        }
    }
    later(2000){if(pollId==0)poll()};refresh=::poll
    body.card(13){
        label("其他",16,mint,true)
        space(10)
        if(modes.drop(1).any{nodes.optJSONObject(it)?.has("forced")==true}){
            val selected=modeIndex(nodes)
            // Selecting “无” also clears a saved mode after the driver has already released it.
            options(this,"限制充电",selected,true,modeNames,allowReselect=selected==0){n->
                if(n==0||nodes.optJSONObject(modes[n])?.opt("forced") is Boolean)
                    write("set_charging_mode $n")
                else message("接口缺失")
            }
        }else item("限制充电","接口缺失")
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
    body.card(13){
        fun warning(s:String){
            val split=s.indexOf('，').coerceAtLeast(0)
            val value=android.text.SpannableString(s)
            value.setSpan(android.text.style.ForegroundColorSpan(danger),0,split,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            label("",11,muted).text=value
        }
        field("WIRED_FCC");field("WIRED_ICL")
        line()
        field("PPS_CURR");field("UFCS_CURR");field("VOOC_CURR")
        warning("不建议直接修改，会因触发电压或温度保护而中断充电")
        space(7);line()
        field("FV_MIN");warning("不建议强行设定，可能导致无法充满")
    }
}
internal fun Front.resetVotes(){
        confirm("恢复默认？","参数设置"){write("reset_oplus_votes"){reply->
            val errors=reply.optString("failed")
            if(errors.isNotBlank())message("未能恢复默认：$errors")
            reload()
        }}
}

