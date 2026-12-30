package cn.sxufe.igolib;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 预约引擎（前台服务）。复刻 iGotolib / IGoLibrary 桌面端的核心：
 *
 *  - 目标：今日预约（reserueSeat） / 明日预约（prereserve 排队通道 + 预热 + save + 验证）
 *  - 模式：快速（直接对目标座位预约） / 常规（先查座位表，指定座位有空就约，可选捡漏其他空座）
 *  - 可选：定时触发（到点自动执行）、提前预热、场馆未开放继续等待
 */
public class ReserveService extends Service {

    static final String ACTION_START = "cn.sxufe.igolib.action.START";
    static final String ACTION_STOP = "cn.sxufe.igolib.action.STOP";
    static final String STATE_ACTION = "cn.sxufe.igolib.STATE";

    static final String CH_STATUS = "timer_status";
    static final String CH_RESULT = "timer_result";
    private static final int NOTIF_ONGOING = 101;
    private static final int NOTIF_RESULT = 102;
    private static final int ALARM_REQ = 9001;
    private static final int WATCHDOG_REQ = 9002;
    private static final long WATCHDOG_INTERVAL = 10 * 60_000L;

    // ---------------- 给界面读的状态 ----------------
    static volatile boolean running = false;
    static volatile String phase = "空闲";
    static volatile long triggerAt = 0L;
    static volatile int round = 0;
    static volatile int maxRounds = 0;
    static volatile int requestCount = 0;
    static volatile String lastLine = "";

    private static final ArrayDeque<String> LOG = new ArrayDeque<String>();
    private static final Object LOG_LOCK = new Object();
    private static Context appContext;

    private volatile boolean stopRequested = false;
    private Thread worker;
    private PowerManager.WakeLock wakeLock;
    private long lastOngoingUpdate = 0L;

    // ---------------- 静态工具 ----------------

    static void addLog(String line) {
        String text = timeStr("HH:mm:ss") + "  " + line;
        synchronized (LOG_LOCK) {
            LOG.addLast(text);
            while (LOG.size() > 500) {
                LOG.removeFirst();
            }
        }
        lastLine = line;
        Context c = appContext;
        if (c != null) {
            try {
                c.sendBroadcast(new Intent(STATE_ACTION).setPackage(c.getPackageName()));
            } catch (Exception ignored) {
            }
        }
    }

    static String logsText() {
        synchronized (LOG_LOCK) {
            if (LOG.isEmpty()) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            for (String s : LOG) {
                sb.append(s).append('\n');
            }
            return sb.toString();
        }
    }

    static void clearLogs() {
        synchronized (LOG_LOCK) {
            LOG.clear();
        }
    }

    static String timeStr(String pattern) {
        return new SimpleDateFormat(pattern, Locale.US).format(new Date());
    }

