package cn.astriafr.acobattery

import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.view.View
import org.json.JSONObject
import kotlin.math.abs

internal val JSONObject.stateLabel get()=if(active)"记录中" else when(optString("reason")){
    "full_tail_confirmed"->"尾充完成";"plugged"->"接入充电";"unplugged"->"拔出充电"
    "backup_restored"->"恢复备份";"reboot"->"重启中断";"recording_stopped"->"记录停止";"fast_idle_timeout"->"息屏结束"
    "collector_restart"->"服务中断";"framework_restarted"->"服务重启";"module_stopped"->"模块停止"
    "app_uninstalled"->"卸载结束";"service_updated"->"后台更新";"fast_started"->"切换游戏"
    "cell_count_changed"->"电芯数量变更";else->"记录结束"
}

/** Fixed 70 dp history row, with the same battery delta diagram as the v3 list. */
internal class RecordTile(private val ui:Front,private var loading:Boolean=false):View(ui.app) {
    private val p=Paint(Paint.ANTI_ALIAS_FLAG).apply {strokeCap=Paint.Cap.ROUND;strokeJoin=Paint.Join.ROUND}
    private var key=0L
    private var accent=ui.mint
    private var wash=ui.tint
    private var type=""
    private var start="";private var finish="";private var diff="";private var mah=""
    private var title="暂无进行中的记录"
    private var time=""
    private var state="等待记录"
    private var displayWidth=0f
    private var star=false
    private val icon=Path()
    private var rise=0f
    private var live=false
    private var iconColor=ui.mint
    private var capacityColor=ui.muted
    private var record:JSONObject?=null
    private var inside=false
    init {
        background=ui.outline(ui.surface,14,ui.hair)
        press {
            val remove=inside&&ui.reveal===this
            ui.reveal?.hideDelete()
            val r=record
            if(remove&&r!=null){
                val msg=when{!r.active->"曲线和应用统计将删除，无法恢复"
                    r.kind=="game"->"当前游戏记录将删除，并关闭游戏性能统计。删除后无法恢复"
                    else->"当前记录将删除，并立即开始下一段记录。删除后无法恢复"}
                val id=key
                ui.confirm("删除记录？",msg){ui.write("delete $id"){ui.database({ui.store.forget(id)}){ui.reload()}}}
            }else if(key>0)ui.open(Page.DETAIL,key,preview=r)
        }
        if(ui.route.page==Page.RECORDS)setOnLongClickListener {
            ui.reveal?.hideDelete();ui.reveal=this;invalidate();true
        }
    }
    fun hideDelete(){if(ui.reveal===this){ui.reveal=null;invalidate()}}
    override fun onTouchEvent(e:android.view.MotionEvent):Boolean{
        if(e.actionMasked==0)inside=e.x/ui.unit in 71f..184f && e.y/ui.unit in 13f..58f
        return super.onTouchEvent(e)
    }
    fun bind(r:JSONObject?,favorite:Boolean=false,recording:Boolean=true) {
        loading=false
        record=r
        key=r?.optLong("id")?:0L
        star=favorite
        val next=if(r==null)"" else if(r.optDouble("fast_seconds")>0)"game" else r.optString("kind")
        val active=r?.active==true
        if(type!=next||live!=active){
            type=next;live=active
            val game=type=="game"
            val red=type=="discharge"
            fun shade(a:String,b:String)=color(if(ui.dark)b else a)
            iconColor=if(game)shade("528AB8","93BFE4") else if(red)shade("BD625C","EBA19B") else shade("19866F","83CDB0")
            accent=if(red)ui.danger else ui.mint
            wash=if(game)shade("EDF4FC","142535") else if(red)shade("FFF1ED","291A18") else shade("EDF8F3","10251C")
            val bg=if(game)shade("F8FBFF","090E14") else if(red)shade("FFFAFA","100B0B") else shade("F9FDFB","080E0B")
            val border=if(game)shade("C7DFF6","315773") else if(!live||ui.route.page==Page.HOME)ui.hair else if(red)shade("D69B95","75433D") else shade("9DCDBB","3E6D59")
            background=GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,intArrayOf(bg,ui.surface,ui.surface)).apply {
                setStroke(ui.unit.toInt(),border);cornerRadius=ui.unit*14
            }
        }
        if(r==null){
            title="暂无进行中的记录";time="";state=if(recording)"等待记录" else "记录停止"
        }else{
            title=r.optLong("start_wall").stamp("MM/dd HH:mm")
            time=duration(r.elapsed);state=r.stateLabel
            start=r.num("pct_start",0,"%");finish=r.num("pct_end",0,"%")
            val change=r.optDouble("pct_end")-r.optDouble("pct_start")
            diff=abs(change).f()
            rise=if(change.isFinite())(kotlin.math.sign(change)*6*kotlin.math.sqrt(minOf(abs(change),100.0)/100)).toFloat() else 0f
            accent=when{change>0->ui.mint;change<0->ui.danger;type=="charge"->ui.mint;else->ui.danger}
            val delta=r.optDouble("rm_end")-r.optDouble("rm_start")
            val plus=delta>0||delta==0.0&&type!="discharge"
            mah=if(!delta.isFinite())"—" else (if(plus)"+" else "−")+String.format(java.util.Locale.US,"%,d",abs(delta).toLong())
            capacityColor=when{delta>0->ui.mint;delta<0->ui.danger;else->ui.muted}
        }
        p.textSize=11f
        displayWidth=p.measureText(time)+p.measureText(state)+if(live)14 else 6
        contentDescription="$title $start $finish $time $state"
        invalidate()
    }
    override fun onDraw(c:Canvas){
        c.save();c.scale(ui.unit,ui.unit)
        val w=width/ui.unit
        val middle=height/ui.unit/2
        val inset=12.86f
        if(loading){
            p.style=Paint.Style.FILL;p.color=ui.hair
            c.drawRoundRect(inset,middle-20,inset+40,middle+20,13f,13f,p)
            c.drawRoundRect(76f,middle-4,174f,middle+4,4f,4f,p)
            c.drawRoundRect(202f,middle-14,w-30,middle-4,5f,5f,p)
            c.drawRoundRect(202f,middle+5,w-49,middle+14,5f,5f,p)
            c.restore()
            return
        }
        p.style=Paint.Style.FILL;p.color=wash
        c.drawRoundRect(inset,middle-20.4f,inset+40.8f,middle+20.4f,13.2f,13.2f,p)
        p.style=Paint.Style.STROKE;p.color=iconColor;p.strokeWidth=1.5f
        c.save();c.translate(inset+6,middle-14.4f);c.scale(1.2f,1.2f)
        when(type){
            ""->c.drawLine(3f,12f,21f,12f,p)
            "game"->{
                icon.rewind();icon.moveTo(7.5f,6f);icon.rLineTo(9f,0f)
                icon.rCubicTo(2f,0f,3.25f,1.35f,3.72f,3.28f);icon.rLineTo(1.16f,5.11f)
                icon.rCubicTo(.57f,2.52f,-2.18f,4.16f,-3.88f,2.54f);icon.rLineTo(-2.17f,-2.06f)
                icon.lineTo(8.67f,14.87f);icon.lineTo(6.5f,16.93f);icon.rCubicTo(-1.7f,1.62f,-4.45f,-.02f,-3.88f,-2.54f)
                icon.rLineTo(1.16f,-5.11f);icon.cubicTo(4.25f,7.35f,5.5f,6f,7.5f,6f);c.drawPath(icon,p)
                c.drawLine(7.3f,8.8f,7.3f,13f,p);c.drawLine(5.2f,10.9f,9.4f,10.9f,p)
                p.style=Paint.Style.FILL;c.drawCircle(16.2f,9.8f,1f,p);c.drawCircle(18.1f,11.9f,1f,p)
            }
            else->{
                c.drawRoundRect(6.5f,4.5f,17.5f,20.5f,2.8f,2.8f,p);p.strokeWidth=1.8f;c.drawLine(10f,2f,14f,2f,p)
                if(type=="charge"){
                    p.style=Paint.Style.FILL;icon.rewind();icon.moveTo(12.9f,7.4f);icon.rLineTo(-3.8f,5.4f)
                    icon.rLineTo(2.8f,0f);icon.rLineTo(-.8f,4.6f);icon.rLineTo(4f,-6f);icon.rLineTo(-2.8f,0f);icon.close();c.drawPath(icon,p)
                }else{
                    p.strokeWidth=1.6f;c.drawLine(12f,8.4f,12f,15.7f,p);c.drawLine(9.4f,13.1f,12f,15.7f,p);c.drawLine(14.6f,13.1f,12f,15.7f,p)
                }
            }
        }
        c.restore();p.style=Paint.Style.FILL
        fun draw(t:String,x:Float,y:Float,size:Float,shade:Int,align:Paint.Align=Paint.Align.CENTER){
            p.textAlign=align;p.textSize=size;p.color=shade;c.drawText(t,x,y,p)
        }
        c.save();c.translate(71.66f,middle-22f)
        if(ui.reveal===this){
            p.color=wash;c.drawRoundRect(0f,0f,112f,44f,8f,8f,p);draw("删除",56f,26f,12f,ui.danger)
        }else if(key==0L)draw("—",10f,18f,22f,ui.ink)
        else{
            p.style=Paint.Style.STROKE;p.color=accent;p.alpha=97;p.strokeWidth=1.8f
            icon.rewind();icon.moveTo(7f,24+rise);icon.cubicTo(42f,24+rise,70f,24-rise,105f,24-rise);c.drawPath(icon,p)
            p.color=accent;p.alpha=180;p.strokeWidth=1.4f;c.drawCircle(7f,24+rise,2.5f,p)
            p.style=Paint.Style.FILL;p.color=ui.surface;c.drawCircle(7f,24+rise,1.8f,p)
            p.color=accent;c.drawCircle(105f,24-rise,3f,p)
            draw(diff,50.5f,18f,22f,accent)
            if(diff!="—")draw("%",51.5f+p.measureText(diff)/2,18f,10f,accent,Paint.Align.LEFT)
            draw(start,2f,43f,10f,ui.ink,Paint.Align.LEFT);draw(mah,56f,43f,9f,capacityColor);draw(finish,110f,43f,10f,ui.ink,Paint.Align.RIGHT)
        }
        c.restore()
        val left=201.66f
        draw(title,left,middle-5.5f,13f,if(ui.dark||key==0L)ui.ink else Color.BLACK,Paint.Align.LEFT)
        if(star)ui.drawFavorite(c,p,w-37.5f,middle-17f,13f,true,false)
        val size=minOf(11f,(w-left-17f)*11f/displayWidth)
        draw(time,left,middle+14f,size,if(ui.dark)ui.muted else color("7D8996"),Paint.Align.LEFT)
        val x=if(time.isEmpty())left else left+p.measureText(time)+6
        if(live){p.color=wash;c.drawRoundRect(x,middle+2.5f,x+p.measureText(state)+8,middle+17.5f,4f,4f,p)}
        draw(state,x+if(live)4 else 0,middle+14f,size,if(live)iconColor else ui.muted,Paint.Align.LEFT)
        c.restore()
    }
}
