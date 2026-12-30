package cn.sxufe.igolib;

import android.Manifest;
import android.app.Activity;
import android.view.MenuItem;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.TypefaceSpan;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.Switch;
import androidx.appcompat.app.AppCompatActivity;
import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.bottomnavigation.BottomNavigationView;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.switchmaterial.SwitchMaterial;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 我去图书馆 · 定时预约（当日）。 */
public class MainActivity extends AppCompatActivity {

    private static final int REQ_NOTIF = 41;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final List<Api.Lib> libs = new ArrayList<Api.Lib>();
    private final List<Api.Seat> seats = new ArrayList<Api.Seat>();

    private TextView cookieStatus;
    private TextView venueText;
    private TextView seatText;
    private TextView statusText;
    private TextView logText;
    private TextView titleBarStatus;

    private EditText linkInput;
    private EditText timeInput;
    private EditText intervalInput;
    private EditText roundsInput;
    private EditText preheatInput;
    private EditText autoTriesInput;

    private SwitchMaterial keepScreen;
    private SwitchMaterial leakBox;
    private SwitchMaterial waitOpenBox;
    private SwitchMaterial scheduleBox;
    private SwitchMaterial captchaBox;
    private SwitchMaterial prefetchTodayBox;
    private SwitchMaterial prefetchTomorrowBox;
    private SwitchMaterial keepCookieBox;
    private SwitchMaterial keepCookieTomoBox;
    private boolean suppressKeepCookieEvent = false;

    // 分段选择（今日/明日、常规/快速）
    private boolean segTomorrow = false;
    private boolean segFast = true;
    private MaterialButton segTodayBtn;
    private MaterialButton segTomorrowBtn;
    private MaterialButton segNormalBtn;
    private MaterialButton segFastBtn;

    // 三页 + 底部导航
    private ScrollView scrollReserve;
    private ScrollView scrollSettings;
    private ScrollView scrollLog;
    private ScrollView scrollGuide;
    private LinearLayout pageReserve;
    private LinearLayout pageSettings;
    private LinearLayout pageLog;
    private LinearLayout pageGuide;

