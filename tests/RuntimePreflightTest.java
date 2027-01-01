package cn.astriafr.acobattery;

import cn.astriafr.acobattery.common.RuntimePayload;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Comparator;

/** Exercise the actual preflight shell condition in an isolated directory, without su. */
public final class RuntimePreflightTest {
    private static void expect(Path dir,String sh,String expected,String hash)throws Exception{
        Path jar=dir.resolve("runtime/"+RuntimePayload.DAEMON);
        String actual=Files.isRegularFile(jar)&&Files.size(jar)>0?RuntimePayload.daemonHash(dir.resolve("runtime").toFile()):"";
        String command=RuntimeSetup.existingState("current",hash).replace(RuntimeSetup.BASE,".")
            .replace("/system/bin/sha256sum","false")
            .replace("/system/bin/toybox sha256sum","fixture_sum");
        // Reproduce Android toybox's output using the SHA-256 of the physical fixture.
        String script="set -e\nfixture_sum() { [ \"$1\" = ./runtime/bin/daemon.dex.jar ] || return 1; "
            +"printf '%s  %s\\n' '"+actual+"' \"$1\"; }\n"+command+"\n";
        Process p=new ProcessBuilder(sh,"-s").directory(dir.toFile()).redirectErrorStream(true).start();
        try(OutputStream out=p.getOutputStream()){out.write(script.getBytes(StandardCharsets.UTF_8));}
        String state=new String(p.getInputStream().readAllBytes(),StandardCharsets.UTF_8).trim();
        if(p.waitFor()!=0||!expected.equals(state))throw new AssertionError(expected+" != "+state);
    }
    public static void main(String[] args)throws Exception{
        String sh=args.length==0?"sh":args[0];
        Path dir=Files.createTempDirectory("acol-init-");
        try{
            Path runtime=Files.createDirectories(dir.resolve("runtime/bin")).getParent();
            Path jar=runtime.resolve(RuntimePayload.DAEMON);
            Files.writeString(jar,"schema-17");
            String hash=RuntimePayload.daemonHash(runtime.toFile());
            for(String name:new String[]{"owner.user","owner.cert","initialized","runtime.version"})
                Files.writeString(dir.resolve(name),"current");
            Files.writeString(runtime.resolve("daemon.sha256"),hash);
            expect(dir,sh,"READY",hash);
            Files.writeString(jar,"schema-16");
            expect(dir,sh,"SETUP",hash);
            Files.writeString(jar,"");expect(dir,sh,"SETUP",hash);
            Files.delete(jar);expect(dir,sh,"SETUP",hash);
            Files.writeString(jar,"schema-17");
            Files.writeString(dir.resolve("update.pending"),"1");expect(dir,sh,"SETUP",hash);
            Files.writeString(dir.resolve("update.transaction"),"1");expect(dir,sh,"RECOVER",hash);
            Files.delete(dir.resolve("update.transaction"));Files.delete(dir.resolve("update.pending"));
            Files.writeString(dir.resolve("runtime.version"),"old");expect(dir,sh,"SETUP",hash);
            Files.writeString(dir.resolve("runtime.version"),"current");expect(dir,sh,"READY",hash);
            System.out.println("Preflight: matching, stale, empty, missing, pending and recovered runtime passed");
        }finally{
            try(var files=Files.walk(dir)){
                for(Path path:files.sorted(Comparator.reverseOrder()).toArray(Path[]::new))Files.delete(path);
            }
        }
    }
}
