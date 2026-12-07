package cn.astriafr.acobattery;

import cn.astriafr.acobattery.common.QuickTileState;
import java.io.IOException;
import org.json.JSONObject;

public final class Pd20WTileService extends BatteryTileService {
    @Override protected String label(){return "PD20W";}
    @Override protected String statusCommand(){return "pd20w";}
    @Override protected QuickTileState readState(JSONObject status)throws IOException {return QuickTileState.readPd20W(status);}
    @Override protected String toggleCommand(boolean enabled){return "set_pd20w "+(enabled?1:0);}
}
