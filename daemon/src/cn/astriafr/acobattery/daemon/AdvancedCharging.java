package cn.astriafr.acobattery.daemon;

import java.io.*;
import java.nio.file.*;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import android.os.SystemClock;
import org.json.*;
import static cn.astriafr.acobattery.daemon.AdvancedChargePolicy.*;
import static java.lang.Math.min;

/** One instance per recorder. Called under the same vote lock as basic acceleration. */
final class AdvancedCharging {
    static final String KEY="charge_advanced_v1",ACTION="charge_advanced";
    private final AdvancedChargeModule module;
    private final ChargingForceLease lease;
    private final ChargingCurrentOverride current;
    final ChargeEvents events=new ChargeEvents();
    private final String[] voteSource={""};
    private final String[] failures=new String[16];
    private Connection connection;
    private AdvancedChargeDevice device,preview;
    private long checkedAt=-1;
    private AdvancedChargePolicy policy;
    private final AdvancedPower power=new AdvancedPower();
    private AdvancedHandshake handshake=new AdvancedHandshake();
    private AdvancedHandshake.FirstFrame firstFrame=new AdvancedHandshake.FirstFrame();
    private String generation=nonce(),identity="";
    private int reduction;
    private enum PpsOption { STOCK, UNLOCK_5A, UNLOCK_6A }
    private PpsOption ppsOption=PpsOption.STOCK;
    private boolean enabled;
    private int pps55Limit;
    private String state="";
    private long mismatch=-1,lowSince=-1,repeatedStall=-1;
    private int warmBlocked;
    private int requested=-1,output=-1;
    private int lastType;
    static final String VOLTAGE_KEY="charge_advanced_voltage_v1";
    private String voltageBoot="",savedVoltage="";
    private java.util.function.Consumer<String> saveVoltage;
    private long missingIdentity=-1;

