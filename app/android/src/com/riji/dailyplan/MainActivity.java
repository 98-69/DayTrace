package com.riji.dailyplan;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.util.Base64;
import android.util.Log;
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
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;

public class MainActivity extends Activity {

    private static final String TAG = "RijiMain";
    private static final int REQ_FILE = 1001;
    private static final int REQ_VOICE = 1002;
    private static final int REQ_NOTIF = 1003;
    private static final int REQ_OVERLAY = 1004;
    private static final int REQ_AUDIO = 1005;
    private static final int REQ_MIC = 1006;

    private WebView web;
    private ValueCallback<Uri[]> filePathCallback;
    private boolean pendingImageMode = false;
    private volatile boolean pendingIsland = false;
    private SpeechRecognizer speechRecognizer;
    private SpeechRecognizer clickRecognizer;
    private boolean pendingVoiceClick = false;
    private ArrayList<ComponentName> voiceCandidates = null;
    private int holdTryIdx = 0;
    private int clickTryIdx = 0;
    private boolean clickTriedSystem = false;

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
                pendingImageMode = imageOnly;
                try {
                    if (imageOnly) {
                        String title = "选择图片";
                        // 用 ACTION_OPEN_DOCUMENT（文档选择器）而非系统照片选择器：
                        // 小米澎湃 OS / 部分国产 ROM 的照片选择器即使带了 EXTRA_ACCEPT_ORIGINAL_MEDIA_FORMAT
                        // 仍会把 GIF 转码成静态 JPEG，导致动图「能选进来但不播」。文档选择器返回原始文件
                        // URI，不转码，GIF / 动图 WebP / APNG 能原样读回。
                        Intent od = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        od.addCategory(Intent.CATEGORY_OPENABLE);
                        od.setType("image/*");
                        od.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple);
                        // 带上前端 accept 里声明的具体图片类型（image/png,jpeg,webp,gif…），
                        // 兼容旧系统；新系统也会据此缩小可选范围。
                        String[] mimes = splitMimes(accept);
                        if (mimes != null) {
                            try { od.putExtra(Intent.EXTRA_MIME_TYPES, mimes); } catch (Exception e) {}
                        }
                        startActivityForResult(Intent.createChooser(od, title), REQ_FILE);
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
            // 图片选择：逐张检测是否小米「动态照片（实况照片）」。是则在原生层抽 MP4 转成 GIF，
            // 通过 JS 回传前端（WebView 的 <img> 只认 JPEG 封面，尾部视频会被忽略，所以必须原生转）。
            // 检测+解码较慢，放后台线程跑，避免卡住主线程 / 触发 ANR。
            if (pendingImageMode && result != null && result.length > 0) {
                final ValueCallback<Uri[]> cbRef = cb;
                final Uri[] resultRef = result;
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        final ArrayList<Uri> normal = new ArrayList<Uri>();
                        final ArrayList<String> gifs = new ArrayList<String>();
                        for (Uri u : resultRef) {
                            String gifB64 = readUriToLiveGif(u);
                            if (gifB64 != null) gifs.add("data:image/gif;base64," + gifB64);
                            else normal.add(u);
                        }
                        pendingImageMode = false;
                        // 诊断：把实况照片检测结果直接提示出来，便于定位「为什么动图变 jpg」
                        final String diag = LivePhotoGif.lastError;
                        web.post(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    if (gifs.size() > 0) {
                                        Toast.makeText(MainActivity.this, "已把 " + gifs.size() + " 张动态照片转成 GIF", Toast.LENGTH_SHORT).show();
                                    } else if (diag != null && diag.length() > 0 && resultRef.length == 1) {
                                        Toast.makeText(MainActivity.this, "动态照片未识别: " + diag, Toast.LENGTH_LONG).show();
                                    }
                                } catch (Throwable t) {}
                                for (String durl : gifs) {
                                    callJs("window.__onLivePhotoGif && window.__onLivePhotoGif(" +
                                            JSONObject.quote(durl) + ")");
                                }
                                if (normal.size() == resultRef.length) {
                                    cbRef.onReceiveValue(resultRef);
                                } else if (normal.isEmpty()) {
                                    cbRef.onReceiveValue(null);
                                } else {
                                    cbRef.onReceiveValue(normal.toArray(new Uri[0]));
                                }
                            }
                        });
                    }
                }).start();
                return;
            }
            pendingImageMode = false;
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

    /** 读图片 Uri 的原始字节，若为动态照片则转成 GIF base64（不含 data: 前缀），否则返回 null */
    private String readUriToLiveGif(Uri uri) {
        try {
            byte[] data = readRawBytes(uri);
            if (data == null || data.length < 64) {
                LivePhotoGif.lastError = "读到字节为空/过小";
                Log.w(TAG, "readUriToLiveGif: 字节为空 data=" + (data == null ? "null" : data.length));
                return null;
            }
            Log.i(TAG, "readUriToLiveGif: 读出 " + data.length + " 字节, 头=" +
                    String.format("%02X%02X", data[0] & 0xFF, data[1] & 0xFF));
            String gif = LivePhotoGif.convertToGifBase64(data);
            if (gif == null) {
                Log.w(TAG, "readUriToLiveGif 失败: " + LivePhotoGif.lastError);
            }
            return gif;
        } catch (Throwable t) {
            LivePhotoGif.lastError = "读文件异常 " + t.getMessage();
            Log.w(TAG, "readUriToLiveGif 异常", t);
            return null;
        }
    }

    /**
     * 读图片的「原始字节」，优先拿磁盘真实文件（含动态照片尾部的 MP4）。
     *
     * 关键：ACTION_OPEN_DOCUMENT 返回的 content:// URI，openInputStream 会被 MediaProvider
     * 处理成「只返回 JPEG 封面」，把动态照片尾部拼的 MP4 剥掉，导致永远找不到 ftyp。
     * 所以这里先反查真实文件路径（DATA 列），直接读磁盘上的完整文件字节。
     */
    private byte[] readRawBytes(Uri uri) {
        // 1) 反查真实路径，直接读文件
        String path = resolveRealPath(uri);
        if (path != null && path.length() > 0) {
            try {
                File f = new File(path);
                if (f.exists() && f.canRead()) {
                    long len = f.length();
                    if (len > 0 && len < 256 * 1024 * 1024) { // 上限 256MB，防异常文件
                        FileInputStream fis = new FileInputStream(f);
                        try {
                            byte[] buf = new byte[(int) len];
                            int off = 0, n;
                            while (off < buf.length && (n = fis.read(buf, off, buf.length - off)) > 0) off += n;
                            fis.close();
                            Log.i(TAG, "readRawBytes: 从磁盘读 " + off + " 字节 path=" + path);
                            return buf;
                        } finally {
                            try { fis.close(); } catch (Throwable t) {}
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "readRawBytes 磁盘读取失败，回退 openInputStream: " + t.getMessage());
            }
        }
        // 2) 回退：openInputStream（可能只返回封面，但聊胜于无）
        return readAllBytes(uri);
    }

    /** 把 content:// URI 反查成真实文件路径（标准做法，兼容 MediaStore / DocumentsProvider） */
    private String resolveRealPath(Uri uri) {
        if (uri == null) return null;
        String scheme = uri.getScheme();
        try {
            if (ContentResolver.SCHEME_FILE.equals(scheme)) {
                return uri.getPath();
            }
            if (ContentResolver.SCHEME_CONTENT.equals(scheme)) {
                // 先按 MediaStore 通用查询 DATA 列（多数小米 ROM 支持）
                String[] proj = { MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.DISPLAY_NAME };
                Cursor c = null;
                try {
                    c = getContentResolver().query(uri, proj, null, null, null);
                    if (c != null && c.moveToFirst()) {
                        int col = c.getColumnIndex(MediaStore.MediaColumns.DATA);
                        if (col >= 0) {
                            String data = c.getString(col);
                            if (data != null && data.length() > 0) return data;
                        }
                        int ncol = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME);
                        if (ncol >= 0) {
                            String name = c.getString(ncol);
                            if (name != null && name.toLowerCase().contains("mvimg")) {
                                // 名字是 MVIMG 但 DATA 为空，尝试从 Downloads/Camera 常规目录拼路径
                                String guess = guessMvimgPath(name);
                                if (guess != null) return guess;
                            }
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "resolveRealPath query 失败: " + t.getMessage());
                } finally {
                    if (c != null) { try { c.close(); } catch (Throwable t) {} }
                }

                // MediaProvider 的 documents URI：document/image:123 → 转 media URI 再查
                try {
                    String docId = android.provider.DocumentsContract.getDocumentId(uri);
                    if (docId != null) {
                        String[] parts = docId.split(":");
                        String id = parts.length > 1 ? parts[parts.length - 1] : docId;
                        if (id.matches("\\d+")) {
                            Uri mediaUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, Long.parseLong(id));
                            String[] proj2 = { MediaStore.MediaColumns.DATA };
                            Cursor c2 = getContentResolver().query(mediaUri, proj2, null, null, null);
                            if (c2 != null) {
                                try {
                                    if (c2.moveToFirst()) {
                                        int col2 = c2.getColumnIndex(MediaStore.MediaColumns.DATA);
                                        if (col2 >= 0) { String d = c2.getString(col2); if (d != null && d.length() > 0) return d; }
                                    }
                                } finally { c2.close(); }
                            }
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "resolveRealPath documents 解析失败: " + t.getMessage());
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "resolveRealPath 异常: " + t.getMessage());
        }
        return null;
    }

    /** 已知 MVIMG 文件名，按常见相册目录拼真实路径（兜底） */
    private String guessMvimgPath(String name) {
        String[] dirs = {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM).getAbsolutePath() + "/Camera/",
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM).getAbsolutePath() + "/Screenshots/",
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES).getAbsolutePath() + "/"
        };
        for (String dir : dirs) {
            File f = new File(dir + name);
            if (f.exists()) return f.getAbsolutePath();
        }
        return null;
    }

    private byte[] readAllBytes(Uri uri) {
        InputStream is = null;
        try {
            is = getContentResolver().openInputStream(uri);
            if (is == null) return null;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        } finally {
            if (is != null) { try { is.close(); } catch (Throwable t) {} }
        }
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

        /** 把二进制文件（如导出的 PDF）存进手机的“下载”文件夹，成功返回保存位置，失败返回空串 */
        @JavascriptInterface
        public String saveBinaryBackup(String filename, String mime, String base64) {
            try {
                byte[] bytes = Base64.decode(base64 == null ? "" : base64, Base64.DEFAULT);
                String type = (mime == null || mime.length() == 0) ? "application/octet-stream" : mime;
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Downloads.DISPLAY_NAME, filename);
                    cv.put(MediaStore.Downloads.MIME_TYPE, type);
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

        /** 返回真实安装版本号（versionName），供前端「检查更新」按版本裁剪公告用，避免读 .ver 文字被 WebView 缓存误导 */
        @JavascriptInterface
        public String getVersion() {
            try {
                return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            } catch (Exception e) {
                return "";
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

    /* ---------------- 语音识别：按候选顺序尝试系统里的语音服务（国产 ROM 的引擎不一定是 Google） ---------------- */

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

    private void addCandidate(ArrayList<ComponentName> out, ComponentName cn) {
        if (cn == null || cn.getPackageName() == null || cn.getClassName() == null) return;
        String key = cn.flattenToString();
        for (int i = 0; i < out.size(); i++) if (key.equals(out.get(i).flattenToString())) return;
        out.add(cn);
    }

    /** 候选顺序：系统配置的组件 → 设备上所有可查询的 RecognitionService → 小米常见组件；最后再试默认识别器 */
    private ArrayList<ComponentName> voiceCandidates() {
        if (voiceCandidates != null) return voiceCandidates;
        ArrayList<ComponentName> out = new ArrayList<ComponentName>();
        addCandidate(out, configuredVoiceService());
        try {
            List<ResolveInfo> list = getPackageManager().queryIntentServices(
                    new Intent("android.speech.RecognitionService"), 0);
            if (list != null) {
                for (ResolveInfo ri : list) {
                    if (ri == null || ri.serviceInfo == null) continue;
                    if (!ri.serviceInfo.enabled) continue;
                    addCandidate(out, new ComponentName(ri.serviceInfo.packageName, ri.serviceInfo.name));
                }
            }
        } catch (Exception e) {}
        // 系统设置可能缺失或指向旧组件名，补上小米语音引擎常见组件
        addCandidate(out, new ComponentName("com.xiaomi.mibrain.speech", "com.xiaomi.mibrain.speech.asr.AsrService"));
        addCandidate(out, new ComponentName("com.miui.voiceassist", "com.xiaomi.mibrain.speech.asr.AsrService"));
        voiceCandidates = out;
        return out;
    }

    /** 按索引创建识别器：依次为候选组件；最后一个索引（candidates.size()）用系统默认 */
    private SpeechRecognizer createVoiceRecognizerAt(int index) {
        ArrayList<ComponentName> list = voiceCandidates();
        if (index >= 0 && index < list.size()) {
            try { return SpeechRecognizer.createSpeechRecognizer(this, list.get(index)); } catch (Exception e) { return null; }
        }
        try { return SpeechRecognizer.createSpeechRecognizer(this); } catch (Exception e) { return null; }
    }

    private int voiceTryCount() { return voiceCandidates().size() + 1; }

    private Intent speechIntent() {
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN");
        intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        return intent;
    }

    private String voiceErrorMsg(int error) {
        if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) return "没听清，再说一次";
        if (error == SpeechRecognizer.ERROR_AUDIO) return "没有录到声音，检查一下麦克风权限";
        if (error == SpeechRecognizer.ERROR_NETWORK || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT) return "语音识别连不上网络，可以用键盘上的语音输入";
        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) return "需要允许麦克风权限才能说话";
        if (error == SpeechRecognizer.ERROR_CLIENT) return "手机语音识别服务绑定失败（5），可以用键盘上的语音输入";
        if (error == SpeechRecognizer.ERROR_SERVER) return "语音服务出错（4），稍后再试";
        if (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED || error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE) return "手机语音服务不支持中文（" + error + "），可以用键盘上的语音输入";
        if (error == SpeechRecognizer.ERROR_TOO_MANY_REQUESTS) return "语音识别请求太频繁，稍后再试";
        return "语音识别不可用（" + error + "），可以用键盘上的语音输入";
    }

    private void destroyRecognizer(SpeechRecognizer sr) {
        if (sr == null) return;
        try { sr.setRecognitionListener(null); } catch (Exception e) {}
        try { sr.cancel(); } catch (Exception e) {}
        try { sr.destroy(); } catch (Exception e) {}
    }

    private void cancelSpeechListening() {
        SpeechRecognizer sr = speechRecognizer;
        speechRecognizer = null;
        destroyRecognizer(sr);
    }

    private void cancelClickSpeech() {
        SpeechRecognizer sr = clickRecognizer;
        clickRecognizer = null;
        destroyRecognizer(sr);
    }

    /** 长按说话：按住期间识别，松手拿结果；绑定失败自动换下一个候选服务 */
    private void startSpeechListening() {
        cancelSpeechListening();
        cancelClickSpeech();
        holdTryIdx = 0;
        holdRecognizeAttempt();
    }

    private void holdRecognizeAttempt() {
        cancelSpeechListening();
        SpeechRecognizer sr = null;
        int total = voiceTryCount();
        while (sr == null && holdTryIdx < total) {
            sr = createVoiceRecognizerAt(holdTryIdx);
            if (sr == null) holdTryIdx++;
        }
        if (sr == null) {
            callJs("window.__onVoiceError && window.__onVoiceError(" + JSONObject.quote("这台手机没有可用的语音识别（0），可以用键盘上的语音输入") + ")");
            return;
        }
        final SpeechRecognizer fsr = sr;
        final int attempt = holdTryIdx;
        speechRecognizer = fsr;
        fsr.setRecognitionListener(new RecognitionListener() {
            @Override public void onReadyForSpeech(Bundle params) {}
            @Override public void onBeginningOfSpeech() {}
            @Override public void onRmsChanged(float rmsdB) {}
            @Override public void onBufferReceived(byte[] buffer) {}
            @Override public void onEndOfSpeech() {}

            @Override
            public void onError(int error) {
                if (speechRecognizer != fsr) return;
                speechRecognizer = null;
                destroyRecognizer(fsr);
                boolean retryable = (error == SpeechRecognizer.ERROR_CLIENT || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY);
                if (retryable && attempt + 1 < voiceTryCount()) {
                    holdTryIdx = attempt + 1;
                    holdRecognizeAttempt();
                    return;
                }
                callJs("window.__onVoiceError && window.__onVoiceError(" + JSONObject.quote(voiceErrorMsg(error)) + ")");
            }

            @Override
            public void onResults(Bundle results) {
                if (speechRecognizer != fsr) return;
                speechRecognizer = null;
                destroyRecognizer(fsr);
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
                if (speechRecognizer != fsr) return;
                ArrayList<String> list = partialResults != null ? partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) : null;
                if (list != null && !list.isEmpty() && list.get(0) != null && list.get(0).length() > 0) {
                    callJs("window.__onVoicePartial && window.__onVoicePartial(" + JSONObject.quote(list.get(0)) + ")");
                }
            }

            @Override public void onEvent(int eventType, Bundle params) {}
        });
        try {
            fsr.startListening(speechIntent());
        } catch (Exception e) {
            if (speechRecognizer == fsr) { speechRecognizer = null; destroyRecognizer(fsr); }
            if (attempt + 1 < total) { holdTryIdx = attempt + 1; holdRecognizeAttempt(); return; }
            callJs("window.__onVoiceError && window.__onVoiceError(" + JSONObject.quote("这台手机没有可用的语音识别（0），可以用键盘上的语音输入") + ")");
        }
    }

    /** 弹窗麦克风点击说话：说完自动出结果；某个服务失败自动换下一个，全部失败再退回系统语音界面（如果有） */
    private void startClickSpeech() {
        cancelClickSpeech();
        cancelSpeechListening();
        clickTryIdx = 0;
        clickTriedSystem = false;
        clickRecognizeAttempt();
    }

    private boolean trySystemVoiceFallback() {
        if (clickTriedSystem) return false;
        clickTriedSystem = true;
        return launchSystemSpeechActivity();
    }

    private void clickRecognizeAttempt() {
        cancelClickSpeech();
        SpeechRecognizer sr = null;
        int total = voiceTryCount();
        while (sr == null && clickTryIdx < total) {
            sr = createVoiceRecognizerAt(clickTryIdx);
            if (sr == null) clickTryIdx++;
        }
        if (sr == null) {
            if (trySystemVoiceFallback()) return;
            callJs("window.__onVoiceError && window.__onVoiceError(" + JSONObject.quote("这台手机没有可用的语音识别（0），可以用键盘上的语音输入") + ")");
            return;
        }
        final SpeechRecognizer fsr = sr;
        final int attempt = clickTryIdx;
        clickRecognizer = fsr;
        fsr.setRecognitionListener(new RecognitionListener() {
            @Override public void onReadyForSpeech(Bundle params) {}
            @Override public void onBeginningOfSpeech() {}
            @Override public void onRmsChanged(float rmsdB) {}
            @Override public void onBufferReceived(byte[] buffer) {}
            @Override public void onEndOfSpeech() {}

            @Override
            public void onError(int error) {
                if (clickRecognizer != fsr) return;
                clickRecognizer = null;
                destroyRecognizer(fsr);
                boolean retryable = (error == SpeechRecognizer.ERROR_CLIENT || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_SERVER);
                if (retryable && attempt + 1 < voiceTryCount()) {
                    clickTryIdx = attempt + 1;
                    clickRecognizeAttempt();
                    return;
                }
                if (trySystemVoiceFallback()) return;
                callJs("window.__onVoiceError && window.__onVoiceError(" + JSONObject.quote(voiceErrorMsg(error)) + ")");
            }

            @Override
            public void onResults(Bundle results) {
                if (clickRecognizer != fsr) return;
                clickRecognizer = null;
                destroyRecognizer(fsr);
                ArrayList<String> list = results != null ? results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) : null;
                String said = (list != null && !list.isEmpty() && list.get(0) != null) ? list.get(0) : "";
                if (said.length() > 0) callJs("window.__onVoiceResult && window.__onVoiceResult(" + JSONObject.quote(said) + ")");
                else callJs("window.__onVoiceError && window.__onVoiceError('没听清，再说一次')");
            }

            @Override
            public void onPartialResults(Bundle partialResults) {
                if (clickRecognizer != fsr) return;
                ArrayList<String> list = partialResults != null ? partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) : null;
                if (list != null && !list.isEmpty() && list.get(0) != null && list.get(0).length() > 0) {
                    callJs("window.__onVoicePartial && window.__onVoicePartial(" + JSONObject.quote(list.get(0)) + ")");
                }
            }

            @Override public void onEvent(int eventType, Bundle params) {}
        });
        try {
            fsr.startListening(speechIntent());
        } catch (Exception e) {
            if (clickRecognizer == fsr) { clickRecognizer = null; destroyRecognizer(fsr); }
            if (attempt + 1 < total) { clickTryIdx = attempt + 1; clickRecognizeAttempt(); return; }
            if (trySystemVoiceFallback()) return;
            callJs("window.__onVoiceError && window.__onVoiceError(" + JSONObject.quote("这台手机没有可用的语音识别（0），可以用键盘上的语音输入") + ")");
        }
    }

    /** 退路：系统里若有 ACTION_RECOGNIZE_SPEECH 界面就打开它 */
    private boolean launchSystemSpeechActivity() {
        try {
            Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN");
            i.putExtra(RecognizerIntent.EXTRA_PROMPT, "说出你要记的事");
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

    /** 把前端 accept（逗号分隔的 MIME 列表）拆成 EXTRA_MIME_TYPES 需要的 String[]；没有具体类型时返回 null */
    private String[] splitMimes(String accept) {
        if (accept == null || accept.length() == 0) return null;
        String[] parts = accept.split(",");
        ArrayList<String> out = new ArrayList<String>();
        for (String p : parts) {
            String v = p.trim().toLowerCase();
            if (v.length() == 0) continue;
            if (v.indexOf('/') < 0) continue;
            if (!out.contains(v)) out.add(v);
        }
        return out.isEmpty() ? null : out.toArray(new String[0]);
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
