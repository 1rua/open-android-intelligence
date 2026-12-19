import android.app.usage.StorageStats;
import android.app.usage.StorageStatsManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Looper;
import android.os.Process;
import java.io.FileInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** 仅在 ADB shell 进程运行。查询安装包及系统统计，不进入 App 进程或读取其私有文件。 */
public final class InstalledApkStorageProbe {
    private static final String PACKAGE = "com.openandroidintelligence.mobile";

    public static void main(String[] args) throws Exception {
        String target = args.length == 0 ? PACKAGE : PACKAGE + ".verification356";
        Context context = shellContext();
        PackageManager manager = context.getPackageManager();
        PackageInfo info = manager.getPackageInfo(target, 0);
        ApplicationInfo app = info.applicationInfo;
        if (app.splitSourceDirs != null && app.splitSourceDirs.length != 0) {
            throw new IllegalStateException("发现拆分安装包，无法和单个分发 APK 对照");
        }
        String digest = sha256(app.sourceDir);
        StorageStats stats = context.getSystemService(StorageStatsManager.class)
                .queryStatsForPackage(app.storageUuid, target, Process.myUserHandle());
        PackageInfo current = manager.getPackageInfo(target, 0);
        if (info.lastUpdateTime != current.lastUpdateTime || !app.sourceDir.equals(current.applicationInfo.sourceDir)) {
            throw new IllegalStateException("统计期间发生安装变更");
        }
        System.out.println(snapshot(info, digest, stats));
    }

    // app_process 没有应用上下文，仅在引导阶段通过系统入口获取 shell 自身的上下文。
    @SuppressWarnings("deprecation")
    private static Context shellContext() throws ReflectiveOperationException, PackageManager.NameNotFoundException {
        Looper.prepareMainLooper();
        Class<?> type = Class.forName("android.app.ActivityThread");
        Object thread = type.getMethod("systemMain").invoke(null);
        Context system = (Context) type.getMethod("getSystemContext").invoke(thread);
        return system.createPackageContext("com.android.shell", 0);
    }

    private static String sha256(String path) throws IOException, NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (FileInputStream input = new FileInputStream(path)) {
            byte[] buffer = new byte[65536];
            int length;
            while ((length = input.read(buffer)) != -1) digest.update(buffer, 0, length);
        }
        StringBuilder hex = new StringBuilder();
        for (byte value : digest.digest()) hex.append(String.format("%02x", value));
        return hex.toString();
    }

    private static JSONObject snapshot(PackageInfo info, String digest, StorageStats stats) throws JSONException {
        int flags = info.applicationInfo.flags;
        return new JSONObject()
                .put("packageName", info.packageName)
                .put("versionName", info.versionName)
                .put("versionCode", info.getLongVersionCode())
                .put("debuggable", (flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0)
                .put("stopped", (flags & ApplicationInfo.FLAG_STOPPED) != 0)
                .put("sha256", digest)
                .put("sdk", Build.VERSION.SDK_INT)
                .put("supportedAbis", new JSONArray(Build.SUPPORTED_ABIS))
                .put("firstInstallTime", info.firstInstallTime)
                .put("lastUpdateTime", info.lastUpdateTime)
                .put("appBytes", stats.getAppBytes())
                .put("dataBytes", stats.getDataBytes())
                .put("cacheBytes", stats.getCacheBytes());
    }
}
