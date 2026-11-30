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
    public static QuickTileState readFastCharge(JSONObject status)throws IOException {
        if(status==null||!status.optBoolean("ok"))throw new IOException("后台未连接，请先打开应用。");
        JSONObject nodes=status.optJSONObject("nodes");
        if(nodes==null)throw new IOException("后台状态不可用，请先打开应用完成更新。");
        JSONObject coolDown=nodes.optJSONObject("COOL_DOWN");
        if(coolDown==null||coolDown.optBoolean("missing",false)||coolDown.optBoolean("controlMissing",false))
            return new QuickTileState(false,false,"接口缺失");
        Object forcedValue=coolDown.opt("forced");
        if(!(forcedValue instanceof Boolean))return new QuickTileState(false,false,"状态不可用");
        boolean forced=(Boolean)forcedValue;
        long forceValue=coolDown.optLong("forceValue",-1);
        if(!forced&&!coolDown.has("max"))return new QuickTileState(false,false,"范围不可用");
        boolean enabled=forced&&forceValue==0;
        String subtitle=forced&&forceValue>0?"档位 "+forceValue:"";
        return new QuickTileState(enabled,true,subtitle);
    }
    public static String fastChargeCommand(boolean enabled){return enabled?"set_oplus_vote COOL_DOWN 0":"set_oplus_vote COOL_DOWN stock";}
}
