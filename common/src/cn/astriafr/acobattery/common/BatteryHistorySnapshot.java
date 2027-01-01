package cn.astriafr.acobattery.common;

import org.json.*;

/** Freeze measured/calculated values and their trust markings when a snapshot is taken. */
public final class BatteryHistorySnapshot {
    private BatteryHistorySnapshot(){}
    private static boolean validEstimate(JSONObject snapshot){
        double error=snapshot.optDouble("fccErrorPct");
        return positive(snapshot,"estimatedFcc")&&error>0&&error<=3;
    }
    public static Double trustedFcc(JSONObject snapshot){
        if(positive(snapshot,"tailRm"))return snapshot.optDouble("tailRm");
        if(positive(snapshot,"battFcc"))return snapshot.optDouble("battFcc");
        if(validEstimate(snapshot))return snapshot.optDouble("estimatedFcc");
        if(fccLowerBound(snapshot)!=null)return null;
        JSONArray marked=snapshot.optJSONArray("nearActual");if(marked==null)return null;
        for(String key:new String[]{"rawFcc","fcc"})for(int i=0;i<marked.length();i++)if(key.equals(marked.optString(i))&&positive(snapshot,key))return snapshot.optDouble(key);
        return null;
    }
    public static Double fccLowerBound(JSONObject snapshot){
        if(positive(snapshot,"tailRm")||positive(snapshot,"battFcc")||snapshot.has("estimatedFcc"))return null;
        if(snapshot.optBoolean("noCompensation"))return positive(snapshot,"fccAbove")?snapshot.optDouble("fccAbove"):null;
        return positive(snapshot,"rawFccAbove")?snapshot.optDouble("rawFccAbove"):null;
    }
    // Only adapt the decoded history response. Keep gauge fields and stored JSON intact.
    public static void prepareDetail(JSONObject snapshot)throws JSONException{
        if(positive(snapshot,"tailRm")||(!positive(snapshot,"battFcc")&&!validEstimate(snapshot))){
            snapshot.put("mappedFcc",trustedFcc(snapshot));
            snapshot.put("mappedFccAbove",fccLowerBound(snapshot));
        }
        snapshot.remove("tailRm");
        snapshot.remove("qmax");
    }
    static boolean positive(JSONObject info,String key){double v=info.optDouble(key,Double.NaN);return Double.isFinite(v)&&v>0;}
    static boolean uncompensated(JSONObject info,double cutoff,boolean known){
        if(!known)return false;
        if(info.has("noCompensation")&&!info.isNull("noCompensation"))return info.optBoolean("noCompensation");
        JSONArray table=info.optJSONArray("coefficients");
        if(table==null||table.length()==0)return false;
        JSONObject selected=null;double selectedCutoff=0;
        for(int i=0;i<table.length();i++){
            JSONObject row=table.optJSONObject(i);if(row==null)continue;
            double rowCutoff=row.optDouble("cutoffMv",Double.NaN),fccOffset=row.optDouble("fccOffset",Double.NaN),sohOffset=row.optDouble("sohOffset",Double.NaN);
            if(!Double.isFinite(rowCutoff)||!Double.isFinite(fccOffset)||!Double.isFinite(sohOffset)||rowCutoff<=0||rowCutoff>cutoff)continue;
            if(selected==null||rowCutoff>selectedCutoff){selected=row;selectedCutoff=rowCutoff;}
        }
        return selected==null||(selected.optDouble("fccOffset",0)==0&&selected.optDouble("sohOffset",0)==0);
    }
    private static long compensatedSoh(int rawSoh,int offset){
        return Math.min(100,rawSoh+(long)rawSoh*offset/100);
    }
    private static double estimateRawSohForTier(int soh,int offset){
        if(soh<=0||soh>100)return Double.NaN;
        for(int raw=100;raw>0;raw--)if(compensatedSoh(raw,offset)==soh)return raw;
        if(soh>=100||offset<=0)return Double.NaN;
        for(int upper=2;upper<=100;upper++){
            long above=compensatedSoh(upper,offset);
            if(above<=soh)continue;
            long below=compensatedSoh(upper-1,offset);
            return below<soh?upper-1+(soh-below)/(double)(above-below):Double.NaN;
        }
        return Double.NaN;
    }
    public static boolean uncompensatedFccLimited(JSONObject info,double cutoff,boolean noCompensation){
        if(!noCompensation||!Double.isFinite(cutoff)||cutoff<=0||info.optBoolean("compensationFloorConfirmed"))return false;
        double design=info.optDouble("designCapacity",Double.NaN),soh=info.optDouble("soh",Double.NaN),fcc=info.optDouble("fcc",Double.NaN);
        if(!Double.isFinite(design)||design<=0||!Double.isFinite(soh)||soh<=0||soh>100||!Double.isFinite(fcc)||fcc<=0)return false;
        JSONArray table=info.optJSONArray("coefficients");
        if(table==null||table.length()==0)return false;
        double lowestCutoff=Double.POSITIVE_INFINITY,lowestFccOffset=Double.NaN,lowestSohOffset=Double.NaN;
        for(int i=0;i<table.length();i++){
            JSONObject row=table.optJSONObject(i);if(row==null)continue;
            double rowCutoff=row.optDouble("cutoffMv",Double.NaN),fccOffset=row.optDouble("fccOffset",Double.NaN),sohOffset=row.optDouble("sohOffset",Double.NaN);
            if(!Double.isFinite(rowCutoff)||!Double.isFinite(fccOffset)||!Double.isFinite(sohOffset)||rowCutoff<=0)continue;
            if(rowCutoff<lowestCutoff){lowestCutoff=rowCutoff;lowestFccOffset=fccOffset;lowestSohOffset=sohOffset;}
        }
        if(!Double.isFinite(lowestCutoff)||cutoff>=lowestCutoff||lowestFccOffset<=0)return false;
        double rawSoh=estimateRawSohForTier((int)Math.round(soh),(int)Math.round(lowestSohOffset));
        if(!Double.isFinite(rawSoh)||rawSoh<=0)return false;
        int whole=(int)rawSoh;
        long offset=(long)Math.round(lowestFccOffset)*whole/100;
        long nextOffset=(long)Math.round(lowestFccOffset)*(whole+1)/100;
        double expected=Math.round(design-offset-(nextOffset-offset)*(rawSoh-whole));
        return expected>0&&Math.abs(fcc-expected)/expected<0.005;
    }
    public static JSONObject capture(JSONObject info)throws JSONException {
        JSONObject out=new JSONObject();
        for(String key:new String[]{"cycles","fcc","rawFcc","soh","rawSoh","cutoffMv","floatVoltageMv","designCapacity"})out.put(key,info.has(key)?info.get(key):JSONObject.NULL);
        double cutoff=info.optDouble("cutoffMv",Double.NaN);
        boolean known=Double.isFinite(cutoff)&&cutoff>0,noCompensation=uncompensated(info,cutoff,known);
        boolean direct=positive(info,"battFcc");
        if(direct)out.put("battFcc",info.get("battFcc"));
        if(positive(info,"battSoh"))out.put("battSoh",info.get("battSoh"));
        if(info.has("estimatedFcc")){
            JSONArray references=new JSONArray();
            out.put("estimatedFcc",JSONObject.NULL);
            if(direct)references.put("battFcc");
            else if(validEstimate(info)){
                out.put("estimatedFcc",info.get("estimatedFcc")).put("fccErrorPct",info.get("fccErrorPct"));
                references.put("estimatedFcc");
            }
            return out.put("nearActual",references).put("noCompensation",noCompensation).put("snapshotVersion",2);
        }
        boolean rawBounded=!direct&&known&&!noCompensation&&positive(info,"rawFccAbove");
        boolean fccBounded=!direct&&known&&uncompensatedFccLimited(info,cutoff,noCompensation);
        boolean bounded=rawBounded||fccBounded;
        if(rawBounded)out.put("rawFccAbove",info.get("rawFccAbove"));
        if(fccBounded)out.put("fccAbove",info.get("fcc"));
        JSONArray references=new JSONArray();
        String capacityKey=direct?"battFcc":noCompensation?"fcc":"rawFcc";
        if(direct||bounded||known&&positive(info,capacityKey))references.put(capacityKey);
        return out.put("nearActual",references).put("noCompensation",noCompensation).put("snapshotVersion",1);
    }
}
