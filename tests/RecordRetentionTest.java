package cn.astriafr.acobattery.daemon;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import java.io.IOException;
import org.json.JSONArray;
import org.json.JSONObject;

/** SQLite-backed tests on synthetic data only. */
public final class RecordRetentionTest {
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }

    private static long count(SQLiteDatabase db, String table, String where) {
        try (Cursor c = db.rawQuery("SELECT COUNT(*) FROM " + table + " WHERE " + where, null)) {
            check(c.moveToFirst());
            return c.getLong(0);
        }
    }

    private static JSONObject call(RecordRetention retention, String action, Object... args) throws Exception {
        return retention.dispatch(action, new JSONArray(args), new JSONObject());
    }

    public static void main(String[] unused) throws Exception {
        try (SQLiteDatabase db = SQLiteDatabase.create(null)) {
            RecordRetention.initRuntime(db);
            db.execSQL("CREATE TABLE sessions(id INTEGER PRIMARY KEY,start_wall INTEGER,active INTEGER NOT NULL)");
            String fresh = new RecordRetention(db).generation();
            check(fresh.matches("[a-f0-9]{32}"));
            RecordRetention.initRuntime(db);
            check(fresh.equals(new RecordRetention(db).generation()));
        }
        try (SQLiteDatabase db = SQLiteDatabase.create(null)) {
            db.execSQL("CREATE TABLE sessions(id INTEGER PRIMARY KEY,start_wall INTEGER,active INTEGER NOT NULL)");
            db.execSQL("INSERT INTO sessions VALUES(1,1,0),(2,2,0),(3,3,0),(4,4,0),(5,5,1)");
            RecordRetention.initRuntime(db);
            RecordRetention r = new RecordRetention(db);
            check(r.generation().isEmpty());
            String where = "active=0 AND " + RecordRetention.NOT_FAVORITE;
            r.finishSmall(1,where);
            r.finishSmall(2,where);
            r.finishSmall(5,where);
            check(count(db,"sessions","1")==5);
            r = new RecordRetention(db);
            check(call(r,"sync_record_favorites","1,3").getInt("removed")==1);
            check(count(db,"sessions","id IN (1,3,4,5)")==4);
            check(count(db,"sessions","id=2")==0);
            r.finishSmall(3,where);
            r.finishSmall(4,where);
            check(count(db,"sessions","id IN (1,3,5)")==3 && count(db,"sessions","id=4")==0);
            check(call(r,"sync_record_favorites","3").getInt("removed")==0);
            check(count(db,"sessions","id=1")==1);
        }
        try (SQLiteDatabase db = SQLiteDatabase.create(null)) {
            db.execSQL("PRAGMA foreign_keys=ON");
            db.execSQL("CREATE TABLE runtime(key TEXT PRIMARY KEY,value TEXT NOT NULL)");
            db.execSQL("CREATE TABLE sessions(id INTEGER PRIMARY KEY,start_wall INTEGER,active INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE samples(session INTEGER REFERENCES sessions(id) ON DELETE CASCADE)");
            db.execSQL("CREATE TABLE battery_history(source_session INTEGER PRIMARY KEY)");
            RecordRetention retention = new RecordRetention(db);
            for (int i=1; i<=35; i++) db.execSQL("INSERT INTO sessions VALUES(?,?,?)",
                new Object[]{i, i <= 3 ? 1 : i, i==35 ? 1 : 0});
            db.execSQL("INSERT INTO samples VALUES(2),(3),(4)");
            db.execSQL("INSERT INTO battery_history VALUES(2)");
            check(call(retention, "record_retention").getInt("limit")==0);
            check(!call(retention, "record_retention").getBoolean("ready"));
            check(retention.prune()==0);
            try {
                call(retention, "set_record_retention", 29, 0, "-");
                throw new AssertionError("invalid limit accepted");
            } catch (IOException expected) {}
            call(retention, "sync_record_favorites", "1");
            check(call(retention, "preview_record_retention", 30, "1,4").getInt("remove")==2);
            check(count(db,"record_retention_favorites","session=4")==0);
            check(count(db,"sessions","1")==35);
            check(call(retention,"set_record_retention",30,1,"1,4").getBoolean("needsConfirmation"));
            check(call(retention,"record_retention").getInt("limit")==0);
            check(count(db,"sessions","1")==35);
            check(call(retention,"set_record_retention",30,2,"1,4").getInt("removed")==2);
            check(count(db,"sessions","id IN (2,3)")==0);
            check(count(db,"sessions","id IN (1,4,35)")==3);
            check(count(db,"samples","1")==1);
            check(count(db,"battery_history","source_session=2")==1);
            db.execSQL("INSERT INTO sessions VALUES(36,36,0)");
            db.execSQL("INSERT INTO sessions VALUES(37,37,1)");
            retention = new RecordRetention(db);
            check(retention.prune()==1);
            check(count(db,"sessions","id=5")==0);
            check(count(db,"sessions","active=1")==2);
            check(count(db,"sessions","active=0 AND "+RecordRetention.NOT_FAVORITE)==30);
            String token="123456789abcdef0123456789abcdef0";
            check(call(retention,"stage_record_favorites",token,0,"1").getInt("staged")==1);
            try {
                call(retention,"sync_record_favorites","@"+token+":2");
                throw new AssertionError("partial upload accepted");
            } catch (IOException expected) {}
            check(count(db,"record_retention_favorites","session=4")==1);
            call(retention,"stage_record_favorites",token,0,"1");
            call(retention,"stage_record_favorites",token,1,"4,37");
            call(retention,"sync_record_favorites","@"+token+":3");
            check(count(db,"record_retention_favorites","1")==3);
            try {
                call(retention,"sync_record_favorites","1,99","99");
                throw new AssertionError("starring a deleted record accepted");
            } catch (IOException expected) {}
            check(count(db,"record_retention_favorites","1")==3);
            call(retention,"set_record_retention",0,0,"-");
            check(call(retention,"record_retention").getInt("limit")==0);
            db.execSQL("INSERT INTO sessions VALUES(38,38,0)");
            check(retention.prune()==0);
            check(count(db,"sessions","id=38")==1);
        }
        System.out.println("RecordRetention: oldest ordering, favorites, active sessions, confirmation, restart and sync passed");
    }
}
