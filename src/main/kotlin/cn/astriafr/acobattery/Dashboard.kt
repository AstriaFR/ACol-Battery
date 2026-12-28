package cn.astriafr.acobattery

import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.*
import android.widget.*
import java.time.*
import kotlin.math.*

private class HomePalette {
    private var discharge=false
    private val listeners=ArrayList<(Boolean)->Unit>()
    fun bind(listener:(Boolean)->Unit){
        listeners.add(listener)
        listener(discharge)
    }
    fun update(value:Boolean){
        if(discharge==value)return
        discharge=value
        listeners.forEach{it(value)}
    }
}

private fun Front.homeLink(palette:HomePalette,label:String,click:()->Unit)=box(true).apply{
    gravity=Gravity.CENTER
    setPadding(dp(5),0,dp(5),0)
    val caption=put(buttonText(label,12,mint,true).apply{gravity=Gravity.CENTER},-1,0,1f)
    val arrow=put(NavMark(app,5).apply{rotation=90f},18,18)
    palette.bind{blue->
        background=if(blue)outline(homeBlueWash,12,homeBlueBorder)
            else outline(surface,12,color(if(dark)"284638" else "D5EAE2"))
        val tone=if(blue)homeBlue else mint
        caption.setTextColor(tone)
        arrow.tone=tone
    }
    contentDescription=label
    press(click)
}