    AdvancedCharging(File data,ChargingForceLease lease,ChargingCurrentOverride current,String value,ChargingCurrentControl control){
        connection=new Connection(control,events);
        this.lease=lease;this.current=current;
        module=new AdvancedChargeModule(lease,data);
        String[] stored=value.split(":",-1);
        if((stored.length==3||stored.length==4)&&validReduction(stored[1])){
            if(stored.length==4){
                if("1".equals(stored[3]))ppsOption=PpsOption.UNLOCK_5A;
                if("2".equals(stored[3]))ppsOption=PpsOption.UNLOCK_6A;
            }
            reduction=Integer.parseInt(stored[1]);
            identity=stored[2];
            enabled="1".equals(stored[0])&&identity.matches("[0-9a-f]{32}");
        }
    }
    private static String nonce(){return UUID.randomUUID().toString().replace("-","");}
    private static boolean validReduction(String s){
        return s.matches("0|[1-9][0-9]?|100")&&Integer.parseInt(s)%5==0;
    }
    static boolean ppsSetting(String command){return "pps55".equals(command)||"pps6".equals(command);}
    static boolean valid(String command,String token,String arg){
        if("check".equals(command)||"state".equals(command))return token.isEmpty()&&arg.isEmpty();
        if(!token.matches("[0-9a-f]{32}"))return false;
        if(ppsSetting(command))return "1".equals(arg)||"0".equals(arg);
        return "reduce".equals(command)?validReduction(arg):("enable".equals(command)||"disable".equals(command))&&arg.isEmpty();
    }
    boolean enabled(){return enabled;}
    boolean unlock6(int type,AdvancedChargeDevice checked){
        return enabled&&type==PPS&&ppsOption==PpsOption.UNLOCK_6A&&checked.pps6Supported;
    }
    boolean configured(){return enabled||ppsOption!=PpsOption.STOCK||reduction!=0||owned();}
    boolean ownsPps(){return module.owned()&&module.type==PPS;}
    boolean owned(){return module.owned()||connection.paused;}
    boolean paused(){return connection.paused;}
    boolean voltageProtected(){return connection.trips>0;}
    boolean completed(){return connection.done;}
    String completionState(){return connection.completion()+" · 厂商控流";}
    boolean locked(){return connection.locked;}
    boolean negotiating(){return handshake.inProgress();}
    boolean fastBusCheck(long now){
        return enabled&&!negotiating()&&(lowSince>=0||connection.watchingSpike(now)||policy!=null&&policy.rail.fast());
    }
    boolean observesBus(long now){
        return enabled&&!negotiating()&&(policy!=null||connection.watchingSpike(now));
    }
    void observeBus(long now,double input,int cell,double raw,int cells){
        if(policy!=null)policy.observeBus(now,input,cell,raw,cells);
        else connection.observeReleased(now,input,cell,raw,cells);
    }
    boolean verifying(){return enabled&&handshake.stage==AdvancedHandshake.Stage.VERIFY;}
    void basic(Integer type){
        state=type!=null&&type==14?"SVOOC · 基础（厂商控流）":"";
        if(lastType!=0){lastType=0;device=null;}
    }
    boolean recovering(){return module.stopping();}
    int output(){return output;}
    Integer target(){return policy!=null&&output>0?policy.limits.target:null;}
    String state(){return recovering()?"进阶待恢复":lease!=null&&lease.restoreBlocked()?ChargingForceLease.RESTORE_ISSUE:state;}
    String activeNode(){return policy!=null&&output>0?ChargingThermal.protocol(module.type).name():"";}
    String source(){return policy!=null&&output>0?policy.source:"";}
    String stored(){
        String option=ppsOption==PpsOption.UNLOCK_5A?":1":ppsOption==PpsOption.UNLOCK_6A?":2":"";
        return (enabled?"1":"0")+":"+reduction+":"+identity+option;
    }
    void configure(String command,String token,String arg,AdvancedChargeDevice checked,java.util.function.Consumer<String> save)throws IOException{
        boolean previous=enabled;
        PpsOption previousOption=ppsOption;
        String id=identity,version=generation;
        int old=reduction;
        AdvancedChargeDevice priorDevice=device,priorPreview=preview;
        long priorAt=checkedAt;
        String priorState=state;
        change(command,token,arg,checked);
        try{save.accept(stored());}
        catch(RuntimeException failure){
            enabled=previous;ppsOption=previousOption;identity=id;generation=version;reduction=old;
            device=priorDevice;preview=priorPreview;checkedAt=priorAt;state=priorState;
            throw failure;
        }
    }
    void bindVoltageState(String boot,String saved,boolean master,java.util.function.Consumer<String> save){
        voltageBoot=boot;savedVoltage=saved;saveVoltage=save;
        if(master&&enabled)connection.restoreVoltage(saved,boot,identity);
    }
    private void rememberVoltage()throws IOException{
        writeVoltage(enabled?connection.voltageState(voltageBoot,identity):"");
    }
    private void writeVoltage(String value)throws IOException{
        if(saveVoltage==null||value.equals(savedVoltage))return;
        try{saveVoltage.accept(value);}
        catch(RuntimeException failure){throw new IOException("进阶电压保护状态保存失败",failure);}
        savedVoltage=value;
    }
    void reset()throws IOException{
        enabled=false;ppsOption=PpsOption.STOCK;pps55Limit=0;identity="";reduction=0;generation=nonce();unplug();
    }
    void unplug()throws IOException{
        writeVoltage("");
        power.reset();
        invalidate();connection=new Connection(connection.thermal,events);Arrays.fill(failures,null);
        firstFrame=new AdvancedHandshake.FirstFrame();
        warmBlocked=lastType=0;state="";lowSince=-1;
    }
    void disableProtection()throws IOException{
        if(connection.paused)AccelerationVotes.setThermalPause(false);
        writeVoltage("");
        connection.paused=connection.heatedDuringPause=false;
        connection.trips=0;connection.cap=Integer.MAX_VALUE;
    }
    void invalidate(){device=preview=null;checkedAt=-1;}
    void abort(){
        if(!module.owned()||module.stopping()||module.type==0)return;
        if(handshake.inProgress()||verifying()||connection.paused)connection.locked=true;
        failures[module.type]="进阶读写异常";
    }
    void release()throws IOException{
        state="";
        power.invalidate();
        pps55Limit=0;policy=null;requested=output=-1;repeatedStall=lowSince=mismatch=-1;handshake=new AdvancedHandshake();
        // Relinquishing a protocol or retrying cleanup does not cancel a voltage stop.
        try{module.stop();}finally{rememberVoltage();}
    }

