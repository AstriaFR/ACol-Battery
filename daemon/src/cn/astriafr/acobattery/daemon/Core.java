package cn.astriafr.acobattery.daemon;

import java.util.*;

/** Hardware-independent rules. All time arguments are monotonic milliseconds. */
public final class Core {
    static final int UNCLASSIFIED_CELLS=32;
    static final int REBOOT_GAP=64;
    static final int DISCHARGE_REBASE=128;
    static final int GAME_ENERGY_DISABLED=256;
    static final int UNSCALED_CURRENT=512;
    static final int HALF_CHARGE_CURRENT=1024;
    public static final class Reading {
        public long elapsed, wall;
        public double rm = Double.NaN, pct = Double.NaN, current = Double.NaN;
        public double vmax = Double.NaN, vmin = Double.NaN, fv = Double.NaN, temp = Double.NaN;
        public double cell1 = Double.NaN, cell2 = Double.NaN;
        public double memoryUsedGB=Double.NaN,memoryTotalGB=Double.NaN;
        public int cellCount=2;
        public boolean doubleCellCurrent=true;
        boolean halfChargeCurrent;
        public String voltageSource="",currentSource="",tempSource="",rmSource="",pctSource="",onlineSource="";
        public boolean online, full, enabled;
        public boolean vendorLogRead;
        public String chargingProtocol;
        boolean wiredOffline,transientProtocol,chargePaused;
        int chargingType,chargingPowerMw;
        double wiredVbusMv=Double.NaN,logSoc=Double.NaN;
        boolean gamePartial, gameAccounting;
        public boolean onlineKnown=true;
        public String source = "", error = "";
        public double voltage() { return cellCount==0?Double.NaN:cellCount==1?vmin:(vmax + vmin) / 2; }
        public double displayVoltage() { return cellCount==0?vmin:voltage(); }
        // OPLUS gauge current is negative while charging.
        public double chargingCurrent() { return -current; }
        boolean halveCurrent(boolean enabled){
            return enabled&&cellCount==1&&onlineKnown&&online;
        }
        double displayCurrent(boolean doubled,boolean half){
            return halveCurrent(half)?chargingCurrent()/2:Core.compensatedCurrent(chargingCurrent(),cellCount,doubled);
        }
        public double compensatedCurrent() { return displayCurrent(doubleCellCurrent,halfChargeCurrent); }
        // The raw pack current times total pack voltage is independent of display scaling.
        public double power() { return chargingCurrent() * (voltage() * (cellCount==2?2:1)) / 1_000_000; }
        public boolean valid() { return finite(rm) && rm >= 0 && validPercentage(pct); }
    }
    static double compensatedCurrent(double chargingCurrent,int cells,boolean doubleCellCurrent){return chargingCurrent*(cells==2&&doubleCellCurrent?2:1);}
    static double sampleCurrent(double current,int cells,int quality){
        if(cells==1&&(quality&(HALF_CHARGE_CURRENT|UNCLASSIFIED_CELLS))==HALF_CHARGE_CURRENT)return current/2;
        return compensatedCurrent(current,cells,(quality&(UNCLASSIFIED_CELLS|UNSCALED_CURRENT))==0);
    }
    public static boolean finite(double v) { return !Double.isNaN(v) && !Double.isInfinite(v); }
    static boolean validPercentage(double value){return value>=0&&value<=100;}
    static double levelPercentage(int level,int scale){
        return scale>0&&level>=0&&level<=scale?level*100.0/scale:Double.NaN;
    }
    /** Android CHARGE_COUNTER already represents remaining capacity in microamp-hours. */
    public static double remainingMah(long microampHours) {
        return microampHours>=0&&microampHours<=Integer.MAX_VALUE?microampHours/1000.0:Double.NaN;
    }
    static boolean sameBoot(String savedBoot,String boot){return boot!=null&&!boot.isEmpty()&&boot.equals(savedBoot);}
    public static boolean resumeSession(String savedBoot,String boot,String kind,boolean wasFast,
            boolean online,boolean fast,long start,long end,long now) {
        if(savedBoot==null||savedBoot.isEmpty()||boot==null||boot.isEmpty()||now<0||end<0||end<start||end-start<0)return false;
        return (sameBoot(savedBoot,boot)?now>=end:!fast&&!wasFast)
            &&(fast?wasFast&&"discharge".equals(kind):!wasFast&&(online?"charge":"discharge").equals(kind));
    }
    static Long rebaseSessionStart(long start,long end,long lastWall,Reading current){
        long duration=end-start;
        long wallGap=lastWall>0&&current.wall>lastWall?current.wall-lastWall:0;
        long gap=Math.max(Math.max(1,current.elapsed),wallGap);
        // Keep sample offsets relative to the same record start in the new boot's clock.
        return duration<0||duration>Long.MAX_VALUE-gap?null:current.elapsed-(duration+gap);
    }
    public static boolean gameDischargeInterval(Reading before,Reading after){
        return before.onlineKnown&&after.onlineKnown&&!before.online&&!after.online;
    }
    static boolean canReuseGameCharge(Reading game,Reading lastCharge,long now){
        return game!=null&&!game.gamePartial&&game.onlineKnown&&game.online&&game.valid()&&game.error.isEmpty()
            &&game.elapsed<=now&&now-game.elapsed<=500
            &&(lastCharge==null||game.elapsed>lastCharge.elapsed);
    }
    public static boolean resumableStop(String reason) {
        return "service_updated".equals(reason)||"framework_restarted".equals(reason)||"data_maintenance".equals(reason);
    }
    public static int detectCellCount(String raw) {
        String[] fields=raw.trim().split(",",-1);
        if(fields.length<2)return 0;
        return "1".equals(fields[1].trim())?1:"2".equals(fields[1].trim())?2:0;
    }
    static int effectiveCellCount(int detected){return detected==2?2:1;}
    static double parse(String raw){try{return Double.parseDouble(raw.trim());}catch(Exception e){return Double.NaN;}}
    static boolean cellVoltage(double value){return finite(value)&&value>=2200&&value<=4800;}
    static boolean batteryTemperature(double value){return value>=-40&&value<=100;}
    static void preferBatteryLogTemperature(Reading r,double value){
        if(batteryTemperature(value)){r.temp=value;r.tempSource="batt_temp";}
    }
    static double systemVoltage(int cells,double millivolts){
        double voltage=cells==2&&millivolts>4800?millivolts/2:millivolts;
        boolean valid=cells==0?voltage>=2200&&voltage<=9600:cellVoltage(voltage);
        return valid?voltage:Double.NaN;
    }
    /** Read one BCC response; single-cell devices never require field 11. */
    public static boolean applyBcc(Reading r,String raw) {
        String[] fields=raw.trim().split(",",-1);
        if(fields.length!=19)return false;
        double a=parse(fields[6]),b=r.cellCount==2?parse(fields[11]):Double.NaN;
        if(r.cellCount==1&&cellVoltage(a)){r.cell1=a;r.cell2=Double.NaN;r.vmin=r.vmax=a;r.voltageSource="bcc";}
        else if(r.cellCount==2&&cellVoltage(a)&&cellVoltage(b)){
            r.cell1=a;r.cell2=b;r.vmax=Math.max(a,b);r.vmin=Math.min(a,b);r.voltageSource="bcc";
        }
        double current=parse(fields[8]),temp=parse(fields[7])/10;
        if(validGaugeCurrent(current)){r.current=current;r.currentSource="bcc";}
        if(batteryTemperature(temp)){r.temp=temp;r.tempSource="bcc";}
        return finite(r.voltage())&&finite(r.current);
    }
    static boolean validGaugeCurrent(double ma){return finite(ma)&&Math.abs(ma)<=30000;}
    static boolean validSystemCurrent(double microamps){return finite(microamps)&&Math.abs(microamps)<=30000000;}
    /** Android voltage is mV; CURRENT_NOW is microamps, positive while charging. */
    public static void applySystem(Reading r,double millivolts,double microamps,double temperature) {
        if(!finite(r.displayVoltage())){
            double voltage=systemVoltage(r.cellCount,millivolts);
            // An unclassified pack may report pack voltage. Keep it for display only.
            if(finite(voltage)){
                r.vmin=r.vmax=voltage;r.cell1=r.cellCount==1?voltage:Double.NaN;r.cell2=Double.NaN;r.voltageSource="android";
            }
        }
        if(!finite(r.current)&&validSystemCurrent(microamps)){r.current=-microamps/1000;r.currentSource="android";}
        if(!finite(r.temp)&&batteryTemperature(temperature)){r.temp=temperature;r.tempSource="android";}
    }
    // battery_rm discharge uses the cell-mean voltage basis; do not multiply by 2S again.
    public static double dischargeEnergyMwh(double cellMeanA,double cellMeanB,double mah) {
        if(!finite(cellMeanA)||!finite(cellMeanB)||cellMeanA<=0||cellMeanB<=0||!finite(mah)||mah<0)return Double.NaN;
        return mah*(cellMeanA+cellMeanB)/2000;
    }
    public static double averagePower(double energyMwh,long ms) {
        return finite(energyMwh)&&energyMwh>=0&&ms>0?energyMwh*3600/ms:Double.NaN;
    }

