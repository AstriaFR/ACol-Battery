package cn.astriafr.acobattery.daemon;

import android.content.Context;
import android.graphics.BitmapFactory;
import cn.astriafr.acobattery.common.AppMetadataRequest;
import java.io.IOException;
import java.util.concurrent.FutureTask;

/** Run under app_process in isolation. Do not start the recorder or deliver to the cache. */
public final class AppIconResourceTest {
    private static void render(Context context,String[] packages)throws Exception{
        for(String pkg:packages){
            if(context.getPackageManager().getApplicationInfo(pkg,0).icon==0){
                try{
                    AppMetadata.png(context,pkg);
                    throw new AssertionError("missing resource accepted for "+pkg);
                }catch(IOException expected){
                    if(AppMetadata.label(context,pkg).isEmpty())throw new AssertionError("missing label");
                }
                continue;
            }
            byte[] png=AppMetadata.png(context,pkg);
            BitmapFactory.Options bounds=new BitmapFactory.Options();
            bounds.inJustDecodeBounds=true;
            BitmapFactory.decodeByteArray(png,0,png.length,bounds);
            if(png.length>AppMetadataRequest.MAX_PNG_BYTES||!"image/png".equals(bounds.outMimeType)||
                bounds.outWidth!=AppMetadataRequest.SIZE||bounds.outHeight!=AppMetadataRequest.SIZE)
                throw new AssertionError("invalid icon for "+pkg);
        }
    }

    public static void main(String[] args)throws Exception{
        if(args.length==0)throw new IllegalArgumentException("Pass installed package names");
        Context context=Admin.context();
        int icons=0;
        for(String pkg:args)if(context.getPackageManager().getApplicationInfo(pkg,0).icon!=0)icons++;
        if(icons==0)throw new AssertionError("No renderable package supplied");
        FutureTask<Void> usage=new FutureTask<>(()->{for(int i=0;i<10;i++)render(context,args);return null;});
        FutureTask<Void> rpc=new FutureTask<>(()->{for(int i=0;i<10;i++)render(context,args);return null;});
        new Thread(usage,"aco-usage-icons").start();
        new Thread(rpc,"curve-frontend").start();
        usage.get();
        rpc.get();
        System.out.println("App icons: "+(20*icons)+" concurrent renders, "+(20*(args.length-icons))+" missing resource checks passed");
    }
}