    // A device-protected no-backup identity distinguishes app data loss from a locked CE store.
    static String appIdentity(){
        try{
            String user=Owner.read(new File(Owner.BASE,"owner.user"));
            if(!user.matches("[0-9]{1,6}"))return null;
            Path parent=Paths.get("/data/user_de",user,Owner.PACKAGE);
            Path key=parent.resolve("no_backup/charge-instance");
            if(Files.isRegularFile(key,LinkOption.NOFOLLOW_LINKS)){
                String id=OplusVotes.read(key);
                return id.matches("[0-9a-f]{32}")?id:null;
            }
            return Files.isDirectory(parent)&&Files.isReadable(parent)&&Files.notExists(key)?"":null;
        }catch(IOException|SecurityException unavailable){return null;}
    }
    boolean cleared(long now){
        if(!enabled)return false;
        String value=appIdentity();
        if(value==null||identity.equals(value)){missingIdentity=-1;return false;}
        if(!value.isEmpty())return true;
        if(missingIdentity<0)missingIdentity=now;
        return now-missingIdentity>=5000;
    }

    AdvancedChargeDevice inspect(long now,ChargingCompatibility profile,String issue,boolean fresh){
        if(fresh||preview==null||now-checkedAt>=30000){
            if(issue.isEmpty()&&recovering())issue="上次接管待恢复";
            String app=appIdentity();
            if(issue.isEmpty()&&(app==null||app.isEmpty()))issue="无法确认应用数据归属";
            preview=AdvancedChargeDevice.inspect(profile,issue,module.owned());
            checkedAt=now;
        }
        return preview;
    }
    void change(String command,String token,String arg,AdvancedChargeDevice checked)throws IOException{
        if(!valid(command,token,arg)||!generation.equals(token))throw new IOException("设置已更新，请重新进入进阶模式");
        if("enable".equals(command)){
            String app=appIdentity();
            if(enabled||owned()||checked==null||!checked.usable()||app==null||app.isEmpty())
                throw new IOException("进阶预检未通过");
            enabled=true;identity=app;device=null;state="";
        }else if("disable".equals(command)){
            enabled=false;identity="";invalidate();state="";
        }else if(ppsSetting(command)&&enabled&&!recovering()){
            boolean on="1".equals(arg),six="pps6".equals(command);
            if(on&&(checked==null||!checked.issue(PPS).isEmpty()||(six?!checked.pps6Supported:checked.pps55Target==0)))
                throw new IOException(six?"当前设备未通过 PPS 电流解限预检":"当前设备未通过 PPS 5 A 预检");
            ppsOption=!on?PpsOption.STOCK:six?PpsOption.UNLOCK_6A:PpsOption.UNLOCK_5A;
            if(!owned()||ownsPps())device=null;
        }else if("reduce".equals(command)&&enabled&&!owned()){
            reduction=Integer.parseInt(arg);
        }else throw new IOException("进阶接管期间无法修改");
        generation=nonce();
    }
    JSONObject page(boolean master,String basic)throws JSONException{
        JSONObject result=new JSONObject().put("enabled",enabled).put("token",generation)
            .put("available",preview!=null&&preview.usable()&&!owned()).put("recovering",recovering())
            .put("master",master).put("owned",owned());
        if(preview==null)return result;
        result.put("issue",preview.reason).put("conflict",preview.conflict).put("kmi",preview.key).put("apSvooc",preview.phy==2||preview.phy==3);
        JSONArray rows=new JSONArray();
        for(int type:AdvancedChargeDevice.TYPES){
            String reason=preview.compatibilityIssue(type);
            boolean compatible=reason.isEmpty();
            boolean active=policy!=null&&device!=null&&type==module.type&&!recovering();
            if(enabled&&reason.isEmpty()&&preview.conflict.isEmpty()&&failures[type]!=null)reason=failures[type];
            String label=active?gradeName(type):reason.isEmpty()?"兼容":reason;
            if(type==AP&&preview.phy==1)label="ADSP · 基础模式";
            else if(!reason.isEmpty()&&reason.equals(preview.reason))label="未通过公共检查";
            JSONObject row=new JSONObject().put("name",type==AP?"SVOOC":protocol(type))
                .put("reason",label).put("ok",reason.isEmpty()).put("compatible",compatible)
                .put("grade",active?grade(type,device.phy,module.mask):BASIC);
            if(enabled&&reason.isEmpty()){
                Limits l=active?policy.limits:preview.limits(type,reduction,0);
                row.put("target",l.target).put("maximum",l.maximum);
            }
            rows.put(row);
        }
        result.put("protocols",rows);
        if(preview.pps6Supported){
            result.put("pps6Supported",true).put("pps6Enabled",ppsOption==PpsOption.UNLOCK_6A);
        }else if(preview.pps55Target>0){
            boolean pps55=ppsOption==PpsOption.UNLOCK_5A;
            boolean live=enabled&&master&&module.registered()&&module.type==PPS;
            boolean active=live&&pps55&&pps55Limit>3000&&module.ppsVerified(preview.pps55Target);
            result.put("pps55Supported",true).put("pps55Enabled",pps55)
                .put("pps55Active",active).put("pps55Limit",live?pps55Limit:0)
                .put("pps55Unavailable",live&&pps55&&module.ppsUnavailable());
        }
        if(enabled||recovering()){
            String actual=recovering()||lease!=null&&lease.restoreBlocked()?state():!master?"已启用 · 加速已关闭":!state.isEmpty()?state:
                !basic.isEmpty()?basic:"等待充电";
            result.put("state",actual).put("reduction",reduction).put("active",policy!=null&&module.confirmed&&output>0)
                .put("requested",requested).put("output",output).put("source",source());
            if(module.registered())result.put("mask",module.mask).put("type",module.type)
                .put("armed",module.armedMask()).put("blocked",module.blocked).put("ladderHits",module.ladderHits)
                .put("patched",module.patched).put("warmActive",module.warmActive)
                .put("pdoHits",module.pdoHits).put("pdoRecovered",module.pdoRecovered).put("initSent",module.initSent).put("initOrig",module.initOrig).put("apDispatched",module.apDispatched)
                .put("apSeen",module.apSeen).put("tfgLimit",policy!=null&&policy.tfg.watching?policy.tfg.limit:0);
        }
        return result;
    }
    private String gradeName(int type){
        return grade(type,device.phy,module.mask)==COMPLETE?"完整进阶":"部分进阶 · 缺 "+missing(type,module.mask);
    }

