package cn.astriafr.acobattery

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.Gravity
import android.view.View
import android.widget.*
import java.util.Locale
import kotlin.math.*
import org.json.JSONObject

private fun Double.display(unit:String="",digits:Int=0):String {
    if(!isFinite())return "—"
    val s=String.format(Locale.US,"%,."+digits+"f",this)
    return (if(digits>0)s.trimEnd('0').trimEnd('.') else s)+if(unit.isBlank())"" else " $unit"
}
private fun Double.capacity(design:Double)=display("mAh")+if(isFinite()&&this>=0&&design>0)" ("+(this*100/design).f(1)+"%)" else ""
private fun Double.current()=if(abs(this)>=1000)(this/1000).f(2)+" A" else display("mA")
private fun Double.withLimit(limit:Double,setCurrent:Double=Double.NaN)=buildString{
    append(this@withLimit.current())
    if(limit.isFinite())append(" / ").append(limit.current().replace(" ",""))
    if(setCurrent.isFinite())append(" / ").append(setCurrent.current().replace(" ",""))
}
private fun Double.volts()=if(isFinite())(this/1000).f(3)+" V" else "—"
internal fun JSONObject.coefficients()=optJSONArray("coefficients")?.objects().orEmpty().filter{
    it.optDouble("cutoffMv").isFinite()&&it.optDouble("fccOffset").isFinite()&&it.optDouble("sohOffset").isFinite()
}.sortedBy{it.optInt("cutoffMv")}

