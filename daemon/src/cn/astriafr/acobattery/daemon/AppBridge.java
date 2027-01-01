package cn.astriafr.acobattery.daemon;

import android.content.Context;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.SystemClock;
import cn.astriafr.acobattery.common.AppMetadataRequest;
import org.json.*;
import cn.astriafr.acobattery.common.FriendlyError;
import cn.astriafr.acobattery.common.OperationTimeout;
import cn.astriafr.acobattery.common.RecordingGate;
import cn.astriafr.acobattery.common.ProcessResponse;
import cn.astriafr.acobattery.common.StartupFailure;
import cn.astriafr.acobattery.common.StartupFeedback;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** One su session multiplexes commands and visible-page streams. */
public final class AppBridge {
    static final String ROOT="/data/adb/aco_battery_app/runtime/";
    static final ConcurrentHashMap<Integer,LocalSocket> streams=new ConcurrentHashMap<>();
    static final AtomicInteger tokens=new AtomicInteger(1000000000);
    private static final Semaphore streamSlots=new Semaphore(8);
    private static final ExecutorService commandPool=new ThreadPoolExecutor(
        0,12,30L,TimeUnit.SECONDS,new SynchronousQueue<>(),
        task->{Thread t=new Thread(task,"aco-command");t.setDaemon(true);return t;}
    );
    static synchronized void send(JSONObject value){System.out.println(value.toString());System.out.flush();}
    private static void sendBusy(String id,boolean streaming){
        try{send(new JSONObject().put("id",id).put("event",streaming?"error":"result").put("errno",1).put("stdout","").put("stderr","后台请求过多，请稍后重试。").put("message","后台请求过多，请稍后重试。"));}
        catch(Exception ignored){}
    }
    static LocalSocket connect(String action,JSONArray args)throws Exception{
        return connect(action,args,OperationTimeout.MAX_MS);
    }
    static LocalSocket connect(String action,JSONArray args,int timeout)throws Exception{
        return connect(action,args,timeout,0);
    }
    private static LocalSocket connect(String action,JSONArray args,int timeout,long deadline)throws Exception{
        OperationTimeout.requireStartBefore(deadline,SystemClock.elapsedRealtime());
        LocalSocket socket=new LocalSocket();
        try{
            socket.connect(new LocalSocketAddress(DaemonServer.SOCKET,LocalSocketAddress.Namespace.ABSTRACT));
            socket.setSoTimeout(Math.max(1,Math.min(OperationTimeout.MAX_MS,timeout)));
            JSONObject request=new JSONObject().put("action",action).put("args",args);
            if(deadline>0)request.put(OperationTimeout.START_BEFORE,deadline);
            OperationTimeout.requireStartBefore(deadline,SystemClock.elapsedRealtime());
            socket.getOutputStream().write((request.toString()+"\n").getBytes(StandardCharsets.UTF_8));
            return socket;
        }catch(Exception failure){
            try{socket.close();}catch(IOException close){failure.addSuppressed(close);}
            throw failure;
        }
    }
    static JSONObject api(String action,JSONArray args)throws Exception{
        return api(action,args,OperationTimeout.MAX_MS);
    }
    static JSONObject api(String action,JSONArray args,int timeout)throws Exception{
        return api(action,args,timeout,0);
    }
    private static JSONObject api(String action,JSONArray args,int timeout,long deadline)throws Exception{
        try(LocalSocket socket=connect(action,args,timeout,deadline)){
            return new JSONObject(DaemonServer.boundedLine(new BufferedReader(new InputStreamReader(socket.getInputStream(),StandardCharsets.UTF_8)),8388608));
        }
    }
    static String[] parse(String command){
        if(command==null||command.length()>6144)throw new IllegalArgumentException("命令无效");
        String base=ROOT+"bin/curve-client ",control="/system/bin/sh "+ROOT+"control.sh ";
        String route;
        if(command.startsWith("/system/bin/sh "+base)){route="api";command=command.substring(("/system/bin/sh "+base).length());}
        else if(command.startsWith(base)){route="api";command=command.substring(base.length());}
        else if(command.startsWith(control)){route="api";command=command.substring(control.length());}
        else throw new IllegalArgumentException("不支持的操作");
        String[] words=command.trim().split(" +");
        if(words.length<1)throw new IllegalArgumentException("参数无效");
        String action=words[0];
        if("app_icon".equals(action)||"app_labels".equals(action)){
            int max="app_icon".equals(action)?1:AppMetadataRequest.LABEL_BATCH;
            if(words.length<2||words.length>max+1)throw new IllegalArgumentException("应用列表无效");
            for(int i=1;i<words.length;i++)if(!AppMetadataRequest.valid(words[i]))throw new IllegalArgumentException("应用包名无效");
            String[] result=new String[words.length+1];result[0]=route;System.arraycopy(words,0,result,1,words.length);return result;
        }
        int limit=action.equals("set_monitor_appearance")?19:action.equals("set_settings")?18:17;
        if(words.length>limit)throw new IllegalArgumentException("参数无效");
        if("api".equals(route)){
            if(!java.util.Arrays.asList("status","list","detail","detail_curve","detail_sample","export_points","charge_integral","charge_events","performance","screen_usage","screen_off_spans","hour_apps","interval_apps","settle_usage","hour_energy","daily_usage","home_discharge_usage","battery_history","battery_history_detail","battery_history_delete","battery_history_record","battery_history_trend","cache_records","delete","record_retention","preview_record_retention","set_record_retention","sync_record_favorites","stage_record_favorites","live","watch","stop_watch","settings","default_settings","reset_settings","set_setting","reset_setting","grow_chart_ranges","set_settings","set_recording","set_discharge_notification","set_cell_count",CellProfile.SET_DOUBLE_CURRENT,CellProfile.SET_HALF_CURRENT,"set_fast","game_metrics","set_game_metrics","set_power_display","monitor_appearance","set_monitor_appearance","set_monitor_order",MonitorPosition.SET_SHIFT,"reset_monitor_appearance","reset_monitor_threshold","oplus_votes","cool_down_details",WirelessCharging.ACTION,ReserveSoc.ACTION,"set_oplus_vote","reset_oplus_votes","set_charging_mode",ChargingThermal.ACTION,AdvancedCharging.ACTION,Pd20W.STATUS,Pd20W.SET,"set_advanced_auto_restore","error_logs","error_log","clear_error_logs").contains(action))throw new IllegalArgumentException("未知操作");
            if(action.equals("charge_events")&&(words.length!=3||!words[1].matches("[1-9][0-9]{0,18}")||!words[2].matches("[0-9]{1,19}")))
                throw new IllegalArgumentException("无效控制事件参数");
            if(RecordRetention.handles(action)){
                try{RecordRetention.validateCommand(words);}
                catch(IOException invalid){throw new IllegalArgumentException(invalid.getMessage());}
            }else if(action.equals("daily_usage")){
                if(words.length!=4||!words[1].matches("[0-9]{1,20}")||!words[2].matches("[0-9]{1,20}")||!words[3].matches("[A-Za-z0-9_-]{1,4096}"))throw new IllegalArgumentException("使用情况参数无效");
            }else if(action.equals(WirelessCharging.ACTION)){
                if(words.length!=3||!WirelessCharging.command(words[1],words[2]))throw new IllegalArgumentException("无线充电参数无效");
            }else if(action.equals("set_oplus_vote")){
                if(words.length!=3||!words[2].matches("(?:-?[0-9]{1,5}|stock)"))throw new IllegalArgumentException("参数无效。");
                OplusVotes.editable(words[1]);
            }else if(action.equals(ReserveSoc.ACTION)){
                if(words.length!=2||!words[1].equals("stock")&&!ReserveSoc.valid(words[1]))throw new IllegalArgumentException("预留电量设置无效");
            }else if(action.equals("oplus_votes")){
                if(words.length!=1&&(words.length!=2||!"1".equals(words[1])))throw new IllegalArgumentException("参数无效。");
            }else if(action.equals(AdvancedCharging.ACTION)){
                if(words.length<2||words.length>4||!AdvancedCharging.valid(words[1],
                    words.length>=3?words[2]:"",words.length==4?words[3]:""))throw new IllegalArgumentException("进阶操作无效");
            }else if(action.equals(ChargingThermal.ACTION)){
                boolean extraToggle=words.length==3&&("stable".equals(words[1])||"shell".equals(words[1]))&&words[2].matches("[01]");
                boolean resetField=words.length==3&&"reset".equals(words[1])&&ChargingThermal.resettableField(words[2]);
                boolean shellTarget=words.length==3&&"shellTarget".equals(words[1])&&ShellTemperature.parseTarget(words[2])>=0;
                boolean advancedValue=words.length==3&&AdvancedChargeSettings.parse(words[1],words[2])>=0;
                if(!extraToggle&&!shellTarget&&!advancedValue&&!resetField&&(words.length<2||words.length>7||!words[1].matches("[01]")||
                    words.length>=3&&(!words[2].matches("[0-9]{3}")||!ChargingThermal.validTarget(Integer.parseInt(words[2])))||
                    words.length>=4&&!words[3].matches("[0-9]{4,5}")||
                    words.length>=5&&!words[4].matches("[0-9]{4,5}")||
                    words.length>=6&&!words[5].matches("[0-9]{4}")&&!(words.length==7&&"keep".equals(words[5]))||
                    words.length==7&&!words[6].matches("[0-9]{4}")))
                    throw new IllegalArgumentException("充电加速设置无效。");
            }else if(action.equals("set_charging_mode")){
                if(words.length!=2||!words[1].matches("[0-3]"))throw new IllegalArgumentException("充电模式无效。");
            }else if(action.equals(Pd20W.STATUS)){
                if(words.length!=1)throw new IllegalArgumentException("普通充电加速参数无效。");
            }else if(action.equals(MonitorPosition.SET_SHIFT)||action.equals("set_advanced_auto_restore")||action.equals(Pd20W.SET)||action.equals(CellProfile.SET_DOUBLE_CURRENT)||action.equals(CellProfile.SET_HALF_CURRENT)){
                if(words.length!=2||!words[1].matches("[01]"))throw new IllegalArgumentException("参数无效。");
            }else if(action.equals("set_monitor_order")){
                if(words.length!=2||!words[1].matches("[1-8]{8}"))throw new IllegalArgumentException("性能监视器显示顺序无效。");
            }else if(action.equals("set_cell_count")){
                if(words.length!=2||!words[1].matches("[12]"))throw new IllegalArgumentException("请选择单电芯或双电芯。");
            }else if(action.equals("set_setting")){
                if(words.length!=4||!words[1].matches("[0-9]{1,2}")||!words[2].matches(
                        words[1].equals("10")||words[1].equals("12")||words[1].equals("13")?"[0-9]{1,2}(?:\\.[0-9])?":"[0-9]{1,5}")
                        ||!words[3].matches("[01]"))throw new IllegalArgumentException("设置参数无效");
            }else if(action.equals("error_log")){
                if(words.length!=2||!words[1].matches("[0-9]{13,20}-[0-9a-f-]{36}"))throw new IllegalArgumentException("日志参数无效");
            }else if(action.equals("reset_settings")){
                if(words.length!=1)throw new IllegalArgumentException("恢复默认设置参数无效");
            }else for(int i=1;i<words.length;i++){
                if(i==2&&words[i].equals("-1")&&(action.equals("watch")||action.equals("live")))continue;
                if(action.equals("list")&&words.length==9&&i==8){
                    if(!RecordFilter.validFavoriteIds(words[i]))throw new IllegalArgumentException("收藏记录参数无效");
                    continue;
                }
                boolean decimalInterval=action.equals("set_settings")&&(i==11||i==13||i==14);
                if(!words[i].matches(decimalInterval?"[0-9]{1,2}(?:\\.[0-9])?":"[0-9]{1,20}"))throw new IllegalArgumentException("参数无效");
            }
        }
        String[] result=new String[words.length+1];result[0]=route;System.arraycopy(words,0,result,1,words.length);return result;
    }
    static void handle(JSONObject request){
        String id=request.optString("id");boolean streaming=request.optBoolean("stream");
        try{
            if("initialize".equals(request.optString("action"))&&id.startsWith("native-")){
                String owner=Admin.ownerToken(android.os.Process.myPid());
                long deadline=OperationTimeout.deadline(request.optInt("timeoutMs",OperationTimeout.MAX_MS));
                JSONObject current=Admin.status(deadline);
                send(new JSONObject().put("id",id).put("event","startup_phase").put("message",Admin.ready(current)?"正在连接后台…":"正在启动后台…"));
                JSONObject healthy=Admin.ensure(current,deadline);
                if(new File(Owner.BASE,RecordingGate.DISABLED).exists()&&healthy.optBoolean("recordingEnabled")){
                    JSONObject paused=api("set_recording",new JSONArray().put(0),OperationTimeout.remaining(deadline));
                    if(!paused.optBoolean("ok"))throw new IOException(paused.optString("error","无法暂停记录。"));
                    healthy=Admin.status(deadline);if(!Admin.ready(healthy))throw new IOException("后台连接尚未就绪。");
                }
                if(request.optBoolean("commit")){
                    if(!healthy.optBoolean("recorderReady")||!Admin.sameRecorder(healthy,
                        cn.astriafr.acobattery.common.RuntimePayload.daemonHash(Owner.RUNTIME)))
                        throw new IOException("新版记录后台尚未完成启动检查。");
                    OperationTimeout.remaining(deadline);
                    Admin.transaction().commit(owner);
                }else if(!new File(Owner.BASE,"initialized").exists()){
                    java.nio.file.Files.write(new File(Owner.BASE,"initialized").toPath(),new byte[0]);
                }
                if(!StartupFeedback.notices(null,healthy).isEmpty()){
                    try{
                        int remaining=OperationTimeout.remaining(deadline);
                        if(remaining>500)healthy.put("fallbackDiagnostics",api("diagnostics",new JSONArray(),Math.min(1000,remaining-250)));
                        else healthy.put("diagnosticsError","初始化已完成，剩余时间不足，跳过附加后台日志读取。");
                    }
                    catch(Exception diagnosticError){healthy.put("diagnosticsError",diagnosticError.toString());}
                }
                send(new JSONObject().put("id",id).put("event","startup_ready").put("status",healthy));
                return;
            }
            if(AdvancedRestore.UPGRADE_ACTION.equals(request.optString("action"))&&id.startsWith("native-")){
                JSONArray args=new JSONArray().put(request.getLong("versionCode")).put(request.getBoolean("updatedInstall"));
                JSONObject result=api(AdvancedRestore.UPGRADE_ACTION,args,OperationTimeout.MAX_MS);
                send(new JSONObject().put("id",id).put("event","result").put("errno",0).put("stdout",result.toString()).put("stderr",""));
                return;
            }
            if("install_boot_entry".equals(request.optString("action"))&&id.startsWith("native-")){
                JSONObject result=new JSONObject().put("ok",true);
                try{Owner.installBootEntry();}
                catch(IOException|SecurityException|UnsupportedOperationException error){
                    result.put("bootEntryError",error.toString());
                }
                send(new JSONObject().put("id",id).put("event","result").put("errno",0).put("stdout",result.toString()).put("stderr",""));
                return;
            }
            String[] words=parse(request.getString("command"));String action=words[1];JSONArray args=new JSONArray();for(int i=2;i<words.length;i++)args.put(words[i]);
            if(action.equals("stop_watch")){
                int token=args.getInt(0);closeStream(streams.remove(token));
                send(new JSONObject().put("id",id).put("event","result").put("errno",0).put("stdout","{\"ok\":true}\n").put("stderr",""));return;
            }
            if(streaming){
                if(!action.equals("watch"))throw new IllegalArgumentException("仅支持实时订阅");
                int token=tokens.incrementAndGet();
                try(LocalSocket socket=connect(action,args)){
                    if(args.optInt(2,0)==DaemonServer.BATTERY_INFO_WATCH_MODE)socket.setSoTimeout(DaemonServer.BATTERY_INFO_STREAM_TIMEOUT_MS);
                    streams.put(token,socket);send(new JSONObject().put("id",id).put("event","stdout").put("data",new JSONObject().put("streamPid",token).toString()+"\n"));
                    BufferedReader in=new BufferedReader(new InputStreamReader(socket.getInputStream(),StandardCharsets.UTF_8));String line;
                    while((line=DaemonServer.boundedLine(in,8388608))!=null)send(new JSONObject().put("id",id).put("event","stdout").put("data",line+"\n"));
                }finally{streams.remove(token);}
                send(new JSONObject().put("id",id).put("event","exit").put("code",0));
            }else{
                long deadline=request.optLong(OperationTimeout.START_BEFORE,0);
                JSONObject result=api(action,args,OperationTimeout.MAX_MS,deadline);
                send(new JSONObject().put("id",id).put("event","result").put("errno",0).put("stdout",result.toString()+"\n").put("stderr",""));
            }
        }catch(Throwable e){
            String message=FriendlyError.message(e);
            try{
                JSONObject error=new JSONObject().put("id",id).put("event",streaming?"error":"result").put("errno",1).put("stdout","").put("stderr",message).put("message",message);
                if("initialize".equals(request.optString("action"))&&id.startsWith("native-"))error.put("diagnostics",StartupFailure.details(e));
                send(error);
            }catch(Exception ignored){}
        }
    }
    public static void main(String[] args)throws Exception{
        if(android.os.Process.myUid()!=0)throw new SecurityException("root required");
        send(new JSONObject().put("event","ready"));
        BufferedReader in=new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8));String line;
        while((line=DaemonServer.boundedLine(in,8192))!=null){
            if(line.trim().isEmpty())continue;
            final JSONObject request;
            try{request=new JSONObject(line);}
            catch(JSONException invalid){
                System.err.println("AppBridge: invalid request: "+invalid.getMessage());
                continue;
            }
            if(request.optBoolean("stream")){
                if(!streamSlots.tryAcquire()){
                    sendBusy(request.optString("id"),true);
                    continue;
                }
                Thread t=new Thread(()->{
                    try{handle(request);}
                    finally{streamSlots.release();}
                },"aco-stream");
                t.setDaemon(true);
                t.start();
            }else{
                try{commandPool.execute(()->handle(request));}
                catch(RejectedExecutionException busy){sendBusy(request.optString("id"),false);}
            }
        }
        commandPool.shutdownNow();
        for(LocalSocket socket:streams.values())closeStream(socket);
        System.exit(0); // Foreground bridge exits; detached recorder continues.
    }
    private static void closeStream(LocalSocket socket){
        if(socket==null)return;
        try{socket.shutdownInput();}catch(IOException ignored){}
        try{socket.close();}catch(IOException ignored){}
    }
}
