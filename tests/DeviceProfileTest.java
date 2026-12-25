package cn.astriafr.acobattery.daemon;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Objects;
import static cn.astriafr.acobattery.daemon.AdapterVoltage.Group.*;
import static cn.astriafr.acobattery.daemon.ChargingCurrentControl.*;
import static cn.astriafr.acobattery.daemon.ChargingTemperatureRegion.*;

/** Driver inputs use separate fixture directories. Optional module paths are read-only. */
public final class DeviceProfileTest {
    private static void check(boolean ok,String what){
        if(!ok)throw new AssertionError(what);
    }

    private static byte[] cell(int mv){
        return ByteBuffer.allocate(4).putInt(mv).array();
    }

    private static void range(AdapterVoltage r,int max,int defaultMv){
        check(r.max==max&&r.min==4400&&r.resolve(0)==defaultMv&&r.accepts(defaultMv)
            &&r.resolve(defaultMv)==defaultMv,"range and default "+max+" / "+defaultMv);
        for(int mv=max;mv>=4400;mv--)check(r.accepts(mv)&&r.resolve(mv)==mv,"valid step "+mv);
        check(!r.accepts(max+1)&&!r.accepts(4399),"invalid input");
        check(r.resolve(max+10)==max&&r.resolve(4399)==4400,"saved setting bounds");
        for(int saved=4380;saved<=max+10;saved++)check(r.accepts(r.resolve(saved)),"restored step "+saved);
    }

    private static void adapterGroups(){
        check(ChargingThermal.protocol(8)==OplusVotes.Node.PPS_CURR,"PPS control");
        check(ChargingThermal.protocol(15)==OplusVotes.Node.UFCS_CURR,"UFCS control");
        check(!Arrays.asList(ChargingCompatibility.PROTOCOLS).contains(OplusVotes.Node.VOOC_CURR),
            "never clear a manual VOOC vote on enable");
        for(int type=1;type<=16;type++){
            boolean vendor=type!=8&&type!=15;
            check((ChargingThermal.protocol(type)==null)==vendor,"protocol routing "+type);
            check(ChargingThermal.coolDownOnly(true,type)==vendor,"vendor current "+type);
            check(!ChargingThermal.coolDownOnly(false,type),"offline "+type);
        }
        for(Integer pending:new Integer[]{null,-1,0})
            check(ChargingThermal.protocol(pending)==null&&!ChargingThermal.coolDownOnly(true,pending),"pending negotiation");
        for(String flag:new String[]{null,"","0","1","2","3","4","5","bad"}){
            check(AdapterVoltage.group(8,flag).maxCurrent(9300,4600)==4600,"PPS current");
            check(AdapterVoltage.group(15,flag).maxCurrent(9300,4600)==("4".equals(flag)?9300:4600),"UFCS current");
            check(AdapterVoltage.group(8,flag)==THIRD_PARTY,"PPS");
            check(AdapterVoltage.group(14,flag)==UNKNOWN,"SVOOC has no current or voltage group");
            check(AdapterVoltage.group(15,flag)==("4".equals(flag)?ORIGINAL:THIRD_PARTY),"UFCS "+flag);
            check(AdapterVoltage.group(13,flag)==UNKNOWN&&AdapterVoltage.group(null,flag)==UNKNOWN,"other");
        }
    }

    private static void adapterLimits(Path tree)throws Exception{
        Path original=tree.resolve("oplus,ufcs_full_normal_sw_vbat");
        Path third=tree.resolve("oplus,ufcs_full_normal_sw_vbat_third");
        range(AdapterVoltage.read(tree,ORIGINAL),4570,4530);
        range(AdapterVoltage.read(tree,THIRD_PARTY),4500,4460);
        Files.write(original,cell(4570));
        Files.write(third,cell(4500));
        range(AdapterVoltage.read(tree,ORIGINAL),4590,4570);
        range(AdapterVoltage.read(tree,THIRD_PARTY),4520,4500);
        for(int mv:new int[]{4400,4405,4458,4459,4460,4461,4480,4510,4520,4528,4529,4530,4531,4549,4550,4551,4580,4599,4600,4601,4609,4610,4611,4800,9999}){
            byte[] data=cell(mv);
            Files.write(original,data);
            Files.write(third,data);
            if(mv<4530)range(AdapterVoltage.read(tree,ORIGINAL),4530,mv);
            else if(mv<=4610)range(AdapterVoltage.read(tree,ORIGINAL),Math.min(4610,mv+20),mv);
            else range(AdapterVoltage.read(tree,ORIGINAL),4610,4540);
            if(mv<4460)range(AdapterVoltage.read(tree,THIRD_PARTY),4460,mv);
            else if(mv<=4550)range(AdapterVoltage.read(tree,THIRD_PARTY),Math.min(4550,mv+20),mv);
            else range(AdapterVoltage.read(tree,THIRD_PARTY),4550,4470);
        }
        for(byte[] bad:new byte[][]{new byte[0],new byte[3],new byte[4],new byte[8],
                cell(4399),cell(-1)}){
            Files.write(original,bad);
            Files.write(third,bad);
            range(AdapterVoltage.read(tree,ORIGINAL),4570,4530);
            range(AdapterVoltage.read(tree,THIRD_PARTY),4500,4460);
            Files.write(original,cell(4555));
            range(AdapterVoltage.read(tree,ORIGINAL),4575,4555);
            range(AdapterVoltage.read(tree,THIRD_PARTY),4500,4460);
        }

        check(AdapterVoltage.restore(4570,ORIGINAL,true)==0&&AdapterVoltage.restore(4500,THIRD_PARTY,true)==0,"legacy defaults");
        check(AdapterVoltage.restore(4540,ORIGINAL,true)==4540&&AdapterVoltage.restore(4480,THIRD_PARTY,true)==4480,"manual migration");
        check(AdapterVoltage.restore(4557,ORIGINAL,false)==4557&&AdapterVoltage.restore(4493,THIRD_PARTY,false)==4493,"1 mV preferences persist");
        for(boolean legacy:new boolean[]{false,true}){
            check(AdapterVoltage.restore(4400,ORIGINAL,legacy)==4400,"original minimum persists");
            check(AdapterVoltage.restore(4400,THIRD_PARTY,legacy)==4400,"third-party minimum persists");
        }
    }