private fun Front.batteryDashboard():(JSONObject)->Unit {
    scroll.isFillViewport=true
    val mintBorder=color(if(dark)"2A6347" else "B8E4D3")
    val warnColor=color(if(dark)"F2B86B" else "B26A00")
    val values=mutableMapOf<String,TextView>()
    val labels=mutableMapOf<String,TextView>()
    val sources=mutableMapOf<String,TextView>()
    var last=JSONObject()

    // Decimal SOC requires a direct gauge FCC.
    class GaugeRingView:View(app){
        var ratio=0f
            set(v){field=v.coerceIn(0f,1f);invalidate()}
        var label="—"
            set(v){field=v;invalidate()}
        var sub="剩余电量"
            set(v){field=v;invalidate()}
        var ringColor=mint
            set(v){field=v;invalidate()}
        private val trackPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply{
            style=Paint.Style.STROKE;strokeCap=Paint.Cap.ROUND
            color=hair;strokeWidth=px(8f).toFloat()
        }
        private val arcPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply{
            style=Paint.Style.STROKE;strokeCap=Paint.Cap.ROUND
            strokeWidth=px(8f).toFloat()
        }
        private val bigPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply{
            textAlign=Paint.Align.CENTER;textSize=px(21f).toFloat();isFakeBoldText=true;color=ink
        }
        private val subPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply{
            textAlign=Paint.Align.CENTER;textSize=px(10.5f).toFloat();color=muted
        }
        private val rect=RectF()
        override fun onDraw(c:Canvas){
            val pad=px(6f).toFloat()
            val d=minOf(width,height).toFloat()-pad*2f
            if(d<=0f)return
            val l=(width-d)/2f
            val t=(height-d)/2f
            rect.set(l,t,l+d,t+d)
            c.drawArc(rect,135f,270f,false,trackPaint)
            if(ratio>0f){
                arcPaint.color=ringColor
                c.drawArc(rect,135f,270f*ratio,false,arcPaint)
            }
            val cx=width/2f
            val cy=height/2f
            val available=d-arcPaint.strokeWidth-px(6f)
            bigPaint.textSize=px(21f).toFloat()
            val measured=bigPaint.measureText(label)
            if(measured>available&&available>0f)bigPaint.textSize*=available/measured
            c.drawText(label,cx,cy+px(3f).toFloat(),bigPaint)
            c.drawText(sub,cx,cy+px(19f).toFloat(),subPaint)
        }
    }

    // Layered capacity bar comparing current RM and gauge FCC against design capacity.
    class CapacityBarView:View(app){
        var rmRatio=0f
            set(v){field=v.coerceIn(0f,1.2f);invalidate()}
        var fccRatio=0f
            set(v){field=v.coerceIn(0f,1.2f);invalidate()}
        private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect=RectF()
        override fun onDraw(c:Canvas){
            val w=width.toFloat();val h=height.toFloat()
            if(w<=0f||h<=0f)return
            val r=h/2f
            paint.color=hair
            rect.set(0f,0f,w,h);c.drawRoundRect(rect,r,r,paint)
            if(fccRatio>0f){
                paint.color=mintBorder
                rect.set(0f,0f,w*fccRatio.coerceAtMost(1f),h);c.drawRoundRect(rect,r,r,paint)
            }
            if(rmRatio>0f){
                paint.color=mint
                rect.set(0f,0f,w*rmRatio.coerceAtMost(1f),h);c.drawRoundRect(rect,r,r,paint)
            }
        }
    }

    fun dot(c:Int,size:Int=6)=View(app).apply{background=round(c,size)}
    fun TextView.fitLine(min:Float,max:Float){
        maxLines=1
        setHorizontallyScrolling(false)
        setAutoSizeTextTypeUniformWithConfiguration(px(min),px(max),1,android.util.TypedValue.COMPLEX_UNIT_PX)
    }
    // The scroll viewport supplies the extra height. A hidden row takes neither space nor a divider.
    fun LinearLayout.band(min:Int,share:Float=1f,build:LinearLayout.()->Unit)=
        put(box(true).apply{
            minimumHeight=dp(min)
            isBaselineAligned=false
            build()
        },weight=share)
    fun LinearLayout.specRow(key:String,title:String,src:String="")=band(26){
        put(box(),-2,-2).apply{
            labels[key]=put(text(title,12,ink).apply{cssSize(12.5f);isSingleLine=true},-2,-2)
            sources[key]=put(text(src,10,muted).apply{
                cssSize(9.5f);isSingleLine=true
                visibility=if(src.isBlank())View.GONE else View.VISIBLE
            },-2,-2)
        }
        put(Space(app),1,6)
        values[key]=put(text("—",13,ink,true).apply{
            gravity=Gravity.END or Gravity.CENTER_VERTICAL
            fitLine(10.5f,13f)
        },22,0,1f)
    }
    fun setSource(key:String,s:String){
        sources[key]?.apply{
            update(s)
            visibility=if(s.isBlank())View.GONE else View.VISIBLE
        }
    }
    fun LinearLayout.tempChip(label:String):Pair<View,TextView>{
        val wrap=put(box(true),24).apply{
            background=round(paper,8)
            setPadding(dp(9),0,dp(9),0)
        }
        val d=dot(mint,6)
        wrap.addView(d,LinearLayout.LayoutParams(dp(6),dp(6)).apply{marginEnd=dp(6);gravity=Gravity.CENTER_VERTICAL})
        wrap.put(text(label,11,muted).apply{cssSize(11f);isSingleLine=true},-2,-2)
        wrap.put(Space(app),1,8)
        val v=wrap.put(text("—",12,ink,true).apply{cssSize(12f);isSingleLine=true},-2,-2)
        return d to v
    }

    lateinit var ring:GaugeRingView
    lateinit var capBar:CapacityBarView
    lateinit var cyclePill:TextView
    lateinit var batTempDot:View
    lateinit var batTempText:TextView
    lateinit var shellTempDot:View
    lateinit var shellTempText:TextView
    lateinit var inputCurrentRow:LinearLayout
    lateinit var inputPowerRow:LinearLayout
    lateinit var targetInputRow:LinearLayout
    lateinit var reverseRow:LinearLayout
    body.put(box(),weight=1f,gap=4).apply{
        background=outline(surface,15,hair)
        setPadding(dp(13),dp(5),dp(13),dp(4))
        dividerDrawable=android.graphics.drawable.GradientDrawable().apply{
            setColor(hair);setSize(1,px(.65f).coerceAtLeast(1))
        }
        showDividers=LinearLayout.SHOW_DIVIDER_MIDDLE
        band(100,1.4f){
            ring=put(GaugeRingView(),96,96)
            put(Space(app),1,9)
            put(box(),-2,0,1f).apply{
                row{
                    put(text("当前剩余电量",12,muted),-2,0,1f)
                    cyclePill=put(text("循环计数：— 次",11,mint,true).apply{
                        cssSize(10.5f);gravity=Gravity.CENTER;isSingleLine=true
                        setPadding(dp(7),0,dp(7),0)
                        background=outline(tint,9,mintBorder)
                    },19,-2)
                }
                values["rm"]=put(text("—",18,ink,true).apply{
                    fitLine(14f,18f)
                },24,gap=1)
                capBar=put(CapacityBarView(),8,gap=4)
                row{
                    for((name,shade) in listOf("剩余" to mint,"满充" to mintBorder,"设计" to hair)){
                        put(dot(shade,5),5,5)
                        put(Space(app),1,3)
                        put(text(name,10,muted).apply{cssSize(9.5f)},-2,-2)
                        put(Space(app),1,7)
                    }
                    sources["rm"]=put(text("",10,muted).apply{
                        fitLine(8.5f,9.5f);gravity=Gravity.END or Gravity.CENTER_VERTICAL;visibility=View.GONE
                    },14,0,1f)
                }.also{(it.layoutParams as LinearLayout.LayoutParams).topMargin=dp(4)}
            }
        }
        specRow("battFcc","电量计满充容量","batt_fcc")
        specRow("recordFcc","充电记录估算满充容量")
        specRow("qmax","电池最大化学容量","batt_qmax")
        specRow("designCapacity","电池设计容量")
        val cutoffRow=specRow("cutoffMv","电量计截止电压","GAUGE_TERM_VOLTAGE")
        cutoffRow.setOnLongClickListener{open(Page.BATTERY_MORE);true}
        specRow("floatVoltageMv","浮充电压","FV_MIN")
        band(60,1.3f){
            put(box(),-2,0,1f).apply{
                put(text("电池功率",12,muted).apply{cssSize(12f)},-2,-2)
                values["power"]=put(text("—",25,ink,true).apply{fitLine(19f,25f)},31,gap=1)
            }
            put(box(),-2,-2).apply{
                gravity=Gravity.END
                val (d1,t1)=tempChip("电池温度")
                batTempDot=d1;batTempText=t1
                space(3)
                val (d2,t2)=tempChip("机身温度")
                shellTempDot=d2;shellTempText=t2
            }
        }
        specRow("voltage","电池电压","bcc_parms")
        specRow("batteryCurrent","电池电流","bcc_parms")
        specRow("protocol","充电协议","charge_type")
        specRow("handshake","握手功率")
        specRow("usb","USB 输入电压","usb/voltage_now")
        inputCurrentRow=specRow("inputCurrent","USB 输入电流","usb/current_now").apply{visibility=View.GONE}
        inputPowerRow=specRow("inputPower","USB 输入功率").apply{visibility=View.GONE}
        targetInputRow=specRow("input","目标输入电流").apply{visibility=View.GONE}
        reverseRow=specRow("tx","无线反充").apply{visibility=View.GONE}
    }

    body.row{
        put(action("参数设置",size=13){open(Page.ADVANCED)}.apply{
            background=outline(tint,12,mintBorder)
        },40,0,1f)
        put(Space(app),1,8)
        put(action("更多信息",size=13){open(Page.BATTERY_MORE)}.apply{
            background=outline(surface,12,hair);setTextColor(ink)
        },40,0,1f)
        put(Space(app),1,8)
        put(action("常见问题",size=13){open(Page.QA)}.apply{
            background=outline(surface,12,hair);setTextColor(muted)
        },40,0,1f)
    }.also{(it.layoutParams as LinearLayout.LayoutParams).topMargin=dp(8)}

    fun update(key:String,s:String){values[key]?.update(s)}
    fun tempColor(v:Double)=when{
        !v.isFinite()->muted
        v>=45.0->danger
        v>=40.0->warnColor
        else->mint
    }
    fun info(i:JSONObject){
        last=i
        val v=BatteryValues(i)
        setSource("battFcc",if(v.direct!=null)"batt_fcc" else "计算值")
        update("battFcc",v.direct?.capacity(v.design)?:ReadingRules.estimatedFcc(v.full?:Double.NaN,v.design,v.error))
        update("recordFcc",v.record?.capacity(v.design)?:"-")
        val qmax=i.optDouble("qmax").takeIf{it>0}?:Double.NaN
        update("qmax",(if(v.design>0&&qmax>v.design*1.3)qmax/2 else qmax).capacity(v.design))
        update("designCapacity",v.design.display("mAh"))
        val cycles=i.optDouble("cycles")
        cyclePill.update("循环计数："+if(cycles.isFinite())cycles.display()+" 次" else "— 次")
        update("cutoffMv",v.cutoff.display("mV"))
        update("floatVoltageMv",v.floatVoltage.display("mV"))
        capBar.fccRatio=if(v.design>0&&v.full!=null)(v.full/v.design).toFloat() else 0f
    }

    return {packet->
        packet.optJSONObject("batteryInfo")?.let(::info)
        val r=packet.optJSONObject("status")?.optJSONObject("reading")?:JSONObject()
        val rm=r.optDouble("rm")
        val design=last.optDouble("designCapacity")
        setSource("rm",when(val s=r.optString("rmSource")){"android"->"CHARGE_COUNTER";"battery_rm","charge_now"->s;else->""})
        update("rm",rm.display("mAh"))
        val soc=ReadingRules.batterySoc(rm,last.optDouble("battFcc"),last.optInt("gaugeSoc",-1))
        val charging=r.optBoolean("charging")
        ring.ratio=((soc?.percent?:0.0)/100).toFloat()
        ring.label=soc?.label?:"—"
        ring.sub=if(charging)"充电中" else "剩余电量"
        ring.ringColor=if(!charging&&soc!=null&&soc.percent<=15)danger else mint
        capBar.rmRatio=if(design>0&&rm.isFinite()&&rm>=0)(rm/design).toFloat() else 0f
        val dual=r.optInt("cellCount")==2
        val a=r.optDouble("cell1");val b=r.optDouble("cell2");val mv=r.optDouble("voltage")
        setSource("voltage",if(r.optString("voltageSource")=="android")"系统电压" else "bcc_parms")
        update("voltage",if(dual&&a.isFinite()&&b.isFinite())(a/1000).f(3)+" / "+b.volts()+"  "+(a+b).volts() else mv.volts())
        val limit=r.optDouble("batteryCurrentLimit")
        val currentSource=when(r.optString("currentSource")){"android"->"CURRENT_NOW";"ibat_ma"->"ibat_ma";else->"bcc_parms"}
        val charge=LiveCharge(r)
        val limitSource=if(charge.receiver)"WLS_NOR_FCC" else "WIRED_FCC"
        val setCurrent=r.optDouble("accelerationSetCurrent")
        labels["batteryCurrent"]?.update(when{
            !setCurrent.isFinite()->"电池电流"
            limit.isFinite()->"电池电流 / 限流 / 加速设定"
            else->"电池电流 / 加速设定"
        })
        setSource("batteryCurrent",currentSource+if(limit.isFinite())" / $limitSource" else "")
        update("batteryCurrent",r.optDouble("displayCurrent",r.optDouble("current")).withLimit(limit,setCurrent))
        val watts=r.optDouble("power",mv*r.optDouble("current")*(if(dual)2 else 1)/1000000)
        values["power"]?.apply{
            update(if(watts.isFinite())watts.f(if(abs(watts)<10)2 else if(abs(watts)<100)1 else 0)+" W" else "—")
            setTextColor(if(charging&&watts.isFinite()&&watts>0)mint else ink)
        }
        setSource("protocol",if(charge.receiver||r.optBoolean("wirelessOverlap"))"" else "charge_type")
        update("protocol",charge.protocol.ifBlank{"—"})
        values["protocol"]?.setTextColor(if(charge.protocol.isNotBlank()&&charge.protocol!="—")mint else muted)
        val showMeas=charge.receiver||charge.showUsbMeasurements
        inputCurrentRow.visibility=if(showMeas)View.VISIBLE else View.GONE
        inputPowerRow.visibility=if(showMeas)View.VISIBLE else View.GONE
        targetInputRow.visibility=if(charge.showTargetInput)View.VISIBLE else View.GONE
        reverseRow.visibility=if(charge.reverse!=null)View.VISIBLE else View.GONE
        charge.reverse?.let{update("tx",it)}
        val targetMa=r.optDouble("targetInputCurrent")
        val targetSource=r.optString("targetInputCurrentSource","")
        if(charge.receiver){
            labels["handshake"]?.update("无线档位功率")
            setSource("handshake","adapter_power")
            labels["usb"]?.update("无线接收电压")
            setSource("usb","VOUT")
            update("usb",r.optDouble("wirelessMv").volts())
            labels["inputCurrent"]?.update("无线接收电流")
            setSource("inputCurrent","IOUT")
            labels["inputPower"]?.update("无线接收功率")
            setSource("inputPower","")
            update("inputCurrent",r.optDouble("wirelessMa").current())
            update("inputPower",r.optDouble("wirelessWatts").display("W",2))
        }else{
            val fromLog=r.optBoolean("usbInputFromLog")
            labels["handshake"]?.update("握手功率")
            setSource("handshake",charge.sourceLabel)
            labels["usb"]?.update("USB 输入电压")
            setSource("usb",if(fromLog)"wired_vbus_mv" else "usb/voltage_now")
            labels["inputCurrent"]?.update("USB 输入电流")
            val usbSrc=if(fromLog)"wired_ibus_ma" else "usb/current_now"
            setSource("inputCurrent",usbSrc+if(targetMa.isFinite()&&targetSource.isNotBlank())" / $targetSource" else "")
            labels["inputPower"]?.update("USB 输入功率")
            setSource("inputPower","")
            update("usb",r.optDouble("usbInputVoltage").volts())
            update("inputCurrent",r.optDouble("usbInputCurrent").withLimit(targetMa))
            update("inputPower",r.optDouble("usbInputWatts").display("W",2))
        }
        update("handshake",charge.fullPower.ifBlank{"—"})
        setSource("input",targetSource)
        update("input",targetMa.current())
        val tBat=r.optDouble("temp");val tShell=r.optDouble("shellTemp")
        batTempDot.background=round(tempColor(tBat),6)
        batTempText.update(r.num("temp",1," ℃"))
        shellTempDot.background=round(tempColor(tShell),6)
        shellTempText.update(r.num("shellTemp",1," ℃"))
    }
}

