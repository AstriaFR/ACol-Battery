package cn.astriafr.acobattery.daemon;

/** Independent per-track state for either normal or game recording. */
final class RecordTrack {
    final boolean game;
    long session = -1;
    long startElapsed;
    long startWall;
    long fastStatsNext = Long.MAX_VALUE;
    Core.Reading previous;
    String chargingProtocol;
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

    long interval() {
        return sampling.interval(state);
    }

    void syncSamplingFrom(RecordTrack source, long fastMs) {
        sampling.interactive = source.sampling.interactive;
        sampling.screenOnMs = source.sampling.screenOnMs;
        sampling.screenOffMs = source.sampling.screenOffMs;
        sampling.fastMs = fastMs;
    }

    void clearSession() {
        session = -1;
        chargingProtocol = null;
        previous = null;
        fastStatsPrevious = null;
        fastStatsNext = Long.MAX_VALUE;
        fullGate.reset();
        depletion.reset();
        timelineReady = false;
        recoveryBoundary = false;
    }
}
