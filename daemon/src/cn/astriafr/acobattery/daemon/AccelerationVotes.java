package cn.astriafr.acobattery.daemon;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static cn.astriafr.acobattery.daemon.OplusVotes.*;

final class AccelerationVotes {
    private static final Pattern MIN_CURRENT=Pattern.compile("^\\w+: effective=(\\S+) type=Min v=(-?\\d{1,9})[ \\t]*$",Pattern.MULTILINE);
    private static final Pattern OPEN_SWITCH=Pattern.compile("^\\w+: effective=\\S+ type=Set_any v=0[ \\t]*$",Pattern.MULTILINE);
    private static final Pattern OPEN_LIMIT_VOTE=Pattern.compile("^\\w+: effective=(?:none type=Min v=-22|\\S+ type=(?:Min|Max) v=0)[ \\t]*$",Pattern.MULTILINE);
    private static Boolean manualPauseWhileHot;
    private static Consumer<Boolean> savePauseOwner;

    private AccelerationVotes(){}

    static final class CurrentVotes {
        final int bcc,effective;
        final String effectiveVoter;
        final boolean forced;

        CurrentVotes(int bcc,int effective,String effectiveVoter){
            this.bcc=bcc;this.effective=effective;
            this.effectiveVoter=effectiveVoter;this.forced="DEBUG_FORCE_CLIENT".equals(effectiveVoter);
        }

        boolean permitsControl(boolean previousOverride){
            // An empty Min vote is valid for initial negotiation only. Never
            // round a real driver restriction up to the controller's 1 A floor.
            // Only our verified low cold-start vote is allowed below 1 A.
            return effective>=ChargingCurrentControl.MIN_CURRENT||
                previousOverride&&forced&&effective>=ChargingCurrentControl.HIGH_SOC_START_CURRENT||
                !previousOverride&&effective==-22&&"none".equals(effectiveVoter);
        }
    }

    static CurrentVotes readCurrentVotes(Node node)throws IOException {
        Path path=node.directory.resolve("status");
        if(Files.notExists(path))return null;
        return parseCurrentVotes(read(path));
    }

    static CurrentVotes parseCurrentVotes(String status)throws IOException {
        Matcher effective=MIN_CURRENT.matcher(status);
        if(!effective.find())throw new IOException("协议电流投票读回不可用。");
        int bcc=0;
        Matcher client=CURRENT_CLIENT.matcher(status);
        while(client.find()){
            if(!"1".equals(client.group(2)))continue;
            if("BCC_VOTER".equals(client.group(1)))bcc=Integer.parseInt(client.group(3));
        }
        int current=Integer.parseInt(effective.group(2));
        return new CurrentVotes(bcc,current,effective.group(1));
    }

    static boolean protocolAllowsCharging(Node node)throws IOException {
        Path disable=ChargingCompatibility.protocolVote(node,"_DISABLE").resolve("status");
        Path notAllow=ChargingCompatibility.protocolVote(node,"_NOT_ALLOW").resolve("status");
        return isOpen(Node.CHG_DISABLE.directory.resolve("status"),false)&&isOpen(disable,false)&&
            (Files.notExists(notAllow)||isOpen(notAllow,true));
    }

    private static boolean isOpen(Path status,boolean allowLimitVote)throws IOException {
        if(Files.notExists(status))return false;
        String votes=read(status);
        // PPS and UFCS use VOTE_MIN for NOT_ALLOW and treat its empty -EINVAL result as allowed.
        return OPEN_SWITCH.matcher(votes).find()||allowLimitVote&&OPEN_LIMIT_VOTE.matcher(votes).find();
    }

    static boolean hasUsbCoolDownVote(){
        Path status=Node.COOL_DOWN.directory.resolve("status");
        if(!Files.isReadable(status))return false;
        try{return hasUsbCoolDownVote(read(status));}
        catch(IOException unreadable){return false;}
    }

    static boolean hasUsbCoolDownVote(String votes){
        Matcher client=CURRENT_CLIENT.matcher(votes);
        while(client.find()){
            if("USB_VOTER".equals(client.group(1))&&"1".equals(client.group(2))&&Integer.parseInt(client.group(3))>0)return true;
        }
        return false;
    }

    static boolean thermalPauseAvailable(){return Files.isReadable(CHARGING_ENABLE)&&Files.isWritable(CHARGING_ENABLE);}

    static void clearLegacyThermalCurrent()throws IOException {
        write(BCC_CURRENT,"0");
    }

    static synchronized void loadThermalPause(Boolean saved,Consumer<Boolean> save){
        manualPauseWhileHot=saved;savePauseOwner=save;
        OplusVotes.pauseOverride=new OplusVotes.PauseOverride(){
            @Override public Boolean manualPause(){return manualPauseWhileHot;}
            @Override public void remember(boolean paused)throws IOException{rememberThermalPause(paused);}
        };
    }

    static synchronized boolean thermalPauseOwned(){return manualPauseWhileHot!=null;}

    private static void rememberThermalPause(Boolean manual)throws IOException {
        try{savePauseOwner.accept(manual);}
        catch(RuntimeException failure){throw new IOException("温控暂停状态保存失败。",failure);}
        manualPauseWhileHot=manual;
    }

    static synchronized void setThermalPause(boolean pause)throws IOException {
        if(pause){
            boolean enabled=readSwitch(CHARGING_ENABLE);
            if(manualPauseWhileHot==null)rememberThermalPause(!enabled);
            if(enabled)writePhysicalPause(true);
            Long effective=readEffectiveValue(Node.CHG_DISABLE);
            if(effective!=null&&effective==0)throw new IOException("暂停充电投票未生效。");
        }else if(manualPauseWhileHot!=null){
            if(!manualPauseWhileHot&&!readSwitch(CHARGING_ENABLE))writePhysicalPause(false);
            rememberThermalPause(null);
        }
    }

}
