package cn.astriafr.acobattery.daemon;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static cn.astriafr.acobattery.daemon.OplusVotes.*;

final class AccelerationVotes {
    private static final Pattern MIN_CURRENT=Pattern.compile("^\\w+: effective=(\\S+) type=Min v=(-?\\d{1,9})[ \\t]*$",Pattern.MULTILINE);
    private static final Pattern OPEN_SWITCH=Pattern.compile("^\\w+: effective=\\S+ type=Set_any v=0[ \\t]*$",Pattern.MULTILINE);
    private static final Pattern OPEN_LIMIT_VOTE=Pattern.compile("^\\w+: effective=(?:none type=Min v=-22|\\S+ type=(?:Min|Max) v=0)[ \\t]*$",Pattern.MULTILINE);
    private static final Pattern COOL_DOWN_EFFECTIVE=Pattern.compile("^COOL_DOWN: effective=\\S+ type=(?:Min|Max) v=(\\d{1,9})[ \\t]*$",Pattern.MULTILINE);
    private static final Pattern USB_COOL_DOWN_LINE=Pattern.compile("^\\w+:[ \\t]*USB_VOTER\\b.*$",Pattern.MULTILINE);
    private static Boolean manualPauseWhileHot;
    private static Consumer<Boolean> savePauseOwner;

    private AccelerationVotes(){}

    static final class CurrentVotes {
        final int bcc,effective,protectedLimit;
        final String effectiveVoter,limitingVoter;
        final boolean forced;

        CurrentVotes(int bcc,int effective,String effectiveVoter,int protectedLimit,String limitingVoter){
            this.bcc=bcc;this.effective=effective;
            this.effectiveVoter=effectiveVoter;this.forced="DEBUG_FORCE_CLIENT".equals(effectiveVoter);
            this.protectedLimit=protectedLimit;this.limitingVoter=limitingVoter;
        }

        String limitStatus(int powerLimit,int cap){
            String source=cap==protectedLimit?limitingVoter:cap==powerLimit?"协商功率":"协议电流上限";
            return String.format(Locale.ROOT,"%.2f A · %s",cap/1000.0,source);
        }
    }

    static CurrentVotes readCurrentVotes(Node node)throws IOException {
        return readCurrentVotes(node,false);
    }

    static CurrentVotes readCurrentVotes(Node node,boolean replaceProtocolCurves)throws IOException {
        Path path=node.directory.resolve("status");
        if(Files.notExists(path))return null;
        return parseCurrentVotes(read(path),replaceProtocolCurves);
    }

    static CurrentVotes parseCurrentVotes(String status,boolean replaceProtocolCurves)throws IOException {
        Matcher effective=MIN_CURRENT.matcher(status);
        if(!effective.find())throw new IOException("协议电流投票读回不可用。");
        int bcc=0,protectedLimit=Integer.MAX_VALUE;
        String limitingVoter="";
        Matcher client=CURRENT_CLIENT.matcher(status);
        while(client.find()){
            if(!"1".equals(client.group(2)))continue;
            String name=client.group(1);
            int value=Integer.parseInt(client.group(3));
            if("DEBUG_FORCE_CLIENT".equals(name))continue;
            if(value<protectedLimit&&!overriddenCurrentVote(name,value,replaceProtocolCurves)){
                protectedLimit=value;
                limitingVoter=name;
            }
            if("BCC_VOTER".equals(name))bcc=value;
        }
        int current=Integer.parseInt(effective.group(2));
        return new CurrentVotes(bcc,current,effective.group(1),
            protectedLimit==Integer.MAX_VALUE?-1:protectedLimit,limitingVoter);
    }

    private static boolean overriddenCurrentVote(String name,int value,boolean replaceProtocolCurves){
        if(value<=0)return false;
        // These clients select stock current profiles. BCC is still tracked for ownership checks.
        if("BCC_VOTER".equals(name)||"STEP_VOTER".equals(name)||"LED_ON_VOTER".equals(name)||
            "DEEP_RATIO_LIMIT_VOTER".equals(name))return true;
        // The same temperature client can express protection in other temperature bands.
        return replaceProtocolCurves&&value>=ChargingCurrentControl.MIN_CURRENT&&
            ("BATT_TEMP_VOTER".equals(name)||"BATT_SOC_VOTER".equals(name));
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

    static boolean hasUsbCoolDownVote()throws IOException {
        String votes=read(Node.COOL_DOWN.directory.resolve("status"));
        Matcher effective=COOL_DOWN_EFFECTIVE.matcher(votes);
        if(!effective.find()||Integer.parseInt(effective.group(1))>Node.COOL_DOWN.maximum)
            throw new IOException("降温档位状态读回不可用。");
        Matcher usb=USB_COOL_DOWN_LINE.matcher(votes);
        while(usb.find()){
            Matcher client=CURRENT_CLIENT.matcher(usb.group());
            if(!client.matches()||!"USB_VOTER".equals(client.group(1)))throw new IOException("USB 降温投票读回不可用。");
            if("1".equals(client.group(2))&&Integer.parseInt(client.group(3))>0)return true;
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

    static synchronized boolean pauseForRenegotiation()throws IOException {
        if(!readSwitch(CHARGING_ENABLE)||Boolean.TRUE.equals(modeEnabled(Node.WIRED_CHARGE_SUSPEND))||
            Boolean.TRUE.equals(modeEnabled(Node.PLC)))return false;
        Long disabled=readEffectiveValue(Node.CHG_DISABLE);
        if(disabled!=null&&disabled>0)return false;
        setThermalPause(true);
        return true;
    }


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
