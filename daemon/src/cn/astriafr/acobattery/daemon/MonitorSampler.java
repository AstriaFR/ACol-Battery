package cn.astriafr.acobattery.daemon;

import android.os.SystemClock;
import cn.astriafr.acobattery.common.FallbackDiagnostics;
import static cn.astriafr.acobattery.daemon.BatteryService.*;
import static cn.astriafr.acobattery.daemon.MonitorAppearance.*;

/** Battery and performance sampling for the floating PowerIndicator overlay. */
final class MonitorSampler {
    private final Main host;

    MonitorSampler(Main host) {
        this.host = host;
    }

    private boolean coversBattery(Core.Reading reading, MonitorAppearance appearance) {
        return reading != null && Core.validPercentage(reading.pct)
            && (!appearance.shows(POWER) || Core.finite(reading.power()))
            && (!appearance.shows(TEMPERATURE) || Core.finite(reading.temp))
            && (!appearance.shows(VOLTAGE) || Core.cellVoltage(reading.voltage()))
            && (!reading.gamePartial || !reading.online || Core.finite(reading.current));
    }

    private PowerIndicator.BatteryValues batteryReading(long intervalMs, MonitorAppearance appearance) {
        boolean power = appearance.shows(POWER), temperature = appearance.shows(TEMPERATURE), voltage = appearance.shows(VOLTAGE);
        long now = SystemClock.elapsedRealtime();
        Core.Reading game = host.gameTrack.previous;
        boolean recentGame = host.fastEnabled && game != null && host.candidateAt < 0 && host.powerRetryAt == 0 && now - game.elapsed < intervalMs;
        if (recentGame && coversBattery(game, appearance))
            return new PowerIndicator.BatteryValues(game);
        Core.Reading fresh = host.latest;
        if (host.uiReading != null && (fresh == null || host.uiReading.elapsed > fresh.elapsed)) fresh = host.uiReading;
        if (coversBattery(fresh, appearance) && now - fresh.elapsed < Math.min(1000, intervalMs))
            return new PowerIndicator.BatteryValues(fresh);
        if (recentGame) return supplementBattery(game, power, temperature, voltage);
        if (!power && !voltage) {
            MonitorTemperature sample = readMonitorTemperature(host.ctx);
            Core.Reading level = new Core.Reading();
            readPercentage(host.ctx, level);
            return new PowerIndicator.BatteryValues(Double.NaN, sample.celsius, Double.NaN, level.pct, sample.charging);
        }
        Core.Reading reading = readGauge(host.ctx, host.cellProfile.count, temperature);
        readPercentage(host.ctx, reading);
        return new PowerIndicator.BatteryValues(reading);
    }

    private PowerIndicator.BatteryValues supplementBattery(Core.Reading game, boolean power, boolean temperature, boolean voltage) {
        double watts = game.power(), temp = game.temp, millivolts = game.voltage(), level = game.pct;
        boolean charging = game.online && game.chargingCurrent() > 0;
        boolean missingTemperature = temperature && !Core.finite(temp);
        boolean missingPower = power && !Core.finite(watts), missingVoltage = voltage && !Core.cellVoltage(millivolts);
        if (missingPower || missingVoltage) {
            Core.Reading gauge = readGauge(host.ctx, host.cellProfile.count, missingTemperature);
            if (missingPower) watts = gauge.power();
            if (missingVoltage) millivolts = gauge.voltage();
            if (missingTemperature) temp = gauge.temp;
            charging = game.online && gauge.chargingCurrent() > 0;
        } else if (missingTemperature || game.online && !Core.finite(game.current)) {
            MonitorTemperature reading = readMonitorTemperature(host.ctx);
            if (missingTemperature) temp = reading.celsius;
            charging = reading.charging;
        }
        if (!Core.validPercentage(level)) {
            Core.Reading reading = new Core.Reading();
            readPercentage(host.ctx, reading);
            level = reading.pct;
        }
        return new PowerIndicator.BatteryValues(watts, temp, millivolts, level, charging);
    }

    PerformanceCollector.MonitorSample samplePerformance(long now, MonitorAppearance appearance, int recordingMetrics) {
        host.powerIndicator.state.performanceSampled(now, host.performanceCadence.interval);
        try {
            PerformanceCollector.MonitorSample sample = host.performance.monitor(host.powerIndicator.performance(), appearance.metrics, recordingMetrics);
            host.powerIndicator.updatePerformance(sample);
            return sample;
        } catch (Throwable failure) {
            host.powerIndicator.updatePerformance(null);
            FallbackDiagnostics.record("性能监视器 CPU/GPU 采样", failure);
            return null;
        }
    }

    void update(long now) {
        MonitorAppearance appearance = host.powerIndicator.appearance();
        boolean monitorReady = !host.stopping && host.powerIndicator.state.enabled && host.powerIndicator.canSample();
        host.performance.setTaskFpsActive(!host.stopping && host.normalTrack.sampling.interactive
            && (host.fastEnabled && host.gameMetrics.recordsFps() || monitorReady && appearance.shows(FPS)));
        if (!monitorReady) return;
        if (host.performanceDeadline() == Long.MAX_VALUE && appearance.shows(PERFORMANCE) && host.powerIndicator.state.performanceDue(now))
            host.performance.sampleMonitorFps(samplePerformance(now, appearance, 0), host.performanceCadence.interval);
        if (appearance.shows(BATTERY) && host.powerIndicator.state.batteryDue(now)) {
            long intervalMs = host.powerIntervalMs();
            host.powerIndicator.state.batterySampled(now, intervalMs);
            try {
                host.powerIndicator.updateBattery(batteryReading(intervalMs, appearance));
            } catch (Throwable failure) {
                host.powerIndicator.updateBattery(null);
                FallbackDiagnostics.record("性能监视器电池采样", failure);
            }
        }
    }

    void shareGameBattery(Core.Reading reading) {
        MonitorAppearance appearance = host.powerIndicator.appearance();
        if (host.stopping || !host.powerIndicator.state.enabled || !appearance.shows(BATTERY) || !host.powerIndicator.canSample()) return;
        if (!coversBattery(reading, appearance)) return;
        long intervalMs = host.powerIntervalMs();
        if (SystemClock.elapsedRealtime() - reading.elapsed >= intervalMs) return;
        host.powerIndicator.state.batterySampled(reading.elapsed, intervalMs);
        host.powerIndicator.updateBattery(new PowerIndicator.BatteryValues(reading));
    }
}
