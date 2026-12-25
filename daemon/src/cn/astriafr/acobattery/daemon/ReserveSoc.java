package cn.astriafr.acobattery.daemon;

import java.io.DataInputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import org.json.JSONException;
import org.json.JSONObject;

/** Runtime driver reserve separate from votables. */
final class ReserveSoc {
    static final String ACTION="set_reserve_soc";
    static final Path NODE=Paths.get("/proc/charger/reserve_soc_debug");
    private static final Path[] COMM_ROOTS={Paths.get("/proc/device-tree/soc/oplus,comm"),
        Paths.get("/sys/firmware/devicetree/base/soc/oplus,comm")};
    private final Path path;
    private final Path[] roots;
    private String checkedType;
    private boolean bsManaged;
    private boolean verifiedZero;

    ReserveSoc(Path path,Path... roots){
        this.path=path;
        this.roots=roots.length==0?COMM_ROOTS:roots;
    }

    private static Path profile(Path root,String type){
        if(type!=null&&type.matches("[a-zA-Z0-9_-]+")){
            Path specific=root.resolve(type);
            if(Files.isDirectory(specific))return specific;
        }
        return root;
    }

    static boolean usesBs(String type,Path... roots){
        for(Path root:roots)try{
            Path property=profile(root,type).resolve("oplus_spec,smooth_strategy_name");
            // Device-tree strings include a trailing NUL.
            String name=new String(Files.readAllBytes(property),StandardCharsets.US_ASCII).trim();
            if(!name.isEmpty())return "bs".equals(name);
        }catch(IOException|SecurityException ignored){/* Try the other device-tree mount. */}
        return false;
    }

    // The bs driver's proc read reports strategy metadata, but writes change an unrelated setting.
    boolean refreshStrategy(){
        return checkStrategy(BatteryService.readBatteryType(),true);
    }

    private boolean checkStrategy(String type,boolean refresh){
        // Keep a confirmed strategy if the battery type is temporarily unreadable.
        if(bsManaged&&(type==null||type.isEmpty()||type.equals(checkedType)))return true;
        if(refresh||checkedType==null||!checkedType.equals(type)){
            bsManaged=usesBs(type,roots);
            checkedType=type;
        }
        if(bsManaged)verifiedZero=false;
        return bsManaged;
    }

    boolean verifiedZero(){return verifiedZero;}
    boolean bsManaged(){return bsManaged;}
    void restoreVerifiedZero(){verifiedZero=true;}

    private String read() throws IOException {
        try(InputStream input=new FileInputStream(path.toFile())){
            String pair=readPair(input);
            if(pair.charAt(0)!='0')verifiedZero=false;
            return pair;
        }
    }

    static String readPair(InputStream input)throws IOException {
        // Some charger proc files repeat their first byte on partial reads.
        // Read the entire short record in one call; do not probe size or EOF.
        byte[] buffer=new byte[64];
        int count=input.read(buffer,0,buffer.length);
        if(count<0||count>=buffer.length)throw new IOException("预留电量读数长度无效");
        String pair=new String(buffer,0,count,StandardCharsets.US_ASCII).trim();
        if(!pair.matches("[0-9],[0-9]"))throw new IOException("预留电量读数无效");
        return pair;
    }
    private boolean editable(String pair){
        char first=pair.charAt(0);
        // A strategy may report zero before initialization.
        return first=='0'?verifiedZero:first>='1'&&first<='5';
    }

    JSONObject snapshot() throws JSONException {return snapshot(BatteryService.readBatteryType(),true);}

    JSONObject snapshot(String type,boolean refresh) throws JSONException {
        JSONObject out=new JSONObject();
        try{
            String pair=read();
            boolean managed=checkStrategy(type,refresh);
            return out.put("display",pair.substring(0,1))
                .put("editable",!managed&&editable(pair)&&Files.isWritable(path))
                .put("zeroVerified",verifiedZero);
        }catch(IOException|SecurityException unavailable){return out.put("editable",false);}
    }

    private String editablePair()throws IOException {
        String current=read();
        if(refreshStrategy()||!editable(current))throw new IOException("当前策略不支持设置预留电量");
        return current;
    }

    String current()throws IOException {return editablePair().substring(0,1);}

    void set(String value)throws IOException {
        if(!valid(value))throw new IOException("预留电量仅支持 0–5");
        String before=editablePair();
        if(value.charAt(0)==before.charAt(0))return;
        // The proc parser requires two arguments. Pass the second through unchanged.
        write(value+before.substring(1));
        verifiedZero="0".equals(value);
    }

    void restoreLegacySecond(String legacyTarget,String original)throws IOException {
        String before=read();
        // Only undo a second argument left by the old n,n writer. Keep the live first value.
        if(refreshStrategy()||!editable(before)||before.charAt(2)!=legacyTarget.charAt(0))return;
        Integer stock=stock(true);
        String fallback=stock!=null?stock.toString():original;
        if(fallback==null||fallback.equals(legacyTarget))return;
        // Some drivers mirror the first field even after a successful write.
        write(before.substring(0,2)+fallback);
    }

    private void write(String pair)throws IOException {
        try(FileChannel output=FileChannel.open(path,StandardOpenOption.WRITE)){
            writePair(output,pair);
        }
        if(pair.charAt(0)!=read().charAt(0))throw new IOException("预留电量写入后读数不符");
    }

    static void writePair(WritableByteChannel output,String pair)throws IOException {
        // The driver expects the complete pair in a single write. Never retry a short write.
        ByteBuffer bytes=StandardCharsets.US_ASCII.encode(pair);
        int expected=bytes.remaining();
        if(output.write(bytes)!=expected)throw new IOException("预留电量未完整写入");
    }

    static boolean valid(String value){return value.matches("[0-5]");}

    static Integer stock(){return stock(false);}

    private static Integer stock(boolean second){
        return stockValue(second,BatteryService.readBatteryType(),COMM_ROOTS);
    }

    static Integer stock(String batteryType,Path... roots){
        return stockValue(false,batteryType,roots);
    }

    static Integer stockValue(boolean second,String batteryType,Path... roots){
        String property=second?"oplus,reserve_dis_soc":"oplus,reserve_chg_soc";
        for(Path root:roots)try{
            Path node=profile(root,batteryType);
            try(DataInputStream source=new DataInputStream(Files.newInputStream(node.resolve(property)))){
                int value=source.readInt();
                if(value>=(second?0:1)&&value<=5&&source.read()==-1)return value;
            }
        }catch(IOException|SecurityException ignored){/* Try the other mount; never guess a default. */}
        return null;
    }
}
