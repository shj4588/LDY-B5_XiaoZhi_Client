package cn.workbuddy.ldyb5app;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.graphics.drawable.GradientDrawable;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * ldyb5 屏幕主界面 —— 平板风格双栏（横屏 1024x600）。
 * v0.5.0：外观按 Material Design 3 重做（Md3 色板 / tonal 卡片 / 胶囊按钮 /
 * state layer / 字阶），布局权重与交互逻辑沿用 v0.4.9b。
 *
 *   ┌──────────────────────────────────────────────┐
 *   │ 顶栏：小智 · ldyb5                     HH:mm │
 *   ├───────────────────────┬──────────────────────┤
 *   │ 状态卡（大字/我/小智） │  [曲库|电台] 切换    │
 *   │ 音乐卡（now playing） │  搜索框  [搜索][停止]│
 *   │ 控制行 ×2（按钮网格） │  ┌────────────────┐  │
 *   │                       │  │ 曲库 ListView  │  │
 *   │                       │  └────────────────┘  │
 *   └───────────────────────┴──────────────────────┘
 *
 * 状态经 ScreenBus 轮询；音乐经 MusicPlayer 单例。
 * 由 Ldyb5ClientService 启动完成后唤起（files/screenui_off 可关）。
 */
public class ScreenUI extends Activity {

    /** v0.5.0：当前 M3 色板快照（onCreate 取一次；主题切换时 recreate 刷新） */
    private Md3.Palette pal;
    /** 兼容原有写法：由 applyPalette() 按当前主题注入，refresh() 里的默认值也跟着走 */
    private static int C_HEADER, C_BODY, C_CARD, C_BTN, C_BTN_ON,
            C_ACCENT, C_TEXT, C_SUB;

