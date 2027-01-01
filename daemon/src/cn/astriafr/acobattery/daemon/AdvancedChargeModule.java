package cn.astriafr.acobattery.daemon;

import android.os.SystemClock;
import java.io.*;
import java.nio.file.*;
import java.util.UUID;
import java.util.concurrent.*;
import static cn.astriafr.acobattery.daemon.AdvancedChargeDevice.*;
import static cn.astriafr.acobattery.daemon.AdvancedChargePolicy.*;

/** ABI 1. Loader jobs can only create a dormant module. The collector alone may register and arm. */
final class AdvancedChargeModule {
    static final String JOURNAL="charging-advanced.lease";
    private static final Path CONTROL=PARAM.resolve("control");
    private final ChargingForceLease lease;
    private final File journal;
    private String owner="";
    private long started,expires,controlAt;
    private FutureTask<Integer> load;
    private int phase,pulse;
    private AdvancedIsolation isolation;
    private boolean retiring;
    int type,mask;
    long apSeen,patched,blocked,ladderHits,initSent,pdoHits,pdoRecovered;
    int cpLimit,initOrig,apDispatched;
    private int apRequestAtDispatch,apLevelAtDispatch;
    boolean warmActive,confirmed;
    private boolean apWarmDisabled;
    private long[] ppsStatus;
    private boolean ppsFault;
    boolean ppsVerified(int target){
        return registered()&&type==PPS&&!ppsUnavailable()&&lastCommand!=null&&lastCommand[7]==target&&
            AdvancedPps55.verified(ppsStatus,target);
    }
    boolean ppsUnavailable(){
        return ppsFault||(mask&EXTRA)==0;
    }
    private long requestedAt=-1,lastEvidence=-1,previousDispatch=-1,previousAp=-1,previousSkipped;
    private int lastMode;
    private int[] lastCommand;
    private static native int loadImage(byte[] image,String owner);

    AdvancedChargeModule(ChargingForceLease lease,File data){
        this.lease=lease;journal=new File(data,JOURNAL);
        retiring=journal.exists();
    }
    boolean owned(){return retiring||!owner.isEmpty();}
    boolean stopping(){return retiring;}
    boolean loading(){return load!=null;}
    boolean registered(){return !retiring&&phase==1&&type!=0&&load==null;}
    // Only report commands that passed the kernel readback. Registration alone does not arm a hook.
    static int armedMask(int[] args){
        if(args==null)return 0;
        return (args[2]!=0||args[6]!=0?CURRENT:0)|(args[1]!=0?FULL:0)|
            (args[4]!=0?WARM:0)|(args[5]!=0||args[7]!=0?EXTRA:0);
    }
    int armedMask(){return registered()?armedMask(lastCommand)&mask:0;}
    int pulse(){return pulse&AdvancedIsolation.primary(type);}

    // req_lvl can lag the Java target. Only compare a dispatch with the command it followed.
    int apFeedback(long now,int previousRequest){
        return type==AP&&confirmed&&lastEvidence>=0&&now>=lastEvidence&&now-lastEvidence<=3000&&
            previousRequest>0&&apRequestAtDispatch==previousRequest&&apDispatched==apLevelAtDispatch?apDispatched:0;
    }
    void observeApDispatch(long now,int request){
        if(request>=300&&apDispatched>=300&&previousDispatch>=0&&patched>previousDispatch&&apSeen>previousAp){
            confirmed=true;lastEvidence=now;
            apRequestAtDispatch=request;apLevelAtDispatch=apDispatched;
        }
        previousDispatch=patched;previousAp=apSeen;
    }

