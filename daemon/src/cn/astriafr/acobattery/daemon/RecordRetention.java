package cn.astriafr.acobattery.daemon;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Persists a mirror of frontend favorites so pruning is safe with no frontend connected. */
final class RecordRetention {
    private static final String LIMIT = "record_retention_limit_v1";
    private static final String SYNCED = "record_retention_favorites_v1";
    private static final String TABLE = "record_retention_favorites";
    private static final String GENERATION = "record_generation_v1";
    private static final String PENDING = "record_retention_pending";
    static final String NOT_FAVORITE = "NOT EXISTS(SELECT 1 FROM " + TABLE + " WHERE session=sessions.id)";
    private static final String ELIGIBLE = "active=0 AND " + NOT_FAVORITE;
    private static final int MAX_STAGED = 100_000;
    private static final int OPEN_UPLOADS = 4;
    private static final long STAGE_LIFETIME_MS = 60_000;
    private final SQLiteDatabase db;
    private final Map<String, Upload> uploads = new LinkedHashMap<>();

    private static final class Upload {
        final Set<Long> ids = new LinkedHashSet<>();
        long expires;
    }

    // Called before sessions is created. Older databases without a generation must
    // keep their existing frontend data, including favorites still in WebView.
    static void initRuntime(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS runtime(key TEXT PRIMARY KEY,value TEXT NOT NULL) WITHOUT ROWID");
        db.execSQL("INSERT OR IGNORE INTO runtime(key,value) SELECT ?,lower(hex(randomblob(16)))"
            + " WHERE NOT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='sessions')",
            new Object[]{GENERATION});
    }

