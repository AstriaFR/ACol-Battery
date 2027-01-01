package cn.astriafr.acobattery

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.*
import android.view.Gravity
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject

internal fun parameterHelpSections(advanced:JSONArray,wireless:Boolean)=
    advanced.objects().filter{wireless||!it.optBoolean("requiresWireless")}

internal fun Front.parameterHelp(){
    val wireless=wirelessHelpAvailable
    fun rich(parts:JSONArray):SpannableStringBuilder{
        val out=SpannableStringBuilder()
        for(i in 0 until parts.length()){
            val item=parts.optJSONObject(i)
            if(item==null){out.append(parts.getString(i));continue}
            val code=item.has("code")
            val start=out.length
            out.append(if(code)" "+item.getString("code")+" " else item.getString("bold"))
            fun style(span:Any)=out.setSpan(span,start,out.length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            style(ForegroundColorSpan(ink))
            if(code){
                style(BackgroundColorSpan(paper));style(TypefaceSpan("monospace"));style(RelativeSizeSpan(.92f))
            }else style(StyleSpan(Typeface.BOLD))
        }
        return out
    }
    fun paragraph(parts:JSONArray)=text("",12,muted).apply{
        cssSize(12.5f);text=rich(parts)
        setLineHeight(dp(21));breakStrategy=android.text.Layout.BREAK_STRATEGY_SIMPLE
    }
    fun LinearLayout.definition(item:JSONObject){
        var line=row{}
        var used=0
        val available=app.windowManager.currentWindowMetrics.bounds.width()-2*gutter-dp(62)
        fun entry(v:TextView){
            v.measure(0,0)
            if(used!=0&&used+dp(6)+v.measuredWidth>available){
                space(4);line=row{};used=0
            }
            if(used!=0){line.put(Space(app),1,6);used+=dp(6)}
            line.put(v,-2,-2)
            used+=v.measuredWidth
        }
        entry(text(item.getString("name"),13,ink,true).apply{cssSize(13.5f);minHeight=dp(18)})
        for(key in listOf("tag","badge")){
            if(!item.has(key))continue
            val tag=key=="tag"
            entry(text(item.getString(key),11,if(tag)muted else mint,true).apply{
                if(tag)typeface=Typeface.MONOSPACE
                setPadding(dp(5),dp(2),dp(5),dp(2))
                background=outline(if(tag)paper else tint,5,if(tag||dark)hair else color("C7E8DC"))
            })
        }
        if(item.has("button")){
            if(used+dp(66)>available){space(4);line=row{}}
            line.put(Space(app),1,0,1f)
            line.put(action(item.getString("button"),size=11){open(Page.COOL)}.apply{
                setPadding(dp(5),0,dp(5),0)
            },24,62)
        }
        put(paragraph(item.getJSONArray("description")),gap=4)
        val options=item.optJSONArray("options")?:return
        for(i in 0 until options.length()){
            space(4)
            row{
                gravity=Gravity.TOP
                isBaselineAligned=false
                put(text("  •",13,muted),21,16)
                put(paragraph(options.getJSONArray(i)).apply{
                    // Mixed monospace and CJK runs need full font bounds on the last line.
                    includeFontPadding=true
                    gravity=Gravity.TOP
                    setPadding(paddingLeft,paddingTop,paddingRight,paddingBottom+dp(4))
                },-2,0,1f)
            }
        }
    }
    read({
        app.assets.open("frontend-help.json").bufferedReader().use{
            parameterHelpSections(JSONObject(it.readText()).getJSONArray("advanced"),wireless)
        }
    }){sections->
        sections.forEachIndexed{i,section->
            body.card(14,if(i==0)tint else surface){
                if(i==0){
                    background=outline(tint,14,if(dark)hair else color("C7E8DC"))
                    setPadding(dp(14),dp(12),dp(14),dp(12))
                }
                put(text(section.getString("title"),15,mint,true),20)
                val lead=section.getJSONArray("lead")
                for(j in 0 until lead.length())put(paragraph(lead.getJSONArray(j)),gap=6)
                for((j,item) in section.getJSONArray("items").objects().withIndex()){
                    if(j==0)space(if(lead.length()>0)8 else 6) else {space(10);line();space(10)}
                    definition(item)
                }
            }
        }
    }
}
