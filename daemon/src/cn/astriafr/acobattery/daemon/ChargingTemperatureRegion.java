package cn.astriafr.acobattery.daemon;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import static cn.astriafr.acobattery.daemon.ChargingCurrentControl.Handoff;

/** Resolve both MMS item and region names from the running charger's enum definitions. */
final class ChargingTemperatureRegion {
    static final long INTERVAL=10_000;
    private static final int MAX_BYTES=4*1024*1024;
    private final Path common;
    private Layout layout;
    private boolean attempted;
    private long next;
    private Handoff live;

    ChargingTemperatureRegion(){common=Paths.get("/sys/class/oplus_mms/common");}

    ChargingTemperatureRegion(Path common,Layout layout){
        this.common=common;
        this.layout=layout;
        attempted=true;
    }

    Layout layout(){return layout;}

    void reset(){
        next=0;
        live=null;
        if(layout==null)attempted=false;
    }

    Handoff policy(long now,int hot){
        if(now>=next){
            next=now+INTERVAL;
            live=null;
            Integer region=readRegion();
            if(region!=null)live=layout.policy(region);
        }
        // A verified driver region takes precedence. Use measured temperature only as a fallback.
        return live!=null?live:Handoff.at(hot);
    }

    private Integer readRegion(){
        if(!attempted){attempted=true;layout=discover();}
        Integer value=layout==null?null:readSelected(common,layout.item);
        return value!=null&&layout.policy(value)!=null?value:null;
    }

    // item_id is shared with other readers. Never change the selector.
    private static Integer readSelected(Path topic,String item){
        try{
            Path id=topic.resolve("item_id");
            if(!item.equals(OplusVotes.read(id)))return null;
            int value=Integer.parseInt(OplusVotes.read(topic.resolve("data")));
            return item.equals(OplusVotes.read(id))?value:null;
        }catch(IOException|RuntimeException unavailable){return null;}
    }

    boolean voocWarm(){
        if(layout==null||layout.voocItem<0||layout.voocWarm<0)return false;
        Integer value=readSelected(common.resolveSibling("vooc"),Integer.toString(layout.voocItem));
        return value!=null&&value==layout.voocWarm;
    }

    synchronized String currentLabel(){
        Integer value=readRegion();
        if(value==null)return null;
        String symbol=layout.labels==null?null:layout.labels[value];
        return symbol==null?Integer.toString(value):symbol;
    }

    static final class Layout {
        final String item;
        final int normal,count;
        String[] labels;
        int ppsWarm=-1,ufcsWarm=-1,voocWarm=-1,ppsStatus=-1,ufcsStatus=-1,voocItem=-1;

        private static int merge(int old,int value){
            return old==-1||old==value?value:-2;
        }

        // PPS and UFCS ranges are anonymous enums on some kernels. Match their full member names.
        void warmEnums(ByteBuffer b,int p,int end,int bias,String names,int[] fixed,int[] stride){
            while(p<=end-12){
                int info=b.getInt(p+4),kind=(info>>>24)&31,n=info&65535;
                if(kind==0||kind>=fixed.length)return;
                int limit=p+12+fixed[kind]+stride[kind]*n;
                if(limit>end)return;
                if(kind==6)for(int row=p+12;row<limit;row+=8){
                    int at=b.getInt(row)-bias,value=b.getInt(row+4);
                    if(at<0||at>=names.length()||value<0||value>255)continue;
                    if(names.startsWith("PPS_TEMP_RANGE_WARM\0",at))ppsWarm=merge(ppsWarm,value);
                    else if(names.startsWith("UFCS_TEMP_RANGE_WARM\0",at))ufcsWarm=merge(ufcsWarm,value);
                    else if(names.startsWith("FASTCHG_TEMP_RANGE_WARM\0",at))voocWarm=merge(voocWarm,value);
                    else if(names.startsWith("PPS_BAT_TEMP_WARM\0",at))ppsStatus=merge(ppsStatus,value);
                    else if(names.startsWith("UFCS_BAT_TEMP_WARM\0",at))ufcsStatus=merge(ufcsStatus,value);
                    else if(names.startsWith("VOOC_ITEM_TEMP_RANGE\0",at))voocItem=merge(voocItem,value);
                }
                p=limit;
            }
        }

        Layout(int item,int normal,int count){
            this.item=Integer.toString(item);
            this.normal=normal;
            this.count=count;
        }

        Handoff policy(int region){
            if(region<0||region>=count)return null;
            return region>normal?Handoff.WARM:Handoff.NORMAL;
        }
    }

    private static Layout discover(){
        for(String path:new String[]{"/sys/kernel/btf/oplus_chg_v2","/vendor_dlkm/lib/modules/oplus_chg_v2.ko",
                "/vendor/lib/modules/oplus_chg_v2.ko","/odm/lib/modules/oplus_chg_v2.ko"}){
            try{
                Path file=Paths.get(path);
                if(!Files.isReadable(file))continue;
                Layout found=parse(path.endsWith(".ko")?moduleBtf(file):readBtf(file));
                if(found!=null)return found;
            }catch(IOException|RuntimeException unavailable){/* Missing or stripped module. */}
        }
        return null;
    }