    static long[] parse(String value,int count)throws IOException{return parse(value,count,count);}
    private static long[] parse(String value,int count,int legacy)throws IOException{
        String[] fields=value.trim().split("\\s+");
        if(fields.length!=count&&fields.length!=legacy)throw new IOException("进阶接口字段不完整");
        long[] result=new long[fields.length];
        try{for(int i=0;i<fields.length;i++)result[i]=Long.parseLong(fields[i]);}
        catch(NumberFormatException bad){throw new IOException("进阶接口格式错误",bad);}
        return result;
    }
    private long[] read(String name,int count)throws IOException{return parse(OplusVotes.read(PARAM.resolve(name)),count);}
    private void checkOwner()throws IOException{
        if(owner.isEmpty()||!owner.equals(OplusVotes.read(PARAM.resolve("owner"))))throw new IOException("模块归属不符");
    }
    private void requireLive()throws IOException{
        if(expires!=0&&SystemClock.elapsedRealtime()>=expires)throw new IOException("进阶监护超时");
    }
    private void renew(int state,int signal)throws IOException{
        renew(state,signal,SystemClock.elapsedRealtime());
    }
    private void renew(int state,int signal,long since)throws IOException{
        requireLive();
        expires=lease.advanced(journal,owner,state,signal,since);
        if(state==1)controlAt=since;
        phase=state;pulse=signal;
    }
    private void recordPulse(int signal)throws IOException{
        // Changing the recovery flags does not send a heartbeat to the KO.
        if(phase!=1||retiring)throw new IOException("进阶会话已失效");
        renew(1,signal,controlAt);
    }
    void begin(int protocol,byte[] image)throws IOException{
        if(owned()||journal.exists()||image==null)throw new IOException("进阶模块不可用");
        requireModules(false);
        String token=UUID.randomUUID().toString().replace("-","");
        owner=token;type=protocol;started=SystemClock.elapsedRealtime();
        renew(0,0);
        load=new FutureTask<>(()->loadImage(image,token));
        Thread worker=new Thread(load,"aco-charge-load");
        worker.setDaemon(true);worker.start();
    }
    boolean register(long now,boolean pps55)throws IOException{
        if(retiring||load==null)throw new IOException("复核已取消");
        if(now-started>=8000)throw new IOException("加载超时");
        if(!load.isDone())return false;
        int rc;
        try{rc=load.get();}catch(Exception failure){throw new IOException("模块加载异常",failure);}
        finally{load=null;}
        if(rc!=0)throw new IOException("模块加载失败 ("+rc+")");
        checkOwner();
        if(!clean(read("control",13),false))throw new IOException("模块 ABI 或初始状态异常");
        renew(1,0);
        OplusVotes.write(CONTROL,type==PPS&&pps55?"8 55":Integer.toString(type));
        refresh(now);
        return true;
    }

    static boolean clean(long[] v,boolean retired){
        return v.length==13&&v[0]==1&&v[1]==0&&v[2]==0&&v[3]==0&&v[4]==0&&v[6]==0&&v[7]==0&&
            v[8]==0&&v[9]==0&&v[11]==0&&v[12]==(retired?1:0);
    }

    static boolean matches(long[] state,int[] args){
        if(state.length!=13||args.length!=8||state[0]!=1||state[1]!=args[0]||
            state[2]<0||state[2]>31||(state[2]&3)!=3||state[11]!=0||state[12]!=0)return false;
        // AP never arms Ladder. Its idle voltage register retains the module default.
        if(args[0]==AP&&args[2]!=0)return false;
        // A canary can remove the optional bit between two polls. The next vote must drop to stock.
        if(args[0]==PPS&&args[7]!=0&&args[1]==0)return false;
        for(int i=1;i<args.length;i++){
            if(args[0]==AP&&i==3)continue;
            if(args[i]!=state[i+2])return false;
        }
        return true;
    }

    void readApStatus(String value,boolean warmRequested)throws IOException{
        long[] a=parse(value,19,18);
        if(a[0]!=1)mask&=~CURRENT;
        if(a[1]!=1)mask&=~FULL;
        apSeen=a[3];patched=a[6];blocked+=a[7];initSent=a[17];
        initOrig=a[16]>0&&a[16]<=127?(int)a[16]*100:0;
        apDispatched=a[4]>0&&a[4]<=127?(int)a[4]*100:0;
        cpLimit=a[5]>0&&a[5]<=127?(int)a[5]*100:0;
        // Older 18-column modules may report VOOCPHY in both active columns.
        boolean both=a.length==19&&a[2]==1&&a[8]==1&&a[9]==1&&a[18]==1&&a[14]==1;
        // No capture yet is normal. A single live layer or loss of an established pair
        // must disarm both on this poll and keep them off for the remaining session.
        if(warmRequested&&!both&&(warmActive||a[9]!=0||a[14]!=0))apWarmDisabled=true;
        if(apWarmDisabled||a.length!=19||a[2]!=1)mask&=~WARM;
        warmActive=(mask&WARM)!=0&&both;
        if(a[15]!=1)mask&=~EXTRA;
    }

