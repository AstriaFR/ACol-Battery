package cn.astriafr.acobattery.daemon;

import java.util.*;
import cn.astriafr.acobattery.common.AppMetadataRequest;

/** Pure JDK usage attribution rules: timeline boundaries, hourly energy splitting and weighted game app FPS. */
public final class UsageAccountingTest {
    static void check(boolean result,String message){if(!result)throw new AssertionError(message);}
    static void close(double actual,double expected){if(Math.abs(actual-expected)>1e-9)throw new AssertionError(actual+" != "+expected);}
    static Core.Event event(long time,int type,String pkg){return new Core.Event(time,type,pkg,pkg,1);}
    static void duration(Map<String,Long> split,String owner,long expected){
        long actual=split.getOrDefault(owner,0L);
        if(actual!=expected)throw new AssertionError(owner+": "+actual+" != "+expected);
    }

    static void cloneUsage()throws Exception{
        String pkg="com.example.chat",clone=CloneProfiles.key(999,pkg);
        check(CloneProfiles.key(0,pkg).equals(pkg)&&clone.equals(pkg+"@999"),"stable identity");
        check(CloneProfiles.isClone(12,"android.os.usertype.profile.CLONE","",0,false),"system clone");
        check(CloneProfiles.isClone(999,"android.os.usertype.profile.MANAGED","Multi-App",0,true),"vendor clone");
        check(!CloneProfiles.isClone(10,"android.os.usertype.profile.MANAGED","Work",0,true),"work profile");
        check(!CloneProfiles.isClone(999,"android.os.usertype.profile.PRIVATE","Multi-App",0,true),"private profile");
        check(!CloneProfiles.isClone(999,"android.os.usertype.profile.MANAGED","Work",0,true),"id alone");
        check(AppMetadataRequest.validKey(clone)&&!AppMetadataRequest.valid(clone),"cache keys are not RPC packages");
        for(String key:new String[]{"com.app@0","com.app@-1","com.app@99999","app@1@2","../app@999","app@007"})
            check(!AppMetadataRequest.validKey(key),"invalid key "+key);
        check(AppMetadataRequest.displayName(clone,"聊天（分身）").equals("聊天（分身）"),"duplicate suffix");
        check(AppMetadataRequest.displayName(clone,clone).equals(pkg+"（分身）"),"package fallback");
        for(int type:new int[]{15,16,17,18,26,27})
            check(DeferredStats.includeUsageEvent(type,0)&&!DeferredStats.includeUsageEvent(type,999),"device event duplicated");
        for(int type:new int[]{1,2,23})check(DeferredStats.includeUsageEvent(type,999),"missing clone edge");
        // Same package, activity class and instance number, with delayed stops.
        List<Core.Event> events=Arrays.asList(event(0,15,null),
            new Core.Event(0,1,pkg,"Main",7),new Core.Event(80000,1,clone,"Main",7),
            new Core.Event(81000,23,pkg,"Main",7),event(170000,16,null),event(200000,15,null),
            new Core.Event(210000,1,pkg,"Main",7),new Core.Event(211000,2,clone,"Main",7));
        ScreenUsage.Builder spans=new ScreenUsage.Builder();
        Map<String,Long> split=new Core.Timeline().split(0,240000,events,spans);
        duration(split,pkg,110000);duration(split,clone,100000);duration(split,Core.OFF,30000);
        check(split.size()==3,"unexpected app");
        long[] on=new long[24],covered=new long[24];
        List<Map<String,Long>> apps=new ArrayList<>();
        for(int i=0;i<24;i++)apps.add(new LinkedHashMap<>());
        DailyUsage.replay(new Core.Timeline(),events,0,240000,TimeZone.getTimeZone("UTC"),on,covered,apps);
        duration(apps.get(0),pkg,110000);duration(apps.get(0),clone,100000);
        check(on[0]==210000&&covered[0]==240000,"double counted screen time");
        GameAppFps fps=new GameAppFps();
        fps.sample(40000,fpsRow(40000,"60",0,1000),0,spans.apps);
        fps.sample(100000,fpsRow(100000,"90",0,1000),0,spans.apps);
        close(fps.average(pkg),60);close(fps.average(clone),90);
        Core.Timeline stale=new Core.Timeline();stale.seed(true,false);stale.apply(event(0,1,pkg));
        DeferredStats.Sample a=sample(0,true,0,clone),b=sample(120000,true,0,clone);
        duration(DeferredStats.attributeInterval(stale,a,b,Collections.emptyList(),new ScreenUsage.Builder()),clone,120000);
        check(stale.currentOwner().equals(pkg),"sampled clone leaked into later intervals");
        duration(DeferredStats.attributeInterval(stale,a,b,Arrays.asList(event(40000,16,null),event(70000,15,null)),
            new ScreenUsage.Builder()),Core.OFF,30000);
    }

