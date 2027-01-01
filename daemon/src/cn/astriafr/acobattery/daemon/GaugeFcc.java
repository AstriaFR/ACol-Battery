package cn.astriafr.acobattery.daemon;

import cn.astriafr.acobattery.common.FallbackDiagnostics;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.json.JSONException;
import org.json.JSONObject;

/** One best RM/SOC result and at most one pending unplug sample. */
final class GaugeFcc {
    static final String KEY="gauge_fcc_round";
    private final String boot;
    private final Consumer<String> store;
    private Estimate best,lastLive;
    private boolean automatic;
    private long roundStart;
    private long due=Long.MAX_VALUE;

    static final class Estimate {
        final int mah,soc;
        Estimate(int mah,int soc){this.mah=mah;this.soc=soc;}
        // Relative uncertainty from rounding SOC to the nearest percentage point.
        double errorPct(){return 50.0/soc;}
    }
    static Estimate estimate(int rm,int soc){
        if(rm<=0||soc<=0||soc>100||50.0/soc>3)return null;
        long mah=Math.round(rm*100.0/soc);
        return mah>0&&mah<=20000?new Estimate((int)mah,soc):null;
    }
    GaugeFcc(String boot,String saved,Consumer<String> store){
        this.boot=boot;this.store=store;
        if(saved==null||saved.isEmpty())return;
        try{
            JSONObject state=new JSONObject(saved);
            int mah=state.optInt("mah"),soc=state.optInt("soc");
            if(mah>0&&mah<=20000&&soc>0&&soc<=100&&50.0/soc<=3)best=new Estimate(mah,soc);
            automatic=best!=null&&state.optBoolean("automatic");
            if(!automatic)lastLive=best;
            long pending=state.optLong("due",0);
            if(pending>0&&Core.sameBoot(state.optString("boot"),boot))due=pending;
        }catch(JSONException ignored){}
    }
    private void save(){
        try{
            JSONObject state=new JSONObject();
            if(best!=null)state.put("mah",best.mah).put("soc",best.soc).put("automatic",automatic);
            if(due!=Long.MAX_VALUE)state.put("due",due).put("boot",boot);
            store.accept(state.toString());
        }catch(Exception e){FallbackDiagnostics.record("保存电量计容量估算",e);}
    }
    synchronized long deadline(){return due;}
    synchronized boolean unplug(long now,int soc){
        if(soc<=75||soc>100||due!=Long.MAX_VALUE)return false;
        due=now+30000;save();return true;
    }
    synchronized void reconnect(){
        if(due==Long.MAX_VALUE)return;
        due=Long.MAX_VALUE;save();
    }
    synchronized void settle(long now,PowerInputs.Result power,Supplier<Estimate> sample){
        if(now<due)return;
        due=Long.MAX_VALUE;
        if(power.known&&!power.online){
            roundStart=now;
            lastLive=null;
            best=sample.get();
            automatic=best!=null;
        }
        save();
    }
    synchronized Estimate foreground(long started,int rm,int soc,boolean charging){
        if(started<roundStart||soc<=0||soc>100)return best;
        if(soc==100&&automatic)return best;
        boolean preferLive=soc>=90||charging&&soc>=70;
        if(lastLive==null||soc!=lastLive.soc){
            lastLive=estimate(rm,soc);
            if(lastLive==null)return best;
            // The first high-SOC foreground reading supersedes the automatic baseline.
            if(best==null||soc>best.soc||automatic&&soc>=90){
                best=lastLive;automatic=false;save();
            }
        }
        return preferLive?lastLive:best;
    }
    synchronized Estimate cached(){return best;}
    static void put(JSONObject info,Estimate value)throws JSONException{
        info.put("estimatedFcc",value==null?JSONObject.NULL:value.mah);
        info.put("fccErrorPct",value==null?JSONObject.NULL:value.errorPct());
    }
}
