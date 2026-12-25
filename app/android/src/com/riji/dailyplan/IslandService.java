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
import android.graphics.Color;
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
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.LinearLayout;
import android.widget.TextView;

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
 * 灵动岛前台服务（最初的「黑色胶囊」形态）：
 *  1) 用悬浮窗在状态栏下方居中画一个黑色胶囊：橙色圆点 + 时间 + 标题 + 倒计时，单行、宽度随内容；
 *  2) 同时发一条带 miui.focus.param 的通知：在已通过小米超级岛审核的 HyperOS 3/4 上由系统显示成“超级岛”，
 *     没通过/不支持的机型上它就是一条普通提醒通知。
 * 规则：
 *  - 提前时间（15/30/60/120 分钟，默认 60）内、还没弹过的带时间事项，弹出一次；
 *  - 每次只显示「显示时长」（5–120 秒，默认 15）然后自动收起，不缩成常驻小胶囊；
 *  - 可选“到点再弹一次”（开始时刻 5 分钟内补弹一次，内容为“开始了/到点了”）；
 *  - 可选“多个事项合并一条”（同一批要弹的事项合成“组会 等 2 项”）；不合并时按先后依次各弹一次；
 *  - 可选震动、距状态栏间距（0–60dp）；
 *  - 点胶囊打开日迹；上滑甩掉＝关掉这条提醒（已记为“提醒过”，不会再弹）；
 *  - 没有待触发事项时服务自动停止，前台通知一起消失；页面新增事项时再拉起。
 * 数据来自页面通过 AndroidBridge.setIslandData() 写进 SharedPreferences 的快照。
 */
public class IslandService extends Service {

    public static final String ACTION_REFRESH = "com.riji.dailyplan.ISLAND_REFRESH";
    public static final String ACTION_STOP = "com.riji.dailyplan.ISLAND_STOP";
    public static final String ACTION_TEST = "com.riji.dailyplan.ISLAND_TEST";
    public static volatile boolean running = false;

    private static final String PREFS = "riji_island";
    private static final String CH_SERVICE = "riji_island_service_v2";
    private static final String CH_SERVICE_OLD = "riji_island_service";
    private static final String CH_ISLAND = "riji_island_items";
    private static final int ID_SERVICE = 1000;
    private static final int ID_ISLAND = 1001;

    private static final long START_GRACE = 5 * 60 * 1000L; // “到点再弹一次”的 5 分钟宽限窗口
    private static final long STOP_DELAY_MS = 260L;          // 收起动画播完再停服务，避免动画被截断

    private static final int DEFAULT_SHOW_SEC = 15;
    private static final int DEFAULT_AHEAD_MIN = 60;
    private static final int DEFAULT_OFFSET_DP = 4;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private WindowManager wm;
    private LinearLayout pill;          // 悬浮窗根容器：就是一个黑色胶囊
    private TextView tvTime, tvTitle, tvSub;
    private int touchSlop = 0;
    private int lastOffsetDp = -1;
    private boolean overlayShown = false;
    private String lastOverlaySig = "";
    private String lastNotifSig = "";

    private String activeKey = "";
    private Item activeItem = null;
    private char activePhase = 'b';     // 'b' = 提前提醒，'a' = 到点提醒，'t' = 测试
    private long activeBaseMs = 0;      // 当前事项开始时刻（倒计时用）
    private long showUntil = 0;         // 胶囊应收起的时刻
    private final Set<String> fired = new HashSet<String>();

    private final Runnable stopRunnable = new Runnable() {
        @Override
        public void run() {
            stopSelf();
        }
    };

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

