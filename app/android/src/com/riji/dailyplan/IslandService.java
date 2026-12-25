package com.riji.dailyplan;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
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
import android.graphics.drawable.Drawable;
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
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.LinearInterpolator;
import android.view.animation.OvershootInterpolator;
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
 *  - 卡片式布局（类似原生超级岛）：标题行 + 分隔线 + 时间/「稍后提醒」按钮，宽 240–480dp、高 76–150dp，默认 330×100dp；
 *    可用设置页滑块或拖动右下角圆点自由缩放；点「稍后提醒」后按设置的时长（5/10/15/30 分钟）再弹一次；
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

    public static final int MIN_W_DP = 240;
    public static final int MAX_W_DP = 480;
    public static final int DEFAULT_W_DP = 330;
    public static final int MIN_H_DP = 76;
    public static final int MAX_H_DP = 150;
    public static final int DEFAULT_H_DP = 100;
    public static final int LAYOUT_VERSION = 2;

    private static final String PREFS = "riji_island";
    private static final String CH_SERVICE = "riji_island_service_v2";
    private static final String CH_SERVICE_OLD = "riji_island_service";
    private static final String CH_ISLAND = "riji_island_items";
    private static final int ID_SERVICE = 1000;
    private static final int ID_ISLAND = 1001;

    private static final long START_GRACE = 5 * 60 * 1000L; // “到点再弹一次”的 5 分钟宽限窗口
    private static final long ADJUST_IDLE_MS = 90 * 1000L;  // 拖动缩放模式：90 秒没碰自动结束
    private static final long ENTER_MS = 380L;               // 从顶部滑入的时长
    private static final long EXIT_MS = 240L;                // 向上滑出收起的时长
    private static final long STOP_DELAY_MS = 460L;          // 收起动画播完再停服务，避免动画被截断

    private final Handler handler = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private WindowManager wm;
    private LinearLayout pill;     // 悬浮窗根容器（竖向：卡片 + 调整模式的「完成」按钮）
    private FrameLayout pillWrap;  // 固定宽高的卡片外框
    private LinearLayout capsule;  // 卡片本体（两行布局：标题行 + 时间行）
    private View handle;           // 右下角拖动缩放的圆点（仅调整模式显示）
    private TextView doneChip;     // 「完成」按钮（仅调整模式显示）
    private LinearLayout headerRow, bodyRow, timeRow;
    private View badgeView, dividerView, grabberView;
    private TextView tvTitle, tvTimeLabel, tvTime, tvSub, btnSnooze;
    // 紧凑态胶囊（模仿 iPhone 原生灵动岛的收起态）：黑色小胶囊，图标 + 标题 + 倒计时
    private LinearLayout miniPill;
    private View miniBadge;
    private TextView miniTitle, miniSub;
    private boolean miniShown = false;   // 紧凑态胶囊是否在显示
    private boolean miniHiding = false;  // 紧凑态收起动画进行中
    private ValueAnimator miniHideAnim = null;
    private long miniDeadline = 0;       // 紧凑态应消失的时刻（事项开始后）；0 表示不自动消失
    private boolean overlayShown = false;
    private boolean overlayHiding = false;
    private ValueAnimator hideAnim = null; // 胶囊收起动画（手动逐帧，兼容低版本）
    private int animSeq = 0;
    private int touchSlop = 0;
    private String lastOverlaySig = "";
    private String lastNotifSig = "";
    private String lastCfg = "";

    private final Runnable stopRunnable = new Runnable() {
        @Override
        public void run() {
            stopSelf();
        }
    };

    private int curWdp = DEFAULT_W_DP;
    private int curHdp = DEFAULT_H_DP;
    private long adjustUntil = 0;
    private boolean dragging = false;

    private String activeKey = "";
    private Item activeItem = null;
    private long activeUntil = 0;
    private long activeBaseMs = 0;   // 当前事项的开始时刻（紧凑态倒计时用）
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

    /** 旧版（单行胶囊）的宽高不适用于新卡片布局：升级到卡片布局时重置一次默认尺寸 */
    public static void ensureLayoutVersion(SharedPreferences sp) {
        if (sp.getInt("pill_layout_v", 1) < LAYOUT_VERSION) {
            sp.edit()
                    .putInt("pill_w", DEFAULT_W_DP)
                    .putInt("pill_h", DEFAULT_H_DP)
                    .putInt("pill_layout_v", LAYOUT_VERSION)
                    .apply();
        }
    }

    /** 当前宽度（dp）。还没设过时返回默认宽度 */
    public static int pillWidthDp(SharedPreferences sp) {
        if (sp.contains("pill_w")) return clampWidthDp(sp.getInt("pill_w", DEFAULT_W_DP));
        return DEFAULT_W_DP;
    }

    /** 当前高度（dp）。还没设过时返回默认高度 */
    public static int pillHeightDp(SharedPreferences sp) {
        if (sp.contains("pill_h")) return clampHeightDp(sp.getInt("pill_h", DEFAULT_H_DP));
        return DEFAULT_H_DP;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        ensureLayoutVersion(prefs);
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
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
            handler.removeCallbacks(ticker);
            handler.removeCallbacks(stopRunnable);
            stopSelf();
            return START_NOT_STICKY;
        }
        handler.removeCallbacks(stopRunnable);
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
        handler.removeCallbacks(stopRunnable);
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

    private int snoozeMin() {
        int v = prefs.getInt("snooze_min", 10);
        if (v != 5 && v != 10 && v != 15 && v != 30) v = 10;
        return v;
    }

    /* ---------------- 稍后提醒 ---------------- */

    private JSONObject readSnooze() {
        String raw = prefs.getString("island_snooze", "");
        if (raw == null || raw.length() == 0) return null;
        try {
            JSONObject o = new JSONObject(raw);
            return o.optLong("until", 0) > 0 ? o : null;
        } catch (Exception e) {
            return null;
        }
    }

    private void clearSnooze() {
        prefs.edit().remove("island_snooze").apply();
    }

    /** 点岛上「稍后提醒」：收起当前卡片，保存稍后再弹的内容，几分钟后由闹钟重新拉起 */
    private void snoozeActive() {
        if (adjusting || activeItem == null) return;
        int mins = snoozeMin();
        long until = System.currentTimeMillis() + mins * 60L * 1000L;
        try {
            JSONObject o = new JSONObject();
            o.put("until", until);
            o.put("key", activeKey == null ? "" : activeKey);
            o.put("time", activeItem.time);
            o.put("title", activeItem.title);
            o.put("sub", activeItem.sub);
            prefs.edit().putString("island_snooze", o.toString()).apply();
        } catch (Exception e) {
            return;
        }
        activeItem = null;
        activeKey = "";
        activeUntil = 0;
        activeBaseMs = 0;
        miniDeadline = 0;
        hideMiniPillImmediate();
        lastOverlaySig = "";
        // 先收起通知（cancel 内部会清空 lastNotifSig），再播放收起动画
        hideOverlayAndNotification();
        scheduleWake(this, until);
        Toast.makeText(this, "已稍后提醒：" + mins + " 分钟后", Toast.LENGTH_SHORT).show();
        handler.removeCallbacks(ticker);
        handler.removeCallbacks(stopRunnable);
        handler.postDelayed(stopRunnable, STOP_DELAY_MS + 40);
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

            // 卡片本体：模拟系统原生超级岛的“标题 + 分隔线 + 时间/稍后提醒”两行布局
            final LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setClickable(true);
            card.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (adjusting) finishAdjust(true);
                    else openMain();
                }
            });

            // ---- 第一行：标题 + 右上角小图标 ----
            headerRow = new LinearLayout(this);
            headerRow.setOrientation(LinearLayout.HORIZONTAL);
            headerRow.setGravity(Gravity.CENTER_VERTICAL);

            tvTitle = new TextView(this);
            tvTitle.setTextColor(Color.WHITE);
            tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
            tvTitle.setSingleLine(true);
            tvTitle.setEllipsize(TextUtils.TruncateAt.END);
            headerRow.addView(tvTitle, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            badgeView = new View(this) {
                @Override
                protected void onDraw(Canvas canvas) {
                    super.onDraw(canvas);
                    float w = getWidth(), h = getHeight();
                    float r = w * 0.28f;
                    Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
                    p.setColor(Color.parseColor("#CFE8FF"));
                    canvas.drawRoundRect(0, 0, w, h, r, r, p);
                    p.setColor(Color.parseColor("#69B4F0"));
                    canvas.drawRoundRect(w * 0.18f, h * 0.56f, w * 0.82f, h * 0.82f,
                            r * 0.4f, r * 0.4f, p);
                    p.setColor(Color.WHITE);
                    canvas.drawCircle(w * 0.68f, h * 0.32f, w * 0.11f, p);
                }
            };
            headerRow.addView(badgeView, new LinearLayout.LayoutParams(dp(20), dp(20)));
            card.addView(headerRow, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

            // ---- 分隔线 ----
            dividerView = new View(this);
            GradientDrawable divBg = new GradientDrawable();
            divBg.setColor(Color.parseColor("#26FFFFFF"));
            dividerView.setBackground(divBg);
            card.addView(dividerView, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));

            // ---- 第二行：左侧「时间」小标签 + 大时间；右侧「稍后提醒」按钮 ----
            bodyRow = new LinearLayout(this);
            bodyRow.setOrientation(LinearLayout.HORIZONTAL);
            bodyRow.setGravity(Gravity.CENTER_VERTICAL);

            LinearLayout leftCol = new LinearLayout(this);
            leftCol.setOrientation(LinearLayout.VERTICAL);
            leftCol.setGravity(Gravity.CENTER_VERTICAL);

            tvTimeLabel = new TextView(this);
            tvTimeLabel.setText("时间");
            tvTimeLabel.setTextColor(Color.parseColor("#78B7FF"));
            tvTimeLabel.setSingleLine(true);
            leftCol.addView(tvTimeLabel);

            timeRow = new LinearLayout(this);
            timeRow.setOrientation(LinearLayout.HORIZONTAL);
            timeRow.setGravity(Gravity.CENTER_VERTICAL);

            tvTime = new TextView(this);
            tvTime.setTextColor(Color.WHITE);
            tvTime.setTypeface(Typeface.DEFAULT_BOLD);
            tvTime.setSingleLine(true);
            timeRow.addView(tvTime);

            tvSub = new TextView(this);
            tvSub.setTextColor(Color.parseColor("#C9C9CE"));
            tvSub.setSingleLine(true);
            tvSub.setEllipsize(TextUtils.TruncateAt.END);
            timeRow.addView(tvSub, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            leftCol.addView(timeRow, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

            bodyRow.addView(leftCol, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            btnSnooze = new TextView(this);
            btnSnooze.setText("稍后提醒");
            btnSnooze.setTextColor(Color.WHITE);
            btnSnooze.setGravity(Gravity.CENTER);
            btnSnooze.setSingleLine(true);
            btnSnooze.setClickable(true);
            btnSnooze.setFocusable(false);
            Drawable clock = null;
            try { clock = getResources().getDrawable(R.drawable.ic_clock); } catch (Exception ignore) {}
            if (clock != null) {
                clock = clock.mutate();
                clock.setBounds(0, 0, dp(14), dp(14));
                btnSnooze.setCompoundDrawables(clock, null, null, null);
                btnSnooze.setCompoundDrawablePadding(dp(5));
            }
            btnSnooze.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (!adjusting) snoozeActive();
                }
            });
            bodyRow.addView(btnSnooze, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

            card.addView(bodyRow, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

            // 底部小横条，接近系统原生岛的手感
            grabberView = new View(this);
            GradientDrawable grabBg = new GradientDrawable();
            grabBg.setCornerRadius(dp(2));
            grabBg.setColor(Color.parseColor("#4DFFFFFF"));
            grabberView.setBackground(grabBg);
            LinearLayout.LayoutParams grabLp = new LinearLayout.LayoutParams(dp(32), Math.max(2, dp(3)));
            grabLp.gravity = Gravity.CENTER_HORIZONTAL;
            card.addView(grabberView, grabLp);

            wrap.addView(card, new FrameLayout.LayoutParams(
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

            // ---- 紧凑态胶囊（收起后的原生灵动岛形态）----
            final LinearLayout mini = new LinearLayout(this);
            mini.setOrientation(LinearLayout.HORIZONTAL);
            mini.setGravity(Gravity.CENTER_VERTICAL);
            mini.setClickable(true);
            mini.setPadding(dp(12), dp(6), dp(14), dp(6));

            miniBadge = new View(this) {
                @Override
                protected void onDraw(Canvas canvas) {
                    super.onDraw(canvas);
                    float w = getWidth(), h = getHeight();
                    Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
                    p.setColor(Color.parseColor("#CFE8FF"));
                    canvas.drawRoundRect(0, 0, w, h, w * 0.28f, w * 0.28f, p);
                    p.setColor(Color.parseColor("#69B4F0"));
                    canvas.drawRoundRect(w * 0.18f, h * 0.56f, w * 0.82f, h * 0.82f, w * 0.11f, w * 0.11f, p);
                    p.setColor(Color.WHITE);
                    canvas.drawCircle(w * 0.68f, h * 0.32f, w * 0.11f, p);
                }
            };
            mini.addView(miniBadge, new LinearLayout.LayoutParams(dp(16), dp(16)));

            miniTitle = new TextView(this);
            miniTitle.setTextColor(Color.WHITE);
            miniTitle.setTypeface(Typeface.DEFAULT_BOLD);
            miniTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            miniTitle.setSingleLine(true);
            miniTitle.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams mtlp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            mtlp.leftMargin = dp(8);
            mini.addView(miniTitle, mtlp);

            miniSub = new TextView(this);
            miniSub.setTextColor(Color.parseColor("#B9B9BE"));
            miniSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            miniSub.setSingleLine(true);
            LinearLayout.LayoutParams mslp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            mslp.leftMargin = dp(10);
            mini.addView(miniSub, mslp);

            GradientDrawable miniBg = new GradientDrawable();
            miniBg.setShape(GradientDrawable.RECTANGLE);
            miniBg.setCornerRadius(dp(19));
            miniBg.setColor(Color.parseColor("#F21B1B1D"));
            miniBg.setStroke(dp(1), Color.parseColor("#30FFFFFF"));
            mini.setBackground(miniBg);

            mini.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (adjusting) return;
                    // 点紧凑态胶囊：重新展开成卡片
                    expandFromMini();
                }
            });
            attachMiniTouch(mini);
            mini.setVisibility(View.GONE);
            miniPill = mini;

            root.addView(wrap);
            root.addView(mini);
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
            // 窗口贴屏幕最顶（覆盖状态栏下方区域）：卡片从屏幕上方滑下来时能像通知一样从状态栏后面冒出来。
            // 用顶部内边距把卡片放在“状态栏 + 间距”的位置；间距可在设置里 0–60dp 微调
            lp.y = 0;
            root.setPadding(0, statusBarHeight() + dp(cfgInt("offset_dp", 4, 0, 60)), 0, 0);
            root.setVisibility(View.GONE);
            wm.addView(root, lp);
            pill = root;
            pillWrap = wrap;
            capsule = card;
            overlayShown = false;
            overlayHiding = false;
            lastOverlaySig = "";
            attachCardTouch(card);
            applyGeometry(pillWidthDp(prefs), pillHeightDp(prefs));
            setAdjustUiVisible(adjusting);
        } catch (Exception e) {
            pill = null;
            pillWrap = null;
            capsule = null;
        }
    }

    /* ---------------- 进出场动画 & 跟手滑动 ---------------- */

    /** 卡片最终位置距屏幕顶部的距离（状态栏 + 设置里的间距） */
    private int overlayTopInsetPx() {
        return statusBarHeight() + dp(cfgInt("offset_dp", 4, 0, 60));
    }

    /** 完全藏到屏幕上方需要的位移（负值），比卡片本身再多一点，确保滑出时彻底不见 */
    private float hiddenOffsetPx() {
        return -(overlayTopInsetPx() + dp(curHdp) + dp(28));
    }

    private void resetOverlayTransform() {
        if (pill == null) return;
        pill.setTranslationY(0f);
        pill.setAlpha(1f);
        pill.setScaleX(1f);
        pill.setScaleY(1f);
        resetCapsuleValues();
    }

    /** 只重置卡片外框的形态（不碰整窗拖拽位移） */
    private void resetCapsuleValues() {
        if (pillWrap == null) return;
        pillWrap.setTranslationX(0f);
        pillWrap.setTranslationY(0f);
        pillWrap.setScaleX(1f);
        pillWrap.setScaleY(1f);
        pillWrap.setAlpha(1f);
    }

    private void resetCapsuleTransform() {
        if (pillWrap == null) return;
        pillWrap.animate().cancel();
        resetCapsuleValues();
    }

    /** 像通知一样从顶部滑下来：从屏幕上沿外、略小略透明 → 落到位并带一点回弹 */
    private void showOverlayAnimated() {
        if (pill == null) return;
        // 展开卡片前先收起紧凑态胶囊（两态互斥）
        hideMiniPillImmediate();
        final View v = pill;
        animSeq++;
        cancelHideAnim();
        boolean resuming = (v.getVisibility() == View.VISIBLE && !overlayHiding
                && (v.getTranslationY() < -dp(2) || v.getAlpha() < 0.98f));
        v.animate().cancel();
        if (pillWrap != null) pillWrap.animate().cancel();
        overlayHiding = false;
        if (!resuming) resetCapsuleTransform();
        v.setVisibility(View.VISIBLE);
        v.setPivotX(dp(curWdp) / 2f);
        v.setPivotY(0f);
        if (!resuming) {
            v.setTranslationY(hiddenOffsetPx());
            v.setAlpha(0f);
            v.setScaleX(0.92f);
            v.setScaleY(0.92f);
        }
        v.animate()
                .translationY(0f)
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(ENTER_MS)
                .setInterpolator(new OvershootInterpolator(0.65f))
                .withLayer()
                .start();
    }

    /** 收起：像系统超级岛一样把卡片收成小胶囊再消失（拖拽中已向上滑出的继续滑走）；结束后才真正 GONE */
    private void hideOverlayAnimated(boolean immediate) {
        if (pill == null) {
            cancelHideAnim();
            overlayShown = false;
            overlayHiding = false;
            lastOverlaySig = "";
            return;
        }
        final View v = pill;
        final View wrap = pillWrap;
        if (!overlayShown && !overlayHiding) {
            if (immediate) {
                v.animate().cancel();
                if (wrap != null) wrap.animate().cancel();
                cancelHideAnim();
                animSeq++;
                v.setVisibility(View.GONE);
                resetOverlayTransform();
            }
            return;
        }
        // 已经在收起动画里（同一 tick 可能被调两次）：别重启动画，让它播完
        if (overlayHiding && !immediate) return;
        overlayShown = false;
        lastOverlaySig = "";
        animSeq++;
        final int seq = animSeq;
        v.animate().cancel();
        if (wrap != null) wrap.animate().cancel();
        cancelHideAnim();
        if (immediate) {
            overlayHiding = false;
            v.setVisibility(View.GONE);
            resetOverlayTransform();
            showMiniPill();
            return;
        }
        overlayHiding = true;
        boolean draggedUp = Math.abs(v.getTranslationY()) > dp(2)
                || v.getAlpha() < 0.98f || v.getScaleX() < 0.99f;
        if (wrap == null) {
            // 异常兜底：没有外层容器时还是整块滑出
            v.setPivotX(dp(curWdp) / 2f);
            v.setPivotY(0f);
            v.animate()
                    .translationY(hiddenOffsetPx())
                    .alpha(0f)
                    .scaleX(0.96f)
                    .scaleY(0.96f)
                    .setDuration(EXIT_MS)
                    .setInterpolator(new AccelerateInterpolator(1.6f))
                    .withLayer()
                    .withEndAction(new Runnable() {
                        @Override
                        public void run() {
                            if (seq != animSeq || overlayShown) return;
                            overlayHiding = false;
                            if (pill == v) {
                                v.setVisibility(View.GONE);
                                resetOverlayTransform();
                                showMiniPill();
                            }
                        }
                    })
                    .start();
            return;
        }
        if (draggedUp) {
            // 上滑甩掉之后也走胶囊收尾：先弹回顶部原位，再收成小胶囊淡出，不再整块滑出屏幕
            v.animate()
                    .translationY(0f)
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(150)
                    .setInterpolator(new DecelerateInterpolator(1.4f))
                    .withLayer()
                    .withEndAction(new Runnable() {
                        @Override
                        public void run() {
                            if (seq != animSeq || overlayShown || pill != v || wrap != pillWrap) return;
                            playCapsuleCollapse(v, wrap, seq);
                        }
                    })
                    .start();
            return;
        }
        playCapsuleCollapse(v, wrap, seq);
    }

    /** 整张卡片向顶部中央收成小胶囊，再缩小淡出；结束后才真正 GONE */
    private void playCapsuleCollapse(final View v, final View wrap, final int seq) {
        // 用单个 ValueAnimator 手动逐帧算两段：不依赖 ViewPropertyAnimator 的复用/嵌套 withEndAction，
        // 旧版 Android 上也能稳定播完；中途被 show 打断时 seq 对不上直接丢弃这一帧。
        v.setTranslationY(0f);
        v.setAlpha(1f);
        v.setScaleX(1f);
        v.setScaleY(1f);
        wrap.setPivotX(dp(curWdp) / 2f);
        wrap.setPivotY(0f);
        wrap.setTranslationX(0f);
        wrap.setTranslationY(0f);
        wrap.setAlpha(1f);
        wrap.setScaleX(1f);
        wrap.setScaleY(1f);
        final float lift1 = dp(5);
        final float lift2 = dp(20);
        final float split = 150f / 330f;
        final DecelerateInterpolator dec = new DecelerateInterpolator(1.5f);
        final AccelerateInterpolator acc = new AccelerateInterpolator(1.7f);
        ValueAnimator a = ValueAnimator.ofFloat(0f, 1f);
        a.setDuration(330L);
        a.setInterpolator(new LinearInterpolator());
        a.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator anim) {
                if (seq != animSeq || pill != v || overlayShown) return;
                float t = anim.getAnimatedFraction();
                if (t < split) {
                    float e = dec.getInterpolation(t / split);
                    wrap.setScaleX(1f - 0.40f * e);
                    wrap.setScaleY(1f - 0.38f * e);
                    wrap.setTranslationY(-lift1 * e);
                } else {
                    float e = acc.getInterpolation((t - split) / (1f - split));
                    wrap.setScaleX(0.60f - 0.32f * e);
                    wrap.setScaleY(0.62f - 0.30f * e);
                    wrap.setTranslationY(-lift1 - (lift2 - lift1) * e);
                    wrap.setAlpha(1f - e);
                }
            }
        });
        a.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (hideAnim == animation) hideAnim = null;
                if (seq != animSeq || overlayShown) return;
                overlayHiding = false;
                if (pill == v) {
                    v.setVisibility(View.GONE);
                    resetOverlayTransform();
                    // 收起成紧凑态胶囊（原生灵动岛形态），而不是彻底消失
                    showMiniPill();
                }
            }
        });
        hideAnim = a;
        a.start();
    }

    /** 取消正在播的胶囊收起动画（seq 变化后旧回调会自动失效） */
    private void cancelHideAnim() {
        if (hideAnim != null) {
            try { hideAnim.cancel(); } catch (Exception e) {}
            hideAnim = null;
        }
    }

    /** 用户把紧凑态胶囊上滑甩掉：真正关闭这条提醒，不再重复弹出 */
    private void dismissActiveByUser() {
        if (adjusting) return;
        // 关键：标记为「已提醒」，否则下一秒 refreshNow 会把仍在提醒窗口期的同一条事项重新选中、又弹出来
        if (activeKey != null && activeKey.length() > 0 && !"__test__".equals(activeKey)) {
            fired.add(activeKey);
            saveFired();
        }
        activeItem = null;
        activeKey = "";
        activeUntil = 0;
        miniDeadline = 0;
        activeBaseMs = 0;
        hideMiniPillAnimated();
        cancelIslandNotification();
    }

    /* ---------------- 紧凑态胶囊（原生灵动岛收起态） ---------------- */

    /** 展开卡片 → 紧凑态胶囊：从顶部滑入一个小胶囊，内容为图标 + 标题 + 倒计时 */
    private void showMiniPill() {
        if (pill == null || miniPill == null || miniShown || adjusting) return;
        if (activeItem == null) return;
        updateMiniContent();
        miniShown = true;
        miniHiding = false;
        cancelMiniHideAnim();
        final View m = miniPill;
        m.setVisibility(View.VISIBLE);
        m.setAlpha(0f);
        m.setScaleX(0.6f);
        m.setScaleY(0.6f);
        m.setTranslationY(-dp(6));
        m.animate().cancel();
        m.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .translationY(0f)
                .setDuration(220)
                .setInterpolator(new OvershootInterpolator(1.2f))
                .withLayer()
                .start();
    }

    /** 立刻隐藏紧凑态胶囊（不做动画），用于展开卡片前 */
    private void hideMiniPillImmediate() {
        cancelMiniHideAnim();
        if (miniPill == null) return;
        miniPill.animate().cancel();
        miniPill.setVisibility(View.GONE);
        miniShown = false;
        miniHiding = false;
    }

    /** 紧凑态胶囊收起动画（上滑关闭 / 自动消失时用） */
    private void hideMiniPillAnimated() {
        if (miniPill == null || !miniShown) {
            miniShown = false;
            miniHiding = false;
            if (miniPill != null) miniPill.setVisibility(View.GONE);
            return;
        }
        if (miniHiding) return;
        miniHiding = true;
        final View m = miniPill;
        m.animate().cancel();
        m.animate()
                .alpha(0f)
                .scaleX(0.6f)
                .scaleY(0.6f)
                .translationY(-dp(8))
                .setDuration(180)
                .setInterpolator(new AccelerateInterpolator(1.5f))
                .withLayer()
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        miniHiding = false;
                        miniShown = false;
                        m.setVisibility(View.GONE);
                        m.setAlpha(1f);
                        m.setScaleX(1f);
                        m.setScaleY(1f);
                        m.setTranslationY(0f);
                    }
                })
                .start();
    }

    private void cancelMiniHideAnim() {
        if (miniHideAnim != null) {
            try { miniHideAnim.cancel(); } catch (Exception e) {}
            miniHideAnim = null;
        }
    }

    /** 更新紧凑态胶囊的文字：标题 + 倒计时（如「23:42 开始」/「还有 58 分钟」） */
    private void updateMiniContent() {
        if (miniTitle == null || miniSub == null || activeItem == null) return;
        miniTitle.setText(activeItem.title);
        miniSub.setText(miniCountdownText());
    }

    /** 紧凑态倒计时文字；到点后显示「开始了」/「到点了」 */
    private String miniCountdownText() {
        if (activeItem == null) return "";
        long remain = miniDeadline - System.currentTimeMillis();
        if (miniDeadline > 0 && remain > 0) {
            if (remain < 60000) {
                long sec = (remain + 999) / 1000;
                return sec + " 秒";
            }
            long min = (remain + 59999) / 60000;
            return min < 60 ? (min + " 分钟") : ((min / 60) + " 小时");
        }
        return activeItem.sub;
    }

    /** 设置紧凑态应消失的时刻（事项开始时刻）；到点自动收起并清理 */
    private void setMiniDeadline(long deadlineMs) {
        miniDeadline = deadlineMs;
    }

    /** 点紧凑态胶囊：重新展开成大卡片 */
    private void expandFromMini() {
        if (pill == null || activeItem == null) return;
        hideMiniPillImmediate();
        if (pillWrap != null) pillWrap.setVisibility(View.VISIBLE);
        overlayShown = false;
        lastOverlaySig = "";
        showOverlayAnimated();
    }

    /** 紧凑态胶囊手势：点击展开（clickListener 已挂）、上滑关闭 */
    private void attachMiniTouch(final View mini) {
        mini.setOnTouchListener(new View.OnTouchListener() {
            float downRawY;
            long downTime;
            boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                if (adjusting) return false;
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawY = e.getRawY();
                        downTime = System.currentTimeMillis();
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dy = e.getRawY() - downRawY;
                        if (!moved && Math.abs(dy) > Math.max(touchSlop, dp(4))) moved = true;
                        if (!moved) return true;
                        float trans = dy < 0 ? dy : dy * 0.3f; // 上滑跟手，下拉阻尼
                        v.setTranslationY(trans);
                        float prog = Math.min(1f, Math.max(0f, -dy / dp(48)));
                        v.setAlpha(1f - prog * 0.6f);
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL: {
                        float dy = e.getRawY() - downRawY;
                        boolean quickFling = dy < 0 && (System.currentTimeMillis() - downTime) < 260 && -dy > dp(24);
                        if (!moved) {
                            v.animate().translationY(0f).alpha(1f).setDuration(150).start();
                            if (e.getActionMasked() == MotionEvent.ACTION_UP) v.performClick();
                            return true;
                        }
                        if (e.getActionMasked() == MotionEvent.ACTION_UP && (dy < -dp(28) || quickFling)) {
                            dismissActiveByUser();
                            return true;
                        }
                        v.animate().translationY(0f).alpha(1f).setDuration(180)
                                .setInterpolator(new OvershootInterpolator(1.1f)).start();
                        return true;
                    }
                }
                return false;
            }
        });
    }

    /** 卡片上按住上下滑动：向上 1:1 跟手（松手超过约 4 成高度或快速上甩就收起），向下带阻尼回弹 */
    private void attachCardTouch(final LinearLayout card) {
        card.setOnTouchListener(new View.OnTouchListener() {
            float downRawY;
            long downTime;
            boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                if (adjusting || pill == null || overlayHiding) return false;
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN: {
                        downRawY = e.getRawY();
                        downTime = System.currentTimeMillis();
                        moved = false;
                        animSeq++;
                        overlayHiding = false;
                        pill.animate().cancel();
                        pill.setPivotX(dp(curWdp) / 2f);
                        pill.setPivotY(0f);
                        return true;
                    }
                    case MotionEvent.ACTION_MOVE: {
                        float dy = e.getRawY() - downRawY;
                        if (!moved && Math.abs(dy) > Math.max(touchSlop, dp(4))) moved = true;
                        if (!moved) return true;
                        float trans;
                        if (dy < 0) {
                            trans = dy; // 向上完全跟手
                        } else {
                            // 向下：橡皮筋阻尼，最多拉出约 28dp，松手弹回去
                            float maxDown = dp(28);
                            trans = maxDown * (1f - (float) Math.exp(-dy / (maxDown * 2.4f)));
                        }
                        pill.setTranslationY(trans);
                        float h = dp(curHdp);
                        float prog = Math.min(1f, Math.max(0f, -dy / (h * 1.4f)));
                        pill.setAlpha(1f - prog * 0.7f);
                        pill.setScaleX(1f - prog * 0.05f);
                        pill.setScaleY(1f - prog * 0.05f);
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL: {
                        float dy = e.getRawY() - downRawY;
                        if (!moved) {
                            if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                                // 若正好在滑入/回弹动画中途按下（动画被取消），点按后先把卡片稳到最终位置
                                if (Math.abs(pill.getTranslationY()) > 0.5f || pill.getAlpha() < 0.99f
                                        || pill.getScaleX() < 0.99f) {
                                    pill.animate()
                                            .translationY(0f)
                                            .alpha(1f)
                                            .scaleX(1f)
                                            .scaleY(1f)
                                            .setDuration(200)
                                            .setInterpolator(new OvershootInterpolator(1.1f))
                                            .withLayer()
                                            .start();
                                }
                                v.performClick();
                            }
                            return true;
                        }
                        float h = dp(curHdp);
                        boolean quickFling = dy < 0
                                && (System.currentTimeMillis() - downTime) < 280
                                && -dy > dp(32);
                        if (e.getActionMasked() == MotionEvent.ACTION_UP && (dy < -h * 0.42f || quickFling)) {
                            // 上滑收起成紧凑态胶囊（保留提醒，倒计时继续），不再整条丢弃
                            hideOverlayAnimated(false);
                            return true;
                        }
                        // 没达到收起条件：带回弹地滑回原位
                        pill.animate()
                                .translationY(0f)
                                .alpha(1f)
                                .scaleX(1f)
                                .scaleY(1f)
                                .setDuration(220)
                                .setInterpolator(new OvershootInterpolator(1.1f))
                                .withLayer()
                                .start();
                        return true;
                    }
                }
                return false;
            }
        });
    }

    private void setAdjustUiVisible(boolean on) {
        if (handle != null) handle.setVisibility(on ? View.VISIBLE : View.GONE);
        if (doneChip != null) doneChip.setVisibility(on ? View.VISIBLE : View.GONE);
    }

    /** 按自由宽高（dp）更新卡片尺寸、字号、圆角、内边距与按钮大小；默认 330×100dp 对应 1 倍 */
    private void applyGeometry(int wdp, int hdp) {
        curWdp = clampWidthDp(wdp);
        curHdp = clampHeightDp(hdp);
        if (pillWrap == null || capsule == null || tvTime == null || tvTitle == null
                || tvSub == null || tvTimeLabel == null || btnSnooze == null) return;
        int wPx = dp(curWdp), hPx = dp(curHdp);

        LinearLayout.LayoutParams wlp = (LinearLayout.LayoutParams) pillWrap.getLayoutParams();
        if (wlp == null) wlp = new LinearLayout.LayoutParams(wPx, hPx);
        wlp.width = wPx;
        wlp.height = hPx;
        wlp.gravity = Gravity.CENTER_HORIZONTAL;
        pillWrap.setLayoutParams(wlp);

        // 卡片内容和宽高成比例缩放（取宽、高两个比例里较小的那个，避免任何一边装不下）
        float sc = Math.min(curWdp / (float) DEFAULT_W_DP, curHdp / (float) DEFAULT_H_DP);
        sc = Math.max(0.6f, Math.min(1.6f, sc));

        capsule.setPadding(dp(18f * sc), dp(8f * sc), dp(18f * sc), dp(5f * sc));
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        float radius = dp(26f * sc);
        if (radius > hPx / 2f) radius = hPx / 2f;
        bg.setCornerRadius(radius);
        bg.setColor(Color.parseColor("#F21B1B1D"));
        bg.setStroke(dp(1), Color.parseColor("#30FFFFFF"));
        capsule.setBackground(bg);

        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f * sc);

        if (badgeView != null && badgeView.getLayoutParams() instanceof LinearLayout.LayoutParams) {
            LinearLayout.LayoutParams blp = (LinearLayout.LayoutParams) badgeView.getLayoutParams();
            blp.width = dp(20f * sc);
            blp.height = dp(20f * sc);
            badgeView.setLayoutParams(blp);
        }
        if (dividerView != null && dividerView.getLayoutParams() instanceof LinearLayout.LayoutParams) {
            LinearLayout.LayoutParams dlp = (LinearLayout.LayoutParams) dividerView.getLayoutParams();
            dlp.height = Math.max(1, dp(sc));
            dlp.topMargin = dp(7f * sc);
            dlp.bottomMargin = dp(2f * sc);
            dividerView.setLayoutParams(dlp);
        }

        tvTimeLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f * sc);
        tvTime.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f * sc);
        tvSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f * sc);
        if (tvSub.getLayoutParams() instanceof LinearLayout.LayoutParams) {
            LinearLayout.LayoutParams slp = (LinearLayout.LayoutParams) tvSub.getLayoutParams();
            slp.leftMargin = dp(8f * sc);
            tvSub.setLayoutParams(slp);
        }

        btnSnooze.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f * sc);
        btnSnooze.setPadding(dp(12f * sc), dp(7f * sc), dp(12f * sc), dp(7f * sc));
        GradientDrawable btnBg = new GradientDrawable();
        btnBg.setCornerRadius(dp(17f * sc));
        btnBg.setColor(Color.parseColor("#3A3A3D"));
        btnSnooze.setBackground(btnBg);
        btnSnooze.setCompoundDrawablePadding(dp(5f * sc));
        Drawable[] cds = btnSnooze.getCompoundDrawables();
        if (cds != null && cds[0] != null) {
            int cs = dp(14f * sc);
            cds[0].setBounds(0, 0, cs, cs);
            btnSnooze.setCompoundDrawables(cds[0], null, null, null);
        }
        if (btnSnooze.getLayoutParams() instanceof LinearLayout.LayoutParams) {
            LinearLayout.LayoutParams blp2 = (LinearLayout.LayoutParams) btnSnooze.getLayoutParams();
            blp2.leftMargin = dp(10f * sc);
            btnSnooze.setLayoutParams(blp2);
        }
        if (grabberView != null && grabberView.getLayoutParams() instanceof LinearLayout.LayoutParams) {
            LinearLayout.LayoutParams glp = (LinearLayout.LayoutParams) grabberView.getLayoutParams();
            glp.width = dp(32f * sc);
            glp.height = Math.max(2, dp(3f * sc));
            glp.topMargin = dp(4f * sc);
            grabberView.setLayoutParams(glp);
        }

        pillWrap.requestLayout();
        capsule.requestLayout();
    }

    private void removeOverlay() {
        animSeq++;
        cancelHideAnim();
        overlayHiding = false;
        if (pill != null) {
            try { pill.animate().cancel(); } catch (Exception e) {}
        }
        if (pill != null && wm != null) {
            try {
                wm.removeView(pill);
            } catch (Exception e) {
            }
        }
        pill = null;
        pillWrap = null;
        capsule = null;
        handle = null;
        doneChip = null;
        tvTime = null;
        tvTitle = null;
        tvSub = null;
        tvTimeLabel = null;
        btnSnooze = null;
        headerRow = null;
        bodyRow = null;
        timeRow = null;
        badgeView = null;
        dividerView = null;
        grabberView = null;
        miniPill = null;
        miniBadge = null;
        miniTitle = null;
        miniSub = null;
        miniShown = false;
        miniHiding = false;
        miniDeadline = 0;
        cancelMiniHideAnim();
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
        activeBaseMs = 0;
        miniDeadline = 0;
        hideMiniPillImmediate();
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
        activeBaseMs = 0;
        miniDeadline = 0;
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
        String hm = new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date(now));
        activeItem = new Item(hm, "测试灵动岛", "还有 58 分钟");
        activeKey = "__test__";
        activeUntil = now + showMs();
        // 测试只做预览：展开 showMs 秒后收成紧凑态，紧凑态再显示约 5 秒就彻底消失，不再挂 58 分钟
        activeBaseMs = 0;
        miniDeadline = now + showMs() + 5000L;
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
            tvTitle.setText("测试灵动岛");
            tvSub.setText("还有 58 分钟");
            applyGeometry(curWdp, curHdp);
            setAdjustUiVisible(true);
            if (pillWrap != null) pillWrap.setVisibility(View.VISIBLE);
            boolean fresh = !overlayShown;
            overlayShown = true;
            lastOverlaySig = "adjust";
            if (fresh) showOverlayAnimated();
            return;
        }

        boolean atStart = prefs.getBoolean("at_start", true);
        List<Candidate> cands = loadCandidates(atStart);

        // 清理已不存在的事项记录（删掉 / 改时间的事项按新 key 重新算）
        Set<String> keys = new HashSet<String>();
        for (int i = 0; i < cands.size(); i++) keys.add(cands.get(i).key);
        if (fired.retainAll(keys)) saveFired();

        // 到点（事项开始时刻）已过：彻底清理，紧凑态胶囊也消失
        if (activeItem != null && miniDeadline > 0 && now >= miniDeadline) {
            activeItem = null;
            activeKey = "";
            activeUntil = 0;
            activeBaseMs = 0;
            miniDeadline = 0;
            hideOverlayAndNotification();
            hideMiniPillImmediate();
        }

        // 显示时长到了：从展开卡片收起成紧凑态胶囊（保留提醒，倒计时继续），不再整条消失
        if (activeItem != null && now >= activeUntil && overlayShown) {
            hideOverlayAnimated(false);
        }

        // 稍后提醒到点：按保存的内容再弹一次（期间事项被删/改时间则不再提醒）
        JSONObject snz = readSnooze();
        if (snz != null && activeItem == null && now >= snz.optLong("until", 0)) {
            String skey = snz.optString("key", "");
            boolean stillValid = "__test__".equals(skey);
            if (!stillValid) {
                for (int i = 0; i < cands.size(); i++) {
                    if (cands.get(i).key.equals(skey)) { stillValid = true; break; }
                }
            }
            clearSnooze();
            if (stillValid) {
                activeItem = new Item(snz.optString("time", ""), snz.optString("title", ""), snz.optString("sub", ""));
                activeKey = snz.optString("key", "__snooze__");
                activeUntil = now + showMs();
                activeBaseMs = 0;
                miniDeadline = 0;
                lastOverlaySig = "";
                lastNotifSig = "";
                vibrateOnce();
            }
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
                activeBaseMs = f.baseMs;
                miniDeadline = f.baseMs;
                for (int i = 0; i < group.size(); i++) fired.add(group.get(i).key);
                saveFired();
                lastOverlaySig = "";
                lastNotifSig = "";
                vibrateOnce();
            }
        }

        if (activeItem == null) {
            hideOverlayAndNotification();
            hideMiniPillImmediate();
            miniDeadline = 0;
            // 没有需要立刻显示的事项：把下一次提醒交给闹钟，服务停掉，前台常驻通知也随之消失。
            // 30 秒内就有提醒的，留着 ticker 继续跑，避免反复起停。
            long next = nextDueTime(cands);
            JSONObject pendingSnz = readSnooze();
            if (pendingSnz != null) {
                long st = pendingSnz.optLong("until", 0);
                if (st > now && (next == 0 || st < next)) next = st;
            }
            handler.removeCallbacks(stopRunnable);
            if (next > now + 30000L) {
                scheduleWake(this, next);
                handler.removeCallbacks(ticker);
                // 等收起动画播完再停服务，避免卡片在半路被硬生生移除
                handler.postDelayed(stopRunnable, STOP_DELAY_MS);
            } else if (next <= now) {
                cancelWake(this);
                handler.removeCallbacks(ticker);
                handler.postDelayed(stopRunnable, STOP_DELAY_MS);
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
                boolean fresh = !overlayShown;
                overlayShown = true;
                lastOverlaySig = sig;
                if (fresh) showOverlayAnimated();
            }
        }

        // 紧凑态胶囊：显示期间每秒刷新倒计时文字（收起后 activeItem 仍在）
        if (miniPill != null && miniShown && activeItem != null) {
            updateMiniContent();
        }

        String nsig = activeItem.time + "|" + activeItem.title + "|" + activeItem.sub;
        if (!nsig.equals(lastNotifSig)) {
            showIslandNotification(activeItem);
        }
    }

    private void hideOverlayAndNotification() {
        if (pill != null && overlayShown) {
            hideOverlayAnimated(false);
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
