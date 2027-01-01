package cn.astriafr.acobattery.daemon;

import android.database.Cursor;
import android.database.sqlite.SQLiteStatement;
import cn.astriafr.acobattery.common.BatteryHistorySnapshot;
import cn.astriafr.acobattery.common.FallbackDiagnostics;
import org.json.*;
import java.io.IOException;
import java.util.*;
import static cn.astriafr.acobattery.daemon.BatteryService.*;
import static cn.astriafr.acobattery.daemon.DeferredStats.queryUsage;

/** Session lifecycle, sample persistence, minute accounting and usage attribution for a RecordTrack. */
final class TrackRecorder {
    private static final String TAIL_LOCK="confirmed_tail_v1";
    private final Main host;

    TrackRecorder(Main host) {
        this.host = host;
    }

    void recover(RecordTrack t, Core.Reading r) throws Exception {
        Main.requirePower(r);
        t.clearSession();
        JSONObject progress = null;
        boolean rebooted = false, finalized = false, finishTail = false;
        String tailLock = t.game ? "" : host.runtimeValue(TAIL_LOCK);
        try {
            String value = host.runtimeValue(t.progressKey());
            if (t.game && value.isEmpty()) value = host.runtimeValue("session_progress_v1");
            if (!value.isEmpty()) progress = new JSONObject(value);
        } catch (JSONException e) {
            System.err.println("Recorder checkpoint unavailable; using committed samples.");
        }
        host.db.beginTransaction();
        try {
            try (Cursor c = host.db.rawQuery("SELECT id,boot,kind,start_elapsed,end_elapsed,start_wall,fast_seconds,clock_adjusted,cell_count,charging_protocol,charging_power_mw FROM sessions WHERE active=1 ORDER BY id DESC", null)) {
                while (c.moveToNext()) {
                    long id = c.getLong(0);
                    boolean game = c.getDouble(6) > 0;
                    if (game != t.game) continue;
                    String savedBoot = c.getString(1), kind = c.getString(2);
                    boolean sameBoot = Core.sameBoot(savedBoot, host.boot);
                    int savedCells = c.getInt(8);
                    boolean differentCells = savedCells != 0 && savedCells != r.cellCount;
                    long savedStart = c.getLong(3), savedEnd = c.getLong(4), wallStart = c.getLong(5);
                    if (t.session < 0 && !game && "charge".equals(kind) && tailLock.startsWith(id + ":")) {
                        try {
                            long lockedAt = Long.parseLong(tailLock.substring(tailLock.indexOf(':') + 1));
                            if (lockedAt >= savedStart && lockedAt <= savedEnd) {
                                t.fullGate.confirm(lockedAt);
                                if (!r.online || !sameBoot || differentCells || t.fullGate.complete(r.elapsed)) {
                                    // No synthetic current interval while the collector was absent.
                                    t.session=id;t.state=1;t.startElapsed=savedStart;t.startWall=wallStart;
                                    t.previous=lastSample(id,savedStart,wallStart,savedCells);
                                    finishTail=true;
                                    continue;
                                }
                            }
                        } catch (NumberFormatException ignored) {}
                    }
                    if (t.session < 0 && !differentCells && Core.resumeSession(savedBoot, host.boot, kind, game, r.online, t.game, savedStart, savedEnd, r.elapsed)) {
                        Core.Reading saved = lastSample(id, savedStart, wallStart, r.cellCount);
                        Long resumedStart = sameBoot ? Long.valueOf(savedStart) : saved == null ? null : Core.rebaseSessionStart(savedStart, savedEnd, saved.wall, r);
                        if (resumedStart != null && saved != null && saved.elapsed >= savedStart && saved.elapsed <= savedEnd) {
                            t.session = id;
                            t.startElapsed = resumedStart;
                            t.startWall = wallStart;
                            t.clockAdjusted = c.getInt(7) != 0;
                            t.state = t.game ? 0 : r.online ? 1 : 0;
                            t.chargingProtocol = c.getString(9);
                            t.chargingPowerMw = c.getInt(10);
                            rebooted = !sameBoot;
                            t.dischargeStart.reset(false, Double.NaN, 0);
                            if (rebooted) saved.elapsed = t.startElapsed + (saved.elapsed - savedStart);
                            if (t.state == 1) {
                                t.floating = host.store.inFloat(id);
                                host.store.restoreWarmEvents(id,t.warmEvents);
                            }
                            boolean hasCheckpoint = sameBoot && progress != null && progress.optLong("session", -1) == id && host.boot.equals(progress.optString("boot"));
                            if (hasCheckpoint) {
                                Core.Reading checkpoint = restoreReading(progress.optJSONObject("previous"));
                                if (checkpoint != null && checkpoint.elapsed == saved.elapsed && checkpoint.elapsed <= r.elapsed) saved = checkpoint;
                                t.depletion.restore(progress.optDouble("credit", 0));
                                t.dischargeStart.reset(progress.optBoolean("dischargeStart", false),
                                    progress.optDouble("dischargePeak", saved.rm), progress.optInt("dischargeBelowPeak", 0));
                                Core.Reading stats = restoreReading(progress.optJSONObject("fastPrevious"));
                                if (t.game && stats != null && stats.elapsed >= t.startElapsed && stats.elapsed <= r.elapsed) {
                                    t.fastStatsPrevious = stats;
                                    t.fastStatsNext = progress.optLong("fastNext", stats.elapsed + 60000);
                                    if (t.fastStatsNext <= stats.elapsed || t.fastStatsNext > stats.elapsed + 60000) t.fastStatsNext = stats.elapsed + 60000;
                                }
                                if (t.game && !t.sampling.interactive) {
                                    long offAt = progress.optLong("screenOffAt", -1);
                                    if (offAt >= 0 && offAt <= r.elapsed) host.fastScreenOffAt = offAt;
                                }
                            }
                            t.previous = saved;
                            t.recoveryBoundary = true;
                            t.sampling.restoreExpected(hasCheckpoint ? progress.optLong("expectedMs", t.interval()) : t.interval());
                            // Older collectors did not persist the minute accounting anchor.
                            // Start that anchor here instead of double-counting an old minute.
                            if (t.game && t.fastStatsPrevious == null) {
                                t.fastStatsPrevious = r;
                                t.fastStatsNext = r.elapsed + 60000;
                            }
                            if (t.state == 0) host.deferred.register(id, t.game ? t.fastStatsPrevious : saved, t.startElapsed, true);
                            continue;
                        }
                    }
                    String reason = sameBoot ? "collector_restart" : "reboot";
                    if (!game && (r.online ? "discharge" : "charge").equals(kind)) reason = r.online ? "plugged" : "unplugged";
                    if (differentCells) reason = "cell_count_changed";
                    if (!game && sameBoot && !r.online && "charge".equals(kind) && t.firstDischargeAt<0)
                        host.saveDischargeDelay(false,r.elapsed);
                    host.db.execSQL("UPDATE sessions SET active=0,reason=? WHERE id=?", new Object[]{reason, id});
                    host.store.retention.finishSmall(id, SettingsStore.smallRecordWhere(host.settings));
                    host.settingsVersion++;
                    finalized = true;
                }
            }
            if (t.session >= 0 && !finishTail) {
                host.db.execSQL("UPDATE sessions SET cell_count=? WHERE id=? AND cell_count=0", new Object[]{r.cellCount, t.session});
                if (rebooted) host.db.execSQL("UPDATE sessions SET boot=?,start_elapsed=? WHERE id=?", new Object[]{host.boot, t.startElapsed, t.session});
                if (t.game) host.gameMode.saveIntervals(t.session);
                append(t, r, rebooted);
            }
            host.db.setTransactionSuccessful();
        } finally {
            host.db.endTransaction();
        }
        if (finishTail) {
            finish(t, r.online ? "full_tail_confirmed" : "unplugged");
            t.state=r.online?2:0;
            if (!r.online && t.firstDischargeAt<0) host.saveDischargeDelay(false,r.elapsed);
            return;
        }
        if (finalized) pruneCompletedRecords();
        if (t.session >= 0) return;
        try (Cursor c = host.db.rawQuery("SELECT value FROM runtime WHERE key='full_tail_boot'", null)) {
            if (!t.game && c.moveToFirst() && Core.sameBoot(c.getString(0), host.boot)) {
                if (r.online) {
                    t.state = 2;
                    t.fullGate.resumedCharging(r);
                    return;
                }
                if (t.firstDischargeAt<0) host.saveDischargeDelay(false,r.elapsed);
            }
        }
        t.state = t.game ? 0 : r.online ? 1 : 0;
        if (!t.awaitingFirstDischarge() || r.elapsed>=t.firstDischargeAt) {
            begin(t, r);
            t.scheduleFirstDischarge(-1);
        }
    }

