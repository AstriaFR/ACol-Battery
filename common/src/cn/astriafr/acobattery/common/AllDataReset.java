package cn.astriafr.acobattery.common;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Called only after explicit confirmation and exclusive recorder shutdown. */
public final class AllDataReset {
    public static final String PENDING="all-data-clear.pending";
    public static final String LOCK="all-data-clear.lock";
    static final String COMPLETED="all-data-clear.completed",COMPLETED_NEXT=COMPLETED+".next";
    public interface Guard{void check()throws Exception;}
    private AllDataReset(){}
    public static void clear(File base,Set<String> keep,Guard guard)throws Exception{
        clear(base,keep,guard,"");
    }
    public static boolean resumeCompleted(File base,String token)throws IOException{
        if(token.isEmpty())return false;
        Path completed=new File(base,COMPLETED).toPath(),pending=new File(base,PENDING).toPath();
        if(!Files.isRegularFile(completed,LinkOption.NOFOLLOW_LINKS)||Files.size(completed)!=token.length()
            ||!token.equals(new String(Files.readAllBytes(completed),StandardCharsets.UTF_8)))return false;
        if(Files.isSymbolicLink(pending))throw new IOException("数据目录异常，已取消清除。");
        Files.deleteIfExists(pending);
        return true;
    }
    public static void clear(File base,Set<String> keep,Guard guard,String token)throws Exception{
        Path root=base.toPath().toAbsolutePath().normalize();
        Path pending=root.resolve(PENDING),completed=root.resolve(COMPLETED);
        if(Files.isSymbolicLink(root)||!Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS)||!base.getCanonicalFile().toPath().equals(root)||Files.isSymbolicLink(pending))throw new IOException("数据目录异常，已取消清除。");
        for(String name:keep){
            if(!name.matches("[a-zA-Z0-9._-]+")||name.equals(".")||name.equals("..")||Files.isSymbolicLink(root.resolve(name)))throw new IOException("运行文件路径异常，已取消清除。");
        }
        Files.deleteIfExists(completed);
        try(FileOutputStream marker=new FileOutputStream(pending.toFile())){marker.write(1);marker.getFD().sync();}
        File[] children=base.listFiles();if(children==null)throw new IOException("无法读取应用数据目录。");
        for(File child:children)if(!keep.contains(child.getName())&&!child.getName().equals(PENDING))remove(root,child.toPath(),guard);
        guard.check();
        if(!token.isEmpty()){
            Path next=root.resolve(COMPLETED_NEXT);
            try(FileOutputStream marker=new FileOutputStream(next.toFile())){
                marker.write(token.getBytes(StandardCharsets.UTF_8));marker.getFD().sync();
            }
            // A retry can identify a completed root wipe even if the app never received its reply.
            Files.move(next,completed,StandardCopyOption.ATOMIC_MOVE);
        }
        Files.delete(pending);
    }
    private static void remove(Path root,Path target,Guard guard)throws Exception{
        guard.check();target=target.toAbsolutePath().normalize();
        if(target.equals(root)||!target.startsWith(root))throw new IOException("清除路径超出应用目录。");
        if(!Files.isSymbolicLink(target)&&Files.isDirectory(target,LinkOption.NOFOLLOW_LINKS)){
            try(DirectoryStream<Path> children=Files.newDirectoryStream(target)){for(Path child:children)remove(root,child,guard);}
        }
        Files.deleteIfExists(target);
    }
}
