package cn.astriafr.acobattery.daemon;

/** Independent per-track state for either normal or game recording. */
final class RecordTrack {
    final boolean game;
    static final long DISCHARGE_START_DELAY_MS = 10_000;
    long session = -1;
    long firstDischargeAt = -1;
    private final RetryGate firstSampleRetry=new RetryGate();
    long startElapsed;
    long startWall;
    long fastStatsNext = Long.MAX_VALUE;
    Core.Reading previous;
    String chargingProtocol;
    boolean floating;
    final ChargeEvents.ProtocolFull protocolFull = new ChargeEvents.ProtocolFull();
    final ChargeWarmEvents warmEvents = new ChargeWarmEvents();
    final ChargeAnomalies anomalies = new ChargeAnomalies();
    int chargingPowerMw;
    String liveProtocol;
    int livePowerMw;
    long nextHandshakeAt;
    Core.Reading fastStatsPrevious;
    boolean clockAdjusted;
    boolean timelineReady;
    boolean recoveryBoundary;
    boolean powerGap;
    int state;
    final Core.FullGate fullGate = new Core.FullGate();
    final Core.Depletion depletion = new Core.Depletion();
    final Core.DischargeStart dischargeStart = new Core.DischargeStart();
    final Core.Timeline timeline = new Core.Timeline();
    final Core.Sampling sampling = new Core.Sampling();

    RecordTrack(boolean game) {
        this.game = game;
        this.state = game ? 0 : -1;
    }

    boolean isFast() {
        return game && state == 0;
    }

    String progressKey() {
        return game ? "game_progress_v1" : "session_progress_v1";
    }

    boolean awaitingFirstDischarge() {
        return !game && state == 0 && session < 0 && firstDischargeAt >= 0;
    }

    void scheduleFirstDischarge(long at) {
        firstDischargeAt = at;
        firstSampleRetry.reset();
    }

    void retryFirstDischarge(long now) {
        firstDischargeAt = Math.max(firstDischargeAt, firstSampleRetry.powerFailed(now,sampling.interactive,1000));
    }

    void retryOnScreenOn(long now) {
        // Only expedite retries, never the initial delay after unplugging.
        if (awaitingFirstDischarge() && firstSampleRetry.failures()>0 && !firstSampleRetry.hourly()) firstDischargeAt=now;
    }

    boolean retryAllowed(boolean screenKnown) {
        return !awaitingFirstDischarge() || !firstSampleRetry.hourly() || screenKnown && sampling.interactive;
    }

    boolean sampleDue(boolean screenBoundary, long now) {
        return awaitingFirstDischarge() ? now >= sampleDeadline() : screenBoundary || now >= sampleDeadline();
    }

    long sampleDeadline() {
        if (!awaitingFirstDischarge()) return Math.min(sampling.next,fullGate.deadline());
        return firstSampleRetry.hourly() ? firstSampleRetry.deadline(sampling.interactive) : firstDischargeAt;
    }

    long wakeDeadline() {
        return awaitingFirstDischarge() && firstSampleRetry.hourly() ? Long.MAX_VALUE : sampleDeadline();
    }

    // Only planned discharge samples, never retries, game ticks or display callbacks.
    long dischargeWakeDeadline() {
        if (game || state != 0) return Long.MAX_VALUE;
        if (awaitingFirstDischarge()) return firstSampleRetry.failures() == 0 ? firstDischargeAt : Long.MAX_VALUE;
        return session >= 0 && !sampling.screenSample ? sampling.next : Long.MAX_VALUE;
    }

    static long dischargeDeadline(long unplugAt) {
        return unplugAt + DISCHARGE_START_DELAY_MS;
    }

    long interval() {
        return sampling.interval(state);
    }

    void syncSamplingFrom(RecordTrack source, long fastMs) {
        sampling.interactive = source.sampling.interactive;
        sampling.screenOnMs = source.sampling.screenOnMs;
        sampling.screenOffMs = source.sampling.screenOffMs;
        sampling.fastMs = fastMs;
    }

    void resetProtocol() {
        floating = false;
        protocolFull.clear();
        warmEvents.clear();
        anomalies.clear();
        chargingProtocol = null;
        chargingPowerMw = 0;
        liveProtocol = null;
        livePowerMw = 0;
        nextHandshakeAt = 0;
    }

    static long summaryInterval(long elapsed) {
        return elapsed < 60_000 ? 3_000 : 15_000;
    }

    void sampleHandshake(Core.Reading r,ChargingHandshake reader) {
        if (game || !r.onlineKnown || !r.online) return;
        WirelessCharging.Link link=reader.wls.recordLink(r.wiredOffline);
        r.transientProtocol=link!=null&&!link.receiving();
        if (link!=null) {
            r.chargingProtocol=link.protocol;
            if (r.transientProtocol) {
                r.chargingPowerMw=0;
                return;
            }
        } else if (r.chargingType <= 0 || r.chargingProtocol == null) {
            // The receiver can drop out before USB has negotiated its first protocol.
            if (r.chargingProtocol == null && liveProtocol != null) {
                r.transientProtocol=true;
                r.chargingProtocol="—";
                r.chargingPowerMw=0;
            }
            return;
        }
        if (r.elapsed < nextHandshakeAt && r.chargingProtocol.equals(liveProtocol)) {
            r.chargingPowerMw = -1; // No probe due for this protocol.
            return;
        }
        r.chargingPowerMw = link!=null ? reader.wls.tierMw() : reader.recordPower(r.chargingType, r.wiredVbusMv);
        nextHandshakeAt = r.elapsed + summaryInterval(session < 0 ? 0 : r.elapsed - startElapsed);
    }

    boolean preferProtocol(Core.Reading r) {
        if (game || state != 1 || session < 0 || !r.onlineKnown || !r.online || r.chargingProtocol == null) return false;
        if (r.chargingPowerMw < 0) return false;
        liveProtocol = r.chargingProtocol;
        livePowerMw = r.chargingPowerMw;
        if (r.transientProtocol) return false;
        if (livePowerMw == chargingPowerMw) {
            if (WirelessCharging.moreSpecific(liveProtocol,chargingProtocol)) return true;
            if (WirelessCharging.moreSpecific(chargingProtocol,liveProtocol)) return false;
        }
        if (chargingPowerMw > 0) return livePowerMw > chargingPowerMw;
        return livePowerMw > 0 || !liveProtocol.equals(chargingProtocol);
    }

    void clearSession() {
        session = -1;
        resetProtocol();
        previous = null;
        fastStatsPrevious = null;
        fastStatsNext = Long.MAX_VALUE;
        fullGate.reset();
        depletion.reset();
        timelineReady = false;
        recoveryBoundary = false;
    }
}
