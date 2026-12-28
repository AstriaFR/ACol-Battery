package cn.astriafr.acobattery.daemon;

import org.json.*;
import java.io.IOException;
import static cn.astriafr.acobattery.daemon.BatteryService.integer;

/** Settings decoding, validation, defaults, chart range growth and persistence. */
final class SettingsStore {
    static final int DEFAULT_DELETE_PCT = 1;
    static final int DEFAULT_HIDE_PCT = 10;
    static final int DEFAULT_CHARGE_SECONDS = 3;
    static final double DEFAULT_GAME_SECONDS = 1;

    private static final Number[] SETTING_DEFAULTS = {
        DEFAULT_DELETE_PCT, DEFAULT_HIDE_PCT, 500, 1, 300, 450, 20, 70, 2, 30,
        DEFAULT_GAME_SECONDS, 1, DEFAULT_CHARGE_SECONDS, DEFAULT_GAME_SECONDS, 10001, 0
    };
    private static final int CAPACITY_SETTING = 2, ENERGY_SETTING = 14;
    private static final int MANUAL_CAPACITY = 1, MANUAL_ENERGY = 2;
    private static final String MANUAL_CHART_RANGES = "manual_chart_ranges_v1";

    private final Main host;
    private JSONArray values;

    SettingsStore(Main host) {
        this.host = host;
    }

    static JSONObject decode(JSONArray p) throws Exception {
        if (p.length() != 8 && (p.length() < 12 || p.length() > 16)) throw new IOException("设置项数量无效");
        long[] v = new long[15];
        // Slot 11 was the game auto-off switch. Keep later settings at their original indices.
        for (int i = 0; i < v.length; i++) if (i < 10 || i > 13) v[i] = i < p.length() ? p.getLong(i) : SETTING_DEFAULTS[i].longValue();
        double powerSeconds = p.length() >= 12 ? p.getDouble(10) : DEFAULT_GAME_SECONDS;
        double chargeSeconds = p.length() >= 13 ? p.getDouble(12) : DEFAULT_CHARGE_SECONDS;
        // The old game interval controlled both charts. Keep it for both on upgrade.
        double performanceSeconds = p.length() >= 14 ? p.getDouble(13) : powerSeconds;
        if (v[0] < 0 || v[0] > 40 || v[1] < 0 || v[1] > 80) throw new IOException("删除范围 0–40%，隐藏范围 0–80%，仅限整数");
        if (v[2] < 1 || v[2] > 2000 || v[3] < 0 || v[3] > 1) throw new IOException("容量范围 0.01–20.00 Ah");
        if (v[4] < 0 || v[5] > 500 || v[4] >= v[5]) throw new IOException("电压范围 0.00–5.00 V，下限须小于上限");
        if (v[6] < 0 || v[7] > 120 || v[6] >= v[7]) throw new IOException("温度范围 −20–100℃，下限须小于上限");
        if (v[8] < 1 || v[8] > 10 || v[9] < 1 || v[9] > 120 || p.length() > 9 && !p.get(9).toString().matches("[0-9]+"))
            throw new IOException("亮屏间隔 1–10 分钟，息屏间隔 1–120 分钟，仅限整数");
        if (!Core.finite(chargeSeconds) || chargeSeconds < 1 || chargeSeconds > 10 || Math.abs(chargeSeconds * 10 - Math.round(chargeSeconds * 10)) > 1e-7)
            throw new IOException("充电间隔 1.0–10.0 秒，步进 0.1 秒");
        validateSamplingInterval(powerSeconds, "功耗");
        validateSamplingInterval(performanceSeconds, "性能");
        if (v[14] < 0 || v[14] > 10001) throw new IOException("默认能量量程范围 0–100 Wh");
        String gaugeOverride = p.length() == 16 ? p.get(15).toString() : SETTING_DEFAULTS[15].toString();
        if (!gaugeOverride.equals("0") && !gaugeOverride.equals("1")) throw new IOException("电流计间隔覆盖设置无效");
        return new JSONObject().put("energyWh", v[14] == 10001 ? JSONObject.NULL : v[14] / 100.0).put("deletePct", v[0]).put("hidePct", v[1]).put("capacityAh", v[2] / 100.0)
            .put("capacityAuto", true).put("voltageMin", v[4] / 100.0).put("voltageMax", v[5] / 100.0)
            .put("tempMin", v[6] - 20).put("tempMax", v[7] - 20).put("screenOnMinutes", v[8]).put("screenOffMinutes", v[9]).put("fastSeconds", powerSeconds).put("chargeSeconds", chargeSeconds).put("performanceSeconds", performanceSeconds)
            .put("gaugeIntervalOverride", gaugeOverride.equals("1"));
    }

