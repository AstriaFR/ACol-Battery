package cn.astriafr.acobattery.daemon;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Objects;
import org.json.JSONObject;
import static cn.astriafr.acobattery.daemon.AdapterVoltage.Group.*;
import static cn.astriafr.acobattery.daemon.ChargingCurrentControl.*;
import static cn.astriafr.acobattery.daemon.ChargingTemperatureRegion.*;
import static cn.astriafr.acobattery.daemon.OplusVotes.Node.PPS_CURR;
import static cn.astriafr.acobattery.daemon.OplusVotes.Node.UFCS_CURR;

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
        check(ChargingThermal.protocol(14)==OplusVotes.Node.VOOC_CURR,"SVOOC current");
        check(Arrays.asList(ChargingCompatibility.PROTOCOLS).contains(OplusVotes.Node.VOOC_CURR),"probe SVOOC");
        for(int type=1;type<=16;type++){
            boolean vendor=type!=8&&type!=15&&type!=14;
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
            check(AdapterVoltage.group(14,flag)==ORIGINAL,"SVOOC uses original adapter settings");
            check(AdapterVoltage.group(15,flag)==("4".equals(flag)?ORIGINAL:THIRD_PARTY),"UFCS "+flag);
            check(AdapterVoltage.group(13,flag)==UNKNOWN&&AdapterVoltage.group(null,flag)==UNKNOWN,"other");
        }
    }

    private static void voocPhy(Path tree)throws Exception{
        Path dir=Files.createDirectories(tree.resolve("soc/oplus,vooc"));
        Files.writeString(dir.resolve("force_active"),"0");
        Files.writeString(dir.resolve("force_val"),"-22");
        JSONObject manual=new JSONObject();
        OplusVotes.describeForce(OplusVotes.Node.VOOC_CURR,dir,manual);
        check(!manual.optBoolean("forced",true)&&!manual.optBoolean("controlMissing"),"inactive VOOC can be edited");
        Path mode=dir.resolve("oplus,voocphy_support");
        check(!ChargingCompatibility.apVoocPhy(tree),"missing PHY");
        for(int value:new int[]{0,1,2,3,4,-1}){
            Files.write(mode,cell(value));
            check(ChargingCompatibility.apVoocPhy(tree.resolve("missing"),tree)==(value==2||value==3),"PHY "+value);
        }
        Files.write(mode,new byte[]{0,0,0,2,0});
        check(!ChargingCompatibility.apVoocPhy(tree),"malformed PHY");
        Files.write(mode,cell(3));
        Files.writeString(dir.resolve("status"),"disabled\0");
        check(!ChargingCompatibility.apVoocPhy(tree),"disabled PHY");
        Files.writeString(dir.resolve("status"),"okay\0");
        check(ChargingCompatibility.apVoocPhy(tree),"enabled AP");
    }

    private static void shellSimulation(Path root)throws Exception{
        for(boolean manual:new boolean[]{false,true}){
            check(ShellTemperature.selectedTarget(true,true,true,manual,351,340)==340,"advanced ignores basic switch");
            check(ShellTemperature.selectedTarget(true,true,false,manual,351,340)==(manual?351:0),"restore basic switch");
            check(ShellTemperature.selectedTarget(false,true,true,manual,351,340)==0,"master off");
            check(ShellTemperature.selectedTarget(true,false,true,manual,351,340)==0,"stop on disconnect");
        }
        check(ShellTemperature.configuredEnabled(true,true,true,false),"acceleration starts with simulation");
        check(!ShellTemperature.configuredEnabled(true,true,false,false),"unsupported auto-start stays off");
        check(!ShellTemperature.configuredEnabled(true,false,true,false),"unrelated changes preserve manual disable");
        check(ShellTemperature.configuredEnabled(true,false,false,true),"unrelated changes preserve manual enable");
        check(!ShellTemperature.configuredEnabled(false,false,true,true),"main switch disables simulation");
        check(ShellTemperature.restoreEnabled(true,true,""),"default on with acceleration and supported interface");
        check(ShellTemperature.restoreEnabled(true,true,"1"),"restore enabled");
        check(!ShellTemperature.restoreEnabled(true,true,"0"),"preserve manual disable on restart");
        check(!ShellTemperature.restoreEnabled(false,true,"1"),"main switch off");
        check(!ShellTemperature.restoreEnabled(true,false,"1"),"unsupported interface stays off");
        ShellTemperature shell=new ShellTemperature(root,root.toFile(),"test-boot");
        Path dir=Files.createDirectory(root.resolve("thermal_zone12"));
        Path emul=Files.writeString(dir.resolve("emul_temp"),"0");
        Path marker=root.resolve("shell-temperature.lease");
        Files.writeString(dir.resolve("type"),"skin");
        check(!shell.applied(),"indicator initially off");
        check(!shell.available(0),"do not emulate skin");
        Files.writeString(dir.resolve("type"),"shell_back");
        check(shell.available(60_000),"shell_back emulation present");
        check(shell.target()==345,"default emulation target");
        shell.setTarget(360);
        shell.update(0,true,410,()->ShellTemperature.parseProc("35999"));
        check(!shell.active()&&shell.deadline()==15000,"warm battery cannot override a cooler shell");
        check(!shell.applied(),"enabled below threshold");
        shell.update(14999,true,410,()->{throw new AssertionError("early poll");});
        shell.update(15000,true,320,()->ShellTemperature.parseProc("36000"));
        check(shell.active()&&Files.readString(emul).equals("36000")&&
            Files.readString(marker).trim().equals("test-boot 12"),"36 C shell with cool battery");
        check(shell.applied(),"override applied");
        Files.writeString(emul,"0");
        shell.update(29999,true,320,()->{throw new AssertionError("early rearm");});
        check(Files.readString(emul).equals("0")&&shell.deadline()==30000,"unchanged deadline");
        shell.update(30000,true,320,()->391);
        check(shell.active()&&Files.readString(emul).equals("36000"),"rearm after 15 s");
        Files.writeString(dir.resolve("temp"),"36000");
        shell.update(45000,true,410,()->359);
        check(!shell.active()&&Files.readString(emul).startsWith("0")&&!Files.exists(marker),"release below 36 C");
        shell.update(60000,true,369,()->null);
        check(!shell.active(),"battery fallback stays off below 37 C despite emulated zone");
        shell.update(75000,true,370,()->null);
        check(shell.active()&&Files.readString(emul).equals("36000"),"37 C battery triggers 36 C emulation");
        shell.update(75001,false,400,()->400);
        check(!shell.active()&&!shell.applied()&&shell.deadline()==0&&!Files.exists(marker),"stop before deadline");
        shell.update(75002,true,400,()->400);
        check(shell.active(),"immediate on restart");
        shell.update(75003,true,495,()->400);
        check(!shell.applied(),"thermal pause clears active indicator");
        shell.update(75004,true,476,()->400);
        check(!shell.active(),"hot hold");
        shell.update(75005,false,480,()->400);
        shell.update(75006,true,480,()->400);
        check(!shell.active(),"pause does not erase hot hold");
        shell.update(75007,true,475,()->400);
        check(shell.active(),"resume");
        shell.update(75008,true,null,()->400);
        check(!shell.active()&&!Files.exists(marker),"battery protection requires valid reading");
        shell.update(90000,true,370,()->null);
        shell.update(105000,true,351,()->null);
        check(shell.active(),"battery fallback holds above 35 C");
        shell.update(120000,true,350,()->null);
        check(!shell.active()&&!Files.exists(marker),"battery fallback releases at 35 C");
        shell.update(135000,true,360,()->null);
        check(!shell.active(),"no restart in battery hysteresis band");
        shell.update(150000,true,360,()->360);
        check(shell.active(),"valid shell reading overrides battery start threshold");
        shell.update(165000,true,360,()->null);
        check(shell.active(),"temporary loss of raw shell preserves active state in band");
        shell.update(180000,true,380,()->359);
        check(!shell.active(),"recovered shell reading overrides warm battery");
        check(shell.target()==360,"configured emulation target");
        for(String bad:new String[]{null,"","319","371","0320","35.5","NaN"})
            check(ShellTemperature.parseTarget(bad)<0,"reject invalid target "+bad);
        long now=180001;
        for(int value=320;value<=370;value++){
            int target=ShellTemperature.parseTarget(Integer.toString(value));
            check(target==value,"target precision");
            shell.setTarget(target);
            check(shell.deadline()==0,"immediate recheck on target edit");
            shell.update(now,true,400,()->target-1);
            check(!shell.active(),"below shell threshold");
            shell.update(now+=15000,true,300,()->target);
            check(shell.active()&&Files.readString(emul).equals(Integer.toString(target*100)),"shell target "+target);
            shell.update(now+=15000,true,target-10,()->null);
            check(!shell.active(),"release at battery offset");
            shell.update(now+=15000,true,target+9,()->null);
            check(!shell.active(),"below battery offset");
            shell.update(now+=15000,true,target+10,()->null);
            check(shell.active(),"start at battery offset");
            shell.update(now+=15000,true,target-9,()->null);
            check(shell.active(),"hold within hysteresis");
            shell.update(now+=15000,true,target-10,()->null);
            check(!shell.active(),"release at lower offset");
        }
        shell.update(now+=15000,true,340,()->380);
        shell.setTarget(335);
        shell.update(++now,true,340,()->380);
        check(Files.readString(emul).equals("33500"),"apply edited target immediately while active");
        shell.setTarget(360);
        shell.update(++now,true,400,()->350);
        check(!shell.active()&&!shell.applied()&&!Files.exists(marker),"release immediately after raising target");
        Files.delete(emul);
        Files.createDirectory(emul);
        try{shell.update(now+15000,true,400,()->380);throw new AssertionError("expected write failure");}
        catch(IOException expected){}
        check(shell.active()&&!shell.applied(),"pending cleanup after failed write must not light the indicator");
        Files.delete(emul);
        Files.writeString(emul,"0");
        shell.release();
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

    private static void writeCells(Path file,int... values)throws Exception{
        ByteBuffer bytes=ByteBuffer.allocate(values.length*4);
        for(int value:values)bytes.putInt(value);
        Files.write(file,bytes.array());
    }

    private static void protocolWarmBoundaries(Path soc)throws Exception{
        Path ufcs=Files.createDirectories(soc.resolve("oplus,ufcs_charge/ufcs_oplus_lcf_strategy")).resolve("oplus,temp_range");
        Path pps=Files.createDirectories(soc.resolve("oplus,pps_charge")).resolve("oplus,pps_charge_strategy_temp");
        writeCells(ufcs,0,50,120,160,210,380,440);
        check(ProtocolVoltageCurve.warmBoundary(soc,UFCS_CURR,"")==440,"UFCS LCF upper edge");
        check(ProtocolVoltageCurve.warmBoundary(soc,PPS_CURR,"")==null,"no PPS table");
        writeCells(pps,0,50,120,160,350,435,510);
        check(ProtocolVoltageCurve.warmBoundary(soc,PPS_CURR,"other")==435,"PPS warm entry, not hot limit");
        Path specific=Files.createDirectory(pps.getParent().resolve("silicon_test")).resolve(pps.getFileName());
        writeCells(specific,0,50,120,160,350,445,510);
        check(ProtocolVoltageCurve.warmBoundary(soc,PPS_CURR,"silicon_test")==445,"battery-specific PPS");
        Files.write(specific,new byte[]{1,2});
        check(ProtocolVoltageCurve.warmBoundary(soc,PPS_CURR,"silicon_test")==null,"truncated property");
        writeCells(ufcs,0,50,120,160,210,380,350);
        check(ProtocolVoltageCurve.warmBoundary(soc,UFCS_CURR,"")==null,"invalid order");
        writeCells(ufcs,420);
        check(ProtocolVoltageCurve.warmBoundary(soc,UFCS_CURR,"")==null,"missing ranges");
        writeCells(ufcs,0,380,Integer.MAX_VALUE);
        check(ProtocolVoltageCurve.warmBoundary(soc,UFCS_CURR,"")==null,"invalid temperature");
        java.util.Map<String,String> log=new java.util.HashMap<>();
        log.put("charge_type","8");log.put("wired_online","1");log.put("prop_status","1");
        check(ChargingThermal.ppsCharging(log),"active PPS");
        log.put("prop_status","3");
        check(!ChargingThermal.ppsCharging(log),"paused PPS");
        log.put("prop_status","1");log.put("wired_online","0");
        check(!ChargingThermal.ppsCharging(log),"stale PPS after unplug");
        log.put("wired_online","1");log.put("charge_type","15");
        check(!ChargingThermal.ppsCharging(log),"UFCS");
    }

    private static void ppsCurve(Path root)throws Exception{
        int none=Integer.MAX_VALUE;
        Path node=Files.createDirectory(root.resolve("silicon_test"));
        Files.writeString(node.resolve("oplus,curve_strategy_name"),"pps_ufcs_curve_v2\0");
        for(String name:new String[]{"third","oplus"}){
            Path dir=Files.createDirectories(node.resolve("pps_charge_"+name+"_strategy"));
            writeCells(dir.resolve("oplus,temp_range"),0,50,120,160,210,350,440,510);
            writeCells(dir.resolve("oplus,temp_type"),name.equals("third")?1:0);
            Path row=Files.createDirectories(dir.resolve("strategy_soc_range_high"));
            writeCells(row.resolve("strategy_temp_normal_low"),11000,4500,1000,1,0);
            writeCells(row.resolve("strategy_temp_normal_high"),11000,4430,5000,0,0,
                11000,4465,1500,0,0,11000,name.equals("third")?4475:4500,1000,1,0);
        }
        ProtocolVoltageCurve curve=new ProtocolVoltageCurve(root,PPS_CURR,"silicon_test");
        check(curve.ceiling("2",414,209)==none&&curve.ceiling("2",414,210)==4485,"PPS normal lower bound");
        check(curve.ceiling("2",414,349)==4485&&curve.ceiling("2",414,350)==4460,"PPS normal to high");
        check(curve.ceiling("2",300,439)==4460&&curve.ceiling("2",300,440)==none,"PPS shell upper bound");
        check(curve.ceiling("1",350,300)==4485&&curve.ceiling("1",209,410)==none,"PPS battery sensor");
        check(curve.ceiling("",300,300)==4485,"matching normal ceilings without adapter ID");
        check(curve.ceiling("2",400,null)==none&&curve.ceiling("",400,400)==none,"unconfirmed PPS inputs");
        check(new ProtocolVoltageCurve(root,PPS_CURR,"other").ceiling("2",400,410)==none,"wrong battery");
        Path last=node.resolve("pps_charge_third_strategy/strategy_soc_range_high/strategy_temp_normal_high");
        for(int[] bad:new int[][]{{},{11000,4475,1000,1},{11000,4475,1000,0,0},{11000,0,1000,1,0}}){
            writeCells(last,bad);
            ProtocolVoltageCurve partial=new ProtocolVoltageCurve(root,PPS_CURR,"silicon_test");
            check(partial.ceiling("2",400,410)==none&&partial.ceiling("2",400,300)==4485,"bad PPS high tail");
        }
        Files.writeString(node.resolve("oplus,curve_strategy_name"),"pps_ufcs_curve\0");
        writeCells(node.resolve("pps_charge_oplus_strategy/oplus,temp_range"),0,50,120,180,330,430,510);
        ProtocolVoltageCurve legacy=new ProtocolVoltageCurve(root,PPS_CURR,"silicon_test");
        check(legacy.ceiling("1",179,300)==none&&legacy.ceiling("1",180,300)==4485,"v1 normal lower bound");
        check(legacy.ceiling("1",329,300)==4485&&legacy.ceiling("1",430,300)==none,"v1 temperature bounds");
    }

    private static void ufcsCurve(Path root)throws Exception{
        int none=Integer.MAX_VALUE;
        Files.writeString(root.resolve("oplus,curve_strategy_name"),"pps_ufcs_curve_v2\0");
        for(String name:new String[]{"third","oplus"}){
            Path dir=Files.createDirectories(root.resolve("ufcs_charge_"+name+"_strategy"));
            writeCells(dir.resolve("oplus,temp_range"),0,50,120,160,210,350,440,510);
            writeCells(dir.resolve("oplus,temp_type"),1);
            for(String band:new String[]{"min","high"}){
                Path row=Files.createDirectory(dir.resolve("strategy_soc_range_"+band));
                int tail=name.equals("oplus")?4570:band.equals("min")?4500:4475;
                writeCells(row.resolve("strategy_temp_normal_low"),11000,4450,2000,0,0,
                    11000,name.equals("oplus")?4570:band.equals("min")?4520:4500,1400,1,0);
                writeCells(row.resolve("strategy_temp_normal_high"),11000,tail,2400,1,0);
            }
        }
        ProtocolVoltageCurve curve=new ProtocolVoltageCurve(root,UFCS_CURR,"silicon_test");
        check(curve.ceiling("4",300,350)==4555&&curve.ceiling("3",300,439)==4460,"UFCS always uses high SOC row");
        check(curve.ceiling("3",400,349)==4485&&curve.ceiling("4",400,210)==4555,"UFCS normal tails");
        check(curve.ceiling("3",400,209)==none&&curve.ceiling("4",400,440)==none,"missing UFCS regions");
        check(curve.ceiling("",400,300)==none&&curve.ceiling("3",400,null)==none,"unconfirmed UFCS normal inputs");
        check(curve.ceiling("",400,410)==none&&curve.ceiling("2",400,410)==none,"ambiguous UFCS profile");
        int cap=curve.ceiling("4",400,410);
        check(new VoltageLimits(4570,Stage.HIGH_SOC,false,cap).targetMv==4540,"UFCS keeps lower target");
        check(new VoltageLimits(4610,Stage.HIGH_SOC,false,cap).targetMv==4555,"UFCS caps higher target");
        Files.delete(root.resolve("ufcs_charge_third_strategy/strategy_soc_range_high/strategy_temp_normal_high"));
        Files.delete(root.resolve("ufcs_charge_oplus_strategy/strategy_soc_range_high/strategy_temp_normal_low"));
        ProtocolVoltageCurve partial=new ProtocolVoltageCurve(root,UFCS_CURR,"silicon_test");
        check(partial.ceiling("4",400,410)==4555&&partial.ceiling("3",400,410)==none,"missing UFCS third row");
        check(partial.ceiling("4",400,300)==none&&partial.ceiling("3",400,300)==4485,"independent UFCS normal fallback");
    }

    private static void allCurveRegions(Path root)throws Exception{
        Path dir=Files.createDirectories(root.resolve("pps_charge_third_strategy"));
        Path row=Files.createDirectory(dir.resolve("strategy_soc_range_high"));
        String[] names={"little_cold","cool","little_cool","little_cool_high","normal_low","normal_high","warm"};
        int[] tails={4150,4400,4420,4450,4500,4475,4130};
        for(int i=0;i<names.length;i++)
            writeCells(row.resolve("strategy_temp_"+names[i]),11000,tails[i],1000,1,0);
        for(boolean v2:new boolean[]{false,true}){
            Files.writeString(root.resolve("oplus,curve_strategy_name"),v2?"pps_ufcs_curve_v2":"pps_ufcs_curve");
            int[] edges=v2?new int[]{0,50,120,160,210,350,440,510}:new int[]{0,50,120,180,330,430,500};
            int[] expected=v2?new int[]{4135,4385,4405,4435,4485,4460,4115}:new int[]{4135,4385,4405,4485,4460,4115};
            writeCells(dir.resolve("oplus,temp_range"),edges);
            ProtocolVoltageCurve curve=new ProtocolVoltageCurve(root,PPS_CURR,null);
            for(int i=0;i<expected.length;i++){
                check(curve.ceiling("2",300,edges[i])==expected[i]&&curve.ceiling("2",300,edges[i+1]-1)==expected[i],
                    "temperature bounds v2="+v2+" region="+i);
            }
            check(curve.ceiling("2",300,-1)==Integer.MAX_VALUE&&
                curve.ceiling("2",300,edges[expected.length])==Integer.MAX_VALUE,"outside curve");
            for(boolean stable:new boolean[]{false,true}){
                ChargingCurrentControl c=new ChargingCurrentControl();
                c.setStableMode(stable);
                int shell=edges[expected.length-1];
                VoltageLimits limits=new VoltageLimits(4510,Stage.PRIMARY,false,curve.ceiling("2",300,shell));
                check(c.observe(0,300,shell,4200,limits,true).targetMv==4115&&c.voltageNeedsReduction(),
                    "warm cap below ramp threshold, stable="+stable);
            }
        }
    }

    private static void currentSources(Path root)throws Exception{
        JSONObject nodes=new JSONObject();
        for(String key:new String[]{"WIRED_ICL","WIRED_FCC","PPS_CURR","UFCS_CURR","VOOC_CURR"})
            nodes.put(key,new JSONObject());
        Path pps=Files.createDirectory(root.resolve("PPS_CURR")).resolve("status");
        Files.writeString(pps,"PPS_CURR: MAX_VOTER: en=1 v=5000\nPPS_CURR: effective=COOL_DOWN_VOTER type=Min v=3000");
        JSONObject limit=nodes.getJSONObject("PPS_CURR");
        OplusVotes.describeVote(pps,limit);
        check(limit.getInt("effective")==3000&&"COOL_DOWN_VOTER".equals(limit.getString("source")),"effective voter");
        for(String row:new String[]{"PPS_DISABLE: effective=CP_OFFLINE_VOTER type=Set_any v=0",
                "PPS_NOT_ALLOW: effective=none type=Min v=-22","WIRED_CHARGE_SUSPEND: effective=PPS_VOTER type=Set_any v=1",
                "VOOC_DISABLE: effective=USER_VOTER type=Set_any v=1","WIRED_CHARGING_DISABLE: unreadable"}){
            Path dir=Files.createDirectory(root.resolve(row.substring(0,row.indexOf(':'))));
            Files.writeString(dir.resolve("status"),row);
        }
        nodes.put("UFCS_DISABLE",new JSONObject().put("source","DEBUG_FORCE_CLIENT").put("effective",1));
        OplusVotes.currentBlocks(nodes,root);
        check(!limit.has("disabledBy")&&!nodes.getJSONObject("WIRED_FCC").has("disabledBy"),"inactive or unknown gates");
        check(nodes.getJSONObject("UFCS_CURR").getString("disabledBy").contains("DEBUG_FORCE_CLIENT"),"forced UFCS disable");
        check(nodes.getJSONObject("WIRED_ICL").getString("disabledBy").contains("PPS_VOTER"),"wired input suspended");
        check(nodes.getJSONObject("VOOC_CURR").getString("disabledBy").contains("USER_VOTER"),"VOOC disable");
        Files.writeString(root.resolve("PPS_NOT_ALLOW/status"),"PPS_NOT_ALLOW: effective=USER_VOTER type=Min v=1");
        OplusVotes.currentBlocks(new JSONObject().put("PPS_CURR",limit),root);
        check(limit.getString("disabledBy").contains("PPS_NOT_ALLOW")&&limit.getInt("effective")==3000,"block preserves raw vote");

        // RMX5010, unplugged after PPS exited. The full-charge vote remains until renegotiation.
        Files.writeString(pps,"PPS_CURR: effective=LIMIT_FCL_VOTER type=Min v=1000");
        Path disable=root.resolve("PPS_DISABLE/status");
        String full="PPS_DISABLE: CHG_FULL_VOTER: en=1 v=1\nPPS_DISABLE: effective=CHG_FULL_VOTER type=Set_any v=1";
        Files.writeString(disable,full+"\nPPS_DISABLE: USER_VOTER: en=0 v=1");
        Files.writeString(root.resolve("PPS_NOT_ALLOW/status"),"PPS_NOT_ALLOW: effective=none type=Min v=-22");
        JSONObject idle=new JSONObject();
        OplusVotes.describeVote(pps,idle);
        JSONObject snapshot=new JSONObject().put("PPS_CURR",idle).put("UFCS_CURR",new JSONObject())
            .put("UFCS_DISABLE",new JSONObject().put("effective",1).put("source","CHG_FULL_VOTER"));
        OplusVotes.currentBlocks(snapshot,root);
        check(!idle.has("disabledBy")&&idle.getInt("effective")==1000&&"LIMIT_FCL_VOTER".equals(idle.getString("source"))
            &&"CHG_FULL_VOTER".equals(idle.getString("fullVote")),"PPS full vote preserves current limit");
        check(!snapshot.getJSONObject("UFCS_CURR").has("disabledBy"),"UFCS full is not manual disable");
        Files.writeString(disable,full+"\nPPS_DISABLE: USER_VOTER: en=1 v=1");
        OplusVotes.currentBlocks(snapshot,root);
        check(idle.getString("disabledBy").contains("USER_VOTER"),"simultaneous non-full block still shown");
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
        check(d.voltageHandoff==expected&&policy.bySoc(true,95,true,false)==expected
            &&policy.bySoc(true,92,true,true)==expected,"consistent live handoff "+policy);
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
        Layout zones=region.layout();
        zones.voocItem=14;zones.voocWarm=8;zones.ppsWarm=7;zones.ufcsWarm=8;
        zones.ppsStatus=16;zones.ufcsStatus=17;
        Path vooc=Files.createDirectories(dir.resolveSibling("vooc"));
        Files.writeString(vooc.resolve("data"),"8");
        Files.writeString(vooc.resolve("item_id"),"9");
        check(!region.voocWarm(),"wrong VOOC selector");
        Files.writeString(vooc.resolve("item_id"),"14");
        check(region.voocWarm(),"exact VOOC warm enum");
        String pps="OPLUS_CHG[PPS]: pps_temp_cur_range = 7, pps_fastchg_batt_temp_status = 16";
        String ufcs="OPLUS_CHG[UFCS]: the ret: 3000, the temp =441, status = 17";
        String svooc="OPLUS_CHG[VOOC]: vooc_temp_cur_range[8] fastchg_batt_temp_status[15]";
        check("PPS".equals(ChargeWarmEvents.reported(pps,zones,8,0)),"PPS range");
        check(ChargeWarmEvents.reported(pps,zones,15,0)==null&&ChargeWarmEvents.reported(pps,null,8,0)==null,"unverified protocol");
        check("UFCS".equals(ChargeWarmEvents.reported(ufcs,zones,2,15)),"UFCS before fallback");
        check("SVOOC".equals(ChargeWarmEvents.reported(svooc,zones,14,0))&&
            "VOOC".equals(ChargeWarmEvents.reported(svooc,zones,13,0)),"VOOC source");
        check("全局".equals(ChargeWarmEvents.reported("OPLUS_CHG[CHG_COMM]: temp region = warm",null,0,0)),"exact common");
        check("HOT".equals(ChargeWarmEvents.reported("OPLUS_CHG[CHG_COMM]: temp region = hot",null,0,0)),"exact global HOT");
        check(ChargeWarmEvents.reported("OPLUS_CHG[CHG_COMM]: temp region = hot-high",null,0,0)==null,"no inferred HOT");
        check(ChargeWarmEvents.reported("OPLUS_CHG[CHG_COMM]: temp region = normal-high",zones,0,0)==null,"not global warm");
        check(ChargeWarmEvents.reported("OPLUS_CHG[PPS]: pps_temp_cur_range = 8",zones,8,0)==null,"no hardcoded enum");
        check(ChargeWarmEvents.reported("OPLUS_CHG[PPS]: allow pps charging, cur_temp_range=7, full_temp_range=7",zones,8,0)==null,"ignore historical range");
        var events=new ChargeEvents();
        var monitor=new ChargeWarmEvents();
        var r=new Core.Reading();r.temp=43.7;r.elapsed=3000;
        monitor.mark("全局",r,events);monitor.mark("全局",r,events);
        r.temp=44.1;r.elapsed=6000;monitor.mark("PPS",r,events);
        var marks=events.drain();
        check(marks.size()==2&&marks.get(0).battery==437&&marks.get(1).battery==441&&marks.get(1).at==6000,"separate WARM observations");
        monitor.clear();monitor.mark("PPS",r,events);
        check(events.drain().size()==1,"new charge rearms WARM");
    }

    public static void main(String[] args)throws Exception{
        adapterGroups();
        voltageThresholds();
        Path root=Files.createTempDirectory("acol-profile-");
        try{
            shellSimulation(Files.createDirectory(root.resolve("thermal")));
            voocPhy(Files.createDirectory(root.resolve("vooc")));
            adapterLimits(Files.createDirectory(root.resolve("adapter")));
            protocolWarmBoundaries(Files.createDirectory(root.resolve("warm")));
            ppsCurve(Files.createDirectory(root.resolve("pps")));
            ufcsCurve(Files.createDirectory(root.resolve("ufcs")));
            allCurveRegions(Files.createDirectory(root.resolve("all-regions")));
            currentSources(Files.createDirectory(root.resolve("current-sources")));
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
            System.out.println("WARM ranges PPS="+real.ppsWarm+", UFCS="+real.ufcsWarm+", VOOC="+real.voocWarm+
                ", status PPS="+real.ppsStatus+", UFCS="+real.ufcsStatus+", VOOC item="+real.voocItem);
        }
        System.out.println("Device profiles: adapter limits, voltage thresholds, fast-drop SOC and temperature regions passed");
    }
}