    Core.Reading lastSample(long id, long start, long wall, int cells) {
        try (Cursor c = host.db.rawQuery("SELECT x,rm,pct,current,voltage,cell1,cell2,temp,online,quality,wall FROM samples WHERE session=? ORDER BY x DESC LIMIT 1", new String[]{"" + id})) {
            if (!c.moveToFirst()) return null;
            Core.Reading r = new Core.Reading();
            r.elapsed = start + c.getLong(0);
            r.wall = c.isNull(10) ? wall + c.getLong(0) : c.getLong(10);
            r.rm = c.isNull(1) ? Double.NaN : c.getDouble(1);
            r.pct = c.isNull(2) ? Double.NaN : c.getDouble(2);
            r.current = c.isNull(3) ? Double.NaN : -c.getDouble(3);
            r.vmin = r.vmax = c.isNull(4) ? Double.NaN : c.getDouble(4);
            r.cell1 = c.isNull(5) ? Double.NaN : c.getDouble(5);
            r.cell2 = c.isNull(6) ? Double.NaN : c.getDouble(6);
            r.temp = c.isNull(7) ? Double.NaN : c.getDouble(7);
            r.cellCount = (c.getInt(9) & Core.UNCLASSIFIED_CELLS) != 0 ? 0 : cells;
            r.doubleCellCurrent = (c.getInt(9) & Core.UNSCALED_CURRENT) == 0;
            r.halfChargeCurrent = (c.getInt(9) & Core.HALF_CHARGE_CURRENT) != 0;
            r.online = !c.isNull(8) && c.getInt(8) != 0;
            r.onlineKnown = !c.isNull(8);
            return r;
        }
    }

