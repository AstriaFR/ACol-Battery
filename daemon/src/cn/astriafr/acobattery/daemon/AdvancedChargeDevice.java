package cn.astriafr.acobattery.daemon;

import android.system.Os;
import android.system.OsConstants;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import static java.lang.Math.*;
import java.util.regex.*;
import java.util.zip.*;
import static cn.astriafr.acobattery.daemon.AdvancedChargePolicy.*;

/** An immutable preflight result. Nothing here loads a module or changes a vote. */
final class AdvancedChargeDevice {
    static final Path SYS=Paths.get("/sys/module"),PARAM=SYS.resolve("acol_charge/parameters");
    private static final Pattern KMI=Pattern.compile("^(\\d+\\.\\d+)\\.\\d+-(android\\d+-\\d+)(?:-|$)");
    private static final Path DT=Paths.get("/sys/firmware/devicetree/base");
    static final int[] TYPES={PPS,UFCS,AP};
    final int phy,factory,stock,ppsMax,ufcsMax,apMax,overHigh,pps55Target;
    private static final int PPS_RATED_5A=5000;
    private static final int PPS_LIMIT_6A=6000;
    final boolean pr,pps6Supported;
    final String key,reason,conflict;
    final byte[] image;
    private final ChargingCompatibility profile;
    final int[] warm=new int[16];

