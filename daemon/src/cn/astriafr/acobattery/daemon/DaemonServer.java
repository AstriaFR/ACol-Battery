package cn.astriafr.acobattery.daemon;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.SystemClock;
import cn.astriafr.acobattery.common.ErrorLogStore;
import cn.astriafr.acobattery.common.FallbackDiagnostics;
import cn.astriafr.acobattery.common.FriendlyError;
import cn.astriafr.acobattery.common.OperationTimeout;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.Semaphore;
import static cn.astriafr.acobattery.daemon.BatteryService.*;
import static cn.astriafr.acobattery.daemon.MonitorAppearance.*;

/** LocalSocket IPC server, request dispatcher and live frontend watch streams. */
final class DaemonServer {
    static final String SOCKET = "cn.astriafr.aco_battery_app.v1";
    private static final int DETAIL_WATCH_MODE = 0, SETTINGS_WATCH_MODE = 4, HOME_WATCH_MODE = 5, SUMMARY_WATCH_MODE = 6;
    static final int BATTERY_INFO_WATCH_MODE = 1, BATTERY_INFO_STREAM_TIMEOUT_MS = 30_000;
    private static final int ACCELERATION_WATCH_MODE = 7;
    private static final long LIVE_READING_REFRESH_MS = 1000;

    private final Main host;
    // Separate observer: opening Settings must not change the controller's sampling cadence.
    private final ChargingTemperatureRegion displayRegion=new ChargingTemperatureRegion();
    private volatile DailyUsage dailyUsage;
    private final Semaphore rpcSlots = new Semaphore(8);
    private final Semaphore watchSlots = new Semaphore(8);

    DaemonServer(Main host) {
        this.host = host;
    }

    static void requireRequestStart(JSONObject request) throws java.net.SocketTimeoutException {
        OperationTimeout.requireStartBefore(request.optLong(OperationTimeout.START_BEFORE, 0), SystemClock.elapsedRealtime());
    }

    static String boundedLine(Reader in, int limit) throws IOException {
        StringBuilder b = new StringBuilder();
        int ch;
        while ((ch = in.read()) != -1 && ch != '\n') {
            if (b.length() >= limit) throw new IOException("request too large");
            b.append((char) ch);
        }
        return ch == -1 && b.length() == 0 ? null : b.toString();
    }

