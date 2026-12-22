package com.riji.dailyplan;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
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
 * 灵动岛前台服务：
 *  1) 用悬浮窗在状态栏下方画一个黑色胶囊（不依赖小米审核，任何安卓 8+ 都能用）；
 *  2) 同时发一条带 miui.focus.param 的通知：在已通过小米超级岛审核的 HyperOS 3/4 上由系统显示成“超级岛”，
 *     没通过/不支持的机型上它就是一条普通提醒通知。
 * 规则：
 *  - 提前时间（15/30/60/120 分钟，默认 60）内、还没弹过的带时间事项，弹一次；
 *  - 每次只显示「显示时长」（5–120 秒，默认 15）然后自动收起；
 *  - 可选“到点再弹一次”（开始时刻 5 分钟内补弹一次，内容为“开始了/到点了”）；
 *  - 可选“多个事项合并一条”（同一批要弹的事项合成“组会 等 2 项”）；
 *  - 可选震动、胶囊大小（80–150%）、距状态栏间距（0–60dp）；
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

    private final Handler handler = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private WindowManager wm;
    private LinearLayout pill;
    private TextView tvTime, tvTitle, tvSub;
    private boolean overlayShown = false;
    private String lastOverlaySig = "";
    private String lastNotifSig = "";
    private String lastCfg = "";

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

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        ensureChannels();
        Set<String> saved = prefs.getStringSet("island_fired", null);
        if (saved != null) fired.addAll(saved);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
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
        if (ACTION_TEST.equals(action)) startTest();
        refreshNow();
        handler.postDelayed(ticker, 1000);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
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

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private int statusBarHeight() {
        int resId = getResources().getIdentifier("status_bar_height", "dimen", "android");
        return resId > 0 ? getResources().getDimensionPixelSize(resId) : dp(28);
    }

    private void vibrateOnce() {
        if (!prefs.getBoolean("vibrate", true)) return;
        try {
            Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (v == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                v.vibrate(VibrationEffect.createOneShot(25, VibrationEffect.DEFAULT_AMPLITUDE));
            } else {
                v.vibrate(25);
            }
        } catch (Exception e) {
        }
    }

    private float cfgScale() {
        return cfgInt("size_pct", 100, 80, 150) / 100f;
    }

    private void ensureOverlay() {
        if (pill != null) return;
        if (!Settings.canDrawOverlays(this)) return;
        try {
            float sc = cfgScale();
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.RECTANGLE);
            bg.setCornerRadius(dp(Math.round(22 * sc)));
            bg.setColor(Color.parseColor("#F20C0C10"));
            bg.setStroke(dp(1), Color.parseColor("#40FFFFFF"));
            row.setBackground(bg);
            row.setPadding(dp(Math.round(16 * sc)), dp(Math.round(2 * sc)), dp(Math.round(16 * sc)), dp(Math.round(2 * sc)));
            row.setMinimumHeight(dp(Math.round(44 * sc)));

            View dot = new View(this);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(Math.round(8 * sc)), dp(Math.round(8 * sc)));
            dlp.rightMargin = dp(Math.round(8 * sc));
            dot.setLayoutParams(dlp);
            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(Color.parseColor("#FF8A6B"));
            dot.setBackground(dotBg);
            row.addView(dot);

            tvTime = new TextView(this);
            tvTime.setTextColor(Color.WHITE);
            tvTime.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f * sc);
            tvTime.setTypeface(Typeface.DEFAULT_BOLD);
            tvTime.setSingleLine(true);
            tvTime.setPadding(0, 0, dp(Math.round(8 * sc)), 0);
            row.addView(tvTime);

            tvTitle = new TextView(this);
            tvTitle.setTextColor(Color.WHITE);
            tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f * sc);
            tvTitle.setSingleLine(true);
            tvTitle.setEllipsize(TextUtils.TruncateAt.END);
            tvTitle.setMaxWidth(dp(Math.round(140 * sc)));
            row.addView(tvTitle);

            tvSub = new TextView(this);
            tvSub.setTextColor(Color.parseColor("#FFD7CC"));
            tvSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f * sc);
            tvSub.setSingleLine(true);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            slp.leftMargin = dp(Math.round(10 * sc));
            tvSub.setLayoutParams(slp);
            row.addView(tvSub);

            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openMain();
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
            // 状态栏下方居中；间距可在设置里 0–60dp 微调
            lp.y = statusBarHeight() + dp(cfgInt("offset_dp", 4, 0, 60));
            row.setVisibility(View.GONE);
            wm.addView(row, lp);
            pill = row;
            overlayShown = false;
            lastOverlaySig = "";
        } catch (Exception e) {
            pill = null;
        }
    }

    private void removeOverlay() {
        if (pill != null && wm != null) {
            try {
                wm.removeView(pill);
            } catch (Exception e) {
            }
        }
        pill = null;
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

    /* ---------------- 每秒刷新 ---------------- */

    private void startTest() {
        long now = System.currentTimeMillis();
        activeItem = new Item("15:00", "测试提醒", "还有 58 分钟");
        activeKey = "__test__";
        activeUntil = now + showMs();
        lastOverlaySig = "";
        lastNotifSig = "";
        vibrateOnce();
    }

    private void refreshNow() {
        // 胶囊大小 / 距状态栏 变化时重建悬浮胶囊，让调整立即生效
        String cfg = cfgInt("size_pct", 100, 80, 150) + "|" + cfgInt("offset_dp", 4, 0, 60);
        if (!cfg.equals(lastCfg)) {
            lastCfg = cfg;
            removeOverlay();
            lastOverlaySig = "";
        }

        boolean canOverlay = Settings.canDrawOverlays(this);
        if (!canOverlay) {
            removeOverlay();
        } else if (pill == null) {
            ensureOverlay();
        }

        long now = System.currentTimeMillis();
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
            // 没有任何还会触发的事项：停掉服务，前台常驻通知也一起消失；
            // 页面之后再新增/修改事项时，MainActivity.setIslandData() 会重新拉起
            boolean pendingFuture = false;
            for (int i = 0; i < cands.size(); i++) {
                Candidate c = cands.get(i);
                if (fired.contains(c.key)) continue;
                long deadline = c.phase == 'a' ? c.baseMs + START_GRACE : c.baseMs;
                if (now < deadline) { pendingFuture = true; break; }
            }
            if (!pendingFuture) {
                handler.removeCallbacks(ticker);
                stopSelf();
            }
            return;
        }

        if (pill != null) {
            String sig = activeItem.time + "|" + activeItem.title + "|" + activeItem.sub;
            if (!sig.equals(lastOverlaySig) || !overlayShown) {
                tvTime.setText(activeItem.time);
                tvTitle.setText(activeItem.title);
                tvSub.setText(activeItem.sub);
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