    static JSONObject checkpointReading(Core.Reading r) throws JSONException {
        if (r == null) return null;
        return new JSONObject().put("elapsed", r.elapsed).put("wall", r.wall).put("rm", nullable(r.rm)).put("pct", nullable(r.pct))
            .put("current", nullable(r.current)).put("vmin", nullable(r.vmin)).put("vmax", nullable(r.vmax))
            .put("cell1", nullable(r.cell1)).put("cell2", nullable(r.cell2)).put("cellCount", r.cellCount)
            .put("doubleCellCurrent",r.doubleCellCurrent).put("halfChargeCurrent",r.halfChargeCurrent)
            .put("online", r.online).put("onlineKnown", r.onlineKnown);
    }

    static Core.Reading restoreReading(JSONObject o) {
        if (o == null || !o.has("elapsed") || !o.has("wall")) return null;
        Core.Reading r = new Core.Reading();
        r.elapsed = o.optLong("elapsed", -1);
        r.wall = o.optLong("wall", -1);
        if (r.elapsed < 0 || r.wall < 0) return null;
        r.rm = o.optDouble("rm", Double.NaN);
        r.pct = o.optDouble("pct", Double.NaN);
        r.current = o.optDouble("current", Double.NaN);
        r.vmin = o.optDouble("vmin", Double.NaN);
        r.vmax = o.optDouble("vmax", Double.NaN);
        r.cell1 = o.optDouble("cell1", Double.NaN);
        r.cell2 = o.optDouble("cell2", Double.NaN);
        r.cellCount = o.optInt("cellCount", 0);
        r.doubleCellCurrent = o.optBoolean("doubleCellCurrent",true);
        r.halfChargeCurrent = o.optBoolean("halfChargeCurrent");
        r.online = o.optBoolean("online", false);
        r.onlineKnown = o.optBoolean("onlineKnown", true);
        return r;
    }

    private void checkpoint(RecordTrack t, Core.Reading r) throws JSONException {
        if (t.session < 0 || t.state != 0) return;
        JSONObject progress = new JSONObject().put("session", t.session).put("boot", host.boot).put("previous", checkpointReading(r))
            .put("fastPrevious", checkpointReading(t.fastStatsPrevious)).put("fastNext", t.fastStatsNext)
            .put("credit", t.depletion.checkpoint()).put("dischargeStart", t.dischargeStart.open)
            .put("dischargePeak", nullable(t.dischargeStart.peak)).put("dischargeBelowPeak", t.dischargeStart.belowPeak)
            .put("screenOffAt", host.fastScreenOffAt).put("expectedMs", t.interval());
        host.db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES(?,?)", new Object[]{t.progressKey(), progress.toString()});
    }