    static boolean includeInPowerAverage(double watts,boolean screenOn){
        return finite(watts)&&watts>=(screenOn?0.4:0.03);
    }
    public static double instantEnergyMwh(double signedPowerA,double signedPowerB,long ms){
        if(!finite(signedPowerA)||!finite(signedPowerB)||signedPowerA>0||signedPowerB>0||ms<=0)return Double.NaN;
        return -(signedPowerA+signedPowerB)/2*ms/3600;
    }
    public static double instantChargeMah(double signedCurrentA,double signedCurrentB,long ms){
        if(!finite(signedCurrentA)||!finite(signedCurrentB)||signedCurrentA>0||signedCurrentB>0||ms<=0)return Double.NaN;
        return -(signedCurrentA+signedCurrentB)/2*ms/3600000;
    }
    public static final class Integral {
        public final double mah,energyMwh;
        Integral(double mah,double energyMwh){this.mah=mah;this.energyMwh=energyMwh;}
    }
    /** RM and percentage are deliberately independent of fast current/power integration. */
    public static Integral integrateFast(Reading before,Reading after,long maxGap){
        long ms=after.elapsed-before.elapsed;
        if(ms<=0||ms>maxGap||before.cellCount<1||before.cellCount>2||before.cellCount!=after.cellCount)
            return new Integral(Double.NaN,Double.NaN);
        return new Integral(instantChargeMah(before.cellCount==1?before.chargingCurrent():before.compensatedCurrent(),
            after.cellCount==1?after.chargingCurrent():after.compensatedCurrent(),ms),
            instantEnergyMwh(before.power(),after.power(),ms));
    }

