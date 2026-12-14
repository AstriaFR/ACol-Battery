package cn.astriafr.acobattery.daemon;

import android.os.SystemClock;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/** The native recorder supervisor can revoke these exact votes without opening the database. */
final class ChargingForceLease {
    static final String FILE="charging-force.lease", LOCK="charging-force.lock";
    private static final String NO_CURRENT="- 0 0";
    private static final long CURRENT_DURATION_MS=15_000;
    private final File file;
    private final String boot;
    private final boolean watched;
    private String current;
    private String floatRecord="";
    private boolean coolDown,tracking,initialized;
    private long renewedAt;

    ChargingForceLease(File data,String boot,String currentOwner,String coolDownOwner){
        file=new File(data,FILE);
        this.boot=boot;
        watched=boot.length()==36&&"1".equals(System.getenv("ACO_CHARGING_WATCHDOG"));
        current=currentRecord(currentOwner);
        coolDown=ChargingCoolDown.readPreviousForce(coolDownOwner,boot)!=null;
    }

    boolean available(){return watched;}

    private String currentRecord(String owner){
        String[] parts=owner.split(":",-1);
        if(parts.length!=4||!Core.sameBoot(parts[0],boot)||
            !parts[1].matches("(?:UFCS|PPS|VOOC)_CURR"))return NO_CURRENT;
        Integer previous=BatteryService.integer(parts[2]),pending=BatteryService.integer(parts[3]);
        if(previous==null||pending==null||previous<0||pending<0||previous>15000||pending>15000||previous+pending==0)return NO_CURRENT;
        return parts[1]+" "+previous+" "+pending;
    }

    private static long deadline(String current,long now){
        return NO_CURRENT.equals(current)?Long.MAX_VALUE:now+CURRENT_DURATION_MS;
    }

    private void persist(String nextCurrent,boolean nextCoolDown,long now)throws IOException{
        if(!watched)return;
        if(nextCoolDown||!NO_CURRENT.equals(nextCurrent)||!floatRecord.isEmpty()){
            Owner.write(file,boot+" "+deadline(nextCurrent,now)+" "+(nextCoolDown?1:0)+" "+nextCurrent+floatRecord+"\n");
            tracking=true;
        }else if(tracking){
            Files.deleteIfExists(file.toPath());
            tracking=false;
        }
    }

    void recordFloat(OplusVotes.ForceState saved,int applied,int pending)throws IOException{
        if(!watched||!initialized)throw new IOException("充电接管监护尚未就绪。");
        String previous=floatRecord;
        floatRecord=saved==null?"":" "+(saved.active?1:0)+" "+saved.value+" "+applied+" "+pending;
        try{persist(current,coolDown,renewedAt);}
        catch(IOException|RuntimeException failure){floatRecord=previous;throw failure;}
    }

    void restoreJournal()throws IOException{
        if(initialized)return;
        long now=SystemClock.elapsedRealtime();
        persist(current,coolDown,now);
        renewedAt=now;
        initialized=true;
    }

    private void requireUnexpired(long now)throws IOException{
        if(now>=deadline(current,renewedAt))throw new IOException("充电加速监护已超时。");
    }

    void renew()throws IOException{
        if(!watched)throw new IOException("充电加速监护不可用。");
        long now=SystemClock.elapsedRealtime();
        requireUnexpired(now);
        if(!NO_CURRENT.equals(current)&&now!=renewedAt)persist(current,coolDown,now);
        renewedAt=now;
    }

    void record(String key,String value)throws IOException{
        boolean isCurrent=ChargingCurrentOverride.KEY.equals(key);
        String nextCurrent=isCurrent?currentRecord(value):current;
        boolean nextCoolDown=isCurrent?coolDown:ChargingCoolDown.readPreviousForce(value,boot)!=null;
        if(!initialized)throw new IOException("充电接管监护尚未就绪。");
        long now=renewedAt;
        if(isCurrent&&!NO_CURRENT.equals(nextCurrent)){
            now=SystemClock.elapsedRealtime();
            requireUnexpired(now);
        }
        persist(nextCurrent,nextCoolDown,now);
        renewedAt=now;
        current=nextCurrent;
        coolDown=nextCoolDown;
    }
}
