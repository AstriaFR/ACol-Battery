package cn.astriafr.acobattery.common;

import java.util.regex.Pattern;

/** RPCs take plain package names. Usage rows and metadata caches also distinguish clones. */
public final class AppMetadataRequest {
    private AppMetadataRequest(){}
    public static final int SIZE=128;
    public static final int LABEL_BATCH=16;
    public static final String CACHE_ACTION="cache_app_metadata";
    public static final int MAX_PNG_BYTES=96*1024;
    private static final Pattern PACKAGE=Pattern.compile("[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z][a-zA-Z0-9_]*)*");

    public static boolean valid(String pkg){
        return pkg!=null && pkg.length()<=255 && PACKAGE.matcher(pkg).matches();
    }
    public static int cloneUser(String key){
        if(key==null||key.length()>261)return 0;
        int at=key.lastIndexOf('@');
        if(at<=0||at+1==key.length()||key.length()-at>6||key.charAt(at+1)=='0')return 0;
        int user=0;
        for(int i=at+1;i<key.length();i++){
            char c=key.charAt(i);
            if(c<'0'||c>'9')return 0;
            user=user*10+c-'0';
        }
        return user<=Integer.MAX_VALUE/100000&&valid(key.substring(0,at))?user:0;
    }
    public static boolean validKey(String key){return valid(key)||cloneUser(key)>0;}
    public static String packageName(String key){
        return cloneUser(key)>0?key.substring(0,key.lastIndexOf('@')):key;
    }
    public static String displayName(String key,String label){
        if(cloneUser(key)==0)return label;
        String name=key.equals(label)?packageName(key):label;
        return name.endsWith("（分身）")?name:name+"（分身）";
    }
}