    static void timelineBoundaries()throws Exception{
        Core.Timeline timeline=new Core.Timeline();timeline.seed(true,false);
        timeline.apply(event(0,1,"first"));
        duration(timeline.split(0,60000,Collections.emptyList()),"first",60000);
        // Delayed screen/app events timestamped at the boundary apply to the next interval without double-counting.
        duration(timeline.split(60000,120000,Arrays.asList(event(60000,16,null))),Core.OFF,60000);
        duration(timeline.split(120000,180000,Arrays.asList(event(120000,15,null))),"first",60000);
        duration(timeline.split(180000,240000,Arrays.asList(event(180000,1,"second"))),"second",60000);

        timeline=new Core.Timeline();timeline.seed(true,false);timeline.apply(event(0,1,"game"));
        duration(timeline.split(0,20000,Collections.emptyList()),"game",20000);
        timeline.apply(event(20000,16,null));
        duration(timeline.split(20000,60000,Arrays.asList(event(20000,16,null))),Core.OFF,40000);
        timeline.apply(event(60000,15,null));
        Map<String,Long> mixed=timeline.split(60000,120000,Arrays.asList(event(60000,15,null),event(90000,1,"next")));
        duration(mixed,"game",30000);duration(mixed,"next",30000);

        timeline=new Core.Timeline();timeline.seed(true,false);timeline.apply(event(0,1,"normal"));
        timeline.split(0,20000,Collections.emptyList());timeline.apply(event(20000,16,null));
        duration(timeline.split(20000,80000,Collections.emptyList()),Core.OFF,60000);
        timeline.seed(false,false);duration(timeline.split(0,60000,Collections.emptyList()),Core.OFF,60000);

        timeline.seed(true,false);timeline.apply(event(0,1,"z-first"));timeline.apply(event(1,1,"a-second"));
        Core.Timeline restored=new Core.Timeline();DeferredStats.decode(restored,DeferredStats.encode(timeline));
        duration(restored.split(2,1002,Collections.emptyList()),"a-second",1000);
        restored.apply(event(1002,2,"a-second"));duration(restored.split(1002,2002,Collections.emptyList()),"z-first",1000);
    }

    static void startupScreen()throws Exception{
        Core.Timeline timeline=new Core.Timeline();
        long[] on=new long[24],covered=new long[24];
        List<Map<String,Long>> apps=new ArrayList<>();
        for(int i=0;i<24;i++)apps.add(new HashMap<>());
        TimeZone utc=TimeZone.getTimeZone("UTC");
        // Two framework restarts. The second reports screen-on 83 ms before startup.
        List<Core.Event> events=Arrays.asList(event(0,15,null),event(605997,26,null),
            event(763000,15,null),event(763010,27,null),event(763039,26,null),
            event(1554000,15,null),event(1554010,17,null),event(1554083,27,null),
            event(1558000,18,null),event(1558000,1,"reader"));
        check(DailyUsage.replay(timeline,events,0,5315807,utc,on,covered,apps),"missed startup repair");
        check(on[0]==605997+39+3600000-1554000&&on[1]==1715807,"screen time stuck or shutdown gap credited");
        check(covered[0]+covered[1]==5315807&&timeline.screenOn(),"incomplete replay");
        duration(apps.get(0),"reader",3600000-1558000);
        duration(apps.get(1),"reader",1715807);

        timeline.apply(event(6000000,15,null));timeline.apply(event(6000001,17,null));
        Core.Timeline restored=new Core.Timeline();DeferredStats.decode(restored,DeferredStats.encode(timeline));
        restored.apply(event(6000083,27,null));
        check(restored.screenOn()&&restored.snapshot().locked,"startup straddling checkpoint");
        restored.apply(event(6000090,18,null));
        check(restored.currentOwner().equals(Core.OTHER),"stale activity survived restart");
        restored.apply(event(6000091,16,null));restored.apply(event(6000092,27,null));
        check(!restored.screenOn(),"explicit screen off must win");
        restored.apply(event(6000100,15,null));restored.apply(event(6060100,27,null));
        restored.apply(event(6060200,18,null));restored.apply(event(6060300,1,"reader"));
        check(!restored.screenOn(),"stale screen, unlock or resume inferred screen-on");
        check(DailyUsage.replay(restored,Arrays.asList(event(86399000,15,null),event(86399000,27,null)),
            86400000,86401000,utc,on,covered,apps),"midnight lost startup edge");
        check(!DailyUsage.replay(restored,Arrays.asList(event(86399000,15,null),event(86399010,27,null),event(86399020,26,null)),
            86400000,86401000,utc,on,covered,apps)&&!restored.screenOn(),"unrelated previous-day startup");
    }

