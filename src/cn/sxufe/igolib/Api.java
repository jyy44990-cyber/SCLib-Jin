package cn.sxufe.igolib;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 我去图书馆 (traceint) 接口的最小实现。
 * 协议取自 MIT 许可的 IGoLibrary（桌面版）IGoLibrary.Ex.Infrastructure/Api。
 */
final class Api {

    private Api() {
    }

    static final String ENDPOINT = "https://wechat.v2.traceint.com/index.php/graphql/";
    static final String UA = "Mozilla/5.0 (Windows NT 6.1; WOW64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/81.0.4044.138 Safari/537.36 NetType/WIFI MicroMessenger/7.0.20.1781(0x6700143B) WindowsWechat(0x63070626)";
    static final String APP_VERSION = "2.0.11";
    static final String UA_TOMORROW = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/107.0.0.0 Safari/537.36 NetType/WIFI MicroMessenger/7.0.20.1781(0x6700143B) WindowsWechat(0x63090719) XWEB/8391 Flue";
    static final String APP_VERSION_TOMORROW = "2.2.5";
    static final String REFERER_TOMORROW = "https://web.traceint.com/";
    static final String QUEUE_URL = "wss://wechat.v2.traceint.com/ws?ns=prereserve/queue";
    static final String QUEUE_PAYLOAD = "{\"ns\":\"prereserve/queue\",\"msg\":\"\"}";
    static final String AUTH_URL_PREFIX = "http://wechat.v2.traceint.com/index.php/urlNew/auth.html?r=https%3A%2F%2Fweb.traceint.com%2Fweb%2Findex.html&code=";
    static final String AUTH_URL_SUFFIX = "&state=1";

    // ------------------------------------------------------------------ 模型

    static final class Lib {
        int id;
        String name;
        String floor;
        boolean open;
        int total;
        int used;
        int booking;

        String label() {
            return name + (open ? "" : "（未开放）") + "  " + (total - used - booking) + "/" + total;
        }
    }

    static final class Seat {
        String key;
        String name;
        boolean occupied;

        String label() {
            return name + (occupied ? "（已占）" : "（空闲）");
        }
    }

    static final class Layout {
        int libId;
        String libName;
        int total;
        int used;
        int booking;
        final List<Seat> seats = new ArrayList<Seat>();

        int availableCount() {
            int n = 0;
            for (Seat s : seats) {
                if (!s.occupied) {
                    n++;
                }
            }
            return n;
        }
    }

    static final class Reservation {
        String token;
        String libName;
        String seatKey;
        String seatName;
        String date;
        int libId;
        long expDate;
    }

    static final class ApiError extends Exception {
        final int code;
        final boolean accessDenied;

        ApiError(String message, int code, boolean accessDenied) {
            super(message);
            this.code = code;
            this.accessDenied = accessDenied;
        }
    }

    // ------------------------------------------------------------------ 会话 Cookie（SERVERID 粘性会话等）

    /** 响应里 Set-Cookie 下发的会话 cookie（如 nginx 的 SERVERID）。原版用 OkHttp 的 cookieJar 自动维护。 */
    private static final Map<String, String> SESSION_COOKIES = new LinkedHashMap<String, String>();

    static void clearSessionCookies() {
        SESSION_COOKIES.clear();
    }

    private static void rememberCookies(List<String> pairs) {
        for (String p : pairs) {
            int eq = p.indexOf('=');
            if (eq > 0) {
                SESSION_COOKIES.put(p.substring(0, eq), p.substring(eq + 1));
            }
        }
    }