    RecordRetention(SQLiteDatabase db) {
        this.db = db;
        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE + "(session INTEGER PRIMARY KEY REFERENCES sessions(id) ON DELETE CASCADE)");
        db.execSQL("CREATE TABLE IF NOT EXISTS " + PENDING + "(session INTEGER PRIMARY KEY REFERENCES sessions(id) ON DELETE CASCADE)");
    }

    static boolean handles(String action) {
        return "record_retention".equals(action) || "preview_record_retention".equals(action)
            || "set_record_retention".equals(action) || "sync_record_favorites".equals(action)
            || "stage_record_favorites".equals(action);
    }

    static void validateCommand(String[] words) throws IOException {
        switch (words[0]) {
            case "record_retention":
                if (words.length == 1) return;
                break;
            case "stage_record_favorites":
                if (words.length == 4 && words[1].matches("[a-f0-9]{32}")) {
                    number(words[2]);
                    if (!favorites(words[3]).isEmpty()) return;
                }
                break;
            case "sync_record_favorites":
                if (words.length == 2 || words.length == 3) {
                    validateFavoritesArg(words[1]);
                    if (words.length == 3) favoriteId(words[2]);
                    return;
                }
                break;
            case "preview_record_retention":
                if (words.length == 3) { checkedLimit(words[1]); validateFavoritesArg(words[2]); return; }
                break;
            case "set_record_retention":
                if (words.length == 4) { checkedLimit(words[1]); number(words[2]); validateFavoritesArg(words[3]); return; }
                break;
            default: break;
        }
        throw new IOException("记录上限参数无效。");
    }

    private static int number(String text) throws IOException {
        try {
            if (text.isEmpty() || text.length() > 10 || !text.matches("[0-9]+")) throw new NumberFormatException();
            return Integer.parseInt(text);
        } catch (NumberFormatException invalid) {
            throw new IOException("记录上限参数无效。");
        }
    }

    private static boolean validLimit(int value) { return value == 0 || value >= 30 && value <= 1000; }

    private static int checkedLimit(String text) throws IOException {
        int value = number(text);
        if (!validLimit(value)) throw new IOException("最大记录数量须为 30–1000，或无上限。");
        return value;
    }

    private static void validateFavoritesArg(String token) throws IOException {
        if (token.startsWith("@")) {
            if (!token.matches("@[a-f0-9]{32}:[0-9]{1,6}")) throw new IOException("收藏同步参数无效。");
            return;
        }
        favorites(token);
    }

    private int stage(String key, int offset, Set<Long> chunk) throws IOException {
        long now = android.os.SystemClock.elapsedRealtime();
        Iterator<Upload> old = uploads.values().iterator();
        while (old.hasNext()) if (old.next().expires <= now) old.remove();
        Upload u = uploads.get(key);
        if (offset == 0) {
            if (u == null && uploads.size() >= OPEN_UPLOADS) throw new IOException("收藏同步繁忙，请重试。");
            u = new Upload();
            uploads.put(key, u);
        }
        if (u == null || u.ids.size() != offset || offset > MAX_STAGED - chunk.size())
            throw new IOException("收藏同步不完整，请重试。");
        for (long id : chunk) if (u.ids.contains(id)) throw new IOException("收藏同步序号无效。");
        u.ids.addAll(chunk);
        u.expires = now + STAGE_LIFETIME_MS;
        return u.ids.size();
    }

    private Set<Long> takeFavorites(String token) throws IOException {
        if (!token.startsWith("@")) return favorites(token);
        Upload u = uploads.remove(token.substring(1, 33));
        if (u == null || u.expires <= android.os.SystemClock.elapsedRealtime()
            || u.ids.size() != number(token.substring(34)))
            throw new IOException("收藏同步不完整，请重试。");
        return u.ids;
    }

    private static Set<Long> favorites(String csv) throws IOException {
        Set<Long> ids = new LinkedHashSet<>();
        if ("-".equals(csv)) return ids;
        if (csv.length() > 6000 || csv.isEmpty()) throw new IOException("收藏记录参数无效。");
        for (String part : csv.split(",", -1)) {
            ids.add(favoriteId(part));
        }
        return ids;
    }

    private static long favoriteId(String id) throws IOException {
        try {
            if (!id.matches("[1-9][0-9]{0,18}")) throw new NumberFormatException();
            return Long.parseLong(id);
        } catch (NumberFormatException invalid) {
            throw new IOException("收藏记录参数无效。");
        }
    }

    boolean ready() { return "1".equals(RecordStore.runtimeValue(db, SYNCED)); }
    String generation() { return RecordStore.runtimeValue(db, GENERATION); }

    // Recovery can finalize an old session before the first native favorites sync.
    // Defer precisely those candidates, never reapply the threshold to all history.
    void finishSmall(long id, String where) {
        if (ready()) db.delete("sessions", "id=? AND " + where, new String[]{Long.toString(id)});
        else db.execSQL("INSERT OR IGNORE INTO " + PENDING + "(session) SELECT id FROM sessions WHERE id=? AND " + where,
            new Object[]{id});
    }

    private int releasePending() {
        int removed = db.delete("sessions", "id IN (SELECT session FROM " + PENDING + ") AND " + ELIGIBLE, null);
        db.delete(PENDING, null, null);
        return removed;
    }

    private int limit() {
        try {
            int value = Integer.parseInt(RecordStore.runtimeValue(db, LIMIT));
            return validLimit(value) ? value : 0;
        } catch (NumberFormatException invalid) {
            return 0;
        }
    }

    void resetLimit() { db.delete("runtime", "key=?", new String[]{LIMIT}); }

    private void replaceFavorites(Set<Long> ids) {
        // Ignore stale IDs (for example, records previously deleted manually).
        Set<Long> existing = new LinkedHashSet<>();
        try (Cursor cursor = db.rawQuery("SELECT session FROM " + TABLE, null)) {
            while (cursor.moveToNext()) existing.add(cursor.getLong(0));
        }
        if (existing.equals(ids) && ready()) return;
        try (android.database.sqlite.SQLiteStatement remove = db.compileStatement("DELETE FROM " + TABLE + " WHERE session=?");
             android.database.sqlite.SQLiteStatement insert = db.compileStatement(
                 "INSERT INTO " + TABLE + "(session) SELECT id FROM sessions WHERE id=?")) {
            for (long id : existing) if (!ids.contains(id)) {
                remove.bindLong(1, id);
                remove.executeUpdateDelete();
            }
            for (long id : ids) if (!existing.contains(id)) {
                insert.bindLong(1, id);
                insert.executeInsert();
            }
        }
        db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES(?,'1')", new Object[]{SYNCED});
    }

    private long excess(int cap) {
        if (cap == 0) return 0;
        try (Cursor cursor = db.rawQuery("SELECT COUNT(*) FROM sessions WHERE " + ELIGIBLE, null)) {
            if (!cursor.moveToFirst()) throw new IllegalStateException("无法读取记录数量。");
            return Math.max(0, cursor.getLong(0) - cap);
        }
    }

    private int removeOldest(long count) {
        if (count == 0) return 0;
        return db.delete("sessions", "id IN (SELECT id FROM sessions WHERE " + ELIGIBLE
            + " ORDER BY start_wall ASC,id ASC LIMIT ?)", new String[]{Long.toString(count)});
    }

    /** Called under the recorder mutex after a session is finalized. */
    int prune() {
        int cap = limit();
        if (cap == 0 || !ready()) return 0;
        db.beginTransaction();
        try {
            int removed = removeOldest(excess(cap));
            db.setTransactionSuccessful();
            return removed;
        } finally {
            db.endTransaction();
        }
    }

    JSONObject dispatch(String action, JSONArray args, JSONObject out) throws Exception {
        String[] words = new String[args.length() + 1];
        words[0] = action;
        for (int i = 1; i < words.length; i++) words[i] = args.getString(i - 1);
        validateCommand(words);
        if ("record_retention".equals(action)) return out.put("limit", limit()).put("ready", ready())
            .put("generation", generation());
        if ("stage_record_favorites".equals(action))
            return out.put("staged", stage(words[1], number(words[2]), favorites(words[3])));
        boolean sync = "sync_record_favorites".equals(action);
        boolean preview = "preview_record_retention".equals(action);
        int cap = sync ? 0 : checkedLimit(words[1]);
        int approved = sync || preview ? 0 : number(words[2]);
        Set<Long> ids = takeFavorites(words[sync ? 1 : words.length - 1]);
        db.beginTransaction();
        try {
            if (sync && words.length == 3) {
                long id = favoriteId(words[2]);
                try (Cursor record = db.rawQuery("SELECT id FROM sessions WHERE id=?", new String[]{words[2]})) {
                    if (!ids.contains(id) || !record.moveToFirst()) throw new IOException("记录不存在或已删除。");
                }
            }
            replaceFavorites(ids);
            if (sync) {
                int removed = releasePending();
                db.setTransactionSuccessful();
                return out.put("ready", true).put("removed", removed);
            }
            long remove = excess(cap);
            out.put("remove", remove);
            if (preview) return out;
            if (remove > approved)
                return out.put("limit", limit()).put("removed", 0).put("needsConfirmation", true);
            if (cap == 0) resetLimit();
            else db.execSQL("INSERT OR REPLACE INTO runtime(key,value) VALUES(?,?)", new Object[]{LIMIT, Integer.toString(cap)});
            int removed = removeOldest(remove);
            out.put("limit", cap).put("removed", removed).put("needsConfirmation", false);
            db.setTransactionSuccessful();
            return out;
        } finally {
            // Preview and a changed count must leave the limit, favorites, and records untouched.
            db.endTransaction();
        }
    }
}
