package cn.astriafr.acobattery.daemon;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import cn.astriafr.acobattery.daemon.ChargingCurrentControl.Handoff;
import static cn.astriafr.acobattery.daemon.OplusVotes.ForceState;
import static cn.astriafr.acobattery.daemon.OplusVotes.Node.FV_MAX;

/** Temporary FV_MAX ownership follows charging, independently of protocol current ownership. */
final class ChargingFloatVoltage {
    static final long INTERVAL=ChargingTemperatureRegion.INTERVAL;

    static final class Table {
        final int[] thresholds,fv,increase;

        private static int[] cells(Path directory,String name)throws IOException{
            ByteBuffer bytes=ByteBuffer.wrap(Files.readAllBytes(directory.resolve("oplus_spec,"+name)));
            if(bytes.remaining()==0||bytes.remaining()%4!=0)throw new IOException("Invalid "+name);
            int[] values=new int[bytes.remaining()/4];
            bytes.asIntBuffer().get(values);
            return values;
        }

        private static Path directory(Path node,String batteryType)throws IOException{
            if(!batteryType.matches("[a-zA-Z0-9_-]+"))throw new IOException("Unknown battery type");
            Path specific=node.resolve(batteryType);
            return Files.notExists(specific)?node:specific;
        }

        Table(Path node,String batteryType)throws IOException{
            Path directory=directory(node,batteryType);
            thresholds=cells(directory,"batt-them-thr");
            fv=cells(directory,"fv-mv");
            increase=cells(directory,"hw-fv-inc-mv");
            if(fv.length!=thresholds.length+1||fv.length!=increase.length)throw new IOException("Inconsistent FV tables");
            for(int i=0;i<thresholds.length;i++){
                if(thresholds[i]<-400||thresholds[i]>1250||i>0&&thresholds[i]<=thresholds[i-1])
                    throw new IOException("Invalid temperature regions");
            }
        }

        // These are compact device-tree columns, not the live MMS enum values.
        // Newer kernels can expand an older table by aliasing several enum entries.
        static int normalColumn(int columns){
            switch(columns){
                case 8:case 9:return 5;
                case 10:case 11:return 6;
                default:return -1;
            }
        }

        static int offset(Path node,String type,ChargingTemperatureRegion.Layout layout)throws IOException{
            int[] values=cells(directory(node,type),"fv-mv");
            int normal=layout!=null&&values.length==layout.count?layout.normal:normalColumn(values.length);
            if(normal<0||normal+1>=values.length)throw new IOException("Unknown FV layout");
            int base=values[normal],higher=values[normal+1];
            if(base<3500||base>4800||higher<3500||higher>4800)throw new IOException("Invalid factory FV");
            return Math.max(0,base-higher);
        }

        // The driver maps NORMAL to index 5 before V3P7.1 and 6 after adding LITTLE_COLD_HIGH.
        // Recommendations use the factory normal-region values, not the live FV_DEC or SPEC_VOTER.
        static Integer normalRecommendation(Path node,String type)throws IOException{
            Path directory=directory(node,type);
            int[] fv=cells(directory,"fv-mv");
            int normal=normalColumn(fv.length);
            if(normal<0)return null;
            int base=fv[normal];
            if(base<3500||base>4800)return null;
            try{
                int[] inc=cells(directory,"hw-fv-inc-mv");
                if(inc.length==fv.length&&inc[normal]>=0){
                    long mv=(long)base+inc[normal];
                    if(mv<=4800)return (int)mv;
                }
            }catch(IOException|SecurityException unavailable){/* Use the factory FV with the fallback increment. */}
            return base+15;
        }

        private int hardwareMv(int region,int dec)throws IOException{
            long base=(long)fv[region]-dec;
            long result=base+increase[region];
            if(dec<0||increase[region]<0||base<3500||result>4800)
                throw new IOException("Unconfirmed hardware FV");
            return (int)result;
        }

        int[] fullChargeSummary(int dec)throws IOException{
            int lower=normalColumn(fv.length);
            if(lower<0)return null;
            int normalMv=hardwareMv(lower,dec);
            int higherMv=hardwareMv(lower+1,dec);
            return higherMv<normalMv?new int[]{normalMv,thresholds[lower],normalMv-higherMv}:null;
        }

    }