    private static void voltageThresholds(){
        for(int limit:new int[]{4400,4450,4500,4550,4570,4600,4610}){
            VoltageLimits early=new VoltageLimits(limit,Stage.PRIMARY),late=new VoltageLimits(limit,Stage.HIGH_SOC);
            check(early.halfRiseMv==limit-150&&early.rampEndMv==limit-100&&early.targetMv==limit-40
                &&early.rapidMv==limit-25,"primary offsets "+limit);
            check(late.halfRiseMv==limit-120&&late.rampEndMv==limit-80&&late.targetMv==limit-30
                &&late.rapidMv==limit-15,"late offsets "+limit);
            for(VoltageLimits v:new VoltageLimits[]{early,late}){
                check(v.limitMv==limit&&!v.atLimit(Double.NaN)&&!v.atLimit(limit-6)
                    &&v.atLimit(limit-5)&&v.atLimit(limit+1),"shared clamp boundary "+limit);
            }
        }
    }

    private static final String ENABLE="oplus_spec,support_uisoc_low_battery_control";
    private static final String VOLTAGE="oplus_spec,volt_of_fast_drop_soc_1";

    private static void expectFastDrop(Integer expected,String type,Path... roots){
        Integer actual=BatteryService.readFastDropSocVoltage(type,roots);
        if(!Objects.equals(expected,actual))throw new AssertionError(type+": expected "+expected+", got "+actual);
    }

    private static void fastDropVoltage(Path root)throws Exception{
        Path node=Files.createDirectory(root.resolve("comm"));
        Path other=root.resolve("missing");
        Files.write(node.resolve(VOLTAGE),cell(2900));
        expectFastDrop(null,"silicon_p_x24",node);
        Files.createFile(node.resolve(ENABLE));
        expectFastDrop(2900,"silicon_p_x24",other,node);
        expectFastDrop(2900,null,node);
        Path specific=Files.createDirectory(node.resolve("silicon_p_x23"));
        expectFastDrop(null,"silicon_p_x23",node);
        Files.createFile(specific.resolve(ENABLE));
        expectFastDrop(null,"silicon_p_x23",node);
        Path voltage=specific.resolve(VOLTAGE);
        Files.write(voltage,cell(3050));
        expectFastDrop(3050,"silicon_p_x23",node);
        expectFastDrop(2900,"./silicon_p_x23",node);
        for(byte[] invalid:new byte[][]{new byte[0],new byte[3],new byte[4],
            ByteBuffer.allocate(8).putInt(3050).array(),cell(-1)}){
            Files.write(voltage,invalid);
            expectFastDrop(null,"silicon_p_x23",node);
        }
    }

