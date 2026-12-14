package cn.astriafr.acobattery;

import android.os.Bundle;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.RelativeSizeSpan;
import android.view.View;
import android.widget.RemoteViews;
import java.util.Locale;

/** Two presentations of the same committed sample. SystemUI measures each cell at display time. */
final class RecordNoticeViews {
    final RemoteViews compact,expanded;
    final String subText,text;

    RecordNoticeViews(String packageName,Bundle sample){
        boolean charging=sample.getBoolean("charging");
        long elapsed=sample.getLong("elapsed",-1),minutes=sample.getLong("minutes",-1);
        String delta=percentageChange(number(sample,"percentChange"));
        subText=header(charging,elapsed,delta);

        compact=new RemoteViews(packageName,R.layout.record_notification);
        expanded=new RemoteViews(packageName,R.layout.record_notification_expanded);
        double pct=number(sample,"pct");
        int level=pct>=0&&pct<=100?(int)Math.round(pct):-1;
        expanded.setImageViewResource(R.id.notice_symbol,charging?R.drawable.tile_fast_charge:R.drawable.notice_battery);
        expanded.setTextViewText(R.id.notice_state,charging?"充电":"放电");
        expanded.setTextViewText(R.id.notice_percent,level<0?"—":level+"%");
        expanded.setViewVisibility(R.id.notice_level,level<0?View.INVISIBLE:View.VISIBLE);
        if(level>=0)expanded.setProgressBar(R.id.notice_level,100,level,false);

        String electricalLabel=charging?"充电电流":"剩余能量";
        compact.setViewVisibility(R.id.notice_discharge_grid,charging?View.GONE:View.VISIBLE);
        compact.setViewVisibility(R.id.notice_charge_line,charging?View.VISIBLE:View.GONE);
        expanded.setViewVisibility(R.id.notice_time_field,charging?View.GONE:View.VISIBLE);
        String powerLabel=charging?"充电功率":"最近平均功率";
        expanded.setTextViewText(R.id.notice_electrical_label,electricalLabel);
        expanded.setTextViewText(R.id.notice_time_label,"预计续航");
        expanded.setTextViewText(R.id.notice_power_label,powerLabel);

        double power=number(sample,"watts");
        String watts=Double.isFinite(power)?metric(power,charging&&Math.abs(power)>=10?"%.1f":"%.2f","W"):"--W";
        String electrical,detail;
        if(charging){
            double current=number(sample,"current");
            electrical=Math.abs(current)>=1000?metric(current/1000,"%.2f","A"):metric(current,"%.0f","mA");
            detail="";
        }else{
            double wh=number(sample,"wh");
            electrical=metric(wh,wh<2?"%.2f":"%.1f","Wh");
            detail=duration(minutes);
        }
        String capacity=metric(number(sample,"rm"),"%.0f","mAh");
        String voltage=metric(number(sample,"voltage"),"%.2f","V");
        String temperature=metric(number(sample,"temp"),"%.1f","℃");
        if(charging){
            // Allow wrapping between readings, keeping each number and its unit together.
            text=String.join("   ",capacity,electrical,watts,voltage,temperature).replace('\u2009','\u202f');
            compact.setTextViewText(R.id.notice_charge_line,styled(text,.88f));
            compact.setContentDescription(R.id.notice_charge_line,"剩余容量 "+capacity+"  充电电流 "+electrical+
                "  充电功率 "+watts+"  电压 "+voltage+"  电池温度 "+temperature);
        }else{
            bind(R.id.notice_capacity,"剩余容量",capacity,"剩余 "+capacity);
            bind(R.id.notice_electrical,electricalLabel,electrical,electrical);
            bind(R.id.notice_time,"预计续航",detail,minutes<0?detail:hoursMinutes(minutes));
            bind(R.id.notice_power,powerLabel,watts,"最近平均 "+watts.replace("\u2009",""));
            bind(R.id.notice_voltage,"电压",voltage,voltage);
            bind(R.id.notice_temperature,"电池温度",temperature,temperature.replace("\u2009",""));
            expanded.setTextViewText(R.id.notice_time,styled(detail,.82f));
            text="剩余 "+capacity+"  "+electricalLabel+" "+electrical+"  预计续航 "+detail
                +"\n"+powerLabel+" "+watts+"  "+voltage+"  "+temperature;
        }
        expanded.setTextViewText(R.id.notice_capacity,styled(capacity,.82f));
        expanded.setTextViewText(R.id.notice_electrical,styled(electrical,.82f));
        expanded.setTextViewText(R.id.notice_power,styled(watts,.82f));
        expanded.setTextViewText(R.id.notice_voltage,styled(voltage,.82f));
        expanded.setTextViewText(R.id.notice_temperature,styled(temperature,.82f));
    }

    static String header(boolean charging,long elapsed,String delta){
        if(elapsed<0)return charging?delta:null;
        if(charging){
            String time=String.format(Locale.ROOT,"%dm%02ds",elapsed/60_000,elapsed/1000%60);
            return "—".equals(delta)?time:delta+" "+time;
        }
        return delta+" "+hoursMinutes(elapsed/60_000);
    }

    private static String hoursMinutes(long minutes){
        return minutes/60+"时"+minutes%60+"分";
    }

    private void bind(int id,String label,String value,String compactValue){
        compact.setTextViewText(id,styled(compactValue,.9f));
        compact.setContentDescription(id,label+" "+value);
    }

    /** Scale unit suffixes with the digits, including both units of a duration. */
    private static CharSequence styled(String value,float unitScale){
        SpannableString result=new SpannableString(value);
        for(int i=0;i<value.length();){
            if(!Character.isLetter(value.charAt(i))&&value.charAt(i)!='℃'){i++;continue;}
            int start=i++;
            while(i<value.length()&&Character.isLetter(value.charAt(i)))i++;
            result.setSpan(new RelativeSizeSpan(unitScale),start,i,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return result;
    }

    private static double number(Bundle sample,String key){
        try{return Double.parseDouble(sample.getString(key));}
        catch(NumberFormatException|NullPointerException invalid){return Double.NaN;}
    }
    private static String metric(double value,String pattern,String unit){
        return Double.isFinite(value)?String.format(Locale.ROOT,pattern,value)+"\u2009"+unit:"—"+unit;
    }
    private static String percentageChange(double change){
        if(!Double.isFinite(change))return "—";
        long amount=Math.round(Math.abs(change));
        return (amount==0?"":change>0?"+":"-")+amount+"%";
    }
    private static String duration(long minutes){
        return minutes<0?"-时-分":String.format(Locale.ROOT,"%d时%02d分",minutes/60,minutes%60);
    }
}
