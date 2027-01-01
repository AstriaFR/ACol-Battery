package cn.astriafr.acobattery.daemon;

import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Supplier;

/** Shell temperature sampling and optional charging-session emulation. */
final class ShellTemperature {
    static final String KEY="shell_temperature_simulation_v1";
    static final String TARGET_KEY="shell_temperature_target_v1";
    static final int DEFAULT_TARGET=345;
    private static final long POLL_MS=15_000;
    private static final int BATTERY_OFFSET=10;
    private int target=DEFAULT_TARGET;
    private final Path root;
    private final File marker;
    private final String boot;
    private Path zone;
    private volatile boolean active;
    private boolean hot;
    private long nextCheck,nextDiscovery;

    ShellTemperature(Path root,File data,String boot){
        this.root=root;
        this.marker=new File(data,"shell-temperature.lease");
        this.boot=boot;
    }

    static boolean configuredEnabled(boolean acceleration,boolean starting,boolean available,boolean current){
        return acceleration&&(starting?available:current);
    }

    static int selectedTarget(boolean enabled,boolean charging,boolean advanced,boolean manual,int basicTarget,int advancedTarget){
        if(!enabled||!charging)return 0;
        return advanced?advancedTarget:manual?basicTarget:0;
    }

    static boolean restoreEnabled(boolean acceleration,boolean available,String saved){
        return acceleration&&available&&!"0".equals(saved);
    }

    // Temperatures used by charging control are in tenths of a degree.
    static boolean validTarget(int value){return value>=320&&value<=370;}

    static int parseTarget(String value){
        if(value==null||!value.matches("[0-9]{3}"))return -1;
        int parsed=Integer.parseInt(value);
        return validTarget(parsed)?parsed:-1;
    }

    int target(){return target;}
    void setTarget(int value){
        if(!validTarget(value))throw new IllegalArgumentException("壳温模拟温度超出范围。");
        target=value;
        nextCheck=0;
    }

    static final class Reading {
        static final Reading EMPTY=new Reading(null,null,null);
        final Integer control,curve,proc;
        private Reading(Integer control,Integer curve,Integer proc){
            this.control=control;this.curve=curve;this.proc=proc;
        }
    }

    static Integer readProc(){return parseProc(BatteryService.read("/proc/shell-temp"));}

    static Integer parseProc(String proc){
        // Horae returns the maximum of front, frame and back before thermal-zone emulation.
        Integer raw=BatteryService.integer(proc);
        if(raw==null||raw==0||raw==-1||raw< -40000||raw>125000)return null;
        return raw/100;
    }

    static Reading select(Integer proc,String logged,Supplier<Integer> thermalZone){
        if(proc!=null)return new Reading(proc,proc,proc);
        Integer vendor=BatteryService.chargingTemperature(logged);
        Integer sensor=thermalZone.get();
        if(vendor==null)return new Reading(sensor,sensor,null);
        // Preserve the driver log's precedence for protocol curves on the fallback path.
        return new Reading(sensor==null?vendor:Math.max(sensor,vendor),vendor,null);
    }

    /** Independent read-only observer with the same source selection for every consumer. */
    static final class Sampler {
        private final Path root;
        private Path shellSensor;
        private long nextShellSensorSearch;

        Sampler(Path root){this.root=root;}

        Reading read(long now,String logged){return read(now,logged,readProc());}

        Reading read(long now,String logged,Integer proc){
            return select(proc,logged,()->readShellZone(now));
        }

        private Integer readShellZone(long now){
            if(shellSensor==null&&now>=nextShellSensorSearch){
                nextShellSensorSearch=now+60_000;
                try(DirectoryStream<Path> zones=Files.newDirectoryStream(root,"thermal_zone*")){
                    for(Path zone:zones){
                        String type=BatteryService.read(zone.resolve("type").toString());
                        Path temp=zone.resolve("temp");
                        if(!Files.isReadable(temp))continue;
                        if("shell_back".equals(type)){
                            shellSensor=temp;
                            break;
                        }
                        if(shellSensor==null&&("shell".equals(type)||"skin".equals(type)||"skin-therm".equals(type)))
                            shellSensor=temp;
                    }
                }catch(IOException ignored){}
            }
            if(shellSensor==null)return null;
            Integer raw=BatteryService.integer(BatteryService.read(shellSensor.toString()));
            if(raw!=null&&raw>=-40000&&raw<=125000)return raw/100;
            shellSensor=null;
            return null;
        }
    }

    long deadline(){return nextCheck;}

    private boolean matches(Path dir){
        return dir!=null&&dir.getFileName().toString().matches("thermal_zone[0-9]{1,6}")
            &&"shell_back".equals(BatteryService.read(dir.resolve("type").toString()))
            &&Files.isWritable(dir.resolve("emul_temp"));
    }

    private Path find(){
        if(matches(zone))return zone;
        if(active())return null;
        try(DirectoryStream<Path> entries=Files.newDirectoryStream(root,"thermal_zone*")){
            for(Path dir:entries)if(matches(dir))return zone=dir;
        }catch(IOException|SecurityException ignored){}
        return null;
    }

    boolean active(){return active;}

    // Ownership starts before writing and survives a failed release. Show the indicator
    // only after a completed poll with an applied override.
    boolean applied(){return active&&nextCheck>0;}

    boolean available(long now){
        if(zone==null&&now<nextDiscovery)return false;
        if(find()!=null)return true;
        nextDiscovery=now+60_000;
        return false;
    }

    void update(long now,boolean eligible,Integer battery,Supplier<Integer> rawShell)throws IOException{
        if(battery!=null&&battery>=495)hot=true;
        else if(battery!=null&&battery<=475)hot=false;
        if(!eligible||hot||battery==null){
            release();
            return;
        }
        if(now<nextCheck)return;
        // The zone and battery_log.shell_temp can both reflect our own override.
        Integer proc=rawShell.get();
        boolean emulate=proc!=null?proc>=target:(active?battery>target-BATTERY_OFFSET:battery>=target+BATTERY_OFFSET);
        if(!emulate){
            release();
            nextCheck=now+POLL_MS;
            return;
        }
        Path dir=find();
        if(dir==null)throw new IOException("壳温模拟接口不可用。");
        String emulated=Integer.toString(target*100);
        // Always apply a changed target. Other services may clear the override between polls.
        if(!active||nextCheck==0||!emulated.equals(BatteryService.read(dir.resolve("temp").toString()))){
            nextCheck=0;
            if(!active){
                Owner.write(marker,boot+" "+dir.getFileName().toString().substring("thermal_zone".length())+"\n");
                active=true;
            }
            OplusVotes.write(dir.resolve("emul_temp"),emulated);
        }
        nextCheck=now+POLL_MS;
    }

    void release()throws IOException{
        nextCheck=0;
        if(!active)return;
        if(!matches(zone))throw new IOException("壳温模拟接口不可用。");
        OplusVotes.write(zone.resolve("emul_temp"),"0");
        Files.deleteIfExists(marker.toPath());
        active=false;
    }
}