    static String kmi(String release,long page){
        Matcher m=KMI.matcher(release);
        return m.find()&&(page==4096||page==16384||page==65536)?m.group(1)+"-"+m.group(2)+"-"+page/1024+"k":"";
    }
    private static byte[] entry(ZipFile zip,String name,int max)throws IOException{
        ZipEntry item=zip.getEntry(name);
        if(item==null||item.getSize()<1||item.getSize()>max)throw new IOException("模块文件不完整");
        try(DataInputStream in=new DataInputStream(zip.getInputStream(item))){
            byte[] b=new byte[(int)item.getSize()];
            in.readFully(b);
            if(in.read()!=-1)throw new IOException("模块长度异常");
            return b;
        }
    }
    static byte[] image(File file,String key)throws IOException{
        try(ZipFile zip=new ZipFile(file)){
            String[] lines=new String(entry(zip,"index",8192),StandardCharsets.US_ASCII).split("\n");
            if(lines.length==0||!"acol_charge 1".equals(lines[0]))throw new IOException("模块 ABI 不符");
            for(String line:lines){
                if(!line.startsWith(key+" "))continue;
                byte[] b=entry(zip,key+".ko",2<<20);
                if(b.length<64||b[0]!=127||b[1]!='E'||b[2]!='L'||b[3]!='F'||b[4]!=2||b[5]!=1||
                    b[16]!=1||b[17]!=0||(b[18]&255)!=183||b[19]!=0)throw new IOException("模块架构不符");
                StringBuilder digest=new StringBuilder();
                try{for(byte value:MessageDigest.getInstance("SHA-256").digest(b))digest.append(String.format(Locale.ROOT,"%02x",value&255));}
                catch(java.security.NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
                if(!line.equals(key+" "+digest))throw new IOException("模块校验失败");
                return b;
            }
            throw new IOException("未随包提供 "+key+" 模块");
        }
    }
    static boolean hasPps55(byte[] image){
        if(image==null)return false;
        byte[] marker="acol_pps55=1\0".getBytes(StandardCharsets.US_ASCII);
        outer:for(int i=0;i<=image.length-marker.length;i++){
            if(image[i]!=marker[0])continue;
            for(int j=1;j<marker.length;j++)if(image[i+j]!=marker[j])continue outer;
            return true;
        }
        return false;
    }
    static boolean canLoad(String status){
        Matcher cap=Pattern.compile("(?m)^CapEff:[ \\t]*([0-9a-fA-F]{1,16})[ \\t]*$").matcher(status);
        return cap.find()&&(Long.parseUnsignedLong(cap.group(1),16)&(1L<<16))!=0;
    }
    static String moduleIssue(Path sys,boolean ours){
        if(!Files.isDirectory(sys.resolve("oplus_chg_v2")))return "未找到 oplus_chg_v2";
        Path cvchg=sys.resolve("cvchg");
        if(!Files.notExists(cvchg))return Files.isDirectory(cvchg)?
            "充电模块冲突，避让CVCHG":"无法确认 CVCHG 内核模块状态";
        if(!ours&&!Files.notExists(sys.resolve("acol_charge")))return "检测到未由当前后台管理的 acol_charge 模块";
        return "";
    }
    static void requireModules(boolean ours)throws IOException{
        String issue=moduleIssue(SYS,ours);
        if(!issue.isEmpty())throw new IOException(issue);
    }
    static AdvancedChargeDevice inspect(ChargingCompatibility profile,String issue,boolean ours){
        String key="";
        byte[] module=null;
        if(issue.isEmpty()&&profile.cells!=1&&profile.cells!=2)issue="无法确认电芯数量";
        if(issue.isEmpty())try{
            String release=OplusVotes.read(Paths.get("/proc/sys/kernel/osrelease"));
            key=kmi(release,Os.sysconf(OsConstants._SC_PAGESIZE));
            if(Os.getuid()!=0||!"1".equals(System.getenv("ACO_ADVANCED_WATCHDOG")))issue="进阶监护不可用";
            else if(!canLoad(OplusVotes.read(Paths.get("/proc/self/status"))))issue="后台缺少模块加载权限";
            else if(key.isEmpty())issue="无法识别 Android KMI 或页大小";
            else if(!Files.isDirectory(SYS.resolve("oplus_chg_v2")))issue="未找到 oplus_chg_v2";
            else if(!"0".equals(OplusVotes.read(Paths.get("/proc/sys/kernel/modules_disabled"))))issue="内核禁止加载模块";
            else module=image(new File(Owner.RUNTIME,"bin/advanced.zip"),key);
        }catch(IOException ex){issue=ex.getMessage()==null?"无法检查模块":ex.getMessage();}
        catch(Exception ex){issue="无法读取内核环境";}
        return new AdvancedChargeDevice(profile,key,module,issue,DT,BatteryService.readBatteryType(),SYS,ours);
    }

    // A battery profile may only override a subset of the protocol properties.
    static int cell(Path[] dirs,String key,int fallback,int min,int max){
        for(Path dir:dirs)try{
            byte[] b=Files.readAllBytes(dir.resolve("oplus,"+key));
            int x=b.length==4?ByteBuffer.wrap(b).getInt():0;
            if(x>=min&&x<=max)return x;
        }catch(IOException|SecurityException ignored){}
        return fallback;
    }

    static boolean enabled(Path dir,Path root){
        for(;!dir.equals(root);dir=dir.getParent()){
            Path status=dir.resolve("status");
            if(!Files.notExists(status))try{
                String v=OplusVotes.read(status);
                if(!"ok".equals(v)&&!"okay".equals(v))return false;
            }catch(IOException|SecurityException failure){return false;}
        }
        return true;
    }

    static Path[] tree(Path root,String name,String batteryType){
        for(String prefix:new String[]{"soc/","", "soc/oplus_chg/"}){
            Path p=root.resolve(prefix+"oplus,"+name);
            if(!Files.isDirectory(p)||!enabled(p,root))continue;
            if(batteryType!=null&&batteryType.matches("[A-Za-z0-9_-]+")){
                Path child=p.resolve(batteryType);
                if(Files.isDirectory(child)&&enabled(child,p))return new Path[]{child,p};
            }
            return new Path[]{p};
        }
        return new Path[0];
    }

    private static int warmBoundary(Path[] dirs,boolean pps){
        for(Path dir:dirs){
            Integer edge=ProtocolVoltageCurve.warmBoundaryAt(dir,pps);
            if(edge!=null&&edge>=400&&edge<=480)return edge;
        }
        return 440;
    }

    static int svoocMaximum(int ratedMw){
        // The device's rating is independent of the connected adapter and of UFCS.
        // Use the 11 V bus equivalent, rounded down to the AP current step.
        return ratedMw>=15000&&ratedMw<=300000?min(12700,ratedMw/1100*100):9100;
    }

    AdvancedChargeDevice(ChargingCompatibility profile,String key,byte[] image,String issue,Path root,String batteryType,Path sys,boolean ours){
        this(profile,key,image,issue,root,batteryType,sys,ours,AdvancedPps55.devicePower(root,batteryType));
    }

    AdvancedChargeDevice(ChargingCompatibility profile,String key,byte[] image,String issue,Path root,String batteryType,Path sys,boolean ours,int svoocRatedMw){
        this.profile=profile;this.key=key;this.image=image;reason=issue;
        phy=ChargingCompatibility.voocPhy(root);
        Path[] p=tree(root,"pps_charge",batteryType),u=tree(root,"ufcs_charge",batteryType);
        int sw=cell(p,"pps_full_normal_sw_vbat_third",cell(p,"pps_full_normal_sw_vbat",0,4200,4700),4200,4700);
        int rated=cell(u,"ufcs_full_normal_sw_vbat",sw,4200,4700);
        if(rated==0){
            double design=BatteryService.num(BatteryService.read(BatteryService.PS+"battery/voltage_max_design"))/1000;
            if(design>=6000)design/=2;
            rated=design>=4200&&design<=4700?(int)design:4450;
        }
        factory=clamp(rated,4350,4560);
        int tail=0;
        for(Path dir:p){
            tail=ProtocolVoltageCurve.stockTail(dir.resolve("pps_charge_third_strategy/strategy_soc_range_high/strategy_temp_normal_high"));
            if(tail>0)break;
        }
        int curve=tail>0?tail:sw>0?4550:min(factory-20,4480);
        stock=min(factory-10,clamp(sw>0?min(sw-20,curve):curve,4300,4550));
        int ppsRated=cell(p,"curr_max_ma",0,1500,7000);
        pps55Target=issue.isEmpty()&&profile.supports(OplusVotes.Node.PPS_CURR)&&hasPps55(image)?
            AdvancedPps55.detect(root,p,u,batteryType,profile.cells,ppsRated):0;
        // A missing rating also falls back to 5 A, but cannot authorize the optional ceiling.
        pps6Supported=ppsRated==PPS_RATED_5A&&issue.isEmpty()&&profile.supports(OplusVotes.Node.PPS_CURR);
        ppsMax=ppsRated>0?ppsRated:pps55Target>0?AdvancedPps55.STOCK:PPS_RATED_5A;
        ufcsMax=cell(u,"curr_max_ma",9100,1500,12000);
        apMax=svoocMaximum(svoocRatedMw);
        boolean supportPr=false;
        for(Path dir:u)supportPr|=Files.isRegularFile(dir.resolve("oplus,support_pr"));
        pr=supportPr;
        int high=510;
        for(Path dir:u)try{
            byte[] b=Files.readAllBytes(dir.resolve("ufcs_charge_oplus_strategy/oplus,temp_range"));
            int value=b.length>=12&&b.length%4==0?ByteBuffer.wrap(b).getInt(b.length-4):0;
            if(value>=480&&value<=560){high=value;break;}
        }catch(IOException|SecurityException ignored){}
        overHigh=min(495,high-5);
        warm[PPS]=warmBoundary(p,true);
        warm[UFCS]=warmBoundary(u,false);
        warm[AP]=440;
        // Check every protocol before asking whether a second controller is resident.
        boolean compatible=false;
        for(int type:TYPES)compatible|=compatibilityIssue(type).isEmpty();
        conflict=compatible?moduleIssue(sys,ours):"";
    }
    Limits limits(int type,int reduction,int backoff){return new Limits(type,factory,stock,pr,reduction,backoff);}
    int requestCap(int type,String status,int userMax,boolean unlock6){
        int rated=unlock6&&type==PPS&&pps6Supported?PPS_LIMIT_6A:maximum(type,status);
        return min(min(userMax,ChargingThermal.protocol(type).automaticMaximum()),rated);
    }
    // UFCS advertises the driver's configured ceiling separately from dynamic derating.
    // Reuse this tick's protocol snapshot, including while DEBUG_FORCE_CLIENT is effective.
    int maximum(int type,String status){
        if(type!=UFCS)return type==AP?apMax:ppsMax;
        Matcher m=OplusVotes.CURRENT_CLIENT.matcher(status);
        while(m.find()){
            if(!status.startsWith("UFCS_CURR:",m.start())||!"MAX_VOTER".equals(m.group(1))||
                !"1".equals(m.group(2)))continue;
            int ma=Integer.parseInt(m.group(3));
            if(ma>=1500&&ma<=13700)return ma;
        }
        return ufcsMax;
    }
    String compatibilityIssue(int type){
        if(type==AP&&phy!=2&&phy!=3)return phy==1?"ADSP · 厂商控流":"未确认 AP VOOCPHY";
        if(!profile.supports(ChargingThermal.protocol(type)))return "协议接口不兼容";
        return reason;
    }
    String issue(int type){
        String issue=compatibilityIssue(type);
        return issue.isEmpty()?conflict:issue;
    }
    boolean usable(){for(int t:TYPES)if(issue(t).isEmpty())return true;return false;}

    /** Retain OEM protection votes even while a debug force masks the effective client. */
    static int safety(String status,int ceiling){
        return safety(status,ceiling,null);
    }
    static int safety(String status,int ceiling,String[] source){
        return safety(status,ceiling,source,false);
    }
    static int safety(String status,int ceiling,String[] source,boolean unlock6){
        if(source!=null)source[0]="";
        Matcher m=OplusVotes.CURRENT_CLIENT.matcher(status);
        while(m.find()){
            if(!"1".equals(m.group(2)))continue;
            String client=m.group(1);
            // Keep explicit stop requests distinct from discretionary current derating.
            if(client.matches("(TFG|MAX|BATT_TEMP|BCC|CONNECTOR_TEMP|CP_FAULT)_VOTER")&&Integer.parseInt(m.group(3))<=0){
                if(source!=null)source[0]=client;
                return 0;
            }
            // PR_VOTER tracks the rising plateau. Only the separate adapter limit is a ceiling.
            boolean adapterLimit="PR_ADAPTER_LIMIT_VOTER".equals(client)&&status.startsWith("UFCS_CURR:",m.start());
            if(adapterLimit||client.contains("SUB_BTB")||client.contains("OCPB")||
                client.matches("(BTB_TEMP_OVER|USBTEMP|VERITY|CABLE_MAX|BAD_SUBBOARD|IBUS_OVER|IBAT_OVER|SVOOC_CURR_OCP|ADAPTER_IMAX|BASE_MAX|DUAL_CELLS_PROTECTION|PPS_IBAT_ABNOR|VBUS_ADJ_RETRY)_VOTER")){
                int vote=max(0,Integer.parseInt(m.group(3)));
                if(unlock6&&vote==PPS_RATED_5A&&status.startsWith("PPS_CURR:",m.start())&&
                    ("CABLE_MAX_VOTER".equals(client)||"ADAPTER_IMAX_VOTER".equals(client)||"BASE_MAX_VOTER".equals(client)))
                    vote=PPS_LIMIT_6A;
                if(vote<ceiling&&source!=null)source[0]=client;
                ceiling=min(ceiling,vote);
            }
        }
        return ceiling;
    }
}
