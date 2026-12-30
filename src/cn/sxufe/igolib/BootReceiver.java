package cn.sxufe.igolib;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 开机 / 应用更新后把定时任务和 Cookie 保活重新拉起来（保活链条的一环）。
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            String action = intent == null ? null : intent.getAction();
            boolean boot = Intent.ACTION_BOOT_COMPLETED.equals(action)
                    || "android.intent.action.QUICKBOOT_POWERON".equals(action)
                    || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action);
            if (!boot) {
                return;
            }

            Store.Task task = Store.loadTask(context);
            if (task.usable() && task.triggerAt > System.currentTimeMillis() - 60_000L) {
                ReserveService.addLog("[保活] 开机/更新后恢复定时任务："
                        + new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
                        .format(new java.util.Date(task.triggerAt)));
                Intent svc = new Intent(context, ReserveService.class).setAction(ReserveService.ACTION_START);
                context.startForegroundService(svc);
                // 重新挂上触发闹钟和看门狗
                long preheat = task.preheatSec > 0 ? task.triggerAt - task.preheatSec * 1000L : task.triggerAt;
                ReserveService.armTriggerAlarm(context, preheat);
                ReserveService.armWatchdog(context, 10 * 60_000L);
            }
            if (Store.keepCookie(context)) {
                context.startForegroundService(new Intent(context, KeepCookieService.class));
            }
        } catch (Throwable ignored) {
        }
    }
}