    static void verifyApWarmOff(String status)throws IOException{
        long[] a=parse(status,19,18);
        if(a[9]!=0||a[14]!=0)throw new IOException("AP 温区未完全恢复");
    }

    private boolean apWarmRequested(){return type==AP&&lastCommand!=null&&lastCommand[4]==1;}

    void refresh(long now)throws IOException{
        requireLive();
        checkOwner();
        if(retiring)throw new IOException("进阶模块已停用");
        requireModules(true);
        long[] v=read("control",13);
        if(v[0]!=1||v[1]!=type||v[2]<0||v[2]>31||v[11]!=0||v[12]!=0)
            throw new IOException("模块已过期或驱动恢复异常");
        if(type==AP&&read("svooc_canary",1)[0]!=0)throw new IOException("AP 直控保护锁止");
        if(lastCommand!=null&&!matches(v,lastCommand))throw new IOException("进阶控制回读不符");
        mask=(int)v[2];
        long[] full=read("full_stat",3);
        if(full[2]!=1)mask&=~FULL;
        blocked=full[1];
        if(type==AP){
            readApStatus(OplusVotes.read(PARAM.resolve("svooc_stat")),apWarmRequested());
        }else{
            long[] p=read("puc_stat",9);
            if(p[2]!=1||p[3]!=0||p[4]!=1)mask&=~CURRENT;
            if(p[6]>previousSkipped&&p[7]!=0)throw new IOException("曲线对象校验失败");
            previousSkipped=p[6];
            ladderHits=p[0];patched=p[1];
            try{
                long[] w=read("warm_stat",15);
                warmActive=w[type==PPS?6:2]==1;
            }catch(IOException missing){mask&=~WARM;warmActive=false;}
            if(type==PPS){
                ppsStatus=null;
                if(!ppsFault&&(mask&EXTRA)!=0)try{
                    ppsStatus=read("pps_unlock_stat",8);
                    int requested=lastCommand==null?0:lastCommand[7];
                    if(ppsStatus[0]!=1||ppsStatus[5]!=requested||ppsStatus[6]!=0||
                        requested!=0&&ppsStatus[1]==1&&!AdvancedPps55.verified(ppsStatus,requested))
                        ppsFault=true;
                }catch(IOException missing){ppsFault=true;}
                if(ppsFault)mask&=~EXTRA;
            }
            if(type==UFCS&&(mask&EXTRA)!=0)try{
                long[] pd=read("pdo_stat",9);
                if(pd[0]!=1)mask&=~EXTRA;
                pdoHits=pd[6];pdoRecovered=pd[7];
            }catch(IOException missing){mask&=~EXTRA;}
        }
        if(type==AP)observeApDispatch(now,requestedAt>=0?lastCommand[6]:0);
        else{
            if(requestedAt>=0&&lastMode!=0&&previousDispatch>=0&&ladderHits>previousDispatch){
                confirmed=true;lastEvidence=now;
            }
            previousDispatch=ladderHits;
        }
        if(requestedAt>=0&&(type==AP||lastMode!=0)&&now-Math.max(requestedAt,lastEvidence)>10000)
            throw new IOException(type==AP?"AP 直控无派发":"Ladder 未命中");
    }
    long[] tfg(){
        if((mask&TFG)==0)return null;
        try{return read("tfg_stat",3);}catch(IOException unavailable){return null;}
    }

