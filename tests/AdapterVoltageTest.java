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
        check(r.max==max&&r.min==max-100&&r.resolve(0)==defaultMv,"range and default");
        for(int mv=max-100;mv<=max;mv+=10)check(r.accepts(mv)&&r.resolve(mv)==mv,"valid step");
        check(!r.accepts(max+10)&&!r.accepts(max-110)&&!r.accepts(max-1),"invalid input");
        check(r.resolve(max+10)==max&&r.resolve(max-110)==max-100,"saved setting bounds");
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
            range(AdapterVoltage.read(tree,ORIGINAL),4570,4520);
            range(AdapterVoltage.read(tree,THIRD_PARTY),4500,4450);
            Files.write(original,ByteBuffer.allocate(4).putInt(4570).array());
            Files.write(third,ByteBuffer.allocate(4).putInt(4500).array());
            range(AdapterVoltage.read(tree,ORIGINAL),4570,4570);
            range(AdapterVoltage.read(tree,THIRD_PARTY),4500,4500);
            Files.write(original,ByteBuffer.allocate(4).putInt(4555).array());
            for(byte[] bad:new byte[][]{new byte[0],new byte[3],new byte[4],new byte[8],{0,0,43,0}}){
                Files.write(third,bad);
                range(AdapterVoltage.read(tree,ORIGINAL),4555,4555);
                range(AdapterVoltage.read(tree,THIRD_PARTY),4500,4450);
            }
        }finally{
            Files.deleteIfExists(original);
            Files.deleteIfExists(third);
            Files.deleteIfExists(tree);
        }
        check(AdapterVoltage.restore(4570,ORIGINAL,true)==0&&AdapterVoltage.restore(4500,THIRD_PARTY,true)==0,"legacy defaults");
        check(AdapterVoltage.restore(4540,ORIGINAL,true)==4540&&AdapterVoltage.restore(4480,THIRD_PARTY,true)==4480,"manual migration");
        check(AdapterVoltage.restore(4400,THIRD_PARTY,false)==4400,"new minimum persists");
        VoltageLimits early=new VoltageLimits(4450,Stage.PRIMARY),late=new VoltageLimits(4450,Stage.HIGH_SOC);
        check(early.targetMv==4400&&early.rapidMv==4420&&early.pauseMv==4440,"primary offsets");
        check(late.targetMv==4420&&late.rapidMv==4435&&late.pauseMv==4450,"late offsets");
        check(!early.shouldPause(null)&&!early.shouldPause(4439)&&early.shouldPause(4440),"primary pause unchanged");
        check(!late.shouldPause(4449)&&late.shouldPause(4450),"late pause unchanged");
        System.out.println("Adapter voltage checks passed");
    }
}
