package cn.astriafr.acobattery.common;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.json.JSONObject;

public final class StartupDiagnosticsTest {
    static void check(boolean value,String text){if(!value)throw new AssertionError(text);}

    static JSONObject healthy()throws Exception{
        return new JSONObject().put("capabilities",31).put("screenListener",true).put("screenFallback",false)
            .put("screenStateKnown",true).put("cutoffAvailable",true).put("cellCount",2)
            .put("reading",new JSONObject().put("rm",4500).put("pct",80).put("cellCount",2)
                .put("voltage",4000).put("current",-500).put("temp",32).put("voltageSource","bcc").put("currentSource","bcc"));
    }

    static StartupFeedback.Notice find(List<StartupFeedback.Notice> list,String title){
        for(StartupFeedback.Notice n:list)if(n.title.equals(title))return n;
        throw new AssertionError("Missing notice: "+title);
    }

    static void failureLifecycle()throws Exception{
        File directory=Files.createTempDirectory("startup-failure-").toFile();
        File database=new File(directory,"records.db");byte[] original={1,3,5,7};Files.write(database.toPath(),original);
        try{
            String first=StartupFailure.begin(directory);check(StartupFailure.read(directory,first)==null,"Fresh launch inherited a failure");
            StartupFailure.record(directory,first,new IOException("SQLiteCantOpenDatabaseException: Is a directory"));
            StartupFailure.Failure failure=StartupFailure.read(directory,first);
            check(failure!=null&&failure.diagnostics.contains("Is a directory")&&failure.diagnostics.contains("StartupDiagnosticsTest.java"),"Technical detail or source location missing");
            check(StartupFailure.details(failure).contains("Is a directory"),"Forwarding dropped daemon diagnostics");

            String second=StartupFailure.begin(directory);check(!first.equals(second),"Launch token reused");
            StartupFailure.record(directory,first,new IOException("stale"));check(StartupFailure.read(directory,second)==null,"Stale writer changed current launch");
            StartupFailure.record(directory,second,new UnsatisfiedLinkError("dlopen failed: test.so not found"));
            check(StartupFailure.read(directory,first)==null,"Old launch consumed current failure");
            StartupFailure.clear(directory,first);check(StartupFailure.read(directory,second)!=null,"Old launch cleared new failure");
            try{StartupFailure.check(directory,second);throw new AssertionError("Failure was not raised");}
            catch(StartupFailure.Failure e){check(e.diagnostics.contains("UnsatisfiedLinkError"),"Native failure not preserved");}
            StartupFailure.clear(directory,second);check(StartupFailure.read(directory,second)==null,"Success did not clear failure");

            Files.write(new File(directory,StartupFailure.REPORT).toPath(),"incomplete json".getBytes("UTF-8"));
            check(StartupFailure.read(directory,second)==null,"Malformed file escaped reader");
            check(Arrays.equals(original,Files.readAllBytes(database.toPath())),"Startup status modified database");
            check(directory.listFiles(f->f.getName().endsWith(".tmp")).length==0,"Atomic report temp file leaked");
        }finally{for(File file:directory.listFiles())Files.delete(file.toPath());Files.delete(directory.toPath());}
    }