    private boolean idle(String reason)throws IOException{
        try{current.release();}finally{if(owned())release();}
        state=reason;
        return true;
    }
    private boolean blockedByVote(long now)throws IOException{
        boolean held=idle("厂商限流保护");
        if(!voteSource[0].isEmpty())events.exit(now,"厂商限流保护 · "+voteSource[0]);
        return held;
    }
    private boolean protectedFallback(int type){
        return voltageProtected()||connection.guard(type).tripLimit()!=Integer.MAX_VALUE;
    }
    private boolean fail(int type,String reason)throws IOException{
        failures[type]=reason;
        return idle(protectedFallback(type)?"保护交回 · 厂商控流":protocol(type)+" · 基础（"+reason+"）");
    }
    void holdPause(long now,Integer cell,double raw,int hot,int target)throws IOException{
        if(!connection.paused)return;
        connection.heatedDuringPause|=ChargingCurrentControl.shouldPause(hot,target);
        // Reassert ownership even if the process died between saving the trip and writing MMI.
        try{rememberVoltage();}finally{AccelerationVotes.setThermalPause(true);}
        if(!connection.recover(now,cell,raw)){
            state="电压保护暂停";
            return;
        }
        try{rememberVoltage();}
        catch(IOException failure){connection.paused=true;throw failure;}
        // The shared pause remains owned until both temperature readings recover.
        AccelerationVotes.setThermalPause(connection.heatedDuringPause);
        state=connection.heatedDuringPause?"温控暂停充电":connection.locked?"保护交回":"电压回落 · 等待复核";
        connection.heatedDuringPause=false;
    }

    boolean pauseForHeat()throws IOException{
        try{idle("温控暂停充电");}
        finally{AccelerationVotes.setThermalPause(true);}
        output=0;
        return true;
    }

    private int apRestartCap(int hot,int target,int cell,int userMax)throws IOException{
        if((module.mask&EXTRA)==0||module.initSent!=0||module.cpLimit!=0||
            cell>=policy.limits.warn||hot>=target-5||hot>=device.warm[AP])return 0;
        String votes=OplusVotes.read(OplusVotes.Node.VOOC_CURR.directory.resolve("status"));
        AccelerationVotes.CurrentVotes live=AccelerationVotes.parseCurrentVotes(votes);
        if(live.forced||live.effective>ChargingCompatibility.MAX_DRIVER_CURRENT||
            live.effective<=0&&!(live.effective==-22&&"none".equals(live.effectiveVoter)))return 0;
        int cap=min(handshake.priorTarget(),min(userMax,device.apMax));
        if(live.effective>0)cap=min(cap,live.effective);
        return connection.apInitCap(AdvancedChargeDevice.safety(votes,cap),hot,target);
    }

