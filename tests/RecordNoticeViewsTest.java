package cn.astriafr.acobattery;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.os.Bundle;
import android.text.Layout;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.RemoteViews;
import android.widget.TextView;

/** Run on the UI thread with the application's compiled resources. No notifications are posted. */
public final class RecordNoticeViewsTest {
    private static void check(boolean ok,String message){
        if(!ok)throw new AssertionError(message);
    }

    private static void fits(View view){
        if(view.getVisibility()!=View.VISIBLE)return;
        if(view instanceof TextView){
            TextView text=(TextView)view;
            Layout layout=text.getLayout();
            int width=text.getWidth()-text.getTotalPaddingLeft()-text.getTotalPaddingRight();
            // RemoteViews autosizing can differ from an unconstrained desired-width estimate.
            // Verify the actual layout's line, content and truncation rather than a second font measurement.
            check(layout!=null&&layout.getLineCount()==1&&layout.getEllipsisCount(0)==0
                &&layout.getLineEnd(0)==text.length()&&layout.getHeight()<=text.getHeight(),
                "Clipped reading: "+text.getText()+" in "+width+"px");
        }else if(view instanceof ViewGroup){
            ViewGroup group=(ViewGroup)view;
            for(int i=0;i<group.getChildCount();i++){
                View child=group.getChildAt(i);
                if(child.getVisibility()==View.GONE)continue;
                check(child.getLeft()>=0&&child.getRight()<=group.getWidth()
                    &&child.getTop()>=0&&child.getBottom()<=group.getHeight(),"Outside notification bounds");
                fits(child);
            }
        }
    }

    private static String reading(View view,int id){
        TextView text=view.findViewById(id);
        return text.getText().toString();
    }

    private static int left(ViewGroup root,int id){
        Rect bounds=new Rect();
        root.offsetDescendantRectToMyCoords(root.findViewById(id),bounds);
        return bounds.left;
    }

    private static float lineCenter(ViewGroup root,int id){
        TextView text=root.findViewById(id);
        Layout layout=text.getLayout();
        return left(root,id)+text.getTotalPaddingLeft()+(layout.getLineLeft(0)+layout.getLineRight(0))/2f;
    }

    private static float lineEnd(ViewGroup root,int id){
        TextView text=root.findViewById(id);
        Rect bounds=new Rect();
        root.offsetDescendantRectToMyCoords(text,bounds);
        return bounds.left+text.getCompoundPaddingLeft()+text.getLayout().getLineRight(0);
    }

