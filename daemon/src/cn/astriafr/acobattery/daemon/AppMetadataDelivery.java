package cn.astriafr.acobattery.daemon;

import android.content.Context;
import android.os.Bundle;
import android.os.SystemClock;
import cn.astriafr.acobattery.common.AppMetadataRequest;
import java.io.File;
import java.util.LinkedHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** The recorder never opens the app's private SQLite files. No Binder calls on the sampler. */
final class AppMetadataDelivery implements AutoCloseable {
    private final Context context;
    private final ThreadPoolExecutor worker=new ThreadPoolExecutor(0,1,15,TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(256),task->{
            Thread thread=new Thread(task,"aco-usage-icons");thread.setDaemon(true);return thread;
        });
    private final LinkedHashMap<String,Long> retryAt=new LinkedHashMap<>();
    private NotificationProviderClient.Api client;

    AppMetadataDelivery(Context context){this.context=context;}

    synchronized void observe(String pkg){
        if(!AppMetadataRequest.valid(pkg)||worker.isShutdown()||retryAt.getOrDefault(pkg,0L)>SystemClock.elapsedRealtime())return;
        retryAt.put(pkg,Long.MAX_VALUE);
        try{worker.execute(()->send(pkg));}
        catch(RejectedExecutionException busy){retryAt.remove(pkg);}
    }

    private void send(String pkg){
        boolean complete=false;
        try{
            // Usage accounting is restricted to the primary Android user.
            if(!"0".equals(Owner.read(new File(Owner.BASE,"owner.user")))||Owner.check(context)!=1)return;
            Bundle data=new Bundle();
            String name=AppMetadata.label(context,pkg);
            data.putString("pkg",pkg);
            if(!name.equals(pkg))data.putString("label",name);
            try{data.putByteArray("png",AppMetadata.png(context,pkg));}catch(Exception ignored){}
            if(data.size()==1||worker.isShutdown())return;
            if(client==null)client=new NotificationProviderClient.Api();
            complete=client.deliver(0,AppMetadataRequest.CACHE_ACTION,data)&&data.size()==3;
        }catch(Exception unavailable){
            // A later sighting or the foreground UI can retry without delaying accounting.
        }finally{
            synchronized(this){
                retryAt.put(pkg,SystemClock.elapsedRealtime()+(complete?86400000L:60000L));
                while(retryAt.size()>1024)retryAt.remove(retryAt.keySet().iterator().next());
            }
        }
    }

    @Override public void close(){
        worker.shutdownNow();
        try{worker.awaitTermination(1500,TimeUnit.MILLISECONDS);}
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
    }
}
