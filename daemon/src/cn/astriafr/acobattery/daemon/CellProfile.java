package cn.astriafr.acobattery.daemon;

import android.os.SystemClock;
import org.json.*;
import java.io.IOException;

/** Battery cell count detection, persistence and manual override. */
final class CellProfile {
    static final String SET_DOUBLE_CURRENT="set_double_cell_current";
    static final String SET_HALF_CURRENT="set_half_charge_current";
    private static final String DOUBLE_CURRENT_KEY="double_cell_current_v1";
    private static final String HALF_CURRENT_KEY="half_charge_current_v1";
    private final Main host;
    volatile int count;
    private int detected;
    boolean manual;
    boolean doubleCellCurrent=true;
    private volatile boolean halfChargeCurrent;

    boolean halveCharging(){return count==1&&halfChargeCurrent;}

    void applyDisplayMode(Core.Reading reading){
        reading.doubleCellCurrent=doubleCellCurrent;
        reading.halfChargeCurrent=halveCharging();
    }

    CellProfile(Main host) {
        this.host = host;
    }

    int confirmedCount() {
        return manual ? count : BatteryService.detectCellCount();
    }

    JSONObject status(JSONObject result) throws JSONException {
        return result.put("cellCount", count).put("manualCellCount", manual).put("confirmedCellCount", confirmedCount())
            .put("doubleCellCurrent",doubleCellCurrent).put("halfChargeCurrent",halfChargeCurrent);
    }

    void load() {
        doubleCellCurrent=!"0".equals(host.runtimeValue(DOUBLE_CURRENT_KEY));
        halfChargeCurrent="1".equals(host.runtimeValue(HALF_CURRENT_KEY));
        String saved = host.runtimeValue("cell_count_v1");
        if (saved.equals("1") || saved.equals("2")) count = detected = Integer.parseInt(saved);
        String manualSaved = host.runtimeValue("manual_cell_count_v1");
        if (manualSaved.equals("1") || manualSaved.equals("2")) {
            count = Integer.parseInt(manualSaved);
            manual = true;
        }
        if (count == 0) {
            int probed = BatteryService.detectCellCount();
            save(probed == 2 ? 2 : 1, false);
        }
    }

    private void save(int nextCount, boolean nextManual) {
        boolean changed = Core.effectiveCellCount(count) != nextCount;
        String key = nextManual ? "manual_cell_count_v1" : "cell_count_v1";
        host.db.beginTransaction();
        try {
            host.db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES(?,?)", new Object[]{key, "" + nextCount});
            if (!nextManual) host.db.execSQL("DELETE FROM runtime WHERE key='manual_cell_count_v1'");
            if (changed) {
                // Stored current and voltage share one cell profile per record.
                host.db.execSQL("UPDATE sessions SET active=0,reason='cell_count_changed' WHERE active=1 AND cell_count<>0 AND cell_count<>?", new Object[]{nextCount});
            }
            if (count != nextCount) {
                host.db.execSQL("UPDATE sessions SET cell_count=? WHERE active=1 AND cell_count=0", new Object[]{nextCount});
            }
            host.db.setTransactionSuccessful();
        } finally {
            host.db.endTransaction();
        }
        count = nextCount;
        if (!nextManual) detected = nextCount;
        manual = nextManual;
        if (changed) {
            host.candidate = null;
            host.candidateAt = -1;
        }
        if (changed && (host.normalTrack.session >= 0 || host.gameTrack.session >= 0)) {
            host.normalTrack.clearSession();
            host.gameTrack.clearSession();
            host.store.rangeId = -1;
            host.store.rangeValues = null;
            host.powerReady = false;
            host.powerRetry.reset();
            host.powerRetryAt = SystemClock.elapsedRealtime();
            host.deferred.requestCapture();
        }
        host.settingsVersion++;
        if (host.recorderReady) host.wakeCollector();
        System.err.println("Remembered battery cell count: " + count);
    }

    JSONObject set(JSONObject result, JSONArray args) throws Exception {
        if (host.stopping) throw new IOException("后台正在结束，请稍后重试。");
        String value = args.optString(0);
        if (args.length() != 1 || !value.matches("[12]")) throw new IOException("请选择单电芯或双电芯。");
        int nextCount = Integer.parseInt(value);
        if (count != nextCount) {
            host.advancedRestore.setOrdinaryAcceleration(confirmedCount(),false);
            if (host.gameTrack.session >= 0 && Core.effectiveCellCount(count) != nextCount) {
                host.syncGameSampling();
                if (!host.gameTrack.powerGap && host.gameTrack.previous != null) {
                    host.recorder.sampleFastStats(host.gameTrack, host.gameTrack.previous, true);
                }
            }
            save(nextCount, nextCount != detected || BatteryService.detectCellCount() == 0);
        } else if (!manual && confirmedCount() == 0) {
            save(nextCount, true);
        }
        return status(result);
    }

    JSONObject setHalfCurrent(JSONObject result,JSONArray args)throws Exception {
        String value=args.optString(0);
        if(host.stopping||count!=1||args.length()!=1||!value.matches("[01]"))throw new IOException("单电芯充电电流设置无效。");
        boolean enabled="1".equals(value);
        if(halfChargeCurrent!=enabled){
            host.db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES(?,?)",new Object[]{HALF_CURRENT_KEY,value});
            halfChargeCurrent=enabled;
            host.settingsVersion++;
        }
        return result.put("halfChargeCurrent",halfChargeCurrent);
    }

    JSONObject setDoubleCurrent(JSONObject result,JSONArray args)throws Exception {
        String value=args.optString(0);
        if(host.stopping||count!=2||args.length()!=1||!value.matches("[01]"))throw new IOException("双电芯电流设置无效。");
        boolean enabled="1".equals(value);
        if(doubleCellCurrent!=enabled){
            host.db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES(?,?)",new Object[]{DOUBLE_CURRENT_KEY,value});
            doubleCellCurrent=enabled;
        }
        return result.put("doubleCellCurrent",doubleCellCurrent);
    }
}