private fun Front.batteryMore():(JSONObject)->Unit {
    var last=JSONObject()
    val values=mutableMapOf<String,TextView>()
    val sources=mutableMapOf<String,TextView>()
    fun section(title:String,info:(()->Unit)?=null,build:LinearLayout.()->Unit)=body.card(13){
        setPadding(dp(13),dp(5),dp(13),dp(4))
        dividerDrawable=android.graphics.drawable.GradientDrawable().apply{
            setColor(hair);setSize(1,px(.65f).coerceAtLeast(1))
        }
        showDividers=LinearLayout.SHOW_DIVIDER_MIDDLE
        row{minimumHeight=dp(34);heading(title,section=true,info=info)}
        build()
    }.apply{(layoutParams as LinearLayout.LayoutParams).topMargin=dp(6)}
    fun LinearLayout.field(key:String,title:String,src:String?=null)=row{
        minimumHeight=dp(34)
        isBaselineAligned=false
        put(box(),-2,-2).apply{
            put(text(title,12,ink).apply{cssSize(12.5f)},-2,-2)
            if(src!=null)sources[key]=put(text(src,10,muted).apply{cssSize(9.5f)},-2,-2)
        }
        put(Space(app),1,6)
        values[key]=put(text("—",13,ink,true).apply{
            gravity=Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0,dp(3),0,dp(3))
        },-2,0,1f)
    }
    val details=mutableListOf<LinearLayout>()
    val chargerCard=section("充电器与阻抗"){
        ChargerValues.rows(JSONObject()).forEachIndexed{index,entry->
            details+=field("charger$index",entry.title,entry.source)
        }
    }.apply{visibility=View.GONE}
    section("旧版容量与健康度对照",{batteryExplanation(last)}){
        field("fcc","满充容量","battery_fcc")
        field("rawFcc","原始满充容量（计算值）")
        field("soh","电池健康","battery_soh")
        field("rawSoh","原始电池健康（计算值）")
    }
    section("电池信息标识"){
        field("serial","电池序列号","battery_sn")
        field("manufactureDate","电池生产日期","battery_manu_date")
        field("batteryType","电池类型","battery_type")
    }
    return {packet->
        packet.optJSONObject("batteryInfo")?.let{i->
            last=i
            explanationChanged?.invoke(i)
            val legacy=i.optJSONObject("legacyCapacity")?:JSONObject()
            val design=i.optDouble("designCapacity")
            val plain=i.optBoolean("noCompensation")
            val reference=if(plain)"fcc" else "rawFcc"
            val known=i.optDouble("cutoffMv")>0
            val above=legacy.optDouble(reference+"Above")
            for(key in listOf("fcc","rawFcc")){
                val value=if(key=="fcc")i.optDouble(key) else legacy.optDouble(key)
                val highlight=known&&key==reference&&(above>0||value>0)
                values[key]?.apply{
                    update(when{
                        plain&&key=="rawFcc"->"——"
                        highlight&&above>0->"＞"+above.display("mAh")
                        highlight->value.capacity(design)
                        else->value.display("mAh")
                    })
                    setTextColor(if(highlight)mint else ink)
                }
            }
            values["soh"]?.update(i.optDouble("soh").display("%"))
            values["rawSoh"]?.update(if(plain)"——" else legacy.optDouble("rawSoh").display("%",2))
            for(key in listOf("serial","manufactureDate","batteryType"))values[key]?.update(i.str(key))
            val rows=ChargerValues.rows(i.optJSONObject("chargerDetails")?:JSONObject())
            details.forEachIndexed{index,row->
                val entry=rows[index]
                row.visibility=if(entry.value.isEmpty())View.GONE else View.VISIBLE
                sources["charger$index"]?.update(entry.source)
                values["charger$index"]?.update(entry.value)
            }
            chargerCard.visibility=if(rows.any{it.value.isNotEmpty()})View.VISIBLE else View.GONE
        }
    }
}

