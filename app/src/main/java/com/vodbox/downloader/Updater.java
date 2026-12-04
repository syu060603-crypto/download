package com.vodbox.downloader;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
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
import java.util.Arrays;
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

    /** 更新包固定覆盖同一个文件；启动时清掉超过 10 分钟的旧包，避免长期占空间 */
    private static final long STALE_APK_MS = 10 * 60 * 1000L;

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

    /**
     * 清理上一次更新留下的安装包。
     * 下载始终写同一个 files/update/update.apk，不会按版本累积；
     * 这里只删除超过 10 分钟的旧文件，避免误删正在交给系统安装器的包。
     */
    public static void cleanupStaleDownload(Context context) {
        POOL.execute(() -> {
            try {
                File apk = new File(new File(context.getFilesDir(), "update"), "update.apk");
                if (apk.isFile() && System.currentTimeMillis() - apk.lastModified() > STALE_APK_MS) {
                    apk.delete();
                }
            } catch (Exception e) {
                Log.w(TAG, "cleanup update apk failed: " + e.getMessage());
            }
        });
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

    /** 异步下载 APK 到私有目录，显示进度，完成后拉起安装 */
    public static void downloadAndInstall(Activity activity, Info info) {
        File dir = new File(activity.getFilesDir(), "update");
        if (!dir.exists() && !dir.mkdirs()) {
            fail(activity, "无法创建更新目录");
            return;
        }
        final File apk = new File(dir, "update.apk");
        showProgress(activity, apk);
        POOL.execute(() -> {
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
                long lastUi = 0;
                try (InputStream in = new BufferedInputStream(cn.getInputStream());
                     FileOutputStream out = new FileOutputStream(apk)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    long total = 0;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        total += n;
                        long now = SystemClock.elapsedRealtime();
                        if (now - lastUi >= 150 || (contentLength > 0 && total >= contentLength)) {
                            lastUi = now;
                            publishProgress(activity, total, contentLength);
                        }
                    }
                    out.flush();
                    publishProgress(activity, total, contentLength);
                    if (contentLength > 0 && total < contentLength) {
                        throw new IllegalStateException("下载不完整：" + total + "/" + contentLength);
                    }
                }
                cn.disconnect();
                if (!apk.exists() || apk.length() < 1024 * 1024) {
                    throw new IllegalStateException("安装包过小，可能下载异常");
                }
                activity.runOnUiThread(() -> {
                    dismissProgress();
                    if (!sameSignature(activity, apk)) {
                        // 签名不一致的包无法安装，直接删掉释放空间
                        apk.delete();
                        showSignatureMismatch(activity, info);
                        return;
                    }
                    install(activity, apk);
                });
            } catch (Exception e) {
                Log.w(TAG, "download failed: " + e.getMessage());
                // 删除半截文件，避免残留
                try {
                    if (apk.exists()) apk.delete();
                } catch (Exception ignored) {
                    /* noop */
                }
                fail(activity, "更新下载失败：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
            }
        });
    }

    // ---------------------------------------------------------------- 下载进度

    private static AlertDialog progressDialog;
    private static ProgressBar progressBar;
    private static TextView progressText;

    private static void showProgress(Activity activity, File apk) {
        activity.runOnUiThread(() -> {
            if (activity.isFinishing()) return;
            int pad = (int) (18 * activity.getResources().getDisplayMetrics().density);
            LinearLayout box = new LinearLayout(activity);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(pad, pad / 2, pad, 0);

            progressText = new TextView(activity);
            progressText.setText("正在连接下载服务器…");
            progressText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            box.addView(progressText);

            progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
            progressBar.setMax(100);
            progressBar.setProgress(0);
            progressBar.setIndeterminate(true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = pad / 2;
            box.addView(progressBar, lp);

            TextView path = new TextView(activity);
            path.setText("保存到应用私有目录（同名文件，每次覆盖，不会累积）：\n" + apk.getAbsolutePath());
            path.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            path.setTextColor(0xFF888888);
            path.setPadding(0, pad / 2, 0, 0);
            box.addView(path);

            progressDialog = new AlertDialog.Builder(activity)
                    .setTitle("正在下载更新包")
                    .setView(box)
                    .setCancelable(false)
                    .create();
            progressDialog.show();
        });
    }

    private static void publishProgress(Activity activity, long done, long total) {
        int pct = total > 0 ? (int) Math.min(100, done * 100 / total) : 0;
        activity.runOnUiThread(() -> {
            if (progressBar == null || progressText == null) return;
            if (total > 0) {
                progressBar.setIndeterminate(false);
                progressBar.setProgress(pct);
                progressText.setText(pct + "%  ·  " + fmtSize(done) + " / " + fmtSize(total));
            } else {
                progressBar.setIndeterminate(true);
                progressText.setText("已下载 " + fmtSize(done));
            }
        });
    }

    /** 必须在主线程调用 */
    private static void dismissProgress() {
        try {
            if (progressDialog != null) progressDialog.dismiss();
        } catch (Exception e) {
            /* noop */
        }
        progressDialog = null;
        progressBar = null;
        progressText = null;
    }

    private static String fmtSize(long n) {
        if (n < 1024) return n + " B";
        double v = n;
        String[] units = {"KB", "MB", "GB"};
        for (String unit : units) {
            v /= 1024;
            if (v < 1024) return String.format(java.util.Locale.US, "%.1f %s", v, unit);
        }
        return String.format(java.util.Locale.US, "%.1f TB", v / 1024);
    }

    // ---------------------------------------------------------------- 签名检查

    /** 下载包的签名必须与已安装版本一致，否则系统会拒绝覆盖安装 */
    @SuppressWarnings("deprecation")
    private static boolean sameSignature(Activity activity, File apk) {
        try {
            PackageManager pm = activity.getPackageManager();
            PackageInfo installed = pm.getPackageInfo(activity.getPackageName(), PackageManager.GET_SIGNATURES);
            PackageInfo archive = pm.getPackageArchiveInfo(apk.getAbsolutePath(), PackageManager.GET_SIGNATURES);
            if (installed == null || archive == null ||
                    installed.signatures == null || archive.signatures == null ||
                    installed.signatures.length == 0 || archive.signatures.length == 0) {
                return true; // 系统未返回签名信息时交给安装器判断
            }
            return Arrays.equals(installed.signatures[0].toByteArray(), archive.signatures[0].toByteArray());
        } catch (Exception e) {
            Log.w(TAG, "signature check failed: " + e.getMessage());
            return true;
        }
    }

    private static void showSignatureMismatch(Activity activity, Info info) {
        new AlertDialog.Builder(activity)
                .setTitle("签名不一致，无法覆盖安装")
                .setMessage("更新包与手机里当前版本的签名不同，系统会拒绝安装。\n\n"
                        + "请先复制下载地址，卸载当前 App，再用浏览器打开地址重新安装这次的新版本。"
                        + "这一步只需做一次，之后就能正常自动更新。\n\n"
                        + "卸载只会清除 App 内的任务记录和临时文件，"
                        + "「下载/VodBox」里已经保存的视频不会受影响。")
                .setPositiveButton("复制下载地址", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("VodBox 更新地址", info.downloadUrl));
                    Toast.makeText(activity, "下载地址已复制，请卸载后到浏览器粘贴下载", Toast.LENGTH_LONG).show();
                })
                .setNeutralButton("去卸载", (d, w) -> {
                    try {
                        activity.startActivity(new Intent(Intent.ACTION_DELETE,
                                Uri.parse("package:" + activity.getPackageName())));
                    } catch (Exception e) {
                        Toast.makeText(activity, "请手动到系统设置里卸载本应用", Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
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
        activity.runOnUiThread(() -> {
            dismissProgress();
            Toast.makeText(activity, msg, Toast.LENGTH_LONG).show();
        });
    }

    private static byte[] readAll(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }
}