    boolean negotiate(long now,int type,double input,boolean known,int hot,int target,Integer cell,
                      int originalMax,Map<String,String> log)throws IOException{
        if(!handshake.inProgress())return false;
        int previous=module.type;
        if(!enabled||device==null||!known||cell==null||!Double.isFinite(input)||hot>=device.overHigh||
            type>0&&type!=previous&&ChargingThermal.protocol(type)!=null||AccelerationVotes.hasUsbCoolDownVote()){
            connection.locked=true;
            return idle("重新协商已取消");
        }
        module.refresh(now);
        boolean exited=previous==AP&&handshake.apExited(now,type,input,log);
        boolean release=handshake.finishExit(now,previous,input,module.apSeen,exited);
        if(release&&previous==AP){
            // The first request can reach the driver before the next collector tick.
            int init=input>=4500?apRestartCap(hot,target,cell,originalMax):0;
            module.apply(now,0,policy.limits.ladder,false,false,0,init,false);
            module.endPulse();
            state="AP SVOOC · 重新协商";
            return true;
        }
        if(release)module.endPulse();
        if(handshake.resumed(now,previous,type,input,module.apSeen)){
            module.endIsolation();
            if(previous==AP)module.apply(now,0,policy.limits.ladder,false,false,0,0,false);
            policy=new AdvancedChargePolicy(previous,policy.limits,connection,baseline());
            policy.afterTimerReset(handshake.priorTarget());
            events.resumed(now,previous,input);
            state=handshake.stage==AdvancedHandshake.Stage.VERIFY?"重新协商 · 复核电流":"重新协商 · 恢复调节";
            return true;
        }
        if(handshake.stage==AdvancedHandshake.Stage.FAILED){
            connection.locked=true;return idle("重新协商超时 · 厂商控流");
        }
        int init=previous==AP&&handshake.apInitWindow(now)&&module.pulse()==0&&type>=0&&input>=4500&&input<=6500&&
            "1".equals(log.get("wired_online"))?apRestartCap(hot,target,cell,originalMax):0;
        module.apply(now,0,policy.limits.ladder,false,false,0,init,false);
        state=protocol(previous)+" · 重新协商";
        return true;
    }

    // Keep the verification clock running during a brief post-reset CP restart.
    // Release the current vote and disarm the session until high voltage and charging return.
    boolean waitStartup(long now,int reported,double input,boolean discharging,int cell,int hot,int target)throws IOException{
        if(!verifying()||device==null||policy==null||!module.owned()||
            !Double.isFinite(input)||hot>=device.overHigh||ChargingCurrentControl.shouldPause(hot,target)||
            reported!=module.type&&ChargingThermal.protocol(reported)!=null||
            !handshake.holdInterruption(now,high(module.type,input),discharging))return false;
        current.release();
        module.refresh(now);
        module.apply(now,0,policy.limits.ladder,false,false,0,0,false);
        if(!high(module.type,input))policy.lowInput(now,cell);
        policy.pauseStartup();
        power.invalidate();
        mismatch=lowSince=-1;
        requested=output=-1;state="重新协商 · 等待升压";
        return true;
    }

    private long baseline(){long[] sample=module.tfg();return sample==null?0:sample[2];}

    // A 5 V fallback can clear charge_type or charging status before the voltage settles.
    // Keep only an inactive session for debounce. A different fast protocol needs its own check.
    boolean fallingInput(long now,Integer reported,double input,double soc,Integer batt,Integer cell,boolean valid)throws IOException{
        if(!enabled||negotiating()||policy==null||policy.applied<=0)return false;
        if(!valid||cell==null||batt==null||!Core.validPercentage(soc)||!(input>=3500)||
                ChargingThermal.protocol(reported)!=null&&reported!=policy.type)
            return lowSince>=0&&idle("进阶 · 等待有效采样");
        if(high(policy.type,input))return lowSince>=0&&idle("升压恢复 · 等待复核");
        policy.lowInput(now,cell);
        if(lowSince<0)lowSince=now;
        if(policy.drop(now,input,batt,soc))
            return idle(connection.tail?completionState():"持续掉压 · 等待恢复");
        if(!lowBus(policy.type,input)&&now-lowSince>=4000)return idle("等待快充升压");
        current.release();
        module.apply(now,0,policy.limits.ladder,false,false,0,0,false);
        pps55Limit=0;output=requested=-1;state="输入电压回落";
        return true;
    }