    private static void validateSamplingInterval(double seconds, String label) throws IOException {
        if (!Core.finite(seconds) || seconds < 0.5 || seconds > 20 || Math.abs(seconds * 10 - Math.round(seconds * 10)) > 1e-7)
            throw new IOException(label + "采样间隔 0.5–20.0 秒，步进 0.1 秒");
    }

    static void applySamplingDefaults(JSONArray values) throws JSONException {
        // Temperature limits, screen-on/off, power, charging and performance intervals.
        for (int index : new int[]{6, 7, 8, 9, 10, 12, 13}) if (index < values.length()) values.put(index, SETTING_DEFAULTS[index]);
    }

    static String smallRecordWhere(JSONObject value) {
        // Require measured start and end percentages for threshold deletion.
        return "active=0 AND fast_seconds=0 AND (reason IS NULL OR reason<>'full_tail_confirmed') AND " + RecordRetention.NOT_FAVORITE
            + " AND pct_start IS NOT NULL AND pct_end IS NOT NULL AND ABS(pct_end-pct_start)<=" + value.optInt("deletePct", DEFAULT_DELETE_PCT)
            + " AND EXISTS(SELECT 1 FROM samples WHERE session=sessions.id AND x=0 AND pct BETWEEN 0 AND 100)"
            + " AND EXISTS(SELECT 1 FROM samples WHERE session=sessions.id AND x=sessions.end_elapsed-sessions.start_elapsed AND pct BETWEEN 0 AND 100)";
    }

    private JSONArray defaultValues() throws JSONException {
        JSONArray defaults = new JSONArray(SETTING_DEFAULTS);
        long capacity = defaults.getLong(2);
        Integer designCapacityMah = host.battery.designCapacityMah();
        if (designCapacityMah != null) {
            long adjusted = Math.round((designCapacityMah - 1500) / 10.0);
            if (adjusted >= 1) capacity = adjusted;
        }
        defaults.put(2, capacity);
        if (host.battery.usesLowVoltageProfile()) defaults.put(4, 250);
        // Capacity is in hundredths of an Ah. Convert at 3.8 V and keep whole 0.5 Wh steps.
        defaults.put(14, capacity * 76 / 1000 * 50);
        return defaults;
    }

    JSONObject defaults() throws Exception {
        return decode(defaultValues()).put(RecordNotification.SETTING, false);
    }

    void load() throws Exception {
        JSONArray defaults = defaultValues();
        values = defaults;
        host.settings = decode(defaults);
        boolean resetSamplingDefaults = host.runtimeValue(RecordStore.SAMPLING_DEFAULTS_MIGRATION).isEmpty();
        String saved = host.runtimeValue("module_settings");
        JSONArray stored = null;
        if (!saved.isEmpty()) try {
            JSONArray loaded = new JSONArray(saved);
            if (resetSamplingDefaults) applySamplingDefaults(loaded);
            // Clamp only previously valid whole-second intervals above the new cap.
            for (int index : new int[]{10, 13}) if (loaded.length() > index) {
                double old = loaded.getDouble(index);
                if (old > 20 && old <= 60 && old == Math.rint(old)) loaded.put(index, 20);
            }
            host.settings = decode(loaded);
            double performanceSeconds = host.settings.getDouble("performanceSeconds");
            for (int index = loaded.length(); index < SETTING_DEFAULTS.length; index++)
                loaded.put(index == 13 ? Double.valueOf(performanceSeconds) : SETTING_DEFAULTS[index]);
            values = loaded;
            stored = loaded;
        } catch (Exception e) {
            System.err.println("Settings fallback to defaults: " + e);
        }
        if (resetSamplingDefaults) {
            host.db.beginTransaction();
            try {
                if (stored != null) host.db.execSQL("UPDATE runtime SET value=? WHERE key='module_settings'", new Object[]{stored.toString()});
                RecordStore.markSamplingDefaultsMigrated(host.db);
                host.db.setTransactionSuccessful();
            } finally {
                host.db.endTransaction();
            }
        }
        // Older versions stored effective values only. Preserve differing legacy
        // ranges as manual values, while equal defaults and a blank Wh stay automatic.
        Integer manual = integer(host.runtimeValue(MANUAL_CHART_RANGES));
        if (manual == null) {
            manual = values.getInt(CAPACITY_SETTING) != defaults.getInt(CAPACITY_SETTING) ? MANUAL_CAPACITY : 0;
            int energy = values.getInt(ENERGY_SETTING);
            if (energy != 10001 && energy != defaults.getInt(ENERGY_SETTING)) manual |= MANUAL_ENERGY;
        }
        host.settings.put("manualChartRanges", manual).put(RecordNotification.SETTING, "1".equals(host.runtimeValue(RecordNotification.RUNTIME_KEY)));
    }