    private static String mergeSessionCookies(String cookieHeader) {
        String base = cookieHeader == null ? "" : cookieHeader;
        StringBuilder sb = new StringBuilder(base);
        for (Map.Entry<String, String> e : SESSION_COOKIES.entrySet()) {
            if (!base.contains(e.getKey() + "=")) {
                if (sb.length() > 0) {
                    sb.append("; ");
                }
                sb.append(e.getKey()).append('=').append(e.getValue());
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ 底层 HTTP

    static final class Raw {
        int status;
        byte[] body = new byte[0];
        final List<String> cookies = new ArrayList<String>();
    }

    private static Raw http(String method, String url, byte[] body, Map<String, String> headers, int maxRedirect)
            throws IOException {
        String current = url;
        List<String> cookies = new ArrayList<String>();
        int status = 0;
        byte[] responseBody = new byte[0];

        for (int hop = 0; hop <= maxRedirect; hop++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setConnectTimeout(12000);
            conn.setReadTimeout(20000);
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setDoInput(true);
            conn.setRequestMethod(method);
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    String v = e.getValue();
                    if ("Cookie".equalsIgnoreCase(e.getKey())) {
                        v = mergeSessionCookies(v);
                    }
                    conn.setRequestProperty(e.getKey(), v);
                }
            }
            if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Length", String.valueOf(body.length));
                OutputStream os = conn.getOutputStream();
                os.write(body);
                os.flush();
                os.close();
            }

            status = conn.getResponseCode();
            List<String> hopCookies = new ArrayList<String>();
            collectCookies(conn, hopCookies);
            rememberCookies(hopCookies);
            cookies.addAll(hopCookies);
            responseBody = readResponse(conn, status);

            if (isRedirect(status) && hop < maxRedirect) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.length() == 0) {
                    break;
                }
                current = new URL(new URL(current), location).toString();
                if (status == 303 || status == 302 || status == 301) {
                    method = "GET";
                    body = null;
                }
                continue;
            }
            conn.disconnect();
            break;
        }

        Raw raw = new Raw();
        raw.status = status;
        raw.body = responseBody;
        raw.cookies.addAll(cookies);
        return raw;
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static void collectCookies(HttpURLConnection conn, List<String> out) {
        Map<String, List<String>> fields = conn.getHeaderFields();
        if (fields == null) {
            return;
        }
        for (Map.Entry<String, List<String>> e : fields.entrySet()) {
            if (e.getKey() != null && "set-cookie".equalsIgnoreCase(e.getKey()) && e.getValue() != null) {
                for (String sc : e.getValue()) {
                    String pair = toNameValue(sc);
                    if (pair != null) {
                        out.add(pair);
                    }
                }
            }
        }
    }

    private static String toNameValue(String setCookie) {
        int semi = setCookie.indexOf(';');
        String pair = (semi >= 0 ? setCookie.substring(0, semi) : setCookie).trim();
        return pair.indexOf('=') > 0 ? pair : null;
    }

    private static byte[] readResponse(HttpURLConnection conn, int status) {
        InputStream in = null;
        try {
            in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (in == null) {
                return new byte[0];
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (IOException e) {
            return new byte[0];
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    // ------------------------------------------------------------------ 登录：code -> cookie

    static String loginByCode(String code) throws IOException, ApiError {
        clearSessionCookies();
        String url = AUTH_URL_PREFIX + urlEncode(code) + AUTH_URL_SUFFIX;
        Map<String, String> headers = new LinkedHashMap<String, String>();
        headers.put("User-Agent", UA);
        headers.put("Accept", "*/*");
        Raw raw = http("GET", url, null, headers, 6);
        if (raw.cookies.size() < 2) {
            throw new ApiError("获取 Cookie 失败（HTTP " + raw.status + "，返回 Cookie 数 " + raw.cookies.size()
                    + "），请确认链接里的 code 未过期", raw.status, false);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = raw.cookies.size() - 1; i >= 0; i--) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(raw.cookies.get(i));
        }
        return sb.toString();
    }

    static String urlEncode(String s) {
        StringBuilder sb = new StringBuilder();
        byte[] bytes;
        try {
            bytes = s.getBytes("UTF-8");
        } catch (IOException e) {
            bytes = s.getBytes();
        }
        for (byte b : bytes) {
            int c = b & 0xFF;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~') {
                sb.append((char) c);
            } else {
                sb.append('%');
                sb.append(Character.toUpperCase(Character.forDigit((c >> 4) & 0xF, 16)));
                sb.append(Character.toUpperCase(Character.forDigit(c & 0xF, 16)));
            }
        }
        return sb.toString();
    }

    /** 从粘贴的授权链接里取 code 参数。 */
    static String extractCode(String text) {
        if (text == null) {
            return null;
        }
        int i = text.indexOf("code=");
        if (i < 0) {
            return null;
        }
        String rest = text.substring(i + 5);
        int end = rest.length();
        for (int k = 0; k < rest.length(); k++) {
            char c = rest.charAt(k);
            if (c == '&' || c == '#' || c == ' ' || c == '\n' || c == '\r' || c == '"' || c == '\'') {
                end = k;
                break;
            }
        }
        String code = rest.substring(0, end).trim();
        return code.length() == 0 ? null : code;
    }

    // ------------------------------------------------------------------ GraphQL

    private static JSONObject gql(String cookie, String payload) throws IOException, ApiError {
        return gql(cookie, payload, false);
    }

    /** tomorrow=true 时使用「明日预约」的 UA / Referer / App-Version（与桌面端 SendTomorrowReservationAsync 对齐）。 */
    private static JSONObject gql(String cookie, String payload, boolean tomorrow) throws IOException, ApiError {
        byte[] body = payload.getBytes("UTF-8");
        Map<String, String> h = new LinkedHashMap<String, String>();
        h.put("Cookie", cookie);
        h.put("Connection", "keep-alive");
        h.put("Origin", "https://web.traceint.com");
        h.put("Referer", tomorrow ? REFERER_TOMORROW : "https://web.traceint.com/web/index.html");
        h.put("User-Agent", tomorrow ? UA_TOMORROW : UA);
        h.put("App-Version", tomorrow ? APP_VERSION_TOMORROW : APP_VERSION);
        h.put("app-version", tomorrow ? APP_VERSION_TOMORROW : APP_VERSION);
        h.put("Accept", "*/*");
        h.put("Accept-Language", "zh-CN,zh;q=0.9,en-US;q=0.8,en;q=0.7");
        h.put("Content-Type", "application/json");
        h.put("Sec-Fetch-Site", "same-site");
        h.put("Sec-Fetch-Mode", "cors");
        h.put("Sec-Fetch-Dest", "empty");

        Raw raw = http("POST", ENDPOINT, body, h, 0);
        String text = new String(raw.body, "UTF-8");
        if (raw.status != 200) {
            throw new ApiError("HTTP " + raw.status + "：" + preview(text), raw.status, false);
        }
        JSONObject root;
        try {
            root = new JSONObject(text);
        } catch (Exception e) {
            throw new ApiError("返回内容不是 JSON：" + preview(text), 0, false);
        }

        JSONArray errors = root.optJSONArray("errors");
        if (errors != null && errors.length() > 0) {
            JSONObject first = errors.optJSONObject(0);
            String msg = first == null ? errors.optString(0, "") : first.optString("message", first.optString("msg", ""));
            int code = first == null ? 0 : first.optInt("code", 0);
            throw new ApiError(msg == null || msg.length() == 0 ? "接口返回错误" : msg, code, isAuthFailure(msg, code));
        }

        JSONObject data = root.optJSONObject("data");
        if (data == null) {
            throw new ApiError("接口返回空数据", 0, false);
        }
        if (data.has("userAuth") && data.optJSONObject("userAuth") == null) {
            throw new ApiError("登录已失效（access denied），请重新获取 Cookie", 40001, true);
        }
        return data;
    }

    /** 40001 是登录态相关的返回码；其余按关键词兜底（对齐桌面端 SessionAuthFailureDetector）。 */
    static boolean isAuthFailure(String msg, int code) {
        if (code == 40001) {
            return true;
        }
        if (msg == null) {
            return false;
        }
        String lower = msg.toLowerCase();
        if (lower.contains("access denied") || lower.contains("unauthorized") || lower.contains("forbidden")
                || lower.contains("expired") || lower.contains("jwt")) {
            return true;
        }
        return msg.contains("未登录") || msg.contains("授权") || msg.contains("失效") || msg.contains("过期")
                || msg.contains("登录");
    }

    private static String preview(String text) {
        if (text == null) {
            return "";
        }
        String s = text.replace('\n', ' ').replace('\r', ' ').trim();
        return s.length() > 120 ? s.substring(0, 120) + "…" : s;
    }

    // ------------------------------------------------------------------ 业务接口

    static List<Lib> libraries(String cookie) throws IOException, ApiError {
        JSONObject data = gql(cookie, Templates.QueryLibrariesTemplate);
        JSONArray libs;
        try {
            libs = data.getJSONObject("userAuth").getJSONObject("reserve").optJSONArray("libs");
        } catch (JSONException e) {
            throw new ApiError("场馆列表响应格式异常：" + e.getMessage(), 0, false);
        }
        List<Lib> out = new ArrayList<Lib>();
        if (libs == null) {
            return out;
        }
        for (int i = 0; i < libs.length(); i++) {
            JSONObject it = libs.optJSONObject(i);
            if (it == null) {
                continue;
            }
            String floor = it.optString("lib_floor", "0");
            if ("0".equals(floor)) {
                continue;
            }
            Lib lib = new Lib();
            lib.id = it.optInt("lib_id", 0);
            lib.name = it.optString("lib_name", "未知场馆");
            lib.floor = floor;
            lib.open = it.optBoolean("is_open", false);
            JSONObject rt = it.optJSONObject("lib_rt");
            if (rt != null) {
                lib.total = rt.optInt("seats_total", 0);
                lib.used = rt.optInt("seats_used", 0);
                lib.booking = rt.optInt("seats_booking", 0);
            }
            out.add(lib);
        }
        return out;
    }

    static Layout layout(String cookie, int libId) throws IOException, ApiError {
        String payload = Templates.QueryLibraryLayoutTemplate.replace("ReplaceMe", String.valueOf(libId));
        JSONObject data = gql(cookie, payload);
        JSONArray libs;
        JSONObject lib;
        JSONObject lay;
        try {
            libs = data.getJSONObject("userAuth").getJSONObject("reserve").getJSONArray("libs");
            lib = libs.getJSONObject(0);
            lay = lib.getJSONObject("lib_layout");
        } catch (JSONException e) {
            throw new ApiError("座位布局响应格式异常：" + e.getMessage(), 0, false);
        }

        Layout out = new Layout();
        out.libId = lib.optInt("lib_id", libId);
        out.libName = lib.optString("lib_name", "");
        out.total = lay.optInt("seats_total", 0);
        out.used = lay.optInt("seats_used", 0);
        out.booking = lay.optInt("seats_booking", 0);

        JSONArray seats = lay.optJSONArray("seats");
        if (seats != null) {
            for (int i = 0; i < seats.length(); i++) {
                JSONObject s = seats.optJSONObject(i);
                if (s == null) {
                    continue;
                }
                if (s.optInt("type", 1) != 1) {
                    continue;
                }
                String key = s.optString("key", "").trim();
                if (key.length() == 0) {
                    continue;
                }
                String name = s.optString("name", "").trim();
                Seat seat = new Seat();
                seat.key = key;
                seat.name = name.length() == 0 ? key : name;
                seat.occupied = boolLike(s.opt("status"));
                out.seats.add(seat);
            }
        }
        return out;
    }

    private static boolean boolLike(Object v) {
        if (v == null || v == JSONObject.NULL) {
            return false;
        }
        if (v instanceof Boolean) {
            return ((Boolean) v).booleanValue();
        }
        if (v instanceof Number) {
            return ((Number) v).intValue() != 0;
        }
        return "true".equalsIgnoreCase(String.valueOf(v)) || "1".equals(String.valueOf(v));
    }

    /** 当日预约（不需要验证码）。成功返回 true，失败抛 ApiError（message 为服务端原文）。 */
    static boolean reserve(String cookie, int libId, String seatKey) throws IOException, ApiError {
        return reserve(cookie, libId, seatKey, "", "");
    }

    /** 当日预约（带验证码）。 */
    static boolean reserve(String cookie, int libId, String seatKey, String captchaCode, String captcha)
            throws IOException, ApiError {
        String payload = Templates.ReserveSeatTemplate
                .replace("ReplaceMeBySeatKey", seatKey)
                .replace("ReplaceMeByLibID", String.valueOf(libId));
        payload = withCaptcha(payload, captchaCode, captcha);
        JSONObject data = gql(cookie, payload);
        Object v;
        try {
            v = data.getJSONObject("userAuth").getJSONObject("reserve").opt("reserueSeat");
        } catch (JSONException e) {
            throw new ApiError("预约响应格式异常：" + e.getMessage(), 0, false);
        }
        if (v == null || v == JSONObject.NULL) {
            return false;
        }
        return boolLike(v);
    }

    static Reservation reservation(String cookie) throws IOException, ApiError {
        JSONObject data = gql(cookie, Templates.QueryReservationInfoTemplate);
        JSONObject reserveNode;
        JSONObject r;
        try {
            reserveNode = data.getJSONObject("userAuth").getJSONObject("reserve");
            r = reserveNode.optJSONObject("reserve");
        } catch (JSONException e) {
            throw new ApiError("当前预约响应格式异常：" + e.getMessage(), 0, false);
        }
        if (r == null) {
            return null;
        }
        Reservation out = new Reservation();
        out.token = reserveNode.optString("getSToken", "");
        out.libId = r.optInt("lib_id", 0);
        out.libName = r.optString("lib_name", "");
        out.seatKey = r.optString("seat_key", "");
        out.seatName = r.optString("seat_name", "");
        out.date = r.optString("date", "");
        out.expDate = r.optLong("exp_date", 0L);
        return out;
    }

    static boolean cancel(String cookie, String sToken) throws IOException, ApiError {
        String payload = Templates.CancelReservationTemplate.replace("ReplaceMe", sToken);
        try {
            JSONObject data = gql(cookie, payload);
            try {
                return data.getJSONObject("userAuth").getJSONObject("reserve").has("reserveCancle");
            } catch (JSONException e) {
                throw new ApiError("取消预约响应格式异常：" + e.getMessage(), 0, false);
            }
        } catch (ApiError e) {
            if (e.getMessage().contains("成功")) {
                return true;
            }
            throw e;
        }
    }

    // ------------------------------------------------------------------ 明日预约

    static final class TomorrowInfo {
        String day;
        int libId;
        String seatKey;
        String seatName;
        boolean used;
    }

    /** 预热：prereserve.libLayout（只取数量，不关心返回值）。 */
    static void warmUpTomorrow(String cookie, int libId) throws IOException, ApiError {
        String payload = Templates.TomorrowReservationWarmUpTemplate
                .replace("ReplaceMeByLibID", String.valueOf(libId))
                .replace("ReplaceMe", String.valueOf(libId));
        gql(cookie, payload, true);
    }

    /** 提交明日预约；桌面端会在 seatKey 后面拼一个 "."。 */
    static boolean saveTomorrow(String cookie, int libId, String seatKey) throws IOException, ApiError {
        return saveTomorrow(cookie, libId, seatKey, "", "");
    }

    static boolean saveTomorrow(String cookie, int libId, String seatKey, String captchaCode, String captcha)
            throws IOException, ApiError {
        String payload = Templates.TomorrowReservationSaveTemplate
                .replace("ReplaceMeBySeatKey", seatKey + ".")
                .replace("ReplaceMeByLibID", String.valueOf(libId));
        payload = withCaptcha(payload, captchaCode, captcha);
        gql(cookie, payload, true);
        return true;
    }

    private static String withCaptcha(String payload, String captchaCode, String captcha) {
        String code = captchaCode == null ? "" : captchaCode;
        String text = captcha == null ? "" : captcha;
        return payload
                .replace("\"captchaCode\":\"\"", "\"captchaCode\":\"" + code + "\"")
                .replace("\"captcha\":\"\"", "\"captcha\":\"" + text + "\"");
    }

    /** 首页 index 查询（原版 Cookie 保活就是拿它探活）：只要不抛异常就算 Cookies 有效。 */
    static void keepAliveProbe(String cookie) throws IOException, ApiError {
        gql(cookie, Templates.QueryReservationInfoTemplate);
    }

    // ------------------------------------------------------------------ 验证码

    static final class CaptchaResp {
        String code = "";
        String data = "";
    }

    /** query captcha { captcha { code data } } → code 是提交时要带的 captchaCode，data 是图片（base64）。 */
    static CaptchaResp captcha(String cookie, boolean tomorrow) throws IOException, ApiError {
        try {
            return captchaOnce(cookie, tomorrow);
        } catch (ApiError e) {
            if (e.accessDenied || e.code == 40001) {
                throw e;
            }
            // 换另一套请求头（今日/明日档位）再试一次
            try {
                return captchaOnce(cookie, !tomorrow);
            } catch (ApiError ignored) {
                throw e;
            }
        }
    }

    private static CaptchaResp captchaOnce(String cookie, boolean tomorrow) throws IOException, ApiError {
        JSONObject root = gql(cookie, Templates.CaptchaTemplate, tomorrow);
        JSONObject c;
        try {
            c = root.getJSONObject("captcha");
        } catch (JSONException e) {
            throw new ApiError("验证码响应格式异常：" + e.getMessage(), 0, false);
        }
        CaptchaResp r = new CaptchaResp();
        r.code = c.optString("code", "");
        r.data = c.optString("data", "");
        if (r.code.length() == 0 || r.data.length() == 0) {
            throw new ApiError("验证码返回为空（code/data 缺失）", 0, false);
        }
        return r;
    }

    static TomorrowInfo tomorrowInfo(String cookie) throws IOException, ApiError {
        JSONObject data = gql(cookie, Templates.TomorrowReservationInfoTemplate, true);
        JSONObject node;
        JSONObject r;
        try {
            node = data.getJSONObject("userAuth").getJSONObject("prereserve");
            r = node.optJSONObject("prereserve");
        } catch (JSONException e) {
            throw new ApiError("明日预约记录响应格式异常：" + e.getMessage(), 0, false);
        }
        if (r == null) {
            return null;
        }
        TomorrowInfo info = new TomorrowInfo();
        info.day = r.optString("day", "");
        info.libId = r.optInt("lib_id", 0);
        info.seatKey = r.optString("seat_key", "");
        info.seatName = r.optString("seat_name", "");
        info.used = boolLike(r.opt("is_used"));
        return info;
    }

    // ------------------------------------------------------------------ 明日预约排队通道（WebSocket）

    static final class QueueResult {
        boolean stop;
        String message;
    }

    private static final String[] QUEUE_STOP_WORDS = {"不在", "未开始", "结束", "已闭馆", "登记了", "已登记"};
    private static final String[] QUEUE_GO_WORDS = {"ok", "排队成功", "您已经预定了座位", "不需要排队"};

    /**
     * 进入 prereserve/queue 排队通道：连上 wss 后每 200ms 发一次 {"ns":"prereserve/queue","msg":""}，
     * 同时读服务端消息；15 秒内没有明确结论就当作「继续 HTTP 预约」（与桌面端行为一致）。
     */
    static QueueResult enterQueue(String cookie, int sendIntervalMs, int maxWaitMs, List<String> trace) {
        QueueResult result = new QueueResult();
        result.stop = false;
        result.message = "排队通道 " + (maxWaitMs / 1000) + " 秒内未明确拦截，继续预约流程";

        Ws ws = null;
        final boolean[] done = {false};
        Thread sender = null;
        try {
            Map<String, String> headers = new LinkedHashMap<String, String>();
            headers.put("Cookie", cookie);
            headers.put("Origin", "https://web.traceint.com");
            headers.put("User-Agent", UA_TOMORROW);
            ws = Ws.connect(QUEUE_URL, headers, 8000, 600);
            ws.sendText(QUEUE_PAYLOAD);

            final Ws fws = ws;
            final int interval = Math.max(50, sendIntervalMs);
            sender = new Thread(new Runnable() {
                @Override
                public void run() {
                    while (!done[0]) {
                        try {
                            Thread.sleep(interval);
                        } catch (InterruptedException e) {
                            return;
                        }
                        if (done[0]) {
                            return;
                        }
                        try {
                            fws.sendText(QUEUE_PAYLOAD);
                        } catch (Exception e) {
                            return;
                        }
                    }
                }
            }, "igolib-queue-send");
            sender.setDaemon(true);
            sender.start();

            long deadline = System.currentTimeMillis() + maxWaitMs;
            while (System.currentTimeMillis() < deadline) {
                String msg = ws.receiveText(600);
                if (msg == null) {
                    continue;
                }
                if (trace != null) {
                    trace.add(msg);
                }
                int verdict = classifyQueueMessage(msg);
                if (verdict != 0) {
                    result.stop = verdict < 0;
                    result.message = (result.stop ? "排队被拦截：" : "排队通道返回：") + msg;
                    break;
                }
            }
        } catch (Exception e) {
            result.stop = false;
            result.message = "排队通道异常，继续预约流程：" + e;
        } finally {
            done[0] = true;
            if (ws != null) {
                ws.close();
            }
            if (sender != null) {
                sender.interrupt();
            }
        }
        return result;
    }

    private static int classifyQueueMessage(String raw) {
        String msg = raw;
        try {
            JSONObject o = new JSONObject(raw);
            if (o.has("msg")) {
                msg = o.optString("msg", raw);
            }
        } catch (Exception ignored) {
        }
        // 服务端会返回 {"ns":"prereserve/queue","msg":1000}，msg 是前方排队人数：<=30 就可以去预约
        try {
            int position = Integer.parseInt(msg.trim());
            return position <= 30 ? 1 : 0;
        } catch (NumberFormatException ignored) {
        }

        String norm = (msg + "\n" + raw).toLowerCase();
        for (String k : QUEUE_STOP_WORDS) {
            if (norm.contains(k)) {
                return -1;
            }
        }
        for (String k : QUEUE_GO_WORDS) {
            if (norm.contains(k.toLowerCase())) {
                return 1;
            }
        }
        // 服务端会把中文转义成 uXXXX 形式，这里补上桌面端那两个转义关键词（排 / 成）
        if (norm.contains("\\u6392") || norm.contains("\\u6210")) {
            return 1;
        }
        return 0;
    }

    // ------------------------------------------------------------------ Cookie 有效期

    /** Cookie 里的 Authorization 是 JWT，payload 里有 expireAt / exp（秒）。取不到返回 0。 */
    static long cookieExpireAt(String cookie) {
        if (cookie == null) {
            return 0L;
        }
        String token = null;
        for (String seg : cookie.split(";")) {
            String t = seg.trim();
            if (t.regionMatches(true, 0, "Authorization=", 0, "Authorization=".length())) {
                token = t.substring("Authorization=".length());
                break;
            }
        }
        if (token == null) {
            return 0L;
        }
        String[] parts = token.split("\\.");
        if (parts.length < 2) {
            return 0L;
        }
        try {
            byte[] payload = base64UrlDecode(parts[1]);
            JSONObject obj = new JSONObject(new String(payload, "UTF-8"));
            if (obj.has("expireAt")) {
                return obj.optLong("expireAt", 0L);
            }
            if (obj.has("exp")) {
                return obj.optLong("exp", 0L);
            }
        } catch (Exception ignored) {
        }
        return 0L;
    }

    static boolean hasCookiePair(String cookie) {
        return cookie != null && cookie.contains("=")
                && (cookie.contains("wechatSESS_ID") || cookie.contains("Authorization"));
    }

    private static byte[] base64UrlDecode(String s) {
        String v = s.replace('-', '+').replace('_', '/');
        while (v.length() % 4 != 0) {
            v = v + "=";
        }
        return android.util.Base64.decode(v, android.util.Base64.DEFAULT);
    }
}
