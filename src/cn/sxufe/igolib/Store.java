package cn.sxufe.igolib;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** 本地保存：登录 Cookie、场馆、目标座位、预约参数、待执行任务。 */
final class Store {

    private Store() {
    }

    private static SharedPreferences p(Context c) {
        return c.getSharedPreferences("igolib", Context.MODE_PRIVATE);
    }

    // ---------------- 登录 ----------------
    static String cookie(Context c) {
        return p(c).getString("cookie", "");
    }

    static void setCookie(Context c, String v) {
        p(c).edit().putString("cookie", v == null ? "" : v).apply();
    }

    // ---------------- 场馆 ----------------
    static int libId(Context c) {
        return p(c).getInt("lib_id", 0);
    }

    static String libName(Context c) {
        return p(c).getString("lib_name", "");
    }

    static void setVenue(Context c, int id, String name) {
        p(c).edit().putInt("lib_id", id).putString("lib_name", name == null ? "" : name).apply();
    }

    // ---------------- 目标座位 ----------------
    static String seatsJson(Context c) {
        return p(c).getString("seats", "[]");
    }

    static void setSeatsJson(Context c, String json) {
        p(c).edit().putString("seats", json == null ? "[]" : json).apply();
    }

    static List<String[]> seats(Context c) {
        List<String[]> out = new ArrayList<String[]>();
        try {
            JSONArray arr = new JSONArray(seatsJson(c));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null) {
                    out.add(new String[]{o.optString("key", ""), o.optString("name", "")});
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    static String seatsSummary(Context c) {
        List<String[]> list = seats(c);
        if (list.isEmpty()) {
            return "未选择";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                sb.append("、");
            }
            sb.append(list.get(i)[1]);
        }
        return sb.toString();
    }

    // ---------------- 预约参数 ----------------
    static String timeText(Context c) {
        return p(c).getString("time_text", "07:00:00");
    }

    static void setTimeText(Context c, String v) {
        p(c).edit().putString("time_text", v).apply();
    }

    static int intervalMs(Context c) {
        return p(c).getInt("interval_ms", 250);
    }

    static int maxRounds(Context c) {
        return p(c).getInt("max_rounds", 240);
    }

    static int preheatSec(Context c) {
        return p(c).getInt("preheat_sec", 5);
    }

    static boolean keepScreenOn(Context c) {
        return p(c).getBoolean("keep_screen", true);
    }

    static boolean tomorrow(Context c) {
        return p(c).getBoolean("opt_tomorrow", false);
    }

    static boolean fastMode(Context c) {
        return p(c).getBoolean("opt_fast", true);
    }

    static boolean leak(Context c) {
        return p(c).getBoolean("opt_leak", true);
    }

    static boolean waitOpen(Context c) {
        return p(c).getBoolean("opt_wait_open", true);
    }

    static boolean scheduled(Context c) {
        return p(c).getBoolean("opt_scheduled", true);
    }

    static boolean prefetchCaptchaToday(Context c) {
        return p(c).getBoolean("opt_prefetch_today", false);
    }

    static boolean prefetchCaptchaTomorrow(Context c) {
        return p(c).getBoolean("opt_prefetch_tomorrow", false);
    }

    static void setPrefetchCaptcha(Context c, boolean today, boolean tomorrow) {
        p(c).edit().putBoolean("opt_prefetch_today", today).putBoolean("opt_prefetch_tomorrow", tomorrow).apply();
    }

    static int autoCaptchaTries(Context c) {
        int v = p(c).getInt("opt_auto_tries", 10);
        return v < 1 ? 1 : Math.min(v, 50);
    }

    static void setAutoCaptchaTries(Context c, int v) {
        p(c).edit().putInt("opt_auto_tries", v).apply();
    }

    static boolean autoCaptcha(Context c) {
        return p(c).getBoolean("opt_auto_captcha", true);
    }

    static boolean autoKeepCookieForTomo(Context c) {
        return p(c).getBoolean("opt_keep_cookie_tomo", false);
    }

    static void setAutoKeepCookieForTomo(Context c, boolean v) {
        p(c).edit().putBoolean("opt_keep_cookie_tomo", v).apply();
    }

    static boolean keepCookie(Context c) {
        return p(c).getBoolean("opt_keep_cookie", false);
    }

    static int keepCookieIntervalMin(Context c) {
        return p(c).getInt("keep_cookie_min", 15);
    }

    static void setKeepCookie(Context c, boolean v, int intervalMin) {
        p(c).edit().putBoolean("opt_keep_cookie", v).putInt("keep_cookie_min", intervalMin).apply();
    }

    static void setOptions(Context c, boolean tomorrow, boolean fast, boolean leak, boolean waitOpen,
                           boolean scheduled, boolean asyncCaptcha, boolean keepScreen,
                           int intervalMs, int maxRounds, int preheatSec) {
        p(c).edit()
                .putBoolean("opt_auto_captcha", asyncCaptcha)
                .putBoolean("opt_tomorrow", tomorrow)
                .putBoolean("opt_fast", fast)
                .putBoolean("opt_leak", leak)
                .putBoolean("opt_wait_open", waitOpen)
                .putBoolean("opt_scheduled", scheduled)
                .putBoolean("keep_screen", keepScreen)
                .putInt("interval_ms", intervalMs)
                .putInt("max_rounds", maxRounds)
                .putInt("preheat_sec", preheatSec)
                .apply();
    }

    // ---------------- 待执行任务（闹钟触发后恢复用） ----------------
    static final class Task {
        long triggerAt;
        int libId;
        String libName = "";
        String seatsJson = "[]";
        int intervalMs = 250;
        int maxRounds = 240;
        int preheatSec = 5;
        boolean tomorrow;
        boolean fast = true;
        boolean leak = true;
        boolean waitOpen = true;
        boolean autoCaptcha = true;
        int autoTries = 10;
        boolean captchaFirst = false;
        String cookie = "";

        boolean usable() {
            return libId != 0 && seatsJson != null && seatsJson.length() >= 5;
        }
    }

    static void saveTask(Context c, Task t) {
        p(c).edit()
                .putLong("task_trigger", t.triggerAt)
                .putInt("task_lib_id", t.libId)
                .putString("task_lib_name", t.libName)
                .putString("task_seats", t.seatsJson)
                .putInt("task_interval", t.intervalMs)
                .putInt("task_rounds", t.maxRounds)
                .putInt("task_preheat", t.preheatSec)
                .putBoolean("task_tomorrow", t.tomorrow)
                .putBoolean("task_fast", t.fast)
                .putBoolean("task_leak", t.leak)
                .putBoolean("task_wait_open", t.waitOpen)
                .putBoolean("task_auto_captcha", t.autoCaptcha)
                .putInt("task_auto_tries", t.autoTries)
                .putBoolean("task_captcha_first", t.captchaFirst)
                .putString("task_cookie", t.cookie)
                .apply();
    }

    static Task loadTask(Context c) {
        SharedPreferences sp = p(c);
        Task t = new Task();
        t.triggerAt = sp.getLong("task_trigger", 0L);
        t.libId = sp.getInt("task_lib_id", 0);
        t.libName = sp.getString("task_lib_name", "");
        t.seatsJson = sp.getString("task_seats", "[]");
        t.intervalMs = sp.getInt("task_interval", 250);
        t.maxRounds = sp.getInt("task_rounds", 240);
        t.preheatSec = sp.getInt("task_preheat", 5);
        t.tomorrow = sp.getBoolean("task_tomorrow", false);
        t.fast = sp.getBoolean("task_fast", true);
        t.leak = sp.getBoolean("task_leak", true);
        t.waitOpen = sp.getBoolean("task_wait_open", true);
        t.autoCaptcha = sp.getBoolean("task_auto_captcha", true);
        t.autoTries = sp.getInt("task_auto_tries", 10);
        t.captchaFirst = sp.getBoolean("task_captcha_first", false);
        t.cookie = sp.getString("task_cookie", "");
        return t;
    }

    static void clearTask(Context c) {
        p(c).edit().remove("task_trigger").remove("task_lib_id").remove("task_lib_name")
                .remove("task_seats").remove("task_cookie").apply();
    }
}