    void begin(RecordTrack t, Core.Reading r) throws Exception {
        Main.requirePower(r);
        t.resetProtocol();
        t.previous = null;
        t.fullGate.reset();
        t.depletion.reset();
        t.timelineReady = false;
        t.recoveryBoundary = false;
        t.dischargeStart.reset(!t.game && t.state == 0, r.rm, 0);
        t.fastStatsPrevious = t.isFast() ? r : null;
        t.fastStatsNext = t.fastStatsPrevious != null ? r.elapsed + 60000 : Long.MAX_VALUE;
        if (!t.game) host.db.execSQL("DELETE FROM runtime WHERE key='full_tail_boot'");
        t.startElapsed = r.elapsed;
        t.startWall = r.wall;
        t.clockAdjusted = false;
        try (SQLiteStatement insert = host.db.compileStatement("INSERT INTO sessions(kind,start_wall,start_elapsed,boot,end_elapsed,pct_start,pct_end,rm_start,rm_end,cell_count,fast_seconds,performance_seconds,stats_basis,active,reason) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,1,'recording')")) {
            Double pct = nullable(Core.validPercentage(r.pct) ? r.pct : Double.NaN);
            boolean fast = t.isFast();
            Object[] args = {t.state == 1 ? "charge" : "discharge", r.wall, r.elapsed, host.boot, r.elapsed, pct, pct, nullable(r.rm), nullable(r.rm), r.cellCount, fast ? t.sampling.fastMs / 1000.0 : 0, fast ? host.settings.optDouble("performanceSeconds", Main.DEFAULT_GAME_SECONDS) : 0, fast ? "rm_minute" : "rm"};
            for (int i = 0; i < args.length; i++) {
                Object v = args[i];
                int n = i + 1;
                if (v == null) insert.bindNull(n);
                else if (v instanceof Double) insert.bindDouble(n, (Double) v);
                else if (v instanceof Number) insert.bindLong(n, ((Number) v).longValue());
                else insert.bindString(n, v.toString());
            }
            t.session = insert.executeInsert();
        }
        host.settingsVersion++;
        if (t.state == 0) host.deferred.register(t.session, r, t.startElapsed, false);
        append(t, r);
    }

    void flushChargeEvents(){
        RecordTrack t=host.normalTrack;
        // Keep the opening events during the plug debounce, before a session ID exists.
        if(host.recordingEnabled&&host.candidateAt>=0&&host.candidate!=null&&host.candidate.online&&t.state!=1)return;
        try{host.store.appendEvents(t,host.chargingAcceleration.events().drain(t.state==1?ChargeAnomalies::readVote:null));}
        catch(RuntimeException failure){FallbackDiagnostics.record("充电事件",failure);}
    }

    void finish(RecordTrack t, String reason) throws JSONException {
        boolean unplugged="unplugged".equals(reason);
        if(unplugged&&!t.game&&t.state==1&&t.fullGate.confirmed())reason="full_tail_confirmed";
        if(!t.game&&t.state==1){
            if(t.previous!=null&&("full_tail_confirmed".equals(reason)||"unplugged".equals(reason)))
                host.chargingAcceleration.events().exitFloat(t,t.previous.elapsed);
            flushChargeEvents();
        }
        Integer cycles = null, tailFloatVoltage = null;
        JSONObject batterySnapshot = null;
        boolean tail = t.session >= 0 && "full_tail_confirmed".equals(reason);
        boolean nextCompensationFloor = host.batteryCompensationFloor;
        if (tail) {
            double tailRm = t.previous == null ? Double.NaN : t.previous.rm;
            try {
                JSONObject info = host.battery.batteryInfoSnapshot(host.batteryCompensationFloor, tailRm);
                batterySnapshot = BatteryHistorySnapshot.capture(info);
                cycles = integer(batterySnapshot.opt("cycles").toString());
                nextCompensationFloor = info.getBoolean("compensationFloorConfirmed");
            } catch (Exception error) {
                FallbackDiagnostics.record("尾充电池信息快照", error);
                cycles = host.battery.readCycleCount();
                if (batterySnapshot == null) {
                    Integer value = BatteryService.floatVoltageMv();
                    if (value != null) batterySnapshot = new JSONObject().put("floatVoltageMv", value);
                }
            }
            if (batterySnapshot != null) tailFloatVoltage = integer(batterySnapshot.optString("floatVoltageMv"));
        }
        host.db.beginTransaction();
        try {
            if (!t.powerGap && t.fastStatsPrevious != null && t.previous != null && t.session >= 0) {
                try {
                    sampleFastStats(t, t.previous, true);
                } catch (Exception e) {
                    System.err.println("Final minute statistics skipped: " + e.getClass().getSimpleName());
                }
            }
            if (t.fullGate.confirmed())host.db.execSQL("DELETE FROM runtime WHERE key=?",new Object[]{TAIL_LOCK});
            if (unplugged&&!t.game)host.db.execSQL("DELETE FROM runtime WHERE key='full_tail_boot'");
            if (tail&&!unplugged)
                host.db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES('full_tail_boot',?)", new Object[]{host.boot});
            if (tail && nextCompensationFloor != host.batteryCompensationFloor)
                host.db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES(?,?)", new Object[]{Main.BATTERY_COMPENSATION_FLOOR, nextCompensationFloor ? "1" : "0"});
            if (t.session >= 0) {
                // Keep the existing column so historical FV_MAX readings share the same field as FV_MIN.
                host.db.execSQL("UPDATE sessions SET active=0,reason=?,tail_cycles=?,tail_float_voltage_max_mv=? WHERE id=?",
                    new Object[]{reason, cycles, tailFloatVoltage, t.session});
                if (tail) {
                    if (batterySnapshot == null) batterySnapshot = new JSONObject();
                    batterySnapshot.put("recordFcc", jsonValue(host.store.tailCapacity(t.session)));
                    host.db.execSQL("INSERT OR IGNORE INTO battery_history(source_session,completed_wall,cycles,snapshot) VALUES(?,?,?,?)",
                        new Object[]{t.session, t.previous != null && t.previous.wall > 0 ? t.previous.wall : System.currentTimeMillis(), cycles, batterySnapshot.toString()});
                }
                host.store.retention.finishSmall(t.session, SettingsStore.smallRecordWhere(host.settings));
            }
            host.db.setTransactionSuccessful();
        } finally {
            host.db.endTransaction();
        }
        if (tail) host.batteryCompensationFloor = nextCompensationFloor;
        if (t.session >= 0) {
            host.settingsVersion++;
            pruneCompletedRecords();
        }
        host.deferred.requestCapture();
        host.store.rangeId = -1;
        host.store.rangeValues = null;
        t.clearSession();
    }

