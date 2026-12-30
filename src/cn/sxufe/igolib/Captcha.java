package cn.sxufe.igolib;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.util.Base64;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 本机验证码识别（不联网、不调第三方打码）：
 *   解码 base64 图片 → 灰度 + Otsu 二值化 → 连通域/投影分割 4 个字符 → 归一化到 20x20
 *   → 与「系统字体现场渲染」出来的模板库做相似度匹配。
 * 识别不出来（不足 4 个字符 / 置信度太低）返回 null，由调用方重试。
 */
final class Captcha {

    private Captcha() {
    }

    static final String CHARSET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    static final int NORM = 20;
    static final int EXPECT_LEN = 4;

    static final class Template {
        final char ch;
        final float[] f;
        /** 相对字高：该字符墨迹高度 / 同一字体字号下 'H' 的高度。用来区分 o/O、l/I 这类字形。 */
        final float rel;

        Template(char ch, float[] f, float rel) {
            this.ch = ch;
            this.f = f;
            this.rel = rel;
        }
    }

    private static final List<Template> TEMPLATES = new ArrayList<Template>();
    private static boolean templatesBuilt = false;

    // ------------------------------------------------------------------ 模板库

    static synchronized void ensureTemplates() {
        if (templatesBuilt) {
            return;
        }
        String[] fonts = {"sans-serif", "sans-serif-light", "sans-serif-condensed", "serif", "monospace"};
        int[] styles = {Typeface.NORMAL, Typeface.BOLD};
        int[] sizes = {30, 36, 42};
        for (String family : fonts) {
            for (int style : styles) {
                Typeface tf = Typeface.create(family, style);
                for (int size : sizes) {
                    float capHeight = renderCharInkHeight('H', tf, size);
                    if (capHeight <= 0) {
                        capHeight = size;
                    }
                    for (int i = 0; i < CHARSET.length(); i++) {
                        char ch = CHARSET.charAt(i);
                        float[] f = renderChar(ch, tf, size);
                        if (f != null) {
                            float ink = renderCharInkHeight(ch, tf, size);
                            TEMPLATES.add(new Template(ch, f, ink / capHeight));
                        }
                    }
                }
            }
        }
        templatesBuilt = true;
    }

    /** 用系统字体把一个字符画到 64x64 画布上，量它的墨迹高度（用于相对字高）。 */
    private static float renderCharInkHeight(char ch, Typeface tf, int size) {
        boolean[] mask = renderMask(ch, tf, size);
        if (mask == null) {
            return 0f;
        }
        int[] box = inkBox(mask, 64, 64);
        return box == null ? 0f : (box[3] - box[1] + 1);
    }

