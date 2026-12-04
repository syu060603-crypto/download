package com.vodbox.downloader;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * App 自更新：从 public GitHub 仓库的 latest Release 取版本号与 APK 直链。
 *
 * 流程：check() 读 releases/latest → 比较本机 versionCode → 有新版则弹窗 →
 *       downloadAndInstall() 下载到私有目录 → FileProvider 授权 → 系统安装器。
 *
 * 注意：
 *  - 只接受 tag 为纯数字、且带 .apk 附件的 Release，避免误用别的 tag；
 *  - 安装最后一步必须用户手点（Android 不允许静默安装，除非系统签名/root）；
 *  - Android 8+ 首次需要「安装未知应用」授权，代码会引导去设置页。
 */
public final class Updater {
    private static final String TAG = "VodUpdater";

    // 公开仓库，无需 token；API 匿名调用有频率限制（约 60 次/小时），启动检查一次足够
    private static final String API_LATEST =
            "https://api.github.com/repos/syu060603-crypto/download/releases/latest";

    private static final ExecutorService POOL = Executors.newSingleThreadExecutor();

    /** 检查到的更新信息 */
    public static final class Info {
        public final int versionCode;
        public final String tag;
        public final String downloadUrl;
        public final String notes;

        Info(int versionCode, String tag, String downloadUrl, String notes) {
            this.versionCode = versionCode;
            this.tag = tag;
            this.downloadUrl = downloadUrl;
            this.notes = notes;
        }
    }

    public interface CheckCallback {
        void onUpdate(Info info);   // 发现新版本

        void onNoUpdate();          // 已是最新

        void onError(String message);
    }

    private Updater() {
    }

    /** 本机 versionCode（即 build.gradle 被 CI 覆盖后编译进去的值） */
    public static int currentVersionCode(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return pi.versionCode;
        } catch (Exception e) {
            Log.w(TAG, "currentVersionCode: " + e.getMessage());
            return -1;
        }
    }

    /** 异步检查更新，回调在主线程 */
    public static void check(Activity activity, CheckCallback cb) {
        POOL.execute(() -> {
            try {
                HttpURLConnection cn = (HttpURLConnection) new URL(API_LATEST).openConnection();
                cn.setConnectTimeout(12000);
                cn.setReadTimeout(12000);
                cn.setRequestProperty("Accept", "application/vnd.github+json");
                cn.setRequestProperty("User-Agent", "VodBox-Updater");
                int sc = cn.getResponseCode();
                if (sc != 200) {
                    cn.disconnect();
                    throw new IllegalStateException("HTTP " + sc + "（仓库不可访问？）");
                }
                String body;
                try (InputStream in = new BufferedInputStream(cn.getInputStream())) {
                    body = new String(readAll(in), "UTF-8");
                }
                cn.disconnect();

                JSONObject j = new JSONObject(body);
                String tag = j.optString("tag_name", "");
                int remote;
                try {
                    remote = Integer.parseInt(tag.trim());
                } catch (NumberFormatException e) {
                    throw new IllegalStateException("Release tag 不是数字：" + tag);
                }
                String notes = j.optString("body", "");

                // 取第一个 .apk 附件
                String url = null;
                JSONArray assets = j.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.getJSONObject(i);
                        String name = a.optString("name", "");
                        if (name.toLowerCase().endsWith(".apk")) {
                            url = a.optString("browser_download_url", null);
                            break;
                        }
                    }
                }
                if (url == null) throw new IllegalStateException("Release 里没有 APK 附件");

                int local = currentVersionCode(activity);
                final Info info = new Info(remote, tag, url, notes);
                activity.runOnUiThread(() -> {
                    if (local >= 0 && remote > local) cb.onUpdate(info);
                    else cb.onNoUpdate();
                });
            } catch (Exception e) {
                Log.w(TAG, "check failed: " + e.getMessage());
                String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                final String m = msg;
                activity.runOnUiThread(() -> cb.onError(m));
            }
        });
    }

    /** 弹窗提示新版本，确认后下载安装 */
    public static void prompt(Activity activity, Info info) {
        String body = (info.notes == null || info.notes.trim().isEmpty())
                ? "发现新版本 " + info.tag + "，是否下载安装？"
                : "发现新版本 " + info.tag + "\n\n" + info.notes + "\n\n下载并安装？";
        new AlertDialog.Builder(activity)
                .setTitle("有更新")
                .setMessage(body)
                .setPositiveButton("下载安装", (d, w) -> downloadAndInstall(activity, info))
                .setNegativeButton("稍后", null)
                .show();
    }

    /** 异步下载 APK 到私有目录，完成后拉起安装 */
    public static void downloadAndInstall(Activity activity, Info info) {
        Toast.makeText(activity, "开始下载更新包…", Toast.LENGTH_SHORT).show();
        POOL.execute(() -> {
            File dir = new File(activity.getFilesDir(), "update");
            if (!dir.exists() && !dir.mkdirs()) {
                fail(activity, "无法创建更新目录");
                return;
            }
            File apk = new File(dir, "update.apk");
            try {
                HttpURLConnection cn = (HttpURLConnection) new URL(info.downloadUrl).openConnection();
                cn.setInstanceFollowRedirects(true);
                cn.setConnectTimeout(20000);
                cn.setReadTimeout(30000);
                cn.setRequestProperty("User-Agent", "VodBox-Updater");
                int sc = cn.getResponseCode();
                if (sc != 200) {
                    cn.disconnect();
                    throw new IllegalStateException("下载失败 HTTP " + sc);
                }
                long contentLength = cn.getContentLengthLong();
                try (InputStream in = new BufferedInputStream(cn.getInputStream());
                     FileOutputStream out = new FileOutputStream(apk)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    long total = 0;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        total += n;
                    }
                    out.flush();
                    if (contentLength > 0 && total < contentLength) {
                        throw new IllegalStateException("下载不完整：" + total + "/" + contentLength);
                    }
                }
                cn.disconnect();
                if (!apk.exists() || apk.length() < 1024 * 1024) {
                    throw new IllegalStateException("安装包过小，可能下载异常");
                }
                activity.runOnUiThread(() -> install(activity, apk));
            } catch (Exception e) {
                Log.w(TAG, "download failed: " + e.getMessage());
                fail(activity, "更新下载失败：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
            }
        });
    }

    /** 拉起系统安装器（必须在主线程调用） */
    private static void install(Activity activity, File apk) {
        // Android 8+ 需要用户授权「安装未知应用」
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !activity.getPackageManager().canRequestPackageInstalls()) {
            new AlertDialog.Builder(activity)
                    .setTitle("需要安装权限")
                    .setMessage("系统要求先允许「安装未知应用」才能更新。点确定去设置里打开，再回来点一次更新即可。")
                    .setPositiveButton("去设置", (d, w) -> {
                        try {
                            Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
                            i.setData(Uri.parse("package:" + activity.getPackageName()));
                            activity.startActivity(i);
                        } catch (Exception e) {
                            Toast.makeText(activity, "打不开设置页，请手动到应用管理里允许安装未知应用", Toast.LENGTH_LONG).show();
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        try {
            Uri uri = FileProvider.getUriForFile(activity,
                    activity.getPackageName() + ".fileprovider", apk);
            Intent intent = new Intent(Intent.ACTION_INSTALL_PACKAGE);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (Exception e) {
            Log.e(TAG, "install failed: " + e.getMessage());
            Toast.makeText(activity, "拉起安装失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private static void fail(Activity activity, String msg) {
        activity.runOnUiThread(() -> Toast.makeText(activity, msg, Toast.LENGTH_LONG).show());
    }

    private static byte[] readAll(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }
}
