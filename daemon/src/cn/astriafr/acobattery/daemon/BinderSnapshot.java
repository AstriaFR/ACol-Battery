package cn.astriafr.acobattery.daemon;

import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.function.BooleanSupplier;

/** Bound root service diagnostics by both read time and response size, without spawning dumpsys. */
final class BinderSnapshot {
    static String read(IBinder binder,String name,int timeoutMs,int maxBytes,BooleanSupplier cancelled,String... args)throws Exception{
        ParcelFileDescriptor[] pipe=ParcelFileDescriptor.createPipe();
        try{
            binder.dumpAsync(pipe[1].getFileDescriptor(),args);pipe[1].close();
            StructPollfd fd=new StructPollfd();fd.fd=pipe[0].getFileDescriptor();fd.events=(short)OsConstants.POLLIN;
            ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] buf=new byte[8192];long until=SystemClock.uptimeMillis()+timeoutMs;
            while(!cancelled.getAsBoolean()){
                int remain=(int)(until-SystemClock.uptimeMillis());if(remain<=0)throw new IOException(name+" timeout");
                if(Os.poll(new StructPollfd[]{fd},remain)==0)throw new IOException(name+" timeout");
                if((fd.revents&(OsConstants.POLLIN|OsConstants.POLLHUP))==0)throw new IOException(name+" pipe unavailable");
                int n=Os.read(fd.fd,buf,0,buf.length);if(n<=0)break;
                if(out.size()+n>maxBytes)throw new IOException(name+" response too large");out.write(buf,0,n);
            }return out.toString("UTF-8");
        }finally{try{pipe[1].close();}finally{pipe[0].close();}}
    }
}
