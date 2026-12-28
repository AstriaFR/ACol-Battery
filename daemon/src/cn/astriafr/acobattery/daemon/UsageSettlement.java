package cn.astriafr.acobattery.daemon;

import android.os.SystemClock;
import cn.astriafr.acobattery.common.FallbackDiagnostics;
import org.json.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;

/** On-demand foreground usage settlement queue, deduplication and snapshot cache. */
final class UsageSettlement {
    private final Main host;
    final ExecutorService worker = Executors.newSingleThreadExecutor(work -> {
        Thread thread = new Thread(work, "aco-usage-settlement");
        thread.setDaemon(true);
        return thread;
    });
    final Set<Long> queued = new HashSet<>();
    final LinkedHashMap<Long, Long> requested = new LinkedHashMap<>();
    final LinkedHashMap<Long, JSONObject> snapshots = new LinkedHashMap<>();
    private long homeSession = -1, homeRefreshAt, nextHomeRefresh;
    private Double homePower;
    private long completedHomeId = -1;
    private RetryGate homeRetry = new RetryGate();

    UsageSettlement(Main host) {
        this.host = host;
    }

    static boolean isUsageRead(String action) {
        return Arrays.asList("screen_usage", "screen_off_spans", "hour_apps", "hour_energy", "interval_apps").contains(action);
    }

    JSONObject read(JSONObject request) throws Exception {
        JSONArray args = request.optJSONArray("args");
        long id = args == null ? -1 : args.optLong(0, -1);
        synchronized (host.mutex) {
            DaemonServer.requireRequestStart(request);
            request(id);
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            long revision = host.deferred.appRevision(id);
            JSONObject answer = host.server.dispatch(request);
            if (revision == host.deferred.appRevision(id)) return answer;
        }
        throw new IOException("应用统计正在更新，请稍后重试。");
    }

    // Called under the sampler mutex. Explicit detail reads keep their on-demand behavior.
    boolean homeRetryBlocked(long id) {
        long now = SystemClock.elapsedRealtime();
        boolean interactive = host.screenStateAvailable() && host.normalTrack.sampling.interactive;
        return !host.deferred.captureSchedule.retry.ready(now, interactive)
            || (completedHomeId == id && !homeRetry.ready(now, interactive));
    }

    boolean homeSettling(long id) {
        if (queued.contains(id)) return true;
        // The shared query can outlive the settlement worker's bounded wait.
        if (host.deferred.eventRead == null || host.deferred.eventRead.isDone()) return false;
        for (DeferredStats.Pending item : host.deferred.eventBatch) if (item.id == id) return true;
        return false;
    }

    void requestHome(long id) {
        if (homeRetryBlocked(id) || homeSettling(id)) return;
        if (completedHomeId != id) {
            completedHomeId = id;
            homeRetry = new RetryGate();
        }
        request(id, homeRetry);
    }

    void request(long id) {
        request(id, null);
    }

    private void request(long id, RetryGate retry) {
        if (id < 1 || host.stopping || queued.contains(id) || queued.size() >= 8) return;
        long now = SystemClock.elapsedRealtime(), last = requested.getOrDefault(id, Long.MIN_VALUE / 2);
        if (now - last < 2000) return;
        boolean pending = host.deferred.pendingSamples(id) || host.deferred.readyTail(id, System.currentTimeMillis());
        if (!pending && (now - last < 60000 || !host.deferred.hasLegacyIntervals(id))) return;
        requested.remove(id);
        requested.put(id, now);
        if (requested.size() > 64) requested.remove(requested.keySet().iterator().next());
        queued.add(id);
        try {
            worker.execute(() -> settleViewed(id, retry));
        } catch (RejectedExecutionException shuttingDown) {
            queued.remove(id);
        }
    }

    // Home only needs the screen-on average. Never load the app list or the curve here.
    void attachHomeEstimate(JSONObject packet, RecordTrack track, long now) throws JSONException {
        long id = track.session;
        if (homeSession != id || now >= nextHomeRefresh) {
            homeSession = id;
            homeRefreshAt = now;
            nextHomeRefresh = now + RecordTrack.summaryInterval(now - track.startElapsed);
            try {
                request(id);
                double average = host.deferred.drainSummary(id).getJSONObject(0).optDouble("avgPower");
                homePower = BatteryService.nullable(average);
            } catch (Exception error) {
                // A missing estimate must not interrupt the live battery stream.
                homePower = null;
                FallbackDiagnostics.record("首页亮屏功耗", error);
            }
        }
        packet.put("estimateAt", homeRefreshAt).put("screenOnAvgPower", homePower);
    }