    static void feedback()throws Exception{
        check(StartupFeedback.notices(null,healthy()).isEmpty(),"Healthy startup must not prompt");
        check(StartupFeedback.notices(null,new JSONObject()).isEmpty(),"Missing optional checks must not invent failures");

        JSONObject unknownCells=healthy().put("cellCount",0);unknownCells.getJSONObject("reading").put("cellCount",1);
        check(StartupFeedback.notices(null,unknownCells).size()==1,"Unknown cell count must warn");
        check(StartupFeedback.notices(unknownCells,healthy()).isEmpty(),"Resolved count supersedes probe warning");

        JSONObject noBootEntry=healthy().put("bootEntryError","Permission denied: service.d");
        check(StartupFeedback.notices(null,noBootEntry).size()==1&&StartupFeedback.downgradeReport(null,noBootEntry).contains("Permission denied: service.d"),"Boot entry failure preserved");

        JSONObject optionalLog=healthy();optionalLog.getJSONObject("reading").put("fv",0).put("driverFull",false).put("enabled",true).put("online",false);
        check(StartupFeedback.notices(null,optionalLog).isEmpty(),"Idle charging log must not warn");
        optionalLog.getJSONObject("reading").put("fv",JSONObject.NULL).put("online",true);
        check(StartupFeedback.notices(null,optionalLog).isEmpty(),"Absent optional vendor log must not warn");

        check(!StartupFeedback.notices(null,healthy().put("usageError","服务尚未就绪")).isEmpty(),"Usage failure reported");
        JSONObject unknownPower=healthy();unknownPower.getJSONObject("reading").put("onlineKnown",false).put("online",JSONObject.NULL).put("onlineSource","unavailable");
        check(!StartupFeedback.notices(null,unknownPower).isEmpty(),"Unknown power connection reported");

        // Working fallbacks remain silent.
        JSONObject workingFallback=healthy().put("screenListener",false).put("screenFallback",true).put("screenEventApi","screen_broadcast").put("screenStateAvailable",true).put("cutoffAvailable",false);
        JSONObject fallbackReading=workingFallback.getJSONObject("reading");
        fallbackReading.put("onlineKnown",true).put("rmSource","android").put("voltageSource","android").put("currentSource","android");
        for(String source:new String[]{"android","battery_service"}){
            fallbackReading.put("onlineSource",source);
            check(StartupFeedback.notices(null,workingFallback).isEmpty(),"Working fallbacks must be silent");
        }

        // Combined probe/backend diagnostics and deduplication.
        JSONObject diagnosticProbe=healthy().put("nativeDiagnostics","timerfd_create: errno=1").put("fallbackDiagnostics",new org.json.JSONArray().put("剩余容量缺失\nNoSuchFileException"));
        unknownPower.put("fallbackDiagnostics",new JSONObject().put("native","wake_lock: errno=13").put("entries",new org.json.JSONArray().put("充电连接状态不可用\nSecurityException")));
        String fallbackReport=StartupFeedback.downgradeReport(diagnosticProbe,unknownPower);
        check(fallbackReport.contains("NoSuchFileException")&&fallbackReport.contains("SecurityException")&&fallbackReport.contains("timerfd_create")&&fallbackReport.contains("wake_lock")&&!fallbackReport.contains("\n\n"),"Downgrade report preserves compact probe/backend diagnostics");
        String fallbackDetail=ErrorReport.concise(fallbackReport);
        check(fallbackDetail.contains("timerfd_create")&&!fallbackDetail.contains("reading.pct"),"Concise report keeps failing interface without routine readings");

        FallbackDiagnostics.record("重复读取",new IOException("first"));FallbackDiagnostics.record("重复读取",new IOException("again"));
        check(FallbackDiagnostics.snapshot().length()==1,"Repeated sampling errors must be deduplicated");

        JSONObject probe=healthy().put("nativeCapabilities",0).put("screenListener",false).put("cutoffAvailable",false);
        check(StartupFeedback.notices(probe,healthy()).isEmpty(),"Real startup status overrides recovered probe failures");
        JSONObject pending=healthy().put("capabilities",27).put("wakeLockBackend","pending");
        check(StartupFeedback.notices(null,pending).isEmpty(),"A skipped wake lock probe is not a failure");
        find(StartupFeedback.notices(null,pending.put("wakeLockBackend","unavailable")),"唤醒锁不可用");
        check(StartupFeedback.notices(null,healthy().put("wakeLockBackend","android")).isEmpty(),"System wake lock is usable");

        JSONObject degraded=healthy().put("capabilities",0).put("screenListener",false).put("screenFallback",true).put("screenEventApi","state_poll").put("recordingEnabled",false).put("recordingProblem","未读到剩余容量");
        List<StartupFeedback.Notice> notices=StartupFeedback.notices(null,degraded);
        check(notices.size()>=3,"Degraded capabilities, polling screen and paused recording must all report");
        degraded.put("screenStateAvailable",false);
        check(!StartupFeedback.notices(null,degraded).isEmpty(),"Unavailable screen state reported");

        check(StartupFeedback.notices(null,healthy().put("recordingEnabled",false)).isEmpty(),"Manual stop is not a downgrade");
        JSONObject transientLoss=healthy().put("recordingEnabled",true).put("powerStateAvailable",false).put("readingRecoveryProblem","未读到剩余容量");
        transientLoss.getJSONObject("reading").put("rm",JSONObject.NULL).put("onlineKnown",true);
        check(StartupFeedback.notices(null,transientLoss).size()==1,"Transient RM loss reports single recovery notice");

        // Summary extraction, stack-trace compaction, cyclic causes and database recovery eligibility.
        String legacy="概要：数据库不可用\n错误代码：旧编号\n--- 诊断输出 ---\nCLASSPATH=private\nat stack.trace\n";
        String summaryText=StartupFeedback.savedSummary(legacy);check(!summaryText.contains("CLASSPATH")&&!summaryText.contains("stack.trace"),"Legacy summary leaked diagnostics");
        String full=StartupFeedback.compactReport(legacy);check(full.contains("stack.trace")&&!full.contains("旧编号")&&!full.contains("\n\n"),"Compact report format violated");

        StartupFeedback.Failure timeout=StartupFeedback.failure("java.net.SocketTimeoutException: timeout");
        check(!timeout.reason.contains("Exception")&&StartupFeedback.savedSummary(timeout.text()+"\n--- 技术详情 ---\nat stack.trace").equals(timeout.text()),"Failure summary round-trip failed");
        check(StartupFeedback.failure(FriendlyError.message(new java.util.concurrent.TimeoutException())).reason.contains("超时"),"Handshake timeout lost cause");

        StackTraceElement shared=new StackTraceElement("Backend","run","Backend.java",12);
        Throwable cause=new IOException("root read failed"),extra=new IOException("rollback failed"),parent=new Exception("startup failed",cause);
        parent.setStackTrace(new StackTraceElement[]{shared});cause.setStackTrace(new StackTraceElement[]{new StackTraceElement("Gauge","read","Gauge.java",7),shared});extra.setStackTrace(new StackTraceElement[]{shared});parent.addSuppressed(extra);
        String details=StartupFeedback.technicalDetails(parent,e->"driver output\n\nread failed");
        check(details.contains("Gauge.read(Gauge.java:7)")&&details.indexOf("driver output")==details.lastIndexOf("driver output")&&!details.contains("\n\n"),"Technical details formatting failed");

        Throwable a=new Exception("A"),b=new Exception("B");a.initCause(b);b.initCause(a);
        check(StartupFeedback.technicalDetails(a,e->"").contains("循环引用"),"Cyclic cause chains must terminate");
        check(StartupFeedback.databaseProblem("SQLiteDatabaseCorruptException")&&StartupFeedback.databaseProblem("SQLiteCantOpenDatabaseException"),"Database errors must enable recovery");
        check(!StartupFeedback.databaseProblem("UnsatisfiedLinkError")&&!StartupFeedback.databaseProblem("未能取得 root 权限"),"Non-database errors must not offer DB reset");
        check(!StartupFeedback.databaseProblem("记录数据库版本 17 高于当前支持的版本 16"),"Schema mismatch is not corruption");
    }

