package cn.astriafr.acobattery.daemon;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import static cn.astriafr.acobattery.daemon.AdapterVoltage.Group.*;
import static cn.astriafr.acobattery.daemon.ChargingCurrentControl.*;

public final class AdapterVoltageTest {
    private static void check(boolean ok,String what){
        if(!ok)throw new AssertionError(what);
    }

    private static void range(AdapterVoltage r,int max,int defaultMv){
        check(r.max==max&&r.min==4400&&r.resolve(0)==defaultMv&&r.accepts(defaultMv)
            &&r.resolve(defaultMv)==defaultMv,"range and default "+max+" / "+defaultMv);
        for(int mv=max;mv>=4400;mv--)check(r.accepts(mv)&&r.resolve(mv)==mv,"valid step "+mv);
        check(r.accepts(4400)&&r.resolve(4400)==4400,"minimum for "+max);
        check(!r.accepts(max+1)&&!r.accepts(4399)&&r.accepts(max-2),"invalid input");
        check(r.resolve(max+10)==max&&r.resolve(4399)==4400,"saved setting bounds");
        for(int saved=4380;saved<=max+10;saved++)check(r.accepts(r.resolve(saved)),"restored step "+saved);
    }

    public static void main(String[] args)throws Exception{
        for(String flag:new String[]{null,"","0","1","2","3","4","5","bad"}){
            check(AdapterVoltage.group(8,flag).maxCurrent(9300,4600)==4600,"PPS current");
            check(AdapterVoltage.group(14,flag).maxCurrent(9300,4600)==9300,"SVOOC current");
            check(AdapterVoltage.group(15,flag).maxCurrent(9300,4600)==("4".equals(flag)?9300:4600),"UFCS current");
            check(AdapterVoltage.group(8,flag)==THIRD_PARTY,"PPS");
            check(AdapterVoltage.group(14,flag)==ORIGINAL,"SVOOC");
            check(AdapterVoltage.group(15,flag)==("4".equals(flag)?ORIGINAL:THIRD_PARTY),"UFCS "+flag);
            check(AdapterVoltage.group(13,flag)==UNKNOWN&&AdapterVoltage.group(null,flag)==UNKNOWN,"other");
        }
        Path tree=Files.createTempDirectory("adapter-limits");
        Path original=tree.resolve("oplus,ufcs_full_normal_sw_vbat");
        Path third=tree.resolve("oplus,ufcs_full_normal_sw_vbat_third");
        try{
            range(AdapterVoltage.read(tree,ORIGINAL),4570,4530);
            range(AdapterVoltage.read(tree,THIRD_PARTY),4500,4460);
            Files.write(original,ByteBuffer.allocate(4).putInt(4570).array());
            Files.write(third,ByteBuffer.allocate(4).putInt(4500).array());
            range(AdapterVoltage.read(tree,ORIGINAL),4590,4570);
            range(AdapterVoltage.read(tree,THIRD_PARTY),4520,4500);
            for(int mv:new int[]{4400,4405,4458,4459,4460,4461,4480,4510,4520,4528,4529,4530,4531,4549,4550,4551,4580,4599,4600,4601,4609,4610,4611,4800,9999}){
                byte[] cell=ByteBuffer.allocate(4).putInt(mv).array();
                Files.write(original,cell);
                Files.write(third,cell);
                if(mv<4530)range(AdapterVoltage.read(tree,ORIGINAL),4530,mv);
                else if(mv<=4610)range(AdapterVoltage.read(tree,ORIGINAL),Math.min(4610,mv+20),mv);
                else range(AdapterVoltage.read(tree,ORIGINAL),4610,4540);
                if(mv<4460)range(AdapterVoltage.read(tree,THIRD_PARTY),4460,mv);
                else if(mv<=4550)range(AdapterVoltage.read(tree,THIRD_PARTY),Math.min(4550,mv+20),mv);
                else range(AdapterVoltage.read(tree,THIRD_PARTY),4550,4470);
            }
            for(byte[] bad:new byte[][]{new byte[0],new byte[3],new byte[4],new byte[8],
                    ByteBuffer.allocate(4).putInt(4399).array(),ByteBuffer.allocate(4).putInt(-1).array()}){
                Files.write(original,bad);
                Files.write(third,bad);
                range(AdapterVoltage.read(tree,ORIGINAL),4570,4530);
                range(AdapterVoltage.read(tree,THIRD_PARTY),4500,4460);
                Files.write(original,ByteBuffer.allocate(4).putInt(4555).array());
                range(AdapterVoltage.read(tree,ORIGINAL),4575,4555);
                range(AdapterVoltage.read(tree,THIRD_PARTY),4500,4460);
            }
        }finally{
            Files.deleteIfExists(original);
            Files.deleteIfExists(third);
            Files.deleteIfExists(tree);
        }
        check(AdapterVoltage.restore(4570,ORIGINAL,true)==0&&AdapterVoltage.restore(4500,THIRD_PARTY,true)==0,"legacy defaults");
        check(AdapterVoltage.restore(4540,ORIGINAL,true)==4540&&AdapterVoltage.restore(4480,THIRD_PARTY,true)==4480,"manual migration");
        check(AdapterVoltage.restore(4557,ORIGINAL,false)==4557&&AdapterVoltage.restore(4493,THIRD_PARTY,false)==4493,"1 mV preferences persist");
        for(boolean legacy:new boolean[]{false,true}){
            check(AdapterVoltage.restore(4400,ORIGINAL,legacy)==4400,"original minimum persists");
            check(AdapterVoltage.restore(4400,THIRD_PARTY,legacy)==4400,"third-party minimum persists");
        }
        for(int limit:new int[]{4400,4450,4500,4550,4570,4600,4610}){
            VoltageLimits early=new VoltageLimits(limit,Stage.PRIMARY),late=new VoltageLimits(limit,Stage.HIGH_SOC);
            check(early.halfRiseMv==limit-150&&early.rampEndMv==limit-100&&early.targetMv==limit-40
                &&early.rapidMv==limit-25,"primary offsets "+limit);
            check(late.halfRiseMv==limit-120&&late.rampEndMv==limit-80&&late.targetMv==limit-30
                &&late.rapidMv==limit-15,"late offsets "+limit);
            for(VoltageLimits v:new VoltageLimits[]{early,late}){
                check(v.pauseMv==limit&&!v.shouldPause(null)&&!v.shouldPause(limit-1)
                    &&v.shouldPause(limit)&&v.shouldPause(limit+1),"shared pause boundary "+limit);
            }
        }
        System.out.println("Adapter voltage checks passed");
    }
}
