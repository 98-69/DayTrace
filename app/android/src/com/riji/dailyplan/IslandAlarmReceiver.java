package com.riji.dailyplan;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * 闹钟到点后拉起灵动岛服务显示提醒。
 * 先试前台服务（有精确闹钟权限的机型会被系统豁免后台启动限制）；
 * 被限制时退化为普通服务，仍能短暂显示悬浮岛和提醒通知，随后自行停止。
 */
public class IslandAlarmReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        Intent svc = new Intent(context, IslandService.class);
        svc.setAction(IslandService.ACTION_REFRESH);
        try {
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(svc);
            else context.startService(svc);
        } catch (Exception e) {
            try {
                context.startService(svc);
            } catch (Exception e2) {
            }
        }
    }
}
