package com.riji.dailyplan;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 灵动岛前台服务：
 *  1) 用悬浮窗在状态栏下方画一个黑色胶囊（不依赖小米审核，任何安卓 8+ 都能用）；
 *  2) 同时发一条带 miui.focus.param 的通知：在已通过小米超级岛审核的 HyperOS 3/4 上由系统显示成“超级岛”，
 *     没通过/不支持的机型上它就是一条普通提醒通知。
 * 规则：
 *  - 提前时间（15/30/60/120 分钟，默认 60）内、还没弹过的带时间事项，弹一次；
 *  - 每次只显示「显示时长」（5–120 秒，默认 15）然后自动收起；
 *  - 可选“到点再弹一次”（开始时刻 5 分钟内补弹一次，内容为“开始了/到点了”）；
 *  - 可选“多个事项合并一条”（同一批要弹的事项合成“组会 等 2 项”）；
 *  - 可选震动、距状态栏间距（0–60dp）；
 *  - 胶囊大小完全自由：宽 96–560dp、高 24–120dp，可用设置页滑块，也可在屏幕上拖动右下角圆点像窗口一样缩放；
 *  - 没有待触发事项时服务自动停止，前台通知一起消失；页面新增事项时再拉起。
 * 数据来自页面通过 AndroidBridge.setIslandData() 写进 SharedPreferences 的快照。
 */
public class IslandService extends Service {

    public static final String ACTION_REFRESH = "com.riji.dailyplan.ISLAND_REFRESH";
    public static final String ACTION_STOP = "com.riji.dailyplan.ISLAND_STOP";
    public static final String ACTION_TEST = "com.riji.dailyplan.ISLAND_TEST";
    public static final String ACTION_RESIZE = "com.riji.dailyplan.ISLAND_RESIZE";
    public static volatile boolean running = false;
    public static volatile boolean adjusting = false;

    public static final int MIN_W_DP = 96;
    public static final int MAX_W_DP = 560;
    public static final int DEFAULT_W_DP = 260;
    public static final int MIN_H_DP = 24;
    public static final int MAX_H_DP = 120;
    public static final int DEFAULT_H_DP = 44;

    private static final String PREFS = "riji_island";
    private static final String CH_SERVICE = "riji_island_service_v2";
    private static final String CH_SERVICE_OLD = "riji_island_service";
    private static final String CH_ISLAND = "riji_island_items";
    private static final int ID_SERVICE = 1000;
    private static final int ID_ISLAND = 1001;

    private static final long START_GRACE = 5 * 60 * 1000L; // “到点再弹一次”的 5 分钟宽限窗口
    private static final long ADJUST_IDLE_MS = 90 * 1000L;  // 拖动缩放模式：90 秒没碰自动结束

    private final Handler handler = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private WindowManager wm;
    private LinearLayout pill;     // 悬浮窗根容器（竖向：胶囊 + 调整模式的「完成」按钮）
    private FrameLayout pillWrap;  // 固定宽高的胶囊外框
    private LinearLayout capsule;  // 胶囊本体
    private View dotView;
    private View handle;           // 右下角拖动缩放的圆点（仅调整模式显示）
    private TextView doneChip;     // 「完成」按钮（仅调整模式显示）
    private TextView tvTime, tvTitle, tvSub;
    private boolean overlayShown = false;
    private String lastOverlaySig = "";
    private String lastNotifSig = "";
    private String lastCfg = "";

    private int curWdp = DEFAULT_W_DP;
    private int curHdp = DEFAULT_H_DP;
    private long adjustUntil = 0;
    private boolean dragging = false;

