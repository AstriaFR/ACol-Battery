package cn.astriafr.acobattery.daemon;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class OplusVotes {
    private static final Path DEVICE_TREE=Paths.get("/proc/device-tree/soc");
    private static final String WIRED_DT="oplus,wired";
    private static final String VOOC_DT="oplus,vooc";
    private static final String PPS_DT="oplus,pps_charge";
    private static final String UFCS_DT="oplus,ufcs_charge";
    private static final String[] WIRED_COOL_DOWN_TYPES={"normal","pdqc","vooc"};
    private static final int WIRED_COOL_DOWN_TABLE_LIMIT=31;
    private static final int DISCHARGE_VOLTAGE_MIN_MV=2400,DISCHARGE_VOLTAGE_MAX_MV=3500;
    private static final int FLOAT_VOLTAGE_MAX_MV=4550;
    private static final int FLOAT_MAX_MIN_MV=4450,FLOAT_MAX_MAX_MV=4560;
    private static final Range FLOAT_VOLTAGE_RANGE=new Range(4200,FLOAT_VOLTAGE_MAX_MV);
    private static final Range FLOAT_MAX_RANGE=new Range(FLOAT_MAX_MIN_MV,FLOAT_MAX_MAX_MV);
    private static final Path DEC_CV=Paths.get("/proc/charger/dec_cv_cc");
    private static final Path DEC_DELTA=Paths.get("/sys/class/oplus_chg/common/dec_delta");
    static final Path CHARGING_ENABLE=Paths.get("/sys/class/oplus_chg/battery/mmi_charging_enable");
    static final Path BCC_CURRENT=Paths.get(BatteryService.BAT,"bcc_current");
    private static final Path PLC_CONTROL=Paths.get("/sys/class/oplus_chg/common/plc");
    static final Pattern EFFECTIVE=Pattern.compile("^\\w+: effective=(\\S+) .* v=(-?\\d{1,10})[ \\t]*$",Pattern.MULTILINE);
    // Match both driver formats in place. Consumers compare match offsets with the original text.
    static final Pattern CURRENT_CLIENT=Pattern.compile("^\\w+: ([^:\\r\\n]+):[ \\t]*en=([01]),?[ \\t]+v=(-?\\d{1,9})[ \\t]*$",Pattern.MULTILINE);
    private static final Pattern FV_DEC_VALUE=Pattern.compile("\\bfv_dec=(\\d{1,5})(?:,|$)");
    private static final Pattern DEC_DELTA_VALUE=Pattern.compile("^delta=(-?\\d{1,5})$");
    private static final Pattern PLC_STATUS=Pattern.compile("^status=([0-6])$");
    private static final int PLC_UNSUPPORTED=0,PLC_NOT_ALLOWED=1,PLC_ENABLED=3,PLC_WAIT=4,PLC_UNKNOWN=6;
    enum Node {
        WIRED_FCC(6000), WIRED_ICL(3000), PPS_CURR(7000), UFCS_CURR(15000), VOOC_CURR(15000),
        GAUGE_UPDATE(20000), GAUGE_TERM_VOLTAGE(DISCHARGE_VOLTAGE_MAX_MV), GAUGE_SHUTDOWN_VOLTAGE(DISCHARGE_VOLTAGE_MAX_MV),
        FV_MAX(FLOAT_MAX_MAX_MV), FV_MIN(FLOAT_VOLTAGE_MAX_MV), FV_DEC, DEC_DELTA(100), COOL_DOWN(30),
        CHG_DISABLE, WIRED_CHARGE_SUSPEND, PLC, UFCS_DISABLE(1), TARGET_TERM_VOLTAGE, TARGET_SHUTDOWN_VOLTAGE,
        WLS_NOR_ICL(4000), WLS_NOR_FCC(8000), WLS_FCC(10000);

        final Path directory=Paths.get("/proc/oplus-votable",name());
        final int maximum;
        Node(){this(0);}
        Node(int maximum){this.maximum=maximum;}
        boolean editable(){return maximum>0;}
        // Manual parameter ceiling is independent of the automatic protocol ceiling.
        int automaticMaximum(){return this==UFCS_CURR||this==VOOC_CURR?12000:maximum;}
        boolean wirelessCurrent(){return this==WLS_NOR_ICL||this==WLS_NOR_FCC||this==WLS_FCC;}
        boolean floatingVoltage(){return this==FV_MAX||this==FV_MIN;}
        boolean dischargeVoltage(){return this==GAUGE_TERM_VOLTAGE||this==GAUGE_SHUTDOWN_VOLTAGE;}
        boolean chargingMode(){return this==CHG_DISABLE||this==WIRED_CHARGE_SUSPEND||this==PLC;}
    }

    private static final Node[] CHARGING_MODES={Node.CHG_DISABLE,Node.WIRED_CHARGE_SUSPEND,Node.PLC};
    private static final ExecutorService snapshotWorker=Executors.newSingleThreadExecutor(task->{
        Thread thread=new Thread(task,"aco-parameter-read");
        thread.setDaemon(true);
        return thread;
    });
    interface PauseOverride {
        Boolean manualPause();
        void remember(boolean paused)throws IOException;
    }
    static PauseOverride pauseOverride;

    private OplusVotes(){}

    static Node editable(String name){
        for(Node node:Node.values())if(node.editable()&&node.name().equals(name))return node;
        throw new IllegalArgumentException("投票节点无效。");
    }

    static synchronized JSONObject snapshot()throws JSONException {
        Node[] nodes=Node.values();
        JSONObject[] readings=new JSONObject[nodes.length];
        int split=Node.FV_MIN.ordinal();
        // The helper reads ordinary vote nodes while the caller reads the rest.
        // Keep the class lock until both finish so internal writes stay serialized.
        CompletableFuture<Void> ordinary=CompletableFuture.runAsync(()->{
            try{readSnapshotRows(nodes,readings,0,split);}
            catch(JSONException error){throw new CompletionException(error);}
        },snapshotWorker);
        try{readSnapshotRows(nodes,readings,split,nodes.length);}
        finally{
            try{ordinary.join();}
            catch(CompletionException failure){
                if(failure.getCause() instanceof JSONException)throw (JSONException)failure.getCause();
                throw failure;
            }
        }
        JSONObject result=new JSONObject();
        for(int i=0;i<nodes.length;i++)if(readings[i]!=null)result.put(nodes[i].name(),readings[i]);
        currentBlocks(result,Node.WIRED_ICL.directory.getParent());
        return result;
    }

    // These flags describe the individual charging paths. Keep the raw mA for control and editing.
    static void currentBlocks(JSONObject nodes,Path root)throws JSONException {
        blockedBy(nodes,Node.WIRED_ICL,root,"WIRED_CHARGE_SUSPEND");
        blockedBy(nodes,Node.WIRED_FCC,root,"WIRED_CHARGING_DISABLE");
        for(Node node:new Node[]{Node.PPS_CURR,Node.UFCS_CURR,Node.VOOC_CURR}){
            for(String suffix:new String[]{"_DISABLE","_NOT_ALLOW"})
                blockedBy(nodes,node,root,ChargingCompatibility.protocolVote(node,suffix).getFileName().toString());
        }
    }

    private static void blockedBy(JSONObject nodes,Node current,Path root,String gate)throws JSONException {
        JSONObject item=nodes.optJSONObject(current.name());
        if(item==null||item.optBoolean("missing"))return;
        JSONObject state;
        if(gate.equals(Node.UFCS_DISABLE.name()))state=nodes.optJSONObject(gate);
        else{
            Path file=root.resolve(gate).resolve("status");
            try{
                if(Files.notExists(file))return;
                state=new JSONObject();
                describeVote(file,state);
            }catch(IOException|SecurityException unavailable){return;}
        }
        if(state==null||state.optLong("effective",0)<=0)return;
        String reason=state.optString("source","");
        // PPS/UFCS reset full-charge votes on the next negotiation. They can outlive unplug.
        if((current==Node.PPS_CURR||current==Node.UFCS_CURR)&&fullVote(reason)){
            item.put("fullVote",reason);
            reason=state.optString("otherBlock","");
            if(reason.isEmpty())return;
        }
        String prior=item.optString("disabledBy","");
        item.put("disabledBy",(prior.isEmpty()?"":prior+"\n")+gate+(reason.isEmpty()?"":" · "+reason));
    }

    private static void readSnapshotRows(Node[] nodes,JSONObject[] readings,int from,int to)throws JSONException {
        for(int i=from;i<to;i++){
            Node node=nodes[i];
            // WirelessCharging.settings reads these with the receiver and path state.
            if(node.wirelessCurrent())continue;
            try{
                JSONObject item;
                synchronized(node){item=read(node);}
                Range range=node.dischargeVoltage()?new Range(DISCHARGE_VOLTAGE_MIN_MV,node.maximum)
                    :node==Node.FV_MAX?FLOAT_MAX_RANGE:node.floatingVoltage()?FLOAT_VOLTAGE_RANGE:node==Node.COOL_DOWN?new Range(0,node.maximum):null;
                if(range!=null)item.put("min",range.min).put("max",range.max);
                readings[i]=item;
            }
            catch(NoSuchFileException missing){readings[i]=new JSONObject().put("missing",true);}
            catch(IOException unreadable){readings[i]=new JSONObject();}
        }
    }

    private static JSONObject read(Node node)throws IOException,JSONException {
        JSONObject result=new JSONObject();
        if(node.chargingMode()){
            Boolean enabled=modeEnabled(node);
            if(enabled==null)return result.put("missing",true);
            return result.put("forced",enabled);
        }
        if(node==Node.FV_DEC){
            if(Files.notExists(DEC_CV))return result.put("missing",true);
            return result.put("effective",floatDecrement());
        }
        if(node==Node.DEC_DELTA){
            if(Files.notExists(DEC_DELTA))return result.put("missing",true);
            int value=readNumber(DEC_DELTA,DEC_DELTA_VALUE);
            return result.put("effective",value).put("forced",value!=0).put("forceValue",value)
                .put("min",-node.maximum).put("max",node.maximum);
        }
        Path status=node.directory.resolve("status");
        if(Files.notExists(status))return result.put("missing",true);
        describeVote(status,result);
        describeForce(node,node.directory,result);
        return result;
    }

    static void describeForce(Node node,Path directory,JSONObject result)throws JSONException {
        Path activePath=directory.resolve("force_active"),valuePath=directory.resolve("force_val");
        if(node.maximum>0&&(Files.notExists(activePath)||Files.notExists(valuePath)))result.put("controlMissing",true);
        try{
            String active=read(activePath);
            if(active.equals("0")||active.equals("1")){
                long value=Long.parseLong(read(valuePath));
                if(value==-22&&node==Node.VOOC_CURR&&active.equals("0"))result.put("forced",false);
                else if(value==-22)result.put("controlMissing",true);
                else if(value>=0)result.put("forced",active.equals("1")).put("forceValue",value);
            }
        }catch(IOException|NumberFormatException ignored){}
    }

    static Long readEffectiveValue(Node node){
        try{
            Matcher vote=effectiveVote(read(node.directory.resolve("status")));
            return vote==null?null:Long.valueOf(vote.group(2));
        }
        catch(IOException unreadable){return null;}
    }

    static int readForceValue(Node node)throws IOException {
        Path directory=node.directory;
        String active=read(directory.resolve("force_active"));
        if("0".equals(active))return -1;
        Integer level=BatteryService.integer(read(directory.resolve("force_val")));
        if(!"1".equals(active)||level==null||level<0)throw new IOException("无法读取 "+node.name()+" 覆盖状态。");
        return level;
    }

    static final class ForceState {
        final boolean active;
        final int value;

        ForceState(boolean active,int value){this.active=active;this.value=value;}
        boolean matches(ForceState other){return active==other.active&&value==other.value;}
    }

    static ForceState forceState(Node node,boolean preflight)throws IOException {
        Path active=node.directory.resolve("force_active"),value=node.directory.resolve("force_val");
        if(preflight&&(!Files.isWritable(active)||!Files.isWritable(value)))
            throw new IOException(node.name()+" 写入接口不可用。");
        boolean forced=readSwitch(active);
        Integer setting=BatteryService.integer(read(value));
        if(setting==null||setting<0)throw new IOException(node.name()+" 强制值不可读。");
        if(preflight)verifyForce(node,forced,setting.toString());
        return new ForceState(forced,setting);
    }

    static void writeForceState(Node node,ForceState target)throws IOException {
        writeForceState(node,target,null);
    }

    static void writeForceState(Node node,ForceState target,ForceState expected)throws IOException {
        Path active=node.directory.resolve("force_active"),value=node.directory.resolve("force_val");
        ForceState before=forceState(node,false);
        if(expected!=null&&!before.matches(expected))throw new IOException(node.name()+" 强制状态已变化。");
        if(before.active&&!target.active)writeForce(node,active,"0");
        if(before.value!=target.value)writeForce(node,value,Integer.toString(target.value));
        if(expected!=null&&target.active&&before.value!=target.value&&
            !forceState(node,false).matches(new ForceState(before.active,target.value)))
            throw new IOException(node.name()+" 强制状态已变化。");
        if(target.active||!before.active&&!target.matches(before))writeForce(node,active,target.active?"1":"0");
        if(!target.matches(forceState(node,false)))throw new IOException(node.name()+" 写入读回不一致。");
        verifyForce(node,target.active,Integer.toString(target.value));
    }

    static void writePhysicalPause(boolean pause)throws IOException {
        write(CHARGING_ENABLE,pause?"0":"1");
        if(readSwitch(CHARGING_ENABLE)==pause)throw new IOException("充电暂停状态读回不一致。");
    }

    private static boolean fullVote(String voter){
        return "CHG_FULL_VOTER".equals(voter)||"CHG_FULL_COOL_VOTER".equals(voter);
    }

    static void describeVote(Path status,JSONObject row)throws IOException,JSONException {
        String text=read(status);
        Matcher vote=effectiveVote(text);
        if(vote==null)return;
        row.put("effective",Long.parseLong(vote.group(2)));
        if(!"none".equals(vote.group(1)))row.put("source",vote.group(1));
        // A Set_any winner may hide an independent user or protection vote.
        if(fullVote(vote.group(1))){
            Matcher client=CURRENT_CLIENT.matcher(text);
            while(client.find()){
                if("1".equals(client.group(2))&&Integer.parseInt(client.group(3))>0&&!fullVote(client.group(1))){
                    row.put("otherBlock",client.group(1));
                    break;
                }
            }
        }
    }

    private static Matcher effectiveVote(String text){
        Matcher vote=EFFECTIVE.matcher(text);
        return vote.find()&&!vote.group(2).startsWith("-")?vote:null;
    }

    static synchronized void apply(Node node,Integer value,GaugeUpdate gaugeUpdate)throws IOException {
        if(value!=null){
            Range range=node.dischargeVoltage()?new Range(DISCHARGE_VOLTAGE_MIN_MV,node.maximum):
                node==Node.FV_MAX?FLOAT_MAX_RANGE:node.floatingVoltage()?FLOAT_VOLTAGE_RANGE:new Range(node==Node.DEC_DELTA?-node.maximum:0,node.maximum);
            if(value<range.min||value>range.max||node==Node.GAUGE_UPDATE&&(value<500||value%100!=0))
                throw new IOException("设置值超出范围。");
        }
        if(node==Node.DEC_DELTA){
            int target=value==null?0:value;
            write(DEC_DELTA,Integer.toString(target));
            if(readNumber(DEC_DELTA,DEC_DELTA_VALUE)!=target)throw new IOException("浮充降压修正读回不一致。");
            return;
        }
        if(node==Node.GAUGE_UPDATE){gaugeUpdate.applyManually(value,()->applyForce(node,value));return;}
        synchronized(node){applyForce(node,value);}
    }

    static synchronized void restoreIfChanged(Node node,int value,GaugeUpdate gaugeUpdate)throws IOException {
        synchronized(node){
            if(node==Node.DEC_DELTA){
                if(readNumber(DEC_DELTA,DEC_DELTA_VALUE)!=value)apply(node,value,gaugeUpdate);
                return;
            }
            String target=Integer.toString(value);
            if(read(node.directory.resolve("force_active")).equals("1")&&
                read(node.directory.resolve("force_val")).equals(target)){
                try{
                    verifyForce(node,true,target);
                    return;
                }catch(IOException changed){/* Reapply when the effective vote differs. */}
            }
            apply(node,value,gaugeUpdate);
        }
    }

    static synchronized void restoreIfUnforced(Node node,int value,GaugeUpdate gaugeUpdate)throws IOException {
        synchronized(node){
            if(node==Node.DEC_DELTA){
                if(readNumber(DEC_DELTA,DEC_DELTA_VALUE)==0)apply(node,value,gaugeUpdate);
                return;
            }
            String target=Integer.toString(value);
            if(read(node.directory.resolve("force_active")).equals("1")){
                if(!read(node.directory.resolve("force_val")).equals(target))return;
                try{
                    verifyForce(node,true,target);
                    return;
                }catch(IOException changed){/* Reapply when the effective vote differs. */}
            }
            apply(node,value,gaugeUpdate);
        }
    }

    interface Writer {void write(Path path,String value)throws IOException;}

    private static void applyForce(Node node,Integer value)throws IOException {
        if(node.dischargeVoltage()){
            applyDischargeVoltage(node,value);
            return;
        }
        boolean enable=value!=null&&(value>0||node==Node.COOL_DOWN);
        Writer writer=(path,text)->writeForce(node,path,text);
        if(node.wirelessCurrent()){
            ChargingHandshake.SYSTEM.wls.applyCurrent(node,enable?value:null,writer);
            return;
        }
        applyOverride(node.directory,enable?value:null,writer);
    }

    static void applyOverride(Path directory,Integer value,Writer writer)throws IOException {
        boolean enable=value!=null;
        Path active=directory.resolve("force_active"), setting=directory.resolve("force_val");
        String before=read(active), previous=read(setting);
        if(!before.equals("0")&&!before.equals("1"))throw new IOException("无法识别强制覆盖状态。");
        String target=enable?value.toString():previous;
        try{
            if(enable){
                if(!previous.equals(target))writer.write(setting,target);
                writer.write(active,"1");
            }else if(before.equals("1"))writer.write(active,"0");
            if(!read(active).equals(enable?"1":"0")||enable&&!read(setting).equals(target))
                throw new IOException("写入读回不一致。");
            verifyForce(directory,enable,target);
        }catch(IOException e){
            try{
                writer.write(active,"0");
                if(!read(active).equals("0"))throw new IOException();
            }catch(IOException reset){throw new IOException("修改失败，无法确认是否已解除覆盖。",reset);}
            throw new IOException("驱动未能应用该设置，已关闭强制覆盖。",e);
        }
    }

    private static void applyDischargeVoltage(Node node,Integer value)throws IOException{
        Path active=node.directory.resolve("force_active"),setting=node.directory.resolve("force_val");
        String target;
        if(value==null){
            Node targetNode=node==Node.GAUGE_TERM_VOLTAGE?Node.TARGET_TERM_VOLTAGE:Node.TARGET_SHUTDOWN_VOLTAGE;
            Long stock=readEffectiveValue(targetNode);
            if(stock==null||stock<DISCHARGE_VOLTAGE_MIN_MV||stock>node.maximum){
                releaseDischargeVoltage(node.directory);
                return;
            }
            target=stock.toString();
        }else target=value.toString();
        String before=read(active),previous=read(setting);
        if(!before.equals("0")&&!before.equals("1"))throw new IOException("无法识别强制覆盖状态。");
        try{
            if(!previous.equals(target))writeForce(node,setting,target);
            writeForce(node,active,"1");
            if(!read(active).equals("1")||!read(setting).equals(target))throw new IOException("电压写入读回不一致。");
            verifyDischargeVoltage(node,true,target);
            if(value==null){
                writeForce(node,active,"0");
                if(!read(active).equals("0"))throw new IOException("电压覆盖未解除。");
                verifyDischargeVoltage(node,false,target);
            }
        }catch(IOException failure){
            try{
                if(before.equals("0")&&!read(active).equals("0"))write(active,"0");
                if(!read(setting).equals(previous))write(setting,previous);
                if(before.equals("1"))write(active,"1");
                if(!read(active).equals(before)||!read(setting).equals(previous))throw new IOException();
                verifyDischargeVoltage(node,before.equals("1"),previous);
            }catch(IOException rollback){
                failure.addSuppressed(rollback);
                throw new IOException("修改失败，无法确认原值已恢复。",failure);
            }
            throw failure;
        }
    }

    // Without a trustworthy vendor target, release the override without writing a voltage.
    static void releaseDischargeVoltage(Path directory)throws IOException{
        Path active=directory.resolve("force_active");
        String before=read(active);
        if(!before.equals("0")&&!before.equals("1"))throw new IOException("无法识别强制覆盖状态。");
        if(before.equals("1"))write(active,"0");
        if(!read(active).equals("0"))throw new IOException("电压覆盖未解除。");
        verifyDischargeVoltage(directory,false,null);
    }

    private static void verifyForce(Node node,boolean enabled,String target)throws IOException{
        verifyForce(node.directory,enabled,target);
    }

    private static void verifyForce(Path directory,boolean enabled,String target)throws IOException{
        Matcher effective=EFFECTIVE.matcher(read(directory.resolve("status")));
        if(!effective.find()||enabled!=effective.group(1).equals("DEBUG_FORCE_CLIENT")||
            enabled&&!effective.group(2).equals(target))throw new IOException("投票生效值校验失败。");
    }

    private static void verifyDischargeVoltage(Node node,boolean enabled,String target)throws IOException{
        verifyDischargeVoltage(node.directory,enabled,target);
    }

    private static void verifyDischargeVoltage(Path directory,boolean enabled,String target)throws IOException{
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
        while(true){
            try{
                verifyForce(directory,enabled,target);
                return;
            }catch(IOException pending){
                if(System.nanoTime()-deadline>=0)throw pending;
            }
            try{Thread.sleep(50);}catch(InterruptedException error){Thread.currentThread().interrupt();throw new IOException("电压读回中断。",error);}
        }
    }

    static synchronized String restoreAll(GaugeUpdate gaugeUpdate){
        return restoreAll(gaugeUpdate,EnumSet.noneOf(Node.class));
    }

    static synchronized String restoreAll(GaugeUpdate gaugeUpdate,Set<Node> skipped){
        StringBuilder failed=new StringBuilder();
        for(Node node:Node.values()){
            if(node.maximum==0&&!node.chargingMode()||skipped.contains(node))continue;
            try{restoreIfAdjusted(node,gaugeUpdate);}
            catch(IOException e){
                if(failed.length()>0)failed.append("、");
                failed.append(node.name());
            }
        }
        return failed.toString();
    }

    static synchronized void restoreIfAdjusted(Node node,GaugeUpdate gaugeUpdate)throws IOException{
        synchronized(node){
            if(!isAdjusted(node))return;
            if(node.chargingMode())writeChargingMode(node,false);
            else apply(node,null,gaugeUpdate);
        }
    }

    private static boolean isAdjusted(Node node)throws IOException {
        if(node==Node.DEC_DELTA)return !Files.notExists(DEC_DELTA)&&readNumber(DEC_DELTA,DEC_DELTA_VALUE)!=0;
        if(node.chargingMode())return Boolean.TRUE.equals(modeEnabled(node));
        Path active=node.directory.resolve("force_active");
        return !Files.notExists(active)&&!read(active).equals("0");
    }

    static Boolean modeEnabled(Node node)throws IOException {
        switch(node){
            case CHG_DISABLE:
                Boolean manual=pauseOverride==null?null:pauseOverride.manualPause();
                if(manual!=null)return manual;
                return Files.notExists(CHARGING_ENABLE)?null:!readSwitch(CHARGING_ENABLE);
            case WIRED_CHARGE_SUSPEND:
                Path active=node.directory.resolve("force_active"),value=node.directory.resolve("force_val");
                if(Files.notExists(active)||Files.notExists(value)||Files.notExists(node.directory.resolve("status")))return null;
                // The driver can suspend ordinary wired input during fast charging on its own.
                return readSwitch(active)&&readSwitch(value);
            case PLC:
                if(Files.notExists(PLC_CONTROL))return null;
                int status=plcStatus();
                return status==PLC_UNSUPPORTED?null:plcActive(status);
            default:throw new IllegalArgumentException();
        }
    }

    static synchronized void setChargingMode(int option)throws IOException {
        if(option<0||option>CHARGING_MODES.length)throw new IOException("充电模式无效。");
        Node target=option==0?null:CHARGING_MODES[option-1];
        EnumSet<Node> active=EnumSet.noneOf(Node.class);
        IOException unknown=null;
        for(Node node:CHARGING_MODES){
            Boolean enabled;
            try{enabled=modeEnabled(node);}
            catch(IOException error){
                if(target!=null)throw error;
                if(unknown==null)unknown=error;else unknown.addSuppressed(error);
                continue;
            }
            if(enabled==null&&node==target)throw new IOException("充电模式接口不存在。");
            if(Boolean.TRUE.equals(enabled))active.add(node);
        }
        EnumSet<Node> changed=EnumSet.noneOf(Node.class);
        boolean enabling=false;
        try{
            for(Node node:active){
                if(node==target)continue;
                changed.add(node);
                writeChargingMode(node,false);
            }
            if(target!=null&&!active.contains(target)){
                enabling=true;
                writeChargingMode(target,true);
            }
        }catch(IOException error){
            boolean restored=true;
            // Try releasing a partially applied target first. An unreadable target
            // must not stop us from restoring the original restrictions.
            if(enabling){
                try{
                    boolean disable;
                    try{disable=Boolean.TRUE.equals(modeEnabled(target));}catch(IOException ignored){disable=true;}
                    if(disable)writeChargingMode(target,false);
                }catch(IOException cleanup){error.addSuppressed(cleanup);restored=false;}
            }
            for(Node node:changed){
                try{
                    boolean restore;
                    try{restore=!Boolean.TRUE.equals(modeEnabled(node));}catch(IOException ignored){restore=true;}
                    if(restore)writeChargingMode(node,true);
                }catch(IOException cleanup){error.addSuppressed(cleanup);restored=false;}
            }
            if(!restored)throw new IOException("切换充电限制失败，无法确认已恢复原来的状态。",error);
            throw error;
        }
        if(unknown!=null)throw new IOException("已解除可确认的限制，部分充电模式状态无法读取。",unknown);
    }

    private static void writeChargingMode(Node node,boolean enable)throws IOException {
        switch(node){
            case CHG_DISABLE:
                if(pauseOverride!=null&&pauseOverride.manualPause()!=null)pauseOverride.remember(enable);
                else writePhysicalPause(enable);
                break;
            case WIRED_CHARGE_SUSPEND:applyForce(node,enable?1:null);break;
            case PLC:writePlc(enable);break;
            default:throw new IllegalArgumentException();
        }
        if(!Boolean.valueOf(enable).equals(modeEnabled(node)))throw new IOException("充电模式读回不一致。");
    }

    static boolean readSwitch(Path path)throws IOException {
        String value=read(path);
        if(value.equals("0"))return false;
        if(value.equals("1"))return true;
        throw new IOException("无法读取充电模式状态。");
    }

    private static int plcStatus()throws IOException {
        int status=readNumber(PLC_CONTROL,PLC_STATUS);
        if(status==PLC_UNKNOWN)throw new IOException("无法读取旁路充电状态。");
        return status;
    }

    private static boolean plcActive(int status){return status==PLC_ENABLED||status==PLC_WAIT;}

    private static void writePlc(boolean enable)throws IOException {
        String caller="|callname=cn.astriafr.acobattery";
        if(enable&&plcStatus()==PLC_NOT_ALLOWED)throw new IOException("当前不允许开启旁路充电。");
        try{
            write(PLC_CONTROL,(enable?"switch=1":"switch=0")+caller);
            // The PLC driver disables bypass on delayed work.
            long until=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(2500);
            do{
                int status=plcStatus();
                if(enable?status==PLC_ENABLED:!plcActive(status))return;
                if(enable&&(status==PLC_UNSUPPORTED||status==PLC_NOT_ALLOWED))break;
                Thread.sleep(50);
            }while(System.nanoTime()-until<0);
            throw new IOException("旁路充电未切换到目标状态。");
        }catch(IOException|InterruptedException e){
            if(enable){
                // Even a failed enable can leave the driver's user request set.
                try{write(PLC_CONTROL,"switch=0"+caller);}
                catch(IOException reset){e.addSuppressed(reset);}
            }
            if(e instanceof InterruptedException)Thread.currentThread().interrupt();
            throw new IOException(enable?"未能开启旁路充电。":"未能关闭旁路充电。",e);
        }
    }

    static int floatDecrement()throws IOException{return readNumber(DEC_CV,FV_DEC_VALUE);}

    private static int readNumber(Path path,Pattern pattern)throws IOException {
        Matcher match=pattern.matcher(read(path));
        if(!match.find())throw new IOException("无法读取参数："+path.getFileName());
        return Integer.parseInt(match.group(1));
    }

    private static final class Range {
        final int min,max;
        Range(int min,int max){this.min=min;this.max=max;}
    }

    static JSONObject coolDownDetails()throws JSONException {
        JSONObject result=new JSONObject();
        result.put("wireless",ChargingHandshake.SYSTEM.wls.cooling(BatteryService.readBatteryType()));
        if(!Files.isReadable(Node.COOL_DOWN.directory.resolve("status")))return result;
        Path wired=DEVICE_TREE.resolve(WIRED_DT);
        String type=BatteryService.readBatteryType();
        if(type.matches("[a-zA-Z0-9_-]+")&&Files.isDirectory(wired.resolve(type)))wired=wired.resolve(type);
        JSONObject tables=new JSONObject();
        for(String mode:WIRED_COOL_DOWN_TYPES){
            tables.put(mode,readCoolDownTable(wired.resolve("oplus_spec,cool_down_"+mode+"_curr_ma")));
        }
        tables.put("pdqcVoltage",readCoolDownTable(wired.resolve("oplus_spec,cool_down_pdqc_vol_mv")));
        result.put("wired",tables);
        if(hasChargeProtocol(VOOC_DT,Node.VOOC_CURR)){
            result.put("vooc",new JSONObject()
                .put("dataWidth",deviceTreeInt(VOOC_DT+"/oplus,vooc_data_width",7))
                .put("tableType",deviceTreeInt(VOOC_DT+"/oplus,vooc_curr_table_type",2))
                .put("max",deviceTreeInt(VOOC_DT+"/oplus,vooc_curr_max",0)));
        }
        if(hasChargeProtocol(PPS_DT,Node.PPS_CURR))result.put("pps",true);
        if(hasChargeProtocol(UFCS_DT,Node.UFCS_CURR)){
            result.put("ufcs",new JSONObject().put("tableType",deviceTreeInt(UFCS_DT+"/oplus,curr_table_type",0)));
        }
        return result;
    }

    private static boolean hasChargeProtocol(String path,Node node){
        return Files.isReadable(DEVICE_TREE.resolve(path+"/compatible"))&&Files.isReadable(node.directory.resolve("status"));
    }

    private static JSONArray readCoolDownTable(Path path){
        JSONArray values=new JSONArray();
        try{
            ByteBuffer table=ByteBuffer.wrap(Files.readAllBytes(path));
            while(table.remaining()>=Integer.BYTES&&values.length()<WIRED_COOL_DOWN_TABLE_LIMIT)values.put(table.getInt());
        }catch(IOException ignored){}
        return values;
    }

    private static int deviceTreeInt(String property,int fallback){
        try{
            byte[] value=Files.readAllBytes(DEVICE_TREE.resolve(property));
            return value.length==Integer.BYTES?ByteBuffer.wrap(value).getInt():fallback;
        }catch(IOException ignored){return fallback;}
    }

    static String read(Path path)throws IOException {
        return new String(Files.readAllBytes(path),StandardCharsets.US_ASCII).trim();
    }

    static void write(Path path,String value)throws IOException {
        Files.write(path,value.getBytes(StandardCharsets.US_ASCII),StandardOpenOption.WRITE);
    }

    private static void writeForce(Node node,Path path,String value)throws IOException {
        try{write(path,value);}
        catch(AccessDeniedException denied){
            if(node!=Node.UFCS_DISABLE&&!node.wirelessCurrent())throw denied;
            Set<PosixFilePermission> previous=Files.getPosixFilePermissions(path);
            Set<PosixFilePermission> writable=EnumSet.noneOf(PosixFilePermission.class);
            writable.addAll(previous);
            if(!writable.add(PosixFilePermission.OWNER_WRITE))throw denied;
            Files.setPosixFilePermissions(path,writable);
            IOException failure=null;
            try{write(path,value);}
            catch(IOException error){failure=error;throw error;}
            finally{
                try{Files.setPosixFilePermissions(path,previous);}
                catch(IOException cleanup){
                    if(failure==null)throw cleanup;
                    failure.addSuppressed(cleanup);
                }
            }
        }
    }
}
