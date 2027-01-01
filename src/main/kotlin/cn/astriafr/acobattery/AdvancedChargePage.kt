package cn.astriafr.acobattery

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import org.json.JSONObject

// Read on the caller's worker thread. The rest of parameter settings remains usable on failure.
internal fun Front.chargeCheck(fresh:Boolean):JSONObject?=try{
    api(if(fresh)"charge_advanced check" else "charge_advanced state").getJSONObject("advanced")
}catch(_:Exception){null}

internal fun Front.chargeTitles(bar:LinearLayout,initial:Boolean,select:(Boolean)->Unit){
    val tabs=bar.put(box(true),34,144).apply{
        background=if(dark)outline(paper,10,color("53695A")) else round(paper,10)
        setPadding(dp(3),dp(3),dp(3),dp(3))
    }
    val titles=listOf("基础模式","进阶模式").map{
        tabs.put(buttonText(it,13,muted,true).apply{gravity=Gravity.CENTER},-1,0,1f)
    }
    fun paint(pro:Boolean){
        titles.forEachIndexed{i,t->
            t.isSelected=(i==1)==pro
            t.setTextColor(if(t.isSelected)mint else muted)
            t.background=if(t.isSelected)outline(if(dark)color("173C29") else tint,8,if(dark)color("63B586") else color("C7E8DC")) else null
        }
    }
    titles.forEachIndexed{i,t->
        t.press{
            if(!t.isSelected&&!busy&&!applyingPreset){
                paint(i==1)
                select(i==1)
            }
        }
    }
    paint(initial)
}

/** Embedded in the charging card. Only the visible panel participates in the settings refresh. */
internal fun Front.chargePanel(host:LinearLayout,initial:JSONObject?):(Boolean)->Unit{
    val summary=host.put(box(),gap=10)
    val live=host.put(text("",12,mint,true)).apply{visibility=View.GONE}
    var previous:List<Any>?=null
    var polling=false
    var inFlight=false
    var serial=0
    lateinit var refreshPanel:(Boolean)->Unit

    fun draw(a:JSONObject){
        val on=a.optBoolean("enabled")
        val pending=a.optBoolean("recovering")
        val available=a.optBoolean("available")
        val token=a.getString("token")
        val issue=a.optString("issue")
        val conflict=a.optString("conflict")
        val kmi=a.optString("kmi")
        val owned=a.optBoolean("owned")
        val protocols=a.getJSONArray("protocols").objects()
        val compatible=protocols.any{it.optBoolean("compatible")}
        polling=on||pending
        val metrics=buildList{
            if(a.optInt("output")>0)add("请求 / 写入  ${a.optInt("requested")} / ${a.optInt("output")} mA")
            if(a.optInt("apDispatched")>0)add("AP 派发  ${a.optInt("apDispatched")} mA")
        }
        live.visibility=if(metrics.isEmpty())View.GONE else View.VISIBLE
        live.update(metrics.joinToString("   ·   "))
        val pps55=a.optBoolean("pps55Supported")
        val unlock=a.optBoolean("pps55Enabled")
        val pps6=a.optBoolean("pps6Supported")
        val unlock6=a.optBoolean("pps6Enabled")
        val key=listOf(on,pending,available,token,issue,conflict,kmi,owned,protocols.toString(),a.optInt("reduction"),pps55,unlock,pps6,unlock6)
        if(key==previous)return
        previous=key
        summary.removeAllViews()
        val info=summary.put(box()).apply{
            background=round(paper,11)
            setPadding(dp(10),dp(9),dp(10),dp(9))
        }
        info.row{
            val head=put(box(),-2,0,1f)
            val title=when{
                pending->"正在恢复厂商控制"
                on->"协议能力"
                compatible->"兼容性预检通过"
                else->"兼容性预检未通过"
            }
            head.label(title,14,if(pending||!on&&!compatible)ink else mint,true)
            if(kmi.isNotBlank())head.label(kmi,11,muted,gap=3)
            val action=when{
                on||pending->dangerButton(if(on)"停用进阶" else "重试清理"){write("charge_advanced disable $token")}
                available->action("启用进阶",selected=true){write("charge_advanced enable $token")}
                else->action("重新检查"){refreshPanel(true)}
            }
            put(action.apply{cssSize(12f);minHeight=0},33,84)
        }
        if(issue.isNotBlank())info.label(issue,12,danger,gap=7)
        info.space(8);info.line()
        for(p in protocols){
            info.row{
                minimumHeight=dp(26)
                put(text(p.getString("name"),13,ink,true),-2,63)
                val label=chargeProtocolLabel(p)
                put(text(label,12,if(p.optBoolean("compatible"))mint else muted).apply{
                    gravity=Gravity.END or Gravity.CENTER_VERTICAL
                },-2,0,1f)
            }
            if(p.has("target"))info.label("目标 ${p.getInt("target")} mV   ·   调节上限 ${p.getInt("maximum")} mV",11,muted)
                .apply{gravity=Gravity.END}
        }
        if(conflict.isNotBlank())info.label(conflict,12,danger,true,gap=6)
        if(on&&pps55)summary.toggle("PPS 5 A 解锁",unlock,enabled=!pending&&(unlock||conflict.isBlank())){
            write("charge_advanced pps55 $token "+it.bit)
        }
        if(on&&pps6)summary.toggle("PPS 电流解限",unlock6,enabled=!pending&&(unlock6||conflict.isBlank())){
            write("charge_advanced pps6 $token "+it.bit)
        }
        if(on)summary.row{
            minimumHeight=dp(40)
            put(text("目标电压下调",14,ink,true),-2,0,1f)
            val value=a.optInt("reduction")
            val stepper=put(box(true),34,108)
            stepper.background=outline(surface,10,hair)
            for(delta in listOf(-5,0,5)){
                val next=value+delta
                val caption=when(delta){-5->"−";5->"+";else->"$value mV"}
                val b=stepper.put(buttonText(caption,14,if(delta==0)ink else mint,true).apply{
                    gravity=Gravity.CENTER
                },32,if(delta==0)48 else 30)
                if(delta!=0){
                    b.contentDescription=if(delta<0)"减少下调量 5 mV" else "增加下调量 5 mV"
                    b.isEnabled=!pending&&!owned&&next in 0..100
                    if(b.isEnabled)b.press{write("charge_advanced reduce $token $next")}else b.alpha=.4f
                }
            }
        }
    }
    fun placeholder(failed:Boolean){
        previous=null
        summary.removeAllViews()
        live.visibility=View.GONE
        if(failed)summary.row{
            put(text("无法读取进阶状态",13,muted),-2,0,1f)
            put(action("重试",size=12){refreshPanel(true)},32,70)
        }else summary.label("正在检查充电接口和内核模块…",13,muted)
    }
    refreshPanel=refresh@{fresh->
        if(host.visibility!=View.VISIBLE){
            serial++
            inFlight=false
            previous=null
            return@refresh
        }
        if(!fresh&&(!polling||inFlight||busy))return@refresh
        val id=++serial
        inFlight=true
        if(fresh&&previous==null)placeholder(false)
        read({chargeCheck(fresh)}){a->
            if(id!=serial||host.visibility!=View.VISIBLE)return@read
            inFlight=false
            if(a==null)placeholder(true)
            else draw(a)
        }
    }
    if(initial!=null)draw(initial)
    else if(host.visibility==View.VISIBLE)placeholder(true)
    return refreshPanel
}