    static DeferredStats.Sample sample(long x,boolean on,long since,String pkg){
        DeferredStats.Sample s=new DeferredStats.Sample();
        s.x=x;s.wall=10000+x;s.screen=on;s.screenSince=since;s.focus=pkg;
        return s;
    }
    static void sampledAttribution(){
        Core.Timeline timeline=new Core.Timeline();
        DeferredStats.Sample a=sample(0,true,0,"reader"),b=sample(120000,true,0,"reader");
        ScreenUsage.Builder spans=new ScreenUsage.Builder();
        timeline.seed(false,true);
        duration(DeferredStats.attributeInterval(timeline,a,b,Collections.emptyList(),spans),"reader",120000);
        check(spans.apps.size()==1&&spans.apps.get(0).pkg.equals("reader")&&spans.spans.get(0).on,"hourly spans must match totals");
        check(timeline.currentOwner().equals(Core.OTHER),"sampled app must not leak into later intervals");
        timeline.seed(false,true);timeline.apply(event(0,1,"before.lock"));
        duration(DeferredStats.attributeInterval(timeline,a,b,Collections.emptyList(),new ScreenUsage.Builder()),"reader",120000);
        check(timeline.currentOwner().equals(Core.OTHER),"stale task after unlock");
        timeline.seed(false,true);timeline.apply(event(0,1,"reader"));
        duration(DeferredStats.attributeInterval(timeline,a,b,Collections.emptyList(),new ScreenUsage.Builder()),"reader",120000);
        timeline.seed(true,false);
        duration(DeferredStats.attributeInterval(timeline,a,sample(120000,true,0,"another"),Collections.emptyList(),new ScreenUsage.Builder()),Core.OTHER,120000);
        Map<String,Long> activity=DeferredStats.attributeInterval(timeline,a,b,Arrays.asList(
            event(30000,1,"another"),event(100000,2,"another")),new ScreenUsage.Builder());
        duration(activity,"another",70000);duration(activity,Core.OTHER,50000);
        timeline.seed(true,false);timeline.apply(event(0,1,"reader"));
        Map<String,Long> explicit=DeferredStats.attributeInterval(timeline,a,b,Arrays.asList(
            event(30000,16,null),event(90000,15,null)),new ScreenUsage.Builder());
        duration(explicit,Core.OFF,60000);duration(explicit,"reader",60000);
        Map<String,Long> locked=DeferredStats.attributeInterval(timeline,a,b,Collections.singletonList(event(30000,17,null)),new ScreenUsage.Builder());
        duration(locked,"reader",20000);duration(locked,Core.OTHER,100000);
        DeferredStats.Sample off=sample(120000,false,90000,null);
        Map<String,Long> sleep=DeferredStats.attributeInterval(timeline,a,off,Collections.emptyList(),new ScreenUsage.Builder());
        duration(sleep,"reader",90000);duration(sleep,Core.OFF,30000);
        Map<String,Long> wake=DeferredStats.attributeInterval(timeline,off,sample(240000,true,160000,"reader"),Collections.emptyList(),new ScreenUsage.Builder());
        duration(wake,Core.OFF,40000);duration(wake,"reader",80000);
        timeline.seed(false,false);
        duration(DeferredStats.attributeInterval(timeline,sample(0,true,-1,null),sample(120000,true,-1,null),
            Collections.emptyList(),new ScreenUsage.Builder()),Core.OFF,120000);
    }