    public static final class Sampling {
        public static final long MAX_INTERVAL_MS=120*60000L;
        static final long TAIL_STANDBY_MS=15000;
        public boolean interactive=true,screenSample;
        public long next,expected=120000;
        public long screenOnMs=120000,screenOffMs=1800000,chargeMs=3000,fastMs;
        public long interval(int state) { return state==1?chargeMs:state==2?TAIL_STANDBY_MS:fastMs>0?fastMs:interactive?screenOnMs:screenOffMs; }
        public void sampled(int state,long now) { expected=interval(state);next=now+expected; }
        public void restoreExpected(long saved) { expected=Math.max(fastMs>0?500:1000,Math.min(MAX_INTERVAL_MS,saved)); }
        public boolean screen(boolean on,long now) {
            if(interactive==on)return false;
            interactive=on;screenSample=true;next=now;return true;
        }
        public boolean takeScreenSample() { boolean pending=screenSample;screenSample=false;return pending; }
        // Follow the previous sample's plan, even if the screen has just turned on.
        public long maxGap() { return fastMs>0?Math.max(5000,expected*3):expected+expected/2; }
    }

    /** Independent periodic work; changing it does not move the power sampler. */
    public static final class Cadence {
        public long interval,last=-1,next;
        public Cadence(long interval){this.interval=interval;}
        public void configure(long interval,long now){
            if(interval<=0)throw new IllegalArgumentException("interval");
            if(this.interval==interval)return;
            this.interval=interval;next=last<0?now:Math.max(now,last+interval);
        }
        public boolean due(long now){return last<0||now>=next;}
        public void sampled(long now){last=now;next=now+interval;}
        public void reset(){last=-1;next=0;}
    }