    /* ---------------- 生命周期 ---------------- */

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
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
        }
        refreshNow();
        handler.postDelayed(ticker, 1000);
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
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

    /* ---------------- 设置 ---------------- */

    private int cfgInt(String key, int def, int min, int max) {
        return Math.max(min, Math.min(max, prefs.getInt(key, def)));
    }

    private long showMs() {
        return cfgInt("show_sec", DEFAULT_SHOW_SEC, 5, 120) * 1000L;
    }

    private long aheadMin() {
        return cfgInt("ahead_min", DEFAULT_AHEAD_MIN, 15, 240);
    }

    private int offsetDp() {
        return cfgInt("offset_dp", DEFAULT_OFFSET_DP, 0, 60);
    }

    /* ---------------- 通知渠道与通知 ---------------- */

    private void ensureChannels() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        // 早期版本用的 LOW 通道升级成最低优先级静默通知（旧通道删掉，避免残留）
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

    /* ---------------- 悬浮胶囊 ---------------- */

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
                // 闹钟唤醒时应用在后台，必须带 USAGE_ALARM 才会被系统放行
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

    /** 原版灵动岛：黑色胶囊（橙点 + 时间 + 标题 + 倒计时），单行、内容多宽就多宽 */
    private void ensureOverlay() {
        if (pill != null) return;
        if (!Settings.canDrawOverlays(this)) return;
        try {
            final LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.RECTANGLE);
            bg.setCornerRadius(dp(22));
            bg.setColor(Color.parseColor("#F20C0C10"));
            bg.setStroke(dp(1), Color.parseColor("#40FFFFFF"));
            row.setBackground(bg);
            row.setPadding(dp(16), dp(2), dp(16), dp(2));
            row.setMinimumHeight(dp(44));

            View dot = new View(this);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(8), dp(8));
            dlp.rightMargin = dp(8);
            dot.setLayoutParams(dlp);
            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(Color.parseColor("#FF8A6B"));
            dot.setBackground(dotBg);
            row.addView(dot);

            tvTime = new TextView(this);
            tvTime.setTextColor(Color.WHITE);
            tvTime.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
            tvTime.setTypeface(Typeface.DEFAULT_BOLD);
            tvTime.setSingleLine(true);
            tvTime.setPadding(0, 0, dp(8), 0);
            row.addView(tvTime);

            tvTitle = new TextView(this);
            tvTitle.setTextColor(Color.WHITE);
            tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
            tvTitle.setSingleLine(true);
            tvTitle.setEllipsize(TextUtils.TruncateAt.END);
            tvTitle.setMaxWidth(dp(140));
            row.addView(tvTitle);

            tvSub = new TextView(this);
            tvSub.setTextColor(Color.parseColor("#FFD7CC"));
            tvSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            tvSub.setSingleLine(true);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            slp.leftMargin = dp(10);
            tvSub.setLayoutParams(slp);
            row.addView(tvSub);

            // 点一下打开日迹；上滑甩掉关掉这条提醒（不会再弹）
            row.setOnTouchListener(new View.OnTouchListener() {
                float downX, downY;
                long downT;

                @Override
                public boolean onTouch(View v, MotionEvent e) {
                    switch (e.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            downX = e.getRawX();
                            downY = e.getRawY();
                            downT = System.currentTimeMillis();
                            return true;
                        case MotionEvent.ACTION_UP: {
                            float dx = e.getRawX() - downX, dy = e.getRawY() - downY;
                            long dt = System.currentTimeMillis() - downT;
                            boolean flingUp = dy < -dp(24) || (dy < -dp(10) && dt < 260);
                            if (flingUp && Math.abs(dy) >= Math.abs(dx)) {
                                dismissByUser();
                            } else if (Math.abs(dx) <= touchSlop + dp(4) && Math.abs(dy) <= touchSlop + dp(4) && dt < 500) {
                                openMain();
                            }
                            return true;
                        }
                        case MotionEvent.ACTION_CANCEL:
                            return true;
                    }
                    return false;
                }
            });

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            // 放在状态栏下方：系统状态栏层级高于悬浮窗，放顶部会被遮挡且点不到
            lp.y = statusBarHeight() + dp(offsetDp());
            row.setVisibility(View.GONE);
            wm.addView(row, lp);
            pill = row;
            overlayShown = false;
            lastOverlaySig = "";
            lastOffsetDp = offsetDp();
        } catch (Exception e) {
            pill = null;
            tvTime = null;
            tvTitle = null;
            tvSub = null;
        }
    }

    private void removeOverlay() {
        if (pill != null && wm != null) {
            try {
                pill.animate().cancel();
                wm.removeView(pill);
            } catch (Exception e) {
            }
        }
        pill = null;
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

    /** 把当前 activeItem 画到胶囊上：新出现时淡入，只是倒计时文字变了就直接换字 */
    private void showCapsule() {
        if (pill == null || activeItem == null) return;
        String sig = activeItem.time + "|" + activeItem.title + "|" + activeItem.sub;
        tvTime.setText(activeItem.time);
        tvTitle.setText(activeItem.title);
        tvSub.setText(activeItem.sub);
        if (overlayShown && sig.equals(lastOverlaySig)) return;
        boolean fresh = !overlayShown;
        overlayShown = true;
        lastOverlaySig = sig;
        pill.animate().cancel();
        pill.setVisibility(View.VISIBLE);
        if (fresh) {
            pill.setAlpha(0f);
            pill.animate().alpha(1f).setDuration(180).setInterpolator(new DecelerateInterpolator()).start();
        } else {
            pill.setAlpha(1f);
        }
    }

    /** 收起胶囊：淡出后 GONE（不改 active 状态，由调用方决定是否清空） */
    private void hideCapsule(boolean immediate) {
        if (pill == null) return;
        overlayShown = false;
        lastOverlaySig = "";
        pill.animate().cancel();
        if (immediate) {
            pill.setVisibility(View.GONE);
            pill.setAlpha(1f);
            return;
        }
        pill.animate()
                .alpha(0f)
                .setDuration(150)
                .setInterpolator(new DecelerateInterpolator())
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        if (pill != null && !overlayShown) {
                            pill.setVisibility(View.GONE);
                            pill.setAlpha(1f);
                        }
                    }
                })
                .start();
    }

    /** 用户把胶囊上滑甩掉：关掉这条提醒；这条已记为“提醒过”，不会再弹 */
    private void dismissByUser() {
        if (activeItem == null) return;
        activeItem = null;
        activeKey = "";
        showUntil = 0;
        activeBaseMs = 0;
        hideCapsule(true);
        cancelIslandNotification();
    }

    /* ---------------- 测试 ---------------- */

    private void startTest() {
        long now = System.currentTimeMillis();
        String hm = new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date(now));
        activeItem = new Item(hm, "测试灵动岛", "还有 58 分钟");
        activeKey = "__test__";
        activePhase = 't';
        activeBaseMs = 0;
        showUntil = now + showMs();
        lastOverlaySig = "";
        lastNotifSig = "";
        vibrateOnce();
    }

    /* ---------------- 每秒刷新 ---------------- */

    private void refreshNow() {
        boolean canOverlay = Settings.canDrawOverlays(this);
        if (!canOverlay) {
            // 权限被收回：收起悬浮窗，结束本次服务
            removeOverlay();
            cancelIslandNotification();
            cancelWake(this);
            handler.removeCallbacks(ticker);
            handler.removeCallbacks(stopRunnable);
            handler.postDelayed(stopRunnable, 60);
            return;
        }
        if (pill != null && offsetDp() != lastOffsetDp) {
            // 距状态栏间距改了：重建悬浮窗（换窗口位置）
            removeOverlay();
        }
        if (pill == null) ensureOverlay();

        long now = System.currentTimeMillis();
        boolean atStart = prefs.getBoolean("at_start", true);
        List<Candidate> cands = loadCandidates(atStart);

        // 清理已不存在的事项记录（删掉 / 改时间的事项按新 key 重新算）
        Set<String> keys = new HashSet<String>();
        for (int i = 0; i < cands.size(); i++) keys.add(cands.get(i).key);
        if (fired.retainAll(keys)) saveFired();

        // 显示时长到了：收起胶囊（这条已经算“提醒过”，不会再来；也不会缩成常驻胶囊）
        if (activeItem != null && now >= showUntil) {
            activeItem = null;
            activeKey = "";
            showUntil = 0;
            activeBaseMs = 0;
            hideCapsule(false);
            cancelIslandNotification();
        }

        // 当前没有在显示的：挑一条到窗口且还没弹过的
        if (activeItem == null) {
            startBest(cands, now);
        }

        // 还在显示：每秒更新倒计时文字（“还有 X 分钟”）
        if (activeItem != null && activePhase == 'b' && activeBaseMs > 0) {
            String sub2 = "还有 " + fmtRemain(activeBaseMs - now);
            if (!sub2.equals(activeItem.sub)) {
                activeItem = new Item(activeItem.time, activeItem.title, sub2);
                lastOverlaySig = "";
            }
        }

        if (activeItem != null) {
            if (pill != null) showCapsule();
            String nsig = activeItem.time + "|" + activeItem.title + "|" + activeItem.sub;
            if (!nsig.equals(lastNotifSig)) showIslandNotification(activeItem);
            return;
        }

        // 没有要显示的：隐藏胶囊、取消提醒通知，安排下一次唤醒；没事可做就停服务
        hideCapsule(false);
        cancelIslandNotification();
        handler.removeCallbacks(stopRunnable);
        if (hasDueNow(cands, now)) {
            // 还有马上要弹的下一条（同一时刻多条、未合并）：留着 ticker 下一秒接着弹
            return;
        }
        long next = nextDueTime(cands, now);
        if (next > now + 30000L) {
            scheduleWake(this, next);
            handler.removeCallbacks(ticker);
            handler.postDelayed(stopRunnable, STOP_DELAY_MS);
        } else if (next <= now) {
            cancelWake(this);
            handler.removeCallbacks(ticker);
            handler.postDelayed(stopRunnable, STOP_DELAY_MS);
        }
    }

    /** 从候选里挑出此刻该弹的：到点提醒优先于提前提醒；都按时间先后 */
    private void startBest(List<Candidate> cands, long now) {
        List<Candidate> early = new ArrayList<Candidate>();
        List<Candidate> ahead = new ArrayList<Candidate>();
        for (int i = 0; i < cands.size(); i++) {
            Candidate c = cands.get(i);
            if (fired.contains(c.key)) continue;
            if (c.phase == 'a') {
                if (now >= c.baseMs && now < c.baseMs + START_GRACE) early.add(c);
            } else {
                if (now >= c.triggerAt && now < c.baseMs) ahead.add(c);
            }
        }
        List<Candidate> pick = !early.isEmpty() ? early : (!ahead.isEmpty() ? ahead : null);
        if (pick == null) return;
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
        activePhase = f.phase;
        activeBaseMs = f.baseMs;
        showUntil = now + showMs();
        // 决定弹出的这一刻就记为“提醒过”：之后自动收起 / 手动上滑 / 服务重启都不会让它再弹
        for (int i = 0; i < group.size(); i++) fired.add(group.get(i).key);
        saveFired();
        lastOverlaySig = "";
        lastNotifSig = "";
        vibrateOnce();
    }

    private boolean hasDueNow(List<Candidate> cands, long now) {
        for (int i = 0; i < cands.size(); i++) {
            Candidate c = cands.get(i);
            if (fired.contains(c.key)) continue;
            if (c.phase == 'a') {
                if (now >= c.baseMs && now < c.baseMs + START_GRACE) return true;
            } else {
                if (now >= c.triggerAt && now < c.baseMs) return true;
            }
        }
        return false;
    }

    /** 未触发候选里最近的一次提醒时刻（提前提醒取 triggerAt，到点提醒取 baseMs）；没有则返回 0 */
    private long nextDueTime(List<Candidate> cands, long now) {
        long best = 0;
        for (int i = 0; i < cands.size(); i++) {
            Candidate c = cands.get(i);
            if (fired.contains(c.key)) continue;
            long t = c.phase == 'a' ? c.baseMs : c.triggerAt;
            if (t > now && (best == 0 || t < best)) best = t;
        }
        return best;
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
            lastNotifSig = it.time + "|" + it.title + "|" + it.sub;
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
            // 未开通的包 / 非 HyperOS 3+ 设备上，这条通知就是普通提醒（不影响悬浮胶囊）。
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
