package cn.sxufe.igolib;

import android.content.Context;
import android.graphics.Bitmap;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.FloatBuffer;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

/**
 * 开源验证码识别 ddddocr 的本机推理（ONNX Runtime Mobile + common_old.onnx）。
 *
 * 模型 IO（与 Python 版 ddddocr 完全一致）：
 *   输入  [1, 1, 64, W]  float，灰度 /255，高度固定 64，宽度按比例
 *   输出  [1, T]         float，已经是字符索引（模型内部做了 argmax）
 * 解码：CTC 贪心（跳过连续重复、跳过 0=blank）→ 索引查字符集 → 只保留 0-9A-Za-z
 */
final class DdddOcr {

    private DdddOcr() {
    }

    private static final Object LOCK = new Object();
    private static OrtEnvironment env;
    private static OrtSession session;
    private static String inputName;
    private static HashMap<Integer, Character> charset;
    private static String lastError = "";

    static String lastError() {
        return lastError;
    }

    static synchronized boolean isReady() {
        return session != null;
    }

    static boolean load(Context c) {
        synchronized (LOCK) {
            if (session != null) {
                return true;
            }
            try {
                if (charset == null) {
                    HashMap<Integer, Character> map = new HashMap<Integer, Character>();
                    String txt = readAsset(c, "dddd_charset.txt");
                    for (String line : txt.split("\n")) {
                        int tab = line.indexOf('\t');
                        if (tab > 0 && line.length() > tab + 1) {
                            map.put(Integer.parseInt(line.substring(0, tab).trim()), line.charAt(tab + 1));
                        }
                    }
                    charset = map;
                }
                byte[] model = readAssetBytes(c, "ddddocr.onnx");
                env = OrtEnvironment.getEnvironment();
                session = env.createSession(model, new OrtSession.SessionOptions());
                inputName = session.getInputNames().iterator().next();
                return true;
            } catch (Throwable t) {
                lastError = t.toString();
                session = null;
                return false;
            }
        }
    }

    private static String readAsset(Context c, String name) throws Exception {
        return new String(readAssetBytes(c, name), "UTF-8");
    }

    private static byte[] readAssetBytes(Context c, String name) throws Exception {
        InputStream in = c.getAssets().open(name);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally {
            in.close();
        }
    }

    /** 识别；返回 0-9A-Za-z 组成的字符串（长度不定，调用方自己判断是不是 4 位）。 */
    static String recognize(Bitmap bmp) {
        if (bmp == null) {
            return null;
        }
        int w = bmp.getWidth();
        int h = bmp.getHeight();

        // 与 ddddocr Python 版一致：先把图片缩放到高 64（等比），再取灰度、/255
        try {
            int nw = Math.max(8, Math.round(w * 64f / h));
            Bitmap scaled = Bitmap.createScaledBitmap(bmp, nw, 64, true);
            int[] px = new int[nw * 64];
            scaled.getPixels(px, 0, nw, 0, 0, nw, 64);
            if (scaled != bmp) {
                scaled.recycle();
            }
            float[] g = new float[nw * 64];
            for (int i = 0; i < px.length; i++) {
                int p = px[i];
                int a = (p >>> 24) & 0xFF;
                if (a < 32) {
                    g[i] = 0f;
                    continue;
                }
                g[i] = (0.299f * ((p >> 16) & 0xFF) + 0.587f * ((p >> 8) & 0xFF) + 0.114f * (p & 0xFF)) / 255f;
            }
            return infer(g, nw, 64);
        } catch (Throwable t) {
            lastError = t.toString();
            return null;
        }
    }

    /** 灰度图 -> 缩放到高 64 -> 送模型 -> CTC 解码。 */
    private static String infer(float[] gray, int w, int h) {
        synchronized (LOCK) {
            if (session == null) {
                return null;
            }
            try {
                int nh = 64;
                int nw = Math.max(8, Math.round(w * 64f / h));
                float[] in = resizeGray(gray, w, h, nw, nh);

                OnnxTensor tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(in), new long[]{1, 1, nh, nw});
                OrtSession.Result res = session.run(Collections.singletonMap(inputName, tensor));
                OnnxValue v = res.get(0);
                Object o = v.getValue();

                StringBuilder sb = new StringBuilder();
                int prev = -1;
                if (o instanceof float[][][]) {
                    float[][][] out = (float[][][]) o;
                    for (int t = 0; t < out.length; t++) {
                        int best = argmax(out[t][0]);
                        if (best != prev && best != 0) {
                            Character ch = charset.get(best);
                            if (ch != null) {
                                sb.append(ch.charValue());
                            }
                        }
                        prev = best;
                    }
                } else if (o instanceof float[][]) {
                    float[][] out = (float[][]) o;
                    for (int t = 0; t < out.length; t++) {
                        int best = argmax(out[t]);
                        if (best != prev && best != 0) {
                            Character ch = charset.get(best);
                            if (ch != null) {
                                sb.append(ch.charValue());
                            }
                        }
                        prev = best;
                    }
                }
                res.close();
                tensor.close();
                return sb.toString();
            } catch (Throwable t) {
                lastError = t.toString();
                return null;
            }
        }
    }

    private static int argmax(float[] row) {
        int best = 0;
        float bv = row.length > 0 ? row[0] : 0f;
        for (int c = 1; c < row.length; c++) {
            if (row[c] > bv) {
                bv = row[c];
                best = c;
            }
        }
        return best;
    }

    /** 双线性缩放灰度图。 */
    private static float[] resizeGray(float[] src, int w, int h, int nw, int nh) {
        float[] out = new float[nw * nh];
        for (int y = 0; y < nh; y++) {
            float sy = (y + 0.5f) * h / nh - 0.5f;
            int y0 = (int) Math.floor(sy);
            float fy = sy - y0;
            int y1 = y0 + 1;
            if (y0 < 0) {
                y0 = 0;
            }
            if (y1 >= h) {
                y1 = h - 1;
            }
            if (y0 >= h) {
                y0 = h - 1;
            }
            for (int x = 0; x < nw; x++) {
                float sx = (x + 0.5f) * w / nw - 0.5f;
                int x0 = (int) Math.floor(sx);
                float fx = sx - x0;
                int x1 = x0 + 1;
                if (x0 < 0) {
                    x0 = 0;
                }
                if (x1 >= w) {
                    x1 = w - 1;
                }
                if (x0 >= w) {
                    x0 = w - 1;
                }
                float v00 = src[y0 * w + x0];
                float v01 = src[y0 * w + x1];
                float v10 = src[y1 * w + x0];
                float v11 = src[y1 * w + x1];
                float top = v00 + (v01 - v00) * fx;
                float bot = v10 + (v11 - v10) * fx;
                out[y * nw + x] = top + (bot - top) * fy;
            }
        }
        return out;
    }
}
