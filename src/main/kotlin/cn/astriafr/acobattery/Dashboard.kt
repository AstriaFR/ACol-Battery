package cn.astriafr.acobattery

import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.view.*
import android.widget.*
import java.time.*
import kotlin.math.*

internal val Design.brandFont:Typeface? get()=brandFonts.getOrPut(app.assets){
    fun font(path:String)=android.graphics.fonts.FontFamily.Builder(android.graphics.fonts.Font.Builder(app.assets,"branding/$path").setWeight(700).build()).build()
    runCatching { Typeface.CustomFallbackBuilder(font("acol-brand.ttf")).addCustomFallback(font("acol-cjk.otf")).setStyle(android.graphics.fonts.FontStyle(700,0)).build() }.getOrNull()
}
private val brandFonts=java.util.WeakHashMap<android.content.res.AssetManager,Typeface?>()

internal fun Front.homePage(){
    mode=5
    val names=listOf("百分比","电量 · mAh","电流","电压","温度","功耗")
    val units=listOf("%","","mA","V","℃","W")
    val digits=ArrayList<TextView>()
    val suffix=ArrayList<TextView>()
    val valueColor=if(dark)ink else color("182D23")
    lateinit var warning:TextView
    body.card(0){
        setPadding(px(16.86f),px(26.41f),px(16.86f),px(18.86f))
        background=GradientDrawable(GradientDrawable.Orientation.TL_BR,if(dark)intArrayOf(paper,paper) else intArrayOf(color("EDF8F1"),color("FBFEFC"),Color.WHITE)).apply {
            setStroke(dp(1),color(if(dark)"214A32" else "CDE6D8"));cornerRadius=dp(18).toFloat()
        }
        row{
            val brand=text("ACol 电池",34,mint,true)
            brand.letterSpacing=.009f
            brand.setSingleLine()
            brandFont?.let {brand.typeface=it}
            brand.cssSize(34.2f)
            put(brand,38,0,1f).layoutParams.height=px(37.62f)
            put(action("电池信息"){open(Page.BATTERY)}.apply{cssSize(12f);setPadding(0,0,0,0)},35,72);put(Space(app),1,5)
        }
        space(29)
        repeat(2){r->
            if(r>0)space(20)
            row {
                for(i in r*3..r*3+2){
                    if(i%3!=0)put(View(app).apply {setBackgroundColor(color(if(dark)"203126" else "DFECE4"))},48,1)
                    val col=box()
                    col.row {
                        gravity=Gravity.CENTER
                        digits+=put(text("—",22,valueColor,true).apply {cssSize(22.32f);letterSpacing=-.03136f;setSingleLine()},27,-2)
                        suffix+=put(text(units[i],10,valueColor).apply {if(units[i].isNotBlank())setPadding(dp(3),0,0,0)},-2,-2)
                    }
                    col.put(text(names[i],9,if(dark)muted else color("64796E")).apply{gravity=Gravity.CENTER},14,gap=8)
                    put(col,49,0,1f).layoutParams.height=px(48.3f)
                }
            }
        }
        warning=label("",12,if(dark)danger else color("915915"))
        warning.visibility=View.GONE
    }
    val active=RecordTile(this)
    body.put(active,71,gap=10).layoutParams.height=px(70.7f)
    var latest:org.json.JSONObject?=null
    var stars=emptySet<Long>()
    database({store.stars()}){saved->
        stars=saved;latest?.let{active.bind(it,it.optLong("id") in saved)}
    }
    live={packet->
        val s=packet.getJSONObject("status")
        val r=s.optJSONObject("reading")?:org.json.JSONObject()
        val two=r.optInt("cellCount",s.optInt("cellCount"))==2
        val a=r.optDouble("cell1");val b=r.optDouble("cell2")
        val v=when{two&&a.isFinite()&&b.isFinite()->(a+b)/2;!two&&a.isFinite()->a;else->r.optDouble("voltage")}
        val ma=r.optDouble("displayCurrent",r.optDouble("current")*(if(two)2 else 1))
        val power=r.optDouble("power")
        digits[0].update(r.num("pct"));digits[1].update(if(r.optDouble("rm").isFinite())String.format(java.util.Locale.US,"%,d",r.optLong("rm")) else "—")
        digits[2].update(if(abs(ma)>=1000)(abs(ma)/1000).f(2) else abs(ma).f())
        suffix[2].update(if(abs(ma)>=1000)"A" else "mA")
        digits[3].update((v/1000).f(2));digits[4].update(r.num("temp",1));digits[5].update(abs(power).f(2))
        fun flow(i:Int,value:Double){
            val tone=when{value>0->if(dark)mint else color("509B80");value<0->danger;else->valueColor}
            if(digits[i].currentTextColor!=tone){digits[i].setTextColor(tone);suffix[i].setTextColor(tone)}
        }
        flow(2,ma);flow(5,power)
        val issues=buildList {
            if(!s.optBoolean("recordingEnabled",true))add(s.optString("recordingProblem"))
            if(s.has("capabilities")){
                val flags=s.getInt("capabilities")
                if(flags and 1==0)add("休眠采样受限，不能保证深度休眠期间准时采样。")
                if(flags and 2==0)add("电源检测可能延迟。")
                if(flags and 4==0)add("唤醒锁不可用。")
            }
            if(!s.optBoolean("frameworkHealthy",true))add("系统服务已断开，后台正在自动恢复。")
            if(!s.optBoolean("powerStateAvailable",true)||!r.optBoolean("onlineKnown",true))add("充电连接状态待确认，采样暂停并自动重试。")
            if(s.optString("error").isNotEmpty())add("采样异常。")
            if(r.optString("error").isNotEmpty())add("电池数据读取失败。")
            if(s.optString("usageError").isNotEmpty()&&s.optInt("state")==0)add("应用统计暂不可用。")
            if(!s.optBoolean("screenStateAvailable",true))add("屏幕状态暂不可用，等待状态恢复。")
            add(s.optString("readingRecoveryProblem"))
        }
        warning.update(issues.filter{it.isNotBlank()}.joinToString("\n"))
        warning.visibility=if(warning.text.isEmpty())View.GONE else View.VISIBLE
        if(packet.has("activeRecord")||s.optLong("session")<=0){
            latest=packet.optJSONObject("activeRecord")
            active.bind(latest,latest?.optLong("id") in stars,s.optBoolean("recordingEnabled",true))
        }
    }
    usagePanel(true)
}

