package cn.astriafr.acobattery;

import cn.astriafr.acobattery.common.QuickTileState;
import java.io.IOException;
import org.json.JSONObject;

public final class FastChargeTileService extends BatteryTileService {
    @Override protected String label(){return "快速充电";}
    @Override protected String statusCommand(){return "oplus_votes";}
    @Override protected QuickTileState readState(JSONObject status)throws IOException {return QuickTileState.readFastCharge(status);}
    @Override protected String toggleCommand(boolean enabled){return QuickTileState.fastChargeCommand(enabled);}
}
