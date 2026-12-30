package cn.sxufe.igolib;

/** 验证码在「后台服务」和「前台界面」之间的传递通道（同进程静态变量）。 */
final class CaptchaBridge {

    private CaptchaBridge() {
    }

    private static final Object LOCK = new Object();
    private static String pendingCode = "";
    private static String pendingImage = "";
    private static String answerText = null;
    private static String answerCode = "";
    private static long generation = 0;

    /** 服务端刚拿到一张新验证码，等待用户输入。返回本次请求代次。 */
    static long request(String code, String imageBase64) {
        synchronized (LOCK) {
            pendingCode = code == null ? "" : code;
            pendingImage = imageBase64 == null ? "" : imageBase64;
            answerText = null;
            answerCode = "";
            generation++;
            return generation;
        }
    }

    static String pendingImage() {
        synchronized (LOCK) {
            return pendingImage;
        }
    }

    static String pendingCode() {
        synchronized (LOCK) {
            return pendingCode;
        }
    }

    static long generation() {
        synchronized (LOCK) {
            return generation;
        }
    }

    /** 界面把用户输入的验证码交回来。 */
    static void answer(String text) {
        synchronized (LOCK) {
            if (pendingCode.length() == 0) {
                return;
            }
            answerText = text == null ? "" : text.trim();
            answerCode = pendingCode;
        }
    }

    /** 服务端取走答案；代次不匹配或还没输入就返回 null。 */
    static String takeAnswer(long gen) {
        synchronized (LOCK) {
            if (gen != generation || answerText == null || !pendingCode.equals(answerCode)) {
                return null;
            }
            String t = answerText;
            answerText = null;
            return t;
        }
    }

    /** 已经有人回答过了（界面用来避免重复弹窗）。 */
    static boolean answered(long gen) {
        synchronized (LOCK) {
            return gen == generation && answerText == null && answerCode.equals(pendingCode)
                    && answerCode.length() > 0;
        }
    }

    static void clear() {
        synchronized (LOCK) {
            pendingCode = "";
            pendingImage = "";
            answerText = null;
            answerCode = "";
        }
    }
}
