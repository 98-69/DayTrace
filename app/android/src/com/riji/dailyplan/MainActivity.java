package com.riji.dailyplan;

import android.app.Activity;
import android.app.NotificationManager;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;
import android.speech.RecognizerIntent;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

import org.json.JSONArray;
import org.json.JSONObject;

public class MainActivity extends Activity {

    private static final int REQ_FILE = 1001;
    private static final int REQ_VOICE = 1002;
    private static final int REQ_NOTIF = 1003;
    private static final int REQ_OVERLAY = 1004;

    private WebView web;
    private ValueCallback<Uri[]> filePathCallback;
    private volatile boolean pendingIsland = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        web = new WebView(this);
        web.setBackgroundColor(0xFFFBF8F2);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setTextZoom(100);
        s.setSupportZoom(false);

        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                try {
                    startActivityForResult(Intent.createChooser(intent, "选择备份文件"), REQ_FILE);
                    return true;
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
            }
        });

        web.addJavascriptInterface(new Bridge(), "AndroidBridge");
        web.loadUrl("file:///android_asset/www/index.html");
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_OVERLAY) {
            continueIslandEnable();
            return;
        }
        if (requestCode == REQ_VOICE) {
            String said = "";
            if (resultCode == RESULT_OK && data != null) {
                ArrayList<String> list = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
                if (list != null && !list.isEmpty() && list.get(0) != null) said = list.get(0);
            }
            if (resultCode != RESULT_OK) {
                callJs("window.__onVoiceCancel && window.__onVoiceCancel()");
            } else if (said.length() > 0) {
                callJs("window.__onVoiceResult && window.__onVoiceResult(" + JSONObject.quote(said) + ")");
            } else {
                callJs("window.__onVoiceError && window.__onVoiceError('没听清，再说一次')");
            }
            return;
        }
        if (requestCode == REQ_FILE) {
            if (filePathCallback == null) return;
            Uri[] result = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getData() != null) {
                    result = new Uri[] { data.getData() };
                } else if (data.getClipData() != null && data.getClipData().getItemCount() > 0) {
                    result = new Uri[] { data.getClipData().getItemAt(0).getUri() };
                }
            }
            filePathCallback.onReceiveValue(result);
            filePathCallback = null;
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    protected void onResume() {
        super.onResume();
        callJs("window.__onIslandChange && window.__onIslandChange()");
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == REQ_NOTIF) {
            if (notificationPermissionGranted()) {
                continueIslandEnable();
            } else {
                pendingIsland = false;
                Toast.makeText(this, "没有通知权限，灵动岛无法开启", Toast.LENGTH_LONG).show();
                callJs("window.__onIslandChange && window.__onIslandChange()");
            }
            return;
        }
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
    }

    /** 从原生回调页面里的函数 */
    private void callJs(final String js) {
        if (web == null) return;
        web.post(new Runnable() {
            @Override
            public void run() {
                try { web.evaluateJavascript(js, null); } catch (Exception e) {}
            }
        });
    }

    public class Bridge {

        /** 把导出的文本存进手机的“下载”文件夹，成功返回保存位置，失败返回空串 */
        @JavascriptInterface
        public String saveBackup(String filename, String content) {
            try {
                byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Downloads.DISPLAY_NAME, filename);
                    cv.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
                    cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                    Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (uri == null) return "";
                    OutputStream os = getContentResolver().openOutputStream(uri);
                    if (os == null) return "";
                    os.write(bytes);
                    os.flush();
                    os.close();
                    return Environment.DIRECTORY_DOWNLOADS + "/" + filename;
                } else {
                    File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                    if (dir == null) return "";
                    if (!dir.exists()) dir.mkdirs();
                    File f = new File(dir, filename);
                    FileOutputStream fos = new FileOutputStream(f);
                    fos.write(bytes);
                    fos.flush();
                    fos.close();
                    return f.getAbsolutePath();
                }
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void toast(final String msg) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show();
                }
            });
        }

        /** 只在用户点“检查更新”时联网：读取线上版本清单，失败返回空串 */
        @JavascriptInterface
        public String httpGet(String url) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                conn.setRequestMethod("GET");
                conn.setInstanceFollowRedirects(true);
                if (conn.getResponseCode() != 200) return "";
                InputStream is = conn.getInputStream();
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
                is.close();
                return new String(bos.toByteArray(), StandardCharsets.UTF_8);
            } catch (Exception e) {
                return "";
            } finally {
                if (conn != null) conn.disconnect();
            }
        }

        /** 调起系统语音识别（“一句话”里的麦克风）。没有可用识别服务时回调页面提示，改用键盘语音输入 */
        @JavascriptInterface
        public boolean startVoice() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
                        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
                        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN");
                        i.putExtra(RecognizerIntent.EXTRA_PROMPT, "说出你要记的事");
                        startActivityForResult(i, REQ_VOICE);
                    } catch (Exception e) {
                        callJs("window.__onVoiceError && window.__onVoiceError('这台手机没有可用的语音识别，可以用键盘上的语音输入')");
                    }
                }
            });
            return true;
        }

        /** 页面同步近期带时间的日程/待办快照，供灵动岛显示；快照从无到有会重新拉起已停止的服务 */
        @JavascriptInterface
        public void setIslandData(String json) {
            try {
                String data = json == null ? "" : json;
                SharedPreferences sp = getSharedPreferences("riji_island", MODE_PRIVATE);
                sp.edit().putString("island_data", data).apply();
                if (!sp.getBoolean("island_on", false)) return;
                if (IslandService.running) {
                    Intent svc = new Intent(MainActivity.this, IslandService.class);
                    svc.setAction(IslandService.ACTION_REFRESH);
                    startService(svc);
                } else if (hasIslandItems(data)) {
                    startForegroundService(new Intent(MainActivity.this, IslandService.class));
                } else {
                    // 没有带时间的事项了：取消已安排的唤醒闹钟
                    IslandService.cancelWake(MainActivity.this);
                }
            } catch (Exception e) {
            }
        }

        private boolean hasIslandItems(String json) {
            try {
                JSONArray arr = new JSONObject(json).optJSONArray("items");
                return arr != null && arr.length() > 0;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public String getIslandState() {
            return islandStateJson();
        }

        /** 开/关灵动岛；返回 on / off / need_overlay / need_notif / error */
        @JavascriptInterface
        public String setIslandOn(final String on) {
            final boolean want = "1".equals(on) || "true".equals(on);
            SharedPreferences sp = getSharedPreferences("riji_island", MODE_PRIVATE);
            if (!want) {
                pendingIsland = false;
                sp.edit().putBoolean("island_on", false).remove("island_fired").apply();
                IslandService.cancelWake(MainActivity.this);
                try {
                    stopService(new Intent(MainActivity.this, IslandService.class));
                } catch (Exception e) {
                }
                return "off";
            }
            if (!Settings.canDrawOverlays(MainActivity.this)) {
                pendingIsland = true;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:" + getPackageName()));
                            startActivityForResult(i, REQ_OVERLAY);
                        } catch (Exception e) {
                            pendingIsland = false;
                            Toast.makeText(MainActivity.this, "请在系统设置中允许“显示在其他应用上层”", Toast.LENGTH_LONG).show();
                            callJs("window.__onIslandChange && window.__onIslandChange()");
                        }
                    }
                });
                return "need_overlay";
            }
            if (!notificationPermissionGranted()) {
                pendingIsland = true;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        requestNotifPermission();
                    }
                });
                return "need_notif";
            }
            sp.edit().putBoolean("island_on", true).remove("island_fired").apply();
            try {
                startForegroundService(new Intent(MainActivity.this, IslandService.class));
            } catch (Exception e) {
                sp.edit().putBoolean("island_on", false).apply();
                return "error";
            }
            return "on";
        }

        @JavascriptInterface
        public String setIslandSetting(String key, String value) {
            try {
                SharedPreferences sp = getSharedPreferences("riji_island", MODE_PRIVATE);
                SharedPreferences.Editor ed = sp.edit();
                String k = key == null ? "" : key;
                String raw = value == null ? "" : value.trim();
                if ("showSec".equals(k)) {
                    int v = Math.max(5, Math.min(120, Integer.parseInt(raw)));
                    ed.putInt("show_sec", v);
                    value = String.valueOf(v);
                } else if ("aheadMin".equals(k)) {
                    int v = Integer.parseInt(raw);
                    if (v != 15 && v != 30 && v != 60 && v != 120) return "";
                    ed.putInt("ahead_min", v);
                    value = String.valueOf(v);
                } else if ("widthDp".equals(k)) {
                    int v = IslandService.clampWidthDp(Integer.parseInt(raw));
                    ed.putInt("pill_w", v);
                    value = String.valueOf(v);
                } else if ("heightDp".equals(k)) {
                    int v = IslandService.clampHeightDp(Integer.parseInt(raw));
                    ed.putInt("pill_h", v);
                    value = String.valueOf(v);
                } else if ("offsetDp".equals(k)) {
                    int v = Math.max(0, Math.min(60, Integer.parseInt(raw)));
                    ed.putInt("offset_dp", v);
                    value = String.valueOf(v);
                } else if ("atStart".equals(k) || "vibrate".equals(k) || "merge".equals(k)) {
                    boolean b = "1".equals(raw) || "true".equalsIgnoreCase(raw);
                    if ("atStart".equals(k)) ed.putBoolean("at_start", b);
                    else if ("vibrate".equals(k)) ed.putBoolean("vibrate", b);
                    else ed.putBoolean("merge", b);
                    value = b ? "1" : "0";
                } else {
                    return "";
                }
                ed.apply();
                if (IslandService.running) {
                    Intent svc = new Intent(MainActivity.this, IslandService.class);
                    svc.setAction(IslandService.ACTION_REFRESH);
                    startService(svc);
                }
                return value;
            } catch (Exception e) {
                return "";
            }
        }

        /** 进入屏幕上自由拖动缩放模式：展示预览胶囊 + 右下角圆点 + 「完成」按钮；返回 ok / need_on / need_overlay / pending / error */
        @JavascriptInterface
        public String startIslandResize() {
            SharedPreferences sp = getSharedPreferences("riji_island", MODE_PRIVATE);
            if (!sp.getBoolean("island_on", false)) return "need_on";
            if (pendingIsland) return "pending";
            if (!Settings.canDrawOverlays(MainActivity.this)) return "need_overlay";
            try {
                Intent svc = new Intent(MainActivity.this, IslandService.class);
                svc.setAction(IslandService.ACTION_RESIZE);
                startForegroundService(svc);
                return "ok";
            } catch (Exception e) {
                return "error";
            }
        }

        /** 测试灵动岛：用示例内容按当前显示时长弹一次；返回 ok / need_on / need_overlay / pending / error */
        @JavascriptInterface
        public String testIsland() {
            SharedPreferences sp = getSharedPreferences("riji_island", MODE_PRIVATE);
            if (!sp.getBoolean("island_on", false)) return "need_on";
            if (pendingIsland) return "pending";
            if (!Settings.canDrawOverlays(MainActivity.this)) return "need_overlay";
            try {
                Intent svc = new Intent(MainActivity.this, IslandService.class);
                svc.setAction(IslandService.ACTION_TEST);
                startForegroundService(svc);
                return "ok";
            } catch (Exception e) {
                return "error";
            }
        }

        /** 在系统浏览器里打开链接（用于下载新版 APK） */
        @JavascriptInterface
        public void openExternal(final String url) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(i);
                    } catch (Exception e) {
                        Toast.makeText(MainActivity.this, "没有可用的浏览器", Toast.LENGTH_SHORT).show();
                    }
                }
            });
        }
    }

    /* ---------------- 灵动岛：权限与状态 ---------------- */

    private boolean notificationPermissionGranted() {
        if (Build.VERSION.SDK_INT >= 33) {
            return checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void requestNotifPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[] { "android.permission.POST_NOTIFICATIONS" }, REQ_NOTIF);
        }
    }

    /** 悬浮窗/通知权限都齐了才真正开启；缺权限时先引导，返回后再继续 */
    private void continueIslandEnable() {
        if (!pendingIsland) return;
        if (!Settings.canDrawOverlays(this)) {
            pendingIsland = false;
            Toast.makeText(this, "需要允许“显示在其他应用上层”才能显示灵动岛", Toast.LENGTH_LONG).show();
            callJs("window.__onIslandChange && window.__onIslandChange()");
            return;
        }
        if (!notificationPermissionGranted()) {
            requestNotifPermission();
            return;
        }
        pendingIsland = false;
        SharedPreferences sp = getSharedPreferences("riji_island", MODE_PRIVATE);
        sp.edit().putBoolean("island_on", true).remove("island_fired").apply();
        try {
            Intent svc = new Intent(this, IslandService.class);
            startForegroundService(svc);
        } catch (Exception e) {
            sp.edit().putBoolean("island_on", false).apply();
            Toast.makeText(this, "灵动岛启动失败", Toast.LENGTH_SHORT).show();
        }
        callJs("window.__onIslandChange && window.__onIslandChange()");
    }

    private int islandInt(SharedPreferences sp, String key, int def, int min, int max) {
        int v = sp.getInt(key, def);
        return Math.max(min, Math.min(max, v));
    }

    private String islandStateJson() {
        SharedPreferences sp = getSharedPreferences("riji_island", MODE_PRIVATE);
        boolean enabled = sp.getBoolean("island_on", false);
        boolean overlay = Settings.canDrawOverlays(this);
        boolean notif = notificationPermissionGranted();
        boolean running = IslandService.running;
        int showSec = islandInt(sp, "show_sec", 15, 5, 120);
        int aheadMin = islandInt(sp, "ahead_min", 60, 5, 240);
        int widthDp = IslandService.pillWidthDp(sp);
        int heightDp = IslandService.pillHeightDp(sp);
        int offsetDp = islandInt(sp, "offset_dp", 4, 0, 60);
        boolean atStart = sp.getBoolean("at_start", true);
        boolean vibrate = sp.getBoolean("vibrate", true);
        boolean merge = sp.getBoolean("merge", true);
        return "{\"enabled\":" + enabled + ",\"overlay\":" + overlay + ",\"notif\":" + notif
                + ",\"running\":" + running + ",\"pending\":" + pendingIsland
                + ",\"showSec\":" + showSec + ",\"aheadMin\":" + aheadMin
                + ",\"widthDp\":" + widthDp + ",\"heightDp\":" + heightDp + ",\"offsetDp\":" + offsetDp
                + ",\"atStart\":" + atStart + ",\"vibrate\":" + vibrate + ",\"merge\":" + merge
                + ",\"adjusting\":" + IslandService.adjusting + "}";
    }

    @Override
    protected void onDestroy() {
        if (web != null) {
            web.removeJavascriptInterface("AndroidBridge");
        }
        super.onDestroy();
    }
}