    static void hourlyEnergy(){
        TimeZone zone=TimeZone.getTimeZone("Asia/Shanghai");Calendar c=Calendar.getInstance(zone);
        c.clear();c.set(2026,Calendar.OCTOBER,29);long day=c.getTimeInMillis(),hour=3600000;
        List<ScreenUsage.AppSpan> spans=Arrays.asList(
            new ScreenUsage.AppSpan(day,day+hour/2,"app.a"),
            new ScreenUsage.AppSpan(day+hour/2,day+hour,Core.OFF),
            new ScreenUsage.AppSpan(day+hour,day+2*hour,"app.b"));
        HourlyEnergy data=new HourlyEnergy(spans,day,day+24*hour,zone);
        data.add(day-1000,day+2*hour,2);
        close(data.wh[0],2);close(data.wh[1],2);
        close(data.apps.get(0).get("app.a"),1);close(data.apps.get(0).get(Core.OFF),1);close(data.apps.get(1).get("app.b"),2);
        // Short intervals and high powers remain valid for accounting.
        data.add(day+2*hour,day+2*hour+5000,18);
        close(data.wh[2],.025);close(data.apps.get(2).get(Core.OTHER),.025);
        data.add(day+3*hour,day+4*hour,0);close(data.covered[3],hour);
        data.add(day+4*hour,day+5*hour,Double.NaN);data.add(day+4*hour,day+5*hour,-2);
        close(data.covered[4],0);
        data.add(day+24*hour-30000,day+24*hour+30000,12);close(data.wh[23],.1);
        double total=0,assigned=0;
        for(int h=0;h<24;h++){total+=data.wh[h];for(double wh:data.apps.get(h).values())assigned+=wh;}
        close(total,4.125);close(assigned,total);

        HourlyEnergy game=new HourlyEnergy(Collections.emptyList(),day,day+hour,zone);
        HourlyEnergy.RmMinutes minute=new HourlyEnergy.RmMinutes(game,day);
        minute.sample(0,5000,4000,0);minute.sample(1000,4990,4000,0);
        close(game.wh[0],0);
        minute.sample(60000,4980,4000,0);close(game.wh[0],.08);
        minute.sample(90000,4975,4000,0);minute.finish();close(game.wh[0],.1);
        minute.sample(100000,4970,4000,8);close(game.wh[0],.1);

        ScreenUsage.Builder actual=new ScreenUsage.Builder();
        actual.accept(day+hour,day+hour+60000,true,"clock.app");
        ScreenUsage.Builder aligned=actual.onRecordClock(day+hour,day+hour+60000,day,day+60000);
        HourlyEnergy corrected=new HourlyEnergy(aligned.apps,day,day+hour,zone);corrected.add(day,day+60000,6);
        close(corrected.wh[0],.1);close(corrected.apps.get(0).get("clock.app"),.1);
        check(aligned.spans.get(0).start==day&&aligned.spans.get(0).end==day+60000,"Screen clock not aligned");
    }

    static String fpsRow(long x,String fps,int gap,long duration){
        return "["+x+","+fps+",null,null,null,null,"+gap+","+duration+"]";
    }

