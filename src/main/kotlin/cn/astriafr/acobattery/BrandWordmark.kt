package cn.astriafr.acobattery

import android.content.Context
import android.graphics.Canvas
import android.view.View
import kotlin.math.roundToInt

/** The launcher A and the custom Col 电池 paths share an optical baseline. */
internal class BrandWordmark(context:Context,dark:Boolean,private val maxScale:Float):View(context){
    private val mark=requireNotNull(context.getDrawable(R.drawable.acol_mark))
    private val tail=requireNotNull(context.getDrawable(R.drawable.acol_wordmark_tail)).mutate()
    init{
        contentDescription="ACol 电池"
        if(dark)tail.setTint(color("D8F8EA"))
    }
    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int){
        val scale=minOf(maxScale,w/154f,h/32f)
        val top=(h-32*scale)/2
        // The 108-unit adaptive icon has a transparent safe zone around its 51 × 43 mark.
        fun x(n:Int)=(scale*n).roundToInt()
        fun y(n:Int)=(top+scale*n).roundToInt()
        mark.setBounds(x(-16),y(-15),x(48),y(49))
        tail.setBounds(x(33),y(0),x(154),y(32))
    }
    override fun onDraw(canvas:Canvas){
        mark.draw(canvas)
        tail.draw(canvas)
    }
}