    static void reportDetail(){
        String wrapper="技术详情\n异常：cn.astriafr.acobattery.RootSession$CommandFailure：系统未能完成当前操作，请重试初始化。\n"
            +"  at cn.astriafr.acobattery.RootSession.connect(RootSession.java:105)\n";
        String bridge="诊断输出\n技术详情\n异常：cn.astriafr.acobattery.common.StartupFailure$Failure：系统未能完成当前操作，请重试初始化。\n"
            +"  at cn.astriafr.acobattery.daemon.AppBridge.handle(AppBridge.java:77)\n";
        String backend="诊断输出\n技术详情\n异常：java.lang.IllegalStateException：The Typeface is not fully initialized.\n"
            +"  at android.graphics.Typeface.getNativeInstance(Typeface.java:234)\n"
            +"  at android.graphics.Paint.setTypeface(Paint.java:1649)\n"
            +"  at cn.astriafr.acobattery.daemon.PowerIndicator.<init>(PowerIndicator.java:52)\n"
            +"  at cn.astriafr.acobattery.daemon.Main.main(Main.java:122)";
        String summary=ErrorReport.concise("阶段：连接记录服务\n"+wrapper+bridge+backend);
        check(summary.contains("连接记录服务")&&summary.contains("The Typeface is not fully initialized")&&summary.contains("Typeface.java:234")&&summary.contains("PowerIndicator.java:52"),"Keep concrete cause and app call site");
        check(!summary.contains("AppBridge.java")&&!summary.contains("Paint.java")&&!summary.contains("诊断输出"),"Hide forwarding/intermediate frames");
        check(ErrorReport.concise(wrapper+bridge).contains("AppBridge.java:77"),"Keep forwarding site when no deeper cause");
        String runtime=ErrorReport.concise("充电连接状态不可用\njava.lang.IllegalStateException: /sys/class/power_supply/usb/online: Permission denied\n"
            +"  at cn.astriafr.acobattery.common.FallbackDiagnostics.record(FallbackDiagnostics.java:17)\n"
            +"  at cn.astriafr.acobattery.daemon.BatteryService.online(BatteryService.java:136)");
        check(runtime.contains("/sys/class/power_supply/usb/online: Permission denied")&&runtime.contains("BatteryService.java:136")&&!runtime.contains("FallbackDiagnostics.java"),"Keep runtime caller without logger frame");
    }

    public static void main(String[] args)throws Exception{
        failureLifecycle();feedback();reportDetail();
        System.out.println("Startup diagnostics: launch isolation, preserved causes, downgrade notices and reports passed");
    }
}