    static String fmtEpochSeconds(long seconds) {
        if (seconds <= 0) {
            return "未知";
        }
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(seconds * 1000L));
    }

    /** 把 "07:00:00" 解析成今天（若已过去则明天）的时间戳；失败返回 0。 */
    static long resolveTrigger(String timeText, long nowMillis) {
        String[] parts = timeText.trim().split(":");
        if (parts.length < 2) {
            return 0L;
        }
        int h;
        int m;
        int s = 0;
        try {
            h = Integer.parseInt(parts[0].trim());
            m = Integer.parseInt(parts[1].trim());
            if (parts.length >= 3) {
                s = Integer.parseInt(parts[2].trim());
            }
        } catch (NumberFormatException e) {
            return 0L;
        }
        if (h < 0 || h > 23 || m < 0 || m > 59 || s < 0 || s > 59) {
            return 0L;
        }
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.setTimeInMillis(nowMillis);
        cal.set(java.util.Calendar.HOUR_OF_DAY, h);
        cal.set(java.util.Calendar.MINUTE, m);
        cal.set(java.util.Calendar.SECOND, s);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        long at = cal.getTimeInMillis();
        if (at <= nowMillis + 1000L) {
            cal.add(java.util.Calendar.DAY_OF_YEAR, 1);
            at = cal.getTimeInMillis();
        }
        return at;
    }

    // ---------------- 生命周期 ----------------

    @Override
    public void onCreate() {
        super.onCreate();
        appContext = getApplicationContext();
        ensureChannels(this);
    }

    static void ensureChannels(Context c) {
        if (Build.VERSION.SDK_INT < 26) {
            return;
        }
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        NotificationChannel status = new NotificationChannel(CH_STATUS, "预约任务状态", NotificationManager.IMPORTANCE_LOW);
        status.setSound(null, null);
        status.setShowBadge(false);
        nm.createNotificationChannel(status);

        NotificationChannel result = new NotificationChannel(CH_RESULT, "预约结果", NotificationManager.IMPORTANCE_HIGH);
        result.enableVibration(true);
        result.setDescription("预约成功/失败时提醒");
        nm.createNotificationChannel(result);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopRequested = true;
            if (worker != null) {
                worker.interrupt();
            }
            addLog("已请求停止任务");
            if (!running) {
                stopForeground(true);
                stopSelf();
            }
            return START_NOT_STICKY;
        }

        // 无论是 Activity 还是闹钟（getForegroundService）触发，都必须尽快进入前台
        startForeground(NOTIF_ONGOING, buildOngoing("准备中"));
        if (running) {
            // 闹钟/看门狗把我叫醒时已经在跑，补一次看门狗然后继续
            maybeRearmWatchdog();
            return START_STICKY;
        }

        Store.Task task = Store.loadTask(this);
        if (!task.usable()) {
            addLog("没有可执行的任务（缺少场馆/座位/时间），服务退出");
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (task.triggerAt > 0 && task.triggerAt + 10 * 60_000L < System.currentTimeMillis()) {
            addLog("任务触发时间早就过去了，丢弃这个旧任务");
            Store.clearTask(this);
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }

        // 原版 autoKeepCookieForTomo：明日预约任务启动时，自动把 Cookie 保活服务拉起来
        if (task.tomorrow && Store.autoKeepCookieForTomo(this) && !KeepCookieService.running) {
            try {
                startForegroundService(new Intent(this, KeepCookieService.class));
                addLog("明日预约模式，已开启自动维持Cookies有效");
            } catch (Exception ignored) {
            }
        }

        running = true;
        stopRequested = false;
        triggerAt = task.triggerAt;
        maxRounds = task.maxRounds;
        round = 0;
        requestCount = 0;
        phase = "等待中";
        startForeground(NOTIF_ONGOING, buildOngoing(describeWaiting(task)));

        final Store.Task fTask = task;
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                runTask(fTask);
            }
        }, "igolib-reserve");
        worker.start();
        // START_STICKY：被系统杀掉后会带 null intent 重启（重启后从 SharedPreferences 里恢复任务）
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // 从最近任务里划掉也不退出，并补挂看门狗
        maybeRearmWatchdog();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        stopRequested = true;
        if (worker != null) {
            worker.interrupt();
        }
        cancelAlarm();
        releaseWake();
        running = false;
        if (!"预约成功".equals(phase) && !"失败".equals(phase)) {
            phase = "已停止";
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---------------- 主流程 ----------------

    private void runTask(Store.Task task) {
        acquireWake();
        try {
            final long t = task.triggerAt;
            final long preheatAt = task.preheatSec > 0 ? t - task.preheatSec * 1000L : t;
            final boolean scheduled = t > System.currentTimeMillis() + 800L;

            String modeText = (task.tomorrow ? "明日预约" : "今日预约") + " / " + (task.fast ? "快速模式" : "常规模式");
            if (scheduled) {
                addLog("任务已启动：" + modeText + "，触发时间 "
                        + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(t))
                        + "，提前 " + task.preheatSec + " 秒预热");
            } else {
                addLog("任务已启动：" + modeText + "（立即执行）");
            }

            long cookieExp = Api.cookieExpireAt(task.cookie);
            if (cookieExp > 0) {
                addLog("Cookie 有效期至 " + fmtEpochSeconds(cookieExp));
                if (cookieExp <= System.currentTimeMillis() / 1000L) {
                    fail("Cookie 已过期（" + fmtEpochSeconds(cookieExp) + "），请重新登录");
                    return;
                }
            }

            // 1) 等预热时刻
            phase = "等待中";
            while (!stopRequested && System.currentTimeMillis() < preheatAt) {
                long rest = preheatAt - System.currentTimeMillis();
                sleepQuietly(Math.min(500L, Math.max(1L, rest)));
                maybeUpdateOngoing();
                maybeRearmWatchdog();
            }
            if (stopRequested) {
                stopped();
                return;
            }

            // 2) 预热：今日 = 读座位表；明日 = 读当前预约（都是只读请求，同时校验 Cookie）
            phase = "预热中";
            addLog("开始预热");
            try {
                if (task.tomorrow) {
                    Api.Reservation cur = Api.reservation(task.cookie);
                    addLog("预热完成" + (cur == null ? "" : "（当前已有预约：" + cur.seatName + "）"));
                } else {
                    Api.Layout lay = Api.layout(task.cookie, task.libId);
                    addLog("预热完成，当前空闲 " + lay.availableCount() + " / " + lay.seats.size() + " 个座位");
                }
            } catch (Api.ApiError e) {
                if (handleApiError(task, e, "预热")) {
                    return;
                }
            } catch (IOException e) {
                addLog("预热网络异常：" + e.getMessage());
            }
            maybeUpdateOngoing();

            if (!scheduled) {
                // 立即执行：跳过剩下的等待
            }

            // 3) 等到触发时刻（最后 20ms 自旋保证精度）
            while (!stopRequested) {
                long rest = t - System.currentTimeMillis();
                if (rest <= 0) {
                    break;
                }
                if (rest > 20) {
                    sleepQuietly(Math.min(rest - 4, 500L));
                    maybeRearmWatchdog();
                } else {
                    Thread.yield();
                }
            }
            if (stopRequested) {
                stopped();
                return;
            }

            // 4) 开始预约
            if (task.tomorrow) {
                runTomorrow(task);
            } else {
                runToday(task);
            }
        } catch (Exception e) {
            if (!stopRequested) {
                fail("任务异常：" + e);
            }
        } finally {
            finishUp();
        }
    }

    // ---------------- 今日预约 ----------------

    private void runToday(Store.Task task) {
        List<String[]> targets = parseSeats(task.seatsJson);
        if (targets.isEmpty()) {
            fail("没有目标座位");
            return;
        }

        int n = 0;
        while (!stopRequested) {
            n++;
            if (task.maxRounds > 0 && n > task.maxRounds) {
                break;
            }
            round = n;
            phase = "今日预约 第 " + n + (task.maxRounds > 0 ? "/" + task.maxRounds : "") + " 轮";

            List<String[]> candidates = new ArrayList<String[]>();
            if (task.fast) {
                for (String[] s : targets) {
                    candidates.add(new String[]{s[0], s[1], "目标"});
                }
            } else {
                // 常规模式：先查座位表
                Api.Layout lay;
                try {
                    requestCount++;
                    lay = Api.layout(task.cookie, task.libId);
                } catch (Api.ApiError e) {
                    if (handleApiError(task, e, "查询座位表")) {
                        return;
                    }
                    sleepQuietly(Math.max(500, task.intervalMs));
                    continue;
                } catch (IOException e) {
                    addLog("查询座位表网络异常：" + e.getMessage());
                    sleepQuietly(Math.max(500, task.intervalMs));
                    continue;
                }

                for (String[] t : targets) {
                    Api.Seat s = findSeat(lay, t[0]);
                    if (s != null && !s.occupied) {
                        candidates.add(new String[]{s.key, s.name, "目标"});
                    }
                }

                if (candidates.isEmpty() && task.leak) {
                    for (Api.Seat s : lay.seats) {
                        if (!s.occupied) {
                            candidates.add(new String[]{s.key, s.name, "捡漏"});
                            if (candidates.size() >= 3) {
                                break;
                            }
                        }
                    }
                }

                if (candidates.isEmpty()) {
                    addLog("第 " + n + " 轮：没有可用座位（空闲 " + lay.availableCount() + "），"
                            + (task.leak ? "继续" : "可在设置里打开捡漏"));
                    sleepQuietly(task.intervalMs);
                    continue;
                }
            }

            if (tryReserveList(task, candidates, "座位")) {
                return;
            }
            sleepQuietly(task.intervalMs);
        }

        if (!stopRequested) {
            fail("已尝试 " + (task.maxRounds > 0 ? task.maxRounds + " 轮" : n + " 轮") + " 仍未预约成功");
        }
    }

    /** 按顺序对候选座位发当日预约；成功则成功收尾并返回 true。 */
    private boolean tryReserveList(Store.Task task, List<String[]> candidates, String what) {
        for (String[] c : candidates) {
            if (stopRequested) {
                return false;
            }
            if (task.captchaFirst && task.autoCaptcha) {
                // 全局验证码模式（原版 Du.a）：直接先取码识别再带码提交，跳过不带验证码的那次请求
                int r = captchaReserve(task, c[0], c[1], c[2]);
                if (r == CAP_SUCCESS) {
                    return true;
                }
                if (r == CAP_TERMINATED) {
                    return false;
                }
                continue;
            }
            requestCount++;
            try {
                boolean ok = Api.reserve(task.cookie, task.libId, c[0]);
                if (ok) {
                    success(task, c[0], c[1]);
                    return true;
                }
                addLog(c[2] + " " + c[1] + " 返回未成功（" + timeStr("HH:mm:ss.SSS") + "）");
            } catch (Api.ApiError e) {
                String msg = e.getMessage();
                if (msg.contains("验证码") && task.autoCaptcha) {
                    // 原版 Ok.b：一旦遇到“输入验证码”，就打开全局验证码模式，之后所有座位都走验证码流程
                    if (!task.captchaFirst) {
                        task.captchaFirst = true;
                        addLog("服务端要求验证码，已切换为全局验证码模式（之后每个座位都先取码再提交）");
                        sleepQuietly(1000L);
                    }
                    int r = captchaReserve(task, c[0], c[1], c[2]);
                    if (r == CAP_SUCCESS) {
                        return true;
                    }
                    if (r == CAP_TERMINATED) {
                        return false;
                    }
                    continue;
                }
                if (handleApiError(task, e, c[2] + " " + c[1])) {
                    return false;
                }
            } catch (IOException e) {
                addLog(c[2] + " " + c[1] + " 网络异常：" + e.getMessage());
            }
            if (task.intervalMs > 0) {
                sleepQuietly(task.intervalMs);
            }
        }
        return false;
    }

    // ---------------- 明日预约 ----------------

    private void runTomorrow(Store.Task task) {
        List<String[]> targets = parseSeats(task.seatsJson);
        if (targets.isEmpty()) {
            fail("没有目标座位");
            return;
        }

        phase = "进入排队通道";
        addLog("开始进入明日预约排队通道");
        List<String> trace = new ArrayList<String>();
        Api.QueueResult qr = Api.enterQueue(task.cookie, 200, 20000, trace);
        if (trace.isEmpty()) {
            addLog("排队通道未返回消息");
        } else {
            // 只打印前 3 条和最后 1 条，避免刷屏
            for (int i = 0; i < trace.size(); i++) {
                if (i < 3 || i == trace.size() - 1) {
                    addLog("排队通道：" + trace.get(i));
                }
            }
        }
        addLog(qr.message);
        if (qr.stop) {
            fail(qr.message);
            return;
        }

        int n = 0;
        while (!stopRequested) {
            n++;
            if (task.maxRounds > 0 && n > task.maxRounds) {
                break;
            }
            round = n;
            phase = "明日预约 第 " + n + (task.maxRounds > 0 ? "/" + task.maxRounds : "") + " 轮";

            try {
                requestCount++;
                Api.warmUpTomorrow(task.cookie, task.libId);
                addLog("预热明日预约场馆完成");
            } catch (Api.ApiError e) {
                if (handleApiError(task, e, "预热明日预约")) {
                    return;
                }
            } catch (IOException e) {
                addLog("预热明日预约网络异常：" + e.getMessage());
            }
            sleepQuietly(200);

            for (String[] seat : targets) {
                if (stopRequested) {
                    return;
                }
                if (task.captchaFirst && task.autoCaptcha) {
                    int r = captchaReserve(task, seat[0], seat[1], "提交明日预约");
                    if (r == CAP_SUCCESS || r == CAP_TERMINATED) {
                        return;
                    }
                    continue;
                }
                requestCount++;
                try {
                    Api.saveTomorrow(task.cookie, task.libId, seat[0]);
                    finishTomorrow(task, seat[0], seat[1]);
                    return;
                } catch (Api.ApiError e) {
                    String msg = e.getMessage();
                    if (msg.contains("验证码") && task.autoCaptcha) {
                        if (!task.captchaFirst) {
                            task.captchaFirst = true;
                            addLog("服务端要求验证码，已切换为全局验证码模式");
                            sleepQuietly(1000L);
                        }
                        int r = captchaReserve(task, seat[0], seat[1], "提交明日预约");
                        if (r == CAP_SUCCESS) {
                            return;
                        }
                        if (r == CAP_TERMINATED) {
                            return;
                        }
                        continue;
                    }
                    if (handleApiError(task, e, "提交明日预约（" + seat[1] + "）")) {
                        return;
                    }
                } catch (IOException e) {
                    addLog("提交明日预约（" + seat[1] + "）网络异常：" + e.getMessage());
                }
                sleepQuietly(task.intervalMs);
            }
            sleepQuietly(task.intervalMs);
        }

        if (!stopRequested) {
            fail("已尝试 " + n + " 轮明日预约仍未成功");
        }
    }

    // ---------------- 错误处理 ----------------

    private static final int CAP_CONTINUE = 0;
    private static final int CAP_SUCCESS = 1;
    private static final int CAP_TERMINATED = 2;

    /**
     * 服务端要求验证码时：抓图 → 本机 OCR → 带验证码提交。
     * 服务端回“验证码不正确”就换一张重来，最多 20 次（和 iGotolib 一致）。
     */
    private int captchaReserve(Store.Task task, String seatKey, String seatName, String tag) {
        addLog(tag + " 需要验证码（" + seatName + "），开始识别");
        int wrongCount = 0;
        int autoLimit = task.autoTries < 1 ? 1 : task.autoTries;

        for (int attempt = 1; attempt <= 20 && !stopRequested; attempt++) {
            String code;
            String data;
            try {
                Api.CaptchaResp cr = Api.captcha(task.cookie, task.tomorrow);
                code = cr.code;
                data = cr.data;
            } catch (Api.ApiError e) {
                if (handleApiError(task, e, "获取验证码")) {
                    return CAP_TERMINATED;
                }
                sleepQuietly(300);
                continue;
            } catch (IOException e) {
                addLog("获取验证码网络异常：" + e.getMessage());
                sleepQuietly(300);
                continue;
            }

            String text = null;

            // 1) 先自动识别；累计失败达到「自动识别次数」后改用人工输入
            if (task.autoCaptcha && wrongCount < autoLimit) {
                long t0 = System.currentTimeMillis();
                StringBuilder dbg = new StringBuilder();
                String rec = Ocr.recognize(getApplicationContext(), data, dbg);
                long cost = System.currentTimeMillis() - t0;
                if (rec != null && rec.length() == Captcha.EXPECT_LEN) {
                    text = rec;
                    addLog("第 " + attempt + " 次自动识别：" + text + "（" + dbg + "，" + cost + "ms）");
                } else {
                    wrongCount++;
                    addLog("第 " + attempt + " 次自动识别失败（" + dbg + "，" + cost + "ms），已失败 "
                            + wrongCount + "/" + autoLimit + " 次");
                    continue;
                }
            } else {
                // 2) 自动识别次数用完（或关了自动识别）→ 弹通知/弹窗让人看一眼输入
                if (task.autoCaptcha) {
                    addLog("自动识别已失败 " + autoLimit + " 次，改人工输入（可在设置里调整次数）");
                }
                text = askHumanCaptcha(code, data, 60000);
                if (text == null) {
                    addLog("超时没人输入验证码，重新取图");
                    continue;
                }
                if (text.length() < 3) {
                    continue;
                }
            }

            requestCount++;
            try {
                boolean ok = task.tomorrow
                        ? Api.saveTomorrow(task.cookie, task.libId, seatKey, code, text)
                        : Api.reserve(task.cookie, task.libId, seatKey, code, text);
                if (ok) {
                    CaptchaBridge.clear();
                    if (task.tomorrow) {
                        finishTomorrow(task, seatKey, seatName);
                    } else {
                        success(task, seatKey, seatName);
                    }
                    return CAP_SUCCESS;
                }
                addLog(tag + " " + seatName + " 返回未成功");
            } catch (Api.ApiError e) {
                String m = e.getMessage();
                if (m.contains("验证码")) {
                    wrongCount++;
                    addLog("验证码没通过（" + m + "），等 1 秒换一张重试（第 " + attempt + " 次）");
                    sleepQuietly(900);   // 对齐原版：验证码错误后约 950~1000ms 再取新图
                    continue;
                }
                if (handleApiError(task, e, tag + " " + seatName)) {
                    return CAP_TERMINATED;
                }
                return CAP_CONTINUE;
            } catch (IOException e) {
                addLog(tag + " " + seatName + " 网络异常：" + e.getMessage());
            }
        }
        CaptchaBridge.clear();
        return CAP_CONTINUE;
    }

    /** 把验证码图片丢给用户：发通知 + 等界面把答案交回来。 */
    private String askHumanCaptcha(String code, String data, long timeoutMs) {
        long gen = CaptchaBridge.request(code, data);
        notifyCaptchaInput(data);
        addLog("已弹通知：请在 App 里输入验证码（等你 " + (timeoutMs / 1000) + " 秒）");
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!stopRequested && System.currentTimeMillis() < deadline) {
            String t = CaptchaBridge.takeAnswer(gen);
            if (t != null) {
                addLog("收到手动输入：" + t);
                return t;
            }
            sleepQuietly(200);
        }
        return null;
    }

    private void notifyCaptchaInput(String data) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            PendingIntent pi = PendingIntent.getActivity(this, 1, new Intent(this, MainActivity.class),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = new Notification.Builder(this, CH_RESULT)
                    .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                    .setContentTitle("需要你输入验证码")
                    .setContentText("点这里打开 App，看图输入验证码")
                    .setStyle(new Notification.BigTextStyle().bigText("服务器要求验证码，自动识别没通过。点这里打开 App，看图输入验证码（60 秒内有效）。"))
                    .setAutoCancel(true)
                    .setContentIntent(pi);
            android.graphics.Bitmap bmp = Captcha.decode(data);
            if (bmp != null) {
                b.setLargeIcon(bmp);
            }
            nm.notify(103, b.build());
        } catch (Exception ignored) {
        }
    }

    /** 明日预约成功收尾：验证记录 + 通知。 */
    private void finishTomorrow(Store.Task task, String seatKey, String seatName) {
        Api.TomorrowInfo info = null;
        try {
            info = Api.tomorrowInfo(task.cookie);
        } catch (Exception ex) {
            addLog("验证明日预约失败：" + ex.getMessage());
        }
        successTomorrow(task, new String[]{seatKey, seatName}, info);
    }

    /** 返回 true 表示任务已终止（已调用 fail）。 */
    private boolean handleApiError(Store.Task task, Api.ApiError e, String where) {
        String msg = e.getMessage();
        addLog(where + "：" + msg);

        if (e.accessDenied || Api.isAuthFailure(msg, e.code)) {
            fail("登录已失效：" + msg);
            return true;
        }
        if (msg.contains("验证码")) {
            fail("该场馆要求验证码，但自动识别未开启或已失败：" + msg);
            return true;
        }
        if (msg.contains("频繁") || msg.contains("太快") || msg.contains("503") || msg.contains("限流")) {
            addLog("触发频率限制，退避 1.5 秒");
            sleepQuietly(1500L);
            return false;
        }
        if (msg.contains("未开放") || msg.contains("不在预约时间") || msg.contains("不开放") || msg.contains("闭馆")
                || msg.contains("尚未开始")) {
            if (task.waitOpen) {
                addLog("场馆未开放，按设置继续等待");
                sleepQuietly(Math.max(1000, task.intervalMs));
                return false;
            }
            fail("场馆未开放：" + msg);
            return true;
        }
        return false;
    }

    // ---------------- 收尾 ----------------

    private void success(Store.Task task, String seatKey, String seatName) {
        phase = "预约成功";
        round = 0;
        addLog("预约成功：" + seatName + "（" + task.libName + "），累计请求 " + requestCount + " 次");

        try {
            Api.Reservation rv = Api.reservation(task.cookie);
            if (rv != null) {
                addLog("当前预约：" + rv.libName + " · " + rv.seatName
                        + (rv.date.length() > 0 ? " · " + rv.date : "")
                        + " · 到期 " + fmtEpochSeconds(rv.expDate));
            } else {
                addLog("校验接口没有返回当前预约记录（可能稍后才生效）");
            }
        } catch (Exception e) {
            addLog("校验当前预约失败：" + e.getMessage());
        }

        notifyResult("预约成功", task.libName + " · " + seatName + "，请打开软件确认");
        Store.clearTask(this);
    }

    private void successTomorrow(Store.Task task, String[] seat, Api.TomorrowInfo info) {
        phase = "预约成功";
        round = 0;
        String detail = info == null
                ? "明日预约已提交（未取到验证记录）"
                : (info.day.length() > 0 ? info.day + " · " : "") + info.seatName
                + (info.used ? "（已使用）" : "");
        addLog("明日预约成功：" + task.libName + " · " + seat[1] + "；" + detail);
        notifyResult("明日预约成功", task.libName + " · " + (info != null && info.seatName.length() > 0 ? info.seatName : seat[1]) + " · " + detail);
        Store.clearTask(this);
    }

    private void fail(String reason) {
        phase = "失败";
        addLog("任务失败：" + reason);
        notifyResult("预约失败", reason);
        Store.clearTask(this);
    }

    private void stopped() {
        phase = "已停止";
        addLog("任务已停止");
        Store.clearTask(this);
    }

    private void finishUp() {
        // 原版 DoReserveService.onDestroy：保活开关没开的话，任务结束顺手把保活服务停掉
        if (!Store.keepCookie(this)) {
            try {
                stopService(new Intent(this, KeepCookieService.class));
            } catch (Exception ignored) {
            }
        }
        cancelAlarm();
        releaseWake();
        running = false;
        try {
            stopForeground(true);
        } catch (Exception ignored) {
        }
        stopSelf();
    }

    // ---------------- 小工具 ----------------

    private static String describeWaiting(Store.Task task) {
        return "等待触发 " + new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date(task.triggerAt));
    }

    private static Api.Seat findSeat(Api.Layout lay, String key) {
        for (Api.Seat s : lay.seats) {
            if (s.key.equals(key)) {
                return s;
            }
        }
        return null;
    }

    private static List<String[]> parseSeats(String json) {
        List<String[]> out = new ArrayList<String[]>();
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) {
                    continue;
                }
                String key = o.optString("key", "").trim();
                if (key.length() == 0) {
                    continue;
                }
                out.add(new String[]{key, o.optString("name", key)});
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private void sleepQuietly(long ms) {
        if (ms <= 0) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            // 停止时被 interrupt，交给循环条件处理
        }
    }

    private void acquireWake() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "igolib:reserve");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
        } catch (Exception e) {
            addLog("获取 WakeLock 失败：" + e.getMessage());
        }
    }

    private void releaseWake() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception ignored) {
        }
        wakeLock = null;
    }

    private Notification buildOngoing(String text) {
        PendingIntent pi = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CH_STATUS)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("我去图书馆 · 预约任务")
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(pi)
                .build();
    }

    private void maybeUpdateOngoing() {
        long now = System.currentTimeMillis();
        if (now - lastOngoingUpdate < 1000L) {
            return;
        }
        lastOngoingUpdate = now;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIF_ONGOING, buildOngoing(phase));
            }
        } catch (Exception ignored) {
        }
        try {
            sendBroadcast(new Intent(STATE_ACTION).setPackage(getPackageName()));
        } catch (Exception ignored) {
        }
    }

    private void notifyResult(String title, String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            PendingIntent pi = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification n = new Notification.Builder(this, CH_RESULT)
                    .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .build();
            nm.notify(NOTIF_RESULT, n);
        } catch (Exception ignored) {
        }
    }

    private void cancelAlarm() {
        cancelAlarms(this);
    }

    // ---------------- 闹钟 / 看门狗（最高优先级的那套保活） ----------------

    private static long lastWatchdogAt = 0L;

    /** 触发闹钟：用 setAlarmClock（系统最高优先级，Doze 也准时，会显示一个闹钟图标）。 */
    static void armTriggerAlarm(Context ctx, long atMillis) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) {
                return;
            }
            long now = System.currentTimeMillis();
            if (atMillis < now + 1000L) {
                atMillis = now + 1000L;
            }
            PendingIntent pi = alarmIntent(ctx);
            boolean canExact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms();
            if (canExact) {
                try {
                    Intent show = new Intent(ctx, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                    PendingIntent showPi = PendingIntent.getActivity(ctx, ALARM_REQ + 10, show,
                            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                    am.setAlarmClock(new AlarmManager.AlarmClockInfo(atMillis, showPi), pi);
                    addLog("[保活] 已设置 AlarmClock 触发闹钟（最高优先级）");
                } catch (SecurityException se) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi);
                    addLog("[保活] 已设置精确闹钟（allow-while-idle）");
                }
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi);
                addLog("[保活] 未授予精确闹钟权限，退化为非精确闹钟（前台服务仍会按时执行）");
            }
        } catch (Throwable t) {
            addLog("[保活] 设置触发闹钟失败：" + t);
        }
    }

    /** 看门狗：每隔 10 分钟把自己叫醒一次，进程要是被杀了就趁机重启。 */
    static void armWatchdog(Context ctx, long delayMs) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) {
                return;
            }
            long at = System.currentTimeMillis() + Math.max(30_000L, delayMs);
            PendingIntent pi = watchdogIntent(ctx);
            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            }
            lastWatchdogAt = System.currentTimeMillis();
        } catch (Throwable ignored) {
        }
    }

    private void maybeRearmWatchdog() {
        if (System.currentTimeMillis() - lastWatchdogAt >= WATCHDOG_INTERVAL - 30_000L) {
            armWatchdog(getApplicationContext(), WATCHDOG_INTERVAL);
        }
    }

    static void cancelAlarms(Context ctx) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                am.cancel(alarmIntent(ctx));
                am.cancel(watchdogIntent(ctx));
            }
        } catch (Throwable ignored) {
        }
    }

    static PendingIntent watchdogIntent(Context c) {
        Intent i = new Intent(c, ReserveService.class).setAction(ACTION_START);
        return PendingIntent.getForegroundService(c, WATCHDOG_REQ, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static PendingIntent alarmIntent(Context c) {
        Intent i = new Intent(c, ReserveService.class).setAction(ACTION_START);
        return PendingIntent.getForegroundService(c, ALARM_REQ, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