    private static byte[] fixture(int bias,int normal,int item){
        String names="\0comm_topic_item\0COMM_ITEM_TEMP_REGION\0oplus_temp_region\0TEMP_REGION_NORMAL\0TEMP_REGION_NORMAL_MID\0TEMP_REGION_MAX\0";
        ByteBuffer b=ByteBuffer.allocate(24+56+names.length()).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0x1eb9f).putInt(24).putInt(0).putInt(56).putInt(56).putInt(names.length());
        b.putInt(bias+names.indexOf("comm_topic_item")).putInt(6<<24|1).putInt(4);
        b.putInt(bias+names.indexOf("COMM_ITEM_TEMP_REGION")).putInt(item);
        b.putInt(bias+names.indexOf("oplus_temp_region")).putInt(6<<24|3).putInt(4);
        b.putInt(bias+names.indexOf("TEMP_REGION_NORMAL")).putInt(normal);
        b.putInt(bias+names.indexOf("TEMP_REGION_NORMAL_MID")).putInt(normal+2);
        b.putInt(bias+names.indexOf("TEMP_REGION_MAX")).putInt(normal+4);
        return b.put(names.getBytes(StandardCharsets.US_ASCII)).array();
    }

    private static void checkHandoff(Handoff policy,int temp,boolean expected){
        ChargingCurrentControl c=new ChargingCurrentControl();
        c.observe(0,temp,temp,4556,new VoltageLimits(4570,Stage.HIGH_SOC));
        Decision d=c.decide(0,430,8000,1900,true,false,Stage.HIGH_SOC,1900,true,policy,2);
        check(d.voltageHandoff==expected&&policy.bySoc(true,94,true,false)==expected
            &&policy.bySoc(true,90,true,true)==expected,"consistent live handoff "+policy);
    }

    private static void temperatureRegion(Path dir)throws Exception{
        for(int bias:new int[]{0,2495350})for(int normal:new int[]{4,5,6,7}){
            byte[] data=fixture(bias,normal,3);
            Layout layout=parse(data);
            check(layout!=null&&layout.item.equals("3")&&layout.normal==normal,"enum lookup");
            check(layout.policy(normal-1)==Handoff.NORMAL&&layout.policy(normal)==Handoff.NORMAL,"at/below normal");
            check(layout.policy(normal+1)==Handoff.WARM&&layout.policy(normal+3)==Handoff.WARM,"single higher policy");
            check(layout.policy(normal+4)==null&&layout.policy(-1)==null,"invalid values");
            check(parse(Arrays.copyOf(data,data.length-1))==null,"truncated BTF");
        }
        Path id=dir.resolve("item_id"),value=dir.resolve("data");
        ChargingTemperatureRegion region=new ChargingTemperatureRegion(dir,parse(fixture(17,5,3)));
        Files.writeString(id,"3\n");Files.writeString(value,"5\n");
        check("NORMAL".equals(region.currentLabel()),"literal live NORMAL enum");
        checkHandoff(region.policy(0,349),349,true);
        checkHandoff(region.policy(1000,350),350,true);
        checkHandoff(region.policy(2000,375),375,true);
        Files.writeString(value,"7");
        check("NORMAL_MID".equals(region.currentLabel()),"live NORMAL_MID enum is not translated");
        Files.writeString(value,"6");
        check("6".equals(region.currentLabel()),"unlabelled live region keeps numeric identity");
        check(region.policy(9999,349)==Handoff.NORMAL,"cooling reuses the cached normal region");
        checkHandoff(region.policy(10000,330),330,false);
        Files.writeString(id,"7");
        check(region.currentLabel()==null&&Files.readString(id).equals("7"),"other MMS item not exposed");
        check(region.policy(20000,349)==Handoff.NORMAL&&Files.readString(id).equals("7"),"other MMS item untouched");
        check(region.policy(20001,350)==Handoff.WARM,"original measured fallback");
        Files.writeString(id,"3");Files.writeString(value,"invalid");
        check(region.currentLabel()==null,"malformed region unavailable");
        check(region.policy(30000,349)==Handoff.NORMAL,"bad live value");
        Files.writeString(value,"8");
        check(region.policy(40000,315)==Handoff.WARM,"recover without unplug");
        Files.writeString(value,"5");
        region.reset();
        check(region.policy(40001,349)==Handoff.NORMAL,"new session refreshes immediately");
        check(region.policy(40002,400)==Handoff.NORMAL,"cached verified NORMAL takes precedence");
        Files.writeString(value,"4");
        check(region.policy(50001,350)==Handoff.NORMAL,"verified lower region takes precedence");
        check(region.policy(50002,349)==Handoff.NORMAL,"below 35 C in a lower region");
        check(new ChargingTemperatureRegion(dir,null).policy(0,349)==Handoff.NORMAL,"missing metadata");
    }

    public static void main(String[] args)throws Exception{
        adapterGroups();
        voltageThresholds();
        Path root=Files.createTempDirectory("acol-profile-");
        try{
            adapterLimits(Files.createDirectory(root.resolve("adapter")));
            fastDropVoltage(Files.createDirectory(root.resolve("battery")));
            temperatureRegion(Files.createDirectory(root.resolve("region")));
        }finally{
            try(var paths=Files.walk(root)){
                for(Path path:paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new))Files.delete(path);
            }
        }
        for(String module:args){
            Layout real=parse(moduleBtf(Path.of(module)));
            check(real!=null,"real driver enum lookup");
            System.out.println("Driver NORMAL="+real.normal+", MAX="+real.count+", MMS item="+real.item);
        }
        System.out.println("Device profiles: adapter limits, voltage thresholds, fast-drop SOC and temperature regions passed");
    }
}
