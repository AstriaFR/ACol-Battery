package cn.astriafr.acobattery.daemon;

import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;
import android.os.UserManager;
import cn.astriafr.acobattery.common.AppMetadataRequest;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Only confirmed clones of the primary user participate in the owner's timeline. */
final class CloneProfiles {
    private CloneProfiles(){}
    private static Set<Integer> cached=Collections.emptySet();
    private static long refreshAt;

    static String key(int user,String pkg){
        if(user==0)return pkg;
        return user>0&&user<=Integer.MAX_VALUE/100000&&AppMetadataRequest.valid(pkg)?pkg+"@"+user:null;
    }

    static boolean isClone(int id,String type,String name,int flags,boolean vendor){
        if(id<=0||id>Integer.MAX_VALUE/100000||(flags&0x40)!=0)return false; // FLAG_DISABLED
        if("android.os.usertype.profile.CLONE".equals(type))return true;
        // Some ColorOS builds expose the clone as a vendor-managed profile.
        // A secondary user ID alone is not evidence of cloning.
        if(!vendor||id!=999||type.endsWith(".PRIVATE"))return false;
        String normalized=name.toLowerCase(Locale.ROOT).replace("-","").replace(" ","");
        return (flags&0x04000000)!=0||type.toUpperCase(Locale.ROOT).contains("MULTI_APP")
            ||normalized.equals("multiapp")||normalized.equals("parallelapps")
            ||normalized.equals("应用分身")||normalized.equals("应用双开");
    }

    private static void add(Set<Integer> ids,Object info,boolean vendor,boolean linked){
        if(info==null)return;
        try{
            Class<?> cls=info.getClass();
            int id=cls.getField("id").getInt(info);
            if(id<=0)return;
            if(!linked){
                int parent=cls.getField("profileGroupId").getInt(info);
                if(parent!=0&&parent!=-10000)return;
            }
            String type=String.valueOf(cls.getField("userType").get(info));
            String name=String.valueOf(cls.getField("name").get(info));
            int flags=cls.getField("flags").getInt(info);
            if(isClone(id,type,name,flags,vendor))ids.add(id);
        }catch(ReflectiveOperationException|RuntimeException ignored){}
    }

    // Lazy refresh only from existing usage reads. Never schedule a wakeup.
    static synchronized Set<Integer> users(Context ctx){
        long now=SystemClock.elapsedRealtime();
        if(now<refreshAt)return cached;
        Set<Integer> ids=new LinkedHashSet<>();
        UserManager manager;
        try{manager=ctx.getSystemService(UserManager.class);}
        catch(RuntimeException unavailable){manager=null;}
        String brand=(Build.MANUFACTURER+" "+Build.BRAND).toLowerCase(Locale.ROOT);
        boolean vendor=brand.contains("oppo")||brand.contains("oneplus")||brand.contains("realme")||brand.contains("oplus");
        if(manager!=null)try{
            List<?> profiles=(List<?>)UserManager.class.getMethod("getProfiles",int.class).invoke(manager,0);
            for(Object info:profiles)add(ids,info,vendor,true);
        }catch(ReflectiveOperationException|RuntimeException ignored){}
        if(manager!=null&&vendor&&!ids.contains(999))try{
            // The vendor profile can be hidden from getProfiles().
            add(ids,UserManager.class.getMethod("getUserInfo",int.class).invoke(manager,999),true,false);
        }catch(ReflectiveOperationException|RuntimeException ignored){}
        cached=Collections.unmodifiableSet(ids);
        refreshAt=now+60_000;
        return cached;
    }

    // An ordinary queryEvents(start,end) can still use the caller's user even
    // on a different Context. Only accept an explicitly user-scoped result.
    static UsageEvents events(Context ctx,UsageStatsManager manager,int user,long start,long end)throws Exception{
        if(Build.VERSION.SDK_INT>=35)try{
            Class<?> query=Class.forName("android.app.usage.UsageEventsQuery");
            Class<?> builder=Class.forName("android.app.usage.UsageEventsQuery$Builder");
            Object b=builder.getConstructor(long.class,long.class).newInstance(start,end);
            builder.getMethod("setUserId",int.class).invoke(b,user);
            Object filter=builder.getMethod("build").invoke(b);
            UsageEvents events=(UsageEvents)UsageStatsManager.class.getMethod("queryEvents",query).invoke(manager,filter);
            if(events!=null)return events;
        }catch(ReflectiveOperationException|RuntimeException ignored){}
        Object binder=Class.forName("android.os.ServiceManager").getMethod("checkService",String.class).invoke(null,"usagestats");
        Class<?> service=Class.forName("android.app.usage.IUsageStatsManager");
        Object api=Class.forName(service.getName()+"$Stub").getMethod("asInterface",IBinder.class).invoke(null,binder);
        return (UsageEvents)service.getMethod("queryEventsForUser",long.class,long.class,int.class,String.class)
            .invoke(api,start,end,user,ctx.getOpPackageName());
    }
}
