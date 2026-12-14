package cn.astriafr.acobattery.daemon;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Objects;
import static cn.astriafr.acobattery.daemon.BatteryService.readFastDropSocVoltage;

public final class FastDropSocVoltageTest {
    private static final String ENABLE="oplus_spec,support_uisoc_low_battery_control";
    private static final String VOLTAGE="oplus_spec,volt_of_fast_drop_soc_1";

    private static void expect(Integer expected,String type,Path... roots){
        Integer actual=readFastDropSocVoltage(type,roots);
        if(!Objects.equals(expected,actual))throw new AssertionError(type+": expected "+expected+", got "+actual);
    }

    public static void main(String[] args)throws Exception{
        Path root=Files.createTempDirectory("fast-drop-");
        try{
            Path node=Files.createDirectory(root.resolve("comm"));
            Path other=root.resolve("missing");
            Files.write(node.resolve(VOLTAGE),ByteBuffer.allocate(4).putInt(2900).array());
            expect(null,"silicon_p_x24",node);
            Files.createFile(node.resolve(ENABLE));
            expect(2900,"silicon_p_x24",other,node);
            expect(2900,null,node);
            Path specific=Files.createDirectory(node.resolve("silicon_p_x23"));
            expect(null,"silicon_p_x23",node);
            Files.createFile(specific.resolve(ENABLE));
            expect(null,"silicon_p_x23",node);
            Path voltage=specific.resolve(VOLTAGE);
            Files.write(voltage,ByteBuffer.allocate(4).putInt(3050).array());
            expect(3050,"silicon_p_x23",node);
            expect(2900,"./silicon_p_x23",node);
            for(byte[] invalid:new byte[][]{new byte[0],new byte[3],new byte[4],
                ByteBuffer.allocate(8).putInt(3050).array(),ByteBuffer.allocate(4).putInt(-1).array()}){
                Files.write(voltage,invalid);
                expect(null,"silicon_p_x23",node);
            }
        }finally{
            try(java.util.stream.Stream<Path> paths=Files.walk(root)){
                for(Path path:paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new))Files.delete(path);
            }
        }
        System.out.println("Fast drop SOC voltage: profile, flag, fallback and malformed values passed");
    }
}
