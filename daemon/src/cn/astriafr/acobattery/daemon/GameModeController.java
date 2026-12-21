package cn.astriafr.acobattery.daemon;

import android.os.SystemClock;
import cn.astriafr.acobattery.common.RecordingGate;
import org.json.*;
import java.io.IOException;

/** Game recording mode toggle, auto screen-off deadline, FPS source sync and game metrics config. */
final class GameModeController {
    private static final long SCREEN_OFF_TIMEOUT_MS = 5 * 60_000L;
    private final Main host;

    GameModeController(Main host) {
        this.host = host;
    }

    void saveIntervals(long id) {
        host.db.execSQL("UPDATE sessions SET fast_seconds=?,performance_seconds=? WHERE id=?",
            new Object[]{host.powerIntervalMs() / 1000.0, host.settings.optDouble("performanceSeconds", Main.DEFAULT_GAME_SECONDS), id});
    }

    void rememberFast(boolean enabled) {
        host.saveBootMode("fast_discharge", enabled);
        host.fastEnabled = enabled;
        host.fastScreenOffAt = enabled && !host.normalTrack.sampling.interactive ? SystemClock.elapsedRealtime() : -1;
        host.configureSampling(false);
        syncFpsSource();
        if (enabled) host.updateGaugeInterval();
    }

    void syncFpsSource() {
        if (host.performance.setTaskFpsCallback(host.powerIndicator.appearance().taskFpsCallback,
                host.fastEnabled && host.gameMetrics.performance(GameMetrics.MINIMUM_FPS)))
            host.powerIndicator.fpsSourceChanged();
    }

    JSONObject metricsResult(JSONObject out) throws JSONException {
        return out.put("battery", host.gameMetrics.battery).put("performance", host.gameMetrics.performance)
            .put("taskFpsCallback", host.powerIndicator.appearance().taskFpsCallback);
    }

    JSONObject setMetrics(JSONObject out, JSONArray args) throws Exception {
        if (host.stopping) throw new IOException("后台正在结束，请稍后重试。");
        String battery = args.optString(0), perf = args.optString(1), source = args.optString(2);
        if (args.length() < 2 || args.length() > 3 || !battery.matches("[0-9]{1,3}") || !perf.matches("[0-9]{1,3}")
            || args.length() == 3 && !source.matches("[01]")) throw new IOException("游戏记录项目无效");
        GameMetrics next = new GameMetrics(Integer.parseInt(battery), Integer.parseInt(perf));
        boolean sourceChanged = args.length() == 3 && host.powerIndicator.appearance().taskFpsCallback != source.equals("1");
        host.db.beginTransaction();
        try {
            host.db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES('game_metrics',?)", new Object[]{next.encode()});
            if (sourceChanged) host.db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES('monitor_task_fps_callback',?)", new Object[]{source});
            host.db.setTransactionSuccessful();
        } finally {
            host.db.endTransaction();
        }
        boolean startCurrent = !host.gameMetrics.battery(GameMetrics.CURRENT | GameMetrics.WATTS) && next.battery(GameMetrics.CURRENT | GameMetrics.WATTS);
        if (host.gameMetrics.performance == 0 && next.performance != 0) host.performanceCadence.reset();
        host.gameMetrics = next;
        if (sourceChanged) host.powerIndicator.appearance(host.powerIndicator.appearance().withTaskFpsCallback(source.equals("1")));
        syncFpsSource();
        if (startCurrent) host.updateGaugeInterval();
        host.wakeCollector();
        return metricsResult(out);
    }

    void screenChanged(boolean interactive, long now) {
        // A delayed wake event must not cancel an already expired timeout.
        if (now < autoDeadline()) host.fastScreenOffAt = host.fastEnabled && !interactive ? now : -1;
    }

    long autoDeadline() {
        return host.fastEnabled && host.fastScreenOffAt >= 0
            ? host.fastScreenOffAt + SCREEN_OFF_TIMEOUT_MS : Long.MAX_VALUE;
    }

    JSONObject setFast(boolean enabled, String reason) throws Exception {
        if (host.stopping) throw new IOException("后台正在结束，请稍后重试。");
        if (enabled == host.fastEnabled) return new JSONObject().put("ok", true).put("settings", host.settings).put("fastEnabled", host.fastEnabled);
        Core.Reading r = host.hardwareReading(host.header);
        host.latest = r;
        if (enabled) {
            Main.requirePower(r);
            String problem = RecordingGate.problem(r.rm, r.pct);
            if (!problem.isEmpty()) throw new IOException(problem + "，请稍后再开启。");
            if (!host.recordingEnabled) {
                host.powerReady = true;
                host.stableOnline = r.online;
                host.normalTrack.state = r.online ? 1 : 0;
                host.candidate = null;
                host.candidateAt = -1;
            } else if (!host.powerReady) {
                host.powerReady = true;
                host.stableOnline = r.online;
                host.recoverTracks(r);
            }
            if (r.online != host.stableOnline) throw new IOException("正在确认充放电状态，请稍后重试。");
            host.powerError = "";
            host.powerRetryAt = 0;
            host.powerRetry.reset();
            rememberFast(true);
            try {
                host.syncGameSampling();
                host.recorder.begin(host.gameTrack, r);
                host.gameTrack.sampling.sampled(0, r.elapsed);
            } catch (Exception failure) {
                rememberFast(false);
                throw failure;
            }
        } else {
            host.stopGame(r, reason);
            rememberFast(false);
            if (!host.recordingEnabled) {
                host.candidate = null;
                host.candidateAt = -1;
                host.powerRetryAt = 0;
                host.powerRetry.reset();
                host.readingRecoveryProblem = "";
                host.powerReady = r.onlineKnown;
                host.stableOnline = r.online;
            }
        }
        host.settingsVersion++;
        host.wakeCollector();
        return new JSONObject().put("ok", true).put("settings", host.settings).put("fastEnabled", host.fastEnabled).put("session", host.preferredSession());
    }
}