    interface Driver {
        int offset()throws IOException;
        ForceState read(boolean preflight)throws IOException;
        void write(ForceState expected,ForceState state)throws IOException;
        void journal(ForceState original,int applied,int pending)throws IOException;
    }

    private static boolean compatible(Path node)throws IOException{
        if(!Files.isRegularFile(node.resolve("compatible")))return false;
        for(String name:OplusVotes.read(node.resolve("compatible")).split("\\x00"))
            if("oplus,common-charge".equals(name))return true;
        return false;
    }

    static Path findNode(Path driver,Path base)throws IOException{
        Path selected=null;
        if(Files.isDirectory(driver)){
            try(DirectoryStream<Path> entries=Files.newDirectoryStream(driver)){
                for(Path entry:entries){
                    Path node=entry.resolve("of_node");
                    if(!compatible(node))continue;
                    if(selected!=null)throw new IOException("Ambiguous charger nodes");
                    selected=node;
                }
            }
        }
        if(selected!=null)return selected;
        for(String path:new String[]{"soc/oplus,comm","oplus,comm"}){
            Path node=base.resolve(path);
            if(compatible(node))return node;
        }
        throw new IOException("No charger node");
    }

    private static Path deviceNode()throws IOException{
        return findNode(Paths.get("/sys/bus/platform/drivers/oplus_chg_comm"),
            Paths.get("/sys/firmware/devicetree/base"));
    }

    // Informational only. Reading the warm boundary does not require the two FV tables.
    static Integer warmBoundary(Path node,String type){
        try{
            Path directory=type==null||type.isEmpty()?node:Table.directory(node,type);
            int[] values=Table.cells(directory,"batt-them-thr");
            int highest=Integer.MIN_VALUE,second=Integer.MIN_VALUE;
            for(int value:values){
                if(value < -400||value > 1250)return null;
                if(value>highest){second=highest;highest=value;}
                else if(value<highest&&value>second)second=value;
            }
            return second==Integer.MIN_VALUE?null:second;
        }catch(IOException|SecurityException unavailable){return null;}
    }

    static Integer warmBoundary(String batteryType){
        try{return warmBoundary(deviceNode(),batteryType);}
        catch(IOException|SecurityException unavailable){return null;}
    }

    static int[] fullChargeSummary(String batteryType,int dec){
        if(batteryType==null||batteryType.isEmpty()||dec<0)return null;
        try{return new Table(deviceNode(),batteryType).fullChargeSummary(dec);}
        catch(IOException|SecurityException unavailable){return null;}
    }

    // Display only. Compare against the raw CC table target for this battery.
    // dec_step controls convergence to the target, not the target itself.
    static Integer factoryDecMv(Path node,String type,Integer cycles)throws IOException{
        if(type==null||type.isEmpty()||cycles==null||cycles<0||cycles>5000)return null;
        Path dir=Table.directory(node,type);
        // Lite takes precedence when configured. Unknown access must not be treated as absence.
        if(!Files.notExists(dir.resolve("oplus_spec,dec-vol-cc-thr"))&&
            !Files.notExists(dir.resolve("oplus_spec,dec-vol-fv-mv")))return null;
        int[] cc=Table.cells(dir,"dec-vol-cc-full-thr"),mv=Table.cells(dir,"dec-vol-fv-full-mv");
        if(cc.length!=mv.length||cc.length>6||cc[0]>cycles)return null;
        int stage=0;
        for(int i=0;i<cc.length;i++){
            if(cc[i]<0||mv[i]<0||(i>0&&cc[i]<=cc[i-1]))return null;
            if(cycles>=cc[i])stage=i;
        }
        return Math.min(mv[stage],150); // DEC_VOL_UPDATE_MAX
    }

    static Integer factoryDecMv(String batteryType){
        // QCOM FG uses the same counter for get_dec_cv_soh and get_batt_cc.
        // Do not substitute UI cycles, Android's cycle_count, dbg_cc or delta.
        Integer cc=BatteryService.integer(BatteryService.read(BatteryService.BAT+"battery_cc"));
        if(cc==null)return null;
        try{return factoryDecMv(deviceNode(),batteryType,cc);}
        catch(IOException|SecurityException unavailable){return null;}
    }

    static Integer recommendation(String batteryType){
        try{return Table.normalRecommendation(deviceNode(),batteryType);}
        catch(IOException|SecurityException unavailable){return null;}
    }

