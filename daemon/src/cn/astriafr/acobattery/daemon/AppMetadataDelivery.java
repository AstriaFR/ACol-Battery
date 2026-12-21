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
    private static final class Delivery {
        final RetryGate retry=new RetryGate();
        long next;
    }
    private final LinkedHashMap<String,Delivery> deliveries=new LinkedHashMap<>(32,.75f,true);
    private volatile boolean interactive;
    private NotificationProviderClient.Api client;

    private final java.util.function.BooleanSupplier paused;
    AppMetadataDelivery(Context context,java.util.function.BooleanSupplier paused){this.context=context;this.paused=paused;}
    void screen(boolean on){interactive=on;}

    synchronized void observe(String pkg){
        if(!AppMetadataRequest.validKey(pkg)||worker.isShutdown())return;
        long now=SystemClock.elapsedRealtime();
        Delivery delivery=deliveries.computeIfAbsent(pkg,key->new Delivery());
        if(delivery.next>now||!delivery.retry.ready(now,interactive))return;
        delivery.next=Long.MAX_VALUE;
        try{worker.execute(()->send(pkg,delivery));}
        catch(RejectedExecutionException busy){delivery.next=0;}
        while(deliveries.size()>1024)deliveries.remove(deliveries.keySet().iterator().next());
    }

    private void send(String pkg,Delivery delivery){
        if(paused.getAsBoolean()){
            synchronized(this){delivery.next=0;}
            return;
        }
        boolean complete=false;
        try{
            // Always deliver to the owner's cache, including clone entries.
            if(!"0".equals(Owner.read(new File(Owner.BASE,"owner.user")))||Owner.check(context)!=1)return;
            Bundle data=new Bundle();
            String name=AppMetadata.label(context,pkg);
            data.putString("pkg",pkg);
            if(!name.equals(pkg))data.putString("label",name);
            try{data.putByteArray("png",AppMetadata.png(context,pkg));}catch(Exception ignored){}
            if(data.size()==1||worker.isShutdown()||paused.getAsBoolean())return;
            if(client==null)client=new NotificationProviderClient.Api();
            complete=client.deliver(0,AppMetadataRequest.CACHE_ACTION,data)&&data.size()==3;
        }catch(Exception unavailable){
            // A later sighting or the foreground UI can retry without delaying accounting.
        }finally{
            synchronized(this){
                long now=SystemClock.elapsedRealtime();
                if(complete){delivery.retry.reset();delivery.next=now+86400000L;}
                else delivery.next=delivery.retry.failed(now,60000L);
            }
        }
    }

    @Override public void close(){
        worker.shutdownNow();
        try{worker.awaitTermination(1500,TimeUnit.MILLISECONDS);}
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
    }
}
