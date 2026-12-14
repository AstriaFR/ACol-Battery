package cn.astriafr.acobattery;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

/** Real bridge reader/writer handshake with an in-memory process, without su. */
public final class RootSessionStartupTest {
    static void check(boolean value,String text){if(!value)throw new AssertionError(text);}
    static final class Shell extends Process {
        final PipedInputStream output=new PipedInputStream(),commands=new PipedInputStream();
        final PipedOutputStream send,toCommands;final List<String> received=Collections.synchronizedList(new ArrayList<>());
        final boolean fail;volatile boolean exited;
        Shell(boolean fail)throws IOException{this(fail,false);}
        Shell(boolean fail,boolean drop)throws IOException{
            this.fail=fail;send=new PipedOutputStream(output);toCommands=new PipedOutputStream(commands);
            Thread server=new Thread(()->{
                try(BufferedReader in=new BufferedReader(new InputStreamReader(commands,"UTF-8"));PrintWriter out=new PrintWriter(new OutputStreamWriter(send,"UTF-8"),true)){
                    String line;while((line=in.readLine())!=null){
                        received.add(line);
                        if(line.startsWith("exec env "))out.println("{\"event\":\"ready\"}");
                        else{
                            JSONObject request=new JSONObject(line);String id=request.getString("id");
                            if(request.optString("action").equals("initialize")){
                                if(drop)return;
                                out.println(new JSONObject().put("id",id).put("event","startup_phase").put("message","正在连接后台…"));
                                out.println(fail?new JSONObject().put("id",id).put("event","result").put("message","后台无法启动。").put("diagnostics","full technical cause")
                                    :new JSONObject().put("id",id).put("event","startup_ready").put("status",new JSONObject().put("ok",true).put("frameworkHealthy",true).put("reading",new JSONObject().put("pct",67))));
                            }else{
                                JSONObject result=new JSONObject().put("ok",true);
                                if(request.optString("action").equals("install_boot_entry"))result.put("bootEntryError","Read-only file system");
                                out.println(new JSONObject().put("id",id).put("event","result").put("errno",0).put("stdout",result.toString()));
                            }
                        }
                    }
                }catch(Exception ignored){}finally{exited=true;}
            });server.setDaemon(true);server.start();
        }
        public OutputStream getOutputStream(){return toCommands;}
        public InputStream getInputStream(){return output;}
        public InputStream getErrorStream(){return new ByteArrayInputStream(new byte[0]);}
        public int waitFor()throws InterruptedException{while(!exited)Thread.sleep(1);return 0;}
        public int exitValue(){if(!exited)throw new IllegalThreadStateException();return 0;}
        public void destroy(){try{toCommands.close();}catch(IOException ignored){}try{output.close();}catch(IOException ignored){}exited=true;}
    }

    public static void main(String[] args)throws Exception{
        Shell shell=new Shell(false);List<String> phases=new ArrayList<>();CountDownLatch delivered=new CountDownLatch(1);
        try(RootSession root=new RootSession(shell)){
            JSONObject status=root.connect(message->{if(message.optString("id").equals("regular"))delivered.countDown();},phases::add,true);
            check(status.optBoolean("frameworkHealthy"),"Final status not returned for startup notices");
            check(status.getJSONObject("reading").getInt("pct")==67,"First reading missing from startup status");
            check(phases.size()==1,"Missing startup feedback");
            check(shell.received.get(0).startsWith("exec env "),"A second helper process was started");
            JSONObject request=new JSONObject(shell.received.get(1));check(request.getBoolean("commit"),"Update was not committed through handshake");
            root.restoreUpgradeDefaults(28039,true);
            JSONObject upgrade=new JSONObject(shell.received.get(2));
            check(upgrade.getString("action").equals("restore_upgrade_defaults")&&upgrade.getLong("versionCode")==28039
                &&upgrade.getBoolean("updatedInstall")&&upgrade.getString("id").startsWith("native-"),"Installed version was not sent through the native upgrade request");
            root.installBootEntry(status);
            check(status.optBoolean("ok")&&status.has("bootEntryError"),"Boot entry failure must retain recorder readiness");
            root.request(new JSONObject().put("id","regular"));check(delivered.await(2,TimeUnit.SECONDS),"Frontend messages not delivered after startup");
            check(root.api("settings").getBoolean("ok"),"Native API response lost to event callback");
        }
        try(RootSession root=new RootSession(new Shell(true))){
            try{root.connect(message->{},text->{},false);throw new AssertionError("Failure accepted as ready");}
            catch(RootSession.CommandFailure failure){check(failure.getMessage().equals("后台无法启动。")&&failure.diagnostics.equals("full technical cause"),"Failure cause/diagnostics lost");}
        }
        try(RootSession root=new RootSession(new Shell(false,true))){
            try{root.connect(message->{},text->{},false);throw new AssertionError("Disconnected broker accepted as ready");}
            catch(IOException failure){check(failure.getMessage().contains("断开"),"Broker EOF must complete handshake with direct cause");}
        }
        int exported=0;
        for(java.lang.reflect.Method method:LegacyImport.class.getDeclaredMethods())
            if(method.isAnnotationPresent(android.webkit.JavascriptInterface.class)){
                check(java.lang.reflect.Modifier.isPublic(method.getModifiers()),"Native bridge method is not public: "+method.getName());
                check(java.util.Arrays.asList("part","finish","fail").contains(method.getName()),"Unexpected migration API");exported++;
            }
        check(exported==3,"No @JavascriptInterface methods found on LegacyImport");
        System.out.println("Root startup: handshake, phase feedback, response/event routing, failure diagnostics and bridge visibility passed");
    }
}