    private void applyPalette() {
        pal = Md3.of(this);
        C_HEADER = pal.surfaceContainerLowest;
        C_BODY = pal.surface;
        C_CARD = pal.surfaceContainerLow;
        C_BTN = pal.secondaryContainer;
        C_BTN_ON = pal.tertiaryContainer;
        C_ACCENT = pal.primary;
        C_TEXT = pal.onSurface;
        C_SUB = pal.onSurfaceVariant;
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat hm = new SimpleDateFormat("HH:mm", Locale.US);
    // v0.3.5：日期带星期（EEE 在 Locale.CHINA 下是「周日」）
    private final SimpleDateFormat dateFmt =
            new SimpleDateFormat("M月d日 EEE", Locale.CHINA);

    private TextView stateView;
    private TextView convoTitle;  // v0.5.0：小智栏「对话记录」标题，随时钟字号联动
    private Button convoClearBtn; // v0.5.2：歌词模式时收起「清空」按钮
    private float lastStateSp = -1f, lastTitleSp = -1f;
    private TextView lyricView;   // v0.4.4：时间轴歌词面板（当前行高亮，R1 同款）
    private int lastLyricPanelTick = -1;
    private int lastLyricRows = -1;
    private boolean lyricMode = false; // v0.5.2：true = 歌词正顶替对话框
    private FrameLayout convoSlot;    // v0.5.2：对话 / 歌词共用同一块区域
    private TextView convoView;   // v0.3.0：多行对话历史（我/小智交替）
    private ScrollView convoScroll; // v0.3.3：对话记录可拖动滚动
    private TextView nowView;
    /** v0.3.26：酷我音乐状态行（曲目 + 播放/暂停） */
    private TextView kuwoView;
    /** v0.3.26：酷我状态行上次文本（变了才 setText，避免每 500ms 重建） */
    private String lastKuwo = null;
    private TextView timeView;    // v0.3.5：时间大字（移到小智栏上方）
    private TextView dateWxView;  // v0.3.5：日期 + 天气行
    private TextView statView;    // v0.3.6：温度/CPU/内存行
    private LinearLayout clockPanel;
    private LinearLayout bodyRoot; // v0.3.9：主界面底色可改
    // 设备状态采样（2s 一次）
    private long lastStatsMs = 0;
    private long lastCpuTotal = 0;
    private long lastCpuIdle = 0;
    private TextView libTitle;
    private Button playBtn;
    /** v0.4.5：播放/暂停复合键 + 进度条 + 返回电台按钮 */
    private SeekBar seekBar;
    private Button backRadioBtn;
    /** v0.4.7：上一曲/下一曲（有声书时显示上一集/下一集，文案由 refresh 动态切换） */
    private Button prevBtn;
    private Button nextBtn;
    private volatile boolean seeking = false;   // 用户正拖动时不被轮询覆盖
    private long lastSeekSec = -1;
    /** v0.3.45：底部「静音/恢复」按钮 + 上次呈现状态（-1 未知 / 0 收音 / 1 静音） */
    private Button muteBtn;
    private int muteUiState = -1;
    private ListView libView;
    private LibAdapter adapter;
    private List<String> items = new ArrayList<String>();
    /** v0.6.6：列表快照签名 / 上次已对齐的播放项 —— 播放项变了才滚动，别打断用户手动浏览 */
    private String lastListSig = null;
    private int lastScrolledIdx = -2;
    private int lastMusicTick = -1;
    private String lastNow = null;
    /** v0.3.12：上一次重画列表时的当前台名（黄标跟随用） */
    private String lastMarker = null;
    // v0.3.0：对话历史（轮询 ScreenBus，值变化即追加一行）
    // v0.3.3：上限放大到 100 行，配合 ScrollView 拖动回看
    private final List<String> convo = new ArrayList<String>();
    private String lastStt = null;
    private String lastLlm = null;
    private static final int CONVO_MAX_LINES = 100;
    // v0.4.0：媒体服务器右栏列表 + 歌词对话行
    private int lastMediaTick = -1;
    private String lastLyric = null;
    /** 上一首歌的歌词行索引（换曲时清掉旧歌词对话行） */
    private int lastLyricSong = -1;

    private final Runnable tick = new Runnable() {
        public void run() {
            refresh();
            main.postDelayed(this, 500);
        }
    };

    private int settingsTaps = 0;      // v0.3.8：连点「待唤醒」大字 5 次进设置
    private long firstTapAt = 0L;

    /** v0.3.7：空白区域连点计数（5 秒窗口），满 5 次进设置 */
    private void handleSettingsTap() {
        long now = SystemClock.elapsedRealtime();
        if (now - firstTapAt > 5000L) {
            settingsTaps = 0;
        }
        if (settingsTaps == 0) {
            firstTapAt = now;
        }
        settingsTaps++;
        if (settingsTaps >= 5) {
            settingsTaps = 0;
            startActivity(new android.content.Intent(ScreenUI.this,
                    SettingsUI.class));
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        setTheme(Md3.theme(this));
        super.onCreate(savedInstanceState);
        applyPalette();   // v0.5.0：M3 色板注入（必须在 buildUi 之前）
        // v0.3.8：防御 —— 服务被杀（force-stop/系统回收）后只开 Activity 会出现
        // 「界面在、服务死了」，唤醒/播控全废。检测到服务未就绪就顺手拉起。
        if (SessionController.I == null) {
            try {
                startService(new android.content.Intent(this,
                        Ldyb5ClientService.class));
            } catch (Throwable ignore) {
            }
        }
        buildUi();
        refreshList();
        // v0.3.5：天气后台轮询（30 分钟一次，可设置手动位置）
        WeatherClient.start(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // v0.5.0：设置页切换深/浅外观后返回，重建界面让色板与控件样式全部生效
        if (pal == null || pal.light != Md3.isLight(this)) {
            recreate();
            return;
        }
        main.post(tick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        main.removeCallbacks(tick);
    }

    // ---------------- UI 构建（全程序化，无 res 布局） ----------------

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
                v, getResources().getDisplayMetrics());
    }

    /** 默认 tonal 按钮（次要动作）；主操作用 btn(..., Md3.FILLED)。 */
    private Button btn(String label, View.OnClickListener l) {
        return btn(label, l, Md3.TONAL);
    }

    private Button btn(String label, View.OnClickListener l, int kind) {
        Button b = new Button(this);
        b.setText(label);
        // v0.5.0：M3 胶囊按钮 + 按压 state layer（filled / tonal / outlined / text）
        Md3.styleButton(b, this, pal, kind);
        b.setPadding(dp(12), dp(9), dp(12), dp(9));
        b.setOnClickListener(l);
        return b;
    }

    private LinearLayout.LayoutParams stretch() {
        return new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    private LinearLayout.LayoutParams stretchH() {
        return new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f);
    }

    /** v0.5.0：按 M3 字阶取字重/字距，再套回原有精确字号（布局已按这些字号调好）。 */
    private TextView caption(String s, int color, float sizeSp) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(color);
        int role = sizeSp >= 30 ? Md3.HEADLINE
                : sizeSp >= 17 ? Md3.TITLE_S
                : sizeSp >= 16 ? Md3.BODY_L
                : sizeSp >= 13 ? Md3.BODY_M : Md3.BODY_S;
        Md3.type(t, role);
        t.setTextSize(sizeSp);
        return t;
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BODY);
        bodyRoot = root;

        // v0.3.9：设置入口 = 连点任意空白区域 5 次（5 秒内）。root 收到的 onClick
        // 都是「没有任何子 View 消费」的空白点击；按钮/日期天气行/电台列表项不计数
        root.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                handleSettingsTap();
            }
        });

        // v0.3.6：顶栏整个去掉（设置入口见上方 root 连点）
        // ================= 双栏主体 =================
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);
        body.setPadding(dp(12), dp(10), dp(12), dp(10));

        // ---------- 左栏：时间/日期/天气 + 状态 + 播放控制 ----------
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);

        // v0.3.6：时间大字（≈1/4 屏宽，字号可自定义）+ 日期天气行 + 设备状态行
        clockPanel = new LinearLayout(this);
        clockPanel.setOrientation(LinearLayout.VERTICAL);
        clockPanel.setPadding(dp(14), 0, dp(14), dp(2));
        // v0.4.9：时钟区整体缩小 —— 原时间大字占屏宽 1/4，几乎吃掉左栏四成高度，
        // 把对话框挤得很扁。改为约 1/5 屏宽，并去掉 TextView 自带上下留白；
        // 腾出来的高度全部给下面的状态卡 / 对话记录 / 6 行歌词。
        // v0.5.0：时钟区按 M3 display 字阶（light 字重），字号仍可由设置覆盖
        float timeSp = getResources().getDisplayMetrics().widthPixels
                / 5.5f / 3.2f;
        timeView = caption("", C_TEXT, timeSp);
        timeView.setIncludeFontPadding(false);
        // v0.3.7：时间不挂点击监听 —— 点击自然冒泡到 root 计入空白连点
        clockPanel.addView(timeView);
        dateWxView = caption("", C_SUB, 15);
        dateWxView.setIncludeFontPadding(false);
        dateWxView.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                showForecast();
            }
        });
        clockPanel.addView(dateWxView);
        // v0.3.6：设备温度/CPU/内存行
        statView = caption("", C_SUB, 13);
        statView.setIncludeFontPadding(false);
        clockPanel.addView(statView);
        left.addView(clockPanel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        // v0.5.0：M3 filled card —— 16dp 圆角、surfaceContainerLow 色阶
        card.setBackground(Md3.card(this, pal));
        card.setPadding(dp(16), dp(8), dp(16), dp(8));
        // v0.5.1：状态大字固定 27sp（≈时钟设成 20 时的联动尺寸），不随时钟缩放
        stateView = caption("待唤醒", C_ACCENT, 27);
        // v0.3.9：状态大字不挂监听 —— 点击冒泡到 root 计入空白连点
        card.addView(stateView);
        // v0.3.3：对话记录头部行 —— 标题 + 清空按钮（顶部）
        LinearLayout cHead = new LinearLayout(this);
        cHead.setOrientation(LinearLayout.HORIZONTAL);
        cHead.setGravity(Gravity.CENTER_VERTICAL);
        cHead.setPadding(0, dp(2), 0, dp(2));
        convoTitle = caption("对话记录", C_SUB, 13);
        cHead.addView(convoTitle, stretch());
        convoClearBtn = btn("清空", new View.OnClickListener() {
            public void onClick(View v) {
                convo.clear();
                convoView.setText("");
            }
        }, Md3.TEXT);
        cHead.addView(convoClearBtn, new LinearLayout.LayoutParams(dp(84),
                ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(cHead, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // v0.5.2：对话 / 歌词共用同一块区域 —— 播放时歌词「直接替换」对话框，
        // 不播时对话原样回来。FrameLayout 叠两层、只切 visibility，卡片高度不抖动，
        // 也不会再出现「上面一小块 6 行歌词 + 下面整块对话」的挤占。
        convoSlot = new FrameLayout(this);
        convoView = caption("", C_TEXT, 15);
        convoView.setLineSpacing(dp(2), 1f);
        // v0.3.9：ScrollView 会吞掉触摸不冒泡到 root —— 给内层文本挂空白连点计数
        convoView.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                handleSettingsTap();
            }
        });
        convoScroll = new ScrollView(this);
        convoScroll.addView(convoView, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        convoSlot.addView(convoScroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        // v0.4.4：时间轴歌词面板 —— 按播放进度逐行高亮（R1 网页同款）
        // v0.5.2：行数不写死，按 convoSlot 实际高度算，能显示几排就显示几排。
        lyricView = caption("", C_SUB, 15);
        lyricView.setLineSpacing(dp(1), 1f);
        lyricView.setIncludeFontPadding(false);
        lyricView.setGravity(Gravity.TOP);
        lyricView.setVisibility(View.GONE);
        lyricView.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                handleSettingsTap();
            }
        });
        convoSlot.addView(lyricView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        card.addView(convoSlot, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        // v0.5.0：卡片之间留 6dp，符合 M3 的 8dp 间距节奏（空间紧，取 6）
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        cardLp.bottomMargin = dp(6);
        left.addView(card, cardLp);

        LinearLayout mcard = new LinearLayout(this);
        mcard.setOrientation(LinearLayout.VERTICAL);
        mcard.setBackground(Md3.card(this, pal));
        mcard.setPadding(dp(16), dp(4), dp(16), dp(4));
        nowView = caption("♪ 未在播放", C_TEXT, 17);
        nowView.setMaxLines(1);
        nowView.setEllipsize(TextUtils.TruncateAt.END);
        mcard.addView(nowView);
        // v0.3.26：**酷我音乐**状态行。原先屏幕只有电台的状态（nowView），
        // 酷我在放什么/暂停没完全看不到 → 用户「分不清音乐是暂停还是播放」。
        // 这里单开一行显示酷我当前曲目 + 播放/暂停状态。
        kuwoView = caption("", C_SUB, 14);
        kuwoView.setMaxLines(1);
        kuwoView.setEllipsize(TextUtils.TruncateAt.END);
        mcard.addView(kuwoView);

        // v0.3.3：控制按钮全部移到右栏（电台一侧）顶部；音乐卡只留「正在播放」行

        LinearLayout.LayoutParams mcardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mcardLp.bottomMargin = dp(6);
        left.addView(mcard, mcardLp);

        // v0.3.45：底部控制行 —— 唤醒（宽）+ 静音/恢复（窄），两个独立按钮。
        // 静音 = 立即掐掉当前会话与 TTS、KWS 停识别、释放麦克风（不再收音）；
        // 再点一次恢复收音（并自动重新开麦）。
        LinearLayout wakeRow = new LinearLayout(this);
        wakeRow.setOrientation(LinearLayout.HORIZONTAL);
        wakeRow.setGravity(Gravity.CENTER_VERTICAL);
        wakeRow.addView(btn("🎤 唤醒小智", new View.OnClickListener() {
            public void onClick(View v) {
                SessionController sc = SessionController.I;
                if (sc == null) {
                    Toast.makeText(ScreenUI.this, "服务未就绪", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (!AppSettings.voiceEnabled(ScreenUI.this)) {
                    Toast.makeText(ScreenUI.this, "设置里已关闭小智，请先恢复",
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                if (SessionController.userMuted) {
                    Toast.makeText(ScreenUI.this, "已静音，请先点「恢复」",
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                sc.debugWakeup();
            }
        }, Md3.FILLED), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        wakeRow.addView(space(dp(6)));
        muteBtn = btn("🔇 静音", new View.OnClickListener() {
            public void onClick(View v) {
                // 「当前是否已静音」= 运行时开关 或 设置总开关关闭
                boolean muted = SessionController.isMutedNow(ScreenUI.this);
                if (muted) {
                    // 恢复：运行时开关复位；设置总开关若关着也一并打开（否则恢复不了）
                    SessionController.userMuted = false;
                    if (!AppSettings.voiceEnabled(ScreenUI.this)) {
                        AppSettings.setVoiceEnabled(ScreenUI.this, true);
                    } else {
                        SessionController sc = SessionController.I;
                        if (sc != null) {
                            sc.setUserMuted(false);
                        } else {
                            startService(new android.content.Intent(ScreenUI.this,
                                    Ldyb5ClientService.class));
                        }
                    }
                } else {
                    SessionController sc = SessionController.I;
                    if (sc != null) {
                        sc.setUserMuted(true);
                    } else {
                        SessionController.userMuted = true;
                        Toast.makeText(ScreenUI.this, "服务未就绪，已置静音",
                                Toast.LENGTH_SHORT).show();
                    }
                }
                updateMuteBtn();
            }
        });
        wakeRow.addView(muteBtn, new LinearLayout.LayoutParams(dp(116),
                ViewGroup.LayoutParams.WRAP_CONTENT));
        left.addView(wakeRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        body.addView(left, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 11f));

        body.addView(space(dp(10)));

        // ---------- 右栏：电台 ----------
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);

        // v0.3.3：控制按键移到电台一侧顶部 —— 音量- / 播放停止(合并) / 音量+
        LinearLayout ctrlRow = new LinearLayout(this);
        ctrlRow.setOrientation(LinearLayout.HORIZONTAL);
        ctrlRow.setGravity(Gravity.CENTER_VERTICAL);
        // v0.4.9：控件区上下留点白，按钮变大后不与相邻区块糊在一起
        ctrlRow.setPadding(0, dp(2), 0, dp(2));
        ctrlRow.addView(btn("音量-", new View.OnClickListener() {
            public void onClick(View v) {
                stepVol(-2);
            }
        }), stretch());
        ctrlRow.addView(space(dp(6)));
        playBtn = btn("▶ 播放", new View.OnClickListener() {
            public void onClick(View v) {
                MusicPlayer mp = MusicPlayer.I;
                if (mp == null) {
                    Toast.makeText(ScreenUI.this, "音乐服务未就绪", Toast.LENGTH_SHORT).show();
                    return;
                }
                // v0.4.5：播放/暂停复合键三态
                //   播放中 -> 暂停（保位置）；暂停 -> 继续；停止 -> 有列表播第一项，无列表提示
                if (mp.playing) {
                    if (mp.isPaused()) mp.resume();
                    else mp.pause();
                } else {
                    MediaServer ms = MediaServer.I;
                    if (ms != null && ms.hasMediaList()) {
                        ms.playIndex(0);
                    } else if (!items.isEmpty()) {
                        mp.radio(items.get(0));
                    } else {
                        Toast.makeText(ScreenUI.this, "播放列表为空", Toast.LENGTH_SHORT).show();
                    }
                }
            }
        }, Md3.FILLED);
        ctrlRow.addView(playBtn, new LinearLayout.LayoutParams(dp(104),
                ViewGroup.LayoutParams.WRAP_CONTENT));
        ctrlRow.addView(space(dp(6)));
        // v0.4.6：列表切换按钮 —— 媒体列表时显示「⌂ 电台」回电台；
        // 电台页时显示同尺寸的「♫ 歌单 / ▤ 节目」回到刚才的列表（文案由 refresh 动态设置）。
        backRadioBtn = btn("⌂ 电台", new View.OnClickListener() {
            public void onClick(View v) {
                MediaServer ms = MediaServer.I;
                if (ms == null) return;
                if (ms.hasMediaList()) {
                    // 当前歌单/节目 → 回电台
                    ms.clearToRadio();
                    MusicPlayer mp = MusicPlayer.I;
                    if (mp != null) mp.stop();
                    refreshList();
                    Toast.makeText(ScreenUI.this, "已返回电台列表", Toast.LENGTH_SHORT).show();
                } else if (ms.hasSavedList()) {
                    // 当前电台 → 回到刚才的歌单/节目
                    String label = ms.savedListLabel();
                    ms.restoreSavedList();
                    refreshList();
                    Toast.makeText(ScreenUI.this, "已返回" + label, Toast.LENGTH_SHORT).show();
                }
            }
        });
        backRadioBtn.setVisibility(View.GONE);
        ctrlRow.addView(backRadioBtn, new LinearLayout.LayoutParams(dp(88),
                ViewGroup.LayoutParams.WRAP_CONTENT));
        ctrlRow.addView(space(dp(6)));
        ctrlRow.addView(btn("音量+", new View.OnClickListener() {
            public void onClick(View v) {
                stepVol(2);
            }
        }), stretch());
        right.addView(ctrlRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // v0.4.7：上一曲/下一曲 —— 有声书即上一集/下一集；播到本页边界会自动翻页续播，
        // 全书首/末集给「没有上集了 / 没有下集了」提示（文案由 MediaServer.next/prev 返回）。
        LinearLayout navRow = new LinearLayout(this);
        navRow.setOrientation(LinearLayout.HORIZONTAL);
        navRow.setGravity(Gravity.CENTER_VERTICAL);
        prevBtn = btn("⏮ 上一曲", new View.OnClickListener() {
            public void onClick(View v) {
                MediaServer ms = MediaServer.I;
                if (ms == null) return;
                String r = ms.prev();
                Toast.makeText(ScreenUI.this, r, Toast.LENGTH_SHORT).show();
                refreshList();
            }
        });
        navRow.addView(prevBtn, stretch());
        navRow.addView(space(dp(6)));
        nextBtn = btn("⏭ 下一曲", new View.OnClickListener() {
            public void onClick(View v) {
                MediaServer ms = MediaServer.I;
                if (ms == null) return;
                String r = ms.next();
                Toast.makeText(ScreenUI.this, r, Toast.LENGTH_SHORT).show();
                refreshList();
            }
        });
        navRow.addView(nextBtn, stretch());
        // v0.4.9：两行控件之间拉开间距；列表整体下移，给控件区留出空间
        LinearLayout.LayoutParams navLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        navLp.topMargin = dp(7);
        navLp.bottomMargin = dp(4);
        right.addView(navRow, navLp);

        // v0.4.5：可拖动进度条（电台直播流无时长，禁用拖动）
        seekBar = new SeekBar(this);
        seekBar.setMax(1000);
        seekBar.setEnabled(false);
        Md3.tintSeek(seekBar, pal);   // v0.5.0：M3 slider 配色
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (!fromUser) return;
                MusicPlayer mp = MusicPlayer.I;
                if (mp == null) return;
                long dur = mp.durationMs();
                if (dur <= 0) return;
                s.setContentDescription(Math.round(progress * 1000L / dur) + " 秒");
            }
            public void onStartTrackingTouch(SeekBar s) { seeking = true; }
            public void onStopTrackingTouch(SeekBar s) {
                MusicPlayer mp = MusicPlayer.I;
                if (mp != null) {
                    long dur = mp.durationMs();
                    if (dur > 0) mp.seekTo(s.getProgress() * dur / 1000L);
                }
                seeking = false;
            }
        });
        // v0.4.9：进度条上下留白，别紧贴上一行按钮和下面列表标题；
        // v0.5.0：左右留 10dp，否则 progress=0 时 thumb 被容器裁成半个箭头
        seekBar.setPadding(dp(10), dp(4), dp(10), dp(4));
        right.addView(seekBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout libHead = new LinearLayout(this);
        libHead.setOrientation(LinearLayout.HORIZONTAL);
        libHead.setGravity(Gravity.CENTER_VERTICAL);
        // v0.4.9：列表标题（连同下面的条目）整体下移，把上方控件区让宽
        libHead.setPadding(0, dp(10), 0, dp(4));
        libTitle = caption("电台", C_ACCENT, 18);
        libHead.addView(libTitle, stretch());
        // v0.2.5：曲库功能移除，右栏固定为电台列表（本地 radio.json 导入）
        right.addView(libHead, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        adapter = new LibAdapter();
        libView = new ListView(this);
        libView.setAdapter(adapter);
        // v0.5.0：列表容器按 M3 surfaceContainerLow 圆角卡片呈现，行本身透明，
        // 选中行用 primaryContainer 圆角块（见 LibAdapter），避免条纹盖掉圆角
        libView.setBackground(Md3.shape(pal.surfaceContainerLow, dp(16), 0, 0));
        libView.setDivider(new android.graphics.drawable.ColorDrawable(
                Md3.alpha(pal.outlineVariant, 110)));
        libView.setDividerHeight(1);
        libView.setPadding(dp(4), dp(4), dp(4), dp(4));
        libView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> parent, View view, int pos, long id) {
                if (pos < 0 || pos >= items.size()) return;
                MediaServer ms = MediaServer.I;
                // v0.4.0：媒体源列表（歌单/书集）由 MediaServer 接管，点播走它
                if (ms != null && ms.hasMediaList()) {
                    ms.playIndex(pos);
                    return;
                }
                MusicPlayer mp = music();
                if (mp == null) return;
                mp.radio(items.get(pos));
            }
        });
        LinearLayout lvWrap = new LinearLayout(this);
        lvWrap.setOrientation(LinearLayout.VERTICAL);
        lvWrap.setPadding(0, dp(2), 0, 0);   // v0.4.9：间距已由 libHead 承担
        lvWrap.addView(libView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        right.addView(lvWrap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        body.addView(right, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 9f));

        // v0.3.9：灵动岛改全局悬浮窗（IslandOverlay，服务持有）——
        // 覆盖任何界面，app 内不再内嵌一份，避免前台时双图标

        root.addView(body, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
    }

    private View space(int px) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(px, 1));
        return v;
    }

    private MusicPlayer music() {
        MusicPlayer mp = MusicPlayer.I;
        if (mp == null) {
            Toast.makeText(this, "音乐服务未就绪", Toast.LENGTH_SHORT).show();
        }
        return mp;
    }

    /** v0.3.45：按运行时静音态刷新按钮文案/配色（只在状态变化时改，避免每 500ms 重设） */
    private void updateMuteBtn() {
        if (muteBtn == null) {
            return;
        }
        int want = SessionController.isMutedNow(this) ? 1 : 0;
        if (want == muteUiState) {
            return;
        }
        muteUiState = want;
        if (want == 1) {
            muteBtn.setText("🔊 恢复");
            // v0.5.0：激活态用 tertiaryContainer，与 filled/tonal 按钮同一套 M3 体系
            Md3.restyle(muteBtn, this, pal, Md3.ACTIVE);
        } else {
            muteBtn.setText("🔇 静音");
            Md3.restyle(muteBtn, this, pal, Md3.TONAL);
        }
    }

    private void stepVol(int d) {
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        am.setStreamVolume(AudioManager.STREAM_MUSIC,
                Math.max(0, Math.min(max, cur + d)), 0);
        // v0.3.62：与物理音量键统一走仿系统音量条（固件无原生音量面板）
        VolBarOverlay.show(this);
    }

    // ---------------- 轮询刷新 ----------------

    private void refresh() {
        // v0.3.6：时间大字 + 日期星期 + 城市天气（WeatherClient 30 分钟轮询）
        Date now = new Date();
        timeView.setText(hm.format(now));
        String ds = dateFmt.format(now);
        String wx = WeatherClient.last;
        String ct = WeatherClient.city;
        StringBuilder sb = new StringBuilder(ds);
        if (ct.length() > 0) {
            sb.append("  ·  ").append(ct);
        }
        if (wx.length() > 0) {
            sb.append("  ").append(wx);
        }
        String want = sb.toString();
        if (!want.equals(dateWxView.getText().toString())) {
            dateWxView.setText(want);
        }
        // v0.3.6：显示自定义（字号/颜色/背景）每轮套用，设置保存后立即生效
        float ts = AppSettings.timeSize(this);
        if (ts <= 0f) {
            // v0.5.0：与 buildUi 一致（原先这里回退 1/4 屏宽，把刚缩小的时钟又撑回去了）
            ts = getResources().getDisplayMetrics().widthPixels / 5.5f / 3.2f;
        }
        float dSz = AppSettings.dateSize(this);
        if (dSz <= 0f) {
            dSz = 15f;
        }
        timeView.setTextSize(ts);
        timeView.setTextColor(parseColor(AppSettings.timeColor(this), C_TEXT));
        dateWxView.setTextSize(dSz);
        statView.setTextSize(Math.max(12f, dSz - 2f));   // M3 层级：状态行比日期小一档
        // v0.5.0：「小智栏」（左栏状态卡）随时钟大小联动。
        //   · 容器高度：clockPanel 是 wrap_content、状态卡是 weight=1，时钟调大
        //     时钟区自然变高、状态卡自动让出空间，本来就是弹性的；
        //   · 对话记录标题按时间字号的同一比例缩放。
        // v0.5.1：用户反馈「待唤醒」大字跟着时钟变大后占地方 —— 状态大字改为
        //   固定 27sp（≈时钟设成 20 时旧联动公式算出的尺寸），不再随 uiScale 变化。
        //   歌词与对话正文保持固定字号，防止大字号把已调好的 6 行歌词撑出卡片。
        float baseTs = getResources().getDisplayMetrics().widthPixels / 5.5f / 3.2f;
        float uiScale = baseTs > 0 ? ts / baseTs : 1f;
        if (uiScale < 0.75f) uiScale = 0.75f;
        if (uiScale > 1.6f) uiScale = 1.6f;
        final float stateSp = 27f;
        float titleSp = Math.max(11f, Math.min(18f, 13f * uiScale));
        if (lastStateSp != stateSp) {
            stateView.setTextSize(stateSp);
            lastStateSp = stateSp;
        }
        if (lastTitleSp != titleSp) {
            convoTitle.setTextSize(titleSp);
            lastTitleSp = titleSp;
        }
        int dc = parseColor(AppSettings.dateColor(this), C_SUB);
        dateWxView.setTextColor(dc);
        statView.setTextColor(dc);
        clockPanel.setBackgroundColor(parseColor(AppSettings.clockBg(this), 0x00000000));
        // v0.3.9：主界面底色（保存显示设置后下轮 refresh 立即生效）
        bodyRoot.setBackgroundColor(parseColor(AppSettings.bodyBg(this), C_BODY));
        // v0.3.6：设备温度/CPU/内存，2 秒采样一次；设置里可关
        long nowMs = SystemClock.elapsedRealtime();
        if (AppSettings.statsOn(this)) {
            if (nowMs - lastStatsMs >= 2000L) {
                lastStatsMs = nowMs;
                statView.setText(sampleStats());
            }
        } else if (statView.length() > 0) {
            statView.setText("");
        }
        stateView.setText(ScreenBus.state);
        // v0.3.45：静音按钮跟随真实状态（设置里关掉小智时也显示「恢复」）
        updateMuteBtn();
        // v0.3.0：对话历史 —— STT/LLM 值变化即追加，最多保留 CONVO_MAX_LINES 行
        String stt = ScreenBus.stt;
        String llm = ScreenBus.llm;
        if (stt != null && stt.length() > 0 && !stt.equals(lastStt)) {
            lastStt = stt;
            convo.add("我：" + stt);
        }
        if (llm != null && llm.length() > 0 && !llm.equals(lastLlm)) {
            lastLlm = llm;
            convo.add("小智：" + llm);
        }
        // v0.5.2：播放时歌词「直接替换」对话框，停播 / 暂停 / 无歌词时对话原样恢复。
        //   · 行数按 convoSlot 实际高度 / 歌词行高算 —— 时钟调大、区域变矮，行数自动变少；
        //   · 每行按可用宽度截断，避免长句折行把窗口挤爆；
        //   · 只有「真在出声 + 拿得到歌词」才进歌词模式（沿用 v0.4.5 的兜底）。
        MediaServer lms = MediaServer.I;
        MusicPlayer lmp = MusicPlayer.I;
        boolean audioLive = lmp != null && lmp.playing && !lmp.isPaused();
        int rows = lyricRows();
        String panel = (audioLive && lms != null) ? lms.lyricPanel(rows) : null;
        if (panel != null) panel = fitLyricLines(panel, lyricView);
        boolean wantLyric = panel != null && panel.length() > 0;
        if (wantLyric != lyricMode) {
            lyricMode = wantLyric;
            convoScroll.setVisibility(wantLyric ? View.GONE : View.VISIBLE);
            lyricView.setVisibility(wantLyric ? View.VISIBLE : View.GONE);
            convoClearBtn.setVisibility(wantLyric ? View.GONE : View.VISIBLE);
            convoTitle.setText(wantLyric ? "♪ 歌词" : "对话记录");
            lastLyricPanelTick = -1;
            lastLyricRows = -1;
            if (!wantLyric) {
                convoScroll.post(new Runnable() {
                    public void run() {
                        convoScroll.fullScroll(View.FOCUS_DOWN);
                    }
                });
            }
        }
        int ltick = lms == null ? -1 : lms.lyricTick();
        if (wantLyric) {
            if (rows != lastLyricRows || ltick != lastLyricPanelTick
                    || !panel.equals(lyricView.getText().toString())) {
                lastLyricRows = rows;
                lastLyricPanelTick = ltick;
                lyricView.setMaxLines(rows);
                lyricView.setText(panel);
            }
        } else if (lyricView.length() > 0) {
            lyricView.setText("");
        }
        while (convo.size() > CONVO_MAX_LINES) {
            convo.remove(0);
        }
        // v0.3.3：仅内容变化时 setText + 滚底，否则用户拖动回看会被 500ms
        // 轮询不断拉回底部
        String joined = convo.isEmpty() ? "" : TextUtils.join("\n", convo);
        if (joined.length() > 0 && !joined.equals(convoView.getText().toString())) {
            convoView.setText(joined);
            convoScroll.post(new Runnable() {
                public void run() {
                    convoScroll.fullScroll(View.FOCUS_DOWN);
                }
            });
        }

        MusicPlayer mp = MusicPlayer.I;
        boolean playing = mp != null && mp.playing && !mp.isPaused();
        boolean paused = mp != null && mp.playing && mp.isPaused();
        // v0.4.5：播放/暂停复合键 —— 播放中显示「⏸ 暂停」，暂停/停止显示「▶ 播放」
        playBtn.setText(playing ? "⏸ 暂停" : "▶ 播放");
        // v0.4.7：有声书显示「上一集/下一集」，歌曲/电台显示「上一曲/下一曲」
        if (prevBtn != null && nextBtn != null) {
            boolean isBook = lms != null && lms.currentKind() == MediaServer.KIND_BOOK;
            String pv = isBook ? "⏮ 上一集" : "⏮ 上一曲";
            String nx = isBook ? "⏭ 下一集" : "⏭ 下一曲";
            if (!pv.equals(prevBtn.getText().toString())) prevBtn.setText(pv);
            if (!nx.equals(nextBtn.getText().toString())) nextBtn.setText(nx);
        }

        // v0.4.5：进度条 —— 仅在有总时长（歌曲/有声书，非直播电台）时可拖动
        if (seekBar != null) {
            long dur = mp == null ? 0 : mp.durationMs();
            if (dur > 0) {
                seekBar.setEnabled(true);
                if (!seeking) {
                    long pos = mp.playbackPosMs();
                    int pg = (int) Math.max(0, Math.min(1000, pos * 1000L / dur));
                    if (pg != seekBar.getProgress()) seekBar.setProgress(pg);
                }
            } else {
                seekBar.setEnabled(false);
                if (!seeking && seekBar.getProgress() != 0) seekBar.setProgress(0);
            }
        }

        // v0.4.6：列表切换按钮 —— 媒体列表显示「⌂ 电台」，电台页且存有上次列表时
        // 显示同尺寸的「♫ 歌单 / ▤ 节目」，点击可互相切换。
        if (backRadioBtn != null) {
            boolean mediaList = lms != null && lms.hasMediaList();
            boolean savedList = lms != null && lms.hasSavedList();
            String wantText = mediaList ? "⌂ 电台"
                    : (savedList ? (lms.savedListLabel().equals("节目") ? "▤ 节目" : "♫ 歌单") : null);
            int wantVis = wantText != null ? View.VISIBLE : View.GONE;
            if (wantText != null && !wantText.equals(backRadioBtn.getText().toString())) {
                backRadioBtn.setText(wantText);
            }
            if (backRadioBtn.getVisibility() != wantVis) backRadioBtn.setVisibility(wantVis);
        }

        String cur = mp == null ? null : mp.currentTitle();
        if (cur != null ? !cur.equals(lastNow)
                : (lastNow != null || (mp != null && mp.isPaused()))) {
            lastNow = cur;
            nowView.setText(cur == null ? "♪ 未在播放" : "♪ " + cur);
        } else if (cur != null && lastNow == null) {
            lastNow = cur;
            nowView.setText("♪ " + cur);
        }

        // v0.3.26：酷我音乐状态行 —— 曲目 + 「正在播放 / 已暂停 / 已停止」。
        // 修「分不清音乐是暂停还是播放」：屏幕原先只有电台的状态，酷我完全不可见。
        String kuwoTitle = KuwoController.title;
        if (kuwoTitle == null || kuwoTitle.length() == 0) {
            if (lastKuwo != null) {
                lastKuwo = null;
                kuwoView.setText("");
            }
        } else {
            String kuwoState = KuwoController.isPlaying() ? "正在播放"
                    : KuwoController.isPaused() ? "已暂停" : "已停止";
            String kuwoArtist = (KuwoController.artist == null
                    || KuwoController.artist.length() == 0) ? "" : (" - " + KuwoController.artist);
            String kuwoLine = "♫ " + kuwoTitle + kuwoArtist + "（" + kuwoState + "）";
            if (!kuwoLine.equals(lastKuwo)) {
                lastKuwo = kuwoLine;
                kuwoView.setText(kuwoLine);
            }
        }

        // v0.3.12：黄标跟随当前台重画列表。旧实现只在 items 为空时填充一次，
        // 之后 notifyDataSetChanged 再也不调 → 黄标冻死在旧台上：语音换台/next/prev
        // 后播放行已是新台、黄标还停在旧台（2026-10-25 实测复现）。
        if (cur != null ? !cur.equals(lastMarker) : lastMarker != null) {
            lastMarker = cur;
            adapter.notifyDataSetChanged();
        }

        // 列表填充：首次就绪，或电台数量变化（radio.json 重载过）→ 重填
        if (ScreenBus.musicReady && mp != null
                && ScreenBus.musicTick != lastMusicTick
                && (items.isEmpty() || items.size() != mp.radioNames().size())) {
            refreshList();
        }
        // v0.4.0：媒体源（歌单/书集）列表变化 → 立即重填右栏
        if (ScreenBus.mediaTick != lastMediaTick) {
            refreshList();
        }
    }

    /**
     * v0.5.2：歌词窗口行数 = 对话区实际可用高度 / 单行高度。
     * 不写死 6 排：时钟调大、区域变矮就少显示几排，反之多显示几排。
     * 首帧还没 layout 完时退回 6 排，下一轮 500ms 轮询会立刻纠正。
     */
    private int lyricRows() {
        int h = convoSlot == null ? 0 : convoSlot.getHeight();
        if (h <= 0) h = lyricView.getHeight();
        if (h <= 0) return 6;
        int lh = Math.max(1, lyricView.getLineHeight());
        int rows = h / lh;
        if (rows < 3) rows = 3;
        if (rows > 24) rows = 24;
        return rows;
    }

    /** v0.5.2：逐行按可用宽度截断，防止长歌词折行后把窗口撑过可用行数。 */
    private static String fitLyricLines(String panel, TextView tv) {
        if (panel == null || tv == null) return panel;
        int w = tv.getWidth() - tv.getPaddingLeft() - tv.getPaddingRight();
        if (w <= 0) return panel;                 // 未 layout：原样，下轮再修
        android.text.TextPaint p = tv.getPaint();
        if (p == null) return panel;
        float ellipsis = p.measureText("…");
        String[] ls = panel.split("\n", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ls.length; i++) {
            String s = ls[i];
            if (p.measureText(s) > w) {
                int n = p.breakText(s, true, Math.max(1f, w - ellipsis), null);
                if (n < 1) n = 1;
                s = s.substring(0, Math.min(n, s.length())) + "…";
            }
            if (i > 0) sb.append('\n');
            sb.append(s);
        }
        return sb.toString();
    }

    /** v0.3.6：hex 颜色解析（#RRGGBB / #AARRGGBB），无效返回 def */
    private static int parseColor(String s, int def) {
        if (s == null || s.length() == 0) {
            return def;
        }
        try {
            return Color.parseColor(s.startsWith("#") ? s : "#" + s);
        } catch (Throwable t) {
            return def;
        }
    }

    /** v0.3.6：采样 CPU 占用（/proc/stat 差分）+ 内存 + 温度 */
    private String sampleStats() {
        // CPU：/proc/stat 首行 cpu  user nice system idle iowait irq softirq ...
        long[] cur = readProcStat();
        int cpuPct = -1;
        if (cur != null && lastCpuTotal > 0) {
            long dTotal = cur[0] - lastCpuTotal;
            long dIdle = cur[1] - lastCpuIdle;
            if (dTotal > 0) {
                cpuPct = (int) ((dTotal - dIdle) * 100 / dTotal);
            }
        }
        if (cur != null) {
            lastCpuTotal = cur[0];
            lastCpuIdle = cur[1];
        }
        // 内存：ActivityManager.MemoryInfo
        int memPct = -1;
        try {
            android.app.ActivityManager.MemoryInfo mi =
                    new android.app.ActivityManager.MemoryInfo();
            android.app.ActivityManager am = (android.app.ActivityManager)
                    getSystemService(Context.ACTIVITY_SERVICE);
            am.getMemoryInfo(mi);
            if (mi.totalMem > 0) {
                memPct = (int) ((mi.totalMem - mi.availMem) * 100 / mi.totalMem);
            }
        } catch (Throwable ignore) {
        }
        // 温度：thermal_zone0（毫摄氏度）→ 失败回退电池温度
        double temp = readThermalTemp();
        StringBuilder sb = new StringBuilder();
        if (cpuPct >= 0) {
            sb.append("CPU ").append(cpuPct).append("%");
        }
        if (memPct >= 0) {
            if (sb.length() > 0) {
                sb.append("  ·  ");
            }
            sb.append("内存 ").append(memPct).append("%");
        }
        if (temp > -50) {
            if (sb.length() > 0) {
                sb.append("  ·  ");
            }
            sb.append((int) Math.round(temp)).append("°C");
        }
        return sb.length() == 0 ? "" : sb.toString();
    }

    /** @return {total, idle}，失败 null */
    private long[] readProcStat() {
        try {
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.FileReader("/proc/stat"), 256);
            String line = r.readLine();
            r.close();
            if (line == null || !line.startsWith("cpu ")) {
                return null;
            }
            String[] p = line.split("\\s+");
            long total = 0, idle = 0;
            for (int i = 1; i < p.length; i++) {
                long v = Long.parseLong(p[i]);
                total += v;
                if (i == 4 || i == 5) { // idle + iowait
                    idle += v;
                }
            }
            return new long[]{total, idle};
        } catch (Throwable t) {
            return null;
        }
    }

    /** 温度：优先 CPU 温区（type 含 cpu），回退 zone0 / 电池温度；读不到返回 -100 */
    private double readThermalTemp() {
        // v0.3.6：zone0 是 SoC 综合温区（mtktswmt），CPU 核温在 mtktscpu —— 先扫 type
        java.io.File tzDir = new java.io.File("/sys/class/thermal");
        java.io.File[] zones = tzDir.listFiles();
        if (zones != null) {
            String best = null, fallback = null;
            for (java.io.File z : zones) {
                if (!z.getName().startsWith("thermal_zone")) {
                    continue;
                }
                try {
                    java.io.BufferedReader tr = new java.io.BufferedReader(
                            new java.io.FileReader(
                                    new java.io.File(z, "type")), 64);
                    String type = tr.readLine();
                    tr.close();
                    java.io.File tempF = new java.io.File(z, "temp");
                    if (type != null && type.contains("cpu")) {
                        best = tempF.getAbsolutePath();
                    } else if (fallback == null) {
                        fallback = tempF.getAbsolutePath();
                    }
                } catch (Throwable ignore) {
                }
            }
            String pick = best != null ? best : fallback;
            if (pick != null) {
                double v = readMilliTemp(pick);
                if (v > -50) {
                    return v;
                }
            }
        }
        try {
            android.content.Intent bat = registerReceiver(null,
                    new android.content.IntentFilter(
                            android.content.Intent.ACTION_BATTERY_CHANGED));
            if (bat != null) {
                int t = bat.getIntExtra("temperature", -999);
                if (t > -200) {
                    return t / 10.0;
                }
            }
        } catch (Throwable ignore) {
        }
        return -100;
    }

    private static double readMilliTemp(String path) {
        try {
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.FileReader(path), 64);
            String s = r.readLine();
            r.close();
            double v = Double.parseDouble(s.trim());
            if (v > 1000) {
                v /= 1000;
            }
            if (v > -20 && v < 120) {
                return v;
            }
        } catch (Throwable ignore) {
        }
        return -100;
    }

    /** v0.3.6：点击日期天气行 → 未来几天预报弹窗 */
    private void showForecast() {
        String[] fc = WeatherClient.forecast;
        StringBuilder sb = new StringBuilder();
        for (String s : fc) {
            if (sb.length() > 0) {
                sb.append("\n");
            }
            sb.append(s);
        }
        if (sb.length() == 0) {
            sb.append("暂无预报数据");
        }
        String title = WeatherClient.city.length() > 0
                ? "天气预报 · " + WeatherClient.city : "天气预报";
        new android.app.AlertDialog.Builder(ScreenUI.this)
                .setTitle(title)
                .setMessage(sb.toString())
                .setPositiveButton("关闭", null)
                .show();
    }

    private void refreshList() {
        MediaServer ms = MediaServer.I;
        // v0.4.0：媒体源（歌单/书集）有列表时优先显示，标题随之切换；
        // 否则回退到本地电台列表（无服务端也始终可用）。
        if (ms != null && ms.hasMediaList()) {
            List<String> disp = new ArrayList<String>();
            for (MediaServer.Entry e : ms.listEntries()) disp.add(e.display);
            items = disp;
            libTitle.setText(ms.listTitle());
        } else {
            MusicPlayer mp = MusicPlayer.I;
            if (mp == null) return;
            items = new ArrayList<String>(mp.radioNames());
            libTitle.setText("电台 " + items.size() + " 个");
        }
        lastMusicTick = ScreenBus.musicTick;
        lastMediaTick = ScreenBus.mediaTick;
        adapter.notifyDataSetChanged();
        // v0.6.6：播放项变了就把它滚进可视区（章节动辄 200 集，正在播的那集常在屏幕外）
        if (ms != null && ms.hasMediaList()) {
            String sig = ms.listTitle() + "|" + items.size() + "|"
                    + (items.isEmpty() ? "" : items.get(0));
            if (!sig.equals(lastListSig)) {   // 换书/翻页 → 重新对齐
                lastListSig = sig;
                lastScrolledIdx = -2;
            }
            int cur = ms.currentEntryIndex();
            if (cur >= 0 && cur != lastScrolledIdx) {
                lastScrolledIdx = cur;
                scrollListTo(cur);
            }
        } else {
            lastListSig = null;
            lastScrolledIdx = -2;
        }
    }

    /**
     * v0.6.6：把第 idx 项滚到列表中间。ListView 没有「滚动到居中」的 API，
     * 用 smoothScrollToPositionFromTop + 半个可视高度做偏移；行高优先取真实子项。
     */
    private void scrollListTo(final int idx) {
        if (libView == null) {
            return;
        }
        libView.post(new Runnable() {
            public void run() {
                try {
                    int h = libView.getHeight();
                    int row = libView.getChildCount() > 0
                            ? libView.getChildAt(0).getHeight() : dp(44);
                    int off = Math.max(0, h / 2 - row / 2);
                    libView.smoothScrollToPositionFromTop(idx, off, 180);
                } catch (Throwable t) {
                    try {
                        libView.setSelection(idx);
                    } catch (Throwable ignore) {
                    }
                }
            }
        });
    }

    private class LibAdapter extends BaseAdapter {
        public int getCount() {
            return items.size();
        }

        public Object getItem(int position) {
            return items.get(position);
        }

        public long getItemId(int position) {
            return position;
        }

        public View getView(int position, View convertView, ViewGroup parent) {
            TextView tv = (TextView) convertView;
            if (tv == null) {
                tv = new TextView(ScreenUI.this);
                tv.setTextColor(C_TEXT);
                Md3.type(tv, Md3.BODY_L);
                tv.setPadding(dp(16), dp(10), dp(16), dp(10));
                tv.setSingleLine(true);
                tv.setEllipsize(TextUtils.TruncateAt.END);
            }
            String s = items.get(position);
            // v0.4.6：媒体列表（歌单/章节）按 MediaServer 的当前项下标精确高亮。
            // 旧逻辑拿 mp.currentTitle()（干净标题）去 equals display（带「1. 」序号），
            // 永远匹配不上 —— 所以「正在播放」从来没突出显示过。
            boolean isCur;
            MediaServer ms = MediaServer.I;
            if (ms != null && ms.hasMediaList()) {
                isCur = position == ms.currentEntryIndex();
            } else {
                MusicPlayer mp = MusicPlayer.I;
                String cur = mp == null ? null : mp.currentTitle();
                isCur = cur != null && cur.equals(s);
            }
            if (isCur) {
                tv.setText("▶ " + s);
                tv.setTextColor(pal.onPrimaryContainer);
                tv.setBackground(Md3.shape(pal.primaryContainer, dp(12), 0, 0));
            } else {
                tv.setText(s);
                tv.setTextColor(C_TEXT);
                tv.setBackground(null);   // 透明，露出容器的 M3 圆角面
            }
            return tv;
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, android.view.KeyEvent event) {
        if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP
                || keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) {
            // v0.3.62：固件无系统音量面板，自绘音量条。
            // v0.3.65：统一走 VolBarOverlay.adjustAndShow，与全局 MediaSession 路径去重，避免一次按键变两档。
            int dir = keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP
                    ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER;
            VolBarOverlay.adjustAndShow(this, dir);
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }
}
