package cn.sxufe.igolib;

import android.content.Context;
import android.graphics.Bitmap;

/** 验证码识别入口：先 ddddocr（ONNX），不行再用本机模板匹配兜底。 */
final class Ocr {

    private Ocr() {
    }

    static String recognize(Context ctx, String base64, StringBuilder dbg) {
        Bitmap bmp = Captcha.decode(base64);
        if (bmp == null) {
            if (dbg != null) {
                dbg.append("图片解码失败");
            }
            return null;
        }
        int w = bmp.getWidth();
        int h = bmp.getHeight();

        // 1) ddddocr（ONNX）
        try {
            if (DdddOcr.load(ctx)) {
                String s = DdddOcr.recognize(bmp);
                if (dbg != null) {
                    dbg.append("ddddocr=").append(s == null ? "null" : s);
                }
                if (s != null && s.length() == Captcha.EXPECT_LEN) {
                    bmp.recycle();
                    return s;
                }
            } else if (dbg != null) {
                dbg.append("ddddocr 加载失败：").append(DdddOcr.lastError());
            }
        } catch (Throwable t) {
            if (dbg != null) {
                dbg.append("ddddocr 异常：").append(t);
            }
        }

        // 2) 模板匹配兜底
        try {
            int[] argb = new int[w * h];
            bmp.getPixels(argb, 0, w, 0, 0, w, h);
            bmp.recycle();
            Captcha.Result r = Captcha.recognize(argb, w, h);
            if (dbg != null) {
                dbg.append("；模板=").append(r == null ? "null" : r.text)
                        .append("(").append(r == null ? "0" : String.format(java.util.Locale.US, "%.2f", r.confidence)).append(")");
            }
            if (r != null && r.text != null && r.text.length() == Captcha.EXPECT_LEN) {
                return r.text;
            }
        } catch (Throwable t) {
            if (dbg != null) {
                dbg.append("；模板异常：").append(t);
            }
        }
        return null;
    }
}
