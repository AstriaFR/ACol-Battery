// SPDX-License-Identifier: GPL-2.0-only
package cn.astriafr.acobattery.daemon;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.regex.Matcher;
import static cn.astriafr.acobattery.daemon.AdvancedChargeDevice.*;

/**
 * PPS eligibility and power rules adapted from op13-cvchg 2.5.0 (device.rs, power.rs,
 * control/thresholds.rs). Copyright (C) 2025-2026 aapplle. ACol adaptation 2026-12-30.
 */
final class AdvancedPps55 {
    static final int STOCK=3000, MAX=5000;
    private static final int SINGLE=11400, DUAL=6400;
    private static final Path COMMON=Paths.get(ChargingCompatibility.COMMON);
    private static final Path SYSTEM_DT=Paths.get("/sys/firmware/devicetree/base");
    private static Set<Integer> cachedPumps;
    private static int cachedMaximum;
    private static final Path VIRTUAL=Paths.get("/sys/devices/virtual/oplus_chg/common");

    static int power(String name){
        return power(COMMON,VIRTUAL,name);
    }

    private static int power(Path common,Path virtual,String name){
        Integer mw=BatteryService.integer(BatteryService.read(common.resolve(name).toString()));
        if(mw==null)mw=BatteryService.integer(BatteryService.read(virtual.resolve(name).toString()));
        return mw!=null&&mw>0&&mw<=300000?mw:0;
    }

    static int devicePower(Path root,String batteryType){
        return devicePower(root,batteryType,COMMON,VIRTUAL);
    }

    static int devicePower(Path root,String batteryType,Path common,Path virtual){
        int vooc=power(common,virtual,"device_power");
        if(vooc>=15000)return vooc;
        Path[] fallback={root.resolve("soc/oplus_chg"),root.resolve("soc/oplus,chg_comm")};
        int watts=cell(tree(root,"vooc",batteryType),"vooc_power_max_w",0,15,300);
        for(Path dir:fallback)if(watts==0&&Files.isDirectory(dir)&&enabled(dir,root))
            watts=cell(new Path[]{dir},"vooc_power_max_w",0,15,300);
        return watts*1000;
    }

    static int ceiling(int allowed,boolean verified){
        return Math.min(allowed,verified?MAX:STOCK);
    }

    static int adapterLimit(int adapter,int cpa){
        if(adapter<5000||adapter>300000||cpa<5000||cpa>300000)return STOCK;
        return Math.min(MAX,adapter/11);
    }

    static int ratedVote(String text,String protocol){
        return vote(text,protocol,"MAX_VOTER");
    }

    static int vote(String text,String protocol,String name){
        Matcher m=OplusVotes.CURRENT_CLIENT.matcher(text);
        while(m.find()){
            if(!text.startsWith(protocol+":",m.start())||!name.equals(m.group(1))||
               !"1".equals(m.group(2)))continue;
            int ma=Integer.parseInt(m.group(3));
            if(ma>0&&ma<=ChargingCompatibility.MAX_DRIVER_CURRENT)return ma;
        }
        return 0;
    }

    private static int rating(OplusVotes.Node node){
        return ratedVote(BatteryService.read(node.directory.resolve("status").toString()),node.name());
    }

    static int detect(Path root,Path[] p,Path[] u,String batteryType,int cells,int stock){
        if(p.length==0||stock!=0&&stock!=STOCK)return 0;
        int live=rating(OplusVotes.Node.PPS_CURR);
        if(!threeAmp(stock,live))return 0;
        int ufcs=rating(OplusVotes.Node.UFCS_CURR);
        if(ufcs==0)ufcs=cell(u,"curr_max_ma",0,1500,13700);
        int vooc=devicePower(root,batteryType);
        if(vooc<67000&&ufcs<MAX)return 0;
        return target(cells,stock,live,cpMaximum(root,p),vooc,ufcs);
    }

    static boolean threeAmp(int stock,int live){
        return (stock==STOCK&&(live==0||live==STOCK))||(stock==0&&live==STOCK);
    }

    static int target(int cells,int stock,int live,int cp,int voocMw,int ufcs){
        if(!threeAmp(stock,live)||cp<MAX||cp>30000||voocMw<67000&&ufcs<MAX)return 0;
        return cells==2?DUAL:cells==1?SINGLE:0;
    }

    private static ByteBuffer values(Path file)throws IOException{
        byte[] b=Files.readAllBytes(file);
        if(b.length==0||b.length>256||b.length%4!=0)throw new IOException("无效的电荷泵参数");
        return ByteBuffer.wrap(b);
    }

    // Resolve only pumps referenced by PPS. A UFCS pump elsewhere in the tree is not evidence.
    static synchronized int cpMaximum(Path root,Path[] p){
        Set<Integer> ids=new HashSet<>();
        try{
            for(Path dir:p){
                Path refs=dir.resolve("oplus,cp_ic");
                if(Files.notExists(refs))continue;
                ByteBuffer b=values(refs);
                while(b.hasRemaining()){
                    int id=b.getInt();
                    if(id==0||id==-1)return 0;
                    ids.add(id);
                }
                break;
            }
            if(ids.isEmpty())return 0;
            // The firmware tree is boot-scoped. Avoid scanning it again on every page refresh.
            boolean cache=SYSTEM_DT.equals(root);
            if(cache&&ids.equals(cachedPumps))return cachedMaximum;
            Set<Integer> pumps=new HashSet<>(ids);
            int[] sum={0};
            Files.walkFileTree(root,EnumSet.noneOf(FileVisitOption.class),6,new SimpleFileVisitor<Path>(){
                @Override public FileVisitResult preVisitDirectory(Path dir,BasicFileAttributes info){
                    if(!dir.equals(root)&&!enabled(dir,dir.getParent()))return FileVisitResult.SKIP_SUBTREE;
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path file,BasicFileAttributes info)throws IOException{
                    if(!info.isRegularFile()||!"oplus,input_curr_max_ma".equals(file.getFileName().toString()))
                        return FileVisitResult.CONTINUE;
                    Path ph=file.resolveSibling("phandle");
                    if(Files.notExists(ph))ph=file.resolveSibling("linux,phandle");
                    if(Files.notExists(ph))return FileVisitResult.CONTINUE;
                    ByteBuffer id=values(ph);
                    if(id.remaining()!=4||!ids.remove(id.getInt()))return FileVisitResult.CONTINUE;
                    ByteBuffer data=values(file);
                    while(data.hasRemaining()){
                        int ma=data.getInt();
                        if(ma<500||ma>20000)throw new IOException("电荷泵电流异常");
                        sum[0]+=ma;
                    }
                    return ids.isEmpty()?FileVisitResult.TERMINATE:FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFileFailed(Path file,IOException error){
                    return FileVisitResult.CONTINUE;
                }
            });
            if(!ids.isEmpty()||sum[0]>30000)return 0;
            if(cache){cachedPumps=pumps;cachedMaximum=sum[0];}
            return sum[0];
        }catch(IOException|SecurityException invalid){return 0;}
    }

    // Kernel status: scanner, capture, patched, original, live, target, canary, writes.
    static boolean verified(long[] s,int target){
        if(s==null||s.length!=8||s[0]!=1||s[1]!=1||s[5]!=target||s[6]!=0||
            target!=DUAL&&target!=SINGLE||s[3]>18000||s[4]<target)return false;
        if(s[2]==0)return s[3]>=target&&s[4]==s[3];
        boolean eligible=target==DUAL?s[3]>=3500&&s[3]<=5000:s[3]>=6500&&s[3]<=8500;
        return s[2]==1&&s[7]>0&&eligible&&s[4]==target;
    }
}