    JSONObject save(JSONArray p) throws Exception {
        int count = p.length() - 1;
        if (count < 12 || count > 16 || (p.getInt(count) != 0 && p.getInt(count) != 1)) throw new IOException("删除确认参数无效");
        JSONArray nextValues = new JSONArray();
        for (int i = 0; i < count; i++) nextValues.put(p.get(i));
        if (count == 12) nextValues.put(host.settings.optDouble("chargeSeconds", DEFAULT_CHARGE_SECONDS));
        if (nextValues.length() == 13) nextValues.put(host.settings.optDouble("performanceSeconds", DEFAULT_GAME_SECONDS));
        if (nextValues.length() == 14) nextValues.put(host.settings.isNull("energyWh") ? 10001 : Math.round(host.settings.optDouble("energyWh", 0) * 100));
        if (nextValues.length() == 15) nextValues.put(host.gaugeIntervalOverride() ? 1 : 0);
        int manual = host.settings.optInt("manualChartRanges");
        if (nextValues.getInt(CAPACITY_SETTING) != values.getInt(CAPACITY_SETTING)) manual |= MANUAL_CAPACITY;
        int energy = nextValues.getInt(ENERGY_SETTING);
        if (energy == 10001) manual &= ~MANUAL_ENERGY;
        else if (energy != values.getInt(ENERGY_SETTING)) manual |= MANUAL_ENERGY;
        return saveValues(nextValues, p.getInt(count) == 1, false, manual);
    }

    JSONObject reset() throws Exception {
        return saveValues(defaultValues(), false, true, 0);
    }

    JSONObject change(JSONArray args, boolean reset) throws Exception {
        if (args.length() != (reset ? 1 : 3)) throw new IOException("设置参数无效");
        String slot = args.optString(0);
        if (!slot.matches("[0-9]{1,2}") || !reset && !args.optString(2).matches("[01]")) throw new IOException("设置参数无效");
        int index = Integer.parseInt(slot);
        if (index < 0 || index >= SETTING_DEFAULTS.length || index == 3 || index == 11) throw new IOException("设置项无效");
        int prune = reset ? 0 : args.getInt(2);
        if (prune != 0 && (prune != 1 || index != 0)) throw new IOException("删除确认参数无效");
        String input = reset ? null : args.getString(1);
        if (!reset && !input.matches(index == 10 || index == 12 || index == 13 ? "[0-9]{1,2}(?:\\.[0-9])?" : "[0-9]{1,5}")) throw new IOException("设置参数无效");
        JSONArray nextValues = new JSONArray(values.toString());
        nextValues.put(index, reset ? defaultValues().get(index) : input);
        int manual = host.settings.optInt("manualChartRanges");
        int bit = index == CAPACITY_SETTING ? MANUAL_CAPACITY : index == ENERGY_SETTING ? MANUAL_ENERGY : 0;
        if (reset || index == ENERGY_SETTING && nextValues.getInt(index) == 10001) manual &= ~bit;
        else manual |= bit;
        return saveValues(nextValues, prune == 1, false, manual);
    }

