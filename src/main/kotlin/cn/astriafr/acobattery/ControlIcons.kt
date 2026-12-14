package cn.astriafr.acobattery

import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.view.View

/** Use the same 24-unit paths as the original record header and settings link. */
// M20.3 15.1 A8.6 8.6 0 0 1 8.9 3.7 A8.7 8.7 0 1 0 20.3 15.1 Z
internal val moonPath=Path().apply{
    arcTo(8.11896f,-1.31896f,25.31896f,15.88104f,65.3925f,139.215f,true)
    arcTo(3.58591f,3.01409f,20.98591f,20.41409f,-112.90382f,-224.19236f,false)
    close()
}
private val favoritePath=Path().apply{
    moveTo(12f,3.4f);lineTo(14.66f,8.79f);lineTo(20.61f,9.65f);lineTo(16.31f,13.85f)
    lineTo(17.32f,19.78f);lineTo(12f,16.98f);lineTo(6.68f,19.78f);lineTo(7.69f,13.85f)
    lineTo(3.39f,9.65f);lineTo(9.34f,8.79f);close()
}
private val linkPath=Path().apply{
    moveTo(13f,5f);lineTo(19f,5f);lineTo(19f,11f);moveTo(19f,5f);lineTo(10f,14f)
    moveTo(19f,14f);lineTo(19f,18f);quadTo(19f,19f,18f,19f);lineTo(6f,19f)
    quadTo(5f,19f,5f,18f);lineTo(5f,6f);quadTo(5f,5f,6f,5f);lineTo(10f,5f)
}
private val checkPath=Path().apply{
    moveTo(2.5f,6.6f);lineTo(5.3f,9.35f);lineTo(10.55f,3.3f)
}
private fun iconPen()=Paint(Paint.ANTI_ALIAS_FLAG).apply{
    strokeCap=Paint.Cap.ROUND;strokeJoin=Paint.Join.ROUND;style=Paint.Style.STROKE
}
private val Design.gold get()=color(if(dark)"F0BE52" else "D99316")
internal fun Design.drawFavorite(c:Canvas,p:Paint,x:Float,y:Float,size:Float,marked:Boolean,outline:Boolean){
    c.save();c.translate(x,y);c.scale(size/24,size/24)
    p.color=if(marked)gold else muted;p.strokeWidth=1.7f;p.strokeJoin=Paint.Join.ROUND
    p.style=when{!marked->Paint.Style.STROKE;outline->Paint.Style.FILL_AND_STROKE;else->Paint.Style.FILL}
    c.drawPath(favoritePath,p);c.restore()
}

internal class FavoriteIcon(private val ui:Design,private val filter:Boolean=false):View(ui.app){
    private val pen=iconPen()
    fun bind(marked:Boolean){
        isSelected=marked
        if(filter){
            val shades=when{
                ui.dark&&marked->listOf("2B220F","1B160B","785D22")
                ui.dark->listOf("101E16","0B130F","2A4133")
                marked->listOf("FFF8E6","FFFDF7","E8C97A")
                else->listOf("EDF7F0","FBFDFB","D6E6DC")
            }
            background=GradientDrawable(GradientDrawable.Orientation.TL_BR,intArrayOf(color(shades[0]),color(shades[1]))).apply{
                cornerRadius=ui.dp(12).toFloat();setStroke(ui.dp(1),color(shades[2]))
            }
        }
        invalidate()
    }
    override fun onDraw(c:Canvas){
        val size=ui.unit*if(filter)19 else 18
        ui.drawFavorite(c,pen,(width-size)/2,(height-size)/2,size,isSelected,true)
    }
}
internal class InfoIcon(ui:Design):View(ui.app){
    private val ring=iconPen().apply{
        color=if(ui.dark)color("35503C") else color("BDC9D6")
        strokeWidth=.85f
    }
    private val glyph=Paint(Paint.ANTI_ALIAS_FLAG).apply{
        typeface=Typeface.create("serif",Typeface.BOLD_ITALIC)
        textSize=12.6f;textAlign=Paint.Align.CENTER;color=if(ui.dark)color("ADC2B3") else ui.muted
    }
    override fun onDraw(c:Canvas){
        c.save();c.scale(width/13.2f,height/13.2f)
        c.drawCircle(6.6f,6.6f,6.1f,ring)
        c.drawText("i",6.5f,11.15f,glyph)
        c.restore()
    }
}
internal class LinkIcon(ui:Design,tone:Int):View(ui.app){
    private val pen=iconPen().apply{color=tone;strokeWidth=1.8f}
    override fun onDraw(c:Canvas){
        c.save();c.scale(width/24f,height/24f);c.drawPath(linkPath,pen);c.restore()
    }
}
internal class CheckIcon(private val ui:Design):View(ui.app){
    private val pen=iconPen()
    private var tone=ui.mint
    fun bind(checked:Boolean,accent:Int){
        isSelected=checked;tone=accent;invalidate()
    }
    override fun onDraw(c:Canvas){
        c.save();c.scale(width/13f,height/13f)
        pen.color=if(isSelected)tone else ui.surface;pen.style=Paint.Style.FILL
        c.drawRoundRect(0f,0f,13f,13f,2f,2f,pen)
        pen.style=Paint.Style.STROKE
        if(isSelected){
            pen.color=if(Color.luminance(tone)>.47f)Color.BLACK else Color.WHITE
            pen.strokeWidth=1.95f;c.drawPath(checkPath,pen)
        }else{
            pen.color=if(ui.dark)ui.muted else color("858585");pen.strokeWidth=1f
            c.drawRoundRect(.5f,.5f,12.5f,12.5f,1.6f,1.6f,pen)
        }
        c.restore()
    }
}