    static void client(String[] args) {
        try (LocalSocket socket = new LocalSocket()) {
            JSONObject req = new JSONObject().put("action", args.length > 0 ? args[0] : "status");
            JSONArray p = new JSONArray();
            for (int i = 1; i < args.length; i++) p.put(args[i]);
            req.put("args", p);
            socket.connect(new LocalSocketAddress(SOCKET, LocalSocketAddress.Namespace.ABSTRACT));
            socket.setSoTimeout(OperationTimeout.MAX_MS);
            socket.getOutputStream().write((req.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            System.out.println(boundedLine(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8), 8_000_000));
        } catch (Throwable e) {
            System.out.println("{\"ok\":false,\"error\":\"记录服务未运行，请确认模块已启用并重启手机\"}");
        }
    }

    private JSONObject monitorAppearanceResult(JSONObject out, MonitorAppearance appearance) throws JSONException {
        return out.put("fastEnabled", host.fastEnabled).put("values", appearance.values()).put("order", appearance.order)
            .put("burnInShift", host.powerIndicator.burnInShift());
    }

    void serve() {
        try (LocalServerSocket server = new LocalServerSocket(SOCKET)) {
            while (true) {
                LocalSocket socket = server.accept();
                if (!rpcSlots.tryAcquire()) {
                    socket.close();
                    continue;
                }
                Thread client = new Thread(() -> {
                    boolean holdsRpc = true, holdsWatch = false;
                    try (LocalSocket connection = socket) {
                        connection.setSoTimeout(10000);
                        if (connection.getPeerCredentials().getUid() != 0) return;
                        BufferedReader in = new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8));
                        JSONObject req = new JSONObject(boundedLine(in, 8192));
                        String action = req.optString("action");
                        if ("watch".equals(action)) {
                            if (!watchSlots.tryAcquire()) {
                                connection.getOutputStream().write("{\"ok\":false,\"error\":\"后台实时订阅过多，请稍后重试。\"}\n".getBytes(StandardCharsets.UTF_8));
                                return;
                            }
                            holdsWatch = true;
                            rpcSlots.release();
                            holdsRpc = false;
                            watchFrontend(connection, req.optJSONArray("args"));
                            return;
                        }
                        JSONObject answer;
                        try {
                            requireRequestStart(req);
                            if ("app_icon".equals(action)||"app_labels".equals(action)) {
                                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                                answer = AppMetadata.read(host.ctx, req.optJSONArray("args"),"app_labels".equals(action));
                            } else if ("daily_usage".equals(action)) {
                                DailyUsage history = dailyUsage;
                                if (history == null) {
                                    synchronized (this) {
                                        if (dailyUsage == null) dailyUsage = new DailyUsage(host.ctx);
                                        history = dailyUsage;
                                    }
                                }
                                JSONArray args = req.optJSONArray("args");
                                if (args == null || args.length() != 3) throw new IOException("使用情况参数无效");
                                answer = history.read(args.getLong(0), args.getLong(1), args.getString(2));
                            } else if ("home_discharge_usage".equals(action)) {
                                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                                answer = dispatch(req);
                            } else if (UsageSettlement.isUsageRead(action)) answer = host.usageSettlement.read(req);
                            else if (action.equals("charge_integral")) {
                                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                                JSONArray args = req.optJSONArray("args");
                                if (args == null || args.length() != 3) throw new IOException("充电记录参数无效。");
                                answer = host.store.chargeIntegral(args.getLong(0), args.getLong(1), args.getLong(2));
                            } else if (action.equals("detail_curve") || action.equals("export_points") || action.equals("performance") || action.equals("battery_history_detail") ||
                                action.equals("battery_history") || action.equals("battery_history_trend") || action.equals("oplus_votes") || action.equals("cool_down_details")) answer = dispatch(req);
                            else if (action.equals(ReserveSoc.ACTION) || action.equals(WirelessCharging.ACTION) || action.equals("set_oplus_vote") || action.equals("reset_oplus_votes")
                                || action.equals("set_charging_mode") || action.equals("set_advanced_auto_restore")
                                || action.equals(AdvancedCharging.ACTION) || action.equals(ChargingThermal.ACTION) || action.equals(Pd20W.SET) || action.equals(AdvancedRestore.UPGRADE_ACTION)) {
                                synchronized (host.advancedRestore) {
                                    answer = dispatch(req);
                                }
                            } else synchronized (host.mutex) {
                                answer = dispatch(req);
                            }
                        } catch (Throwable e) {
                            answer = new JSONObject().put("ok", false).put("error", FriendlyError.message(e));
                        }
                        connection.getOutputStream().write((answer.toString() + "\n").getBytes(StandardCharsets.UTF_8));
                    } catch (Exception e) {
                        System.err.println("IPC: " + e);
                    } finally {
                        if (holdsRpc) rpcSlots.release();
                        if (holdsWatch) watchSlots.release();
                    }
                }, "curve-frontend");
                client.setDaemon(true);
                client.start();
            }
        } catch (Exception e) {
            e.printStackTrace();
            System.exit(1);
        }
    }

    void watchFrontend(LocalSocket socket, JSONArray args) throws Exception {
        // The activity opens a live stream on resume. Verify stale screen-off
        // state before the pause guard can close that stream immediately.
        synchronized (host.mutex) {
            host.recoverScreenOn();
        }
        int mode = args == null ? 0 : args.optInt(2, 0);
        if (mode == ACCELERATION_WATCH_MODE) {
            watchAcceleration(socket);
            return;
        }
        if (mode == BATTERY_INFO_WATCH_MODE) {
            watchBatteryInfo(socket, args.optInt(3, 1) == 1, args.optInt(4, 0) == 1);
            return;
        }
        if (mode == SETTINGS_WATCH_MODE) {
            watchSettings(socket);
            return;
        }
        boolean summaryOnly = mode == 3 || mode == HOME_WATCH_MODE || mode == SUMMARY_WATCH_MODE;
        long refreshMs = mode == HOME_WATCH_MODE || mode == DETAIL_WATCH_MODE ? LIVE_READING_REFRESH_MS : 1000;
        boolean includeList = args == null || args.optInt(5, 1) == 1;
        long id = args == null ? 0 : Math.max(0, args.optLong(0, 0)), after = args == null ? -1 : Math.max(-1, args.optLong(1, -1));
        boolean pinned = mode == DETAIL_WATCH_MODE && id > 0 && args.optInt(6, 0) == 1;
        long began = SystemClock.elapsedRealtime(), lastList = 0, lastSettings = -1, normalId = -1, normalAfter = -1;
        Map<Long, Long> sentUsage = new LinkedHashMap<>();
        ChargingHandshake.Live adapter = mode == HOME_WATCH_MODE ? ChargingHandshake.SYSTEM.new Live() : null;
        // A bounded lease also closes an orphaned stream if a renderer dies before receiving its PID.
        while (!host.requestsPaused() && SystemClock.elapsedRealtime() - began < 300000) {
            long started = SystemClock.elapsedRealtime();
            JSONObject packet;
            Core.Reading homeReading = null;
            long chargeStart = -1;
            boolean more = false;
            synchronized (host.mutex) {
                long preferred = host.preferredSession();
                JSONObject previous = null;
                boolean changed = !pinned && id != preferred;
                if (!summaryOnly && changed && id > 0) previous = live(new JSONArray().put(id).put(after).put(0).put(0).put(preferred + 1)).put("recordId", id);
                if (changed) {
                    id = preferred;
                    after = -1;
                }
                packet = live(new JSONArray().put(summaryOnly ? 0 : Math.max(0, id)).put(after).put(0).put(0).put(preferred + 1), mode != SUMMARY_WATCH_MODE);
                // Game recording can be preferred while the ordinary discharge continues.
                if (adapter != null && host.normalTrack.sampling.interactive) {
                    homeReading = host.uiReading;
                    RecordTrack normal = host.normalTrack;
                    if (normal.state == 1 && normal.session > 0) chargeStart = normal.startElapsed;
                    if (host.recordingEnabled && normal.state == 0 && normal.session > 0 &&
                            homeReading != null && homeReading.onlineKnown && !homeReading.online) {
                        host.usageSettlement.attachHomeEstimate(packet, normal, started);
                    }
                }
                if (pinned) packet.put("recordId", id);
                if (pinned && id==host.normalTrack.session && host.normalTrack.state==1)
                    packet.put("chargeEventRevision",host.store.chargeEventRevision);
                if (previous != null) packet.put("previous", previous);
                if (normalId > 0 && normalId != host.normalTrack.session) {
                    packet.put("parallelPrevious", live(new JSONArray().put(normalId).put(normalAfter).put(0).put(0).put(preferred + 1)));
                    normalId = -1;
                    normalAfter = -1;
                }
                if (!summaryOnly && !pinned && host.gameTrack.session > 0 && host.normalTrack.session > 0) {
                    if (normalId != host.normalTrack.session) {
                        normalId = host.normalTrack.session;
                        normalAfter = -1;
                    }
                    JSONObject parallel = live(new JSONArray().put(host.normalTrack.session).put(normalAfter).put(0).put(0).put(preferred + 1));
                    JSONArray normalPoints = parallel.optJSONArray("points");
                    if (normalPoints != null && normalPoints.length() > 0) normalAfter = normalPoints.getJSONArray(normalPoints.length() - 1).getLong(0);
                    packet.put("parallel", parallel);
                    more = !parallel.isNull("nextAfter");
                } else {
                    normalId = -1;
                    normalAfter = -1;
                }

                if (includeList && (lastList == 0 || changed || lastSettings != host.settingsVersion || started - lastList >= 15000)) {
                    int small = args == null ? 0 : args.optInt(4, 0);
                    JSONObject page = dispatch(new JSONObject().put("action", "list").put("args", new JSONArray().put(small).put(0)));
                    packet.put("records", page.getJSONArray("records")).put("total", page.getInt("total")).put("totalRecords", page.getInt("totalRecords")).put("listSmall", small);
                    packet.put("listVersion", host.settingsVersion);
                    lastList = started;
                    lastSettings = host.settingsVersion;
                }
                JSONArray points = packet.optJSONArray("points");
                if (points != null && points.length() > 0) after = points.getJSONArray(points.length() - 1).getLong(0);
                more |= !packet.isNull("nextAfter");
            }
            // Read optional adapter nodes outside the recorder lock, only for the visible home screen.
            if (adapter != null) {
                if (homeReading != null && homeReading.onlineKnown && homeReading.online) {
                    JSONObject reading = packet.getJSONObject("status").getJSONObject("reading");
                    adapter.append(reading, started, chargeStart, homeReading.chargingType, homeReading.wiredOffline,
                        homeReading.wiredVbusMv, null);
                } else adapter.reset();
            }
            UsageSettlement.omitRepeated(packet, sentUsage);
            for (String key : new String[]{"previous", "parallel", "parallelPrevious"}) UsageSettlement.omitRepeated(packet.optJSONObject(key), sentUsage);
            socket.getOutputStream().write((packet.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            if (!more) Thread.sleep(Math.max(100, refreshMs - (SystemClock.elapsedRealtime() - started)));
        }
    }

    private void watchAcceleration(LocalSocket socket) throws Exception {
        long began = SystemClock.elapsedRealtime(), revision = -1, sentAt = 0;
        while (!host.requestsPaused() && SystemClock.elapsedRealtime() - began < 300000) {
            JSONObject readings = host.chargingAcceleration.awaitReadings(revision, sentAt, host::requestsPaused);
            if (readings == null) return;
            sentAt = SystemClock.elapsedRealtime();
            revision = readings.getLong("controlRevision");
            JSONObject packet = new JSONObject().put("ok", true).put("chargeThermal", readings);
            socket.getOutputStream().write((packet.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    private void watchSettings(LocalSocket socket) throws Exception {
        long began = SystemClock.elapsedRealtime();
        while (!host.requestsPaused() && SystemClock.elapsedRealtime() - began < 300000) {
            JSONObject packet;
            long version;
            synchronized (host.mutex) {
                version = host.settingsVersion;
                packet = new JSONObject().put("ok", true).put("status", status(false));
            }
            socket.getOutputStream().write((packet.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            // A tile can change a switch during the socket write, before this reader starts waiting.
            synchronized (host.mutex) {
                if (version == host.settingsVersion) host.mutex.wait(2000);
            }
        }
    }

    private final ChargerDetails.Capabilities chargerCapabilities=new ChargerDetails.Capabilities();
    void watchBatteryInfo(LocalSocket socket, boolean snapshot, boolean more) throws Exception {
        try (ChargerDetails details = more ? new ChargerDetails(chargerCapabilities) : null) {
            streamBatteryInfo(socket, snapshot, details);
        }
    }

    private void streamBatteryInfo(LocalSocket socket, boolean snapshot, ChargerDetails details) throws Exception {
        boolean more = details != null;
        long began = SystemClock.elapsedRealtime();
        String sentSnapshot = null;
        BatteryInfoUse use = more ? BatteryInfoUse.MORE : BatteryInfoUse.DASHBOARD;
        BatteryService.MoreProfileCache profileCache=more?new BatteryService.MoreProfileCache():null;
        ChargingHandshake.Live adapter = more ? null : ChargingHandshake.SYSTEM.new Live();
        boolean includeSnapshot = snapshot;
        ShellTemperature.Sampler shellSampler = more ? null : new ShellTemperature.Sampler(Paths.get("/sys/class/thermal"));
        while (!host.requestsPaused() && SystemClock.elapsedRealtime() - began < 300000) {
            long started = SystemClock.elapsedRealtime();
            JSONObject packet = new JSONObject().put("ok",true);
            boolean compensationFloor,doubleCellCurrent,halfChargeCurrent;
            long chargeStart;
            int cellCount;
            synchronized (host.mutex) {
                cellCount = host.cellProfile.count;
                doubleCellCurrent = host.cellProfile.doubleCellCurrent;
                halfChargeCurrent = host.cellProfile.halveCharging();
                compensationFloor = host.batteryCompensationFloor;
                RecordTrack normal = host.normalTrack;
                chargeStart = normal.state == 1 && normal.session > 0 ? normal.startElapsed : -1;
                packet.put("status",new JSONObject().put("ok", true).put("state", normal.state)
                    .put("session", host.preferredSession()).put("cellCount", cellCount)
                    .put("interactive", normal.sampling.interactive).put("settings", host.settings));
            }
            Map<String, String> batteryLog = readBatteryLog();
            // Both pages maintain the foreground FCC estimate. Only the dashboard needs live electrical data.
            Core.Reading reading = more ? new Core.Reading() : readBatteryInfoGauge(host.ctx, cellCount, batteryLog);
            if (more) reading.elapsed = started;
            readRemainingCapacity(host.ctx, reading);
            boolean charging = Boolean.TRUE.equals(ChargingLog.isCharging(batteryLog));
            if (!more) {
                Integer temperature = readChargingBatteryTemperature(batteryLog);
                reading.temp = temperature == null ? Double.NaN : temperature / 10.0;
                if (halfChargeCurrent) {
                    PowerInputs.Result power = online(host.ctx);
                    reading.onlineKnown = power.known;
                    reading.online = power.online;
                }
                JSONObject liveReading = readingJson(reading,doubleCellCurrent,halfChargeCurrent).put("charging",charging);
                Integer shellTemp = shellSampler.read(started,batteryLog.get("shell_temp")).control;
                if (shellTemp != null) liveReading.put("shellTemp", shellTemp / 10.0);
                boolean wired = adapter.append(liveReading, started, chargeStart, integer(batteryLog.get("charge_type")),
                    "0".equals(batteryLog.get("wired_online")), Double.NaN, batteryLog);
                if (wired) liveReading.put("accelerationSetCurrent", host.chargingAcceleration.liveSetCurrentMa());
                packet.getJSONObject("status").put("reading",liveReading);
            }
            if (includeSnapshot) {
                JSONObject info = host.battery.batteryInfo(use, compensationFloor, Double.NaN, batteryLog,profileCache);
                host.battery.foregroundFcc(info, batteryLog, reading, charging);
                if (!more) info.put("recordFcc", jsonValue(host.store.latestRecordFcc()));
                else info.put("chargerDetails", details.sample(batteryLog, host.chargerLogStart));
                String encoded = info.toString();
                if (!encoded.equals(sentSnapshot)) {
                    packet.put("batteryInfo", info);
                    sentSnapshot = encoded;
                }
            }
            includeSnapshot = true;
            socket.getOutputStream().write((packet.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            Thread.sleep(Math.max(100, LIVE_READING_REFRESH_MS - (SystemClock.elapsedRealtime() - started)));
        }
    }

    JSONObject dispatch(JSONObject req) throws Exception {
        requireRequestStart(req);
        String action = req.getString("action");
        JSONArray p = req.optJSONArray("args");
        if (p == null) p = new JSONArray();
        JSONObject o = new JSONObject().put("ok", true);
        if ("home_discharge_usage".equals(action)) {
            if (p.length()!=0) throw new IOException("Invalid home discharge usage request");
            // -1: select last completed discharge; 0: no confirmed current selection.
            final long selected;
            synchronized (host.mutex) {
                if (host.stopping) selected=0;
                else if (!host.recordingEnabled) {
                    // While paused the live home watch still samples the real input.
                    Core.Reading live=host.uiReading;
                    selected=live!=null&&live.onlineKnown&&live.online&&
                        SystemClock.elapsedRealtime()-live.elapsed<3000?-1:0;
                } else if (!host.powerReady || !host.powerError.isEmpty()) selected=0;
                else {
                    Core.Reading candidate=host.candidate;
                    boolean online=candidate!=null&&candidate.onlineKnown?candidate.online:host.stableOnline;
                    selected=online?-1:host.normalTrack.state==0?Math.max(0,host.normalTrack.session):0;
                }
            }
            JSONObject usage = host.deferred.homeDischargeUsage(selected);
            // Queue the exact completed record we just read. Keep chart aggregation outside the sampler lock.
            if (usage.optBoolean("usagePending")) {
                long id = usage.getLong("recordId");
                synchronized (host.mutex) {
                    if (!host.requestsPaused()) host.usageSettlement.requestHome(id);
                    usage.put("settling", host.usageSettlement.homeSettling(id));
                    usage.put("retryDeferred", host.usageSettlement.homeRetryBlocked(id));
                }
            }
            return usage;
        }
        if (action.equals(Pd20W.STATUS)) {
            if(p.length()!=0)throw new IOException("普通充电加速参数无效。");
            return host.pd20w.snapshot(host.cellProfile.confirmedCount());
        }
        if (action.equals(Pd20W.SET)) {
            if(host.stopping||p.length()!=1||!p.optString(0).matches("[01]"))throw new IOException("普通充电加速参数无效。");
            try{
                host.advancedRestore.setOrdinaryAcceleration(host.cellProfile.confirmedCount(),p.optString(0).equals("1"));
            }finally{host.wakeCollector();}
            return o;
        }
        if (action.equals(ReserveSoc.ACTION)) {
            if(host.stopping||p.length()!=1)throw new IOException("预留电量设置无效");
            host.advancedRestore.setReserveSoc(p.getString(0));
            return o;
        }
        if (action.equals(WirelessCharging.ACTION)) {
            if(host.stopping||p.length()!=2)throw new IOException("无线充电参数无效");
            ChargingHandshake.SYSTEM.wls.set(p.getString(0),p.getString(1));
            return o;
        }
        if (action.equals("oplus_votes")) {
            boolean enteringSettings=p.length()==1&&"1".equals(p.optString(0));
            if (p.length()!=0&&!enteringSettings)throw new IOException("参数无效。");
            JSONObject nodes=OplusVotes.snapshot();
            o.put("wireless",ChargingHandshake.SYSTEM.wls.settings());
            String batteryType=readBatteryType();
            JSONObject decrement=nodes.optJSONObject("FV_DEC");
            if(decrement!=null&&decrement.optInt("effective",-1)>=0)
                decrement.put("factoryMv",ChargingFloatVoltage.factoryDecMv(batteryType));
            if(enteringSettings){
                o.put("recommendedFvMax",ChargingFloatVoltage.recommendation(batteryType));
                o.put("ufcsWarmDeciC",ProtocolVoltageCurve.warmBoundary(OplusVotes.Node.UFCS_CURR,batteryType));
                o.put("ppsWarmDeciC",ProtocolVoltageCurve.warmBoundary(OplusVotes.Node.PPS_CURR,batteryType));
                int[] fullCharge=ChargingFloatVoltage.fullChargeSummary(batteryType,
                    decrement==null?-1:decrement.optInt("effective",-1));
                if(fullCharge!=null)o.put("fullChargeThreshold",new JSONObject()
                    .put("normalMv",fullCharge[0]).put("boundaryDeciC",fullCharge[1]).put("dropMv",fullCharge[2]));
                o.put("fastDropSocMv",readFastDropSocVoltage(batteryType));
                o.put("reserveSocStock",ReserveSoc.stock());
            }
            o.put("reserveSoc",host.advancedRestore.reserveSnapshot(batteryType,enteringSettings));
            o.put("currentTempRegion",displayRegion.currentLabel());
            o.put("nodes",nodes).put("highDesignCapacity", host.battery.usesLowVoltageProfile())
                .put("batteryType", optionalText(batteryType))
                .put("advancedAutoRestore", host.advancedRestore.enabled()).put("hasAdvancedTargets", host.advancedRestore.hasTargets())
                .put("chargeThermal", host.chargingAcceleration.snapshot(enteringSettings))
                .put("pd20w", host.pd20w.snapshot(host.cellProfile.confirmedCount()));
            synchronized (host.mutex) {
                return host.cellProfile.status(o);
            }
        }
        if(action.equals(AdvancedCharging.ACTION)){
            if(host.stopping||p.length()<1||p.length()>3)throw new IOException("进阶操作无效");
            return o.put("advanced",host.chargingAcceleration.advancedCommand(p.optString(0),p.optString(1),p.optString(2)));
        }
        if (action.equals(ChargingThermal.ACTION)) {
            int count=p.length();
            if(count==2&&"reset".equals(p.optString(0))){
                if(host.stopping)throw new IOException("后台正在关闭。");
                host.chargingAcceleration.resetField(p.optString(1));
                return o.put("chargeThermal",host.chargingAcceleration.snapshot(false));
            }
            if(count==2&&"shellTarget".equals(p.optString(0))){
                if(host.stopping)throw new IOException("后台正在关闭。");
                host.chargingAcceleration.setShellTarget(ShellTemperature.parseTarget(p.optString(1)));
                return o.put("chargeThermal",host.chargingAcceleration.snapshot(false));
            }
            if(count==2&&AdvancedChargeSettings.parse(p.optString(0),p.optString(1))>=0){
                if(host.stopping)throw new IOException("后台正在关闭。");
                host.chargingAcceleration.setAdvancedValue(p.optString(0),p.optString(1));
                return o.put("chargeThermal",host.chargingAcceleration.snapshot(false));
            }
            if(count==2&&("stable".equals(p.optString(0))||"shell".equals(p.optString(0)))){
                String value=p.optString(1);
                if(host.stopping||!value.matches("[01]"))throw new IOException("充电加速设置无效。");
                if("stable".equals(p.optString(0)))host.chargingAcceleration.setStableMode("1".equals(value));
                else host.chargingAcceleration.setShellSimulation("1".equals(value));
                return o.put("chargeThermal",host.chargingAcceleration.snapshot(false));
            }
            String enabled=p.optString(0),target=p.optString(1),originalMaxCurrent=p.optString(2),thirdPartyMaxCurrent=p.optString(3);
            String originalVoltage=p.optString(4),thirdPartyVoltage=p.optString(5);
            boolean keepOriginal=count==6&&"keep".equals(originalVoltage);
            if(host.stopping||count<1||count>6||!enabled.matches("[01]")||count>=2&&!target.matches("[0-9]{3}")||
                count>=3&&!originalMaxCurrent.matches("[0-9]{4,5}")||count>=4&&!thirdPartyMaxCurrent.matches("[0-9]{4,5}")||
                count>=5&&!keepOriginal&&!originalVoltage.matches("[0-9]{4}")||count==6&&!thirdPartyVoltage.matches("[0-9]{4}"))throw new IOException("充电加速设置无效。");
            boolean wasEnabled=host.chargingAcceleration.enabled();
            try{
                boolean enable=enabled.equals("1");
                if(count==1)host.chargingAcceleration.setEnabled(enable);
                else host.chargingAcceleration.configure(enable,Integer.parseInt(target),
                    count>=3?Integer.valueOf(originalMaxCurrent):null,count>=4?Integer.valueOf(thirdPartyMaxCurrent):null,
                    count>=5&&!keepOriginal?Integer.valueOf(originalVoltage):null,count==6?Integer.valueOf(thirdPartyVoltage):null);
            }finally{
                boolean enabledNow=host.chargingAcceleration.enabled();
                if(wasEnabled!=enabledNow){
                    host.advancedRestore.syncOrdinaryAcceleration(enabledNow?host.cellProfile.confirmedCount():0,false,false);
                    if(!enabledNow)host.advancedRestore.accelerationDisabled();
                    host.wakeCollector();
                }
            }
            return o.put("chargeThermal",host.chargingAcceleration.snapshot(false));
        }
        if (action.equals("set_advanced_auto_restore")) {
            if (host.stopping || p.length() != 1 || !p.optString(0).matches("[01]")) throw new IOException("参数无效。");
            host.advancedRestore.setEnabled(p.optString(0).equals("1"));
            return o.put("advancedAutoRestore", host.advancedRestore.enabled());
        }
        if (action.equals("cool_down_details")) {
            if (p.length() != 0) throw new IOException("参数无效。");
            return o.put("details", OplusVotes.coolDownDetails());
        }
        if (action.equals("reset_oplus_votes")) {
            if (host.stopping || p.length() != 0) throw new IOException("暂时无法恢复参数设置。");
            return o.put("failed",host.advancedRestore.reset());
        }
        if (action.equals(AdvancedRestore.UPGRADE_ACTION)) {
            long versionCode=p.optLong(0,0);
            if(host.stopping||p.length()!=2||versionCode<=0)throw new IOException("升级参数无效。");
            host.advancedRestore.restoreUpgradeDefaults(versionCode,p.getBoolean(1));
            return o;
        }
        if (action.equals("set_charging_mode") || action.equals("set_oplus_vote")) {
            try {
                if (host.stopping) throw new IOException("后台正在结束，请稍后重试。");
                if (action.equals("set_charging_mode")) {
                    String option = p.optString(0);
                    if (p.length() != 1 || !option.matches("[0-3]")) throw new IOException("充电模式无效。");
                    host.advancedRestore.setMode(Integer.parseInt(option));
                } else {
                    String value = p.optString(1);
                    if (p.length() != 2 || !value.matches("(?:-?[0-9]{1,5}|stock)")) throw new IOException("参数无效。");
                    host.advancedRestore.apply(OplusVotes.editable(p.optString(0)), value.equals("stock") ? null : Integer.valueOf(value));
                }
                return o;
            } catch (IOException | IllegalArgumentException e) {
                return o.put("ok", false).put("error", e.getMessage());
            }
        }
        if (action.equals("game_metrics")) return host.gameMode.metricsResult(o);
        if (action.equals("set_game_metrics")) {
            try {
                return host.gameMode.setMetrics(o, p);
            } catch (IllegalArgumentException invalid) {
                return o.put("ok", false).put("error", invalid.getMessage());
            }
        }
        if (action.equals("monitor_appearance")) return monitorAppearanceResult(o, host.powerIndicator.appearance());
        if (action.equals(MonitorPosition.SET_SHIFT)) {
            if (host.stopping) throw new IOException("后台正在结束，请稍后重试。");
            String value = p.optString(0);
            if (p.length() != 1 || !value.matches("[01]")) throw new IOException("性能监视器参数无效");
            host.db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES(?,?)",
                new Object[]{MonitorPosition.SHIFT_KEY, value});
            host.powerIndicator.burnInShift("1".equals(value));
            return monitorAppearanceResult(o, host.powerIndicator.appearance());
        }
        if (action.equals("set_monitor_order")) {
            if (host.stopping) throw new IOException("后台正在结束，请稍后重试。");
            MonitorAppearance previous = host.powerIndicator.appearance(), appearance;
            try {
                if (p.length() != 1) throw new IllegalArgumentException("性能监视器显示顺序无效。");
                appearance = previous.withOrder(p.optString(0));
            } catch (IllegalArgumentException invalid) {
                return o.put("ok", false).put("error", invalid.getMessage());
            }
            if (appearance != previous) {
                host.db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES(?,?)", new Object[]{ORDER_KEY, appearance.order});
                host.powerIndicator.appearance(appearance);
            }
            return monitorAppearanceResult(o, appearance);
        }
        if (action.equals("set_monitor_appearance") || action.equals("reset_monitor_appearance") || action.equals("reset_monitor_threshold")) {
            if (host.stopping) throw new IOException("后台正在结束，请稍后重试。");
            MonitorAppearance previous = host.powerIndicator.appearance();
            MonitorAppearance appearance;
            try {
                if (action.equals("reset_monitor_threshold")) {
                    int index = p.optInt(0, -1);
                    if (p.length() != 1 || !(index >= 1 && index <= 3 || index >= 7 && index <= 12)) throw new IllegalArgumentException("阈值设置无效。");
                    JSONArray values = previous.values();
                    values.put(index, MonitorAppearance.DEFAULT.values().get(index));
                    appearance = MonitorAppearance.parse(values, previous.taskFpsCallback).withOrder(previous.order);
                } else appearance = action.equals("reset_monitor_appearance") ? MonitorAppearance.DEFAULT :
                    MonitorAppearance.parse(p, previous.taskFpsCallback).withOrder(previous.order);
            } catch (IllegalArgumentException e) {
                return o.put("ok", false).put("error", e.getMessage());
            }
            // The monitor and the game recorder share one FPS source.
            if (host.fastEnabled && appearance.taskFpsCallback != previous.taskFpsCallback) {
                if (!action.equals("reset_monitor_appearance")) throw new IOException("请先结束游戏记录再修改帧率采样方式。");
                appearance = appearance.withTaskFpsCallback(previous.taskFpsCallback);
            }
            boolean shift = action.equals("reset_monitor_appearance") ? MonitorPosition.DEFAULT_SHIFT : host.powerIndicator.burnInShift();
            host.db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES('monitor_appearance',?),('monitor_task_fps_callback',?),(?,?),(?,?)",
                new Object[]{appearance.appearanceValues().toString(), appearance.taskFpsCallback ? "1" : "0",
                    ORDER_KEY, appearance.order, MonitorPosition.SHIFT_KEY, shift ? "1" : "0"});
            boolean enablingPower = !previous.shows(POWER) && appearance.shows(POWER);
            host.powerIndicator.burnInShift(shift);
            host.powerIndicator.appearance(appearance);
            host.gameMode.syncFpsSource();
            if (enablingPower) host.updateGaugeInterval();
            host.wakeCollector();
            return monitorAppearanceResult(o, appearance);
        }
        if (action.equals("set_power_display")) {
            if (host.stopping) throw new IOException("后台正在结束，请稍后重试。");
            if (p.length() != 1 || (p.getInt(0) != 0 && p.getInt(0) != 1)) throw new IOException("性能监视器参数无效");
            boolean enabled = p.getInt(0) == 1;
            host.savePowerDisplayEnabled(enabled);
            host.powerIndicator.enabled(enabled);
            if (enabled) host.updateGaugeInterval();
            host.settingsVersion++;
            host.notifySettingsChanged();
            host.wakeCollector();
            return o.put("powerDisplayEnabled", enabled).put("powerDisplayError", host.powerIndicator.error()).put("settings", host.settings);
        }
        if (action.equals("set_recording")) return host.setRecording(p.optInt(0, 0) == 1);
        if (action.equals("set_discharge_notification")) return host.settingsStore.setDischargeNotification(p);
        if (action.equals("set_cell_count")) return host.cellProfile.set(o, p);
        if (action.equals(CellProfile.SET_DOUBLE_CURRENT)) return host.cellProfile.setDoubleCurrent(o, p);
        if (action.equals(CellProfile.SET_HALF_CURRENT)) return host.cellProfile.setHalfCurrent(o, p);
        if (action.equals("set_fast")) {
            if (p.length() != 1 || (p.getInt(0) != 0 && p.getInt(0) != 1)) throw new IOException("游戏模式参数无效");
            return host.gameMode.setFast(p.getInt(0) == 1, p.getInt(0) == 1 ? "fast_started" : "fast_stopped");
        }
        if (action.equals("shutdown")) {
            String reason = p.optString(0);
            host.requestStop("app_uninstalled".equals(reason) || "data_maintenance".equals(reason) ? reason : "service_updated");
            return o;
        }
        if (action.equals("settings")) {
            return host.cellProfile.status(o).put("settings", host.settings).put("recordingEnabled", host.recordingEnabled)
                .put("recordingProblem", host.recordingProblem).put("fastEnabled", host.fastEnabled)
                .put("powerDisplayEnabled", host.powerIndicator.state.enabled).put("powerDisplayError", host.powerIndicator.error());
        }
        if (action.equals("default_settings")) return o.put("settings", host.settingsStore.defaults());
        if (action.equals("reset_settings")) {
            if (p.length() != 0) throw new IOException("恢复默认设置参数无效");
            return host.settingsStore.reset();
        }
        if (action.equals("set_settings")) return host.settingsStore.save(p);
        if (action.equals("set_setting") || action.equals("reset_setting")) return host.settingsStore.change(p, action.equals("reset_setting"));
        if (action.equals("grow_chart_ranges")) return host.settingsStore.growChartRanges(o, p);
        if (RecordRetention.handles(action)) {
            if (host.stopping) throw new IOException("后台正在结束，请稍后重试。");
            JSONObject result = host.store.retention.dispatch(action, p, o);
            if (result.optInt("removed") > 0) host.recorder.invalidatePrunedRecords();
            return result;
        }
        if (action.equals("cache_records")) return host.store.cacheRecords(p);
        if (action.equals("live")) return live(p);
        if (action.equals("status")) return status();
        if (action.equals("diagnostics")) return o.put("native", Main.waitDiagnostics()+host.wakeLock.diagnostics()).put("entries", FallbackDiagnostics.snapshot());
        if (action.equals("error_logs")) return new ErrorLogStore(new File(host.data, "error-logs")).list(p.optInt(0, 0), 40).put("ok", true);
        if (action.equals("clear_error_logs")) {
            new ErrorLogStore(new File(host.data, "error-logs")).clear();
            return o;
        }
        if (action.equals("error_log")) return o.put("report", new ErrorLogStore(new File(host.data, "error-logs")).read(p.optString(0)));
        if (action.equals("battery_history_record")) {
            if (p.length() != 0) throw new IOException("手动记录参数无效");
            return o.put("item", host.store.recordBatteryHistory(host.battery.batteryInfoSnapshot(host.batteryCompensationFloor), System.currentTimeMillis()));
        }
        if (Arrays.asList("battery_history", "battery_history_detail", "battery_history_delete", "battery_history_trend").contains(action)) return host.store.history(action, p);
        if (action.equals("list")) return host.store.list(p, host.settings.optInt("hidePct", SettingsStore.DEFAULT_HIDE_PCT), host.settingsVersion);
        long id = p.optLong(0, -1);
        if (id < 1) throw new IOException("无效记录 ID");
        if (action.equals("charge_events")) {
            if(p.length()!=2||p.getLong(1)<0)throw new IOException("无效事件序号");
            return host.store.chargeEvents(id,p.getLong(1));
        }
        if (action.equals("detail_curve")) {
            JSONObject head;
            synchronized (host.mutex) {
                requireRequestStart(req);
                head = detailHeader(o, id);
                if (head.getJSONObject("record").optInt("active") != 0) return detailCurve(head, p, id, true, true);
            }
            // Completed curves are read through SQLite WAL without blocking the recorder or usage reads.
            detailCurve(head, p, id, false, true);
            if (host.store.detailRecord(id) == null) throw new IOException("记录不存在或已删除");
            return head;
        }
        if (action.equals("settle_usage")) {
            host.usageSettlement.request(id);
            host.usageSettlement.attach(o, id);
            return o.put("statsVersion", host.statsVersion).put("statsEpoch", host.statsEpoch).put("appRevision", host.deferred.appRevision(id)).put("settling", host.usageSettlement.queued.contains(id));
        }
        if (action.equals("hour_apps")) return host.deferred.hourApps(id, p.optLong(1, 0), p.optLong(2, 0), p.optInt(3, 0) == 1);
        if (action.equals("interval_apps")) return host.deferred.intervalApps(id, p.optLong(1, 0));
        if (action.equals("hour_energy")) return host.deferred.hourlyEnergy(id, p.optLong(1, 0), p.optLong(2, 0));
        if (action.equals("screen_usage")) return host.deferred.screenUsage(id, p.optLong(1, 0), p.optLong(2, 0), p.optLong(3, Long.MAX_VALUE), p.optInt(4, 0));
        if (action.equals("screen_off_spans")) return host.deferred.screenOffSpans(id);
        if (action.equals("performance")) return host.store.performancePoints(id, p.optLong(1, 0), p.optInt(2, 8000));
        if (action.equals("export_points")) {
            synchronized (host.mutex) {
                requireRequestStart(req);
                JSONObject record = detailRecord(id);
                if (record == null) throw new IOException("记录不存在或已删除");
                long end = record.getLong("end_elapsed") - record.getLong("start_elapsed");
                if (p.optLong(2, 0) > 0) end = Math.min(end, p.getLong(2) - 1);
                o.put("record", record).put("end", end).put("highDesignCapacity", host.battery.usesLowVoltageProfile());
                if (record.getInt("active") != 0) {
                    host.store.rawPoints(o, id, 0, end, p.optLong(1, 0) - 1);
                    return o;
                }
            }
            // As for detail_curve, only completed sessions can read the WAL outside the recorder lock.
            host.store.rawPoints(o, id, 0, o.getLong("end"), p.optLong(1, 0) - 1);
            if (host.store.detailRecord(id) == null) throw new IOException("记录不存在或已删除");
            return o;
        }
        if (action.equals("delete")) {
            boolean current = host.activeSession(id), gameCurrent = id == host.gameTrack.session;
            Core.Reading r = current && !gameCurrent ? host.hardwareReading(host.header) : null;
            host.db.beginTransaction();
            try {
                host.store.deleteSession(id);
                host.usageSettlement.snapshots.remove(id);
                if (gameCurrent) {
                    host.gameTrack.clearSession();
                    host.gameMode.rememberFast(false);
                    host.store.rangeId = -1;
                    host.store.rangeValues = null;
                } else if (current) {
                    host.normalTrack.clearSession();
                    host.store.rangeId = -1;
                    host.store.rangeValues = null;
                    host.candidate = null;
                    host.candidateAt = -1;
                    host.latest = r;
                    host.powerReady = r.onlineKnown;
                    if (r.onlineKnown) {
                        host.stableOnline = r.online;
                        host.normalTrack.state = r.online ? 1 : 0;
                    } else host.powerUnavailable(r.elapsed);
                    if (r.onlineKnown && host.recordingEnabled && !host.stopping) {
                        host.recorder.begin(host.normalTrack, r);
                        host.normalTrack.sampling.sampled(host.normalTrack.state, r.elapsed);
                    }
                }
                host.db.setTransactionSuccessful();
            } finally {
                host.db.endTransaction();
            }
            if (current) host.wakeCollector();
            host.settingsVersion++;
            return o.put("listVersion", host.settingsVersion).put("session", host.preferredSession());
        }

        if (action.equals("detail_sample")) {
            long from = Math.max(0, p.optLong(1, 0)), to = Math.max(from, p.optLong(2, 0));
            JSONArray sample = host.store.nearestSample(id, from, to, p.optLong(3, from));
            return o.put("sample", sample == null ? JSONObject.NULL : sample);
        }
        if (!action.equals("detail")) throw new IOException("未知操作");
        detailHeader(o, id);
        if (o.getJSONObject("record").getString("kind").equals("discharge")) {
            host.usageSettlement.attach(o, id);
            if (!o.optBoolean("usagePending") && !host.usageSettlement.requested.containsKey(id) && host.deferred.hasLegacyIntervals(id)) o.put("usagePending", true);
        }
        return detailCurve(o, p, id, true, false);
    }

    private JSONObject detailRecord(long id) throws JSONException {
        JSONObject record = host.store.detailRecord(id);
        RecordTrack track = host.normalTrack;
        if (record != null && id == track.session && track.liveProtocol != null && record.optInt("active") == 1) {
            record.put("charging_protocol", track.liveProtocol);
            record.put("charging_power_mw", track.livePowerMw > 0 ? track.livePowerMw : JSONObject.NULL);
        }
        return record;
    }

    private JSONObject detailHeader(JSONObject out, long id) throws Exception {
        JSONObject record = detailRecord(id);
        if (record == null) throw new IOException("记录不存在或已删除");
        return out.put("record", record).put("statsVersion", host.statsVersion).put("statsEpoch", host.statsEpoch).put("highDesignCapacity", host.battery.usesLowVoltageProfile());
    }

    private JSONObject detailCurve(JSONObject out, JSONArray p, long id, boolean cacheRanges, boolean curveOnly) throws Exception {
        JSONObject record = out.getJSONObject("record");
        long from = Math.max(0, p.optLong(1, 0)), to = Math.max(from + 1, p.optLong(2, Long.MAX_VALUE));
        to = Math.min(to, record.getLong("end_elapsed") - record.getLong("start_elapsed"));
        boolean raw = record.getString("kind").equals("charge") || record.optDouble("fast_seconds", 0) > 0;
        long after = p.optLong(4, -1);
        out.put("raw", raw);
        if (!curveOnly || after < 0) host.store.signalRanges(out, id, from, to, raw, cacheRanges);
        host.store.rawPoints(out, id, from, to, after);
        if (!curveOnly) out.put("columns", new JSONArray(new String[]{"x", "rm", "pct", "current", "voltage", "power", "quality", "interval_ms", "cell1", "cell2", "temp", "energy", "online", "wall", "ram", "ramTotal"}));
        return out;
    }

    JSONObject status() throws Exception {
        return status(true);
    }

    private JSONObject status(boolean includeReading) throws Exception {
        JSONObject o = new JSONObject().put("ok", true).put("recorderReady", host.recorderReady && !host.stopping).put("version", "3.5").put("resumeProtocol", 1).put("fastEnabled", host.fastEnabled)
            .put("androidSdk", Build.VERSION.SDK_INT).put("androidVersion", Build.VERSION.RELEASE).put("screenEventApi", host.screenEventApi)
            .put("daemonSha256",host.daemonHash).put("schemaVersion",RecordStore.SCHEMA_VERSION)
            .put("highDesignCapacity", host.battery.usesLowVoltageProfile());
        o.put("powerDisplayEnabled", host.powerIndicator.state.enabled).put("powerDisplayError", host.powerIndicator.error());
        o.put("retentionThresholdPct", host.settings.optInt("deletePct", SettingsStore.DEFAULT_DELETE_PCT)).put("hideThresholdPct", host.settings.optInt("hidePct", SettingsStore.DEFAULT_HIDE_PCT)).put("settings", host.settings).put("recordingEnabled", host.recordingEnabled).put("recordingProblem", host.recordingProblem);
        host.wakeLock.report(o,"capabilities",host.capabilities);
        o.put("recordingEnabled", host.recordingEnabled).put("state", host.normalTrack.state).put("session", host.preferredSession()).put("normalSession", host.normalTrack.session).put("gameSession", host.gameTrack.session).put("cellCount", host.cellProfile.count).put("manualCellCount", host.cellProfile.manual).put("listVersion", host.settingsVersion);
        o.put("tailProgress", host.normalTrack.fullGate.progress(SystemClock.elapsedRealtime()));
        o.put("interactive", host.screenState.known ? host.normalTrack.sampling.interactive : JSONObject.NULL).put("sampleIntervalMs", host.interval());
        o.put("gamePowerIntervalMs", host.powerIntervalMs());
        boolean frameworkHealthy = host.framework.healthy();
        o.put("frameworkHealthy", frameworkHealthy).put("screenListener", host.screenListenerReady && frameworkHealthy).put("screenError", host.screenError);
        o.put("screenFallback", !host.screenListenerReady).put("screenStateKnown", host.screenState.known)
            .put("screenStateAvailable", host.screenStateAvailable()).put("screenStateSource", host.screenState.source);
        o.put("usageCheckedAt", host.usageCheckedAt).put("usageErrorAt", host.usageErrorAt).put("usageActive", (host.recordingEnabled || host.fastEnabled) && host.normalTrack.state == 0);
        o.put("powerInputDiagnostics", powerInputDiagnostics);
        o.put("usageError", host.usageError).put("error", host.powerError.isEmpty() ? host.runtimeError : host.powerError).put("readingRecoveryProblem", host.readingRecoveryProblem)
            .put("powerStateAvailable", host.powerError.isEmpty() && (host.powerReady || !host.readingRecoveryProblem.isEmpty())).put("profile", "OPLUS BCC19 / " + (host.cellProfile.count > 0 ? host.cellProfile.count + "S" : "detecting"));
        if (!includeReading) return o;
        Core.Reading shown = host.latest;
        if (host.normalTrack.sampling.interactive) {
            if (host.uiReading == null || (host.latest != null && host.latest.elapsed > host.uiReading.elapsed)) host.uiReading = host.latest;
            if (host.uiReading == null || host.uiReading.cellCount != Core.effectiveCellCount(host.cellProfile.count) || SystemClock.elapsedRealtime() - host.uiReading.elapsed >= 1000) host.uiReading = host.hardwareReading(host.header);
            shown = host.uiReading;
        }
        o.put("cellCount", host.cellProfile.count);
        if (shown != null) o.put("reading", readingJson(shown,host.cellProfile.doubleCellCurrent,host.cellProfile.halveCharging()));
        return o;
    }

    JSONObject live(JSONArray p) throws Exception {
        return live(p, true);
    }

    private JSONObject live(JSONArray p, boolean includeReading) throws Exception {
        JSONObject o = new JSONObject().put("ok", true).put("status", status(includeReading)).put("statsEpoch", host.statsEpoch).put("statsVersion", host.statsVersion);
        boolean list = p.optInt(5, 1) == 1 && (p.optInt(2, 0) == 1 || p.optLong(4, 0) - 1 != host.preferredSession());
        if (list) {
            JSONObject q = new JSONObject().put("action", "list").put("args", new JSONArray().put(p.optInt(3, 0)).put(0));
            JSONObject history = dispatch(q);
            o.put("records", history.getJSONArray("records")).put("total", history.getInt("total")).put("totalRecords", history.getInt("totalRecords"));
        }
        if (host.preferredSession() > 0) {
            JSONArray active = host.store.rows("SELECT * FROM sessions WHERE id=?", new String[]{"" + host.preferredSession()});
            if (active.length() > 0) o.put("activeRecord", active.getJSONObject(0));
        }
        long id = p.optLong(0, 0);
        if (id < 1) return o;
        JSONObject record = detailRecord(id);
        if (record == null) return o.put("record", JSONObject.NULL);
        o.put("record", record);
        long end = record.getLong("end_elapsed") - record.getLong("start_elapsed"), after = Math.max(-1, p.optLong(1, -1));
        host.store.rawPoints(o, id, 0, end, after);
        boolean changed = o.getJSONArray("points").length() > 0;
        if (host.store.rangeId == id && host.store.rangeEnd == end && host.store.rangeValues != null) o.put("ranges", host.store.rangeValues).put("rawCount", host.store.rangeCount);
        else if (changed) host.store.signalRanges(o, id, 0, end, record.getString("kind").equals("charge") || record.optDouble("fast_seconds", 0) > 0);
        if (record.getString("kind").equals("discharge")) host.usageSettlement.attach(o, id);
        return o;
    }
}
