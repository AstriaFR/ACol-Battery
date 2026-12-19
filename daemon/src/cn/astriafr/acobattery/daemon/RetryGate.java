package cn.astriafr.acobattery.daemon;

/** Elapsed realtime, per operation. The original attempt is not a retry. */
final class RetryGate {
    static final int QUICK_RETRIES=5;
    static final long HOUR=3_600_000L;
    private int failures;
    private long at;

    int failures(){return failures;}
    boolean hourly(){return failures>QUICK_RETRIES;}
    long powerFailed(long now,boolean interactive,long screenOnDelay){
        return failed(now,interactive?screenOnDelay:5000L<<failures);
    }
    long failed(long now,long delay){
        failures=Math.min(QUICK_RETRIES+1,failures+1);
        at=now+(hourly()?HOUR:delay);
        return at;
    }
    long deadline(boolean interactive){
        return hourly()&&!interactive?Long.MAX_VALUE:at;
    }
    boolean ready(long now,boolean interactive){return now>=deadline(interactive);}
    void reset(){failures=0;at=0;}
}
