package cn.astriafr.acobattery;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import cn.astriafr.acobattery.common.DischargeNotice;
import cn.astriafr.acobattery.common.AppMetadataRequest;

/** Private endpoint for the root recorder. SQLite files are always opened as the app. */
public final class DischargeNoticeProvider extends ContentProvider {
    @Override public boolean onCreate(){return true;}

    @Override public Bundle call(String method,String arg,Bundle extras){
        if(Binder.getCallingUid()!=0)throw new SecurityException("root required");
        boolean metadata=AppMetadataRequest.CACHE_ACTION.equals(method);
        if(!metadata&&!DischargeNotice.ACTION.equals(method))throw new IllegalArgumentException("Unsupported request");
        long caller=Binder.clearCallingIdentity();
        try{
            Bundle result=new Bundle();
            if(metadata){
                String pkg=extras.getString("pkg");
                byte[] png=extras.getByteArray("png");
                if(!AppMetadataRequest.validKey(pkg)||png!=null&&png.length>AppMetadataRequest.MAX_PNG_BYTES)
                    throw new IllegalArgumentException("Invalid app metadata");
                try(FrontStore store=new FrontStore(getContext(),"acol-front.db")){
                    store.saveApp(pkg,extras.getString("label"),png);
                }
                result.putBoolean("posted",true);
            }else result.putBoolean("posted",DischargeNotificationReceiver.deliver(getContext(),extras));
            return result;
        }finally{Binder.restoreCallingIdentity(caller);}
    }

    @Override public Cursor query(Uri uri,String[] projection,String selection,String[] args,String sortOrder){throw new UnsupportedOperationException();}
    @Override public String getType(Uri uri){throw new UnsupportedOperationException();}
    @Override public Uri insert(Uri uri,ContentValues values){throw new UnsupportedOperationException();}
    @Override public int delete(Uri uri,String selection,String[] args){throw new UnsupportedOperationException();}
    @Override public int update(Uri uri,ContentValues values,String selection,String[] args){throw new UnsupportedOperationException();}
}