    private static boolean[] renderMask(char ch, Typeface tf, int size) {
        int pad = 64;
        Bitmap bmp = Bitmap.createBitmap(pad, pad, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawColor(0xFFFFFFFF);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTypeface(tf);
        p.setTextSize(size);
        p.setColor(0xFF000000);
        float tw = p.measureText(String.valueOf(ch));
        c.drawText(String.valueOf(ch), (pad - tw) / 2f, pad * 0.75f, p);
        int[] argb = new int[pad * pad];
        bmp.getPixels(argb, 0, pad, 0, 0, pad, pad);
        bmp.recycle();
        return binarize(argb, pad, pad);
    }

    /** 用系统字体把一个字符画到 64x64 画布上，再按同样的归一化流程取特征。 */
    private static float[] renderChar(char ch, Typeface tf, int size) {
        boolean[] mask = renderMask(ch, tf, size);
        if (mask == null) {
            return null;
        }
        int[] box = inkBox(mask, 64, 64);
        if (box == null) {
            return null;
        }
        return feature(mask, 64, 64, box);
    }

    /** 测试用（JVM 端可以注入自己生成的模板）。 */
    static void addTemplate(char ch, float[] f) {
        TEMPLATES.add(new Template(ch, f, -1f));
    }

    static void addTemplate(char ch, float[] f, float rel) {
        TEMPLATES.add(new Template(ch, f, rel));
    }

    /** 测试用：跳过 Android 字体渲染，直接用注入的模板。 */
    static void markTemplatesReady() {
        templatesBuilt = true;
    }

    static void clearTemplates() {
        TEMPLATES.clear();
        templatesBuilt = false;
    }

    static int templateCount() {
        return TEMPLATES.size();
    }

    // ------------------------------------------------------------------ 对外入口

    static final class Result {
        String text;
        float confidence;
        int segments;
        int imageWidth;
        int imageHeight;
        /** 诊断信息：用的哪套二值化、切分方式、每个字符的 top3 候选，便于对症调参。 */
        String debug;
    }

    /** data 可能是纯 base64，也可能带 "data:image/png;base64," 前缀。 */
    static Bitmap decode(String data) {
        if (data == null) {
            return null;
        }
        String s = data.trim();
        int comma = s.indexOf("base64,");
        if (comma >= 0) {
            s = s.substring(comma + "base64,".length());
        }
        s = s.replace("\n", "").replace("\r", "").replace(" ", "");
        try {
            byte[] bytes = Base64.decode(s, Base64.DEFAULT);
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        } catch (Exception e) {
            return null;
        }
    }

    /** 识别 base64 图片。识别失败返回 null。 */
    static Result recognize(String base64Data) {
        Bitmap bmp = decode(base64Data);
        if (bmp == null) {
            return null;
        }
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int[] argb = new int[w * h];
        bmp.getPixels(argb, 0, w, 0, 0, w, h);
        bmp.recycle();
        return recognize(argb, w, h);
    }

    /** 纯像素入口（方便在 JVM 上跑测试）。 */
    static Result recognize(int[] argb, int w, int h) {
        ensureTemplates();
        if (TEMPLATES.isEmpty()) {
            return null;
        }

        String[] maskNames = {"otsu-auto", "mid", "dark20", "otsu-invert"};
        Result best = null;
        float bestScore = -1f;
        StringBuilder dbg = new StringBuilder();

        for (int variant = 0; variant < maskNames.length; variant++) {
            boolean[] mask = maskForVariant(variant, argb, w, h);
            if (mask == null) {
                continue;
            }
            List<int[]> boxes = segment(mask, w, h);
            if (boxes == null || boxes.size() != EXPECT_LEN) {
                dbg.append(maskNames[variant]).append(": 段数 ").append(boxes == null ? 0 : boxes.size()).append("；");
                continue;
            }

            int maxH = 1;
            for (int[] box : boxes) {
                int bh = box[3] - box[1] + 1;
                if (bh > maxH) {
                    maxH = bh;
                }
            }

            StringBuilder text = new StringBuilder();
            float minConf = 1f;
            float sum = 0f;
            StringBuilder perChar = new StringBuilder();
            for (int[] box : boxes) {
                float[] f = feature(mask, w, h, box);
                if (f == null) {
                    text.append('?');
                    perChar.append("[空]");
                    continue;
                }
                float rel = (float) (box[3] - box[1] + 1) / maxH;
                char[] topCh = {'?', '?', '?'};
                float[] topSc = {-2f, -2f, -2f};
                for (Template t : TEMPLATES) {
                    float sc = similarity(f, t.f);
                    if (t.rel > 0f) {
                        sc -= 0.30f * Math.abs(rel - Math.max(t.rel, 0.02f));
                    }
                    if (sc > topSc[0]) {
                        topSc[2] = topSc[1];
                        topCh[2] = topCh[1];
                        topSc[1] = topSc[0];
                        topCh[1] = topCh[0];
                        topSc[0] = sc;
                        topCh[0] = t.ch;
                    } else if (sc > topSc[1]) {
                        topSc[2] = topSc[1];
                        topCh[2] = topCh[1];
                        topSc[1] = sc;
                        topCh[1] = t.ch;
                    } else if (sc > topSc[2]) {
                        topSc[2] = sc;
                        topCh[2] = t.ch;
                    }
                }
                text.append(topCh[0]);
                if (topSc[0] < minConf) {
                    minConf = topSc[0];
                }
                sum += topSc[0];
                perChar.append(String.format(java.util.Locale.US, "%c(%.2f)/%c(%.2f)/%c(%.2f) ",
                        topCh[0], topSc[0], topCh[1], topSc[1], topCh[2], topSc[2]));
            }

            Result r = new Result();
            r.text = text.toString();
            r.confidence = minConf;
            r.segments = boxes.size();
            r.imageWidth = w;
            r.imageHeight = h;
            r.debug = maskNames[variant] + " | " + perChar;
            dbg.append(maskNames[variant]).append(": ").append(r.text)
                    .append(" conf=").append(String.format(java.util.Locale.US, "%.2f", minConf)).append("；");

            if (best == null) {
                // 第一个能切出 4 段的方案就采用（后面的方案只是在它失败时的备胎）
                best = r;
            }
            if (sum > bestScore) {
                bestScore = sum;
            }
        }

        if (best == null) {
            Result r = new Result();
            r.text = null;
            r.confidence = 0f;
            r.segments = -1;
            r.imageWidth = w;
            r.imageHeight = h;
            r.debug = dbg.toString();
            return r;
        }
        best.debug = best.debug + " || 各方案: " + dbg;
        if (best.text == null || best.text.length() != EXPECT_LEN) {
            best.text = null;
        }
        return best;
    }

    /** 四套二值化方案：Otsu、Otsu 反色、中点阈值、最暗 20% 当墨迹。 */
    private static boolean[] maskForVariant(int variant, int[] argb, int w, int h) {
        int n = w * h;
        int[] gray = new int[n];
        int min = 255;
        int max = 0;
        int[] hist = new int[256];
        for (int i = 0; i < n; i++) {
            int c = argb[i];
            int a = (c >>> 24) & 0xFF;
            int r = (c >> 16) & 0xFF;
            int g = (c >> 8) & 0xFF;
            int b = c & 0xFF;
            int y = a < 32 ? 255 : (int) (0.299 * r + 0.587 * g + 0.114 * b);
            gray[i] = y;
            hist[y]++;
            if (y < min) {
                min = y;
            }
            if (y > max) {
                max = y;
            }
        }

        boolean[] mask = new boolean[n];
        switch (variant) {
            case 0: {
                // Otsu 之后取「少数类」当墨迹：深底浅字、浅底深字都能对
                boolean[] m = binarize(argb, w, h);
                int ink = 0;
                for (int i = 0; i < n; i++) {
                    if (m[i]) {
                        ink++;
                    }
                }
                if (ink > n / 2) {
                    for (int i = 0; i < n; i++) {
                        m[i] = !m[i];
                    }
                }
                return m;
            }
            case 1: {
                int th = (min + max) / 2;
                int ink = 0;
                for (int i = 0; i < n; i++) {
                    if (gray[i] <= th) {
                        ink++;
                    }
                }
                boolean darkIsInk = ink <= n / 2;
                for (int i = 0; i < n; i++) {
                    boolean isDark = gray[i] <= th;
                    mask[i] = darkIsInk ? isDark : !isDark;
                }
                return mask;
            }
            case 2: {
                // 最暗 20% 当墨迹（浅底深字的常见情形）
                int target = Math.max(1, n / 5);
                int acc = 0;
                int th = 0;
                for (int i = 0; i < 256; i++) {
                    acc += hist[i];
                    if (acc >= target) {
                        th = i;
                        break;
                    }
                }
                for (int i = 0; i < n; i++) {
                    mask[i] = gray[i] <= th;
                }
                return mask;
            }
            default: {
                boolean[] m = binarize(argb, w, h);
                for (int i = 0; i < n; i++) {
                    mask[i] = !m[i];
                }
                return mask;
            }
        }
    }

    // ------------------------------------------------------------------ 图像处理

    /** 灰度 + Otsu 阈值二值化（true = 墨迹）。 */
    static boolean[] binarize(int[] argb, int w, int h) {
        int n = w * h;
        int[] gray = new int[n];
        int[] hist = new int[256];
        for (int i = 0; i < n; i++) {
            int c = argb[i];
            int a = (c >>> 24) & 0xFF;
            int r = (c >> 16) & 0xFF;
            int g = (c >> 8) & 0xFF;
            int b = c & 0xFF;
            // 透明背景按白色处理
            int y = a < 32 ? 255 : (int) (0.299 * r + 0.587 * g + 0.114 * b);
            gray[i] = y;
            hist[y]++;
        }

        int total = n;
        long sum = 0;
        for (int i = 0; i < 256; i++) {
            sum += (long) i * hist[i];
        }
        long sumB = 0;
        int wB = 0;
        double maxVar = -1;
        int threshold = 128;
        for (int t = 0; t < 256; t++) {
            wB += hist[t];
            if (wB == 0) {
                continue;
            }
            int wF = total - wB;
            if (wF == 0) {
                break;
            }
            sumB += (long) t * hist[t];
            double mB = (double) sumB / wB;
            double mF = (double) (sum - sumB) / wF;
            double var = (double) wB * wF * (mB - mF) * (mB - mF);
            if (var > maxVar) {
                maxVar = var;
                threshold = t;
            }
        }

        boolean[] mask = new boolean[n];
        for (int i = 0; i < n; i++) {
            mask[i] = gray[i] <= threshold;
        }
        return mask;
    }

    /** 墨迹包围盒；全白返回 null。 */
    static int[] inkBox(boolean[] mask, int w, int h) {
        int x0 = w;
        int y0 = h;
        int x1 = -1;
        int y1 = -1;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                if (mask[y * w + x]) {
                    if (x < x0) {
                        x0 = x;
                    }
                    if (x > x1) {
                        x1 = x;
                    }
                    if (y < y0) {
                        y0 = y;
                    }
                    if (y > y1) {
                        y1 = y;
                    }
                }
            }
        }
        return x1 < 0 ? null : new int[]{x0, y0, x1, y1};
    }

    /**
     * 分割字符：先做连通域，按横向位置聚类合并成 4 个块；
     * 合并后不是 4 块就退回「按墨迹范围纵向等分 4 份」。
     */
    static List<int[]> segment(boolean[] mask, int w, int h) {
        boolean[] seen = new boolean[w * h];
        List<int[]> comps = new ArrayList<int[]>();
        int[] stack = new int[w * h];

        for (int start = 0; start < w * h; start++) {
            if (!mask[start] || seen[start]) {
                continue;
            }
            int sp = 0;
            stack[sp++] = start;
            seen[start] = true;
            int x0 = w;
            int y0 = h;
            int x1 = -1;
            int y1 = -1;
            int area = 0;
            while (sp > 0) {
                int p = stack[--sp];
                int py = p / w;
                int px = p % w;
                area++;
                if (px < x0) {
                    x0 = px;
                }
                if (px > x1) {
                    x1 = px;
                }
                if (py < y0) {
                    y0 = py;
                }
                if (py > y1) {
                    y1 = py;
                }
                // 4 邻域
                if (px > 0 && mask[p - 1] && !seen[p - 1]) {
                    seen[p - 1] = true;
                    stack[sp++] = p - 1;
                }
                if (px < w - 1 && mask[p + 1] && !seen[p + 1]) {
                    seen[p + 1] = true;
                    stack[sp++] = p + 1;
                }
                if (py > 0 && mask[p - w] && !seen[p - w]) {
                    seen[p - w] = true;
                    stack[sp++] = p - w;
                }
                if (py < h - 1 && mask[p + w] && !seen[p + w]) {
                    seen[p + w] = true;
                    stack[sp++] = p + w;
                }
            }
            // 去掉噪点（小面积）
            if (area >= Math.max(6, (w * h) / 900)) {
                comps.add(new int[]{x0, y0, x1, y1, area});
            }
        }

        if (comps.isEmpty()) {
            return null;
        }

        Collections.sort(comps, new Comparator<int[]>() {
            @Override
            public int compare(int[] a, int[] b) {
                return a[0] - b[0];
            }
        });

        // 横向聚类：把 x 方向重叠/紧贴的连通域并成一个字符块
        List<int[]> merged = new ArrayList<int[]>();
        for (int[] c : comps) {
            if (merged.isEmpty()) {
                merged.add(new int[]{c[0], c[1], c[2], c[3]});
                continue;
            }
            int[] last = merged.get(merged.size() - 1);
            boolean overlap = c[0] <= last[2] + 1;
            if (overlap) {
                last[0] = Math.min(last[0], c[0]);
                last[1] = Math.min(last[1], c[1]);
                last[2] = Math.max(last[2], c[2]);
                last[3] = Math.max(last[3], c[3]);
            } else {
                merged.add(new int[]{c[0], c[1], c[2], c[3]});
            }
        }

        if (merged.size() == EXPECT_LEN) {
            // 每块宽度都还算合理才直接用
            int[] ink0 = inkBox(mask, w, h);
            int span0 = ink0 == null ? 0 : ink0[2] - ink0[0] + 1;
            boolean ok = span0 > 0;
            for (int[] b : merged) {
                int bw = b[2] - b[0] + 1;
                if (bw < Math.max(3, span0 / 8) || bw > span0 * 3 / 4) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                return merged;
            }
        }

        // 投影 DP 切分：把墨迹按列投影，找 3 个「切在墨最少的地方」的切点
        List<int[]> proj = projectionSplit(mask, w, h);
        if (proj != null) {
            return proj;
        }

        // 最后退回等分
        int[] ink = inkBox(mask, w, h);
        if (ink == null) {
            return null;
        }
        int span = ink[2] - ink[0] + 1;
        List<int[]> even = new ArrayList<int[]>();
        for (int i = 0; i < EXPECT_LEN; i++) {
            int sx = ink[0] + span * i / EXPECT_LEN;
            int ex = ink[0] + span * (i + 1) / EXPECT_LEN - 1;
            even.add(new int[]{sx, ink[1], ex, ink[3]});
        }
        return even;
    }

    /** 列投影 + DP：4 段、每段宽度受限、切点尽量落在墨最少的列上。 */
    private static List<int[]> projectionSplit(boolean[] mask, int w, int h) {
        int[] ink = inkBox(mask, w, h);
        if (ink == null) {
            return null;
        }
        int x0 = ink[0];
        int x1 = ink[2];
        int span = x1 - x0 + 1;
        if (span < EXPECT_LEN * 4) {
            return null;
        }

        int[] col = new int[span];
        for (int x = 0; x < span; x++) {
            int cnt = 0;
            for (int y = 0; y < h; y++) {
                if (mask[y * w + x0 + x]) {
                    cnt++;
                }
            }
            col[x] = cnt;
        }
        // 平滑一下
        int[] sm = new int[span];
        for (int x = 0; x < span; x++) {
            int sum = col[x] * 2;
            int wsum = 2;
            if (x > 0) {
                sum += col[x - 1];
                wsum++;
            }
            if (x < span - 1) {
                sum += col[x + 1];
                wsum++;
            }
            sm[x] = sum / wsum;
        }

        int minW = Math.max(4, span / 6);
        int maxW = Math.max(minW + 1, span / 2);
        int[] cutCost = new int[span];
        for (int x = 0; x < span; x++) {
            cutCost[x] = sm[x];
        }

        final float INF = Float.MAX_VALUE / 4;
        float[][] dp = new float[EXPECT_LEN + 1][span + 1];
        int[][] prev = new int[EXPECT_LEN + 1][span + 1];
        for (int k = 0; k <= EXPECT_LEN; k++) {
            for (int i = 0; i <= span; i++) {
                dp[k][i] = INF;
                prev[k][i] = -1;
            }
        }
        dp[0][0] = 0;
        for (int k = 1; k <= EXPECT_LEN; k++) {
            for (int end = k * minW; end <= span; end++) {
                if (end > span) {
                    break;
                }
                for (int bw = minW; bw <= maxW; bw++) {
                    int start = end - bw;
                    if (start < (k - 1) * minW) {
                        continue;
                    }
                    if (dp[k - 1][start] >= INF) {
                        continue;
                    }
                    float c = dp[k - 1][start] + cutCost[start == 0 ? 0 : start];
                    if (end == span) {
                        // 最后一段贴到墨迹右边界，不加切点成本
                        c = dp[k - 1][start];
                    }
                    if (c < dp[k][end]) {
                        dp[k][end] = c;
                        prev[k][end] = start;
                    }
                }
            }
        }

        if (dp[EXPECT_LEN][span] >= INF) {
            return null;
        }

        int[] cuts = new int[EXPECT_LEN + 1];
        int cur = span;
        for (int k = EXPECT_LEN; k >= 1; k--) {
            cuts[k] = cur;
            cur = prev[k][cur];
            if (cur < 0) {
                return null;
            }
            cuts[k - 1] = cur;
        }

        List<int[]> out = new ArrayList<int[]>();
        for (int k = 0; k < EXPECT_LEN; k++) {
            int sx = x0 + cuts[k];
            int ex = x0 + cuts[k + 1] - 1;
            // 每段再按实际墨迹收紧上下边界
            int sy = h;
            int ey = -1;
            for (int y = 0; y < h; y++) {
                for (int x = sx; x <= ex && x < w; x++) {
                    if (mask[y * w + x]) {
                        if (y < sy) {
                            sy = y;
                        }
                        if (y > ey) {
                            ey = y;
                        }
                    }
                }
            }
            if (ey < 0) {
                sy = ink[1];
                ey = ink[3];
            }
            out.add(new int[]{sx, sy, ex, ey});
        }
        return out;
    }

    /** 把包围盒里的墨迹缩放到 NORM×NORM，返回 0~1 的特征向量（4x4 抗锯齿采样）。 */
    static float[] feature(boolean[] mask, int w, int h, int[] box) {
        int bw = box[2] - box[0] + 1;
        int bh = box[3] - box[1] + 1;
        if (bw <= 0 || bh <= 0) {
            return null;
        }
        float[] f = new float[NORM * NORM];
        for (int ny = 0; ny < NORM; ny++) {
            for (int nx = 0; nx < NORM; nx++) {
                // 目标像素对应的源区域
                double sx0 = box[0] + (double) nx * bw / NORM;
                double sx1 = box[0] + (double) (nx + 1) * bw / NORM;
                double sy0 = box[1] + (double) ny * bh / NORM;
                double sy1 = box[1] + (double) (ny + 1) * bh / NORM;
                int xa = (int) Math.floor(sx0);
                int xb = Math.min(w - 1, (int) Math.ceil(sx1) - 1);
                int ya = (int) Math.floor(sy0);
                int yb = Math.min(h - 1, (int) Math.ceil(sy1) - 1);
                if (xb < xa) {
                    xb = xa;
                }
                if (yb < ya) {
                    yb = ya;
                }
                int ink = 0;
                int total = 0;
                for (int y = Math.max(0, ya); y <= Math.min(h - 1, yb + 1); y++) {
                    for (int x = Math.max(0, xa); x <= Math.min(w - 1, xb + 1); x++) {
                        total++;
                        if (mask[y * w + x]) {
                            ink++;
                        }
                    }
                }
                f[ny * NORM + nx] = total == 0 ? 0f : (float) ink / total;
            }
        }
        return f;
    }

    /** 余弦相似度（带轻微模糊，容忍 1 像素偏移）。 */
    static float similarity(float[] a, float[] b) {
        double dot = 0;
        double na = 0;
        double nb = 0;
        for (int y = 0; y < NORM; y++) {
            for (int x = 0; x < NORM; x++) {
                float va = blur(a, x, y);
                float vb = blur(b, x, y);
                dot += va * vb;
                na += va * va;
                nb += vb * vb;
            }
        }
        if (na <= 0 || nb <= 0) {
            return 0f;
        }
        return (float) (dot / Math.sqrt(na * nb));
    }

    private static float blur(float[] f, int x, int y) {
        float sum = f[y * NORM + x] * 4;
        float wsum = 4;
        if (x > 0) {
            sum += f[y * NORM + x - 1];
            wsum += 1;
        }
        if (x < NORM - 1) {
            sum += f[y * NORM + x + 1];
            wsum += 1;
        }
        if (y > 0) {
            sum += f[(y - 1) * NORM + x];
            wsum += 1;
        }
        if (y < NORM - 1) {
            sum += f[(y + 1) * NORM + x];
            wsum += 1;
        }
        return sum / wsum;
    }
}