    private static void exercise(Context context,boolean expanded){
        Bundle sample=new Bundle();
        sample.putString("rm","4506");
        sample.putString("pct","81");
        sample.putString("percentChange","-19");
        sample.putString("wh","17.0");
        sample.putString("voltage","4.24");
        sample.putString("temp","29.9");
        sample.putLong("elapsed",29880000);
        float density=context.getResources().getDisplayMetrics().density;
        View view=null;
        for(int step:new int[]{0,1,2,3,1}){
            if(step==1){
                sample.putBoolean("charging",false);
                sample.putString("voltage","4.24");
                sample.putString("pct","81");
                sample.putString("percentChange","-19");
                sample.putLong("elapsed",29880000);
                sample.putString("watts","1.45");
                sample.putLong("minutes",663);
            }else if(step==2){
                sample.putBoolean("charging",true);
                sample.putBoolean("dualCell",true);
                sample.putString("cell1Mv","3742");
                sample.putString("cell2Mv","3749");
                sample.putString("voltage","3.7455");
                sample.putString("pct","100");
                sample.putString("current","11890");
                sample.putString("watts","50.4136");
                sample.putString("protocol","SUPERVOOC");
                sample.putLong("handshakeMw",120000);
                sample.putString("percentChange","31");
                sample.putLong("elapsed",1486000);
            }else if(step==3){
                sample.putBoolean("dualCell",false);
                sample.remove("cell1Mv");
                sample.remove("cell2Mv");
                sample.putString("voltage","4.243");
                sample.putString("current","-950");
                sample.putString("watts","NaN");
                sample.remove("protocol");
                sample.remove("handshakeMw");
                sample.remove("percentChange");
                sample.remove("pct");
            }
            sample.putString("wh",step==0?"1.26":"17.0");
            RecordNoticeViews data=new RecordNoticeViews(context.getPackageName(),sample);
            RemoteViews update=expanded?data.expanded:data.compact;
            if(view==null)view=update.apply(context,new FrameLayout(context));
            else update.reapply(context,view);
            for(int dp:new int[]{260,184,144,216}){
                int width=Math.round(dp*density),height=Math.round((expanded?252:dp==144?40:48)*density);
                view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.AT_MOST));
                view.layout(0,0,width,view.getMeasuredHeight());
                fits(view);
                ViewGroup root=(ViewGroup)view;
                if(expanded){
                    int middle=left(root,R.id.notice_top_middle);
                    check(Math.abs(middle-(width*.38f-(step>=2?0:3*density)))<=2
                        &&middle==left(root,R.id.notice_bottom_middle),"Expanded middle column");
                    check(Math.abs(left(root,R.id.notice_time)-width*.67f)<=2,"Expanded third column moved");
                }else if(step>=2){
                    check(view.findViewById(R.id.notice_charge_grid).getVisibility()==View.VISIBLE
                        &&view.findViewById(R.id.notice_discharge_grid).getVisibility()==View.GONE,"Compact charge");
                    int gridWidth=view.findViewById(R.id.notice_charge_grid).getWidth();
                    check(Math.abs(left(root,R.id.notice_charge_temperature)-gridWidth*.42f)<=2
                        &&Math.abs(left(root,R.id.notice_charge_protocol)-gridWidth*.63f)<=2,
                        "Compact charge column positions");
                    check(left(root,R.id.notice_charge_capacity)==left(root,R.id.notice_charge_voltage)
                        &&left(root,R.id.notice_charge_temperature)==left(root,R.id.notice_charge_current)
                        &&Math.abs(lineEnd(root,R.id.notice_charge_protocol)-lineEnd(root,R.id.notice_charge_power))<=1,
                        "Charge column alignment");
                    check(view.getMeasuredHeight()<=36*density+1,"Charge row spacing");
                    if(dp==260)check(((TextView)view.findViewById(R.id.notice_charge_capacity)).getTextSize()>12*density,
                        "Wide charge font too small");
                }else{
                    check(view.findViewById(R.id.notice_discharge_grid).getVisibility()==View.VISIBLE
                        &&view.findViewById(R.id.notice_charge_grid).getVisibility()==View.GONE,"Compact discharge");
                    int gridWidth=view.findViewById(R.id.notice_discharge_grid).getWidth();
                    check(Math.abs(lineCenter(root,R.id.notice_electrical)-lineCenter(root,R.id.notice_voltage))<=1,
                        "Discharge energy and voltage centers");
                    check(Math.abs(left(root,R.id.notice_electrical)-(gridWidth*.49f-3*density))<=2
                        &&Math.abs(left(root,R.id.notice_voltage)-(gridWidth*.49f-3*density))<=2
                        &&Math.abs(left(root,R.id.notice_time)-gridWidth*.73f)<=2
                        &&Math.abs(left(root,R.id.notice_temperature)-gridWidth*.73f)<=2,
                        "Compact discharge column positions");
                    float end=lineEnd(root,R.id.notice_time);
                    check(Math.abs(end-lineEnd(root,R.id.notice_temperature))<=1,"Uneven right edge");
                    if(dp==260)check(end<width-1,"Reading touches the wide panel edge");
                }
            }
            String time=reading(view,R.id.notice_time);
            String power=reading(view,!expanded?R.id.notice_power:step>=2?R.id.notice_bottom_end:R.id.notice_bottom_start);
            String electrical=reading(view,!expanded?R.id.notice_electrical:step>=2?R.id.notice_bottom_middle:R.id.notice_top_middle);
            check((step<2?"-19% 8时18分":step==2?"+31% 24m46s":"24m46s").equals(data.subText),"Notification header");
            ProgressBar bar=view.findViewById(R.id.notice_level);
            if(!expanded)check(bar==null&&view.findViewById(R.id.notice_state)==null,"Compact header");
            else if(step==3)check(bar.getVisibility()!=View.VISIBLE&&reading(view,R.id.notice_percent).equals("—"),"Stale level");
            else{
                int level=step==2?100:81;
                check(bar.getVisibility()==View.VISIBLE&&bar.getProgress()==level
                    &&reading(view,R.id.notice_percent).equals(level+"%"),"Expanded level");
            }
            if(step<2)check(electrical.equals(step==0?"1.3\u2009Wh":"17.0\u2009Wh"),"Discharge Wh precision");
            if(step==0)check(time.contains("-时-分")&&power.contains("--W"),"Initial estimate");
            if(step==1){
                check(time.equals(expanded?"11时03分":"11时3分")&&power.contains("1.45"),"Discharge update");
                if(!expanded)check(reading(view,R.id.notice_capacity).startsWith("剩余 ")
                    &&power.equals("最近平均 1.45W"),"Compact discharge labels");
            }
            if(step>=2&&!expanded){
                check(reading(view,R.id.notice_charge_capacity).startsWith("4506")
                    &&reading(view,R.id.notice_charge_temperature).contains("29.9"),"Charge readings");
                check(reading(view,R.id.notice_charge_protocol).equals(step==2?"SVOOC120W":"—")
                    &&view.findViewById(R.id.notice_charge_protocol).getContentDescription().toString()
                        .equals(step==2?"充电协议 SVOOC 120W":"充电协议 —"),"Compact protocol");
                check(reading(view,R.id.notice_charge_voltage).equals(step==2?"3.74/3.75V":"当前4.243\u2009V"),
                    "Compact cell voltage");
                power=reading(view,R.id.notice_charge_power);
                electrical=reading(view,R.id.notice_charge_current);
            }
            if(expanded){
                check(view.findViewById(R.id.notice_time_field).getVisibility()==View.VISIBLE,"Hidden third field");
                check(reading(view,R.id.notice_time_label).equals(step>=2?"充电协议":"预计续航"),"Third label");
                check(reading(view,R.id.notice_top_middle_label).equals(step>=2?"电池温度":"剩余能量")
                    &&reading(view,R.id.notice_bottom_start_label).equals(step>=2?"电压":"最近平均功率")
                    &&reading(view,R.id.notice_bottom_middle_label).equals(step>=2?"充电电流":"电压")
                    &&reading(view,R.id.notice_bottom_end_label).equals(step>=2?"充电功率":"电池温度"),"Expanded order");
                check(reading(view,step>=2?R.id.notice_top_middle:R.id.notice_bottom_end).contains("29.9")
                    &&reading(view,step>=2?R.id.notice_bottom_start:R.id.notice_bottom_middle)
                        .equals(step==2?"3.742/3.749V":step==3?"4.243\u2009V":"4.24\u2009V"),"Temperature and voltage");
                if(step>=2)check(time.equals(step==2?"SVOOC 120W":"—"),"Missing or stale charge protocol");
            }
            if(step==2)check(electrical.contains("11.89")&&electrical.endsWith("A")
                &&power.contains("50.4"),"Charge update");
            if(step==3)check(electrical.contains("-950")&&electrical.endsWith("mA")&&power.contains("--W"),"Stale readings");
        }
    }

    public static void run(Context app){
        check(RecordNoticeViews.cellPair(3721,3732,3.7265,false).equals("3.72/3.73V"),"Compact precision");
        check(RecordNoticeViews.cellPair(Double.NaN,3732,3.7265,true).equals("—/3.732V"),"Missing first cell");
        check(RecordNoticeViews.cellPair(3732,Double.NaN,3.7265,false).equals("3.73/—V"),"Missing second cell");
        check(RecordNoticeViews.cellPair(Double.NaN,Double.NaN,3.724,true).equals("3.724\u2009V"),"Average fallback");
        check("-23% 9时7分".equals(RecordNoticeViews.header(false,32820000,"-23%")),"Single-digit minutes");
        check("+1% 1m03s".equals(RecordNoticeViews.header(true,63000,"+1%")),"Single-digit seconds");
        for(float scale:new float[]{.85f,1f,1.5f,2f}){
            Configuration config=new Configuration(app.getResources().getConfiguration());
            config.fontScale=scale;
            Context context=app.createConfigurationContext(config);
            exercise(context,false);
            exercise(context,true);
        }
    }
}
