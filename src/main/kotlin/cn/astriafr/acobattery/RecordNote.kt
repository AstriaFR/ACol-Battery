package cn.astriafr.acobattery

import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Space

internal class RecordNote(val view:LinearLayout,val bind:(String)->Unit)

internal fun Front.recordNote(id:Long):RecordNote {
    val bar=box(true).apply{
        background=round(if(dark)tint else color("F2F8F6"),10)
        setPadding(dp(10),0,dp(10),0)
        minimumHeight=dp(36)
        visibility=View.INVISIBLE
    }
    bar.put(text("备注",12,mint,true),w=LinearLayout.LayoutParams.WRAP_CONTENT)
    val preview=bar.put(text("",12,ink).apply{
        setSingleLine()
        ellipsize=TextUtils.TruncateAt.END
        setPadding(dp(10),0,dp(8),0)
    },-2,0,1f)
    val edit=bar.put(buttonText("编辑",11,mint,true),-2,-2)
    var value=""
    fun bind(note:String){
        value=note
        preview.text=note.ifEmpty{"点击添加备注"}
        preview.setTextColor(if(note.isEmpty())muted else ink)
        edit.visibility=if(note.isEmpty())View.GONE else View.VISIBLE
        bar.visibility=View.VISIBLE
    }
    bar.press{
        val card=box().apply{setPadding(dp(18),dp(18),dp(18),dp(16))}
        val dialog=modal(card)
        card.label("记录备注",16,ink,true)
        val input=card.put(EditText(app).apply{
            inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            gravity=Gravity.TOP or Gravity.START
            background=outline(paper,10,hair)
            setPadding(dp(12),dp(10),dp(12),dp(10))
            cssSize(14f)
            setTextColor(ink)
            setHintTextColor(muted)
            hint="输入备注"
            setText(value)
            setSelection(length())
        },108,-1,1f,12)
        card.space(14)
        card.row{
            put(action("取消"){dialog.dismiss()},38,68)
            put(Space(app),1,0,1f)
            put(action("保存",true){
                val note=input.text.toString().trim()
                database({runCatching{store.saveNote(id,note)}}){result->
                    result.onSuccess{bind(note);dialog.dismiss()}.onFailure{message(it.message?:"备注保存失败，请重试")}
                }
            },38,74)
        }
        input.requestFocus()
        // The modal already applies IME insets. Avoid a second window resize or pan.
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        dialog.show()
    }
    return RecordNote(bar,::bind)
}