private fun Front.batteryQa(){
    fun question(title:String,vararg paragraphs:String){
        body.card(14){
            label(title,15,mint,true).apply{setLineHeight(dp(22))}
            paragraphs.forEachIndexed{index,paragraph->
                label(paragraph,13,ink,gap=if(index==0)8 else 10).apply{
                    text=android.text.SpannableString(paragraph).apply{
                        setSpan(android.text.style.LeadingMarginSpan.Standard((textSize*2).roundToInt(),0),0,length,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    setLineHeight(dp(21))
                    breakStrategy=android.text.Layout.BREAK_STRATEGY_SIMPLE
                    includeFontPadding=true
                }
            }
        }
    }
    question("这些数据一定准吗？",
        "电量计满充容量(fcc)和电池最大化学容量(qmax)很可能不准。fcc是电量计按经验学习到的满充容量，不是准确测量值，解容后可用区间变多，经验规律无法覆盖，所以很可能会偏低一些。qmax是电量计在合适条件下学习到的电池最大容量，可以一定程度上反映未锁容时的可用容量，但条件较苛刻，解容后可能不再满足，可能很久都不更新，比实际偏高。",
        "充电记录估算满充容量在尾充完成后计算，会根据浮充电流积分补偿fcc，更为准确些，但也会受到fcc波动影响，可供参考。也可以通过息屏时进行1%-尾充的完整充电，来查看充电记录的电流积分来获取更准确的数据。")
    question("解容的原理是什么？",
        "假如原来的电池的可用电压区间是3.2V-4.44V，解容通过下调截止电压，上调浮充电压，让可用区间达到2.8V-4.48V，可用的容量自然变多。但无法超过电池实际剩余化学容量(出厂容量×健康度)。")
    question("如何判断解容是否生效？",
        "一般来说，只要解容参数设置成功了(通过校验)，就已经成功解容了。不需要通过fcc来判断，可以观察2%到1%进入超级省电的瞬间电压是否为截止电压，和电池完全充满(电流归零)后未拔电时的稳定电压是否比原来变高(略低于FV_MAX)。")
    question("解容在什么时候生效？",
        "仅在开机时生效，关机后无效，无电关机后可能需要充一会电才能开机。重启后，如果没有关闭自动恢复参数，参数将在一小段时间后自动恢复。")
    question("该如何合理设置解容参数？",
        "实际最低关机电压不同的根本原因是电芯的材料不同(如硅含量)，直接原因是电源管理芯片和保护板的强制断电电压不同。有2.75V和2.5V两种，实际保护电压会更低些，较新手机基本是2.5V。软件会根据每个手机的欠压电压给出稳妥值，一般能正常超级省电，可以继续下调截止电压，超级省电会更短或消失。",
        "向上增加浮充时，浮充降压修正可以抵消系统的老化降压，一般设置40mV就行，即使暂时还没有降压也没事。FV_MAX存在不同，软件通过识别判满值来设置(可以比判满值略高10mV)，会略微提高充满电压。温度不同判满值不同，设置过高可能会影响判满导致没有充满，开启充电加速时会自动下修。")
    contentReady()
}

/** One view per history entry keeps scrolling cheap even on long histories. */
private class HistoryCard(private val ui:Design,private val data:HistoryCardData):View(ui.app){
    private val date=data.wall.stamp("yyyy/MM/dd")
    private val time=data.wall.stamp("HH:mm")
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val tones=intArrayOf(ui.mint,ui.historyBlue)
    private val bolt=android.graphics.Path().apply{
        moveTo(5.5f,0f);lineTo(0f,6.7f);lineTo(3.5f,6.7f)
        lineTo(2f,12f);lineTo(8f,4.8f);lineTo(4.6f,4.8f);close()
    }
    init{
        background=ui.outline(ui.surface,14,ui.hair)
        isFocusable=true
        contentDescription=listOf(date,time,data.cycles,data.voltage).joinToString("，")+
            data.columns.joinToString("，",prefix="，"){it.title+" "+it.amount+" "+it.unit+" "+it.percent}
    }
    private fun measure(s:String,size:Float,bold:Boolean=false):Float{
        paint.textSize=size
        paint.isFakeBoldText=bold
        return paint.measureText(s)
    }
    private fun draw(c:Canvas,s:String,x:Float,y:Float,size:Float,tone:Int,bold:Boolean=false,
                     maxWidth:Float=Float.MAX_VALUE):Float{
        val width=measure(s,size,bold)
        if(width>maxWidth&&maxWidth>0f)paint.textSize=size*maxWidth/width
        paint.color=tone
        c.drawText(s,x,y,paint)
        return minOf(width,maxWidth)
    }
    override fun onDraw(c:Canvas){
        super.onDraw(c)
        c.save()
        c.scale(ui.unit,ui.unit)
        val left=13f
        val right=width/ui.unit-left
        val dateEnd=left+draw(c,date,left,21.5f,13f,ui.ink,true)
        val timeEnd=dateEnd+6f+draw(c,time,dateEnd+6f,21.5f,11f,ui.muted)
        val voltageX=right-measure(data.voltage,11.5f,true)
        draw(c,data.voltage,voltageX,21f,11.5f,ui.ink,true)
        if(data.voltage!="—"){
            paint.color=ui.mint
            c.save();c.translate(voltageX-12f,10.5f);c.drawPath(bolt,paint);c.restore()
        }
        val chipX=timeEnd+9f
        val chipWidth=minOf(measure(data.cycles,10.5f)+14f,voltageX-chipX-17f)
        paint.color=ui.tint
        c.drawRoundRect(chipX,7.5f,chipX+chipWidth,25.5f,9f,9f,paint)
        draw(c,data.cycles,chipX+7f,20.3f,10.5f,ui.mint,maxWidth=chipWidth-14f)
        val gap=20f
        val column=(right-left-gap)/2
        data.columns.forEachIndexed{i,v->
            val x=left+i*(column+gap)
            val end=x+column
            val pct=measure(v.percent,12f,true)
            paint.color=if(v.unit.isEmpty())ui.hair else tones[i]
            c.drawCircle(x+3f,41f,3f,paint)
            draw(c,v.title,x+10f,45f,11f,ui.muted,maxWidth=column-pct-14f)
            draw(c,v.percent,end-pct,45f,12f,tones[i],true)
            val suffix=measure(v.unit,10.5f)
            val number=draw(c,v.amount,x,67f,19f,if(v.unit.isEmpty())ui.muted else ui.ink,true,column-suffix-5f)
            draw(c,v.unit,x+number+4f,67f,10.5f,ui.muted)
        }
        c.restore()
    }
}


private fun Front.exportHistory(points:List<DoubleArray>){
    read({
        val file=app.chartExport
        val token=file.begin("电池健康趋势.csv")
        check(token.isNotEmpty())
        try{
            check(file.append(token,HistoryTrend.HEADER))
            for(batch in points.chunked(128)){
                val csv=batch.joinToString(""){r->
                    HistoryTrend.csv(r[0].toLong().stamp("yyyy-MM-dd HH:mm:ss.SSS"),r)
                }
                check(file.append(token,csv))
            }
            check(!closed&&file.finish(token))
        }catch(t:Throwable){file.cancel(token);throw t}
    }){}
}
internal fun Front.battery(){
    when(route.page){
        Page.BATTERY->{mode=1;live=batteryDashboard();contentReady()}
        Page.BATTERY_MORE->{mode=1;live=batteryMore();contentReady()}
        Page.QA->batteryQa()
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
            val rowHeight=dp(78)
            val gap=px(8.5f)
            val restoreY=route.scroll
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
            fun add(item:HistoryCardData,head:Boolean){
                val id=item.id
                latest=maxOf(id,latest)
                if(oldest==0L||id<oldest)oldest=id
                val row=HistoryCard(this,item)
                row.setOnLongClickListener{
                    confirm("删除此历史记录？","将删除这条电池快照，充放电记录不受影响。删除后无法恢复"){
                        write("battery_history_delete $id"){
                            list.removeView(row)
                            footer()
                            list.post{if(viewport===scroll)refresh?.invoke()}
                        }
                    }
                    true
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
                read({runCatching{
                    api("battery_history $cursor 1").getJSONArray("items").objects().map(::HistoryCardData).sortedBy{it.id}
                }}){result->
                    checking=false
                    result.onSuccess{items->
                        val count=list.childCount
                        items.forEach{if(it.id>latest)add(it,true)}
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
                val restoreHeight=if(initial&&restoreY>0)restoreY+viewport.height+2*(rowHeight+gap) else 0
                read({runCatching{
                    val rows=mutableListOf<HistoryCardData>()
                    var cursor=before
                    var next:Boolean
                    do{
                        check(!closed&&ticket==generation)
                        val data=api("battery_history $cursor 0")
                        val page=data.getJSONArray("items").objects().map(::HistoryCardData)
                        rows+=page
                        next=data.optBoolean("more")&&page.isNotEmpty()
                        if(next)cursor=page.last().id
                    }while(next&&rows.size*(rowHeight+gap)<restoreHeight)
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
        else->read({
            val entries=mutableListOf<DoubleArray>()
            var after=0L;var through=0L
            while(!closed){
                val data=api("battery_history_trend $after $through")
                data.getJSONArray("items").objects().mapTo(entries,HistoryTrend::point)
                if(data.isNull("nextAfter"))break
                through=data.getLong("through")
                after=data.getLong("nextAfter").also{check(it>after)}
            }
            entries.filter {it[0].isFinite()}.sortedBy {it[0]}
        }){points->
            plot(points,listOf(Signal("fcc",HistoryTrend.GAUGE,"电量计","mAh",0),
                Signal("recordFcc",HistoryTrend.RECORD,"充电记录","mAh",0),
                Signal("cycles",HistoryTrend.CYCLES,"循环次数","次",0)),"history",{exportHistory(points)}){it.stamp("yyyy/M/d")}
            contentReady()
        }
    }
}
