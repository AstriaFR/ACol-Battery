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

/** Runtime driver reserve separate from votables; the device tree is only read for defaults. */
final class ReserveSoc {
    static final String ACTION="set_reserve_soc";
    static final Path NODE=Paths.get("/proc/charger/reserve_soc_debug");
    private final Path path;
    private boolean verifiedZero;

    ReserveSoc(Path path){this.path=path;}

    boolean verifiedZero(){return verifiedZero;}
    void restoreVerifiedZero(){verifiedZero=true;}

    private String read() throws IOException {
        try(InputStream input=new FileInputStream(path.toFile())){
            String pair=readPair(input);
            if(!"0,0".equals(pair))verifiedZero=false;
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
    // On strategy firmwares n,0 reflects the strategy, not the writable configuration.
    private boolean paired(String pair){
        // A strategy may report 0,0 before initialization. Trust only our own verified change this boot.
        if("0,0".equals(pair))return verifiedZero;
        return pair.charAt(0)==pair.charAt(2)&&pair.charAt(0)>='1'&&pair.charAt(0)<='5';
    }

    JSONObject snapshot() throws JSONException {
        JSONObject out=new JSONObject();
        try{
            String pair=read();
            return out.put("display",pair.charAt(0)==pair.charAt(2)?pair.substring(0,1):pair)
                .put("editable",paired(pair)&&Files.isWritable(path))
                .put("zeroVerified","0,0".equals(pair)&&verifiedZero);
        }catch(IOException|SecurityException unavailable){return out.put("editable",false);}
    }

    String current()throws IOException {
        String current=read();
        if(!paired(current))throw new IOException("当前策略不支持设置预留电量");
        return current.substring(0,1);
    }

    void set(String value)throws IOException {
        if(!valid(value))throw new IOException("预留电量仅支持 0–5");
        if(value.equals(current()))return;
        String pair=value+","+value;
        try(FileChannel output=FileChannel.open(path,StandardOpenOption.WRITE)){
            writePair(output,pair);
        }
        if(!pair.equals(read()))throw new IOException("预留电量写入后读数不符");
        verifiedZero="0".equals(value);
    }

    static void writePair(WritableByteChannel output,String pair)throws IOException {
        // The driver expects the complete pair in a single write. Never retry a short write.
        ByteBuffer bytes=StandardCharsets.US_ASCII.encode(pair);
        int expected=bytes.remaining();
        if(output.write(bytes)!=expected)throw new IOException("预留电量未完整写入");
    }

    static boolean valid(String value){return value.matches("[0-5]");}

    static Integer stock(){
        return stock(BatteryService.readBatteryType(),Paths.get("/proc/device-tree/soc/oplus,comm"),
            Paths.get("/sys/firmware/devicetree/base/soc/oplus,comm"));
    }

    static Integer stock(String batteryType,Path... roots){
        boolean named=batteryType!=null&&batteryType.matches("[a-zA-Z0-9_-]+");
        for(Path root:roots)try{
            Path specific=named?root.resolve(batteryType):root;
            Path node=Files.isDirectory(specific)?specific:root;
            try(DataInputStream source=new DataInputStream(Files.newInputStream(node.resolve("oplus,reserve_chg_soc")))){
                int value=source.readInt();
                if(value>=1&&value<=5&&source.read()==-1)return value;
            }
        }catch(IOException|SecurityException ignored){/* Try the other mount; never guess a default. */}
        return null;
    }
}
