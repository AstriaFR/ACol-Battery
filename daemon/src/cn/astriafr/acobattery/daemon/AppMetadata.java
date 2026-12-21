package cn.astriafr.acobattery.daemon;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.UserHandle;
import android.util.Base64;
import cn.astriafr.acobattery.common.AppMetadataRequest;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import org.json.JSONArray;
import org.json.JSONObject;

/** Resolve just the packages in the requested usage rows. */
final class AppMetadata {
    private AppMetadata(){}

    private static Context cloneContext(Context context,int user)throws Exception{
        if(!CloneProfiles.users(context).contains(user))throw new IOException("分身不可用");
        return (Context)Context.class.getMethod("createContextAsUser",UserHandle.class,int.class)
            .invoke(context,UserHandle.getUserHandleForUid(user*100000),0);
    }

    static String label(Context context,String key){
        int user=AppMetadataRequest.cloneUser(key);
        if(user==0)return plainLabel(context,key);
        String pkg=AppMetadataRequest.packageName(key);
        String name=plainLabel(context,pkg);
        if(name.equals(pkg))try{name=plainLabel(cloneContext(context,user),pkg);}catch(Exception ignored){}
        return name.equals(pkg)?key:AppMetadataRequest.displayName(key,name);
    }

    private static String plainLabel(Context context,String pkg){
        try{
            PackageManager pm=context.getPackageManager();
            String name=pm.getApplicationLabel(pm.getApplicationInfo(pkg,0)).toString().trim();
            if(!name.isEmpty()&&!"null".equals(name))return name;
        }catch(PackageManager.NameNotFoundException|RuntimeException ignored){}
        return pkg;
    }

    static JSONObject read(Context context,JSONArray args,boolean names)throws Exception{
        if(args==null||args.length()<1||args.length()>(names?AppMetadataRequest.LABEL_BATCH:1))
            throw new IllegalArgumentException("应用列表无效");
        for(int i=0;i<args.length();i++)if(!AppMetadataRequest.valid(args.getString(i)))throw new IllegalArgumentException("应用包名无效");
        int user=Integer.parseInt(Owner.read(new File(Owner.BASE,"owner.user")));
        if(user<0||user>Integer.MAX_VALUE/100000)throw new IOException("应用用户无效");
        if(user!=0)context=(Context)Context.class.getMethod("createContextAsUser",UserHandle.class,int.class)
            .invoke(context,UserHandle.getUserHandleForUid(user*100000),0);
        JSONObject result=new JSONObject().put("ok",true);
        if(names){
            JSONObject labels=new JSONObject();
            for(int i=0;i<args.length();i++){
                String pkg=args.getString(i);
                labels.put(pkg,label(context,pkg));
            }
            return result.put("labels",labels);
        }
        return result.put("png",Base64.encodeToString(png(context,args.getString(0)),Base64.NO_WRAP));
    }

    static byte[] png(Context context,String key)throws Exception{
        String pkg=AppMetadataRequest.packageName(key);
        try{return plainPng(context,pkg);}
        catch(PackageManager.NameNotFoundException missing){
            int user=AppMetadataRequest.cloneUser(key);
            if(user==0)throw missing;
            return plainPng(cloneContext(context,user),pkg);
        }
    }

    private static byte[] plainPng(Context context,String pkg)throws Exception{
        // In a standalone app_process, OPlus' themed icon loader can SIGSEGV in
        // SkPathGlue. Both usage capture and foreground RPCs need the raw resource.
        PackageManager pm=context.getPackageManager();
        ApplicationInfo info=pm.getApplicationInfo(pkg,0);
        if(info.icon==0)throw new IOException("应用没有图标资源");
        Drawable icon=pm.getResourcesForApplication(info).getDrawable(info.icon,null).mutate();
        int size=AppMetadataRequest.SIZE;
        Bitmap bitmap=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888);
        try{
            icon.setBounds(0,0,size,size);
            icon.draw(new Canvas(bitmap));
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();
            if(!bitmap.compress(Bitmap.CompressFormat.PNG,100,bytes))throw new IOException("应用图标编码失败");
            return bytes.toByteArray();
        }finally{bitmap.recycle();}
    }
}