    JSONObject snapshot(long id) throws Exception {
        JSONObject snapshot = snapshots.get(id);
        if (snapshot == null || snapshot.getLong("statsVersion") != host.statsVersion) {
            snapshot = new JSONObject().put("statsVersion", host.statsVersion).put("apps", host.deferred.apps(id)).put("drainSummary", host.deferred.drainSummary(id));
            snapshots.remove(id);
            snapshots.put(id, snapshot);
            if (snapshots.size() > 4) snapshots.remove(snapshots.keySet().iterator().next());
        }
        return snapshot;
    }

    void attach(JSONObject packet, long id) throws Exception {
        JSONObject snapshot = snapshot(id);
        packet.put("apps", snapshot.getJSONArray("apps")).put("drainSummary", snapshot.getJSONArray("drainSummary"))
            .put("usagePending", host.deferred.pending(id) || queued.contains(id));
    }

    static void omitRepeated(JSONObject packet, Map<Long, Long> sent) throws JSONException {
        if (packet == null || !packet.has("apps")) return;
        JSONObject row = packet.optJSONObject("record");
        if (row == null) return;
        long id = row.getLong("id"), revision = packet.getLong("statsVersion");
        if (Objects.equals(sent.put(id, revision), revision)) {
            packet.remove("apps");
            packet.remove("drainSummary");
        }
        if (sent.size() > 4) sent.remove(sent.keySet().iterator().next());
    }

    private void settleViewed(long id, RetryGate retry) {
        long startedWall = System.currentTimeMillis();
        boolean incomplete = true;
        try {
            // One system event read is shared with periodic capture and other views.
            // Wait for it outside the sampler mutex, then plan attribution from SQLite.
            for (int pass = 0; pass < 2; pass++) {
                FutureTask<List<Core.Event>> task;
                boolean includesRecord;
                synchronized (host.mutex) {
                    if (host.stopping) return;
                    if (retry != null && homeRetryBlocked(id)) {
                        // A shared event read may have failed while this request was queued.
                        retry = null;
                        return;
                    }
                    host.deferred.captureAsync(true, id);
                    task = host.deferred.eventRead;
                    if (task == null) break;
                    includesRecord = false;
                    for (DeferredStats.Pending item : host.deferred.eventBatch) if (item.id == id) { includesRecord = true; break; }
                }
                try {
                    task.get(8, TimeUnit.SECONDS);
                } catch (TimeoutException slow) {
                    // Keep the read alive. Its eventual result determines success or backoff.
                    retry = null;
                    break;
                } catch (ExecutionException failed) {
                    /* Capture harvest reports the underlying cause. */
                }
                synchronized (host.mutex) {
                    if (host.stopping) return;
                    host.deferred.captureAsync(false, 0);
                }
                if (includesRecord) break;
            }
            DeferredStats.Settlement result = host.deferred.plan(id, true);
            synchronized (host.mutex) {
                if (host.stopping) return;
                host.deferred.commit(result);
                // Capture failures can be absorbed by DeferredStats. Check outstanding work,
                // excluding the normal wait for late events at the end of a discharge.
                if (retry != null) incomplete = host.deferred.pendingSamples(id)
                    || host.deferred.readyTail(id, startedWall) && host.deferred.pending(id);
            }
            if (!host.stopping) host.deferred.legacyIntervalApps(id);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception error) {
            if (!host.stopping) FallbackDiagnostics.record("应用耗电结算", error);
        } finally {
            synchronized (host.mutex) {
                if (retry != null && !host.stopping) {
                    if (incomplete) retry.failed(SystemClock.elapsedRealtime(), 60_000);
                    else retry.reset();
                }
                queued.remove(id);
            }
        }
    }

    void shutdown() {
        worker.shutdownNow();
    }
}
