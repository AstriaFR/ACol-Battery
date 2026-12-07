package cn.astriafr.acobattery;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.util.Base64;
import android.util.LruCache;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.*;
import android.widget.Toast;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Local WebView, native bridge, display theme and page navigation. */
final class WebViewHost {
    final MainActivity app;
    volatile WebView web;boolean immersive,backPending,pageLoaded,tileSettingsPending;
    volatile long pageGeneration;
    Boolean activeDarkTheme;long themeBarGeneration;
    private static final int ICON_MEMORY_LIMIT=128;
    private static final int ICON_DISK_MAX_FILES=256;
    private static final long ICON_DISK_MAX_BYTES=4L*1024*1024;
    private static final long ICON_DISK_MAX_AGE_MS=30L*24*60*60*1000;
    private static final long ICON_TOUCH_INTERVAL_MS=24L*60*60*1000;
    private static final long ICON_PRUNE_INTERVAL_MS=10L*60*1000;
    final LruCache<String,String> iconCache=new LruCache<>(ICON_MEMORY_LIMIT);
    final Object iconLock=new Object();
    long lastIconPruneAt;
    final ExecutorService iconWorker=Executors.newSingleThreadExecutor(task->{
        Thread thread=new Thread(task,"aco-icons");
        thread.setDaemon(true);
        return thread;
    });
    void shutdown(){iconWorker.shutdownNow();}
    WebViewHost(MainActivity app){this.app=app;}
    void destroy(){
        pageGeneration++;themeBarGeneration++;pageLoaded=false;backPending=false;activeDarkTheme=null;iconCache.evictAll();
        if(immersive&&!app.destroyed)fullScreen(false);
        WebView previous=web;web=null;
        if(previous!=null){
            previous.removeJavascriptInterface("AcoNative");previous.stopLoading();
            if(previous.getParent() instanceof android.view.ViewGroup)((android.view.ViewGroup)previous.getParent()).removeView(previous);
            previous.destroy();
        }
    }
    void openTileSettings(){
        if(!tileSettingsPending||web==null||!pageLoaded)return;
        tileSettingsPending=false;app.startup.closeErrorPage();if(app.errorLogs!=null)app.errorLogs.close();web.evaluateJavascript("window.__acoOpenSettings&&window.__acoOpenSettings()",null);
    }
    @SuppressLint({"SetJavaScriptEnabled","AddJavascriptInterface"}) void showWeb(){
        if(app.destroyed)return;destroy();
        app.startup.initialized=true;web=new WebView(app);web.setOverScrollMode(View.OVER_SCROLL_NEVER);web.setVerticalScrollBarEnabled(false);web.setHorizontalScrollBarEnabled(false);web.setBackgroundColor(MainActivity.surface(app.launchDark()));WebSettings settings=web.getSettings();settings.setTextZoom(100);settings.setUseWideViewPort(true);settings.setSupportZoom(false);settings.setJavaScriptEnabled(true);settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);settings.setAllowContentAccess(false);settings.setSupportMultipleWindows(false);settings.setMediaPlaybackRequiresUserGesture(true);web.addJavascriptInterface(new Bridge(),"AcoNative");
        web.setWebViewClient(new WebViewClient(){
            @Override public void onPageFinished(WebView view,String url){if(view==web){pageLoaded=true;openTileSettings();app.startup.showStartupNotice();}}
            @Override public boolean shouldOverrideUrlLoading(WebView view,WebResourceRequest request){
                Uri url=request.getUrl();
                if(request.isForMainFrame()&&request.hasGesture()&&"https://github.com/AstriaFR/ACol-Battery".equals(url.toString())){
                    try{Intent intent=new Intent(Intent.ACTION_VIEW,url);intent.addCategory(Intent.CATEGORY_BROWSABLE);app.startActivity(intent);}
                    catch(android.content.ActivityNotFoundException unavailable){Toast.makeText(app,"无法打开浏览器",Toast.LENGTH_SHORT).show();}
                    return true;
                }
                return !trusted(url);
            }
            @Override public WebResourceResponse shouldInterceptRequest(WebView view,WebResourceRequest request){
                Uri uri=request.getUrl();if(!trusted(uri))return new WebResourceResponse("text/plain","UTF-8",403,"Blocked",null,new ByteArrayInputStream(new byte[0]));
                String path=uri.getPath().substring(1);
                try{String ext=path.substring(path.lastIndexOf('.')+1);String mime=ext.equals("js")?"application/javascript":ext.equals("css")?"text/css":ext.equals("png")?"image/png":ext.equals("ttf")?"font/ttf":ext.equals("otf")?"font/otf":"text/html";
                    return new WebResourceResponse(mime,(ext.equals("png")||ext.equals("ttf")||ext.equals("otf"))?null:"UTF-8",app.getAssets().open(path));
                }catch(Exception e){return new WebResourceResponse("text/plain","UTF-8",404,"Not found",null,new ByteArrayInputStream(new byte[0]));}
            }
        });
        web.setWebChromeClient(new WebChromeClient(){
            @Override public boolean onConsoleMessage(ConsoleMessage message){
                if(message.messageLevel()==ConsoleMessage.MessageLevel.ERROR)android.util.Log.e("AColWebView",message.message()+" ("+message.sourceId()+":"+message.lineNumber()+")");
                return true;
            }
        });
        web.getSettings().setCacheMode(WebSettings.LOAD_NO_CACHE);
        app.mount(web);web.loadUrl("https://aco.local/webroot/index.html"+(tileSettingsPending?"#settings":""));
    }
    void applyThemeBars(boolean dark){
        app.runOnUiThread(()->{
            if(app.destroyed||app.isFinishing())return;
            final long generation=++themeBarGeneration;
            if(activeDarkTheme!=null&&activeDarkTheme==dark)return;
            final WebView target=web;
            if(target!=null&&target.isAttachedToWindow()&&target.getVisibility()==View.VISIBLE){
                try{
                    // Change the system bars only when the matching WebView state
                    // is ready for its next draw, rather than at DOM mutation time.
                    target.postVisualStateCallback(generation,new WebView.VisualStateCallback(){
                        @Override public void onComplete(long requestId){
                            if(generation==themeBarGeneration&&web==target&&!app.destroyed&&!app.isFinishing())commitThemeBars(dark);
                        }
                    });
                    return;
                }catch(RuntimeException ignored){}
            }
            commitThemeBars(dark);
        });
    }
    void commitThemeBars(boolean dark){
        activeDarkTheme=dark;
        int surface=MainActivity.surface(dark);
        app.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(surface));
        app.applySystemBarAppearance(dark);
        if(app.contentFrame!=null)app.contentFrame.setBackgroundColor(surface);
        if(web!=null)web.setBackgroundColor(surface);
    }
    static boolean trusted(Uri uri){String path=uri.getPath();return "https".equals(uri.getScheme())&&"aco.local".equals(uri.getHost())&&path!=null&&path.startsWith("/webroot/")&&!path.contains("..")&&!path.contains("\\");}
    String appIcon(String pkg){
        String cached=iconCache.get(pkg);if(cached!=null)return cached;
        synchronized(iconLock){
            cached=iconCache.get(pkg);if(cached!=null)return cached;
            File dir=new File(app.getFilesDir(),"app-icons");
            if(!dir.isDirectory()&&!dir.mkdirs())return null;
            long updated=0;
            try{updated=app.getPackageManager().getPackageInfo(pkg,0).lastUpdateTime;}catch(Exception ignored){}
            String prefix;
            try{prefix=StartupController.digest(pkg.getBytes(StandardCharsets.UTF_8))+"-";}catch(Exception e){return null;}
            File file=new File(dir,prefix+updated+".webp");
            String icon=null;
            long now=System.currentTimeMillis();
            try{
                if(file.isFile()&&file.length()>0){
                    if(now-file.lastModified()>ICON_TOUCH_INTERVAL_MS)file.setLastModified(now);
                    icon="data:image/webp;base64,"+Base64.encodeToString(java.nio.file.Files.readAllBytes(file.toPath()),Base64.NO_WRAP);
                }else{
                    Drawable drawable=app.getPackageManager().getApplicationIcon(pkg);
                    int size=128;
                    Bitmap bitmap=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888);
                    Canvas canvas=new Canvas(bitmap);
                    drawable.setBounds(0,0,size,size);
                    drawable.draw(canvas);
                    ByteArrayOutputStream bytes=new ByteArrayOutputStream();
                    bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY,84,bytes);
                    bitmap.recycle();
                    byte[] data=bytes.toByteArray();
                    try(FileOutputStream out=new FileOutputStream(file)){out.write(data);}
                    removeStalePackageIcons(dir,prefix,file.getName());
                    icon="data:image/webp;base64,"+Base64.encodeToString(data,Base64.NO_WRAP);
                }
                if(now-lastIconPruneAt>=ICON_PRUNE_INTERVAL_MS){
                    lastIconPruneAt=now;
                    pruneIconDiskCache(dir,now);
                }
            }catch(Exception ignored){}
            if(icon!=null)iconCache.put(pkg,icon);
            return icon;
        }
    }
    private static void removeStalePackageIcons(File dir,String prefix,String keepName){
        File[] files=dir.listFiles();
        if(files==null)return;
        for(File entry:files){
            String entryName=entry.getName();
            if(entryName.startsWith(prefix)&&entryName.endsWith(".webp")&&!entryName.equals(keepName))entry.delete();
        }
    }
    private static void pruneIconDiskCache(File dir,long now){
        File[] files=dir.listFiles();
        if(files==null||files.length==0)return;
        long totalBytes=0;
        int validCount=0;
        File[] valid=new File[files.length];
        for(File entry:files){
            if(!entry.isFile())continue;
            long len=entry.length();
            if(len<=0||!entry.getName().endsWith(".webp")||now-entry.lastModified()>ICON_DISK_MAX_AGE_MS){
                entry.delete();
                continue;
            }
            valid[validCount++]=entry;
            totalBytes+=len;
        }
        if(validCount<=ICON_DISK_MAX_FILES&&totalBytes<=ICON_DISK_MAX_BYTES)return;
        Arrays.sort(valid,0,validCount,Comparator.comparingLong(File::lastModified));
        int remaining=validCount;
        for(int i=0;i<validCount&&(remaining>ICON_DISK_MAX_FILES||totalBytes>ICON_DISK_MAX_BYTES);i++){
            long len=valid[i].length();
            if(valid[i].delete()){
                remaining--;
                totalBytes-=len;
            }
        }
    }
    void deliver(JSONObject message){
        if(app.destroyed)return;
        WebView target=web;
        app.runOnUiThread(()->{if(!app.destroyed&&target!=null&&web==target)target.evaluateJavascript("window.__acoDeliver&&window.__acoDeliver(JSON.parse("+JSONObject.quote(message.toString())+"))",null);});
    }
    void fullScreen(boolean enabled){
        immersive=enabled;if(app.contentFrame!=null)app.contentFrame.requestApplyInsets();
        app.setRequestedOrientation(enabled?ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE:ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        WindowInsetsController controller=app.getWindow().getInsetsController();
        if(controller!=null){if(enabled)controller.hide(WindowInsets.Type.systemBars());else controller.show(WindowInsets.Type.systemBars());}
    }
    public final class Bridge {
        final long generation=pageGeneration;
        boolean active(){return !app.destroyed&&web!=null&&generation==pageGeneration;}
        void ui(Runnable action){if(active())app.runOnUiThread(()->{if(active())action.run();});}
        @JavascriptInterface public void backupAllData(){ui(()->{if(app.dataTransfer!=null)app.dataTransfer.backup();});}
        @JavascriptInterface public void restoreAllData(){ui(()->{if(app.dataTransfer!=null)app.dataTransfer.restore();});}
        @JavascriptInterface public void openErrorLogs(){ui(app::openErrorLogs);}
        @JavascriptInterface public void clearAllData(){ui(()->app.askClearAllData(1));}
        @JavascriptInterface public void requestRecordListCache(String id,String key){
            if(!active()||id==null||!id.matches("[a-f0-9-]{12,48}"))return;
            try{
                app.worker.execute(()->{
                    if(!active())return;
                    String snapshot=app.recordListCache.read(key);
                    JSONObject result=new JSONObject();
                    try{result.put("id",id).put("event","result").put("errno",0).put("stdout",snapshot);}
                    catch(JSONException ignored){return;}
                    ui(()->deliver(result));
                });
            }catch(java.util.concurrent.RejectedExecutionException ignored){}
        }
        @JavascriptInterface public void writeRecordListCache(String key,String json){
            if(!active()||json==null||json.length()>32768)return;
            long generation=app.recordListCache.generation();
            try{app.worker.execute(()->{if(active())app.recordListCache.write(key,json,generation);});}
            catch(java.util.concurrent.RejectedExecutionException ignored){}
        }
        @JavascriptInterface public void clearRecordListCache(){if(active())app.recordListCache.clear();}
        @JavascriptInterface public void post(String text){if(active())app.startup.post(text,generation);}
        @JavascriptInterface public void requestDischargeNotificationPermission(){
            ui(()->app.requestDischargeNotificationPermission(allowed->{
                if(active())web.evaluateJavascript("window.__acoDischargeNotificationPermission?.("+allowed+")",null);
            }));
        }
        @JavascriptInterface public String beginChartExport(String name){return active()?app.chartExport.begin(name):"";}
        @JavascriptInterface public boolean appendChartExport(String token,String text){return active()&&app.chartExport.append(token,text);}
        @JavascriptInterface public boolean finishChartExport(String token){return active()&&app.chartExport.finish(token);}
        @JavascriptInterface public void cancelChartExport(String token){if(active())app.chartExport.cancel(token);}
        private void deliverAppIcons(String id,String payload){
            ui(()->web.evaluateJavascript("window.__acoAppIcons&&window.__acoAppIcons("+JSONObject.quote(id)+",JSON.parse("+JSONObject.quote(payload)+"))",null));
        }
        @JavascriptInterface public void requestAppIcons(String id,String json){
            if(!active()||id==null||!id.matches("[a-f0-9-]{1,48}"))return;
            if(json==null||json.length()>8192){deliverAppIcons(id,"{}");return;}
            try{
                iconWorker.execute(()->{
                    if(!active())return;
                    JSONObject result=new JSONObject();
                    try{
                        JSONArray packages=new JSONArray(json);
                        if(packages.length()<=200){
                            for(int i=0;i<packages.length();i++){
                                if(!active())return;
                                String pkg=packages.optString(i,"");
                                if(!pkg.matches("[A-Za-z0-9._]{1,200}"))continue;
                                String icon=appIcon(pkg);
                                if(icon!=null)result.put(pkg,icon);
                            }
                        }
                    }catch(Exception ignored){}
                    deliverAppIcons(id,result.toString());
                });
            }catch(java.util.concurrent.RejectedExecutionException ignored){deliverAppIcons(id,"{}");}
        }
        @JavascriptInterface public void fullScreen(boolean enabled){ui(()->WebViewHost.this.fullScreen(enabled));}
        @JavascriptInterface public void setDarkTheme(boolean enabled,boolean manual){ui(()->{
            android.content.SharedPreferences display=app.getSharedPreferences("display",android.content.Context.MODE_PRIVATE);
            if(manual)display.edit().putBoolean("manualDark",enabled).apply();
            else if(display.contains("manualDark"))display.edit().remove("manualDark").apply();
            applyThemeBars(enabled);
        });}
        @JavascriptInterface public boolean isSystemDark(){return app.systemDark();}
        @JavascriptInterface public String appVersionName(){
            if(!active())return "";
            try{return app.getPackageManager().getPackageInfo(app.getPackageName(),0).versionName;}
            catch(PackageManager.NameNotFoundException ignored){return "";}
        }
        @JavascriptInterface public String connectionStatus(){return app.startup.rootReady?"":app.startup.connectionStatus;}
        @JavascriptInterface public String takeInitialStatus(){return active()?app.startup.takeInitialStatus():"";}
        @JavascriptInterface public void repair(){ui(()->{destroy();app.startup.showInitialization();app.startup.initialize();});}
    }
    void back(){
        if(web==null){app.finish();return;}
        WindowInsets insets=web.getRootWindowInsets();
        if(insets!=null&&insets.isVisible(WindowInsets.Type.ime())){
            WindowInsetsController controller=app.getWindow().getInsetsController();
            if(controller!=null)controller.hide(WindowInsets.Type.ime());
            return;
        }
        if(backPending)return;backPending=true;WebView current=web;
        current.evaluateJavascript("(()=>{try{return typeof window.__acoBack==='function'?window.__acoBack():'wait';}catch{return 'wait';}})()",value->{
            if(app.destroyed||web!=current)return;
            // Loading, missing history and script errors must never exit a child page.
            if("\"home\"".equals(value))app.finish();
            current.postDelayed(()->{if(web==current)backPending=false;},200);
        });
    }
}
