package cn.astriafr.acobattery.daemon;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import static cn.astriafr.acobattery.daemon.OplusVotes.ForceState;
import static cn.astriafr.acobattery.daemon.ChargingFloatVoltage.*;
import static cn.astriafr.acobattery.daemon.ChargingCurrentControl.Handoff.*;

public final class ChargingFloatVoltageTest {
    private static void check(boolean ok,String reason){
        if(!ok)throw new AssertionError(reason);
    }
    private static void cells(Path root,String name,int... values)throws IOException{
        ByteBuffer data=ByteBuffer.allocate(4*values.length);
        for(int v:values)data.putInt(v);
        Files.write(root.resolve("oplus_spec,"+name),data.array());
    }
    private static class Device implements Driver {
        final Path node;
        int tables,reads,writes;
        ForceState state=new ForceState(true,4540),saved;
        boolean badTable,failWrite;
        Device(Path node){this.node=node;}
        public int offset()throws IOException{
            tables++;
            if(badTable)throw new IOException("missing");
            return Table.offset(node,"test_cell",new ChargingTemperatureRegion.Layout(0,6,11));
        }
        public ForceState read(boolean preflight){reads++;return state;}
        public void journal(ForceState original,int applied,int pending){saved=original;}
        boolean failEnable;
        ForceState interleaved;
        public void write(ForceState expected,ForceState value)throws IOException{
            check(saved!=null,"write before journal");
            if(interleaved!=null){state=interleaved;interleaved=null;}
            if(!state.matches(expected))throw new IOException("changed vote");
            writes++;
            if(failEnable){failEnable=false;state=new ForceState(false,value.value);throw new IOException("enable failed");}
            state=value;
            if(failWrite){failWrite=false;throw new IOException("readback failed");}
        }
    }
    private static Map<String,String> charge(int temp){
        Map<String,String> log=new HashMap<>();
        log.put("prop_status","1");log.put("batt_temp",Integer.toString(temp));
        log.put("charge_type","2");log.put("wired_online","1");
        return log;
    }
    private static void run(Path root)throws Exception{
        Path driver=Files.createDirectories(root.resolve("driver"));
        Path node=Files.createDirectories(driver.resolve("other-soc-comm/of_node"));
        Files.write(node.resolve("compatible"),"oplus,common-charge\0".getBytes("US-ASCII"));
        check(Files.isSameFile(findNode(driver,root),node),"bound device");
        cells(node,"batt-them-thr",-100,0,50,120,160,350,450,530);
        check(warmBoundary(node,"other")==450,"warm boundary without FV tables");
        check(warmBoundary(node,"")==450,"common property without a battery type");
        Path warm=Files.createDirectory(node.resolve("warm_test"));
        check(warmBoundary(node,"warm_test")==null,"missing battery-specific limits");
        cells(warm,"batt-them-thr",-20,530,425,310,530);
        check(warmBoundary(node,"warm_test")==425,"rank distinct thresholds and retain half degrees");
        cells(warm,"batt-them-thr",420);
        check(warmBoundary(node,"warm_test")==null,"a single temperature is not a warm boundary");
        Files.write(warm.resolve("oplus_spec,batt-them-thr"),new byte[]{1,2});
        check(warmBoundary(node,"warm_test")==null,"truncated threshold");
        cells(warm,"batt-them-thr",410,Integer.MAX_VALUE);
        check(warmBoundary(node,"warm_test")==null,"invalid temperature");
        cells(node,"fv-mv",4510,4510,4510,4510,4510,4510,4485,4130,4130);
        cells(node,"hw-fv-inc-mv",0,18,18,18,18,18,18,18,0);
        Path dec=Files.createDirectory(node.resolve("factory_test"));
        cells(dec,"dec-vol-cc-full-thr",0,300,700);
        cells(dec,"dec-vol-fv-full-mv",10,20,200);
        check(factoryDecMv(node,"factory_test",0)==10&&factoryDecMv(node,"factory_test",300)==20
            &&factoryDecMv(node,"factory_test",700)==150,"select one active voltage and apply driver cap");
        cells(dec,"dec_step",5);
        check(factoryDecMv(node,"factory_test",350)==20,"step size must not hide the configured target");
        cells(node,"dec-vol-cc-full-thr",0,400,600,800,1000,1200);
        cells(node,"dec-vol-fv-full-mv",0,20,20,40,40,40);
        cells(node,"dec_step",20);
        check(factoryDecMv(node,"silicon_p_x24",544)==20,"RMX5010: 0 mV differs even though another stage uses zero");
        check(factoryDecMv(node,"silicon_p_x24",399)==0&&factoryDecMv(node,"silicon_p_x24",400)==20
            &&factoryDecMv(node,"silicon_p_x24",799)==20&&factoryDecMv(node,"silicon_p_x24",800)==40,
            "CC thresholds are inclusive");
        check(factoryDecMv(node,"silicon_p_x24",null)==null&&factoryDecMv(node,"silicon_p_x24",-1)==null
            &&factoryDecMv(node,"silicon_p_x24",5001)==null,"missing or invalid counter is unknown");
        check(factoryDecMv(node,"factory_test",0)==10,"battery-specific profile wins");
        cells(dec,"dec_step",0);
        cells(dec,"dec-vol-cc-thr",0,100,200);cells(dec,"dec-vol-fv-mv",0,1,2);
        check(factoryDecMv(node,"factory_test",544)==null,"possible lite precedence is unknown");
        Files.delete(dec.resolve("oplus_spec,dec-vol-fv-mv"));
        cells(dec,"dec-vol-fv-full-mv",10);
        check(factoryDecMv(node,"factory_test",544)==null,"mismatched table rows are unknown");
        cells(dec,"dec-vol-fv-full-mv",10,20,30);cells(dec,"dec-vol-cc-full-thr",300,0,700);
        check(factoryDecMv(node,"factory_test",544)==null,"invalid threshold order is unknown");
        check(factoryDecMv(node,"",544)==null,"missing battery identity is unknown");
        Table base=new Table(node,"other");
        check(java.util.Arrays.equals(base.fullChargeSummary(0),new int[]{4528,350,25}),
            "third-highest boundary and both hardware thresholds");
        Path silicon=Files.createDirectory(node.resolve("silicon"));
        cells(silicon,"batt-them-thr",-100,0,50,120,160,350,450,530);
        cells(silicon,"fv-mv",4500,4500,4500,4500,4500,4500,4475,4130,4130);
        cells(silicon,"hw-fv-inc-mv",0,18,18,18,18,18,18,18,0);
        check(java.util.Arrays.equals(new Table(node,"silicon").fullChargeSummary(20),new int[]{4498,350,25}),
            "subtract FV_DEC from both hardware thresholds");
        check(Table.normalRecommendation(node,"silicon")==4518,"recommendation excludes FV_DEC");
        check(Table.offset(node,"other",null)==25,"fallback uses factory targets only");
        check(Table.normalRecommendation(node,"other")==4528,"recommend factory FV plus hardware increment");
        Path alternate=Files.createDirectory(node.resolve("alternate"));
        cells(alternate,"fv-mv",4100,4100,4300,4400,4450,4475,4517,4480,4140,4140);
        check(Table.normalRecommendation(node,"alternate")==4532,"FV only, ten regions");
        cells(alternate,"hw-fv-inc-mv",0,0,10,10,10,10,13,10,0,0);
        check(Table.normalRecommendation(node,"alternate")==4530,"use model-specific hardware increment without decrement");
        cells(alternate,"fv-mv",4100,4100,4300,4400,4450,4481,4140,4140);
        check(Table.normalRecommendation(node,"alternate")==4496,"mismatched array uses stock plus 15");
        cells(alternate,"fv-mv",4100,4100,4300,4400,4450,0,4140,4140);
        check(Table.normalRecommendation(node,"alternate")==null,"no valid normal FV");
        Path specific=Files.createDirectory(node.resolve("test_cell"));
        cells(specific,"batt-them-thr",-100,0,50,120,160,350,450,530);
        cells(specific,"fv-mv",4100,4100,4400,4400,4490,4510,4485,4130,4130);
        check(Table.offset(node,"test_cell",null)==25,"no dependency on hardware increment or decrement");
        cells(alternate,"fv-mv",4000,4000,4100,4100,4300,4400,4530,4515,4480,4130,4130);
        check(Table.offset(node,"alternate",null)==15,"one step with a distinct NORMAL_MID column");
        check(Table.offset(node,"alternate",new ChargingTemperatureRegion.Layout(3,7,11))==35,
            "when all columns are present follow the named NORMAL, not a fixed index");
        cells(alternate,"fv-mv",4510,4510,4510,4510,4510,4510,4520,4130,4130);
        check(Table.offset(node,"alternate",null)==0,"no increase from inverted table");
        cells(alternate,"fv-mv",4510,4400);
        try{Table.offset(node,"alternate",null);throw new AssertionError("unknown layout");}
        catch(IOException expected){}
        Device device=new Device(node);
        ChargingFloatVoltage control=new ChargingFloatVoltage(device);
        control.observe(0,Collections.singletonMap("prop_status","2"),WARM);
        control.observe(1,charge(450),NORMAL);
        check(device.writes==0&&device.tables==0&&device.state.value==4540,"normal ignores high raw temperature");
        control.observe(10001,charge(315),WARM);
        check(control.owned()&&device.state.value==4515&&device.saved.value==4540,"manual FV minus one factory drop");
        control.observe(19999,charge(450),WARM);
        check(device.reads==1,"rate limited");
        control.observe(20001,charge(495),WARM);
        check(device.writes==1&&device.state.value==4515&&device.tables==1,"no cumulative or second drop");
        control.observe(30001,charge(400),NORMAL);
        check(!control.owned()&&device.state.value==4540,"restore on NORMAL");
        device.state=new ForceState(true,4480);
        control.observe(40001,charge(350),WARM);
        check(device.state.value==4455&&device.saved.value==4480,"offset even below previous ceiling");
        Map<String,String> full=charge(325);full.put("batt_full","1");
        control.observe(40002,full,WARM);
        check(!control.owned()&&device.state.matches(new ForceState(true,4480)),"restore original when full");
        device.state=new ForceState(false,4540);
        control.observe(40003,charge(325),WARM);
        check(!control.owned()&&device.saved==null&&!device.state.active,"leave stock control off");
        control.reset();
        device.state=new ForceState(true,4540);
        device.badTable=true;
        control.observe(50000,charge(325),WARM);control.observe(60000,charge(325),WARM);
        device.badTable=false;
        control.observe(70000,charge(325),WARM);
        check(device.tables==3&&!control.owned(),"stop after two failures");
        control.observe(70001,Collections.singletonMap("prop_status","3"),WARM);
        control.observe(70002,charge(325),WARM);
        check(control.owned(),"retry next charge");
        control.reset();
        device.failWrite=true;
        control.observe(91000,charge(325),WARM);
        check(!control.owned()&&device.state.matches(new ForceState(true,4540))&&device.saved==null,"partial write rolled back");
        control.reset();
        control.observe(100000,charge(325),WARM);
        device.state=new ForceState(true,4499);
        control.reset();
        check(device.state.value==4499,"do not overwrite other owners");
        device.state=new ForceState(true,4540);
        control.observe(110000,charge(325),WARM);
        int writes=device.writes;
        device.state=new ForceState(false,0);
        control.observe(119999,charge(325),WARM);
        check(device.writes==writes,"respect polling interval after driver reset");
        control.observe(120000,charge(325),WARM);
        check(device.state.matches(new ForceState(true,4515))&&device.writes==writes+1,"recover cleared force");
        control.reset();
        check(device.state.matches(new ForceState(true,4540)),"retain original across driver reset");
        control.observe(130000,charge(325),WARM);
        device.state=new ForceState(true,4499);
        control.observe(140000,charge(325),WARM);
        check(!control.owned()&&device.saved==null,"release changed vote in stable region");
        control.observe(150000,charge(325),WARM);
        check(!control.owned()&&device.state.value==4499,"leave external override until next session");
        control.reset();
        device.state=new ForceState(true,4540);
        control.observe(150001,charge(325),WARM);
        device.state=new ForceState(false,0);
        control.observe(150002,Collections.singletonMap("prop_status","2"),WARM);
        check(!control.owned()&&device.state.matches(new ForceState(true,4540)),"unplug immediately after clear");
        control.observe(150003,charge(325),WARM);
        device.state=new ForceState(false,0);
        device.failEnable=true;
        control.reset();
        check(control.owned()&&device.saved!=null,"partial manual restore must keep journal");
        control.reset();
        check(!control.owned()&&device.state.matches(new ForceState(true,4540)),"retry original manual restore");
        control.observe(150004,charge(325),WARM);
        device.state=new ForceState(false,0);
        device.interleaved=new ForceState(true,4499);
        control.reset();control.reset();
        check(!control.owned()&&device.state.matches(new ForceState(true,4499)),"preserve interleaved external vote");
        control.observe(150005,charge(325),WARM);
        device.state=new ForceState(false,4400);
        control.reset();
        check(!control.owned()&&device.state.matches(new ForceState(false,4400)),"preserve unrelated disabled value");
        control.observe(150006,charge(325),WARM);
        device.state=new ForceState(false,0);
        control.reset();
        check(!control.owned()&&device.state.matches(new ForceState(false,0)),"never reactivate a stock setting");
        cells(specific,"hw-fv-inc-mv",18);
        try{new Table(node,"test_cell");throw new AssertionError("short table accepted");}
        catch(IOException expected){}
    }
    public static void main(String[] args)throws Exception{
        Path root=Files.createTempDirectory("float-check-");
        try{run(root);}
        finally{
            try(java.util.stream.Stream<Path> paths=Files.walk(root)){
                for(Path path:paths.sorted(java.util.Comparator.reverseOrder()).toArray(Path[]::new))Files.delete(path);
            }
        }
        System.out.println("Charging FV: device tree, timed transitions, retries and rollback passed");
    }
}
