package cn.astriafr.acobattery.common;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.*;

/** Private files belonging to the old embedded browser. Never match by substring. */
public final class WebViewProfile {
    private WebViewProfile() {}
    private static final Set<String> PATHS = new LinkedHashSet<>(Arrays.asList(
        "app_webview", "no_backup/.webview", "cache/WebView",
        "shared_prefs/WebViewChromiumPrefs.xml", "shared_prefs/WebViewChromiumPrefs.xml.bak",
        "shared_prefs/WebViewChromiumPrefsConfig.xml", "shared_prefs/WebViewChromiumPrefsConfig.xml.bak"
    ));
    static {
        for (String db : Arrays.asList("webview.db", "webviewCache.db"))
            for (String suffix : Arrays.asList("", "-journal", "-wal", "-shm"))
                PATHS.add("databases/" + db + suffix);
    }

    static boolean contains(String relative) {
        return PATHS.contains(relative) || relative.startsWith("app_webview/");
    }

    public static boolean needsImport(File app) throws IOException {
        File profile = new File(app, "app_webview");
        if (Files.notExists(profile.toPath(), LinkOption.NOFOLLOW_LINKS)) return false;
        if (Files.isSymbolicLink(profile.toPath())) throw new IOException("WebView 目录异常");
        String[] names = profile.list();
        if (names == null) throw new IOException("无法读取 WebView 目录");
        for (String name : names) if (!name.equals("BrowserMetrics-spare.pma")) return true;
        return false;
    }

    // Only called before Chromium starts. A parent link must not redirect deletion.
    public static void retire(File app, DataArchive.Guard verify) throws Exception {
        boolean verified = false;
        for (String name : PATHS) {
            File target = new File(app, name);
            if (Files.isSymbolicLink(target.getParentFile().toPath()))
                throw new IOException("WebView 清理目录异常");
            if (Files.notExists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) continue;
            if (!verified) {
                verify.check();
                verified = true;
            }
            DataArchive.removeTree(app, target);
        }
    }
}