    private String lastLogText = "";
    private long shownCaptchaGen = -1;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshStatus();
        }
    };
    private boolean receiverOn = false;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            ui.postDelayed(this, 500L);
        }
    };

    // ------------------------------------------------------------------ 生命周期

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();

        timeInput.setText(Store.timeText(this));
        intervalInput.setText(String.valueOf(Store.intervalMs(this)));
        roundsInput.setText(String.valueOf(Store.maxRounds(this)));
        preheatInput.setText(String.valueOf(Store.preheatSec(this)));
        keepScreen.setChecked(Store.keepScreenOn(this));
        segTomorrow = Store.tomorrow(this);
        segFast = Store.fastMode(this);
        paintSegments();
        leakBox.setChecked(Store.leak(this));
        waitOpenBox.setChecked(Store.waitOpen(this));
        scheduleBox.setChecked(Store.scheduled(this));
        captchaBox.setChecked(Store.autoCaptcha(this));
        autoTriesInput.setText(String.valueOf(Store.autoCaptchaTries(this)));
        prefetchTodayBox.setChecked(Store.prefetchCaptchaToday(this));
        prefetchTomorrowBox.setChecked(Store.prefetchCaptchaTomorrow(this));
        keepCookieBox.setChecked(Store.keepCookie(this));
        keepCookieBox.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, final boolean isChecked) {
                if (suppressKeepCookieEvent) {
                    return;
                }
                if (!isChecked) {
                    Store.setKeepCookie(MainActivity.this, false, 15);
                    startService(new Intent(MainActivity.this, KeepCookieService.class)
                            .setAction(KeepCookieService.ACTION_STOP));
                    ReserveService.addLog("已关闭 Cookie 保活服务");
                    toast("后台维持Cookie服务已关闭");
                    return;
                }
                // 原版：开启前先确认 Cookie 有效
                final String cookie = Store.cookie(MainActivity.this);
                if (cookie.length() == 0) {
                    revertKeepCookieSwitch();
                    toast("Cookie无效，请先登录");
                    return;
                }
                io.execute(new Runnable() {
                    @Override
                    public void run() {
                        boolean ok = false;
                        String err = "";
                        try {
                            Api.keepAliveProbe(cookie);
                            ok = true;
                        } catch (Exception e) {
                            err = e.getMessage();
                        }
                        if (ok) {
                            Store.setKeepCookie(MainActivity.this, true, 15);
                            startForegroundService(new Intent(MainActivity.this, KeepCookieService.class));
                            ReserveService.addLog("后台维持Cookie服务已开启");
                            toastUi("后台维持Cookie服务已开启");
                        } else {
                            revertKeepCookieSwitch();
                            ReserveService.addLog("开启保活失败：" + err);
                            toastUi("Cookie无效，请先登录");
                        }
                    }
                });
            }
        });
        keepCookieTomoBox.setChecked(Store.autoKeepCookieForTomo(this));
        keepCookieTomoBox.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                Store.setAutoKeepCookieForTomo(MainActivity.this, isChecked);
            }
        });

        updateVenueText();
        updateSeatText();
        updateCookieStatus();
        refreshStatus();
        selectTab(0);

        askNotificationPermissionOnce();
        ensureAlarmPermHint();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!receiverOn) {
            IntentFilter f = new IntentFilter(ReserveService.STATE_ACTION);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(receiver, f);
            }
            receiverOn = true;
        }
        ui.post(ticker);
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(ticker);
        if (receiverOn) {
            try {
                unregisterReceiver(receiver);
            } catch (Exception ignored) {
            }
            receiverOn = false;
        }
        super.onPause();
    }

    // ------------------------------------------------------------------ 界面（Material Components 1.6 控件）

    private static final int C_BG = 0xFFF7F8FC;
    private static final int C_PRIMARY = 0xFF0B57D0;
    private static final int C_ON_PRIMARY = 0xFFFFFFFF;
    private static final int C_TEXT = 0xFF1D1B20;
    private static final int C_TEXT2 = 0xFF5F6368;
    private static final int C_OUTLINE = 0xFFE3E5EC;
    private static final int C_SUCCESS = 0xFF146C2E;

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    private TextView tv(String text, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) {
            t.setTypeface(null, Typeface.BOLD);
        }
        return t;
    }

    private GradientDrawable roundBg(int color, int radius, int strokeColor) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius);
        if (strokeColor != 0) {
            g.setStroke(dp(1), strokeColor);
        }
        return g;
    }

    private EditText edit(String hint, int inputType) {
        TextInputEditText e = new TextInputEditText(this);
        e.setHint(hint);
        e.setInputType(inputType);
        e.setSingleLine(true);
        e.setTextSize(15f);
        e.setTextColor(C_TEXT);
        e.setHintTextColor(0xFF8A8F98);
        return e;
    }

    /** TextInputLayout + TextInputEditText，返回里面的 EditText。 */
    private EditText field(LinearLayout parent, String hint, int inputType) {
        TextInputLayout til = new TextInputLayout(this);
        til.setHint(hint);
        til.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
        til.setBoxCornerRadii(dp(10), dp(10), dp(10), dp(10));
        TextInputEditText e = new TextInputEditText(this);
        e.setInputType(inputType);
        e.setSingleLine(true);
        e.setTextSize(15f);
        e.setTextColor(C_TEXT);
        e.setHintTextColor(0xFF8A8F98);
        til.addView(e);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.setMargins(0, dp(8), 0, 0);
        til.setLayoutParams(p);
        parent.addView(til);
        return e;
    }

    /** MaterialCardView，返回里面的内容容器。 */
    private LinearLayout card(LinearLayout page, String title, String subtitle) {
        MaterialCardView card = new MaterialCardView(this);
        card.setRadius(dp(20));
        card.setCardElevation(dp(1));
        card.setStrokeWidth(dp(1));
        card.setStrokeColor(C_OUTLINE);
        card.setCardBackgroundColor(0xFFFFFFFF);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.setMargins(dp(12), dp(10), dp(12), 0);
        card.setLayoutParams(p);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(12), dp(16), dp(14));
        if (title != null) {
            box.addView(tv(title, 13f, C_TEXT2, false));
        }
        if (subtitle != null) {
            TextView s = tv(subtitle, 12f, C_TEXT2, false);
            s.setPadding(0, dp(2), 0, 0);
            box.addView(s);
        }
        card.addView(box);
        page.addView(card);
        return box;
    }

    private MaterialButton filled(String text, View.OnClickListener l) {
        MaterialButton b = new MaterialButton(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(16f);
        b.setOnClickListener(l);
        return b;
    }

    private MaterialButton outlined(String text, View.OnClickListener l) {
        MaterialButton b = new MaterialButton(this, null, R.attr.materialButtonOutlinedStyle);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(14f);
        b.setOnClickListener(l);
        return b;
    }

    private MaterialButton textBtn(String text, View.OnClickListener l) {
        MaterialButton b = new MaterialButton(this, null, R.attr.borderlessButtonStyle);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(14f);
        b.setOnClickListener(l);
        return b;
    }

    private SwitchMaterial switchRow(LinearLayout box, String title, String desc) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, 0);
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        texts.addView(tv(title, 15f, C_TEXT, false));
        if (desc != null) {
            TextView d = tv(desc, 12f, C_TEXT2, false);
            d.setPadding(0, dp(2), 0, 0);
            texts.addView(d);
        }
        row.addView(texts);
        SwitchMaterial sw = new SwitchMaterial(this);
        row.addView(sw);
        box.addView(row);
        return sw;
    }

    private LinearLayout segContainer() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.setMargins(0, dp(8), 0, 0);
        box.setLayoutParams(p);
        return box;
    }

    private MaterialButton segButton(String label, View.OnClickListener l) {
        MaterialButton b = new MaterialButton(this, null, R.attr.materialButtonOutlinedStyle);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(14f);
        b.setCheckable(false);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(3), 0, dp(3), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private void paintSeg(MaterialButton b, boolean selected) {
        if (b == null) {
            return;
        }
        if (selected) {
            b.setBackgroundTintList(ColorStateList.valueOf(C_PRIMARY));
            b.setTextColor(C_ON_PRIMARY);
        } else {
            b.setBackgroundTintList(ColorStateList.valueOf(0xFFFFFFFF));
            b.setTextColor(C_TEXT);
        }
    }

    private void paintSegments() {
        paintSeg(segTodayBtn, !segTomorrow);
        paintSeg(segTomorrowBtn, segTomorrow);
        paintSeg(segNormalBtn, !segFast);
        paintSeg(segFastBtn, segFast);
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);

        // 顶栏
        MaterialToolbar toolbar = new MaterialToolbar(this);
        toolbar.setTitle("SCLib-Jin");
        toolbar.setSubtitle("我去图书馆 · 定时抢座");
        toolbar.setTitleTextColor(C_TEXT);
        toolbar.setSubtitleTextColor(C_TEXT2);
        toolbar.setBackgroundColor(C_BG);
        toolbar.setPadding(dp(6), dp(10), dp(6), 0);
        titleBarStatus = tv("未登录", 12f, C_TEXT2, true);
        titleBarStatus.setPadding(dp(12), dp(5), dp(12), dp(5));
        titleBarStatus.setBackground(roundBg(0xFFE8E9F0, dp(999), 0));
        MaterialToolbar.LayoutParams tlp = new MaterialToolbar.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        tlp.rightMargin = dp(12);
        toolbar.addView(titleBarStatus, tlp);
        root.addView(toolbar);

        // 页面容器
        FrameLayout container = new FrameLayout(this);
        container.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(container);

        scrollReserve = new ScrollView(this);
        pageReserve = new LinearLayout(this);
        pageReserve.setOrientation(LinearLayout.VERTICAL);
        pageReserve.setPadding(0, 0, 0, dp(16));
        scrollReserve.addView(pageReserve);
        container.addView(scrollReserve);

        scrollSettings = new ScrollView(this);
        pageSettings = new LinearLayout(this);
        pageSettings.setOrientation(LinearLayout.VERTICAL);
        pageSettings.setPadding(0, 0, 0, dp(16));
        scrollSettings.addView(pageSettings);
        container.addView(scrollSettings);

        scrollLog = new ScrollView(this);
        pageLog = new LinearLayout(this);
        pageLog.setOrientation(LinearLayout.VERTICAL);
        pageLog.setPadding(0, 0, 0, dp(16));
        scrollLog.addView(pageLog);
        container.addView(scrollLog);

        scrollGuide = new ScrollView(this);
        pageGuide = new LinearLayout(this);
        pageGuide.setOrientation(LinearLayout.VERTICAL);
        pageGuide.setPadding(0, 0, 0, dp(16));
        scrollGuide.addView(pageGuide);
        container.addView(scrollGuide);

        // 底部导航（MDC BottomNavigationView）
        BottomNavigationView nav = new BottomNavigationView(this);
        nav.inflateMenu(R.menu.bottom_nav);
        nav.setOnItemSelectedListener(new BottomNavigationView.OnItemSelectedListener() {
            @Override
            public boolean onNavigationItemSelected(MenuItem item) {
                int id = item.getItemId();
                if (id == R.id.nav_reserve) {
                    selectTab(0);
                } else if (id == R.id.nav_settings) {
                    selectTab(1);
                } else if (id == R.id.nav_log) {
                    selectTab(2);
                } else if (id == R.id.nav_guide) {
                    selectTab(3);
                }
                return true;
            }
        });
        root.addView(nav);

        setContentView(root);

        buildReservePage();
        buildSettingsPage();
        buildLogPage();
        buildGuidePage();
    }

    private void selectTab(int idx) {
        scrollReserve.setVisibility(idx == 0 ? View.VISIBLE : View.GONE);
        scrollSettings.setVisibility(idx == 1 ? View.VISIBLE : View.GONE);
        scrollLog.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);
        scrollGuide.setVisibility(idx == 3 ? View.VISIBLE : View.GONE);
    }

    // ---------------- 页面 1：预约 ----------------

    private void buildReservePage() {
        LinearLayout st = card(pageReserve, "当前状态", null);
        statusText = tv("状态：空闲", 14.5f, C_TEXT, true);
        statusText.setPadding(0, dp(6), 0, dp(2));
        st.addView(statusText);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(textBtn("刷新", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doCheckSession();
            }
        }));
        row.addView(textBtn("退座", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doCancelReservation();
            }
        }));
        st.addView(row);

        LinearLayout goal = card(pageReserve, "预约目标", null);
        LinearLayout segTarget = segContainer();
        segTodayBtn = segButton("今日预约", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                segTomorrow = false;
                paintSegments();
            }
        });
        segTomorrowBtn = segButton("明日预约", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                segTomorrow = true;
                paintSegments();
            }
        });
        segTarget.addView(segTodayBtn);
        segTarget.addView(segTomorrowBtn);
        goal.addView(segTarget);

        TextView modeLabel = tv("执行模式", 13f, C_TEXT2, false);
        modeLabel.setPadding(0, dp(12), 0, 0);
        goal.addView(modeLabel);
        LinearLayout segMode = segContainer();
        segNormalBtn = segButton("常规模式", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                segFast = false;
                paintSegments();
            }
        });
        segFastBtn = segButton("快速模式", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                segFast = true;
                paintSegments();
            }
        });
        segMode.addView(segNormalBtn);
        segMode.addView(segFastBtn);
        goal.addView(segMode);
        TextView hint = tv("常规 = 每轮先查座位表，有空位才约；快速 = 直接对目标座位连续提交", 12f, C_TEXT2, false);
        hint.setPadding(0, dp(8), 0, 0);
        goal.addView(hint);

        LinearLayout seat = card(pageReserve, "目标座位", null);
        seatText = tv("未选择", 15f, C_TEXT, false);
        seatText.setPadding(0, dp(4), 0, dp(6));
        seat.addView(seatText);
        seat.addView(outlined("选择座位", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doLoadSeats();
            }
        }));

        LinearLayout timeBox = card(pageReserve, "定时", null);
        scheduleBox = switchRow(timeBox, "定时开始", "不勾选则点按钮立刻执行");
        timeInput = field(timeBox, "触发时间 HH:mm:ss", InputType.TYPE_CLASS_TEXT);

        LinearLayout opt = card(pageReserve, "高级选项", null);
        leakBox = switchRow(opt, "捡漏其他空座", "常规模式下目标座位全满时约任意空座");
        waitOpenBox = switchRow(opt, "场馆未开放继续等待", "遇到“未开放/不在预约时间”不结束任务");
        captchaBox = switchRow(opt, "自动识别验证码", "本机 ddddocr 识别，失败会弹窗让你输入");

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.VERTICAL);
        actions.setPadding(dp(12), dp(16), dp(12), dp(4));
        actions.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        actions.addView(filled("开始预约", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doStart(false);
            }
        }));
        LinearLayout sub = new LinearLayout(this);
        sub.setOrientation(LinearLayout.HORIZONTAL);
        sub.setPadding(0, dp(8), 0, 0);
        MaterialButton b1 = outlined("立即执行", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doStart(true);
            }
        });
        MaterialButton b2 = outlined("停止", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doStop();
            }
        });
        LinearLayout.LayoutParams h1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        h1.setMargins(0, 0, dp(8), 0);
        b1.setLayoutParams(h1);
        b2.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        sub.addView(b1);
        sub.addView(b2);
        actions.addView(sub);
        pageReserve.addView(actions);
    }

    // ---------------- 页面 2：设置 ----------------

    private void buildSettingsPage() {
        LinearLayout login = card(pageSettings, "登录", "在微信里打开授权页后复制链接粘贴到下面；也可直接粘贴完整 Cookie");
        linkInput = field(login, "授权链接（含 code=）或 Cookie", InputType.TYPE_CLASS_TEXT);
        MaterialButton saveBtn = outlined("解析链接 / 保存 Cookie 并验证", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doLogin();
            }
        });
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sp.setMargins(0, dp(10), 0, 0);
        saveBtn.setLayoutParams(sp);
        login.addView(saveBtn);
        cookieStatus = tv("登录状态：未登录", 13f, C_TEXT2, false);
        cookieStatus.setPadding(0, dp(8), 0, 0);
        login.addView(cookieStatus);

        LinearLayout venue = card(pageSettings, "场馆", null);
        venueText = tv("未选择", 15f, C_TEXT, false);
        venueText.setPadding(0, dp(4), 0, dp(6));
        venue.addView(venueText);
        venue.addView(outlined("加载场馆列表", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doLoadLibs();
            }
        }));

        LinearLayout params = card(pageSettings, "参数", null);
        intervalInput = field(params, "请求间隔（毫秒，建议 200~500）", InputType.TYPE_CLASS_NUMBER);
        roundsInput = field(params, "最多轮数（0 = 一直重试）", InputType.TYPE_CLASS_NUMBER);
        preheatInput = field(params, "提前预热秒数", InputType.TYPE_CLASS_NUMBER);

        LinearLayout bg = card(pageSettings, "后台", null);
        keepScreen = switchRow(bg, "屏幕常亮", "任务运行时保持屏幕常亮");
        keepCookieBox = switchRow(bg, "维持 Cookie 有效", "后台每 5~30 秒随机发一次 index 请求，失效时通知并停止（同原版）");
        keepCookieTomoBox = switchRow(bg, "明日预约自动保活", "启动明日预约任务时自动开启 Cookie 保活（同原版 autoKeepCookieForTomo）");
        MaterialButton autoBtn = outlined("打开「自启动 / 后台运行」设置", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doAutoStartSettings();
            }
        });
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ap.setMargins(0, dp(8), 0, 0);
        autoBtn.setLayoutParams(ap);
        bg.addView(autoBtn);
        bg.addView(tv("建议在系统设置里允许：自启动、后台活动、锁定后台（最近任务里下拉加锁）、电池无限制。", 12f, C_TEXT2, false));
        MaterialButton batBtn = outlined("关闭电池优化（强烈建议）", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doBattery();
            }
        });
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.setMargins(0, dp(10), 0, 0);
        batBtn.setLayoutParams(bp);
        bg.addView(batBtn);

        LinearLayout diag = card(pageSettings, "验证码", null);
        autoTriesInput = field(diag, "自动识别次数（连续失败达到后改手动输入，默认 10）", InputType.TYPE_CLASS_NUMBER);
        prefetchTodayBox = switchRow(diag, "今日预约预先获取验证码",
                "先获取并识别一次验证码，再去选座；若确定今日预约需要验证码建议开启，可节省约 1000ms；不需要验证码无需开启");
        prefetchTomorrowBox = switchRow(diag, "明日预约预先获取验证码",
                "先获取并识别一次验证码，再去选座；若确定明日预约需要验证码建议开启，可节省约 1000ms；不需要验证码无需开启");
        diag.addView(tv("诊断", 13f, C_TEXT2, false));
        MaterialButton t1 = outlined("验证码识别自测", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doCaptchaTest();
            }
        });
        LinearLayout.LayoutParams dp1 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dp1.setMargins(0, dp(8), 0, 0);
        t1.setLayoutParams(dp1);
        diag.addView(t1);
        MaterialButton t2 = outlined("试一次带验证码的提交（看服务器原话）", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doCaptchaSubmitTest();
            }
        });
        LinearLayout.LayoutParams dp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dp2.setMargins(0, dp(8), 0, 0);
        t2.setLayoutParams(dp2);
        diag.addView(t2);
    }

    // ---------------- 页面 3：日志 ----------------

    private void buildLogPage() {
        LinearLayout box = card(pageLog, "运行日志", null);
        logText = new TextView(this);
        logText.setTextSize(11.5f);
        logText.setTypeface(Typeface.MONOSPACE);
        logText.setTextColor(C_TEXT);
        logText.setTextIsSelectable(true);
        logText.setPadding(0, dp(8), 0, dp(8));
        box.addView(logText);
        box.addView(outlined("清空日志", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ReserveService.clearLogs();
                lastLogText = "";
                refreshStatus();
            }
        }));
    }

    // ---------------- 页面 4：指南 ----------------

    private void copyText(String label, String value) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText(label, value));
            }
            toast("已复制：" + value);
        } catch (Exception e) {
            toast("复制失败：" + e.getMessage());
        }
    }

    /** 正文段落：{{...}} 里是等宽高亮的行内代码。 */
    private TextView guidePara(String raw) {
        SpannableStringBuilder sb = new SpannableStringBuilder();
        int i = 0;
        while (i < raw.length()) {
            int s = raw.indexOf("{{", i);
            if (s < 0) {
                sb.append(raw.substring(i));
                break;
            }
            sb.append(raw.substring(i, s));
            int e = raw.indexOf("}}", s);
            if (e < 0) {
                sb.append(raw.substring(s));
                break;
            }
            String code = raw.substring(s + 2, e);
            int start = sb.length();
            sb.append(code);
            sb.setSpan(new TypefaceSpan("monospace"), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new BackgroundColorSpan(0x140B57D0), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            i = e + 2;
        }
        TextView v = tv("", 15f, C_TEXT, false);
        v.setText(sb);
        v.setLineSpacing(dp(3), 1f);
        v.setPadding(0, dp(8), 0, dp(2));
        return v;
    }

    /** 灰底等宽代码块 + 复制按钮。 */
    private void addCodeBlock(LinearLayout box, String code, String btnLabel) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(roundBg(0xFFF1F3F8, dp(12), 0));
        row.setPadding(dp(14), dp(8), dp(4), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(8), 0, dp(6));
        row.setLayoutParams(lp);
        TextView t = tv(code, 14f, C_TEXT, false);
        t.setTypeface(Typeface.MONOSPACE);
        t.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(t);
        row.addView(textBtn(btnLabel, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyText("code", code);
            }
        }));
        box.addView(row);
    }

    /** 带圆圈序号的步骤项。 */
    private void addNumItem(LinearLayout box, String num, String raw) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(6), 0, 0);
        TextView n = tv(num, 13f, C_PRIMARY, true);
        n.setGravity(Gravity.CENTER);
        n.setMinWidth(dp(26));
        n.setMinHeight(dp(26));
        n.setBackground(roundBg(0xFFE8F0FE, dp(999), 0));
        row.addView(n);
        TextView body = guidePara(raw);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        p.setMargins(dp(10), 0, 0, 0);
        body.setLayoutParams(p);
        row.addView(body);
        box.addView(row);
    }

    /** 两列小卡片：Authorization / wechatSESS_ID */
    private void addGuideChips(LinearLayout box) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(10), 0, dp(2));
        row.addView(guideChip("Authorization", "认证信息"));
        row.addView(guideChip("wechatSESS_ID", "会话信息"));
        box.addView(row);
    }

    private LinearLayout guideChip(String name, String desc) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(roundBg(0xFFF7F8FC, dp(12), C_OUTLINE));
        box.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(2), 0, dp(2), 0);
        box.setLayoutParams(lp);
        TextView a = tv(name, 13.5f, C_TEXT, true);
        a.setTypeface(Typeface.MONOSPACE);
        box.addView(a);
        box.addView(tv(desc, 12f, C_TEXT2, false));
        return box;
    }

    private void buildGuidePage() {
        // 顶部说明
        LinearLayout head = card(pageGuide, "抓包获取登录信息（步骤 4 / 5）", null);
        head.addView(guidePara("下面两步来自使用指南：先在 ProxyPin 里确认抓到的是登录后的请求，再复制请求头里的完整 Cookie，然后回到「设置 → 登录」粘贴。"));
        MaterialButton toSettings = outlined("去「设置 → 登录」粘贴", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                selectTab(1);
            }
        });
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.setMargins(0, dp(8), 0, 0);
        toSettings.setLayoutParams(bp);
        head.addView(toSettings);

        // ---- 04 ----
        LinearLayout c04 = card(pageGuide, "04 · 这是最重要的检查", null);
        TextView t04 = tv("确认抓到的是登录后的请求", 20f, C_TEXT, true);
        t04.setPadding(0, dp(4), 0, dp(2));
        c04.addView(t04);
        c04.addView(guidePara("在 ProxyPin 切到“域名列表”，找到下面这个域名，也可以用搜索查找："));
        addCodeBlock(c04, "wechat.v2.traceint.com", "复制域名");
        addNumItem(c04, "1", "点进这个域名的请求列表，找一条方法为 {{POST}}、路径为 {{/index.php/graphql/}} 的记录。它应当产生于刚才首页正常打开之后。");
        addNumItem(c04, "2", "打开详情，查看 请求 → 请求头。有些界面显示英文 {{Request / Headers}}。");
        addNumItem(c04, "3", "找到 {{Cookie}} 这一项，确认同一项里面同时有 {{Authorization}} 和 {{wechatSESS_ID}}，而且它们后面都有完整内容。");
        addGuideChips(c04);

        // ---- 05 ----
        LinearLayout c05 = card(pageGuide, "05 · 推荐方法 · 复制 Cookie", null);
        TextView t05 = tv("复制请求头中的完整 Cookie", 20f, C_TEXT, true);
        t05.setPadding(0, dp(4), 0, dp(2));
        c05.addView(t05);
        addNumItem(c05, "1", "留在刚才 {{POST}} 请求的 {{Request / 请求}} 页签，找到请求头中的 {{Cookie}} 这一项。");
        addNumItem(c05, "2", "长按 {{Cookie}} 右侧的值，选择“复制值”。它会复制这一项的完整内容。确认其中有完整的 {{Authorization}} 和 {{wechatSESS_ID}}；不要只点“复制”而只取到选中的几个字，也不要长按左侧的字段名。");
        addNumItem(c05, "3", "复制完成后，先回到 ProxyPin，按下方关闭抓包说明停止抓包，再打开 SCLib-Jin，按第 6 步粘贴。使用抓包兼容修复版且已安装正确的用户 CA 证书时，也可保持抓包，详见抓包与登录检测说明。请及时使用，本次登录信息会到期。");

        // 收尾
        LinearLayout tail = card(pageGuide, "下一步", null);
        tail.addView(guidePara("把复制的整段 Cookie 粘贴到「设置 → 登录」的输入框，点「解析链接 / 保存 Cookie 并验证」。"));
    }

    // ------------------------------------------------------------------ 界面刷新

    private void updateCookieStatus() {
        String cookie = Store.cookie(this);
        if (titleBarStatus != null) {
            boolean logged = cookie != null && cookie.length() > 0;
            titleBarStatus.setText(logged ? "已登录" : "未登录");
            titleBarStatus.setTextColor(logged ? C_SUCCESS : C_TEXT2);
            titleBarStatus.setBackground(roundBg(logged ? 0xFFD7F3DD : 0xFFE8E9F0, dp(999), 0));
        }
        if (cookie == null || cookie.length() == 0) {
            cookieStatus.setText("登录状态：未登录");
            return;
        }
        long exp = Api.cookieExpireAt(cookie);
        if (exp > 0) {
            long now = System.currentTimeMillis() / 1000L;
            long restHours = Math.max(0L, (exp - now) / 3600L);
            cookieStatus.setText("登录状态：已保存 Cookie，有效期至 " + ReserveService.fmtEpochSeconds(exp)
                    + "（约剩 " + restHours + " 小时）" + (exp <= now ? " —— 已过期，请重新获取" : ""));
        } else {
            cookieStatus.setText("登录状态：已保存 Cookie（未能解析出有效期）");
        }
    }

    private void updateVenueText() {
        int id = Store.libId(this);
        venueText.setText(id == 0 ? "当前场馆：未选择" : "当前场馆：" + Store.libName(this) + "（id " + id + "）");
    }

    private void updateSeatText() {
        List<String[]> s = Store.seats(this);
        if (s.isEmpty()) {
            seatText.setText("目标座位：未选择");
        } else {
            StringBuilder sb = new StringBuilder("目标座位：" + Store.seatsSummary(this) + "（" + s.size() + " 个）");
            seatText.setText(sb.toString());
        }
    }

    private void refreshStatus() {
        String log = ReserveService.logsText();
        if (!log.equals(lastLogText)) {
            lastLogText = log;
            logText.setText(log);
        }

        long now = System.currentTimeMillis();
        StringBuilder sb = new StringBuilder();
        if (ReserveService.running) {
            long at = ReserveService.triggerAt;
            if (now < at) {
                long rest = (at - now) / 1000L;
                sb.append("状态：等待触发（").append(ReserveService.phase).append("）  距触发 ")
                        .append(String.format("%02d:%02d:%02d", rest / 3600, (rest % 3600) / 60, rest % 60))
                        .append("  目标时间 ")
                        .append(formatAt(at));
            } else {
                sb.append("状态：执行中  ").append(ReserveService.phase)
                        .append("  已请求 ").append(ReserveService.requestCount).append(" 次");
            }
        } else {
            sb.append("状态：").append(ReserveService.phase.equals("空闲") ? "空闲" : ReserveService.phase);
            if (ReserveService.lastLine.length() > 0) {
                sb.append("  |  ").append(ReserveService.lastLine);
            }
        }
        statusText.setText(sb.toString());
        maybeShowCaptchaDialog();
    }

    /** 后台服务在等人工输入验证码时，把图片弹出来让人看 */
    private void maybeShowCaptchaDialog() {
        long gen = CaptchaBridge.generation();
        if (gen == 0 || gen == shownCaptchaGen) {
            return;
        }
        String img = CaptchaBridge.pendingImage();
        if (img.length() == 0) {
            return;
        }
        shownCaptchaGen = gen;
        if (CaptchaBridge.answered(gen)) {
            return;
        }
        showCaptchaInputDialog(gen, img);
    }

    private void showCaptchaInputDialog(final long gen, String imageBase64) {
        Bitmap bmp = Captcha.decode(imageBase64);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(16), dp(16), dp(16));
        if (bmp != null) {
            ImageView iv = new ImageView(this);
            iv.setImageBitmap(bmp);
            iv.setAdjustViewBounds(true);
            box.addView(iv);
        }
        TextView hint = new TextView(this);
        hint.setText("看清楚上面的字符，填入下面（提交后 60 秒内有效）");
        box.addView(hint);
        final EditText input = edit("验证码", InputType.TYPE_CLASS_TEXT);
        box.addView(input);
        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle("服务器要求验证码")
                .setView(box)
                .setCancelable(false)
                .setPositiveButton("提交", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        String txt = input.getText().toString().trim();
                        CaptchaBridge.answer(txt);
                        ReserveService.addLog("已提交手动输入的验证码：" + txt);
                    }
                })
                .create();
        d.show();
    }

    private String formatAt(long ms) {
        return new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(new java.util.Date(ms));
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private void toastUi(final String msg) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                toast(msg);
            }
        });
    }

    // ------------------------------------------------------------------ 登录

    private void doLogin() {
        final String text = linkInput.getText().toString().trim();
        if (text.length() == 0) {
            toast("请先粘贴授权链接或 Cookie");
            return;
        }
        ReserveService.addLog("开始解析登录信息");
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    String cookie;
                    String code = text.indexOf("code=") >= 0 ? Api.extractCode(text) : null;
                    if (code != null && code.length() > 0) {
                        ReserveService.addLog("从链接解析到 code，正在换取 Cookie");
                        cookie = Api.loginByCode(code);
                        ReserveService.addLog("已获取 Cookie");
                    } else if (text.indexOf('=') > 0 && text.indexOf(';') > 0 && text.indexOf(' ') < 0) {
                        cookie = text;
                        ReserveService.addLog("按 Cookie 原文保存");
                    } else if (text.indexOf('=') > 0) {
                        cookie = text.replace("Cookie:", "").replace("cookie:", "").trim();
                        ReserveService.addLog("按 Cookie 原文保存");
                    } else {
                        toastUi("没找到 code，也不像 Cookie");
                        return;
                    }
                    Store.setCookie(getApplicationContext(), cookie);
                    Api.libraries(cookie);
                    ReserveService.addLog("登录验证通过");
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            updateCookieStatus();
                            toast("登录成功");
                        }
                    });
                } catch (final Exception e) {
                    ReserveService.addLog("登录失败：" + e.getMessage());
                    toastUi("登录失败：" + e.getMessage());
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            updateCookieStatus();
                        }
                    });
                }
            }
        });
    }

    private void doCheckSession() {
        final String cookie = Store.cookie(this);
        if (cookie.length() == 0) {
            toast("请先登录");
            return;
        }
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    int n = Api.libraries(cookie).size();
                    ReserveService.addLog("登录状态正常，可预约场馆 " + n + " 个");
                    Api.Reservation rv = Api.reservation(cookie);
                    final String text;
                    if (rv == null) {
                        text = "当前没有预约";
                    } else {
                        text = "当前预约：" + rv.libName + " · " + rv.seatName
                                + (rv.date.length() > 0 ? " · " + rv.date : "")
                                + " · 到期 " + ReserveService.fmtEpochSeconds(rv.expDate);
                    }
                    ReserveService.addLog(text);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            updateCookieStatus();
                            new AlertDialog.Builder(MainActivity.this)
                                    .setTitle("登录 / 预约状态")
                                    .setMessage(text)
                                    .setPositiveButton("好", null)
                                    .show();
                        }
                    });
                } catch (final Exception e) {
                    ReserveService.addLog("检查失败：" + e.getMessage());
                    toastUi("检查失败：" + e.getMessage());
                }
            }
        });
    }

    private void doCaptchaTest() {
        final String cookie = Store.cookie(this);
        if (cookie.length() == 0) {
            toast("请先登录");
            return;
        }
        toast("正在抓取验证码…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    Api.CaptchaResp cr = Api.captcha(cookie, false);
                    final Bitmap bmp = Captcha.decode(cr.data);
                    final String saved = saveCaptchaSample(cr.data);
                    StringBuilder dbg = new StringBuilder();
                    final String ocrText = Ocr.recognize(getApplicationContext(), cr.data, dbg);
                    ReserveService.addLog("验证码自测：识别=" + (ocrText == null ? "失败" : ocrText) + "（" + dbg + "）");
                    final String dbgText = dbg.toString();
                    String diagPath = saveCaptchaDiag(cr, dbgText, saved);
                    final String fDiag = diagPath;
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            showCaptchaDialog(bmp, ocrText, dbgText, saved, fDiag);
                        }
                    });
                } catch (final Exception e) {
                    ReserveService.addLog("验证码自测失败：" + e.getMessage());
                    toastUi("验证码自测失败：" + e.getMessage());
                }
            }
        });
    }

    private String saveCaptchaSample(String base64) {
        try {
            String s = base64;
            int comma = s.indexOf("base64,");
            if (comma >= 0) {
                s = s.substring(comma + "base64,".length());
            }
            byte[] bytes = android.util.Base64.decode(s.trim(), android.util.Base64.DEFAULT);
            java.io.File dir = getExternalFilesDir(null);
            if (dir == null) {
                return "";
            }
            java.io.File f = new java.io.File(dir, "captcha_" + System.currentTimeMillis() + ".png");
            java.io.FileOutputStream out = new java.io.FileOutputStream(f);
            out.write(bytes);
            out.close();
            return f.getAbsolutePath();
        } catch (Exception e) {
            return "";
        }
    }

    private String saveCaptchaDiag(Api.CaptchaResp cr, String dbgText, String pngPath) {
        try {
            java.io.File dir = getExternalFilesDir(null);
            if (dir == null) {
                return "";
            }
            java.io.File f = new java.io.File(dir, "captcha_diag_" + System.currentTimeMillis() + ".txt");
            StringBuilder sb = new StringBuilder();
            sb.append("png=").append(pngPath).append('\n');
            sb.append("captchaCode=").append(cr.code).append('\n');
            sb.append("dataLength=").append(cr.data.length()).append('\n');
            sb.append("dataHead=").append(cr.data.length() > 80 ? cr.data.substring(0, 80) : cr.data).append('\n');
            sb.append("result=").append(dbgText).append('\n');
            java.io.FileOutputStream out = new java.io.FileOutputStream(f);
            out.write(sb.toString().getBytes("UTF-8"));
            out.close();
            return f.getAbsolutePath();
        } catch (Exception e) {
            return "";
        }
    }

    private void showCaptchaDialog(Bitmap bmp, String ocrText, String dbgText, String savedPath, String diagPath) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(16), dp(16), dp(16));
        if (bmp != null) {
            ImageView iv = new ImageView(this);
            iv.setImageBitmap(bmp);
            iv.setAdjustViewBounds(true);
            box.addView(iv);
        }
        TextView tv = new TextView(this);
        tv.setTextSize(14f);
        String text = "识别结果：" + (ocrText == null ? "失败（请手动输入）" : ocrText)
                + "\n" + dbgText;
        if (savedPath != null && savedPath.length() > 0) {
            text = text + "\n样本已保存：" + savedPath;
        }
        if (diagPath != null && diagPath.length() > 0) {
            text = text + "\n诊断文件：" + diagPath;
        }
        tv.setText(text);
        box.addView(tv);
        new AlertDialog.Builder(this).setTitle("验证码自测").setView(box).setPositiveButton("好", null).show();
    }

    /** 诊断用：完整走一遍「预约 → 要验证码 → 抓图 → 识别 → 带码提交」，把每一步服务器原话弹出来。 */
    private void doCaptchaSubmitTest() {
        final String cookie = Store.cookie(this);
        final int libId = Store.libId(this);
        final List<String[]> seats = Store.seats(this);
        if (cookie.length() == 0 || libId == 0 || seats.isEmpty()) {
            toast("请先登录 / 选场馆 / 选座位");
            return;
        }
        toast("开始试提交…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                StringBuilder sb = new StringBuilder();
                try {
                    String seatKey = seats.get(0)[0];
                    String seatName = seats.get(0)[1];
                    sb.append("目标：").append(Store.libName(MainActivity.this)).append(" / ").append(seatName)
                            .append(" (").append(seatKey).append(")\n\n");

                    // 第 1 步：不带验证码的预约
                    boolean needCaptcha = false;
                    try {
                        boolean ok = Api.reserve(cookie, libId, seatKey);
                        sb.append("① 不带验证码提交 → 返回 ").append(ok).append("\n");
                    } catch (Api.ApiError e) {
                        sb.append("① 不带验证码提交 → 服务端说：").append(e.getMessage())
                                .append("  (code=").append(e.code).append(")\n");
                        needCaptcha = e.getMessage().contains("验证码");
                    } catch (IOException e) {
                        sb.append("① 网络异常：").append(e.getMessage()).append("\n");
                    }

                    if (!needCaptcha) {
                        sb.append("\n→ 服务端没有要求验证码，问题不在这里。\n");
                    } else {
                        // 第 2 步：抓图 + 识别
                        Api.CaptchaResp cr = Api.captcha(cookie, false);
                        String code = cr.code;
                        StringBuilder dbg = new StringBuilder();
                        String text = Ocr.recognize(getApplicationContext(), cr.data, dbg);
                        sb.append("② 抓图成功，captchaCode=").append(code.substring(0, Math.min(12, code.length()))).append("…\n");
                        sb.append("③ 识别结果：").append(text == null ? "失败" : text).append("（").append(dbg).append("）\n");

                        if (text == null || text.length() != 4) {
                            sb.append("→ 识别没通过 4 位，没法试提交\n");
                        } else {
                            // 第 3 步：带验证码提交
                            long t0 = System.currentTimeMillis();
                            try {
                                boolean ok = Api.reserve(cookie, libId, seatKey, code, text);
                                sb.append("④ 带验证码提交 → 返回 ").append(ok).append("（")
                                        .append(System.currentTimeMillis() - t0).append("ms）\n");
                            } catch (Api.ApiError e) {
                                sb.append("④ 带验证码提交 → 服务端说：").append(e.getMessage())
                                        .append("  (code=").append(e.code).append(")\n");
                            } catch (IOException e) {
                                sb.append("④ 带验证码提交 → 网络异常：").append(e.getMessage()).append("\n");
                            }
                        }
                    }
                } catch (final Exception e) {
                    sb.append("异常：").append(e).append("\n");
                }
                final String out = sb.toString();
                ReserveService.addLog("试提交诊断：\n" + out);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle("试提交诊断")
                                .setMessage(out)
                                .setPositiveButton("好", null)
                                .show();
                    }
                });
            }
        });
    }

    private void doCancelReservation() {
        final String cookie = Store.cookie(this);
        if (cookie.length() == 0) {
            toast("请先登录");
            return;
        }
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    Api.Reservation rv = Api.reservation(cookie);
                    if (rv == null || rv.token.length() == 0) {
                        toastUi("当前没有预约，无需退座");
                        return;
                    }
                    boolean ok = Api.cancel(cookie, rv.token);
                    ReserveService.addLog("退座" + (ok ? "成功：" : "返回未知：") + rv.libName + " · " + rv.seatName);
                    toastUi(ok ? "已退座" : "退座请求已发送，请刷新确认");
                } catch (final Exception e) {
                    ReserveService.addLog("退座失败：" + e.getMessage());
                    toastUi("退座失败：" + e.getMessage());
                }
            }
        });
    }

    // ------------------------------------------------------------------ 场馆 / 座位

    private void doLoadLibs() {
        final String cookie = Store.cookie(this);
        if (cookie.length() == 0) {
            toast("请先登录");
            return;
        }
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final List<Api.Lib> list = Api.libraries(cookie);
                    libs.clear();
                    libs.addAll(list);
                    ReserveService.addLog("加载场馆 " + list.size() + " 个");
                    if (list.isEmpty()) {
                        toastUi("没有可用场馆（可能账号未绑定学校）");
                        return;
                    }
                    final CharSequence[] items = new CharSequence[list.size()];
                    for (int i = 0; i < list.size(); i++) {
                        items[i] = list.get(i).label();
                    }
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            new AlertDialog.Builder(MainActivity.this)
                                    .setTitle("选择场馆")
                                    .setItems(items, new android.content.DialogInterface.OnClickListener() {
                                        @Override
                                        public void onClick(android.content.DialogInterface dialog, int which) {
                                            Api.Lib lib = libs.get(which);
                                            Store.setVenue(getApplicationContext(), lib.id, lib.name);
                                            updateVenueText();
                                            ReserveService.addLog("已选择场馆：" + lib.name + "（id " + lib.id + "）");
                                        }
                                    })
                                    .show();
                        }
                    });
                } catch (final Exception e) {
                    ReserveService.addLog("加载场馆失败：" + e.getMessage());
                    toastUi("加载场馆失败：" + e.getMessage());
                }
            }
        });
    }

    private void doLoadSeats() {
        final String cookie = Store.cookie(this);
        final int libId = Store.libId(this);
        if (cookie.length() == 0) {
            toast("请先登录");
            return;
        }
        if (libId == 0) {
            toast("请先选择场馆");
            return;
        }
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final Api.Layout lay = Api.layout(cookie, libId);
                    seats.clear();
                    seats.addAll(lay.seats);
                    ReserveService.addLog("加载座位 " + lay.seats.size() + " 个，空闲 " + lay.availableCount() + " 个");
                    if (lay.seats.isEmpty()) {
                        toastUi("该场馆没有返回座位数据");
                        return;
                    }
                    final CharSequence[] items = new CharSequence[lay.seats.size()];
                    final boolean[] checked = new boolean[lay.seats.size()];
                    List<String[]> chosen = Store.seats(getApplicationContext());
                    for (int i = 0; i < lay.seats.size(); i++) {
                        Api.Seat s = lay.seats.get(i);
                        items[i] = s.label();
                        for (String[] c : chosen) {
                            if (c[0].equals(s.key)) {
                                checked[i] = true;
                            }
                        }
                    }
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            new AlertDialog.Builder(MainActivity.this)
                                    .setTitle("选择目标座位（可多选，按列表顺序尝试）")
                                    .setMultiChoiceItems(items, checked, new android.content.DialogInterface.OnMultiChoiceClickListener() {
                                        @Override
                                        public void onClick(android.content.DialogInterface dialog, int which, boolean isChecked) {
                                            checked[which] = isChecked;
                                        }
                                    })
                                    .setNegativeButton("取消", null)
                                    .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                                        @Override
                                        public void onClick(android.content.DialogInterface dialog, int which) {
                                            saveSeats(checked);
                                        }
                                    })
                                    .show();
                        }
                    });
                } catch (final Exception e) {
                    ReserveService.addLog("加载座位失败：" + e.getMessage());
                    toastUi("加载座位失败：" + e.getMessage());
                }
            }
        });
    }

    private void saveSeats(boolean[] checked) {
        try {
            JSONArray arr = new JSONArray();
            int n = 0;
            for (int i = 0; i < seats.size() && i < checked.length; i++) {
                if (checked[i]) {
                    JSONObject o = new JSONObject();
                    o.put("key", seats.get(i).key);
                    o.put("name", seats.get(i).name);
                    arr.put(o);
                    n++;
                }
            }
            Store.setSeatsJson(getApplicationContext(), arr.toString());
            updateSeatText();
            ReserveService.addLog("已保存 " + n + " 个目标座位：" + Store.seatsSummary(getApplicationContext()));
        } catch (Exception e) {
            toast("保存座位失败：" + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 开始 / 停止

    private void doStart(boolean immediate) {
        String cookie = Store.cookie(this);
        if (cookie.length() == 0) {
            toast("请先登录");
            return;
        }
        int libId = Store.libId(this);
        if (libId == 0) {
            toast("请先选择场馆");
            return;
        }
        List<String[]> st = Store.seats(this);
        if (st.isEmpty()) {
            toast("请先选择目标座位");
            return;
        }

        boolean tomorrow = segTomorrow;
        boolean fast = segFast;
        boolean leak = leakBox.isChecked();
        boolean waitOpen = waitOpenBox.isChecked();
        boolean scheduled = scheduleBox.isChecked();
        boolean autoCaptcha = captchaBox.isChecked();
        int autoTries = parseInt(autoTriesInput.getText().toString(), 10);
        if (autoTries < 1) {
            autoTries = 1;
        }
        if (autoTries > 50) {
            autoTries = 50;
        }
        autoTriesInput.setText(String.valueOf(autoTries));

        String timeText = timeInput.getText().toString().trim();
        long now = System.currentTimeMillis();
        long triggerAt;
        if (immediate) {
            triggerAt = now + 2000L;
        } else if (!scheduled) {
            triggerAt = now;
        } else {
            triggerAt = ReserveService.resolveTrigger(timeText, now);
            if (triggerAt <= 0) {
                toast("时间格式不对，请用 07:00:00 这种格式");
                return;
            }
        }

        int interval = parseInt(intervalInput.getText().toString(), 250);
        int rounds = parseInt(roundsInput.getText().toString(), 240);
        int preheat = parseInt(preheatInput.getText().toString(), 5);
        if (interval < 50) {
            interval = 50;
        }
        if (interval > 5000) {
            interval = 5000;
        }
        if (rounds < 0) {
            rounds = 0;
        }
        if (rounds > 5000) {
            rounds = 5000;
        }
        if (preheat < 0) {
            preheat = 0;
        }
        if (immediate && preheat > 1) {
            preheat = 1;
        }
        if (preheat > 120) {
            preheat = 120;
        }
        intervalInput.setText(String.valueOf(interval));
        roundsInput.setText(String.valueOf(rounds));
        preheatInput.setText(String.valueOf(preheat));

        Store.setTimeText(this, timeText);
        Store.setOptions(this, tomorrow, fast, leak, waitOpen, scheduled, autoCaptcha, keepScreen.isChecked(),
                interval, rounds, preheat);
        Store.setPrefetchCaptcha(this, prefetchTodayBox.isChecked(), prefetchTomorrowBox.isChecked());
        Store.setAutoCaptchaTries(this, autoTries);

        Store.Task task = new Store.Task();
        task.triggerAt = triggerAt;
        task.libId = libId;
        task.libName = Store.libName(this);
        task.seatsJson = Store.seatsJson(this);
        task.intervalMs = interval;
        task.maxRounds = rounds;
        task.preheatSec = preheat;
        task.tomorrow = tomorrow;
        task.fast = fast;
        task.leak = leak;
        task.waitOpen = waitOpen;
        task.autoCaptcha = autoCaptcha;
        task.autoTries = autoTries;
        task.captchaFirst = tomorrow ? prefetchTomorrowBox.isChecked() : prefetchTodayBox.isChecked();
        task.cookie = cookie;
        Store.saveTask(this, task);

        if (keepScreen.isChecked()) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }

        scheduleAlarm(triggerAt - preheat * 1000L);

        Intent svc = new Intent(this, ReserveService.class).setAction(ReserveService.ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(svc);
        } else {
            startService(svc);
        }

        ReserveService.addLog((immediate ? "立即测试" : (scheduled ? "已排好定时任务" : "立即开始任务"))
                + "：" + formatAt(triggerAt) + "（" + (tomorrow ? "明日预约" : "今日预约") + "/"
                + (fast ? "快速模式" : "常规模式") + "）");
        toast(scheduled && !immediate ? "已排好：" + formatAt(triggerAt) : "已开始");
        refreshStatus();
    }

    private void doStop() {
        Intent svc = new Intent(this, ReserveService.class).setAction(ReserveService.ACTION_STOP);
        startService(svc);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        toast("已发送停止请求");
        refreshStatus();
    }

    private void scheduleAlarm(long atMillis) {
        ReserveService.armTriggerAlarm(this, atMillis);
        ReserveService.armWatchdog(this, 10 * 60_000L);
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    // ------------------------------------------------------------------ 权限 / 保活

    private void askNotificationPermissionOnce() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        }
    }

    private void ensureAlarmPermHint() {
        if (Build.VERSION.SDK_INT >= 31) {
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            if (am != null && !am.canScheduleExactAlarms()) {
                ReserveService.addLog("提示：系统未允许「闹钟和提醒」，可在系统设置中开启（不影响前台服务计时）");
            }
        }
    }

    /** 跳到各家 ROM 的「自启动/后台管理」页面；失败就退到应用详情页。 */
    private void revertKeepCookieSwitch() {
        suppressKeepCookieEvent = true;
        keepCookieBox.setChecked(false);
        suppressKeepCookieEvent = false;
        Store.setKeepCookie(this, false, 15);
    }

    private void doAutoStartSettings() {
        Intent[] candidates = new Intent[]{
                new Intent().setComponent(new ComponentName("com.miui.securitycenter",
                        "com.miui.permcenter.autostart.AutoStartManagementActivity")),
                new Intent("miui.intent.action.OP_AUTO_START"),
                new Intent().setComponent(new ComponentName("com.huawei.systemmanager",
                        "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")),
                new Intent().setComponent(new ComponentName("com.coloros.safecenter",
                        "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
                new Intent("android.settings.APPLICATION_DETAILS_SETTINGS",
                        Uri.parse("package:" + getPackageName()))
        };
        for (Intent i : candidates) {
            try {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                return;
            } catch (Throwable ignored) {
            }
        }
        toast("没有找到系统设置页，请手动到 设置 → 应用 → SCLib-Jin 里开启自启动/后台");
    }

    private void doBattery() {
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception e2) {
                toast("无法打开设置：" + e2.getMessage());
            }
        }
    }
}