    private static byte[] readBtf(Path path)throws IOException{
        long size=Files.size(path);
        if(size<24||size>MAX_BYTES)throw new IOException("Invalid BTF size");
        return Files.readAllBytes(path);
    }

    private static ByteBuffer bytes(RandomAccessFile file,long offset,long size)throws IOException{
        if(offset<0||size<=0||size>MAX_BYTES||offset>file.length()-size)throw new IOException("Invalid ELF section");
        byte[] data=new byte[(int)size];
        file.seek(offset);
        file.readFully(data);
        return ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
    }

    // Read only ELF64 section headers, names and .BTF, once per loaded driver.
    static byte[] moduleBtf(Path file)throws IOException{
        try(RandomAccessFile f=new RandomAccessFile(file.toFile(),"r")){
            ByteBuffer h=bytes(f,0,64);
            int count=h.getShort(60)&65535,names=h.getShort(62)&65535;
            if(h.getInt(0)!=0x464c457f||h.get(4)!=2||h.get(5)!=1||h.getShort(58)!=64||names>=count)
                throw new IOException("Unsupported charger module");
            ByteBuffer sections=bytes(f,h.getLong(40),count*64L);
            ByteBuffer strings=bytes(f,sections.getLong(names*64+24),sections.getLong(names*64+32));
            for(int i=0;i<sections.limit();i+=64){
                if(matches(strings,sections.getInt(i),".BTF"))
                    return bytes(f,sections.getLong(i+24),sections.getLong(i+32)).array();
            }
            throw new IOException("No charger BTF");
        }
    }

    private static boolean matches(ByteBuffer b,int pos,String key){
        if(pos<0||pos>=b.limit()-key.length()||b.get(pos+key.length())!=0)return false;
        for(int i=0;i<key.length();i++)if(b.get(pos+i)!=key.charAt(i))return false;
        return true;
    }

    // Split module BTF stores string references relative to the build's base kernel.
    // Resolve that bias by enum name and require matching member names in the same enum.
    static Layout parse(byte[] data){
        ByteBuffer b=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        if(data.length<24||data.length>MAX_BYTES||b.getInt(0)!=0x1eb9f)return null;
        int header=b.getInt(4),offset=b.getInt(8),length=b.getInt(12),strings=b.getInt(16),size=b.getInt(20);
        if(header<24||offset<0||length<=0||strings<0||size<=0||
            (long)offset+length>strings||(long)header+strings+size!=data.length)return null;
        int start=header+strings;
        String names=new String(data,start,size,StandardCharsets.ISO_8859_1);
        int regionName=names.indexOf("oplus_temp_region\0"),topicName=names.indexOf("comm_topic_item\0");
        if(regionName<0||topicName<0)return null;
        int normal=-1,count=-1,item=-1,bias=-1;
        String[] labels=null;
        int[] fixed={0,4,0,12,0,0,0,0,0,0,0,0,0,0,4,0,0,4,0,0};
        int[] stride={0,0,0,0,12,12,8,0,0,0,0,0,0,8,0,12,0,0,0,12};
        int p=header+offset,end=p+length;
        while(p<end){
            if(end-p<12)return null;
            int tag=b.getInt(p),info=b.getInt(p+4),kind=(info>>>24)&31,n=info&65535;
            if(kind==0||kind>=fixed.length)return null;
            int limit=p+12+fixed[kind]+stride[kind]*n;
            if(limit>end)return null;
            if(kind==6&&n>0&&tag>0){
                int regionBias=tag-regionName,topicBias=tag-topicName;
                int normalValue=-1,maxValue=-1,itemValue=-1;
                for(int row=p+12;row<limit;row+=8){
                    int name=b.getInt(row),value=b.getInt(row+4);
                    if(regionBias>=0&&name>=regionBias&&name-regionBias<size){
                        int at=start+(name-regionBias);
                        if(matches(b,at,"TEMP_REGION_NORMAL"))normalValue=value;
                        if(matches(b,at,"TEMP_REGION_MAX"))maxValue=value;
                    }
                    if(topicBias>=0&&name>=topicBias&&name-topicBias<size&&
                        matches(b,start+(name-topicBias),"COMM_ITEM_TEMP_REGION"))itemValue=value;
                }
                if(normalValue>0&&maxValue>normalValue+1&&maxValue<=64&&(bias<0||bias==regionBias)){
                    normal=normalValue;count=maxValue;bias=regionBias;
                    labels=new String[count];
                    for(int row=p+12;row<limit;row+=8){
                        int value=b.getInt(row+4),at=b.getInt(row)-bias;
                        if(value<0||value>=count||at<0||at>=size||!names.startsWith("TEMP_REGION_",at))continue;
                        int nul=names.indexOf('\0',at);
                        if(nul>at+12&&nul-at<=60)labels[value]=names.substring(at+12,nul);
                    }
                }
                if(itemValue>=0&&(bias<0||bias==topicBias)){item=itemValue;bias=topicBias;}
                if(item>=0&&normal>0){
                    Layout found=new Layout(item,normal,count);found.labels=labels;
                    found.warmEnums(b,header+offset,end,bias,names,fixed,stride);
                    return found;
                }
            }
            p=limit;
        }
        return null;
    }
}
