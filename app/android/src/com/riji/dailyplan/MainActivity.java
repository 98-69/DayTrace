package com.riji.dailyplan;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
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
    private static final int REQ_AUDIO = 1005;
    private static final int REQ_MIC = 1006;

    private WebView web;
    private ValueCallback<Uri[]> filePathCallback;
    private volatile boolean pendingIsland = false;
    private SpeechRecognizer speechRecognizer;
    private SpeechRecognizer clickRecognizer;
    private boolean pendingVoiceClick = false;

    // 日记录音：安卓原生 MediaRecorder（WebView 里 getUserMedia 在 file:// 页面经常拿不到麦克风）
    private MediaRecorder nativeRecorder;
    private String nativeRecPath;
    private long nativeRecStart;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 卡片式灵动岛是新布局：旧版窄条宽高不再适用，升级时重置一次默认尺寸
        IslandService.ensureLayoutVersion(getSharedPreferences("riji_island", MODE_PRIVATE));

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
        s.setMediaPlaybackRequiresUserGesture(false);

        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                boolean multiple = false;
                String accept = "";
                try {
                    if (params != null) {
                        multiple = params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE;
                        String[] types = params.getAcceptTypes();
                        if (types != null) {
                            StringBuilder sb = new StringBuilder();
                            for (String t : types) {
                                if (t != null && t.length() > 0) {
                                    if (sb.length() > 0) sb.append(',');
                                    sb.append(t);
                                }
                            }
                            accept = sb.toString().toLowerCase();
                        }
                    }
                } catch (Exception e) {
                    accept = "";
                }
                boolean imageOnly = acceptAllOf(accept, "image/");
                boolean audioOnly = acceptAllOf(accept, "audio/");
                try {
                    if (imageOnly) {
                        String title = "选择图片";
                        if (Build.VERSION.SDK_INT >= 33) {
                            // Android 13+ 系统照片选择器：只显示图片，不用存储权限，也不会混进各种文件
                            try {
                                Intent pi = new Intent(MediaStore.ACTION_PICK_IMAGES);
                                pi.setType("image/*");
                                if (multiple) {
                                    int max = 12;
                                    try {
                                        int lim = MediaStore.getPickImagesMaxLimit();
                                        if (lim > 1 && max > lim) max = lim;
                                    } catch (Exception e) {}
                                    pi.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, max);
                                }
                                startActivityForResult(pi, REQ_FILE);
                                return true;
                            } catch (Exception e) {
                                // 没有系统照片选择器：走下面只筛选图片的选择器
                            }
                        }
                        // 旧系统 / 没有照片选择器的机型：只筛选图片的相册/文件选择
                        Intent gi = new Intent(Intent.ACTION_GET_CONTENT);
                        gi.addCategory(Intent.CATEGORY_OPENABLE);
                        gi.setType("image/*");
                        gi.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple);
                        startActivityForResult(Intent.createChooser(gi, title), REQ_FILE);
                        return true;
                    }
                    Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    String title = "选择文件";
                    if (audioOnly) {
                        title = "选择音频";
                        intent.setType("audio/*");
                    } else {
                        intent.setType("*/*");
                    }
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple);
                    startActivityForResult(Intent.createChooser(intent, title), REQ_FILE);
                    return true;
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
            }

            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            String[] res = request.getResources();
                            ArrayList<String> allow = new ArrayList<String>();
                            for (String r : res) {
                                if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)) allow.add(r);
                            }
                            boolean micOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
                            if (!allow.isEmpty() && micOk) request.grant(allow.toArray(new String[0]));
                            else request.deny();
                        } catch (Exception e) {
                            try { request.deny(); } catch (Exception e2) {}
                        }
                    }
                });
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
            ValueCallback<Uri[]> cb = filePathCallback;
            filePathCallback = null;
            Uri[] result = null;
            if (resultCode == RESULT_OK && data != null) {
                try {
                    ArrayList<Uri> uris = new ArrayList<Uri>();
                    ClipData clip = data.getClipData();
                    if (clip != null && clip.getItemCount() > 0) {
                        for (int i = 0; i < clip.getItemCount(); i++) {
                            Uri u = clip.getItemAt(i).getUri();
                            if (u != null) uris.add(u);
                        }
                    }
                    if (uris.isEmpty() && data.getData() != null) uris.add(data.getData());
                    if (!uris.isEmpty()) result = uris.toArray(new Uri[0]);
                } catch (Exception e) {
                    result = null;
                }
            }
            cb.onReceiveValue(result);
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    private boolean backHandling = false;

    private void doDefaultBack() {
        try {
            super.onBackPressed();
        } catch (Exception e) {
            finish();
        }
    }

    /** 系统返回键：先问页面有没有要退的弹层/子页（return true 表示已处理），没有才退出 App */
    @Override
    public void onBackPressed() {
        if (web == null || backHandling) {
            doDefaultBack();
            return;
        }
        backHandling = true;
        String js = "(function(){ try { return window.__handleBack ? window.__handleBack() : false; } catch (e) { return false; } })()";
        try {
            web.evaluateJavascript(js, new ValueCallback<String>() {
                @Override
                public void onReceiveValue(String value) {
                    backHandling = false;
                    if (!"true".equals(value)) doDefaultBack();
                }
            });
        } catch (Exception e) {
            backHandling = false;
            doDefaultBack();
        }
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
        if (requestCode == REQ_AUDIO) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            boolean wasClick = pendingVoiceClick;
            pendingVoiceClick = false;
            if (granted) {
                if (wasClick) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() { startClickSpeech(); }
                    });
                } else {
                    Toast.makeText(this, "麦克风权限已允许，再按住说话", Toast.LENGTH_SHORT).show();
                }
            } else {
                Toast.makeText(this, "没有麦克风权限，无法语音输入", Toast.LENGTH_SHORT).show();
                if (wasClick) callJs("window.__onVoiceError && window.__onVoiceError('没有麦克风权限，没法语音输入')");
            }
            return;
        }
        if (requestCode == REQ_MIC) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (!granted) Toast.makeText(this, "没有麦克风权限，不能录音", Toast.LENGTH_SHORT).show();
            callJs("window.__onMicPerm && window.__onMicPerm(" + (granted ? "true" : "false") + ")");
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

        /** 日记录音前确认麦克风权限：已有权限立刻回调 true，否则申请后回调 window.__onMicPerm(ok) */
        @JavascriptInterface
        public void requestMic() {
            if (Build.VERSION.SDK_INT >= 23
                    && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            requestPermissions(new String[] { Manifest.permission.RECORD_AUDIO }, REQ_MIC);
                        } catch (Exception e) {
                            callJs("window.__onMicPerm && window.__onMicPerm(false)");
                        }
                    }
                });
                return;
            }
            callJs("window.__onMicPerm && window.__onMicPerm(true)");
        }

        /** 开始原生录音：返回 started / need_permission / error */
        @JavascriptInterface
        public String startNativeRecord() {
            if (Build.VERSION.SDK_INT >= 23
                    && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                return "need_permission";
            }
            releaseNativeRec(true, false);
            MediaRecorder mr = null;
            String path = null;
            try {
                File dir = getExternalFilesDir(Environment.DIRECTORY_MUSIC);
                if (dir == null) dir = getCacheDir();
                if (dir == null) return "error";
                if (!dir.exists()) dir.mkdirs();
                File f = new File(dir, "rec_" + System.currentTimeMillis() + ".m4a");
                path = f.getAbsolutePath();
                mr = new MediaRecorder();
                mr.setAudioSource(MediaRecorder.AudioSource.MIC);
                mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                mr.setAudioEncodingBitRate(64000);
                mr.setAudioSamplingRate(44100);
                mr.setOutputFile(path);
                mr.prepare();
                mr.start();
                nativeRecorder = mr;
                nativeRecPath = path;
                nativeRecStart = System.currentTimeMillis();
                return "started";
            } catch (Exception e) {
                try { if (mr != null) { mr.reset(); mr.release(); } } catch (Exception e2) {}
                if (path != null) { try { new File(path).delete(); } catch (Exception e3) {} }
                return "error";
            }
        }

        /** 停止原生录音：读成 base64 回调 window.__onNativeRecDone(base64, elapsedMs, bytes) */
        @JavascriptInterface
        public void stopNativeRecord() {
            MediaRecorder mr = nativeRecorder;
            String path = nativeRecPath;
            long elapsed = nativeRecStart > 0 ? (System.currentTimeMillis() - nativeRecStart) : 0;
            nativeRecorder = null;
            nativeRecPath = null;
            nativeRecStart = 0;
            if (mr == null) {
                callJs("window.__onNativeRecCancel && window.__onNativeRecCancel()");
                return;
            }
            try { mr.stop(); } catch (Exception e) {}
            try { mr.reset(); } catch (Exception e) {}
            try { mr.release(); } catch (Exception e) {}
            if (path == null) {
                callJs("window.__onNativeRecCancel && window.__onNativeRecCancel()");
                return;
            }
            File f = new File(path);
            try {
                long len = f.length();
                if (len <= 0) {
                    try { f.delete(); } catch (Exception e) {}
                    callJs("window.__onNativeRecCancel && window.__onNativeRecCancel()");
                    return;
                }
                if (len > 30L * 1024 * 1024) {
                    try { f.delete(); } catch (Exception e) {}
                    callJs("window.__onNativeRecFail && window.__onNativeRecFail('这段录音太长了，没有保存')");
                    return;
                }
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                FileInputStream fis = new FileInputStream(f);
                byte[] buf = new byte[8192];
                int n;
                while ((n = fis.read(buf)) > 0) bos.write(buf, 0, n);
                fis.close();
                byte[] data = bos.toByteArray();
                String b64 = Base64.encodeToString(data, Base64.NO_WRAP);
                try { f.delete(); } catch (Exception e) {}
                callJs("window.__onNativeRecDone && window.__onNativeRecDone(" + JSONObject.quote(b64) + "," + elapsed + "," + data.length + ")");
            } catch (Exception e) {
                try { f.delete(); } catch (Exception e2) {}
                callJs("window.__onNativeRecFail && window.__onNativeRecFail('录音保存失败')");
            }
        }

        /** 取消原生录音：丢弃文件并收起页面上的录音条 */
        @JavascriptInterface
        public void cancelNativeRecord() {
            releaseNativeRec(true, true);
            callJs("window.__onNativeRecCancel && window.__onNativeRecCancel()");
        }

        /** 按住说话（微信式）：直接在当前界面收音，不弹系统语音界面。
         *  返回 "ok" / "need_permission"（正在申请麦克风权限）/ "no_service"（没有可用的识别服务） */
        @JavascriptInterface
        public String startVoiceHold() {
            if (Build.VERSION.SDK_INT >= 23
                    && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            requestPermissions(new String[] { Manifest.permission.RECORD_AUDIO }, REQ_AUDIO);
                        } catch (Exception e) {
                        }
                    }
                });
                return "need_permission";
            }
            // 不依赖 isRecognitionAvailable()：小米等国产 ROM 上它会误报 false，
            // 实际可通过系统配置的语音识别服务组件识别
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    startSpeechListening();
                }
            });
            return "ok";
        }

        /** 松开手指：结束收音，等待识别结果 */
        @JavascriptInterface
        public void stopVoiceHold() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (speechRecognizer != null) {
                        try { speechRecognizer.stopListening(); } catch (Exception e) {}
                    }
                }
            });
        }

        /** 上滑取消：直接丢弃本次收音 */
        @JavascriptInterface
        public void cancelVoiceHold() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    cancelSpeechListening();
                    callJs("window.__onVoiceCancel && window.__onVoiceCancel()");
                }
            });
        }

        /** 弹窗里的麦克风：点击用系统配置的语音识别服务（不依赖 Google，也不依赖系统语音界面） */
        @JavascriptInterface
        public boolean startVoice() {
            if (Build.VERSION.SDK_INT >= 23
                    && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                pendingVoiceClick = true;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            requestPermissions(new String[] { Manifest.permission.RECORD_AUDIO }, REQ_AUDIO);
                        } catch (Exception e) {
                            pendingVoiceClick = false;
                            callJs("window.__onVoiceError && window.__onVoiceError('没有麦克风权限，没法语音输入')");
                        }
                    }
                });
                return true;
            }
            runOnUiThread(new Runnable() {
                @Override
                public void run() { startClickSpeech(); }
            });
            return true;
        }

        /** 再点一次麦克风 / 关掉弹窗：取消这次点击说话 */
        @JavascriptInterface
        public void cancelVoiceClick() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    pendingVoiceClick = false;
                    cancelClickSpeech();
                }
            });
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
                    // 没有带时间的事项了：取消已安排的唤醒闹钟和稍后提醒
                    IslandService.cancelWake(MainActivity.this);
                    sp.edit().remove("island_snooze").apply();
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
                sp.edit().putBoolean("island_on", false).remove("island_fired").remove("island_snooze").apply();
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
                } else if ("snoozeMin".equals(k)) {
                    int v = Integer.parseInt(raw);
                    if (v != 5 && v != 10 && v != 15 && v != 30) return "";
                    ed.putInt("snooze_min", v);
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

    /** 释放原生录音器（WebView 线程或主线程都可用）；deleteFile 删掉临时文件，stopFirst 先停止再释放 */
    private synchronized void releaseNativeRec(boolean deleteFile, boolean stopFirst) {
        MediaRecorder mr = nativeRecorder;
        String path = nativeRecPath;
        nativeRecorder = null;
        nativeRecPath = null;
        nativeRecStart = 0;
        if (mr != null) {
            if (stopFirst) { try { mr.stop(); } catch (Exception e) {} }
            try { mr.reset(); } catch (Exception e) {}
            try { mr.release(); } catch (Exception e) {}
        }
        if (deleteFile && path != null) {
            try { new File(path).delete(); } catch (Exception e) {}
        }
    }

    /* ---------------- 语音识别：优先系统配置的语音服务（国产 ROM 的引擎不一定是 Google） ---------------- */

    /** 读取系统设置的语音识别服务组件（如小米 com.xiaomi.mibrain.speech/.asr.AsrService） */
    private ComponentName configuredVoiceService() {
        try {
            String flat = Settings.Secure.getString(getContentResolver(), "voice_recognition_service");
            if (flat != null && flat.length() > 0) {
                ComponentName cn = ComponentName.unflattenFromString(flat);
                if (cn != null) return cn;
            }
        } catch (Exception e) {}
        return null;
    }

    /** 创建识别器：指定系统配置的服务组件；没有配置时退回默认。不调用 isRecognitionAvailable()（小米等会误报 false） */
    private SpeechRecognizer createVoiceRecognizer() {
        ComponentName cn = configuredVoiceService();
        if (cn != null) {
            try { return SpeechRecognizer.createSpeechRecognizer(this, cn); } catch (Exception e) {}
        }
        return SpeechRecognizer.createSpeechRecognizer(this);
    }

    private Intent speechIntent() {
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN");
        intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        return intent;
    }

    private String speechErrorMsg(int error) {
        if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) return "没听清，再说一次";
        if (error == SpeechRecognizer.ERROR_AUDIO) return "没有录到声音，检查一下麦克风权限";
        if (error == SpeechRecognizer.ERROR_NETWORK || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT) return "语音识别连不上网络，可以用键盘上的语音输入";
        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) return "需要允许麦克风权限才能说话";
        if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) return "语音识别正忙，稍后再试";
        return "语音识别不可用，可以用键盘上的语音输入";
    }

    private void cancelSpeechListening() {
        SpeechRecognizer sr = speechRecognizer;
        speechRecognizer = null;
        if (sr != null) {
            try { sr.setRecognitionListener(null); } catch (Exception e) {}
            try { sr.cancel(); } catch (Exception e) {}
            try { sr.destroy(); } catch (Exception e) {}
        }
    }

    /** 长按说话（按住期间识别，松手拿结果） */
    private void startSpeechListening() {
        cancelSpeechListening();
        cancelClickSpeech();
        try {
            final SpeechRecognizer sr = createVoiceRecognizer();
            speechRecognizer = sr;
            sr.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle params) {}
                @Override public void onBeginningOfSpeech() {}
                @Override public void onRmsChanged(float rmsdB) {}
                @Override public void onBufferReceived(byte[] buffer) {}
                @Override public void onEndOfSpeech() {}

                @Override
                public void onError(int error) {
                    if (speechRecognizer == sr) {
                        speechRecognizer = null;
                        try { sr.destroy(); } catch (Exception e) {}
                    }
                    callJs("window.__onVoiceError && window.__onVoiceError(" + JSONObject.quote(speechErrorMsg(error)) + ")");
                }

                @Override
                public void onResults(Bundle results) {
                    if (speechRecognizer == sr) {
                        speechRecognizer = null;
                        try { sr.destroy(); } catch (Exception e) {}
                    }
                    ArrayList<String> list = results != null ? results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) : null;
                    String said = (list != null && !list.isEmpty() && list.get(0) != null) ? list.get(0) : "";
                    if (said.length() > 0) {
                        callJs("window.__onVoiceResult && window.__onVoiceResult(" + JSONObject.quote(said) + ")");
                    } else {
                        callJs("window.__onVoiceError && window.__onVoiceError('没听清，再说一次')");
                    }
                }

                @Override
                public void onPartialResults(Bundle partialResults) {
                    ArrayList<String> list = partialResults != null ? partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) : null;
                    if (list != null && !list.isEmpty() && list.get(0) != null && list.get(0).length() > 0) {
                        callJs("window.__onVoicePartial && window.__onVoicePartial(" + JSONObject.quote(list.get(0)) + ")");
                    }
                }

                @Override public void onEvent(int eventType, Bundle params) {}
            });
            sr.startListening(speechIntent());
        } catch (Exception e) {
            speechRecognizer = null;
            callJs("window.__onVoiceError && window.__onVoiceError('这台手机没有可用的语音识别，可以用键盘上的语音输入')");
        }
    }

    private void cancelClickSpeech() {
        SpeechRecognizer sr = clickRecognizer;
        clickRecognizer = null;
        if (sr != null) {
            try { sr.setRecognitionListener(null); } catch (Exception e) {}
            try { sr.cancel(); } catch (Exception e) {}
            try { sr.destroy(); } catch (Exception e) {}
        }
    }

    /** 弹窗麦克风点击说话：说完自动出结果；识别服务不可用时退回系统语音界面（如果有） */
    private void startClickSpeech() {
        cancelClickSpeech();
        cancelSpeechListening();
        try {
            final SpeechRecognizer sr = createVoiceRecognizer();
            clickRecognizer = sr;
            sr.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle params) {}
                @Override public void onBeginningOfSpeech() {}
                @Override public void onRmsChanged(float rmsdB) {}
                @Override public void onBufferReceived(byte[] buffer) {}
                @Override public void onEndOfSpeech() {}

                @Override
                public void onError(int error) {
                    boolean current = clickRecognizer == sr;
                    if (current) {
                        clickRecognizer = null;
                        try { sr.destroy(); } catch (Exception e) {}
                    }
                    if (!current) return;
                    if ((error == SpeechRecognizer.ERROR_CLIENT || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) && launchSystemSpeechActivity()) return;
                    callJs("window.__onVoiceError && window.__onVoiceError(" + JSONObject.quote(speechErrorMsg(error)) + ")");
                }

                @Override
                public void onResults(Bundle results) {
                    if (clickRecognizer != sr) return;
                    clickRecognizer = null;
                    try { sr.destroy(); } catch (Exception e) {}
                    ArrayList<String> list = results != null ? results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) : null;
                    String said = (list != null && !list.isEmpty() && list.get(0) != null) ? list.get(0) : "";
                    if (said.length() > 0) callJs("window.__onVoiceResult && window.__onVoiceResult(" + JSONObject.quote(said) + ")");
                    else callJs("window.__onVoiceError && window.__onVoiceError('没听清，再说一次')");
                }

                @Override
                public void onPartialResults(Bundle partialResults) {
                    if (clickRecognizer != sr) return;
                    ArrayList<String> list = partialResults != null ? partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) : null;
                    if (list != null && !list.isEmpty() && list.get(0) != null && list.get(0).length() > 0) {
                        callJs("window.__onVoicePartial && window.__onVoicePartial(" + JSONObject.quote(list.get(0)) + ")");
                    }
                }

                @Override public void onEvent(int eventType, Bundle params) {}
            });
            sr.startListening(speechIntent());
        } catch (Exception e) {
            clickRecognizer = null;
            if (launchSystemSpeechActivity()) return;
            callJs("window.__onVoiceError && window.__onVoiceError('这台手机没有可用的语音识别，可以用键盘上的语音输入')");
        }
    }

    /** 退路：系统里若有 ACTION_RECOGNIZE_SPEECH 界面就打开它 */
    private boolean launchSystemSpeechActivity() {
        try {
            Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN");
            i.putExtra(RecognizerIntent.EXTRA_PROMPT, "说出你要记的事");
            if (i.resolveActivity(getPackageManager()) == null) return false;
            startActivityForResult(i, REQ_VOICE);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 文件选择器 accept 是否全是指定类型（例如 image/png,image/jpeg 全是 image/） */
    private boolean acceptAllOf(String accept, String prefix) {
        if (accept == null || accept.length() == 0) return false;
        String[] parts = accept.split(",");
        boolean any = false;
        for (String p : parts) {
            String v = p.trim().toLowerCase();
            if (v.length() == 0) continue;
            any = true;
            if (!v.startsWith(prefix)) return false;
        }
        return any;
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
        int snoozeMin = sp.getInt("snooze_min", 10);
        if (snoozeMin != 5 && snoozeMin != 10 && snoozeMin != 15 && snoozeMin != 30) snoozeMin = 10;
        boolean atStart = sp.getBoolean("at_start", true);
        boolean vibrate = sp.getBoolean("vibrate", true);
        boolean merge = sp.getBoolean("merge", true);
        return "{\"enabled\":" + enabled + ",\"overlay\":" + overlay + ",\"notif\":" + notif
                + ",\"running\":" + running + ",\"pending\":" + pendingIsland
                + ",\"showSec\":" + showSec + ",\"aheadMin\":" + aheadMin
                + ",\"snoozeMin\":" + snoozeMin
                + ",\"widthDp\":" + widthDp + ",\"heightDp\":" + heightDp + ",\"offsetDp\":" + offsetDp
                + ",\"atStart\":" + atStart + ",\"vibrate\":" + vibrate + ",\"merge\":" + merge
                + ",\"adjusting\":" + IslandService.adjusting + "}";
    }

    @Override
    protected void onDestroy() {
        cancelSpeechListening();
        cancelClickSpeech();
        pendingVoiceClick = false;
        releaseNativeRec(true, true);
        if (web != null) {
            web.removeJavascriptInterface("AndroidBridge");
        }
        super.onDestroy();
    }
}
