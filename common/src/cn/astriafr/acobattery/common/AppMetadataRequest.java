package cn.astriafr.acobattery.common;

import java.util.regex.Pattern;

/** Accept package identifiers only, never paths or user IDs. */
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
}
