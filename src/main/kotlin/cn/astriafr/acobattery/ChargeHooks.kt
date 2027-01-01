package cn.astriafr.acobattery

import org.json.JSONObject

// A competing module prevents activation, independently of the protocol's capability.
internal fun chargeProtocolLabel(p:JSONObject):String=when{
    !p.optBoolean("compatible")->p.optString("reason")
    !p.optBoolean("ok")->"兼容 · 基础回退"
    p.optInt("grade")==1->"兼容 · 部分进阶"
    p.optInt("grade")==2->"兼容 · 完整进阶"
    else->"兼容"
}

/** Only the current protocol has a runtime mask. Other rows describe potential hooks. */
internal data class ChargeHook(val name:String,val detail:String,val status:String,val inUse:Boolean,val available:Boolean?)

internal fun chargeHooks(a:JSONObject):List<ChargeHook> = buildList {
    val live=a.optBoolean("enabled")&&!a.optBoolean("recovering")&&a.has("mask")
    val type=if(live)a.optInt("type") else 0
    val curve=type==8||type==15
    val ap=type==14
    val hasAp=ap||a.optBoolean("apSvooc")
    val mask=a.optInt("mask")
    val armed=a.optInt("armed")
    fun hook(name:String,detail:String,scope:String,applies:Boolean,bit:Int,evidence:String=""){
        val supported=applies&&mask and bit!=0
        val called=supported&&armed and bit!=0
        val status=when{
            !applies->scope
            !supported->"不可用"
            evidence.isNotBlank()->evidence
            called->"等待命中"
            else->"可用 · 已注册"
        }
        add(ChargeHook(name,detail,status,called||supported&&bit==16&&evidence.isNotBlank(),if(applies)supported else null))
    }
    fun count(key:String)=a.optLong(key)
    hook("Ladder · 阶梯电压","调整快充曲线的末档电压。部分 UFCS 机型还会调整前面的档位。",
        "PPS / UFCS 必需",curve,1,if(count("ladderHits")>0)"命中 ${count("ladderHits")} · 改写 ${count("patched")}" else "")
    if(hasAp){
        hook("AP · 电流直控","直接向 SVOOC 驱动设置输入电流，退出接管后恢复原值。",
            "SVOOC 必需",ap,1,if(count("apSeen")>0)"派发 ${count("apSeen")} · 改写 ${count("patched")}" else "")
    }
    hook("Full · 判满控制","接管期间拦截当前协议的判满信号"+(if(hasAp)"和 AP 满充通知" else "")+"，避免提前退出快充。",
        "进阶必需",curve||ap,2,if(count("blocked")>0)"已拦截 ${count("blocked")} 次" else "")
    hook("Warm · 暖区阈值","临时提高进入暖区的温度门槛。不可用时沿用厂商设置。",
        "非必需",curve||ap,4,if(a.optBoolean("warmActive"))"已生效" else "")
    if(a.optBoolean("pps55Supported")){
        val enabled=a.optBoolean("pps55Enabled")
        val requested=enabled&&type==8
        val limit=a.optInt("pps55Limit")
        val available=requested&&mask and 8!=0&&!a.optBoolean("pps55Unavailable")
        val active=available&&armed and 8!=0&&a.optBoolean("pps55Active")&&limit>3000
        val status=when{
            !enabled->"已关闭"
            !requested->"待 PPS 接管"
            !available->"不可用 · 原厂上限"
            active->"已生效 · 上限 $limit mA"
            limit in 1..3000->"上限 $limit mA"
            else->"等待校验"
        }
        add(ChargeHook("PPS · 5 A 解锁",
            "适用于原厂 PPS 限制为 3 A、电荷泵支持 5 A 的兼容机型。开启后临时提高电池过流保护阈值，校验通过后按充电器能力最高请求 5 A。",
            status,active,if(requested)available else null))
    }
    hook("PDO · 请求恢复","UFCS 请求超时但充电器仍在线时，尝试恢复供电。",
        "仅 UFCS",type==15,8,if(count("pdoHits")>0)"异常 ${count("pdoHits")} · 恢复 ${count("pdoRecovered")}" else "")
    if(hasAp){
        val original=a.optInt("initOrig")
        val first=when{
            count("initSent")==0L->""
            original>0->"已命中 · 原 $original mA"
            else->"已命中"
        }
        hook("首帧 · 握手电流","调整 AP SVOOC 握手时的首个电流请求。",
            "仅 AP SVOOC",ap,8,first)
    }
    val limit=a.optInt("tfgLimit")
    hook("TFG · 芯片温度","电量计芯片过热或升温过快时，提前限制电流。",
        "自动检测",curve||ap,16,if(limit>0)"限流 $limit mA" else "")
}
