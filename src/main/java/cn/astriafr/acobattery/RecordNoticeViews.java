package cn.astriafr.acobattery;

import android.os.Bundle;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.RelativeSizeSpan;
import android.util.TypedValue;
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
        compact.setViewVisibility(R.id.notice_charge_grid,charging?View.VISIBLE:View.GONE);
        // The third column holds the current handshake on charge, runtime on discharge.
        expanded.setViewVisibility(R.id.notice_time_field,View.VISIBLE);
        String powerLabel=charging?"充电功率":"最近平均功率";

        double power=number(sample,"watts");
        String watts=Double.isFinite(power)?metric(power,charging&&Math.abs(power)>=10?"%.1f":"%.2f","W"):"--W";
        String electrical,detail;
        if(charging){
            double current=number(sample,"current");
            electrical=Math.abs(current)>=1000?metric(current/1000,"%.2f","A"):metric(current,"%.0f","mA");
            detail=ChargeProtocolText.format(sample.getString("protocol"),sample.getLong("handshakeMw",0));
        }else{
            double wh=number(sample,"wh");
            electrical=metric(wh,wh<2?"%.2f":"%.1f","Wh");
            detail=duration(minutes);
        }
        String capacity=metric(number(sample,"rm"),"%.0f","mAh");
        double volts=number(sample,"voltage");
        String voltage=metric(volts,charging?"%.3f":"%.2f","V");
        String temperature=metric(number(sample,"temp"),"%.1f","℃");
        if(charging){
            String compactProtocol=detail.replaceFirst(" (?=\\d+(?:\\.\\d+)?W$)","");
            boolean dual=sample.getBoolean("dualCell");
            double first=number(sample,"cell1Mv"),second=number(sample,"cell2Mv");
            String brief=dual?cellPair(first,second,volts,false):"当前"+voltage;
            if(dual)voltage=cellPair(first,second,volts,true);
            text=(String.join("  ",capacity,temperature,compactProtocol)+"\n"+String.join("  ",brief,electrical,watts))
                .replace('\u2009','\u202f');
            bind(R.id.notice_charge_capacity,"剩余容量",capacity,capacity);
            bind(R.id.notice_charge_temperature,"电池温度",temperature,temperature);
            bind(R.id.notice_charge_protocol,"充电协议",detail,compactProtocol);
            bind(R.id.notice_charge_voltage,"当前电压",voltage,brief);
            bind(R.id.notice_charge_current,electricalLabel,electrical,electrical);
            bind(R.id.notice_charge_power,powerLabel,watts,watts);
        }else{
            bind(R.id.notice_capacity,"剩余容量",capacity,"剩余 "+capacity);
            bind(R.id.notice_electrical,electricalLabel,electrical,electrical);
            bind(R.id.notice_time,"预计续航",detail,minutes<0?detail:hoursMinutes(minutes));
            bind(R.id.notice_power,powerLabel,watts,"最近平均 "+watts.replace("\u2009",""));
            bind(R.id.notice_voltage,"电压",voltage,voltage);
            bind(R.id.notice_temperature,"电池温度",temperature,temperature.replace("\u2009",""));
            text="剩余 "+capacity+"  "+electricalLabel+" "+electrical+"  预计续航 "+detail
                +"\n"+powerLabel+" "+watts+"  "+voltage+"  "+temperature;
        }
        // Reset the discharge inset when SystemUI reuses the view for charging.
        final int shift=charging?0:3;
        for(int id:new int[]{R.id.notice_top_middle_field,R.id.notice_bottom_middle_field}){
            expanded.setViewLayoutMargin(id,RemoteViews.MARGIN_START,-shift,TypedValue.COMPLEX_UNIT_DIP);
            expanded.setViewLayoutMargin(id,RemoteViews.MARGIN_END,shift,TypedValue.COMPLEX_UNIT_DIP);
        }
        for(int id:new int[]{R.id.notice_capacity_label,R.id.notice_capacity,R.id.notice_bottom_start_label,R.id.notice_bottom_start})
            expanded.setViewLayoutMargin(id,RemoteViews.MARGIN_END,shift,TypedValue.COMPLEX_UNIT_DIP);
        expanded.setTextViewText(R.id.notice_capacity,styled(capacity,.82f));
        field(R.id.notice_top_middle_label,R.id.notice_top_middle,charging?"电池温度":electricalLabel,charging?temperature:electrical);
        expanded.setTextViewText(R.id.notice_time_label,charging?"充电协议":"预计续航");
        expanded.setTextViewText(R.id.notice_time,styled(detail,charging?.9f:.82f));
        field(R.id.notice_bottom_start_label,R.id.notice_bottom_start,charging?"电压":powerLabel,charging?voltage:watts);
        field(R.id.notice_bottom_middle_label,R.id.notice_bottom_middle,charging?electricalLabel:"电压",charging?electrical:voltage);
        field(R.id.notice_bottom_end_label,R.id.notice_bottom_end,charging?powerLabel:"电池温度",charging?watts:temperature);
    }

    // Keep the recorded cell order. A pack-derived average is not a second cell.
    static String cellPair(double firstMv,double secondMv,double fallbackVolts,boolean expanded){
        String format=expanded?"%.3f":"%.2f";
        boolean first=Double.isFinite(firstMv)&&firstMv>0,second=Double.isFinite(secondMv)&&secondMv>0;
        if(!first&&!second)return metric(fallbackVolts,format,"V");
        String left=first?String.format(Locale.ROOT,format,firstMv/1000):"—";
        String right=second?String.format(Locale.ROOT,format,secondMv/1000):"—";
        return left+"/"+right+"V";
    }

    private void field(int labelId,int valueId,String label,String value){
        expanded.setTextViewText(labelId,label);
        expanded.setTextViewText(valueId,styled(value,.82f));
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
            if(value.startsWith("当前",i)){i+=2;continue;}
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
