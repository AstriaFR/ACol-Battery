package cn.astriafr.acobattery

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject

/** The information page only reads the controller. Opening it cannot register a probe. */
internal fun Front.chargeInfo(){
    val mintBorder=color(if(dark)"2A6347" else "B8E4D3")
    val warnColor=color(if(dark)"F2B86B" else "B26A00")
    val warnWash=color(if(dark)"261D0D" else "FFF5E5")
    fun LinearLayout.note(value:String,gap:Int=4)=label(value,12,muted,gap=gap).apply{
        setLineHeight(dp(19))
        breakStrategy=android.text.Layout.BREAK_STRATEGY_SIMPLE
    }
    fun LinearLayout.item(name:String,detail:String,gap:Int=9)=put(box(true),gap=gap).apply{
        gravity=Gravity.TOP
        put(text(name,13,ink,true).apply{setLineHeight(dp(19))},-2,78)
        put(text(detail,12,muted).apply{setLineHeight(dp(19))},-2,0,1f)
    }
    fun pill(label:String,fg:Int,bg:Int,stroke:Int?=null)=text(label,10,fg,true).apply{
        gravity=Gravity.CENTER
        setPadding(dp(6),dp(2),dp(6),dp(2))
        background=if(stroke!=null)outline(bg,6,stroke) else round(bg,6)
    }
    fun dot(c:Int,size:Int=7)=View(app).apply{background=round(c,size)}.let{v->
        v to LinearLayout.LayoutParams(dp(size),dp(size)).apply{
            marginEnd=dp(6)
            gravity=Gravity.CENTER_VERTICAL
        }
    }
    // Canvas and Paint take floating-point pixel coordinates.
    fun canvasPx(value:Float)=px(value).toFloat()
    // 4-step visual activation flow drawn with native Canvas so it adapts cleanly to screen width and theme.
    class FlowView:View(app){
        private val steps=arrayOf("断开充电器","启用进阶","快充加载 Hook","异常自动回退")
        private val linePaint=Paint(Paint.ANTI_ALIAS_FLAG).apply{
            color=hair;strokeWidth=canvasPx(1.5f);style=Paint.Style.STROKE
        }
        private val fillPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply{style=Paint.Style.FILL}
        private val strokePaint=Paint(Paint.ANTI_ALIAS_FLAG).apply{
            strokeWidth=canvasPx(1.2f);style=Paint.Style.STROKE
        }
        private val numPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply{
            textAlign=Paint.Align.CENTER;textSize=canvasPx(10f);isFakeBoldText=true
        }
        private val labelPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply{
            textAlign=Paint.Align.CENTER;textSize=canvasPx(10.5f);color=muted
        }
        override fun onDraw(c:Canvas){
            val w=width.toFloat()
            if(w<=0f)return
            val n=steps.size
            val pad=canvasPx(28f)
            val span=(w-pad*2f)/(n-1)
            val cy=canvasPx(13f)
            val r=canvasPx(10f)
            c.drawLine(pad,cy,w-pad,cy,linePaint)
            for(i in 0 until n){
                val cx=pad+span*i
                val hi=i==2
                fillPaint.color=if(hi)mint else if(i==3)paper else tint
                c.drawCircle(cx,cy,r,fillPaint)
                strokePaint.color=if(hi)mint else if(i==3)hair else mintBorder
                c.drawCircle(cx,cy,r,strokePaint)
                numPaint.color=if(hi)surface else if(i==3)muted else mint
                val ny=cy-(numPaint.descent()+numPaint.ascent())/2f
                c.drawText((i+1).toString(),cx,ny,numPaint)
                labelPaint.color=if(hi)ink else muted
                labelPaint.isFakeBoldText=hi
                c.drawText(steps[i],cx,cy+r+canvasPx(15f),labelPaint)
            }
        }
    }
    // Segmented visual bar for current protocol Hook readiness.
    class HookBarView:View(app){
        var states:List<Boolean?> = emptyList()
            set(v){field=v;invalidate()}
        private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect=RectF()
        override fun onDraw(c:Canvas){
            val n=states.size
            if(n==0||width<=0)return
            val gap=canvasPx(4f)
            val sw=(width.toFloat()-gap*(n-1))/n
            val r=canvasPx(3f)
            for(i in 0 until n){
                paint.color=when(states[i]){
                    true->mint
                    false->danger
                    else->hair
                }
                val x=i*(sw+gap)
                rect.set(x,0f,x+sw,height.toFloat())
                c.drawRoundRect(rect,r,r,paint)
            }
        }
    }
    // Thermal hysteresis diagram: Target -> +2.0°C resume (1.5 A) -> +2.5°C pause.
    class ThermalCurveView:View(app){
        private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect=RectF()
        private val txt=Paint(Paint.ANTI_ALIAS_FLAG).apply{
            textSize=canvasPx(10f);textAlign=Paint.Align.CENTER
        }
        override fun onDraw(c:Canvas){
            val w=width.toFloat()
            if(w<=0f)return
            val h=canvasPx(8f)
            val y=canvasPx(18f)
            val g=canvasPx(3f)
            val s1=(w-g*2f)*0.54f
            val s2=(w-g*2f)*0.24f
            val s3=(w-g*2f)*0.22f
            // Normal / dynamic ramp
            paint.color=mint
            rect.set(0f,y,s1,y+h);c.drawRoundRect(rect,canvasPx(3f),canvasPx(3f),paint)
            // Hysteresis recovery band
            paint.color=warnColor
            rect.set(s1+g,y,s1+g+s2,y+h);c.drawRoundRect(rect,canvasPx(3f),canvasPx(3f),paint)
            // Pause zone
            paint.color=danger
            rect.set(s1+g*2f+s2,y,s1+g*2f+s2+s3,y+h);c.drawRoundRect(rect,canvasPx(3f),canvasPx(3f),paint)
            txt.color=mint;txt.isFakeBoldText=true
            c.drawText("目标温度附近 · 平滑调流",s1/2f,canvasPx(11f),txt)
            txt.color=warnColor;txt.isFakeBoldText=true
            c.drawText("≤ +2.0 ℃",s1+g+s2/2f,canvasPx(11f),txt)
            txt.color=danger;txt.isFakeBoldText=true
            c.drawText("≥ +2.5 ℃",s1+g*2f+s2+s3/2f,canvasPx(11f),txt)
            txt.color=muted;txt.isFakeBoldText=false
            c.drawText("提前降流，兼顾速度",s1/2f,y+h+canvasPx(14f),txt)
            c.drawText("1.5 A 恢复",s1+g+s2/2f,y+h+canvasPx(14f),txt)
            c.drawText("暂停保护",s1+g*2f+s2+s3/2f,y+h+canvasPx(14f),txt)
        }
    }

    // 1. Overview & Mode Comparison Card
    val overview=body.card(14){
        row{
            gravity=Gravity.TOP
            put(box(),-2,0,1f).apply{
                background=outline(paper,12,hair)
                setPadding(dp(11),dp(10),dp(11),dp(10))
                row{
                    put(text("基础模式",14,ink,true),-2,0,1f)
                    put(pill("用户态",muted,surface,hair),-2,-2)
                }
                note("仅通过系统投票按温度与最高单芯电压调流，判满仍交由厂商策略。",6)
            }
            put(View(app),-1,8)
            put(box(),-2,0,1f).apply{
                background=outline(tint,12,mintBorder)
                setPadding(dp(11),dp(10),dp(11),dp(10))
                row{
                    put(text("进阶模式",14,mint,true),-2,0,1f)
                    put(pill("内核 Hook",mint,surface,mintBorder),-2,-2)
                }
                note("挂载驱动 Hook 调整阶梯电压或直控电流，由 ACol 掌控判满时机。",6)
            }
        }
        put(FlowView(),42,gap=12)
        note("关闭加速会保留进阶选择；如需完全切回基础模式，请在设置页点「停用进阶」。",6)
    }
    val status=overview.put(box(),gap=10).apply{
        background=round(tint,10)
        setPadding(dp(10),dp(9),dp(10),dp(9))
    }
    val state=status.row{}
    val (stateDot,stateDotLp)=dot(muted,7)
    state.addView(stateDot,stateDotLp)
    state.put(text("当前进阶状态",13,ink,true),-2,0,1f)
    val current=state.put(text("检查中",13,muted,true),-2,-2)
    val reason=status.note("").apply{visibility=View.GONE}
    val warning=overview.put(text("",12,danger,true).apply{
        setPadding(dp(10),dp(7),dp(10),dp(7))
        background=round(color(if(dark)"2B1110" else "FDECEC"),8)
    },gap=8).apply{visibility=View.GONE}

    // 2. Elevated Advanced Hook Panel
    val panel=body.card(14){
        background=outline(surface,15,mintBorder)
    }
    val title=panel.row{}
    title.put(text("进阶 Hook",15,mint,true),-2,0,1f)
    val count=title.put(text("检查中",11,muted,true).apply{
        setPadding(dp(8),dp(3),dp(8),dp(3))
        background=round(paper,7)
    },-2,-2)
    val hookBar=panel.put(HookBarView(),6,gap=9)
    val context=panel.note("正在读取 Hook 状态…",7)
    val entries=panel.put(box(),gap=6)
    val badges=mutableListOf<TextView>()
    val dots=mutableListOf<View>()
    var names=listOf<String>()
    fun isRequired(name:String)=name.startsWith("Ladder")||name.startsWith("AP")||name.startsWith("Full")

    // 3. Thermal & Float Voltage Visual Card
    body.card(14){
        label("温控与浮充保护",15,mint,true)
        put(ThermalCurveView(),46,gap=10)
        note("取电池温度与壳温中较高值判断；默认目标温度为基础 42 ℃、进阶 45 ℃，始终生效。",4)
        space(8);line()
        if(shellHelpAvailable){
            item("壳温模拟","绿点亮起表示系统读取的是模拟壳温，但应用仍然能正确获取。启用进阶后所有协议统一使用进阶模拟值（含回退时）。")
        }
        item("限流档位","加速期间将 COOL_DOWN 固定在 0 档。手动设 0 也会锁定，点「恢复默认」交回系统。")
        put(action("查看详细档位",size=12){open(Page.COOL)},34,gap=8)
        item("浮充上限","手动设置 FV_MAX 后，进入高温区会按厂商配置同步下调，退出快充后仍生效。",10)
    }

    // 4. Current Limits & Protocol Groups
    val limits=body.card(14){
        label("快充电流与分组",15,mint,true)
        item("原厂分组","原厂 UFCS、AP SVOOC（支持更高上限）")
        item("第三方组","PPS、其他 UFCS")
        item("厂商控流","普通 VOOC、ADSP SVOOC（不由本应用接管）")
        space(10);line()
        note("基础与进阶分别保存电流上限和目标温度；缺少必需 Hook 或触发回退时使用基础模式设置。",9)
        item("电流偏低","长按「电池电流 / 设定电流」可查看实际限流来源。")
        item("快充中断","基础模式可调低适配器电压或启用「稳定模式」；进阶模式可在接管前下调目标电压。")
    }
    val pps6Help=limits.put(box(),gap=10).apply{
        visibility=View.GONE
        background=round(warnWash,9)
        setPadding(dp(10),dp(8),dp(10),dp(8))
        label("PPS 电流解限",13,warnColor,true)
        note("仅适用于原厂标定为 5 A 的机型，默认关闭。开启后进阶模式按 6 A 计算设备上限，仅同步放宽恰好为 5 A 的线缆、适配器及基础限流。")
    }

    // 5. Normal Wired Charging Boost
    body.card(14){
        label("普通充电加速",15,ink,true)
        note("适用于普通 PD、QC 和 5 V 充电，开启总开关时默认启用，可在基础模式栏单独关闭。",6)
        item("输入电流","限制 USB 口从充电器取用的电流。")
        item("电池电流","限制转换后流入电池的电流。两侧电压不同，电流数值会相应换算。")
    }

    fun paint(page:JSONObject?){
        val protocols=page?.optJSONArray("protocols")
        if(page==null||protocols==null){
            current.update("读取失败")
            current.setTextColor(muted)
            stateDot.background=round(muted,7)
            reason.visibility=View.GONE
            pps6Help.visibility=View.GONE
            count.update("读取失败")
            count.setTextColor(muted)
            count.background=round(paper,7)
            hookBar.states=emptyList()
            context.update("暂时无法读取进阶状态，稍后自动重试。")
            warning.visibility=View.GONE
            entries.visibility=View.GONE
            return
        }
        pps6Help.visibility=if(page.optBoolean("pps6Supported"))View.VISIBLE else View.GONE
        val rows=chargeHooks(page)
        val checked=rows.count{it.available!=null}
        val usable=rows.count{it.available==true}
        val proto=when(page.optInt("type")){8->"PPS";15->"UFCS";14->"AP SVOOC";else->""}
        val issues=listOf(page.optString("issue"),page.optString("conflict")).filter{it.isNotBlank()}.toMutableList()
        val rowsByProtocol=protocols.objects()
        for(p in rowsByProtocol)if(p.optBoolean("compatible")&&!p.optBoolean("ok"))
            issues.add(p.optString("name")+" · "+p.optString("reason"))
        val compatible=rowsByProtocol.any{it.optBoolean("compatible")}
        val recovering=page.optBoolean("recovering")
        val enabled=page.optBoolean("enabled")
        val master=page.optBoolean("master")
        val active=enabled&&master&&!recovering&&page.optBoolean("active")
        current.update(when{
            recovering->"正在恢复厂商控制"
            active->"接管中"
            enabled&&!master->"加速已关闭"
            enabled->"已启用 · 待快充"
            !compatible->"不兼容"
            else->"未启用"
        })
        val statusColor=when{
            active->mint
            recovering->warnColor
            !compatible&&issues.isNotEmpty()->danger
            else->muted
        }
        current.setTextColor(statusColor)
        stateDot.background=round(statusColor,7)
        val detail=if(enabled&&master&&!recovering)page.optString("state") else ""
        reason.visibility=if(detail.isBlank())View.GONE else View.VISIBLE
        reason.update(detail)
        val allGood=checked>0&&usable==checked
        count.update(when{
            checked>0->"$proto  $usable / $checked 可用"
            recovering->"正在清理"
            issues.isNotEmpty()||!compatible->"未复核"
            !enabled->"进阶未启用"
            !master->"加速已关闭"
            else->"等待快充"
        })
        count.setTextColor(if(allGood)mint else if(checked>0&&usable<checked)warnColor else muted)
        count.background=round(if(allGood)tint else if(checked>0&&usable<checked)warnWash else paper,7)
        hookBar.states=rows.map{it.available}
        context.update(if(checked>0)"「已注册」表示可用，「命中」表示驱动已调用。切换协议后自动重检。"
            else "插入兼容快充后才会检测当前协议的 Hook；缺少必需项时将自动回退基础模式。")
        warning.visibility=if(issues.isEmpty())View.GONE else View.VISIBLE
        warning.update(issues.distinct().joinToString("\n"))
        entries.visibility=View.VISIBLE
        val next=rows.map{it.name}
        if(names!=next){
            names=next
            entries.removeAllViews()
            badges.clear()
            dots.clear()
            for(h in rows){
                val required=isRequired(h.name)
                val card=entries.put(box(),gap=7).apply{
                    background=outline(paper,10,hair)
                    setPadding(dp(10),dp(9),dp(10),dp(9))
                }
                card.row{
                    val (d,dlp)=dot(muted,6)
                    addView(d,dlp)
                    dots+=d
                    put(text(h.name,13,ink,true),-2,-2)
                    if(required){
                        put(View(app),-1,6)
                        put(pill("必需",mint,surface,mintBorder),-2,-2)
                    }
                    put(View(app),-1,0,1f)
                    badges+=put(text("",11,muted,true).apply{
                        maxWidth=dp(136)
                        gravity=Gravity.CENTER
                        setPadding(dp(7),dp(3),dp(7),dp(3))
                    },-2,-2)
                }
                card.note(h.detail,4)
            }
        }
        rows.forEachIndexed{i,h->
            val c=when(h.available){true->mint;false->danger;else->muted}
            dots[i].background=round(c,6)
            badges[i].apply{
                update(h.status)
                setTextColor(c)
                if(tag!=h.inUse){
                    tag=h.inUse
                    background=round(if(h.inUse)tint else surface,7)
                }
            }
        }
    }
    var serial=0
    fun poll(fresh:Boolean){
        val id=++serial
        read({chargeCheck(fresh)}){page->
            if(id!=serial)return@read
            paint(page)
            contentReady()
            val missing=page?.optJSONArray("protocols")==null
            if(missing||page.optBoolean("enabled")||page.optBoolean("recovering"))
                later(if(missing)5000 else 2000){if(id==serial)poll(false)}
        }
    }
    refresh={poll(true)}
    poll(true)
}
