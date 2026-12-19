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
        int spec=4490,dec=20,tables,reads,writes;
        ForceState state=new ForceState(true,4540),saved;
        boolean badTable,badSpec,failWrite;
        Device(Path node){this.node=node;}
        public Table table()throws IOException{
            tables++;
            if(badTable)throw new IOException("missing");
            return new Table(node,"test_cell");
        }
        public int decrement(){return dec;}
        public int spec()throws IOException{
            reads++;
            if(badSpec)throw new IOException("missing SPEC_VOTER");
            return spec;
        }
        public ForceState read(boolean preflight){return state;}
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
    private static void checkRegionLag(Path node)throws Exception{
        // Use the device's base table before creating the test_cell override.
        Device device=new Device(node);
        device.state=new ForceState(true,4528);
        device.dec=0;device.spec=4510;
        ChargingFloatVoltage control=new ChargingFloatVoltage(device);
        control.observe(0,charge(344));
        check(!control.owned()&&device.saved==null&&device.writes==0,"leave matching manual FV alone");
        control.observe(10000,charge(351));
        control.observe(20000,charge(354));
        check(device.writes==0,"no new higher vote during delayed transition");
        device.spec=4485;
        control.observe(30000,charge(365));
        check(control.owned()&&device.state.value==4503&&device.tables==1,"recover after 2 delayed polls");
        control.observe(40000,charge(349));
        control.observe(50000,charge(345));
        check(control.owned()&&device.state.value==4503&&device.writes==1,"retain lower vote during cooling hysteresis");
        device.spec=4510;
        control.observe(60000,charge(334));
        check(!control.owned()&&device.saved==null&&device.state.value==4528,"release clamp after cooling");
        device.spec=4485;
        control.observe(70000,charge(349));
        check(control.owned()&&device.state.value==4503,"driver reaches lower target before battery threshold");
        device.badSpec=true;
        control.observe(80000,charge(365));
        check(!control.owned()&&device.state.value==4528,"restore manual FV on read error");
        control.observe(90000,charge(365));
        device.badSpec=false;
        int reads=device.reads;
        control.observe(100000,charge(365));
        check(!control.owned()&&device.reads==reads,"two actual read failures stop polling");
        control.observe(100001,Collections.singletonMap("prop_status","2"));
        control.observe(100002,charge(365));
        check(device.tables==2&&control.owned()&&device.state.value==4503,"retry on next charge");
        control.reset();
        check(device.state.value==4528&&!control.owned(),"restore after new session");
        control.observe(110000,charge(365));
        device.state=new ForceState(true,4499);
        device.spec=4510;
        control.observe(120000,charge(365));
        device.spec=4485;
        control.observe(130000,charge(365));
        check(!control.owned()&&device.state.value==4499,"preserve external change during region mismatch");
        control.reset();
    }
    private static void checkManualCeiling(Path node){
        Device device=new Device(node);
        ChargingFloatVoltage control=new ChargingFloatVoltage(device);
        device.state=new ForceState(false,4540);
        control.observe(0,charge(300));
        check(!control.owned()&&device.saved==null&&device.writes==0&&!device.state.active,
            "inactive force with a high residual value must stay off");
        device.state=new ForceState(true,4480);
        control.observe(10000,charge(300)); // limit 4502
        check(!control.owned()&&device.writes==0&&device.state.value==4480,"never raise a lower manual value");
        device.spec=4440;
        control.observe(20000,charge(330)); // limit 4447
        check(control.owned()&&device.saved.value==4480&&device.state.value==4447,"clamp only above limit");
        device.spec=4490;
        control.observe(30000,charge(300));
        check(!control.owned()&&device.saved==null&&device.state.value==4480&&device.writes==2,
            "a relaxed limit must restore the original, not force the higher limit");
        device.state=new ForceState(true,4550);
        control.observe(40000,charge(300));
        check(control.owned()&&device.state.value==4502,"recheck a new manual setting in the same session");
        control.reset();
        check(device.state.value==4550,"restore the latest saved setting");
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
        check(java.util.Arrays.equals(base.fullChargeSummary(10),new int[]{4518,350,25}),
            "use the same FV_DEC adjustment as charging acceleration");
        check(base.region(-101)==0&&base.region(-100)==1,"signed temperature");
        check(base.target(base.region(283),0,4510)==4528,"real device table");
        check(base.target(base.region(450),0,4130)==4148,"warm threshold");
        check(base.target(base.region(451),0,4485)==null,"stale spec cannot raise warm-region voltage");
        check(base.target(base.region(365),0,4510)==null,"stale spec cannot raise high-region voltage");
        check(base.target(base.region(283),0,4130)==null,"do not infer a distant region");
        checkRegionLag(node);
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
        cells(specific,"batt-them-thr",-20,320,430);
        cells(specific,"fv-mv",4100,4510,4460,4140);
        cells(specific,"hw-fv-inc-mv",0,12,7,0);
        checkManualCeiling(node);
        check(Table.normalRecommendation(node,"test_cell")==null,"unknown layout must not guess");
        Device changingDec=new Device(node);
        ChargingFloatVoltage changingControl=new ChargingFloatVoltage(changingDec);
        changingDec.dec=0;changingDec.spec=4460;
        changingControl.observe(0,charge(320));
        check(changingDec.state.value==4467,"initial live decrement");
        changingDec.dec=50;
        changingControl.observe(10000,charge(319));
        check(changingDec.state.value==4472,"unchanged vote with changed decrement and region");
        changingControl.reset();
        Device device=new Device(node);
        ChargingFloatVoltage control=new ChargingFloatVoltage(device);
        control.observe(0,Collections.singletonMap("prop_status","2"));
        check(device.tables==0,"no reads before charging");
        control.observe(1,charge(319));
        check(device.state.value==4502&&device.saved.value==4540,"battery-specific table and decrement");
        control.observe(5000,charge(320));
        check(device.reads==1,"rate limited");
        device.spec=4440;
        control.observe(10001,charge(320));
        check(device.state.value==4447&&device.tables==1&&device.saved.value==4540,"temperature transition");
        control.observe(20001,charge(325));
        check(device.writes==2,"no redundant write");
        device.dec=30;device.spec=4430;
        control.observe(30001,charge(325));
        check(device.state.value==4437,"live decrement change");
        Map<String,String> full=charge(325);full.put("batt_full","1");
        control.observe(30002,full);
        check(!control.owned()&&device.state.matches(new ForceState(true,4540)),"restore manual setting at full");
        device.state=new ForceState(false,4210);
        control.observe(30003,charge(325));
        check(device.tables==2&&!control.owned()&&device.saved==null,"new cycle leaves stock setting untouched");
        control.reset();
        check(device.state.matches(new ForceState(false,4210)),"restore stock force flag and value");
        device.state=new ForceState(true,4540);
        device.badTable=true;
        control.observe(40000,charge(325));control.observe(50000,charge(325));
        device.badTable=false;
        control.observe(60000,charge(325));
        check(device.tables==4&&!control.owned(),"stop after two failures");
        control.observe(60001,Collections.singletonMap("prop_status","3"));
        control.observe(60002,charge(325));
        check(control.owned(),"retry next charge");
        device.spec=4440;
        control.observe(70002,charge(325));
        check(!control.owned()&&device.state.matches(new ForceState(true,4540)),"release unconfirmed voltage immediately");
        control.observe(80002,charge(325));
        check(!control.owned()&&device.state.matches(new ForceState(true,4540)),"inconsistent driver readings restore original");
        device.spec=4430;
        control.observe(90002,charge(325));
        check(control.owned()&&device.state.value==4437,"readable but inconsistent votes must not disable the session");
        control.reset();
        device.failWrite=true;
        control.observe(91000,charge(325));
        check(!control.owned()&&device.state.matches(new ForceState(true,4540))&&device.saved==null,"partial write rolled back");
        control.reset();
        control.observe(100000,charge(325));
        device.state=new ForceState(true,4499);
        control.reset();
        check(device.state.value==4499,"do not overwrite other owners");
        device.state=new ForceState(true,4540);
        control.observe(110000,charge(325));
        int writes=device.writes;
        device.state=new ForceState(false,0);
        control.observe(119999,charge(325));
        check(device.writes==writes,"respect polling interval after driver reset");
        control.observe(120000,charge(325));
        check(device.state.matches(new ForceState(true,4437))&&device.writes==writes+1,"recover cleared force");
        control.reset();
        check(device.state.matches(new ForceState(true,4540)),"retain original across driver reset");
        control.observe(130000,charge(325));
        device.state=new ForceState(true,4499);
        control.observe(140000,charge(325));
        check(!control.owned()&&device.saved==null,"release changed vote in stable region");
        control.observe(150000,charge(325));
        check(!control.owned()&&device.state.value==4499,"leave external override until next session");
        control.reset();
        device.state=new ForceState(true,4540);
        control.observe(150001,charge(325));
        device.state=new ForceState(false,0);
        control.observe(150002,Collections.singletonMap("prop_status","2"));
        check(!control.owned()&&device.state.matches(new ForceState(true,4540)),"unplug immediately after clear");
        control.observe(150003,charge(325));
        device.state=new ForceState(false,0);
        device.failEnable=true;
        control.reset();
        check(control.owned()&&device.saved!=null,"partial manual restore must keep journal");
        control.reset();
        check(!control.owned()&&device.state.matches(new ForceState(true,4540)),"retry original manual restore");
        control.observe(150004,charge(325));
        device.state=new ForceState(false,0);
        device.interleaved=new ForceState(true,4499);
        control.reset();control.reset();
        check(!control.owned()&&device.state.matches(new ForceState(true,4499)),"preserve interleaved external vote");
        control.observe(150005,charge(325));
        device.state=new ForceState(false,4400);
        control.reset();
        check(!control.owned()&&device.state.matches(new ForceState(false,4400)),"preserve unrelated disabled value");
        control.observe(150006,charge(325));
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