    ChargingFloatVoltage(ChargingForceLease lease,ChargingTemperatureRegion regions){
        this(new Driver(){
            public int offset()throws IOException{
                return Table.offset(deviceNode(),BatteryService.readBatteryType(),regions.layout());
            }
            public ForceState read(boolean preflight)throws IOException{return OplusVotes.forceState(FV_MAX,preflight);}
            public void write(ForceState expected,ForceState state)throws IOException{OplusVotes.writeForceState(FV_MAX,state,expected);}
            public void journal(ForceState original,int applied,int pending)throws IOException{
                lease.recordFloat(original,applied,pending);
            }
        });
    }

    private final Driver driver;
    private Integer offset;
    private ForceState original;
    private int applied,pending,failures;
    private long next;
    private boolean stopped,restoring;

    ChargingFloatVoltage(Driver driver){this.driver=driver;}
    boolean owned(){return original!=null;}

    void observe(long now,Map<String,String> log,Handoff policy){
        String status=log.get("prop_status");
        if(!"1".equals(status)&&!"2".equals(status)&&!"3".equals(status)&&!"4".equals(status)){
            String supply=BatteryService.read(BatteryService.PS+"battery/status");
            if("Charging".equals(supply))status="1";
            else if("Full".equals(supply))status="4";
            else if("Discharging".equals(supply))status="2";
            else if("Not charging".equals(supply))status="3";
        }
        boolean ended="1".equals(log.get("batt_full"))||"4".equals(status)||"2".equals(status)||"3".equals(status);
        if(ended){reset();return;}
        if(stopped||restoring){if(owned())restore();return;}
        if(!"1".equals(status)||policy!=Handoff.WARM){
            next=0;
            restore();
            return;
        }
        if(now<next)return;
        next=now+INTERVAL;
        try{
            applyOffset();
            failures=0;
        }catch(IOException|RuntimeException failure){
            // Do not leave a previous region's voltage in force while a reading is uncertain.
            if(pending!=0||++failures>=2)stopped=true;
            restore();
        }
    }

    private void applyOffset()throws IOException{
        ForceState before=driver.read(true);
        // Check the effective vote even in a stable region. A cleared force can
        // be reasserted, but another active value belongs to an external writer.
        if(owned()&&before.active&&before.value!=applied){
            stopped=true;
            restore();
            return;
        }
        // Subtract exactly one factory step from the original manual value,
        // even when the live region is several steps above NORMAL.
        ForceState saved=owned()?original:before;
        if(!saved.active)return;
        if(offset==null)offset=driver.offset();
        if(offset==0)return;
        int target=saved.value-offset;
        if(saved.value>4800||target<3500||target>=saved.value)throw new IOException("Invalid adjusted FV");
        if(owned()&&before.active&&applied==target)return;
        driver.journal(saved,applied,target);
        original=saved;
        pending=target;
        ForceState desired=new ForceState(true,target);
        if(!before.matches(desired))driver.write(before,desired);
        driver.journal(saved,target,0);
        applied=target;
        pending=0;
    }

    void reset(){
        restore();
        offset=null;failures=0;next=0;stopped=false;
    }

    private void restore(){
        if(!owned())return;
        restoring=true;
        try{
            ForceState current=driver.read(false);
            boolean ours=applied!=0&&current.value==applied||pending!=0&&current.value==pending;
            // A region mismatch can coincide with another writer taking over.
            // Do not reclaim its vote when the next temperature sample agrees.
            if(current.active&&!ours&&applied!=0)stopped=true;
            // A confirmed override may be reset to (off,0) between polls. Never infer
            // ownership from a pending first write or a different nonzero setting.
            boolean cleared=original.active&&applied!=0&&!current.active&&current.value==0&&
                (pending==0||pending==original.value);
            if(cleared&&pending==0){
                // Retain the restore target if writing its value succeeds but enabling fails.
                driver.journal(original,applied,original.value);
                pending=original.value;
            }
            if((ours||cleared)&&!current.matches(original))driver.write(current,original);
            driver.journal(null,0,0);
            original=null;applied=pending=0;restoring=false;
        }catch(IOException|RuntimeException retry){/* Keep ownership and retry only restoration. */}
    }
}
