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
 * 显示规则：带时间的日程/待办在开始前 1 小时弹出一次，只显示 15 秒后自动收起；
 * 不做“进行中”常驻，所以不需要假设没填结束时间的日程要持续多久。
 * 数据来自页面通过 AndroidBridge.setIslandData() 写进 SharedPreferences 的快照。
 */
public class IslandService extends Service {

    public static final String ACTION_REFRESH = "com.riji.dailyplan.ISLAND_REFRESH";
    public static final String ACTION_STOP = "com.riji.dailyplan.ISLAND_STOP";
    public static volatile boolean running = false;

    private static final String PREFS = "riji_island";
    private static final String CH_SERVICE = "riji_island_service_v2";
    private static final String CH_SERVICE_OLD = "riji_island_service";
    private static final String CH_ISLAND = "riji_island_items";
    private static final int ID_SERVICE = 1000;
    private static final int ID_ISLAND = 1001;

    private static final long UPCOMING_WINDOW = 60 * 60 * 1000L; // 提前 60 分钟弹出
    private static final long SHOW_MS = 15 * 1000L;              // 每次只显示 15 秒
    
    private final Handler handler = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private WindowManager wm;
    private LinearLayout pill;
    private TextView tvTime, tvTitle, tvSub;
    private boolean overlayShown = false;
    private String lastOverlaySig = "";
    private String lastNotifSig = "";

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
        final String label;
        final String title;
        final long triggerAt;
        final long baseMs;

        Candidate(String key, String label, String title, long triggerAt, long baseMs) {
            this.key = key;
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

    /* ---------------- 通知渠道与通知 ---------------- */

    private void ensureChannels() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        // v0.1.12 用的 LOW 通道升级成最低优先级静默通知（旧通道删掉，避免残留）
        try { nm.deleteNotificationChannel(CH_SERVICE_OLD); } catch (Exception e) {}
        NotificationChannel ch = new NotificationChannel(CH_SERVICE, "灵动岛后台服务（静默）", NotificationManager.IMPORTANCE_MIN);
        ch.setDescription("保持顶部悬浮岛定时弹出；没有带时间事项时会自动停止，可长按本通知关闭此类别");
        ch.setSound(null, null);
        ch.enableVibration(false);
        ch.setShowBadge(false);
        ch.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
        nm.createNotificationChannel(ch);

        NotificationChannel island = new NotificationChannel(CH_ISLAND, "日程/待办灵动岛", NotificationManager.IMPORTANCE_DEFAULT);
        island.setDescription("日程与待办提前 1 小时的弹出提醒（带小米超级岛参数，未授权时是普通提醒）");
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
                .setContentText("仅提前 1 小时弹出 15 秒 · 点按打开日迹")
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

    private void ensureOverlay() {
        if (pill != null) return;
        if (!Settings.canDrawOverlays(this)) return;
        try {
            LinearLayout row = new LinearLayout(this);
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
            // 放在状态栏下方：系统状态栏层级高于悬浮窗，放顶部会被遮挡且点不到
            lp.y = statusBarHeight() + dp(4);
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

    private void refreshNow() {
        boolean canOverlay = Settings.canDrawOverlays(this);
        if (!canOverlay) {
            removeOverlay();
        } else if (pill == null) {
            ensureOverlay();
        }

        long now = System.currentTimeMillis();
        List<Candidate> cands = loadCandidates();

        // 清理已不存在的事项记录（删掉 / 改时间的下次还能再弹）
        Set<String> keys = new HashSet<String>();
        for (int i = 0; i < cands.size(); i++) keys.add(cands.get(i).key);
        if (fired.retainAll(keys)) saveFired();

        // 30 秒到了：收起
        if (activeItem != null && now >= activeUntil) {
            activeItem = null;
            activeKey = "";
            activeUntil = 0;
            hideOverlayAndNotification();
        }

        // 开始前 1 小时内且还没弹过的事项 → 选最早的一个弹出 15 秒
        if (activeItem == null) {
            Candidate best = null;
            for (int i = 0; i < cands.size(); i++) {
                Candidate c = cands.get(i);
                if (fired.contains(c.key)) continue;
                // 开始前 1 小时内、到点之前，首次遇到就弹一次（服务晚启动也会补弹）
                if (now >= c.triggerAt && now < c.baseMs) {
                    if (best == null || c.triggerAt < best.triggerAt) best = c;
                }
            }
            if (best != null) {
                activeItem = new Item(best.label, best.title, "还有 " + fmtRemain(best.baseMs - now));
                activeKey = best.key;
                activeUntil = now + SHOW_MS;
                fired.add(best.key);
                saveFired();
                lastOverlaySig = "";
                lastNotifSig = "";
            }
        }

        if (activeItem == null) {
            hideOverlayAndNotification();
            // 快照里没有任何带时间的事项：停掉服务，前台常驻通知也一起消失；
            // 页面之后再新增带时间事项时，MainActivity.setIslandData() 会重新拉起服务
            if (cands.isEmpty()) {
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

    private List<Candidate> loadCandidates() {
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
                out.add(new Candidate("e|" + key + "|" + id + "|" + st + "|" + en,
                        label, text, base - UPCOMING_WINDOW, base));
            } else {
                if (o.optBoolean("done", false)) continue;
                String tm = o.optString("time", "").trim();
                if (tm.length() == 0) continue;
                long t = parseMs(key, tm);
                if (t < 0) continue;
                out.add(new Candidate("t|" + key + "|" + id + "|" + tm,
                        tm, text, t - UPCOMING_WINDOW, t));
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
