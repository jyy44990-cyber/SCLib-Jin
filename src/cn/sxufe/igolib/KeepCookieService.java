package cn.sxufe.igolib;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

import java.util.Random;

/**
 * Cookie 保活服务 —— 对齐 iGotolib 的 KeepCookiesValidService：
 *  - 前台服务，LOW 重要级通知，文案三态：正在运行 / Cookies有效,已请求 N 次 / Cookies无效,服务已停止
 *  - 启动时立刻发一次 index 首页查询；之后每 5~30 秒随机轮询一次（两次之间至少间隔 2.5 秒）
 *  - 响应里只要出现 errors 就判定 Cookies 无效：发通知 + stopSelf
 *  - START_STICKY；最近任务里被划掉（onTaskRemoved）就停
 */
public class KeepCookieService extends Service {

    static final String ACTION_STOP = "cn.sxufe.igolib.action.KEEP_STOP";
    static final String STATE_ACTION = "cn.sxufe.igolib.KEEP_STATE";
    static final String CH = "KeepCookiesServiceChannel";
    private static final int NOTIF = 301;
    private static final long MIN_GAP = 2500L;          // 原版防抖：两次查询至少隔 2.5 秒
    private static final int RANDOM_MAX = 25000;         // 原版：nextInt(25000) + 5000 → 5~30 秒

    static volatile boolean running = false;
    static volatile String lastText = "未运行";
    static volatile long lastCheckedAt = 0L;
    static volatile int count = 0;

    private Thread worker;
    private volatile boolean stopRequested;
    private final Random random = new Random();

    @Override
    public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(CH, "维持Cookies有效服务", NotificationManager.IMPORTANCE_LOW);
                ch.setSound(null, null);
                ch.setShowBadge(false);
                ch.setDescription("展示维持Cookies有效服务状态");
                nm.createNotificationChannel(ch);
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopAll();
            return START_NOT_STICKY;
        }

        lastText = "正在运行...";
        startForeground(NOTIF, buildNotification());

        if (running) {
            return START_STICKY;
        }
        running = true;
        count = 0;
        stopRequested = false;

        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "igolib-keep-cookie");
        worker.start();
        return START_STICKY;
    }

    private void loop() {
        long lastQueryAt = 0L;
        while (!stopRequested) {
            long now = System.currentTimeMillis();
            long since = now - lastQueryAt;
            if (lastQueryAt != 0L && since < MIN_GAP) {
                sleep(MIN_GAP - since);
                continue;
            }
            lastQueryAt = now;

            String cookie = Store.cookie(getApplicationContext());
            if (cookie.length() == 0) {
                lastText = "未登录，保活停止";
                ReserveService.addLog("[保活] 未登录，停止保活");
                stopSelf();
                return;
            }

            try {
                Api.keepAliveProbe(cookie);      // index 首页查询（原版就是它）
                count++;
                lastCheckedAt = System.currentTimeMillis();
                lastText = "Cookies有效,已请求" + count + "次";
                updateNotification();
                ReserveService.addLog("[保活] Cookies有效,已请求" + count + "次");
            } catch (Api.ApiError e) {
                // 原版：响应含 errors 就判 Cookies 无效
                lastText = "Cookies无效,服务已停止";
                ReserveService.addLog("[保活] Cookies无效,服务已停止：" + e.getMessage());
                notify("Cookies无效,服务已停止", e.getMessage());
                stopAll();
                return;
            } catch (Exception e) {
                lastText = "网络异常：" + e.getMessage();
                ReserveService.addLog("[保活] 网络异常：" + e.getMessage());
                updateNotification();
            }

            if (stopRequested) {
                return;
            }
            sleep(random.nextInt(RANDOM_MAX) + 5000L);   // 5~30 秒随机
        }
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(Math.max(1L, ms));
        } catch (InterruptedException ignored) {
        }
    }

    private void stopAll() {
        stopRequested = true;
        if (worker != null) {
            worker.interrupt();
        }
        running = false;
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // 原版行为：最近任务里划掉就停
        stopAll();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        stopRequested = true;
        if (worker != null) {
            worker.interrupt();
        }
        running = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification buildNotification() {
        PendingIntent pi = PendingIntent.getActivity(this, 2, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CH)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("维持Cookies有效服务")
                .setContentText(lastText)
                .setOngoing(true)
                .setContentIntent(pi)
                .build();
    }

    private void updateNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIF, buildNotification());
            }
        } catch (Exception ignored) {
        }
        try {
            sendBroadcast(new Intent(STATE_ACTION).setPackage(getPackageName()));
        } catch (Exception ignored) {
        }
    }

    private void notify(String title, String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            PendingIntent pi = PendingIntent.getActivity(this, 2, new Intent(this, MainActivity.class),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification n = new Notification.Builder(this, ReserveService.CH_RESULT)
                    .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .build();
            nm.notify(311, n);
        } catch (Exception ignored) {
        }
    }
}