    JSONObject growChartRanges(JSONObject reply, JSONArray args) throws Exception {
        if (args.length() != 2 || !args.optString(0).matches("[0-9]{1,4}") || !args.optString(1).matches("[0-9]{1,5}"))
            throw new IOException("量程参数无效");
        int capacity = args.getInt(0), energy = args.getInt(1);
        if (capacity < 0 || capacity > 2000 || energy < 0 || energy > 10000) throw new IOException("量程参数无效");
        int manual = host.settings.optInt("manualChartRanges");
        JSONArray nextValues = new JSONArray(values.toString());
        boolean growCapacity = (manual & MANUAL_CAPACITY) == 0 && capacity > nextValues.getInt(CAPACITY_SETTING);
        int previousEnergy = nextValues.getInt(ENERGY_SETTING);
        boolean growEnergy = (manual & MANUAL_ENERGY) == 0 && energy > (previousEnergy == 10001 ? 0 : previousEnergy);
        if (!growCapacity && !growEnergy) return reply.put("settings", host.settings);
        if (growCapacity) nextValues.put(CAPACITY_SETTING, capacity);
        if (growEnergy) nextValues.put(ENERGY_SETTING, energy);
        JSONObject next = decode(nextValues).put("manualChartRanges", manual)
            .put(RecordNotification.SETTING, host.settings.optBoolean(RecordNotification.SETTING));
        persistValues(nextValues, manual);
        values = nextValues;
        host.settings = next;
        host.settingsVersion++;
        return reply.put("settings", host.settings);
    }

    private void persistValues(JSONArray nextValues, int manual) {
        host.db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES('module_settings',?),(?,?)",
            new Object[]{nextValues.toString(), MANUAL_CHART_RANGES, Integer.toString(manual)});
    }

    private JSONObject saveValues(JSONArray nextValues, boolean prune, boolean reset, int manual) throws Exception {
        if (prune && !host.store.retention.ready()) throw new IOException("收藏同步尚未完成，请稍后重试。");
        JSONObject next = decode(nextValues);
        int removed = 0;
        next.put("manualChartRanges", manual).put(RecordNotification.SETTING, !reset && host.settings.optBoolean(RecordNotification.SETTING));
        host.db.beginTransaction();
        try {
            persistValues(nextValues, manual);
            if (reset) {
                host.db.delete("runtime", "key IN (?,?)", new String[]{RecordNotification.RUNTIME_KEY, MonitorPosition.SHIFT_KEY});
                host.savePowerDisplayEnabled(false);
                host.store.retention.resetLimit();
            }
            if (prune) removed = host.db.delete("sessions", smallRecordWhere(next), null);
            host.db.setTransactionSuccessful();
        } finally {
            host.db.endTransaction();
        }
        long oldPowerInterval = host.powerIntervalMs();
        boolean oldGaugeOverride = host.gaugeIntervalOverride();
        values = nextValues;
        host.settings = next;
        host.settingsVersion++;
        host.store.rangeId = -1;
        host.store.rangeValues = null;
        if (oldPowerInterval != host.powerIntervalMs() || oldGaugeOverride != host.gaugeIntervalOverride()) host.updateGaugeInterval();
        if (removed > 0) host.usageSettlement.snapshots.clear();
        if (reset) {
            host.recordNotification.clear();
            host.powerIndicator.enabled(false);
            host.powerIndicator.burnInShift(MonitorPosition.DEFAULT_SHIFT);
            host.notifySettingsChanged();
        }
        host.configureSampling(true);
        host.powerIndicator.state.refresh();
        host.wakeCollector();
        return new JSONObject().put("ok", true).put("settings", host.settings).put("removed", removed);
    }

    JSONObject setDischargeNotification(JSONArray args) throws Exception {
        if (host.stopping) throw new IOException("后台正在结束，请稍后重试。");
        String value = args.optString(0);
        if (args.length() != 1 || !value.matches("[01]")) throw new IOException("参数无效");
        JSONObject next = new JSONObject(host.settings.toString()).put(RecordNotification.SETTING, value.equals("1"));
        host.db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES(?,?)",
            new Object[]{RecordNotification.RUNTIME_KEY, value});
        host.settings = next;
        host.settingsVersion++;
        host.syncRecordNotification();
        return new JSONObject().put("ok", true).put("settings", host.settings);
    }
}
