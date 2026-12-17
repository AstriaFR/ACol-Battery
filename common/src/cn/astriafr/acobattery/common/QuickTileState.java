package cn.astriafr.acobattery.common;

import java.io.IOException;
import org.json.JSONObject;

/** Tile labels and commands use confirmed backend flags, never a cached UI switch. */
public final class QuickTileState {
    public final boolean enabled,available;public final String subtitle;
    private QuickTileState(boolean enabled,boolean available,String subtitle){this.enabled=enabled;this.available=available;this.subtitle=subtitle;}
    public static QuickTileState read(JSONObject status,boolean game)throws IOException {
        if(status==null||!status.optBoolean("ok"))throw new IOException("后台未连接，请先打开应用。");
        String key=game?"fastEnabled":"powerDisplayEnabled";
        if(!(status.opt(key) instanceof Boolean))throw new IOException("后台状态不可用，请先打开应用完成更新。");
        boolean enabled=(Boolean)status.opt(key);
        String error=game?"":status.optString("powerDisplayError","");
        return new QuickTileState(enabled,true,enabled&&!error.isEmpty()?"显示异常":"");
    }
    public static String command(boolean game,boolean enabled){return(game?"set_fast ":"set_power_display ")+(enabled?1:0);}
    private static JSONObject voteNode(JSONObject status,String key)throws IOException {
        if(status==null||!status.optBoolean("ok"))throw new IOException("后台未连接，请先打开应用。");
        JSONObject nodes=status.optJSONObject("nodes");
        if(nodes==null)throw new IOException("后台状态不可用，请先打开应用完成更新。");
        return nodes.optJSONObject(key);
    }
    private static QuickTileState unavailableVote(JSONObject node){
        if(node==null||node.optBoolean("missing",false)||node.optBoolean("controlMissing",false))
            return new QuickTileState(false,false,"接口缺失");
        if(!(node.opt("forced") instanceof Boolean))return new QuickTileState(false,false,"状态不可用");
        return null;
    }
    public static QuickTileState readChargingAcceleration(JSONObject status)throws IOException {
        if(status==null||!status.optBoolean("ok"))throw new IOException("后台未连接，请先打开应用。");
        JSONObject acceleration=status.optJSONObject("chargeThermal");
        if(acceleration==null)return new QuickTileState(false,false,"充电加速不可用");
        if(!(acceleration.opt("enabled") instanceof Boolean)||!(acceleration.opt("available") instanceof Boolean))
            return new QuickTileState(false,false,"状态不可用");
        boolean enabled=acceleration.optBoolean("enabled");
        boolean available=acceleration.optBoolean("available");
        String startIssue=acceleration.optString("startIssue","");
        if(!enabled&&!startIssue.isEmpty())return new QuickTileState(false,false,startIssue);
        String reason=acceleration.optString("unavailableReason","");
        return new QuickTileState(enabled,available||enabled,available?"":reason.isEmpty()?"充电加速不可用":reason);
    }
    public static String chargingAccelerationCommand(boolean enabled){return "set_charge_thermal "+(enabled?1:0);}
    public static QuickTileState readUfcsDisable(JSONObject status)throws IOException {
        JSONObject ufcs=voteNode(status,"UFCS_DISABLE");
        QuickTileState unavailable=unavailableVote(ufcs);
        if(unavailable!=null)return unavailable;
        boolean forced=(Boolean)ufcs.opt("forced");
        long forceValue=ufcs.optLong("forceValue",-1);
        return new QuickTileState(forced&&forceValue>0,true,"");
    }
    public static String ufcsDisableCommand(boolean enabled){return enabled?"set_oplus_vote UFCS_DISABLE 1":"set_oplus_vote UFCS_DISABLE stock";}
    public static QuickTileState readPd20W(JSONObject status)throws IOException {
        if(status==null||!status.optBoolean("ok"))throw new IOException("后台未连接，请先打开应用。");
        if(!(status.opt("enabled") instanceof Boolean)||!(status.opt("available") instanceof Boolean))
            return new QuickTileState(false,false,"状态不可用");
        return new QuickTileState(status.optBoolean("enabled"),status.optBoolean("available"),status.optString("reason",""));
    }
}
