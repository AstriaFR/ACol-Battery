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
            if(text.getId()==R.id.notice_charge_line){
                check(layout!=null&&layout.getLineCount()<=2&&layout.getHeight()<=text.getHeight(),"Charge line height");
                check(layout.getLineEnd(layout.getLineCount()-1)==text.length(),"Missing reading");
                for(int i=0;i<layout.getLineCount();i++)
                    check(layout.getLineMax(i)<=width+1&&layout.getEllipsisCount(i)==0,"Charge line overflow");
                return;
            }
            check(layout!=null&&layout.getLineCount()==1&&layout.getEllipsisCount(0)==0
                &&layout.getLineEnd(0)==text.length()&&layout.getHeight()<=text.getHeight()
                &&Layout.getDesiredWidth(text.getText(),text.getPaint())<=width+1,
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
        for(int step=0;step<4;step++){
            if(step==1){
                sample.putString("watts","1.45");
                sample.putLong("minutes",663);
            }else if(step==2){
                sample.putBoolean("charging",true);
                sample.putString("pct","100");
                sample.putString("current","11890");
                sample.putString("watts","50.4136");
                sample.putString("percentChange","31");
                sample.putLong("elapsed",1486000);
            }else if(step==3){
                sample.putString("current","-950");
                sample.putString("watts","NaN");
                sample.remove("percentChange");
                sample.remove("pct");
            }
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
                if(!expanded&&step>=2){
                    TextView line=view.findViewById(R.id.notice_charge_line);
                    check(line.getVisibility()==View.VISIBLE&&!line.getText().toString().contains("%"),"Compact charge");
                    if(dp==260)check(line.getLineCount()==1,"Wide charge line");
                    if(dp==144&&step==2)check(line.getLineCount()==2,"Narrow charge line");
                }else if(!expanded){
                    ViewGroup root=(ViewGroup)view;
                    float end=lineEnd(root,R.id.notice_time);
                    check(Math.abs(end-lineEnd(root,R.id.notice_temperature))<=1,"Uneven right edge");
                    if(dp==260)check(end<width-1,"Reading touches the wide panel edge");
                }
            }
            String time=reading(view,R.id.notice_time),power=reading(view,R.id.notice_power);
            String electrical=reading(view,R.id.notice_electrical);
            check((step<2?"-19% 8时18分":step==2?"+31% 24m46s":"24m46s").equals(data.subText),"Notification header");
            ProgressBar bar=view.findViewById(R.id.notice_level);
            if(!expanded)check(bar==null&&view.findViewById(R.id.notice_state)==null,"Compact header");
            else if(step==3)check(bar.getVisibility()!=View.VISIBLE&&reading(view,R.id.notice_percent).equals("—"),"Stale level");
            else{
                int level=step==2?100:81;
                check(bar.getVisibility()==View.VISIBLE&&bar.getProgress()==level
                    &&reading(view,R.id.notice_percent).equals(level+"%"),"Expanded level");
            }
            if(step==0)check(time.contains("-时-分")&&power.contains("--W"),"Initial estimate");
            if(step==1){
                check(time.equals(expanded?"11时03分":"11时3分")&&power.contains("1.45"),"Discharge update");
                if(!expanded)check(reading(view,R.id.notice_capacity).startsWith("剩余 ")
                    &&power.equals("最近平均 1.45W"),"Compact discharge labels");
            }
            if(step>=2&&!expanded){
                String line=reading(view,R.id.notice_charge_line);
                check(line.contains("4506")&&line.contains("4.24")&&line.contains("29.9"),"Charge readings");
                check(step==2?line.contains("11.89")&&line.contains("50.4"):line.contains("-950")&&line.contains("--W"),"Charge update");
                continue;
            }
            if(step>=2)check(view.findViewById(R.id.notice_time_field).getVisibility()==View.GONE,"Duplicate delta");
            if(step==2)check(electrical.contains("11.89")&&electrical.endsWith("A")
                &&power.contains("50.4"),"Charge update");
            if(step==3)check(electrical.contains("-950")&&electrical.endsWith("mA")&&power.contains("--W"),"Stale readings");
        }
    }

    public static void run(Context app){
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