    // The last field is protocol-specific: AP initial current or PPS cell-side OCP.
    void apply(long now,int mode,int ladder,boolean warm,boolean pdo,int apMa,int aux,boolean active)throws IOException{
        if(retiring||phase!=1||load!=null)throw new IOException("进阶会话已失效");
        requireModules(true);
        checkOwner();
        requireLive();
        int[] args={type,active?1:0,mode,ladder,warm?1:0,pdo?1:0,apMa,aux};
        StringBuilder command=new StringBuilder();
        for(int arg:args){if(command.length()>0)command.append(' ');command.append(arg);}
        long sent=SystemClock.elapsedRealtime();
        OplusVotes.write(CONTROL,command.toString());
        long[] v=read("control",13);
        if(!matches(v,args))throw new IOException("进阶写入未通过校验");
        if(!warm&&apWarmRequested()){
            verifyApWarmOff(OplusVotes.read(PARAM.resolve("svooc_stat")));
            warmActive=false;
        }
        if(!active){requestedAt=lastEvidence=-1;confirmed=false;}
        else if(requestedAt<0||lastMode!=mode){requestedAt=now;lastEvidence=-1;confirmed=type!=AP&&mode==0;}
        // A blocked write or readback must not extend the previous hardware heartbeat.
        renew(1,pulse,sent);
        lastMode=mode;lastCommand=args;
    }

    void startPulse()throws IOException{
        if(pulse!=0||isolation!=null)throw new IOException("协议隔离待恢复");
        isolation=new AdvancedIsolation(OplusVotes.Node.VOOC_CURR.directory.getParent(),
            OplusVotes.CHARGING_ENABLE,this::recordPulse);
        isolation.start(type);
    }
    void endPulse()throws IOException{
        if(isolation==null)throw new IOException("缺少重协商状态");
        isolation.endPulse(type);
    }
    void endIsolation()throws IOException{
        if(isolation==null)throw new IOException("缺少协议隔离状态");
        isolation.endIsolation(type);
        isolation=null;
    }

    void stop()throws IOException{
        if(!owned())return;
        retiring=true;
        // No callback can arm the module. Await a late loader before releasing its journal.
        if(load!=null&&!load.isDone())throw new IOException("等待加载结束后清理");
        load=null;
        if(!owner.isEmpty()&&Files.notExists(journal.toPath())&&phase==1){
            checkOwner();
            // Recreate ownership before cleanup. Only native readback can advance this to phase 2.
            try{lease.advanced(journal,owner,1,pulse,SystemClock.elapsedRealtime());}
            catch(IOException missing){
                try{OplusVotes.write(CONTROL,"0");}catch(IOException stop){missing.addSuppressed(stop);}
                throw missing;
            }
        }
        recover(journal);
        isolation=null;
        retiring=false;owner="";type=mask=pulse=phase=lastMode=0;lastCommand=null;
        lease.advancedStopped();
        started=expires=controlAt=apSeen=blocked=patched=ladderHits=initSent=pdoHits=pdoRecovered=0;
        ppsStatus=null;ppsFault=false;
        cpLimit=initOrig=apDispatched=apRequestAtDispatch=apLevelAtDispatch=0;confirmed=warmActive=apWarmDisabled=false;
        previousSkipped=0;requestedAt=lastEvidence=previousDispatch=previousAp=-1;
    }

    static void recover(File journal)throws IOException{
        if(Files.notExists(journal.toPath()))return;
        if(!journal.equals(new File(Owner.BASE,JOURNAL)))throw new IOException("未知进阶归属目录");
        File launcher=new File(Owner.RUNTIME,"bin/aco-launcher");
        Process proc=new ProcessBuilder(launcher.getPath(),"--recover-advanced").start();
        try{
            if(!proc.waitFor(2500,TimeUnit.MILLISECONDS)||proc.exitValue()!=0||!Files.notExists(journal.toPath()))
                throw new IOException("进阶干预、临时投票或模块待恢复");
        }catch(InterruptedException ex){
            Thread.currentThread().interrupt();throw new IOException("进阶恢复中断",ex);
        }finally{proc.destroy();}
    }
    static void recoverStopped()throws IOException{recover(new File(Owner.BASE,JOURNAL));}
}