internal fun Design.rankColor(rank:Int)=(if(dark)darkRanks else lightRanks)[rank]
private val lightRanks=listOf("037FFB","A923FE","FE7702","CECECE").map(::color)
private val darkRanks=listOf("58A9FF","C477FF","FF9A44","777777").map(::color)
internal fun rounded(ms:Long):String {
    if(ms in 1..29999)return "不足1分"
    val m=(ms+30000)/60000
    return (if(m>=60)"${m/60}时" else "")+(if(m<60||m%60>0)"${m%60}分" else "")
}
internal fun Front.usagePage()=usagePanel(false)
private fun Front.usagePanel(home:Boolean){
    val zone=ZoneId.systemDefault()
    val state=route.usage?:if(home)UsageRoute(LocalDate.now(),0,null,"",true).also{route.usage=it} else return
    val p=state.period
    val pkg=state.pkg
    val homeButton=if(home)null else header.put(app.homeIconButton{tab(0)},38,38)
    fun updateHomeButton(day:LocalDate){
        homeButton?.visibility=if(p==0&&pkg==null&&day==LocalDate.now(zone))View.GONE else View.VISIBLE
    }
    val title=text("",if(p==0)15 else 14,ink,false).apply{setSingleLine();ellipsize=android.text.TextUtils.TruncateAt.END}
    val total=text("",when{home->22;p==0->24;else->28},ink,true)
    val sum=text("",14,muted)
    val days=text("",11,muted)
    val badge=text("",11,mint).apply{gravity=Gravity.CENTER;background=outline(tint,10,if(dark)hair else color("C2ECD9"))}
    val apps=box()
    val hint=text("",if(home)13 else 12,muted)
    var requestId=0
    var first=state.date
    lateinit var pager:BarPager<LocalDate,FrontStore.PeriodData>
    var info:FrontStore.PeriodData?=null
    val remove=text(if(p==0)"删除当天数据" else "删除整周数据",11,danger).apply{gravity=Gravity.CENTER;visibility=View.GONE}
    lateinit var graph:Bars
    var selectionTicket=0
    val byHour=mutableMapOf<Int,Pair<List<HourLine>,String>>()
    fun selectHour(i:Int){
        graph.picked=i;graph.invalidate()
        val known=info?.usage?.cached==true
        val amount=if(known)rounded(info?.usage?.bars?.get(i)?:0L) else "暂无分时数据"
        hint.update(hourLabel(i)+" · "+amount)
    }
    fun inspect(i:Int){
        selectHour(i)
        if(pkg!=null)return
        val target=first
        val request=++selectionTicket
        val epoch=detailEpoch
        byHour[i]?.let{hourPopup(graph,i,it.first,it.second);return}
        val dayTicket=requestId
        database({store.usage(zone,target,1,i)}){u->
            if(dayTicket!=requestId)return@database
            val ranks=info?.usage?.apps.orEmpty().filterNot{it.pkg.startsWith("__")}.take(3).map{it.pkg}
            val lines=u.apps.filter{it.ms>=30000}.map{
                HourLine(it.label,rounded(it.ms),ranks.indexOf(it.pkg))
            }
            val empty=if(u.cached)"没有使用满30秒的应用" else "该小时暂无已确认数据"
            byHour[i]=lines to empty
            if(request==selectionTicket&&epoch==detailEpoch)hourPopup(graph,i,lines,empty)
        }
    }
    fun showDay(i:Int){
        val selected=first.plusDays(i.toLong())
        val value=if(i in info?.known.orEmpty())rounded(info!!.usage.bars[i]) else if(selected>LocalDate.now())"尚未到这一天" else "暂无已缓存数据"
        hint.update(selected.wall(zone).stamp("yyyy/MM/dd")+"   ·   "+value)
    }
    graph=Bars(this){i->
        graph.picked=i;graph.invalidate()
        if(p==0)selectHour(i) else showDay(i)
    }
    graph.captions=listOf(title,badge,total,days,sum,hint,apps,remove)
    graph.inspect={i->
        if(p==0)inspect(i) else {
            val d=first.plusDays(i.toLong())
            if(d<=LocalDate.now(zone))openUsage(d,p-1,pkg,state.label)
        }
    }
    fun preparePage(start:LocalDate,data:FrontStore.PeriodData):BarPage{
        val n=start.periodLength(p)
        val end=start.plusDays(n.toLong())
        val u=data.usage
        val pageApps=box()
        if(!home&&pkg==null){
            pageApps.card(0){
                setPadding(dp(16),dp(2),dp(16),dp(2))
                val visible=u.apps.filter{it.ms>=30000}
                if(visible.isEmpty())put(text(when(p){2->"暂无日均满2分钟的应用";1->"暂无已缓存的本周应用使用时长";else->"暂无已缓存的应用使用时长"},13,muted),52)
                val ranks=u.apps.filterNot{it.pkg.startsWith("__")}.take(3)
                fun append(offset:Int){
                    visible.drop(offset).take(30).forEachIndexed{index,a->
                        if(index+offset>0)line()
                        val rank=ranks.indexOf(a)
                        val tone=if(rank<0||p==2)ink else rankColor(rank)
                        val row=box(true)
                        val icon=row.put(UsageIcon(this@usagePanel,11),40,40)
                        appIcon(a.pkg,icon,a.label)
                        row.put(Space(app),1,12)
                        val col=row.put(box(),-2,0,1f)
                        col.label(a.label,16,tone,true).apply{setSingleLine();ellipsize=android.text.TextUtils.TruncateAt.END}
                        col.label((if(p==2)"日均 " else "")+rounded(a.ms),13,muted,gap=3)
                        if(p!=2){
                            row.put(text("›",21,muted),-2,-2)
                            row.press{openUsage(start,p,a.pkg,a.label)}
                        }
                        put(row,64)
                    }
                    if(offset+30<visible.size){
                        val more=put(text("加载更多",14,mint),44)
                        more.press{removeView(more);append(offset+30)}
                    }
                }
                append(0)
            }
        }
        return BarPage(u.bars,data.stacks,start){
            val today=LocalDate.now(zone)
            val current=today<end
            first=start;info=data
            updateHomeButton(start)
            requestId++;selectionTicket++;byHour.clear()
            val daysApart=today.toEpochDay()-start.toEpochDay()
            val tag=when{p==0->listOf("今天","昨天","前天").getOrNull(daysApart.toInt()).orEmpty();!current->"";p==1->"本周";else->"本月"}
            badge.update(tag);badge.visibility=if(tag.isBlank())View.GONE else View.VISIBLE
            title.update(when{
                pkg!=null->state.label
                p==0->start.wall(zone).stamp("M月d日")+" 周"+"一二三四五六日"[start.dayOfWeek.value-1]
                else->start.wall(zone).stamp("yyyy/MM/dd")+"—"+end.minusDays(1).wall(zone).stamp("yyyy/MM/dd")
            })
            hint.update(when{home->"每日亮屏时长 · 长按小时查看应用";pkg!=null&&p==0->"左右滑动切页 · 当天应用时长";p==0->"左右滑动切页 · 长按小时查看应用";else->"左右滑动切页 · 短按查看，长按打开"})
            if(p==0){
                total.update(if(!u.cached)"—" else rounded(u.bars.sum()))
                if(!u.cached)hint.update("尚无已缓存的使用数据")
            }else{
                val complete=data.complete
                total.update(if(complete.isEmpty())"—" else rounded(complete.sumOf{u.bars[it]}/complete.size))
                days.update((if(complete.isEmpty())"" else complete.size.toString())+"日均")
                sum.update("总计 "+if(!u.cached)"—" else rounded(u.bars.sum()))
                data.known.minOrNull()?.let(::showDay)
            }
            if(!home&&pkg==null){
                remove.visibility=if(u.cached&&!current&&p!=2)View.VISIBLE else View.GONE
                remove.press{
                    if(!graph.interacting)confirm(if(n==7)"删除整周使用时间数据？" else "删除当天使用时间数据？",title.text.toString()){
                        database({store.delete(zone,start,end)}){pager.reset(start)}
                    }
                }
                apps.removeAllViews()
                apps.put(pageApps)
            }
        }
    }
    pager=BarPager(graph,
        adjacent={date,step->date.adjacentPeriod(p,step,LocalDate.now(zone))},
        fetch={start->{
            if(home)FrontStore.PeriodData(store.usage(zone,start,1,includeApps=false),emptyList(),emptySet(),emptyList())
            else store.periodData(zone,start,start.periodLength(p),pkg)
        }},
        prepare=::preparePage,
        selected={start->state.date=start;state.follow=start==LocalDate.now(zone)}
    )
    body.card(0){
        setPadding(px(if(home)14.86f else 16.86f),dp(17),px(if(home)14.86f else 16.86f),dp(if(home)13 else 16))
        row{
            if(home)put(text("亮屏使用时长",13,ink,true),-2,0,1f)
            else{
                val grow=p==2||pkg!=null
                put(title,34,if(grow)0 else -2,if(grow)1f else 0f)
                put(Space(app),1,7);put(badge,20,40)
                if(grow)put(Space(app),1,8) else put(Space(app),1,0,1f)
            }
            if(home||p==0||p==1&&pkg==null)put(action(when{home->"详情";p==0->"周视图";else->"月视图"}){
                openUsage(state.date,if(home)0 else p+1,pkg,state.label)
            }.apply{background=outline(surface,9,hair);cssSize(13f);setPadding(0,0,0,0)},34,if(home)62 else 64)
        }
        space(if(home)8 else 10)
        row{
            if(p==0)put(total,32,0,1f)
            else{
                val totals=put(box(),-2,0,1f)
                totals.row{put(total,36,-2);put(Space(app),1,5);put(days,-2,-2)}
                totals.put(sum,22,gap=4)
            }
        }
        graph.trackPanel(this)
        put(graph,when{home->156;p==0->166;p==1->234;else->219},gap=10)
        row{put(hint,if(home)20 else 27,0,1f,gap=7);put(remove,32,-2,gap=7)}
        if(home)(scroll as HomeScroll).graph=graph
    }
    body.put(apps,gap=if(home)0 else 5)
    scroll.setOnScrollChangeListener{_,_,_,_,_->dismissUsage()}
    if(state.follow)state.date=LocalDate.now(zone)
    updateHomeButton(state.date)
    usageRefresh={day->
        val today=LocalDate.now(zone)
        if(state.follow&&state.date!=today){
            state.date=today;pager.reset(today.periodStart(p))
        }else pager.invalidate(day.periodStart(p))
        updateHomeButton(state.date)
    }
    pager.reset(state.date.periodStart(p))
}