    private String activeKey = "";
    private Item activeItem = null;
    private long activeUntil = 0;
    private final Set<String> fired = new HashSet<String>();

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            refreshNow();
            handler.postDelayed(this, 1000);
        }
    };

    private static class Item {
        final String time;
        final String title;
        final String sub;

        Item(String time, String title, String sub) {
            this.time = time;
            this.title = title;
            this.sub = sub;
        }
    }

    private static class Candidate {
        final String key;
        final char phase;       // 'b' = 提前提醒，'a' = 到点提醒
        final boolean isEvent;
        final String label;
        final String title;
        final long triggerAt;
        final long baseMs;

        Candidate(String key, char phase, boolean isEvent, String label, String title, long triggerAt, long baseMs) {
            this.key = key;
            this.phase = phase;
            this.isEvent = isEvent;
            this.label = label;
            this.title = title;
            this.triggerAt = triggerAt;
            this.baseMs = baseMs;
        }
    }

    /* ---------------- 胶囊宽高（自由缩放） ---------------- */

    public static int clampWidthDp(int v) {
        return Math.max(MIN_W_DP, Math.min(MAX_W_DP, v));
    }

    public static int clampHeightDp(int v) {
        return Math.max(MIN_H_DP, Math.min(MAX_H_DP, v));
    }

    /** 当前宽度（dp）。没单独设过就按 v0.1.14 的 size_pct 折算默认值 */
    public static int pillWidthDp(SharedPreferences sp) {
        if (sp.contains("pill_w")) return clampWidthDp(sp.getInt("pill_w", DEFAULT_W_DP));
        int pct = Math.max(80, Math.min(150, sp.getInt("size_pct", 100)));
        return clampWidthDp(Math.round(DEFAULT_W_DP * pct / 100f));
    }

    /** 当前高度（dp）。没单独设过就按 v0.1.14 的 size_pct 折算默认值 */
    public static int pillHeightDp(SharedPreferences sp) {
        if (sp.contains("pill_h")) return clampHeightDp(sp.getInt("pill_h", DEFAULT_H_DP));
        int pct = Math.max(80, Math.min(150, sp.getInt("size_pct", 100)));
        return clampHeightDp(Math.round(DEFAULT_H_DP * pct / 100f));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        adjusting = false;
        prefs.edit().putBoolean("island_adjusting", false).apply();
        ensureChannels();
        Set<String> saved = prefs.getStringSet("island_fired", null);
        if (saved != null) fired.addAll(saved);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            cancelWake(this);
            stopSelf();
            return START_NOT_STICKY;
        }
        ensureChannels();
        try {
            Notification n = buildServiceNotification();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(ID_SERVICE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(ID_SERVICE, n);
            }
        } catch (Exception e) {
            try {
                startForeground(ID_SERVICE, buildServiceNotification());
            } catch (Exception e2) {
            }
        }
        running = true;
        handler.removeCallbacks(ticker);
        if (ACTION_TEST.equals(action)) {
            startTest();
        } else if (ACTION_RESIZE.equals(action)) {
            startAdjust();
        }
        refreshNow();
        handler.postDelayed(ticker, 1000);
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        if (adjusting) {
            adjusting = false;
            prefs.edit().putBoolean("island_adjusting", false).apply();
        }
        handler.removeCallbacks(ticker);
        removeOverlay();
        cancelIslandNotification();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void saveFired() {
        try {
            prefs.edit().putStringSet("island_fired", new HashSet<String>(fired)).apply();
        } catch (Exception e) {
        }
    }

    /* ---------------- 闹钟唤醒：服务不必常驻，前台通知也不残留 ---------------- */

    private static PendingIntent wakePendingIntent(Context ctx) {
        Intent i = new Intent(ctx, IslandAlarmReceiver.class);
        i.setAction(ACTION_REFRESH);
        return PendingIntent.getBroadcast(ctx, 100, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    public static void scheduleWake(Context ctx, long at) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            PendingIntent pi = wakePendingIntent(ctx);
            boolean exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms();
            try {
                if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
                else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } catch (Exception e) {
                try { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi); } catch (Exception e2) {}
            }
        } catch (Exception e) {
        }
    }

    public static void cancelWake(Context ctx) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            am.cancel(wakePendingIntent(ctx));
        } catch (Exception e) {
        }
    }

    private int cfgInt(String key, int def, int min, int max) {
        return Math.max(min, Math.min(max, prefs.getInt(key, def)));
    }

    private long showMs() {
        return cfgInt("show_sec", 15, 5, 120) * 1000L;
    }

    private long aheadMin() {
        return cfgInt("ahead_min", 60, 5, 240);
    }

    /* ---------------- 通知渠道与通知 ---------------- */

    private void ensureChannels() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        // v0.1.12 用的 LOW 通道升级成最低优先级静默通知（旧通道删掉，避免残留）
        try { nm.deleteNotificationChannel(CH_SERVICE_OLD); } catch (Exception e) {}
        NotificationChannel ch = new NotificationChannel(CH_SERVICE, "灵动岛后台服务（静默）", NotificationManager.IMPORTANCE_MIN);
        ch.setDescription("保持灵动岛定时弹出；没有待触发事项时会自动停止，可长按本通知关闭此类别");
        ch.setSound(null, null);
        ch.enableVibration(false);
        ch.setShowBadge(false);
        ch.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
        nm.createNotificationChannel(ch);

        NotificationChannel island = new NotificationChannel(CH_ISLAND, "日程/待办灵动岛", NotificationManager.IMPORTANCE_DEFAULT);
        island.setDescription("日程与待办提前提醒（带小米超级岛参数，未授权时是普通提醒）");
        island.setSound(null, null);
        island.enableVibration(false);
        island.setShowBadge(false);
        nm.createNotificationChannel(island);
    }

    private PendingIntent openAppIntent(int requestCode) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(this, requestCode, open, flags);
    }

    private Notification buildServiceNotification() {
        Notification.Builder b = new Notification.Builder(this, CH_SERVICE);
        b.setSmallIcon(R.drawable.ic_notif)
                .setContentTitle("日迹灵动岛已开启")
                .setContentText("按设置提前提醒，弹出后自动收起 · 点按打开日迹")
                .setContentIntent(openAppIntent(10))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setPriority(Notification.PRIORITY_MIN)
                .setCategory(Notification.CATEGORY_SERVICE);
        return b.build();
    }

    /* ---------------- 悬浮岛 ---------------- */

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private int statusBarHeight() {
        int resId = getResources().getIdentifier("status_bar_height", "dimen", "android");
        return resId > 0 ? getResources().getDimensionPixelSize(resId) : dp(28);
    }

    private void vibrateOnce() {
        if (!prefs.getBoolean("vibrate", true)) return;
        try {
            Vibrator v;
            if (Build.VERSION.SDK_INT >= 31) {
                // Android 12+：通过 VibratorManager 取默认振动器
                VibratorManager vm = (VibratorManager) getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                v = vm != null ? vm.getDefaultVibrator() : null;
            } else {
                v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            }
            if (v == null || !v.hasVibrator()) return;
            long ms = 60L;
            int amp = 255;
            if (Build.VERSION.SDK_INT >= 33) {
                // 闹钟唤醒时应用在后台，必须带 USAGE_ALARM 才会被系统放行；
                // 只传 effect 的旧写法在后台会被静默丢弃，这就是之前不震的原因之一
                VibrationEffect effect = VibrationEffect.createOneShot(ms, amp);
                try {
                    v.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM));
                } catch (Exception ex) {
                    v.vibrate(effect);
                }
            } else if (Build.VERSION.SDK_INT >= 26) {
                VibrationEffect effect = VibrationEffect.createOneShot(ms, amp);
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build();
                try {
                    v.vibrate(effect, attrs);
                } catch (Exception ex) {
                    v.vibrate(effect);
                }
            } else {
                v.vibrate(ms);
            }
        } catch (Exception e) {
        }
    }

    private void ensureOverlay() {
        if (pill != null) return;
        if (!Settings.canDrawOverlays(this)) return;
        try {
            LinearLayout root = new LinearLayout(this);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setGravity(Gravity.CENTER_HORIZONTAL);

            FrameLayout wrap = new FrameLayout(this);

            final LinearLayout cap = new LinearLayout(this);
            cap.setOrientation(LinearLayout.HORIZONTAL);
            cap.setGravity(Gravity.CENTER_VERTICAL);
            cap.setClickable(true);
            cap.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (adjusting) finishAdjust(true);
                    else openMain();
                }
            });

            dotView = new View(this);
            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(Color.parseColor("#FF8A6B"));
            dotView.setBackground(dotBg);
            cap.addView(dotView);

            tvTime = new TextView(this);
            tvTime.setTextColor(Color.WHITE);
            tvTime.setTypeface(Typeface.DEFAULT_BOLD);
            tvTime.setSingleLine(true);
            cap.addView(tvTime);

            tvTitle = new TextView(this);
            tvTitle.setTextColor(Color.WHITE);
            tvTitle.setSingleLine(true);
            tvTitle.setEllipsize(TextUtils.TruncateAt.END);
            tvTitle.setLayoutParams(new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            cap.addView(tvTitle);

            tvSub = new TextView(this);
            tvSub.setTextColor(Color.parseColor("#FFD7CC"));
            tvSub.setSingleLine(true);
            tvSub.setEllipsize(TextUtils.TruncateAt.END);
            tvSub.setLayoutParams(new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            cap.addView(tvSub);

            wrap.addView(cap, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

            // 右下角的缩放圆点：像窗口右下角一样按住拖动，宽高一起变
            View grip = new View(this) {
                @Override
                protected void onDraw(Canvas canvas) {
                    super.onDraw(canvas);
                    Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
                    p.setColor(Color.WHITE);
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(dp(1.6f));
                    p.setStrokeCap(Paint.Cap.ROUND);
                    float w = getWidth(), h = getHeight();
                    float x1 = w * 0.30f, y1 = h * 0.70f, x2 = w * 0.70f, y2 = h * 0.30f;
                    canvas.drawLine(x1, y1, x2, y2, p);
                    float a = dp(4.5f);
                    canvas.drawLine(x2, y2, x2 - a, y2, p);
                    canvas.drawLine(x2, y2, x2, y2 + a, p);
                    canvas.drawLine(x1, y1, x1 + a, y1, p);
                    canvas.drawLine(x1, y1, x1, y1 - a, p);
                }
            };
            GradientDrawable hb = new GradientDrawable();
            hb.setShape(GradientDrawable.OVAL);
            hb.setColor(Color.parseColor("#E6C0533A"));
            hb.setStroke(dp(1), Color.parseColor("#CCFFFFFF"));
            grip.setBackground(hb);
            FrameLayout.LayoutParams glp = new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.BOTTOM | Gravity.END);
            glp.setMargins(0, 0, dp(1), dp(1));
            grip.setLayoutParams(glp);
            grip.setVisibility(View.GONE);
            grip.setOnTouchListener(new View.OnTouchListener() {
                float downRawX, downRawY;
                int startW, startH;

                @Override
                public boolean onTouch(View v, MotionEvent e) {
                    switch (e.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            dragging = true;
                            adjustUntil = System.currentTimeMillis() + ADJUST_IDLE_MS;
                            downRawX = e.getRawX();
                            downRawY = e.getRawY();
                            startW = curWdp;
                            startH = curHdp;
                            return true;
                        case MotionEvent.ACTION_MOVE: {
                            float density = getResources().getDisplayMetrics().density;
                            int nw = clampWidthDp(Math.round(startW + (e.getRawX() - downRawX) / density));
                            int nh = clampHeightDp(Math.round(startH + (e.getRawY() - downRawY) / density));
                            if (nw != curWdp || nh != curHdp) {
                                applyGeometry(nw, nh);
                                adjustUntil = System.currentTimeMillis() + ADJUST_IDLE_MS;
                            }
                            return true;
                        }
                        case MotionEvent.ACTION_UP:
                        case MotionEvent.ACTION_CANCEL:
                            dragging = false;
                            prefs.edit().putInt("pill_w", curWdp).putInt("pill_h", curHdp).apply();
                            adjustUntil = System.currentTimeMillis() + ADJUST_IDLE_MS;
                            Toast.makeText(IslandService.this,
                                    "灵动岛大小：" + curWdp + " × " + curHdp + " dp", Toast.LENGTH_SHORT).show();
                            return true;
                    }
                    return false;
                }
            });
            wrap.addView(grip);
            handle = grip;

            TextView done = new TextView(this);
            done.setText("完成");
            done.setTextColor(Color.WHITE);
            done.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            done.setPadding(dp(16), dp(5), dp(16), dp(5));
            GradientDrawable db = new GradientDrawable();
            db.setShape(GradientDrawable.RECTANGLE);
            db.setCornerRadius(dp(14));
            db.setColor(Color.parseColor("#C0533A"));
            done.setBackground(db);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            dlp.topMargin = dp(8);
            done.setLayoutParams(dlp);
            done.setVisibility(View.GONE);
            done.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    finishAdjust(true);
                }
            });
            doneChip = done;

            root.addView(wrap);
            root.addView(done);

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            // 状态栏下方居中；间距可在设置里 0–60dp 微调
            lp.y = statusBarHeight() + dp(cfgInt("offset_dp", 4, 0, 60));
            root.setVisibility(View.GONE);
            wm.addView(root, lp);
            pill = root;
            pillWrap = wrap;
            capsule = cap;
            overlayShown = false;
            lastOverlaySig = "";
            applyGeometry(pillWidthDp(prefs), pillHeightDp(prefs));
            setAdjustUiVisible(adjusting);
        } catch (Exception e) {
            pill = null;
            pillWrap = null;
            capsule = null;
        }
    }

    private void setAdjustUiVisible(boolean on) {
        if (handle != null) handle.setVisibility(on ? View.VISIBLE : View.GONE);
        if (doneChip != null) doneChip.setVisibility(on ? View.VISIBLE : View.GONE);
    }

    /** 按自由宽高（dp）更新胶囊尺寸、字体、圆角与内边距；高度为 44dp 时就是原来的标准样式 */
    private void applyGeometry(int wdp, int hdp) {
        curWdp = clampWidthDp(wdp);
        curHdp = clampHeightDp(hdp);
        if (pillWrap == null || capsule == null || tvTime == null || tvTitle == null || tvSub == null) return;
        int wPx = dp(curWdp), hPx = dp(curHdp);

        LinearLayout.LayoutParams wlp = (LinearLayout.LayoutParams) pillWrap.getLayoutParams();
        if (wlp == null) wlp = new LinearLayout.LayoutParams(wPx, hPx);
        wlp.width = wPx;
        wlp.height = hPx;
        wlp.gravity = Gravity.CENTER_HORIZONTAL;
        pillWrap.setLayoutParams(wlp);

        // 字号主要跟高度放大，但不能超过宽度能容纳的上限（否则 288×74 这类“偏窄偏高”的胶囊里
        // 时间和标题会被撑到放不下）；宽度约 180dp 时允许 1 倍字号
        float sc = Math.min(curHdp / (float) DEFAULT_H_DP, Math.max(0.55f, curWdp / 180f));
        // 内边距随宽度收窄，避免窄胶囊里被两侧 padding 占掉太多空间
        int padH = dp(Math.round(16f * Math.min(sc, curWdp / 220f)));
        capsule.setPadding(padH, 0, padH, 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(hPx / 2f);
        bg.setColor(Color.parseColor("#F20C0C10"));
        bg.setStroke(dp(1), Color.parseColor("#40FFFFFF"));
        capsule.setBackground(bg);

        if (dotView != null) {
            LinearLayout.LayoutParams dlp = (LinearLayout.LayoutParams) dotView.getLayoutParams();
            if (dlp == null) dlp = new LinearLayout.LayoutParams(dp(8f * sc), dp(8f * sc));
            dlp.width = dp(8f * sc);
            dlp.height = dp(8f * sc);
            dlp.rightMargin = dp(8f * sc);
            dotView.setLayoutParams(dlp);
        }

        tvTime.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f * sc);
        tvTime.setPadding(0, 0, dp(8f * sc), 0);
        // 时间过长时也能收缩，优先保住标题
        tvTime.setMaxWidth(Math.max(dp(44), Math.round(wPx * 0.45f)));
        tvTime.setEllipsize(TextUtils.TruncateAt.END);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f * sc);
        tvSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f * sc);
        LinearLayout.LayoutParams slp = (LinearLayout.LayoutParams) tvSub.getLayoutParams();
        if (slp == null) slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = dp(10f * sc);
        tvSub.setLayoutParams(slp);
        tvSub.setMaxWidth(Math.max(dp(30), Math.round(wPx * 0.42f)));

        // 按实际文字宽度决定是否显示副文案（“还有 X 分钟”），给标题留出空间
        fitContent();
        pillWrap.requestLayout();
        capsule.requestLayout();
    }

    /** 宽度不够时自动隐藏副文案，保证“时间 + 标题”至少能显示；空间富余时再把副文案放回来 */
    private void fitContent() {
        if (capsule == null || tvTime == null || tvTitle == null || tvSub == null) return;
        int wPx = dp(curWdp);
        int used = capsule.getPaddingLeft() + capsule.getPaddingRight();

        if (dotView != null) {
            LinearLayout.LayoutParams dlp = (LinearLayout.LayoutParams) dotView.getLayoutParams();
            if (dlp != null) used += dlp.width + dlp.rightMargin;
        }

        CharSequence timeCs = tvTime.getText();
        float timeW = timeCs == null ? 0 : tvTime.getPaint().measureText(timeCs.toString());
        timeW = Math.min(timeW, tvTime.getMaxWidth());
        used += Math.round(timeW) + tvTime.getPaddingRight();

        CharSequence titleCs = tvTitle.getText();
        String titleStr = titleCs == null ? "" : titleCs.toString();
        float titleFull = tvTitle.getPaint().measureText(titleStr);
        // 短标题希望完整显示；长标题至少保证约 3 个字的位置，剩下的用省略号
        float minTitle = titleStr.length() == 0 ? 0 : Math.min(titleFull, tvTitle.getTextSize() * 3f);

        CharSequence subCs = tvSub.getText();
        String subStr = subCs == null ? "" : subCs.toString();
        boolean hasSub = subStr.length() > 0;
        float subNeeded = 0;
        if (hasSub) {
            LinearLayout.LayoutParams slp = (LinearLayout.LayoutParams) tvSub.getLayoutParams();
            int leftMargin = slp != null ? slp.leftMargin : 0;
            float subW = Math.min(tvSub.getPaint().measureText(subStr), tvSub.getMaxWidth());
            subNeeded = subW + leftMargin;
        }

        float remain = wPx - used;
        boolean showSub = hasSub && (remain - subNeeded >= minTitle);
        tvSub.setVisibility(showSub ? View.VISIBLE : View.GONE);
    }

    private void removeOverlay() {
        if (pill != null && wm != null) {
            try {
                wm.removeView(pill);
            } catch (Exception e) {
            }
        }
        pill = null;
        pillWrap = null;
        capsule = null;
        dotView = null;
        handle = null;
        doneChip = null;
        tvTime = null;
        tvTitle = null;
        tvSub = null;
        overlayShown = false;
        lastOverlaySig = "";
    }

    private void openMain() {
        try {
            Intent i = new Intent(this, MainActivity.class);
            i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            startActivity(i);
        } catch (Exception e) {
        }
    }

    /* ---------------- 拖动缩放模式 ---------------- */

    private void startAdjust() {
        if (!Settings.canDrawOverlays(this)) return;
        adjusting = true;
        dragging = false;
        long now = System.currentTimeMillis();
        adjustUntil = now + ADJUST_IDLE_MS;
        curWdp = pillWidthDp(prefs);
        curHdp = pillHeightDp(prefs);
        prefs.edit().putBoolean("island_adjusting", true).apply();
        activeItem = null;
        activeKey = "";
        activeUntil = 0;
        lastOverlaySig = "";
        lastNotifSig = "";
        cancelIslandNotification();
        lastCfg = "";
        Toast.makeText(this, "拖动右下角圆点自由缩放，点「完成」保存", Toast.LENGTH_LONG).show();
    }

    private void finishAdjust(boolean announce) {
        if (!adjusting) return;
        adjusting = false;
        dragging = false;
        SharedPreferences.Editor ed = prefs.edit();
        if (curWdp > 0 && curHdp > 0) {
            ed.putInt("pill_w", curWdp);
            ed.putInt("pill_h", curHdp);
        }
        ed.putBoolean("island_adjusting", false).apply();
        removeOverlay();
        hideOverlayAndNotification();
        activeItem = null;
        activeKey = "";
        activeUntil = 0;
        lastCfg = "";
        lastOverlaySig = "";
        if (announce) {
            Toast.makeText(this, "已保存灵动岛大小：" + curWdp + " × " + curHdp + " dp", Toast.LENGTH_SHORT).show();
        }
    }

    /* ---------------- 每秒刷新 ---------------- */

    private void startTest() {
        if (adjusting) finishAdjust(false);
        long now = System.currentTimeMillis();
        activeItem = new Item("15:00", "测试提醒", "还有 58 分钟");
        activeKey = "__test__";
        activeUntil = now + showMs();
        lastOverlaySig = "";
        lastNotifSig = "";
        vibrateOnce();
    }

    private String cfgString() {
        int off = cfgInt("offset_dp", 4, 0, 60);
        if (adjusting) return "A|" + off;
        return pillWidthDp(prefs) + "|" + pillHeightDp(prefs) + "|" + off;
    }

    private void refreshNow() {
        // 宽高 / 距状态栏 / 调整模式 变化时重建悬浮窗
        String cfg = cfgString();
        if (!cfg.equals(lastCfg)) {
            lastCfg = cfg;
            removeOverlay();
            lastOverlaySig = "";
        }

        boolean canOverlay = Settings.canDrawOverlays(this);
        if (!canOverlay) {
            removeOverlay();
            if (adjusting) {
                adjusting = false;
                dragging = false;
                prefs.edit().putBoolean("island_adjusting", false).apply();
            }
        } else if (pill == null) {
            ensureOverlay();
        }

        long now = System.currentTimeMillis();

        // 拖动缩放模式：只显示预览 + 缩放圆点 + 「完成」，不跑正常提醒
        if (adjusting) {
            if (!dragging && now >= adjustUntil) {
                finishAdjust(true);
                return;
            }
            if (pill == null) return;
            tvTime.setText("15:00");
            tvTitle.setText("组会");
            tvSub.setText("还有 12 分钟");
            applyGeometry(curWdp, curHdp);
            setAdjustUiVisible(true);
            if (pillWrap != null) pillWrap.setVisibility(View.VISIBLE);
            if (pill.getVisibility() != View.VISIBLE) pill.setVisibility(View.VISIBLE);
            overlayShown = true;
            lastOverlaySig = "adjust";
            return;
        }

        boolean atStart = prefs.getBoolean("at_start", true);
        List<Candidate> cands = loadCandidates(atStart);

        // 清理已不存在的事项记录（删掉 / 改时间的事项按新 key 重新算）
        Set<String> keys = new HashSet<String>();
        for (int i = 0; i < cands.size(); i++) keys.add(cands.get(i).key);
        if (fired.retainAll(keys)) saveFired();

        // 显示时长到了：收起
        if (activeItem != null && now >= activeUntil) {
            activeItem = null;
            activeKey = "";
            activeUntil = 0;
            hideOverlayAndNotification();
        }

        // 选出一批该弹的事项：到点提醒优先于提前提醒
        if (activeItem == null) {
            List<Candidate> eb = new ArrayList<Candidate>();
            List<Candidate> ea = new ArrayList<Candidate>();
            for (int i = 0; i < cands.size(); i++) {
                Candidate c = cands.get(i);
                if (fired.contains(c.key)) continue;
                if (c.phase == 'a') {
                    if (now >= c.baseMs && now < c.baseMs + START_GRACE) ea.add(c);
                } else {
                    if (now >= c.triggerAt && now < c.baseMs) eb.add(c);
                }
            }
            List<Candidate> pick = !ea.isEmpty() ? ea : (!eb.isEmpty() ? eb : null);
            if (pick != null) {
                Collections.sort(pick, new Comparator<Candidate>() {
                    @Override
                    public int compare(Candidate x, Candidate y) {
                        if (x.triggerAt != y.triggerAt) return x.triggerAt < y.triggerAt ? -1 : 1;
                        if (x.baseMs != y.baseMs) return x.baseMs < y.baseMs ? -1 : 1;
                        return x.key.compareTo(y.key);
                    }
                });
                boolean merge = prefs.getBoolean("merge", true);
                List<Candidate> group = new ArrayList<Candidate>();
                if (merge) group.addAll(pick);
                else group.add(pick.get(0));

                Candidate f = group.get(0);
                boolean multi = group.size() > 1;
                String title = f.title + (multi ? " 等 " + group.size() + " 项" : "");
                String sub;
                if (f.phase == 'a') sub = f.isEvent ? "开始了" : "到点了";
                else sub = "还有 " + fmtRemain(f.baseMs - now);

                activeItem = new Item(f.label, title, sub);
                activeKey = f.key;
                activeUntil = now + showMs();
                for (int i = 0; i < group.size(); i++) fired.add(group.get(i).key);
                saveFired();
                lastOverlaySig = "";
                lastNotifSig = "";
                vibrateOnce();
            }
        }

        if (activeItem == null) {
            hideOverlayAndNotification();
            // 没有需要立刻显示的事项：把下一次提醒交给闹钟，服务停掉，前台常驻通知也随之消失。
            // 30 秒内就有提醒的，留着 ticker 继续跑，避免反复起停。
            long next = nextDueTime(cands);
            if (next > now + 30000L) {
                scheduleWake(this, next);
                handler.removeCallbacks(ticker);
                stopSelf();
            } else if (next <= now) {
                cancelWake(this);
                handler.removeCallbacks(ticker);
                stopSelf();
            }
            return;
        }

        if (pill != null) {
            setAdjustUiVisible(false);
            if (pillWrap != null) pillWrap.setVisibility(View.VISIBLE);
            String sig = activeItem.time + "|" + activeItem.title + "|" + activeItem.sub;
            if (!sig.equals(lastOverlaySig) || !overlayShown) {
                tvTime.setText(activeItem.time);
                tvTitle.setText(activeItem.title);
                tvSub.setText(activeItem.sub);
                fitContent();
                pill.setVisibility(View.VISIBLE);
                overlayShown = true;
                lastOverlaySig = sig;
            }
        }

        String nsig = activeItem.time + "|" + activeItem.title + "|" + activeItem.sub;
        if (!nsig.equals(lastNotifSig)) {
            showIslandNotification(activeItem);
        }
    }

    private void hideOverlayAndNotification() {
        if (pill != null && overlayShown) {
            pill.setVisibility(View.GONE);
            overlayShown = false;
            lastOverlaySig = "";
        }
        cancelIslandNotification();
    }

    private List<Candidate> loadCandidates(boolean atStart) {
        List<Candidate> out = new ArrayList<Candidate>();
        String raw = prefs.getString("island_data", "");
        if (raw == null || raw.length() == 0) return out;
        JSONArray arr;
        try {
            arr = new JSONObject(raw).optJSONArray("items");
        } catch (Exception e) {
            return out;
        }
        if (arr == null) return out;
        long ahead = aheadMin() * 60 * 1000L;

        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String type = o.optString("type", "todo");
            String text = o.optString("text", "").trim();
            String key = o.optString("key", "");
            String id = o.optString("id", "");
            if (text.length() == 0 || key.length() == 0) continue;

            if ("event".equals(type)) {
                if (o.optBoolean("done", false)) continue;
                String st = o.optString("start", "").trim();
                String en = o.optString("end", "").trim();
                String baseHm = st.length() > 0 ? st : en;
                if (baseHm.length() == 0) continue;
                long base = parseMs(key, baseHm);
                if (base < 0) continue;
                String label = st.length() > 0 ? st : ("至 " + en);
                String idKey = "e|" + key + "|" + id + "|" + st + "|" + en;
                out.add(new Candidate("b|" + idKey, 'b', true, label, text, base - ahead, base));
                if (atStart) out.add(new Candidate("a|" + idKey, 'a', true, label, text, base, base));
            } else {
                if (o.optBoolean("done", false)) continue;
                String tm = o.optString("time", "").trim();
                if (tm.length() == 0) continue;
                long t = parseMs(key, tm);
                if (t < 0) continue;
                String idKey = "t|" + key + "|" + id + "|" + tm;
                out.add(new Candidate("b|" + idKey, 'b', false, tm, text, t - ahead, t));
                if (atStart) out.add(new Candidate("a|" + idKey, 'a', false, tm, text, t, t));
            }
        }
        return out;
    }

    private long parseMs(String dateKey, String hm) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA);
            f.setLenient(false);
            Date d = f.parse(dateKey + " " + hm);
            return d != null ? d.getTime() : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    /** 未触发候选里最近的一次提醒时间（提前提醒取 triggerAt，到点提醒取 baseMs）；没有则返回 0 */
    private long nextDueTime(List<Candidate> cands) {
        long now = System.currentTimeMillis();
        long best = 0;
        for (Candidate c : cands) {
            if (fired.contains(c.key)) continue;
            long t = c.phase == 'a' ? c.baseMs : c.triggerAt;
            if (t > now && (best == 0 || t < best)) best = t;
        }
        return best;
    }

    private String fmtRemain(long ms) {
        long sec = Math.max(0, ms / 1000);
        if (sec < 60) return "不到 1 分钟";
        long min = (sec + 59) / 60;
        if (min < 60) return min + " 分钟";
        long h = min / 60, m = min % 60;
        return h + " 小时" + (m > 0 ? " " + m + " 分钟" : "");
    }

    /* ---------------- 通知（超级岛参数 + 普通提醒兜底） ---------------- */

    private void cancelIslandNotification() {
        if (lastNotifSig.length() == 0) return;
        lastNotifSig = "";
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(ID_ISLAND);
        } catch (Exception e) {
        }
    }

    private void showIslandNotification(Item it) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (!nm.areNotificationsEnabled()) {
                lastNotifSig = "";
                return;
            }
            Notification.Builder b = new Notification.Builder(this, CH_ISLAND)
                    .setSmallIcon(R.drawable.ic_notif)
                    .setContentTitle(it.time + " " + it.title)
                    .setContentText(it.sub)
                    .setContentIntent(openAppIntent(11))
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .setShowWhen(false)
                    .setColor(0xFFC0533A)
                    .setCategory(Notification.CATEGORY_EVENT)
                    .setVisibility(Notification.VISIBILITY_PUBLIC);

            // 参考小米澎湃 OS 开发者平台「超级岛」通知协议：普通通知 + extras["miui.focus.param"]。
            // 只有在小米开发者平台开通了超级岛服务并通过审核的包，系统才会把它渲染成岛；
            // 未开通的包 / 非 HyperOS 3+ 设备上，这条通知就是普通提醒（不影响悬浮岛）。
            Bundle extras = new Bundle();
            String param = buildFocusParam(it);
            if (param.length() > 0) {
                extras.putString("miui.focus.param", param);
                Bundle pics = new Bundle();
                pics.putParcelable("miui.focus.pic_imageText", Icon.createWithResource(this, R.drawable.ic_notif));
                extras.putBundle("miui.focus.pics", pics);
                b.addExtras(extras);
            }
            nm.notify(ID_ISLAND, b.build());
            lastNotifSig = it.time + "|" + it.title + "|" + it.sub;
        } catch (Exception e) {
            lastNotifSig = "";
        }
    }

    private String buildFocusParam(Item it) {
        try {
            JSONObject picInfo = new JSONObject();
            picInfo.put("type", 1);
            picInfo.put("pic", "miui.focus.pic_imageText");

            JSONObject textInfo = new JSONObject();
            textInfo.put("frontTitle", it.time);
            textInfo.put("title", it.title);
            textInfo.put("content", it.sub);
            textInfo.put("useHighLight", false);

            JSONObject left = new JSONObject();
            left.put("type", 1);
            left.put("picInfo", new JSONObject(picInfo.toString()));
            left.put("miui.focus.paramtextInfo", textInfo);

            JSONObject big = new JSONObject();
            big.put("imageTextInfoLeft", left);
            big.put("picInfo", new JSONObject(picInfo.toString()));

            JSONObject small = new JSONObject();
            small.put("picInfo", new JSONObject(picInfo.toString()));

            JSONObject island = new JSONObject();
            island.put("islandProperty", 1);
            island.put("islandTimeout", 60);
            island.put("bigIslandArea", big);
            island.put("smallIslandArea", small);

            JSONObject base = new JSONObject();
            base.put("title", it.time + " " + it.title);
            base.put("content", it.sub);
            base.put("colorTitle", "#C0533A");
            base.put("type", 1);

            JSONObject pv = new JSONObject();
            pv.put("protocol", 1);
            pv.put("business", "schedule");
            pv.put("enableFloat", true);
            pv.put("updatable", true);
            pv.put("param_island", island);
            pv.put("baseInfo", base);

            JSONObject root = new JSONObject();
            root.put("param_v2", pv);
            return root.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