    /** Optional vendor data. Missing values silently leave this path unconfirmed. */
    public static void applyTail(Reading r,double fv,double full,double enabled) {
        r.fv=fv;r.full=full==1;r.enabled=enabled==1;
        r.vendorLogRead=finite(fv)&&fv>=0&&(full==0||full==1)&&(enabled==0||enabled==1);
    }

    public static final class FullGate {
        private static final long VENDOR_CONFIRM_MS=60000,ELECTRICAL_CONFIRM_MS=120000,EXTRA_RECORD_MS=60000;
        private long finishAt=Long.MAX_VALUE;
        boolean confirmed(){return finishAt!=Long.MAX_VALUE;}
        long deadline(){return finishAt;}
        boolean complete(long now){return confirmed()&&now>=finishAt;}
        void confirm(long now){finishAt=now+EXTRA_RECORD_MS;}
        private static final double TAIL_CURRENT_MA=200;
        public long since = -1, last = -1;
        private long electricalSince=-1,electricalLast=-1;
        private long resumeSince=-1,resumeLast=-1;
        public void interrupt() { since=last=electricalSince=electricalLast=resumeSince=resumeLast=-1; }
        public void reset() { interrupt();finishAt=Long.MAX_VALUE; }
        private static boolean tailCurrent(Reading r) {
            double current=compensatedCurrent(r.chargingCurrent(),r.cellCount,true);
            return (r.cellCount==1||r.cellCount==2)&&finite(current)&&current<=TAIL_CURRENT_MA;
        }
        public static boolean electricalCandidate(Reading r) {
            return r.onlineKnown&&r.online&&finite(r.voltage())&&r.voltage()>=4400
                &&tailCurrent(r);
        }
        boolean resumedCharging(Reading r) {
            double current=compensatedCurrent(r.chargingCurrent(),r.cellCount,true);
            if(!r.onlineKnown||!r.online||r.full||(r.cellCount!=1&&r.cellCount!=2)||!finite(current)||current<=TAIL_CURRENT_MA){
                resumeSince=resumeLast=-1;
                return false;
            }
            // Screen events can add samples between standby checks but cannot shorten confirmation.
            long maxGap=Sampling.TAIL_STANDBY_MS*3/2;
            if(resumeSince<0||r.elapsed<resumeLast||r.elapsed-resumeLast>maxGap)resumeSince=r.elapsed;
            resumeLast=r.elapsed;
            return r.elapsed-resumeSince>=Sampling.TAIL_STANDBY_MS;
        }
        public boolean update(Reading r) {
            return update(r,1000);
        }
        public boolean update(Reading r,long expectedMs) {
            if(confirmed())return true;
            boolean tail = r.onlineKnown && r.online && r.full && r.enabled && tailCurrent(r)
                && finite(r.fv) && r.vmin >= Math.max(4300, r.fv - 100);
            long maxGap=Math.max(3500,expectedMs+expectedMs/2);
            if(tail){
                if(since<0||last<0||r.elapsed-last>maxGap||r.elapsed<last){
                    since=r.elapsed;
                }
                last=r.elapsed;
            }else{since=last=-1;}
            // The electrical rule is independent: no RM, percentage, temperature,
            // vendor full flag or target-voltage requirement is added to it.
            if(electricalCandidate(r)){
                if(electricalSince<0||electricalLast<0||r.elapsed-electricalLast>maxGap||r.elapsed<electricalLast)
                    electricalSince=r.elapsed;
                electricalLast=r.elapsed;
            }else{electricalSince=electricalLast=-1;}
            if(since>=0&&r.elapsed-since>=VENDOR_CONFIRM_MS||electricalSince>=0&&r.elapsed-electricalSince>=ELECTRICAL_CONFIRM_MS)
                confirm(r.elapsed);
            return confirmed();
        }
        public double progress(long now) {
            if(confirmed())return 1;
            double vendor=since<0?0:(now-since)/(double)VENDOR_CONFIRM_MS;
            double electrical=electricalSince<0?0:(now-electricalSince)/(double)ELECTRICAL_CONFIRM_MS;
            return Math.max(0,Math.min(1,Math.max(vendor,electrical)));
        }
    }