    static void gameAppFps()throws Exception{
        long wall=100000;
        List<ScreenUsage.AppSpan> spans=Arrays.asList(
            new ScreenUsage.AppSpan(wall,wall+5000,"app.a"),
            new ScreenUsage.AppSpan(wall+5000,wall+10000,"app.b"),
            new ScreenUsage.AppSpan(wall+10000,wall+12000,Core.OFF));
        GameAppFps fps=new GameAppFps();
        fps.sample(1000,fpsRow(1000,"60",0,1000),wall,spans);
        fps.sample(4000,fpsRow(4000,"120",0,3000),wall,spans);
        fps.sample(6000,fpsRow(6000,"90",0,2000),wall,spans);
        fps.sample(7000,fpsRow(7000,"null",0,1000),wall,spans);
        fps.sample(8000,fpsRow(8000,"120",1,1000),wall,spans);
        fps.sample(9000,fpsRow(9000,"0",0,1000),wall,spans);
        fps.sample(11000,fpsRow(11000,"60",0,1000),wall,spans);
        check(fps.average("app.a")==105,"Average must be weighted by covered sample time");
        check(fps.average("app.b")==0,"Missing, gap and app transition samples are excluded; zero FPS is valid");
        check(fps.average(Core.OFF)==null,"Standby cannot have app FPS");
        GameAppFps resumed=GameAppFps.restore(fps.sampleX,fps.encode());
        resumed.sample(9000,fpsRow(9000,"60",0,1000),wall,spans);
        check(resumed.average("app.b")==0,"Already settled sample cannot be added again");
    }

    static void homeDischargeCalendarDays(){
        long h=3600000L, day=24*h;
        TimeZone zone=TimeZone.getTimeZone("GMT+08:00");
        long midnight=2*day-8*h;
        Map<Long,ScreenUsage.Hours> pages=ScreenUsage.byDay(Arrays.asList(
            new ScreenUsage.Span(midnight-h/2,midnight+h/4,true),
            new ScreenUsage.Span(midnight+h/4,midnight+h/2,false),
            new ScreenUsage.Span(midnight+day,midnight+day+h/3,true)),
            midnight-h/2,midnight+day+h,zone);
        check(pages.size()==3,"one chart per local day");
        check(pages.get(midnight-day).on[23]==h/2,"before midnight belongs to previous day");
        check(pages.get(midnight).on[0]==h/4,"00:00 on the first day");
        check(pages.get(midnight+day).on[0]==h/3,"same hour on next day stays separate");
        check(pages.get(midnight).totalCovered==h/2,"off is confirmed coverage, gaps are unknown");
        check(pages.values().stream().mapToLong(a->a.totalOn).sum()==h/2+h/4+h/3,"total across days");
        check(ScreenUsage.byDay(Collections.emptyList(),midnight-h,midnight,zone).size()==1,
            "exclusive midnight does not create an extra page");
    }
    static void intervalPower()throws Exception{
        for(boolean on:new boolean[]{true,false}){
            String pkg=on?"reader":Core.OFF;
            double floor=on?0.4:0.03;
            check(!Core.includeInPowerAverage(Math.nextDown(floor),on),"strict lower bound");
            check(Core.includeInPowerAverage(floor,on),"include exact threshold");
            DeferredStats.UsageTotal t=new DeferredStats.UsageTotal();
            t.add(pkg,36000,36000,1,floor*5);
            t.add(pkg,60000,60000,0,0);
            t.add(pkg,60000,60000,2,Double.NaN);
            check(t.avgMs==0&&t.json(pkg,pkg).isNull("avgPower"),"no estimate without eligible energy");
            t.add(pkg,36000,36000,2,floor*10);
            t.add(pkg,72000,72000,4,20);
            check(t.ms==264000&&t.energyMs==204000&&t.avgMs==108000,"keep full duration and measured duration");
            close(t.energy,floor*15+20);
            close(t.mah,9);
            close(t.avgMwh,floor*10+20);
            close(t.json(pkg,pkg).getDouble("avgPower"),(floor+2)/3);
        }
        // 0.24 W across a screen transition. Only the screen-off part qualifies.
        DeferredStats.UsageTotal app=new DeferredStats.UsageTotal(),off=new DeferredStats.UsageTotal();
        app.add(Core.OTHER,15000,60000,1,4);
        off.add(Core.OFF,45000,60000,1,4);
        close(app.energy+off.energy,4);
        check(app.avgMs==0&&off.avgMs==45000,"split by screen state");
        close(off.json(Core.OFF,"off").getDouble("avgPower"),0.24);
    }
    public static void main(String[] args)throws Exception{
        intervalPower();
        cloneUsage();
        homeDischargeCalendarDays();
        timelineBoundaries();
        startupScreen();
        sampledAttribution();
        hourlyEnergy();
        gameAppFps();
        System.out.println("UsageAccounting: timeline boundaries, hourly energy splitting and game app FPS passed");
    }
}