    void invalidatePrunedRecords() {
        host.settingsVersion++;
        host.store.rangeId = -1;
        host.store.rangeValues = null;
        host.usageSettlement.snapshots.clear();
    }

    private void pruneCompletedRecords() {
        try {
            if (host.store.retention.prune() > 0) invalidatePrunedRecords();
        } catch (RuntimeException error) {
            FallbackDiagnostics.record("记录上限清理", error);
        }
    }

    // Persist the protocol and power from one observation, including between curve points.
    void observeProtocol(RecordTrack t, Core.Reading r) {
        if (!t.preferProtocol(r)) return;
        host.db.execSQL("UPDATE sessions SET charging_protocol=?,charging_power_mw=? WHERE id=? AND active=1 AND kind='charge'",
            new Object[]{r.chargingProtocol, r.chargingPowerMw > 0 ? r.chargingPowerMw : null, t.session});
        t.chargingProtocol = r.chargingProtocol;
        t.chargingPowerMw = r.chargingPowerMw;
    }

    void append(RecordTrack t, Core.Reading r) throws Exception {
        append(t, r, false);
    }

    private void append(RecordTrack t, Core.Reading r, boolean rebooted) throws Exception {
        if (!r.gamePartial) host.latest = r;
        if (!r.onlineKnown || t.session < 0) return;
        long dt = t.previous == null ? 0 : r.elapsed - t.previous.elapsed;
        if (t.previous != null && dt <= 0) return;
        int quality = 0;
        long missed = 0;
        boolean resumed = t.recoveryBoundary || t.powerGap;
        boolean newClock = !t.clockAdjusted && (Math.abs(r.wall - (t.startWall + r.elapsed - t.startElapsed)) > 2000);
        if (resumed) quality |= 9; // Bit 8 labels a resumed boundary; short discharge intervals are still ignored.
        if (rebooted) quality |= Core.REBOOT_GAP;
        // Screen, supply and final points still delimit accounting when the game power curve is off.
        else if (t.previous != null && (!t.game || host.gameMetrics.battery != 0)
                && dt > t.sampling.maxGap()) {
            quality |= 1;
            missed = Math.max(0, dt / t.sampling.expected - 1);
        }
        if (!r.gamePartial && !r.valid() || !r.error.isEmpty()) quality |= 4;
        if (r.cellCount == 0) quality |= Core.UNCLASSIFIED_CELLS;
        boolean fast = t.isFast();
        int batteryMetrics = fast ? host.gameMetrics.battery : GameMetrics.BATTERY_ALL;
        if (fast && !host.gameMetrics.battery(GameMetrics.ENERGY)) quality |= Core.GAME_ENERGY_DISABLED;
        boolean powerBoundary = fast && t.previous != null && (!t.previous.onlineKnown || t.previous.online != r.online);
        boolean rebased = false;
        double oldPeak = t.dischargeStart.peak;
        int oldBelowPeak = t.dischargeStart.belowPeak;
        boolean oldStartOpen = t.dischargeStart.open;
        double oldCredit = t.depletion.checkpoint();
        double loss = 0;
        if (t.state == 0 && t.previous != null && !fast) {
            if (t.powerGap || rebooted || r.online) t.dischargeStart.open = false;
            rebased = t.dischargeStart.advance(t.previous.rm, r.rm, dt, t.sampling.maxGap());
            if (t.powerGap || rebooted || rebased) {
                t.depletion.reset();
                loss = Double.NaN;
            } else {
                loss = t.depletion.consume(t.previous.rm, r.rm, dt, t.sampling.maxGap());
            }
            if (rebased) quality |= Core.DISCHARGE_REBASE;
            else if (!rebooted && !Core.finite(loss)) quality |= 2;
        }
        double energy = t.state == 0 && t.previous != null && (quality & 3) == 0
            ? Core.dischargeEnergyMwh(t.previous.voltage(), r.voltage(), loss) : Double.NaN;
        double recordedPower = t.state == 1 ? r.power() : fast ? GameMetrics.selected(batteryMetrics, GameMetrics.WATTS, -r.power()) : Core.averagePower(energy, dt);
        double storedRm = GameMetrics.selected(batteryMetrics, GameMetrics.CAPACITY, r.rm);
        double storedPct = GameMetrics.selected(batteryMetrics, GameMetrics.LEVEL, r.pct);
        double storedCurrent = t.state == 1 || fast ? GameMetrics.selected(batteryMetrics, GameMetrics.CURRENT, r.chargingCurrent()) : Double.NaN;
        if (r.cellCount==2&&!r.doubleCellCurrent&&Core.finite(storedCurrent)) quality |= Core.UNSCALED_CURRENT;
        if (r.halveCurrent(r.halfChargeCurrent)&&Core.finite(storedCurrent)) quality |= Core.HALF_CHARGE_CURRENT;
        double storedVoltage = GameMetrics.selected(batteryMetrics, GameMetrics.VOLTAGE, r.displayVoltage());
        double storedTemp = GameMetrics.selected(batteryMetrics, GameMetrics.BATTERY_TEMP, r.temp);
        if (t.state == 0 && !fast) {
            MemoryStats memory = MemoryStats.parse(read("/proc/meminfo"));
            r.memoryUsedGB = memory == null ? Double.NaN : memory.usedGB();
            r.memoryTotalGB = memory == null ? Double.NaN : memory.totalGB();
        }
        Double pct = nullable(Core.validPercentage(r.pct) ? r.pct : Double.NaN);
        host.db.beginTransaction();
        try {
            if (newClock) host.db.execSQL("UPDATE sessions SET clock_adjusted=1 WHERE id=?", new Object[]{t.session});
            if (rebased) {
                host.db.execSQL("UPDATE sessions SET rm_start=?,pct_start=COALESCE(?,pct_start) WHERE id=?",
                    new Object[]{r.rm, pct, t.session});
                host.db.execSQL("UPDATE samples SET power=NULL,quality=quality|? WHERE session=? AND x>0 AND (quality&?)=0",
                    new Object[]{Core.DISCHARGE_REBASE, t.session, Core.DISCHARGE_REBASE});
                host.deferred.rebaseDischargeStart(t.session);
            }
            host.db.execSQL("INSERT OR IGNORE INTO samples(session,x,rm,pct,current,voltage,power,quality,interval_ms,cell1,cell2,temp,online,wall,memory_used,memory_total) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                new Object[]{t.session, r.elapsed - t.startElapsed, nullable(storedRm), nullable(storedPct), nullable(storedCurrent), nullable(storedVoltage),
                    nullable(recordedPower), quality, t.state == 0 && t.previous != null && !rebooted ? dt : null,
                    nullable(GameMetrics.selected(batteryMetrics, GameMetrics.VOLTAGE, r.cell1)), nullable(GameMetrics.selected(batteryMetrics, GameMetrics.VOLTAGE, r.cell2)),
                    nullable(storedTemp), r.online ? 1 : 0, r.wall, nullable(t.state == 0 && !fast ? r.memoryUsedGB : Double.NaN), nullable(t.state == 0 && !fast ? r.memoryTotalGB : Double.NaN)});
            if (powerBoundary) {
                // Settle only the old side of the boundary. Charging RM gains
                // must neither become app drain nor suppress later discharge.
                Core.Reading ending = restoreReading(checkpointReading(r));
                ending.online = t.previous.online;
                ending.onlineKnown = t.previous.onlineKnown;
                sampleFastStats(t, ending, true, resumed);
                t.depletion.reset();
                t.timelineReady = false;
                t.fastStatsPrevious = r;
                t.fastStatsNext = r.elapsed + 60000;
            } else if (fast) sampleFastStats(t, r, resumed, resumed);
            else if (t.state == 0 && t.previous != null && !rebooted && !host.deferred.owns(t.session)) attribute(t, t.previous, r, loss, (quality & 3) != 0, energy);
            if (t.state == 0 && !fast && host.deferred.owns(t.session)) {
                // Retain screen continuity for the notification without changing curve quality flags.
                boolean screenInterval = host.screenStateAvailable() && t.sampling.interactive
                    && t.previous != null && host.screenState.changedAt <= t.previous.elapsed;
                int usageQuality = screenInterval ? quality : quality | DeferredStats.SCREEN_INTERVAL_UNCERTAIN;
                host.deferred.raw(t.session, t.startElapsed, r, usageQuality, t.sampling.maxGap());
            }
            String endRm = fast ? "COALESCE(?,rm_end)" : "?";
            host.db.execSQL("UPDATE sessions SET end_elapsed=?,pct_start=COALESCE(pct_start,?),pct_end=COALESCE(?,pct_end),rm_end=" + endRm + ",missed=missed+?,anomalies=anomalies+? WHERE id=?",
                new Object[]{r.elapsed, fast ? null : pct, pct, nullable(r.rm), missed, (quality & 6) != 0 ? 1 : 0, t.session});
            // Minute checkpoints suffice for fast accounting. Avoid adding a WAL
            // page write to every second of charging or game graph sampling.
            if (!fast || t.previous == null || resumed || powerBoundary) checkpoint(t, r);
            if (t.state == 1) observeProtocol(t, r);
            if (t.state==1 && !t.game && !t.fullGate.confirmed() && t.fullGate.update(r,t.sampling.expected))
                host.db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES(?,?)",new Object[]{TAIL_LOCK,t.session+":"+r.elapsed});
            host.db.setTransactionSuccessful();
        } catch (Exception error) {
            t.dischargeStart.reset(oldStartOpen, oldPeak, oldBelowPeak);
            t.depletion.restore(oldCredit);
            throw error;
        } finally {
            host.db.endTransaction();
        }
        if (t.state == 1) {
            ChargeEvents events=host.chargingAcceleration.events();
            if(resumed||rebooted)t.protocolFull.clear();
            t.warmEvents.observe(r,events);
            try {
                events.observeFloat(t,r,
                    () -> read(PS+"battery/charge_type"),BatteryService::floatVoltageMv);
            } catch (SecurityException ignored) {
                // Missing access to an optional vote must not interrupt curve sampling.
            }
            if(!t.game)t.anomalies.observe(t,r,events,(quality&1)!=0||rebooted,
                ChargeAnomalies::readVote,ChargeAnomalies::manualPause);
            long x = r.elapsed - t.startElapsed;
            if (r.online && host.screenStateAvailable() && t.sampling.interactive && (quality & RecordNotification.invalidChargeQuality(x)) == 0) {
                host.chargeNoticeSession = t.session;
                host.chargeNoticeX = x;
            }
        }
        if (newClock) t.clockAdjusted = true;
        if (rebased) {
            host.settingsVersion++;
            host.store.rangeId = -1;
            host.store.rangeValues = null;
            host.usageSettlement.snapshots.remove(t.session);
        }
        host.store.updateRanges(t.session, t.startElapsed, t.state, t.game, t.previous, r, recordedPower, batteryMetrics);
        t.previous = r;
        t.recoveryBoundary = false;
        t.powerGap = false;
        t.sampling.expected = t.interval();
        if (fast) {
            host.monitorSampler.shareGameBattery(r);
            host.samplePerformance(r.elapsed);
        }
    }

    void sampleFastStats(RecordTrack t, Core.Reading r, boolean flush) throws Exception {
        sampleFastStats(t, r, flush, false);
    }

    void sampleFastStats(RecordTrack t, Core.Reading r, boolean flush, boolean resumed) throws Exception {
        Core.Reading a = t.fastStatsPrevious;
        if (!r.onlineKnown || r.gamePartial && !r.gameAccounting) return;
        if (a == null || t.session < 0 || r.elapsed <= a.elapsed || !flush && r.elapsed < t.fastStatsNext) return;
        long dt = r.elapsed - a.elapsed;
        boolean gap = resumed || dt > 90000;
        boolean discharge = Core.gameDischargeInterval(a, r);
        boolean delayed = host.deferred.owns(t.session);
        double loss = !delayed && discharge && !t.powerGap ? t.depletion.consume(a.rm, r.rm, dt, 90000) : Double.NaN;
        if (t.powerGap || !discharge) t.depletion.reset();
        double energy = delayed || gap ? Double.NaN : Core.dischargeEnergyMwh(a.voltage(), r.voltage(), loss);
        boolean ownTransaction = !host.db.inTransaction();
        if (ownTransaction) host.db.beginTransaction();
        try {
            if (delayed) host.deferred.raw(t.session, t.startElapsed, r, gap ? 9 : 0, 90000, discharge);
            else if (discharge) attribute(t, a, r, loss, gap, energy);
            else t.timelineReady = false;
            // Preserve the same minute RM result already assigned to apps;
            // hourly usage charts must not use instantaneous power samples.
            host.db.execSQL("INSERT OR IGNORE INTO game_rm_intervals(session,x,start_x,energy_mwh) VALUES(?,?,?,?)",
                new Object[]{t.session, r.elapsed - t.startElapsed, a.elapsed - t.startElapsed, delayed ? null : nullable(energy)});
            host.db.execSQL("UPDATE sessions SET end_elapsed=?,pct_end=COALESCE(?,pct_end),rm_end=COALESCE(?,rm_end) WHERE id=? AND end_elapsed<=?",
                new Object[]{r.elapsed, nullable(Core.validPercentage(r.pct) ? r.pct : Double.NaN), nullable(r.rm), t.session, r.elapsed});
            t.fastStatsPrevious = r;
            while (t.fastStatsNext <= r.elapsed) t.fastStatsNext += 60000;
            checkpoint(t, t.previous);
            if (ownTransaction) host.db.setTransactionSuccessful();
        } finally {
            if (ownTransaction) host.db.endTransaction();
        }
    }

    void attribute(RecordTrack t, Core.Reading a, Core.Reading b, double loss, boolean gap, double energy) throws Exception {
        long dt = b.elapsed - a.elapsed;
        Map<String, Long> split;
        ScreenUsage.Builder screenSpans = null;
        // Record charts use an elapsed-time axis. Keep captured usage on that
        // same axis after a wall-clock adjustment, without splitting the record.
        if (!t.clockAdjusted && (Math.abs(a.wall - (t.startWall + a.elapsed - t.startElapsed)) > 2000 || Math.abs(b.wall - (t.startWall + b.elapsed - t.startElapsed)) > 2000)) {
            host.db.execSQL("UPDATE sessions SET clock_adjusted=1 WHERE id=? AND clock_adjusted=0", new Object[]{t.session});
            t.clockAdjusted = true;
        }
        if (gap || b.wall <= a.wall || Math.abs((b.wall - a.wall) - dt) > 2000) {
            split = Collections.singletonMap(Core.UNATTRIBUTED, dt);
            t.timelineReady = false;
        } else if (host.requestsPaused()) {
            // Old sessions without deferred attribution must not query UsageStats during sleep.
            boolean off = host.screenState.changedAt <= a.elapsed && !t.sampling.interactive;
            split = Collections.singletonMap(off ? Core.OFF : Core.UNATTRIBUTED, dt);
            t.timelineReady = false;
        } else {
            try {
                host.usageCheckedAt = System.currentTimeMillis();
                // UsageStats context is user 0. Avoid attributing another user's drain to stale user 0 apps.
                int user = (Integer) Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null);
                if (user != 0) throw new IOException("当前用户不是主用户；此区间计入其他");
                if (!t.timelineReady) {
                    boolean on = host.screenState.known && t.sampling.interactive;
                    if (host.screenState.known && host.screenState.changedAt > a.elapsed && host.screenState.changedAt <= b.elapsed) on = !on;
                    List<Core.Event> history = queryUsage(host.ctx, a.wall - 86400000, a.wall);
                    if (!host.screenState.known && history.stream().noneMatch(e -> e.type == 15 || e.type == 16 || e.type == 26 || e.type == 27))
                        throw new IOException("缺少可确认的屏幕状态");
                    t.timeline.seed(on, false);
                    for (Core.Event e : history) t.timeline.apply(e);
                    t.timelineReady = true;
                }
                List<Core.Event> events = queryUsage(host.ctx, a.wall, b.wall);
                ScreenUsage.Builder captured = new ScreenUsage.Builder();
                split = t.timeline.split(a.wall, b.wall, events, captured);
                screenSpans = captured.onRecordClock(a.wall, b.wall, t.startWall + a.elapsed - t.startElapsed, t.startWall + b.elapsed - t.startElapsed);
                host.usageError = "";
                host.usageErrorAt = 0;
            } catch (Throwable e) {
                Throwable cause = FrameworkWatch.cause(e);
                String diagnostic = cause.toString();
                if (!diagnostic.equals(host.usageError)) {
                    System.err.println("Application attribution unavailable: " + diagnostic);
                    cause.printStackTrace();
                }
                FallbackDiagnostics.record("应用使用事件读取", cause);
                host.usageError = diagnostic;
                host.usageErrorAt = System.currentTimeMillis();
                if (host.framework != null) host.framework.observe(e);
                t.timelineReady = false;
                split = Collections.singletonMap(Core.UNATTRIBUTED, dt);
            }
        }
        if (screenSpans != null) {
            host.deferred.saveScreenSpans(t.session, screenSpans.spans);
            host.deferred.saveScreenApps(t.session, screenSpans.apps);
        }
        host.deferred.addUsage(t.session, split, dt, loss, gap ? Double.NaN : energy);
    }
}
