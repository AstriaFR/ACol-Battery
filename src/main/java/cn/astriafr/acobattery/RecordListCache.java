package cn.astriafr.acobattery;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/** Only legacy installs can have list snapshots in the cache directory. */
final class RecordListCache {
    private final File directory;

    RecordListCache(File cacheDirectory){directory=new File(cacheDirectory,"record-lists-v1");}

    synchronized void clear(){
        File[] entries=directory.listFiles((dir,name)->name.endsWith(".json")||name.equals("snapshot.next"));
        if(entries!=null)for(File entry:entries)try{Files.deleteIfExists(entry.toPath());}catch(IOException ignored){}
    }
}
