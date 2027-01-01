package cn.astriafr.acobattery.daemon;

import java.io.IOException;

import static cn.astriafr.acobattery.daemon.ChargingThermal.*;

final class AdvancedChargeSettings {
    static final AdvancedChargeSettings DEFAULTS=new AdvancedChargeSettings(DEFAULT_ADVANCED_TARGET,
        ShellTemperature.DEFAULT_TARGET,9000,6000);
    final int target,shell,original,thirdParty;

    private AdvancedChargeSettings(int target,int shell,int original,int thirdParty){
        this.target=target;
        this.shell=Math.max(shell,minShell());
        this.original=original;
        this.thirdParty=thirdParty;
    }

    int minShell(){return Math.max(320,target-130);}

    String encode(){return "v2:"+target+":"+shell+":"+original+":"+thirdParty;}

    boolean configured(){
        return target!=DEFAULTS.target||shell!=DEFAULTS.shell||original!=DEFAULTS.original||thirdParty!=DEFAULTS.thirdParty;
    }

    static AdvancedChargeSettings restore(String saved){
        if(!saved.startsWith("v2:"))
            return new AdvancedChargeSettings(restoreAdvancedTarget(BatteryService.integer(saved)),
                DEFAULTS.shell,DEFAULTS.original,DEFAULTS.thirdParty);
        String[] fields=saved.split(":",-1);
        if(fields.length!=5)return DEFAULTS;
        int t=parseAdvancedTarget(fields[1]),s=ShellTemperature.parseTarget(fields[2]);
        int o=parse("advancedOriginalMaxCurrent",fields[3]),p=parse("advancedThirdPartyMaxCurrent",fields[4]);
        return new AdvancedChargeSettings(t<0?DEFAULTS.target:t,s<0?DEFAULTS.shell:s,
            o<0?DEFAULTS.original:o,p<0?DEFAULTS.thirdParty:p);
    }

    static int parse(String key,String raw){
        if("advancedTarget".equals(key))return parseAdvancedTarget(raw);
        if("advancedShellTarget".equals(key))return ShellTemperature.parseTarget(raw);
        if(raw==null||!raw.matches("[1-9][0-9]{3,4}"))return -1;
        int value=Integer.parseInt(raw);
        if("advancedOriginalMaxCurrent".equals(key)&&value>=3000&&value<=15000&&value%100==0)return value;
        if("advancedThirdPartyMaxCurrent".equals(key)&&validThirdPartyMaxCurrent(value))return value;
        return -1;
    }

    AdvancedChargeSettings change(String key,String raw,boolean locked)throws IOException{
        int value=parse(key,raw);
        if(value<0)throw new IOException("进阶充电设置无效。");
        switch(key){
            case "advancedTarget":
                checkTargetChange(locked,target,value);
                return new AdvancedChargeSettings(value,shell,original,thirdParty);
            case "advancedShellTarget":
                if(value<minShell())throw new IOException("壳温模拟温度不能低于 "+minShell()/10+" ℃。");
                return new AdvancedChargeSettings(target,value,original,thirdParty);
            case "advancedOriginalMaxCurrent":
                return new AdvancedChargeSettings(target,shell,value,thirdParty);
            case "advancedThirdPartyMaxCurrent":
                return new AdvancedChargeSettings(target,shell,original,value);
            default:throw new IOException("进阶充电设置无效。");
        }
    }
}