internal fun Front.homePage(warning:TextView){
    mode=5
    val palette=HomePalette()
    palette.bind(::updateHomeNavPalette)
    val gauge=HomeBatteryGauge(this)
    lateinit var current:TextView
    lateinit var powerLabel:TextView
    lateinit var powerValue:TextView
    lateinit var voltage:TextView
    lateinit var temperature:TextView
    lateinit var energy:TextView
    lateinit var screen:TextView
    lateinit var showSummary:(Boolean?)->Unit
    lateinit var bindCharge:(LiveCharge)->Unit
    val flowIcons=ArrayList<SummaryIcon>(2)
    fun cardFill(charging:Boolean):GradientDrawable{
        val shades=when{
            charging&&dark->intArrayOf(color("102A20"),color("0B1814"),surface)
            charging->intArrayOf(color("E6F8F0"),color("F5FCF9"),surface)
            dark->intArrayOf(color("12191D"),color("0D1214"),surface)
            else->intArrayOf(color("F5F8FB"),color("FCFDFE"),surface)
        }
        return GradientDrawable(GradientDrawable.Orientation.TL_BR,shades).apply {
            setStroke(dp(1),if(charging)color(if(dark)"214A32" else "CDE6D8") else hair)
            cornerRadius=dp(18).toFloat()
        }
    }
    val neutral=cardFill(false)
    val charging=cardFill(true)
    val overviewCard=body.card(0){
        background=neutral
        setPadding(dp(16),dp(15),dp(16),dp(15))
        row{
            put(BrandWordmark(app,dark,unit),36,0,1f)
            put(homeLink(palette,"电池信息"){open(Page.BATTERY)},33,82)
        }
        val overview=put(box(true),132,gap=12)
        (scroll as HomeScroll).overview=overview
        overview.put(gauge,-1,0,.43f)
        overview.put(Space(app),1,14)
        // Keep the gauge and summary at their final widths from the first measure.
        val summary=overview.put(FrameLayout(app),-1,0,.57f)
        fun panel(fill:Int)=box().apply{
            summary.addView(this,-1,-1)
            visibility=View.INVISIBLE
            background=round(fill,14)
            setPadding(dp(13),0,dp(13),0)
        }
        val placeholder=panel(paper).apply{
            visibility=View.VISIBLE
            repeat(2){
                if(it==1)line()
                put(box(),0,-1,1f).apply{
                    gravity=Gravity.CENTER_VERTICAL
                    put(View(app),9,67).background=round(hair,5)
                    put(View(app),14,88,gap=8).background=round(hair,6)
                }
            }
        }
        fun LinearLayout.summaryRow(mark:SummaryMark,name:String,tone:Int,size:Int=20):Pair<TextView,TextView>{
            val block=put(box(),0,-1,1f)
            block.gravity=Gravity.CENTER_VERTICAL
            val caption=buttonText(name,11,tone,true)
            block.row{
                val icon=put(SummaryIcon(this@homePage,mark,tone),14,14)
                palette.bind{blue->icon.tint(if(blue)homeBlue else tone)}
                put(Space(app),1,5)
                put(caption,16,0,1f)
            }
            return caption to block.put(summaryNumber(size),25,gap=2)
        }
        val teal=color(if(dark)"79DACC" else "176F70")
        val estimates=panel(homeBlueWash)
        energy=estimates.summaryRow(SummaryMark.ENERGY,"估算剩余能量",teal).second
        estimates.line().setBackgroundColor(homeBlueBorder)
        screen=estimates.summaryRow(SummaryMark.SCREEN,"估算亮屏时长",teal).second
        val adapter=panel(color(if(dark)"123326" else "E1F5EB"))
        val green=color(if(dark)"86DDBA" else "0B6754")
        val protocol=adapter.summaryRow(SummaryMark.PLUG,"充电协议",green,18).second
        adapter.line().setBackgroundColor(color(if(dark)"295040" else "C5E6D8"))
        val (powerTitle,negotiated)=adapter.summaryRow(SummaryMark.POWER,"协商功率",green)
        bindCharge={charge->
            protocol.update(charge.protocol)
            powerTitle.update(charge.powerLabel)
            val watts=charge.watts?.plus(" W")?:"—"
            val detail=charge.pair?.replace("V","V × ")
            if(detail==null)negotiated.measurement(watts,if(charge.watts==null)muted else green,"W")
            else{
                val value="$watts  $detail"
                if(negotiated.text.toString()!=value){
                    negotiated.setTextColor(green)
                    negotiated.text=android.text.SpannableString(value).apply{
                        setSpan(RelativeSizeSpan(.75f),watts.lastIndex,watts.length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        setSpan(RelativeSizeSpan(.66f),watts.length,length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        setSpan(ForegroundColorSpan(muted),watts.length,length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
            }
        }
        showSummary={plugged->
            placeholder.visibility=if(plugged==null)View.VISIBLE else View.INVISIBLE
            adapter.visibility=if(plugged==true)View.VISIBLE else View.INVISIBLE
            estimates.visibility=if(plugged==false)View.VISIBLE else View.INVISIBLE
        }
        // Reserve the four readings below the gauge even before the first live packet.
        // Use the existing 12 + 1 + 9 dp divider band. Neither state grows the card.
        put(box(true),22).apply{
            setPadding(0,dp(3),0,0)
            put(View(app),1,0,1f).setBackgroundColor(hair)
            put(warning,-1,-2)
            put(View(app),1,0,1f).setBackgroundColor(hair)
        }
        val readouts=put(box(true),46)
        fun LinearLayout.metric(mark:SummaryMark,name:String):TextView{
            val block=put(box(),-1,0,1f)
            if(mark==SummaryMark.CURRENT)bindCurrentLimits(block)
            block.gravity=Gravity.CENTER
            block.put(box(true),16,-2).apply {
                val icon=put(SummaryIcon(this@homePage,mark,mint),13,13)
                if(mark==SummaryMark.CURRENT||mark==SummaryMark.POWER)flowIcons.add(icon)
                put(Space(app),1,4)
                val caption=put(text(name,11,muted),16,-2)
                if(mark==SummaryMark.POWER)powerLabel=caption
            }
            return block.put(summaryNumber(20,Gravity.CENTER),26,gap=3)
        }
        current=readouts.metric(SummaryMark.CURRENT,"电流")
        readouts.put(Space(app),1,7)
        powerValue=readouts.metric(SummaryMark.POWER,"功耗")
        readouts.put(Space(app),1,7)
        voltage=readouts.metric(SummaryMark.VOLTAGE,"电压")
        readouts.put(Space(app),1,7)
        temperature=readouts.metric(SummaryMark.TEMPERATURE,"电池温度")
    }
    val active=RecordTile(this,loading=true)
    body.put(active,71,gap=10).layoutParams.height=px(70.7f)
    var latest:org.json.JSONObject?=null
    var stars:Set<Long>?=null
    fun bindActive(record:org.json.JSONObject?,recording:Boolean=true){
        val id=record?.optLong("id")?:0L
        val marked=stars?.contains(id)?:homeCache.favorite(id)
        homeCache.favorite(id,marked)
        active.bind(record,marked,recording)
    }
    database({store.stars()}){saved->
        stars=saved;latest?.let{bindActive(it)}
    }
    val dischargeUsage=if(homeDischargeOnly)dischargeUsagePanel(palette) else null
    val estimateRefresh=EstimateRefresh()
    val whRefresh=LiveWhRefresh()
    fun bindHome(packet:org.json.JSONObject){
        val s=packet.getJSONObject("status")
        val r=s.optJSONObject("reading")?:org.json.JSONObject()
        val connected=if(r.optBoolean("onlineKnown",true)&&!r.isNull("online"))r.optBoolean("online") else null
        val discharge=s.hasDischargeRecord
        dischargeUsage?.invoke(connected,s.optLong("normalSession"))
        showSummary(connected?:if(discharge)false else null)
        if(connected==true||!discharge){
            estimateRefresh.reset()
            whRefresh.reset()
            if(connected==true)bindCharge(LiveCharge(r))
            else{
                energy.update("—")
                screen.update("—")
            }
        }else{
            val knownCells=r.optInt("cellCount",s.optInt("cellCount"))>0
            val high=s.optBoolean("highDesignCapacity")
            val snapshot=packet.optLong("estimateAt",-1).takeIf{it>=0}
            val valid=knownCells&&connected==false&&r.optDouble("rm")>=0&&r.optDouble("voltage")>0
            val id=s.optLong("normalSession")
            val updateWh=whRefresh.due(android.os.SystemClock.elapsedRealtime(),id,if(valid)1 else 0,high)
            val updateRuntime=estimateRefresh.due(id,r.optLong("elapsed"),0,valid,high,snapshot)
            if(updateWh||updateRuntime){
                val estimate=DischargeEstimate(r,high,packet.optDouble("screenOnAvgPower"),valid)
                if(updateWh)bindEstimateEnergy(energy,estimate.wh)
                if(updateRuntime)bindEstimateRuntime(screen,estimate)
            }
        }
        val two=r.optInt("cellCount",s.optInt("cellCount"))==2
        val a=r.optDouble("cell1");val b=r.optDouble("cell2")
        val v=when{two&&a.isFinite()&&b.isFinite()->(a+b)/2;!two&&a.isFinite()->a;else->r.optDouble("voltage")}
        val ma=r.optDouble("displayCurrent",r.optDouble("current")*(if(two)2 else 1))
        val watts=abs(r.optDouble("power"))
        val state=HomePowerState.from(ma,connected,r.optBoolean("driverFull"))
        palette.update(connected==false || connected==null && state==HomePowerState.DISCHARGING)
        gauge.bind(r.optDouble("pct"),r.optDouble("rm"),state)
        val fill=if(state.mintBackground)charging else neutral
        if(overviewCard.background!==fill)overviewCard.background=fill
        val flowTone=when(state){
            HomePowerState.DISCHARGING->homeCoral
            HomePowerState.IDLE,HomePowerState.UNKNOWN->muted
            else->mint
        }
        flowIcons.forEach{it.tint(flowTone)}
        val numberTone=if(state.mintBackground)color(if(dark)"86DDBA" else "0B6754") else ink
        fun TextView.reading(value:Double,n:Int,unit:String,tone:Int=ink){
            measurement(if(value.isFinite())value.f(n)+" "+unit else "—",tone,unit)
        }
        if(abs(ma)>=1000)current.reading(abs(ma)/1000,2,"A",numberTone)
        else current.reading(abs(ma),0,"mA",numberTone)
        powerLabel.update(state.powerLabel)
        powerValue.reading(watts,if(watts>=100.0)1 else 2,"W",numberTone)
        voltage.reading(v/1000,2,"V")
        temperature.reading(r.optDouble("temp"),1,"℃")
        if(warning.isClickable){
            warning.setOnClickListener(null)
            warning.isClickable=false
            warning.isFocusable=false
            warning.stateListAnimator=null
        }
        warning.update(s.homeWarning())
        warning.visibility=if(warning.text.isEmpty())View.GONE else View.VISIBLE
        if(packet.has("activeRecord")||s.has("session")&&s.optLong("session")<=0&&s.optBoolean("recorderReady",true)){
            latest=packet.optJSONObject("activeRecord")
            bindActive(latest,s.optBoolean("recordingEnabled",true))
        }
    }
    homeCache.packet?.let(::bindHome)
    live={packet->
        homeCache.remember(packet)
        bindHome(packet)
    }
    if(dischargeUsage==null)usagePanel(true,palette)
}

private fun Front.dischargeUsagePanel(palette:HomePalette):(Boolean?,Long)->Unit{
    val total=text("—",29,ink,true)
    val hint=text("放电亮屏时长",12,muted)
    data class Day(val date:LocalDate,val zone:ZoneId,val hours:List<Long>,val known:Boolean,val coveredHours:Int){
        fun covered(hour:Int)=coveredHours and (1 shl hour)!=0
    }
    data class Session(val id:Long,val totalMs:Long?,val days:List<Day>,val end:Long=0)
    var current=Session(0,null,emptyList())
    var page=-1
    var pendingRender:Session?=null
    var pages=emptyList<BarPage>()
    val empty=BarPage(LongArray(24)){}
    lateinit var graph:Bars
    fun caption(hour:Int=-1){
        val day=current.days.getOrNull(page)
        val date=if(day!=null&&current.days.size>1)"${day.date.monthValue}/${day.date.dayOfMonth} · " else ""
        hint.update(when{
            day==null->"放电亮屏时长"
            !day.known->date+"暂无已确认数据"
            hour in day.hours.indices->date+hourLabel(hour)+" · "+if(day.covered(hour))rounded(day.hours[hour]) else "暂无已确认数据"
            else->date+"放电亮屏时长 · 长按小时查看应用"
        })
    }
    fun select(hour:Int){
        graph.picked=hour;graph.invalidate();caption(hour)
    }
    graph=Bars(this){if(current.days.getOrNull(page)?.known==true)select(it)}
    var selection=0
    graph.inspect=inspect@{hour->
        val session=current
        val day=session.days.getOrNull(page)?:return@inspect
        if(!day.known||pendingRender?.let{it.id!=session.id}==true)return@inspect
        select(hour)
        val ticket=++selection
        val unknown="该小时暂无已确认数据"
        if(day.hours[hour]==0L){
            hourPopup(graph,hour,emptyList(),if(day.covered(hour))"暂无统计" else unknown)
            return@inspect
        }
        val from=day.date.atTime(hour,0).atZone(day.zone).toInstant().toEpochMilli()
        val to=minOf(session.end,day.date.atStartOfDay().plusHours(hour+1L).atZone(day.zone).toInstant().toEpochMilli())
        if(to<=from){hourPopup(graph,hour,emptyList(),unknown);return@inspect}
        hourPopup(graph,hour,emptyList(),"正在读取…")
        val epoch=detailEpoch
        fun selected()=ticket==selection&&epoch==detailEpoch&&graph.detailOpen
        // Skip intermediate hours while scrubbing and ignore replies after dismissal.
        graph.postDelayed({
            if(!selected())return@postDelayed
            read({runCatching{api("hour_apps ${session.id} $from $to 1")}.getOrNull()}){result->
                if(!selected())return@read
                val labels=result?.optJSONObject("labels")
                val times=result?.optJSONObject("confirmedMs")
                val rows=times?.keys()?.asSequence()?.sortedByDescending{times.getLong(it)}?.map{pkg->
                    HourLine(labels?.optString(pkg,pkg)?:pkg,rounded(times.getLong(pkg)),pkg=pkg)
                }?.toList().orEmpty()
                hourPopup(graph,hour,rows,if(times==null)"读取失败" else unknown)
            }
        },60)
    }
    graph.dashboard=true
    palette.bind{graph.dischargeTint=it}
    graph.preview={dir->pages.getOrNull(page+dir)}
    graph.swipe={dir->
        val next=page+dir
        val plot=pages.getOrNull(next)
        if(plot==null)graph.bounce() else graph.turn(dir,plot){page=next;caption()}
    }
    fun show(value:Session){
        if(value==current)return
        val same=value.id==current.id&&value.id>0
        val previousDay=current.days.getOrNull(page)?.date
        val follow=page==current.days.lastIndex
        val previousHour=graph.picked
        current=value
        page=if(same&&!follow)value.days.indexOfFirst{it.date==previousDay}.takeIf{it>=0}?:value.days.lastIndex
            else value.days.lastIndex
        pages=value.days.map{BarPage(it.hours.toLongArray(),aggregateHours=true){}}
        total.text=styledUsageDuration(value.totalMs?.let(::rounded)?:"—")
        graph.show(pages.getOrNull(page)?:empty)
        if(same&&current.days.getOrNull(page)?.date==previousDay&&current.days.getOrNull(page)?.known==true)
            graph.picked=previousHour
        caption(graph.picked)
    }
    fun render(value:Session){
        if(graph.detailOpen&&value.id!=current.id)dismissUsage()
        if(graph.interacting)pendingRender=value else{pendingRender=null;show(value)}
    }
    graph.idle={pendingRender?.let{pendingRender=null;show(it)}}
    graph.show(empty)
    caption()
    body.card(0){
        setPadding(dp(16),dp(12),dp(16),dp(12))
        row{
            val icon=put(SummaryIcon(this@dischargeUsagePanel,SummaryMark.SCREEN,mint),18,18)
            palette.bind{blue->icon.tint(if(blue)homeBlue else mint)}
            put(Space(app),1,6)
            put(text("本次放电总亮屏时长",15,ink,true),-2,0,1f)
            put(homeLink(palette,"详情"){openUsage(LocalDate.now())},33,58)
        }
        space(3)
        row{put(total,38,0,1f)}
        put(graph,200,gap=6)
        row{put(hint,20,0,1f,gap=7)}
        (scroll as HomeScroll).graph=graph
    }
    var scope:Pair<Boolean?,Long>?=null
    var pending=false
    var due=0L
    return update@{online,session->
        val next=online to session
        if(scope!=next){
            scope=next;due=0
            // Do not show a different record while the new scope is being read.
            render(Session(0,null,emptyList()))
        }
        val now=android.os.SystemClock.elapsedRealtime()
        if(online==null||pending||now<due)return@update
        pending=true;due=now+30_000
        read({runCatching{api("home_discharge_usage")}.getOrNull()}){result->
            pending=false
            if(scope==next&&result==null)due=android.os.SystemClock.elapsedRealtime()+5_000
            if(scope==next&&result!=null){
                val id=result.optLong("recordId")
                val matching=id>0&&(online==true||id==session)
                val zone=runCatching{ZoneId.of(result.optString("zone"))}.getOrDefault(ZoneId.systemDefault())
                val rawDays=result.optJSONArray("days")
                val days=if(matching&&rawDays!=null)(0 until rawDays.length()).mapNotNull{index->
                    val day=rawDays.optJSONObject(index)?:return@mapNotNull null
                    val hours=day.optJSONArray("hours")?.takeIf{it.length()==24}?:return@mapNotNull null
                    val date=Instant.ofEpochMilli(day.getLong("start")).atZone(zone).toLocalDate()
                    Day(date,zone,List(24){hours.optLong(it).coerceAtLeast(0)},day.optBoolean("known"),day.optInt("coveredHours"))
                } else emptyList()
                val totalMs=result.optLong("totalMs",-1).takeIf{it>=0&&days.isNotEmpty()&&result.optBoolean("known")}
                if(result.optBoolean("settling"))due=android.os.SystemClock.elapsedRealtime()+2_000
                else if(!result.optBoolean("retryDeferred")&&(totalMs==null||result.optBoolean("usagePending")))
                    due=android.os.SystemClock.elapsedRealtime()+5_000
                render(Session(if(matching)id else 0,totalMs,days,result.optLong("settledEnd")))
            }
        }
    }
}

internal fun Design.rankColor(rank:Int)=(if(dark)darkRanks else lightRanks)[rank]
private val lightRanks=listOf("037FFB","A923FE","FE7702","CECECE").map(::color)
private val darkRanks=listOf("58A9FF","C477FF","FF9A44","777777").map(::color)
internal fun rounded(ms:Long):String {
    if(ms in 1..29999)return "不足1分"
    val m=(ms+30000)/60000
    return (if(m>=60)"${m/60}时" else "")+(if(m<60||m%60>0)"${m%60}分" else "")
}
private val usageDurationUnit=Regex("(?<=\\d)[时分]")
private fun Design.styledUsageDuration(value:String):CharSequence {
    val units=usageDurationUnit.findAll(value).toList()
    if(units.isEmpty())return value
    val formatted=android.text.SpannableStringBuilder()
    var start=0
    for(unit in units){
        val i=unit.range.first
        formatted.append(value,start,i).append('\u202F')
        val unitStart=formatted.length
        formatted.append(value[i])
        formatted.setSpan(RelativeSizeSpan(.54f),unitStart,unitStart+1,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        formatted.setSpan(ForegroundColorSpan(muted),unitStart,unitStart+1,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if(value.getOrNull(i+1)?.isDigit()==true)formatted.append('\u202F')
        start=i+1
    }
    return formatted.append(value,start,value.length)
}
internal fun Front.usagePage()=usagePanel(false)
private fun Front.usagePanel(home:Boolean,homePalette:HomePalette?=null){
    val zone=ZoneId.systemDefault()
    val state=route.usage?:if(home)UsageRoute(LocalDate.now(),0,null,"",true).also{route.usage=it} else return
    val p=state.period
    val pkg=state.pkg
    val homeButton=if(home)null else header.put(app.homeIconButton{tab(0)},38,38)
    fun updateHomeButton(day:LocalDate){
        homeButton?.visibility=if(p==0&&pkg==null&&day==LocalDate.now(zone))View.GONE else View.VISIBLE
    }
    val title=text("",if(p==0)15 else 14,ink,false).apply{setSingleLine();ellipsize=android.text.TextUtils.TruncateAt.END}
    val total=text("",when{home->29;p==0->24;else->28},ink,true)
    val sum=text("",14,muted)
    val days=text("",11,muted)
    val badge=text("",11,mint).apply{gravity=Gravity.CENTER;background=outline(tint,10,if(dark)hair else color("C2ECD9"))}
    val apps=box()
    val hint=text("",12,muted)
    var requestId=0
    var first=state.date
    lateinit var pager:BarPager<LocalDate,FrontStore.PeriodData>
    var info:FrontStore.PeriodData?=null
    val remove=buttonText(if(p==0)"删除当天数据" else "删除整周数据",11,danger).apply{gravity=Gravity.CENTER;visibility=View.GONE}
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
                HourLine(it.label,rounded(it.ms),ranks.indexOf(it.pkg),it.pkg)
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
    graph.dashboard=home
    graph.captions=listOf(title,badge,total,days,sum,hint,apps,remove)
    graph.inspect={i->
        if(p==0)inspect(i) else {
            val d=first.plusDays(i.toLong())
            if(d<=LocalDate.now(zone))openUsage(d,p-1,pkg,state.label)
        }
    }
    fun preparePage(start:LocalDate,data:FrontStore.PeriodData):BarPage{
        if(home)homeCache.rememberDay(zone,start,data)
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
                        val name=col.label(a.label,16,tone,true).apply{setSingleLine();ellipsize=android.text.TextUtils.TruncateAt.END}
                        bindAppName(name,a.pkg,a.label)
                        col.label((if(p==2)"日均 " else "")+rounded(a.ms),13,muted,gap=3)
                        if(p!=2){
                            row.put(text("›",21,muted),-2,-2)
                            row.press{openUsage(start,p,a.pkg,name.text.toString())}
                        }
                        put(row,64)
                    }
                    if(offset+30<visible.size){
                        val more=put(buttonText("加载更多",14,mint),44)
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
            if(pkg!=null)bindAppName(title,pkg,state.label)
            hint.update(when{home->"每日亮屏时长 · 长按小时查看应用";pkg!=null&&p==0->"左右滑动切页 · 当天应用时长";p==0->"左右滑动切页 · 长按小时查看应用";else->"左右滑动切页 · 短按查看，长按打开"})
            if(p==0){
                val duration=if(!u.cached)"—" else rounded(u.bars.sum())
                total.text=styledUsageDuration(duration)
                if(!u.cached)hint.update("尚无已缓存的使用数据")
            }else{
                val complete=data.complete
                total.text=styledUsageDuration(if(complete.isEmpty())"—" else rounded(complete.sumOf{u.bars[it]}/complete.size))
                days.update((if(complete.isEmpty())"" else complete.size.toString())+"日均")
                sum.update("总计 "+if(!u.cached)"—" else rounded(u.bars.sum()))
                data.known.minOrNull()?.let(::showDay)
            }
            if(!home&&pkg==null){
                remove.visibility=if(u.cached&&!current&&p!=2)View.VISIBLE else View.GONE
                remove.press{
                    if(!graph.interacting)confirm(if(n==7)"删除整周使用时间数据？" else "删除当天使用时间数据？",title.text.toString()){
                        homeCache.forgetDays(zone,start,end)
                        database({store.delete(zone,start,end)}){pager.reset(start)}
                    }
                }
                apps.removeAllViews()
                apps.put(pageApps)
            }
            if(!home&&apps.parent===body)contentReady()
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
        if(home)setPadding(dp(16),dp(12),dp(16),dp(12))
        else setPadding(px(16.86f),dp(17),px(16.86f),dp(16))
        row{
            if(home){
                val palette=checkNotNull(homePalette)
                palette.bind{graph.dischargeTint=it}
                val icon=put(SummaryIcon(this@usagePanel,SummaryMark.SCREEN,mint),18,18)
                palette.bind{blue->icon.tint(if(blue)homeBlue else mint)}
                put(Space(app),1,6)
                put(text("亮屏使用时长",15,ink,true),-2,0,1f)
                put(homeLink(palette,"详情"){openUsage(state.date)},33,58)
            }else{
                val grow=p==2||pkg!=null
                put(title,34,if(grow)0 else -2,if(grow)1f else 0f)
                put(Space(app),1,7);put(badge,20,40)
                if(grow)put(Space(app),1,8) else put(Space(app),1,0,1f)
                if(p==0||p==1&&pkg==null)put(action(if(p==0)"周视图" else "月视图",size=13){
                    openUsage(state.date,p+1,pkg,state.label)
                }.apply{background=outline(surface,9,hair);setPadding(0,0,0,0)},34,64)
            }
        }
        space(if(home)3 else 10)
        row{
            if(p==0)put(total,if(home)38 else 32,0,1f)
            else{
                val totals=put(box(),-2,0,1f)
                totals.row{put(total,36,-2);put(Space(app),1,5);put(days,-2,-2)}
                totals.put(sum,22,gap=4)
            }
        }
        graph.trackPanel(this)
        put(graph,when{home->200;p==0->166;p==1->234;else->219},gap=if(home)6 else 10)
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
    val initial=state.date.periodStart(p)
    pager.reset(initial,if(home)homeCache.day(zone,initial) else null)
}