    public static final class Depletion {
        private double credit;
        public void reset() { credit = 0; }
        public double checkpoint() { return credit; }
        public void restore(double value) { credit=finite(value)&&value<=0?value:0; }
        /** Upward corrections are carried forward to avoid counting the same drop twice. */
        public double consume(double before, double after, long dt) {
            return consume(before,after,dt,90000);
        }
        public double consume(double before,double after,long dt,long maxGap) {
            if (!finite(before) || !finite(after) || dt <= 0 || dt > maxGap
                || Math.abs(before - after) > Math.max(120, dt / 1000.0 * 10)) {
                reset(); return Double.NaN;
            }
            credit += before - after;
            double loss = Math.max(0, credit);
            if (loss > 0) credit = 0;
            return loss;
        }
    }

    /** Allow a short dip while the gauge is still settling after unplugging. */
    static final class DischargeStart {
        private static final int CONFIRMED_DECLINE_SAMPLES=3;
        boolean open=true;
        double peak=Double.NaN;
        int belowPeak;

        void reset(boolean open,double peak,int belowPeak){
            this.open=open;this.peak=peak;this.belowPeak=belowPeak;
        }

        boolean advance(double before,double after,long dt,long maxGap){
            if(!open)return false;
            if(!finite(before)||before<0||!finite(after)||after<0||dt<=0||dt>maxGap){
                open=false;return false;
            }
            if(!finite(peak))peak=before;
            if(after>peak){peak=after;belowPeak=0;return true;}
            if(after==peak){belowPeak=0;return false;}
            if(++belowPeak>=CONFIRMED_DECLINE_SAMPLES)open=false;
            return false;
        }
    }

    /** Count the confirming 30 seconds from the first point of the first stable RM plateau. */
    static final class TailCapacity {
        private final int cells;
        private ChargingIntegral integral;
        private long since,last;
        private double baseline;
        private boolean confirmed;
        TailCapacity(int cells){this.cells=cells;}
        void sample(long x,double pct,double rm,double current,int quality){
            if(!confirmed){
                if(pct!=100||!finite(rm)||rm<=0){integral=null;return;}
                if(integral==null||rm!=baseline||x<=last||(quality&(1|8|REBOOT_GAP))!=0){
                    since=x;
                    baseline=rm;
                    integral=new ChargingIntegral(cells);
                }
                last=x;
                confirmed=x-since>=30000;
            }
            integral.sample(x,current,quality);
        }
        Integer mah(){
            if(!confirmed)return null;
            double capacity=baseline+integral.displayValue()*0.9;
            return finite(capacity)&&capacity>=0.5&&capacity<=Integer.MAX_VALUE?(int)Math.round(capacity):null;
        }
    }

    static final class ChargingIntegral {
        private final int cells;
        private long last;
        private double previous=Double.NaN,total;
        private double previousExtra,extra;
        private boolean endedUnscaled;
        private boolean measured;
        ChargingIntegral(int cells){this.cells=cells;}
        void sample(long x,double current,int quality){
            if((quality&UNCLASSIFIED_CELLS)!=0||cells<1||cells>2)current=Double.NaN;
            // Single-cell samples retain the original current, already twice the halved
            // display value. Integrate that raw endpoint even when the switch changes.
            if(cells==2)current=sampleCurrent(current,cells,quality);
            // An unplug sample can lack current. Retain the last known display mode.
            if(finite(current))endedUnscaled=cells==2&&(quality&UNSCALED_CURRENT)!=0;
            double correction=endedUnscaled?current:0;
            if(x>last&&(quality&(1|8|REBOOT_GAP))==0&&finite(previous)&&finite(current)){
                total+=(previous+current)*0.5*(x-last)/3600000;
                // A switch during the session can leave just one endpoint unscaled.
                extra+=(previousExtra+correction)*0.5*(x-last)/3600000;
                measured=true;
            }
            previous=current;previousExtra=correction;last=x;
        }
        double value(){return measured?total:Double.NaN;}
        double displayValue(){return value()+(endedUnscaled?extra:0);}
    }

