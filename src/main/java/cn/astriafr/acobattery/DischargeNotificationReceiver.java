package cn.astriafr.acobattery;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.PowerManager;
import android.service.notification.StatusBarNotification;
import cn.astriafr.acobattery.common.DischargeNotice;

/** Receives an explicit snapshot from the independent recorder. */
public final class DischargeNotificationReceiver extends BroadcastReceiver {
    private static final String CHANNEL="discharge_record";
    private static final int ID=0x41434f44;
    private static long lastDelivery;
    private static boolean lastDelivered;

    static boolean canPost(Context context){
        NotificationManager manager=context.getSystemService(NotificationManager.class);
        if(manager==null||!manager.areNotificationsEnabled())return false;
        NotificationChannel channel=manager.getNotificationChannel(CHANNEL);
        return channel==null||channel.getImportance()!=NotificationManager.IMPORTANCE_NONE;
    }

    @Override public void onReceive(Context context,Intent intent){
        if(DischargeNotice.ACTION.equals(intent.getAction())){
            boolean delivered=deliver(context,intent.getExtras());
            if(isOrderedBroadcast())setResultCode(delivered?Activity.RESULT_OK:Activity.RESULT_CANCELED);
        }
    }

    static synchronized boolean deliver(Context context,Bundle snapshot){
        if(snapshot==null)return false;
        long sequence=snapshot.getLong(DischargeNotice.SEQUENCE,0);
        if(sequence>0&&sequence<=lastDelivery)return sequence==lastDelivery&&lastDelivered;
        boolean delivered=deliverSnapshot(context,snapshot);
        if(sequence>0){lastDelivery=sequence;lastDelivered=delivered;}
        return delivered;
    }

    private static boolean deliverSnapshot(Context context,Bundle snapshot){
        NotificationManager manager=context.getSystemService(NotificationManager.class);
        if(manager==null)return false;
        try{
            if(!snapshot.getBoolean("visible",false)){manager.cancel(ID);return true;}
            PowerManager power=context.getSystemService(PowerManager.class);
            if(power==null||!power.isInteractive()||!manager.areNotificationsEnabled())return false;
            NotificationChannel channel=manager.getNotificationChannel(CHANNEL);
            if(channel!=null&&channel.getImportance()==NotificationManager.IMPORTANCE_NONE)return false;
            if(snapshot.getBoolean("onlyIfMissing")){
                for(StatusBarNotification active:manager.getActiveNotifications())
                    if(active.getId()==ID&&active.getTag()==null)return false;
            }
            if(channel==null)manager.createNotificationChannel(new NotificationChannel(CHANNEL,"放电记录",NotificationManager.IMPORTANCE_LOW));
            post(context,manager,snapshot);
            return true;
        }catch(RuntimeException failure){
            android.util.Log.w("AColBattery","Record notification unavailable",failure);
            return false;
        }
    }

    private static void post(Context context,NotificationManager manager,Bundle snapshot){
        RecordNoticeViews views=new RecordNoticeViews(context.getPackageName(),snapshot);
        Intent open=new Intent(context,MainActivity.class).setAction(Intent.ACTION_MAIN)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TOP|Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent content=PendingIntent.getActivity(context,0,open,PendingIntent.FLAG_IMMUTABLE);
        Notification notification=new Notification.Builder(context,CHANNEL)
            .setSmallIcon(R.drawable.tile_power).setColor(Color.rgb(7,130,103))
            .setContentTitle(views.subText==null?"放电记录":views.subText)
            .setSubText(views.subText).setContentText(views.text)
            .setCustomContentView(views.compact).setCustomBigContentView(views.expanded)
            .setStyle(new Notification.DecoratedCustomViewStyle())
            .setWhen(snapshot.getLong("wall",0)).setShowWhen(false)
            .setOngoing(true).setOnlyAlertOnce(true).setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(content).build();
        manager.notify(ID,notification);
    }
}
