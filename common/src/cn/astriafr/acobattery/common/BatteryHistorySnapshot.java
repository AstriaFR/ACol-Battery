package cn.astriafr.acobattery.common;

import org.json.*;

/** Freeze measured/calculated values and their trust markings when a snapshot is taken. */
public final class BatteryHistorySnapshot {
    private BatteryHistorySnapshot(){}
    public static Double trustedFcc(JSONObject snapshot){
        JSONArray marked=snapshot.optJSONArray("nearActual");if(marked==null)return null;
        for(String key:new String[]{"rawFcc","fcc"})for(int i=0;i<marked.length();i++)if(key.equals(marked.optString(i))&&positive(snapshot,key))return snapshot.optDouble(key);
        return null;
    }
    public static Double fccLowerBound(JSONObject snapshot){
        if(snapshot.optBoolean("noCompensation"))return positive(snapshot,"fccAbove")?snapshot.optDouble("fccAbove"):null;
        return positive(snapshot,"rawFccAbove")?snapshot.optDouble("rawFccAbove"):null;
    }
    public static JSONObject withTailRm(JSONObject snapshot,double rm)throws JSONException{
        if(!Double.isFinite(rm)||rm<=0)return snapshot;
        return (snapshot==null?new JSONObject():snapshot).put("tailRm",rm);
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
    static boolean uncompensatedFccLimited(JSONObject info,double cutoff,boolean noCompensation){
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
        for(String key:new String[]{"cycles","qmax","fcc","rawFcc","soh","rawSoh","cutoffMv","floatVoltageMaxMv","designCapacity"})out.put(key,info.has(key)?info.get(key):JSONObject.NULL);
        double cutoff=info.optDouble("cutoffMv",Double.NaN),qmax=info.optDouble("qmax",Double.NaN);
        boolean known=Double.isFinite(cutoff)&&cutoff>0,noCompensation=uncompensated(info,cutoff,known);
        double reference=info.optDouble(noCompensation?"fcc":"rawFcc",Double.NaN);
        boolean rawBounded=known&&!noCompensation&&positive(info,"rawFccAbove");
        boolean fccBounded=known&&uncompensatedFccLimited(info,cutoff,noCompensation);
        boolean bounded=rawBounded||fccBounded;
        if(rawBounded)out.put("rawFccAbove",info.get("rawFccAbove"));
        if(fccBounded)out.put("fccAbove",info.get("fcc"));
        out.put("lockedCapacity",!bounded&&Double.isFinite(qmax)&&qmax>0&&Double.isFinite(reference)&&reference>0?Math.max(0,qmax-reference):JSONObject.NULL);
        JSONArray references=new JSONArray();
        if(positive(info,"qmax"))references.put("qmax");
        String capacityKey=noCompensation?"fcc":"rawFcc";
        if(bounded||known&&positive(info,capacityKey))references.put(capacityKey);
        return out.put("nearActual",references).put("noCompensation",noCompensation).put("snapshotVersion",1);
    }
}