    // false allows the *whole* basic algorithm to run. True includes standby and protected holds.
    boolean tick(long now,int type,double input,double soc,double raw,int cells,int cell,int batt,int skin,
                 int thermalTarget,int userMax,ChargingCompatibility profile,boolean screenOn,boolean voocKeep)throws IOException{
        if(module.owned()&&module.type!=type)return idle("正在切换充电协议");
        if(lastType!=type){device=null;lastType=type;warmBlocked=0;}
        if(connection.completed(soc))return idle(completionState());
        if(connection.locked)return idle("保护交回 · 厂商控流");
        String issue=failures[type];
        boolean protectedHold=connection.cold||connection.hot||connection.drops>=3;
        if(issue==null||protectedHold){
            if(device==null||!owned()&&now-checkedAt>=30000)device=inspect(now,profile,"",true);
            if(issue==null)issue=device.issue(type);
        }
        if(issue.isEmpty()&&ChargingCurrentControl.shouldPause(Math.max(batt,skin),thermalTarget))return pauseForHeat();
        if(issue.isEmpty()||protectedHold){
            String hold=connection.hold(now,batt,soc,device.overHigh);
            if(!hold.isEmpty())return idle(hold+" · 厂商控流");
        }
        if(warmBlocked>0&&batt>=warmBlocked-10)return idle("厂商温区限制");
        warmBlocked=0;
        if(policy==null&&connection.watchingSpike(now))return idle("等待母线电压恢复");
        if(!issue.isEmpty()){
            // Basic control cannot carry a voltage trip's reduced target or current cap.
            if(protectedFallback(type))return idle("保护交回 · 厂商控流");
            state=protocol(type)+" · 基础（"+issue+"）";return false;
        }
        if(!Double.isFinite(input)||!Double.isFinite(raw)||!identity.equals(appIdentity()))
            return idle("进阶 · 等待有效采样");
        if(raw<0){
            if(waitStartup(now,type,input,true,cell,Math.max(batt,skin),thermalTarget))return true;
            return idle("进阶 · 等待有效采样");
        }
        Limits pending=policy==null?device.limits(type,reduction,connection.backoff()):policy.limits;
        boolean first=firstFrame.opportunity(now,type,input,cell,pending.warn,batt,device.warm[type]);
        if(!high(type,input)&&!first)return idle("等待快充升压");
        if(!AccelerationVotes.thermalPauseAvailable()||!OplusVotes.readSwitch(OplusVotes.CHARGING_ENABLE)||
            Boolean.TRUE.equals(OplusVotes.modeEnabled(OplusVotes.Node.PLC))||
            Boolean.TRUE.equals(OplusVotes.modeEnabled(OplusVotes.Node.WIRED_CHARGE_SUSPEND))||
            !AccelerationVotes.protocolAllowsCharging(ChargingThermal.protocol(type)))return idle("厂商保护生效");
        OplusVotes.Node node=ChargingThermal.protocol(type);
        String votes=OplusVotes.read(node.directory.resolve("status"));
        AccelerationVotes.CurrentVotes live=AccelerationVotes.parseCurrentVotes(votes);
        boolean empty=live.effective==-22&&"none".equals(live.effectiveVoter);
        if(live.forced&&!current.owns(node,live.effective)||live.effective<=0&&!(empty&&type==AP)||live.effective>ChargingCompatibility.MAX_DRIVER_CURRENT){
            boolean held=idle("进阶 · 等待有效协议投票");
            if(live.effective==0&&live.effectiveVoter.endsWith("_VOTER"))
                events.exit(now,"厂商限流保护 · "+live.effectiveVoter);
            return held;
        }
        boolean request55=type==PPS&&ppsOption==PpsOption.UNLOCK_5A&&device.pps55Target>0;
        boolean unlock6=unlock6(type,device);
        int cap=device.requestCap(type,votes,userMax,unlock6);
        int safe=AdvancedChargeDevice.safety(votes,cap,voteSource,unlock6);
        if(safe<=0)return blockedByVote(now);
        int bus=(int)busCurrent(raw,cells,true);
        try{
            if(!module.owned()){
                current.release();
                if(OplusVotes.readForceValue(node)>=0)return idle("手动电流覆盖生效");
                power.invalidate();
                if(!first&&power.read(now,type,input,bus,false,votes,false)!=AdvancedPower.State.READY)
                    return idle("等待快充功率同步");
                module.begin(type,device.image);
                state=protocol(type)+" · 正在复核";return true;
            }
            if(module.loading()){
                if(!module.register(now,request55))return true;
            }else module.refresh(now);
        }catch(IOException failure){
            if(type==AP&&failure.getMessage()!=null&&failure.getMessage().contains("保护锁止")){
                connection.locked=true;return idle("AP 保护锁止");
            }
            String message=failure.getMessage()==null?"模块复核失败":failure.getMessage();
            if(message.contains("ABI")||message.contains("归属不符")||message.contains("模块已过期")||message.contains("模块加载失败"))
                Arrays.fill(failures,message);
            return fail(type,message);
        }
        if(grade(type,device.phy,module.mask)==BASIC)return fail(type,"缺 "+missing(type,module.mask));
        AdvancedPower.State reading=first?AdvancedPower.State.READY:
            power.read(now,type,input,bus,policy!=null&&policy.applied>0,votes,
                request55&&module.ppsVerified(device.pps55Target));
        if(reading==AdvancedPower.State.RELEASE)return idle("快充功率异常 · 厂商控流");
        if(reading==AdvancedPower.State.WAIT){
            current.release();
            module.apply(now,0,pending.ladder,false,false,0,0,false);
            output=requested=-1;pps55Limit=0;state="等待快充功率同步";
            return true;
        }
        boolean holdingPower=reading==AdvancedPower.State.HOLD;
        int ppsTarget=0;
        pps55Limit=0;
        if(request55&&!module.ppsUnavailable()){
            int liveMax=AdvancedPps55.ratedVote(votes,"PPS_CURR");
            int adapter=power.ppsLimit();
            int allowed=min(min(userMax,node.automaticMaximum()),adapter);
            if(liveMax!=0&&liveMax!=AdvancedPps55.STOCK)allowed=min(allowed,min(liveMax,AdvancedPps55.STOCK));
            pps55Limit=AdvancedChargeDevice.safety(votes,allowed,voteSource);
            if(pps55Limit>AdvancedPps55.STOCK)ppsTarget=device.pps55Target;
            // The first command only arms OCP. A subsequent verified sample permits a higher vote.
            cap=AdvancedPps55.ceiling(allowed,module.ppsVerified(ppsTarget));
            safe=min(pps55Limit,cap);
            if(safe<=0)return blockedByVote(now);
        }
        if(first){
            // Only an already identified AP handshake. No forced restart, direct current or Full.
            int hot=Math.max(batt,skin);
            int init=(module.mask&EXTRA)!=0&&module.apSeen==0&&module.initSent==0&&module.cpLimit==0&&
                hot<thermalTarget-5?connection.apInitCap(safe,hot,thermalTarget):0;
            module.apply(now,0,pending.ladder,false,false,0,init,false);
            state="AP SVOOC · 等待升压";
            return true;
        }
        if(policy==null){
            policy=new AdvancedChargePolicy(type,pending,connection,baseline());
            policy.observeBus(now,input,cell,raw,cells);
        }
        boolean warm=(module.mask&WARM)!=0;
        if(batt>=device.warm[type]&&(!warm||!module.warmActive)){
            warmBlocked=device.warm[type];return idle("厂商温区限制");
        }
        if(module.cpLimit>0){
            if(module.cpLimit<300){connection.locked=true;return idle("副电荷泵保护");}
            if(module.cpLimit<safe)voteSource[0]="副电荷泵";
            safe=min(safe,module.cpLimit);
        }
        if(policy.applied>0&&bus>policy.applied+700){
            if(mismatch<0)mismatch=now;
            if(now-mismatch>=5000){connection.locked=true;return idle("降流无响应 · 厂商控流");}
        }else mismatch=-1;
        int ma=policy.step(now,cell,soc,raw,cells,batt,skin,thermalTarget,userMax,cap,safe,module.tfg(),screenOn);
        if(holdingPower)ma=min(ma,policy.applied);
        if(connection.paused){
            Limits recovery=device.limits(type,reduction,0);
            connection.pauseWarn=recovery.warn;connection.pauseStop=recovery.stop;
            try{rememberVoltage();}
            finally{
                try{idle("电压保护暂停");}
                finally{AccelerationVotes.setThermalPause(true);}
            }
            return true;
        }
        if(connection.done)return idle(completionState());
        if(ma<=0){connection.locked=true;return idle("采样停滞".equals(policy.source)?"采样停滞 · 厂商控流":"低电流交回");}
        if(AccelerationVotes.hasUsbCoolDownVote()||!AccelerationVotes.protocolAllowsCharging(node))
            return idle("厂商保护生效");
        int dispatched=type==AP?module.apFeedback(now,policy.applied):ma;
        int recoveryCeiling=policy.recoveryCeiling(cap,safe);
        // During ramp-up a low requested level is normal. A lower driver level is an independent cap.
        if(type==AP&&dispatched>0&&dispatched<policy.applied)recoveryCeiling=min(recoveryCeiling,dispatched);
        boolean recovered=handshake.recovered();
        // This sample reflects the previous successful write, before this tick's next step.
        if(!handshake.responsive(now,bus,recoveryCeiling,policy.applied,policy.rail.holdRaise(),
                policy.slowRamp,policy.feedback.changed)){
            connection.locked=true;return idle("重新协商无响应 · 厂商控流");
        }
        if(!recovered&&handshake.recovered())events.recovered(now,type,handshake.sustainedPeak(),bus);
        lease.renew();
        boolean pdo=type==UFCS&&(module.mask&EXTRA)!=0;
        boolean tr=!holdingPower&&type!=PPS&&(!connection.retried||pdo||type==AP)&&connection.resets<8&&!policy.cv&&
            cell<=policy.limits.target-25&&soc<80&&batt<device.overHigh-20&&safe==cap&&module.cpLimit==0&&
            Math.max(batt,skin)<thermalTarget-5&&!policy.tfg.watching&&
            (type!=AP||(module.warmActive||batt<430)&&dispatched>0&&dispatched==policy.applied)&&
            ma>=policy.applied&&module.confirmed&&policy.allowsTimerReset(now);
        if(!holdingPower&&type==UFCS&&!pdo&&connection.retried&&handshake.stage==AdvancedHandshake.Stage.NORMAL&&
            policy.applied>0&&bus>=2000&&policy.applied-bus>=1000&&safe==cap&&!policy.cv){
            if(repeatedStall<0)repeatedStall=now;
            if(now-repeatedStall>=15000){connection.locked=true;return idle("UFCS 再次无响应 · 厂商控流");}
        }else repeatedStall=-1;
        if(handshake.due(now,type,cap,dispatched,bus,input,tr,policy.feedback.changed)){
            power.invalidate();
            current.release();
            module.apply(now,0,policy.limits.ladder,false,false,0,0,false);
            if(type==AP)handshake.beginApExit(voocKeep);
            module.startPulse();
            events.reset(now,type,bus,handshake.sustainedPeak(),handshake.periodic(now));
            connection.resets++;
            if(type==UFCS&&!pdo)connection.retried=true;
            requested=output=-1;state=protocol(type)+" · 重新协商";return true;
        }
        int mode=policy.limits.ladderMode(type,batt);
        if(type==AP){
            if(current.owned()||OplusVotes.readForceValue(node)>=0)return idle("VOOC 电流覆盖冲突");
        }else current.apply(node,ma,live.forced&&ma==live.effective);
        module.apply(now,mode,policy.limits.ladder,warm,pdo,type==AP?ma:0,ppsTarget,true);
        boolean reduced=policy.thermalReduction(ma);
        boolean limited=safe<cap&&ma==quantize(type,safe)&&
            (policy.request>safe||policy.applied>safe||events.limiting(voteSource[0],safe));
        boolean tfg=policy.tfg.watching&&policy.tfg.limit<policy.request&&ma==quantize(type,policy.tfg.limit);
        policy.applied(ma,SystemClock.elapsedRealtime());
        events.applied(now,type,true,ma,reduced,policy.cv,cell,batt,skin,
            limited?voteSource[0]:tfg?"TFG":"",limited?safe:tfg?policy.tfg.limit:0);
        output=ma;requested=policy.request;
        state=protocol(type)+" · "+(module.confirmed?gradeName(type)+" · "+policy.source:"等待驱动命中");
        return true;
    }
}