    public static final class Event {
        public final long time; public final int type; public final String pkg;
        public final String activity; public final int instance;
        public Event(long t, int type, String p) { this(t,type,p,null,0); }
        public Event(long t,int type,String p,String activity,int instance) {
            time=t;this.type=type;pkg=p;this.activity=activity;this.instance=instance;
        }
        String activityKey() { return pkg+"\u0000"+(instance!=0?"#"+instance:Objects.toString(activity,"")); }
    }
    public static final String OTHER = "__other__", OFF = "__screenoff__";
    static final String UNATTRIBUTED = "__unattributed__";
    public interface ScreenSpan {
        void accept(long start,long end,boolean on);
        default void accept(long start,long end,boolean on,String pkg){accept(start,end,on);}
    }
    public static final class Timeline {
        // Lifecycle events belong to an activity instance, not the whole package.
        // A previous page may stop after the next page has already resumed.
        private final LinkedHashMap<String,String> resumed = new LinkedHashMap<>();
        private boolean screen = false, locked = false, screenKnown = false;
        // UsageStats can publish the new session's screen/keyguard events just
        // before DEVICE_STARTUP. Never carry an old session's screen across boot.
        private static final long STARTUP_WINDOW_MS=5000;
        private long interactiveAt=-1;
        static final class State {
            boolean screen,locked,known;
            long interactiveAt=-1;
            final LinkedHashMap<String,String> resumed=new LinkedHashMap<>();
        }
        State snapshot(){State s=new State();s.screen=screen;s.locked=locked;s.known=screenKnown;s.interactiveAt=interactiveAt;s.resumed.putAll(resumed);return s;}
        void restore(State s){screen=s.screen;locked=s.locked;screenKnown=s.known;interactiveAt=s.interactiveAt;resumed.clear();resumed.putAll(s.resumed);}
        boolean screenKnown(){return screenKnown;}
        boolean screenOn(){return screen;}
        void confirmScreen(boolean on,String focus){
            screen=on;screenKnown=true;
            if(!on)interactiveAt=-1;
            if(on&&locked&&focus!=null){
                locked=false;
                // Do not resurrect the app that was in front before a missed unlock.
                if(!focus.equals(owner()))resumed.clear();
            }
        }
        String currentOwner(){return owner();}
        public void apply(Event e) {
            switch(e.type) {
                case 1:
                    if(e.pkg!=null) {resumed.remove(e.activityKey());resumed.put(e.activityKey(),e.pkg);}
                    break; // ACTIVITY_RESUMED
                case 2: case 23: resumed.remove(e.activityKey()); break;
                case 15: screen=true;screenKnown=true;interactiveAt=e.time;break;
                case 16: screen=false;screenKnown=true;interactiveAt=-1;break;
                case 17: locked=true; break;
                case 18: locked=false; break;
                case 26: seed(false,false);break;
                case 27:
                    if(screen&&interactiveAt>=0&&e.time>=interactiveAt&&e.time-interactiveAt<=STARTUP_WINDOW_MS)
                        resumed.clear();
                    else seed(false,false);
                    break;
            }
        }
        public void seed(boolean interactive, boolean keyguard) { resumed.clear();screen=interactive;locked=keyguard;screenKnown=true;interactiveAt=-1; }
        private String owner() {
            if(!screen)return OFF;if(locked)return OTHER;
            String top=OTHER;for(String pkg:resumed.values())top=pkg;return top;
        }
        public Map<String,Long> split(long start, long end, List<Event> events) {
            return split(start,end,events,null);
        }
        public Map<String,Long> split(long start,long end,List<Event> events,ScreenSpan spans) {
            Map<String,Long> result = new LinkedHashMap<>();
            long cursor=start;
            for(Event e:events) {
                if(e.time <= start) {apply(e);continue;}
                if(e.time > end) break;
                add(result,owner(),e.time-cursor);if(spans!=null&&e.time>cursor)spans.accept(cursor,e.time,screen,owner());apply(e);cursor=e.time;
            }
            add(result,owner(),end-cursor);if(spans!=null&&end>cursor)spans.accept(cursor,end,screen,owner());return result;
        }
        private static void add(Map<String,Long> m,String key,long dt) {
            if(dt>0) m.put(key,m.getOrDefault(key,0L)+dt);
        }
    }
}
