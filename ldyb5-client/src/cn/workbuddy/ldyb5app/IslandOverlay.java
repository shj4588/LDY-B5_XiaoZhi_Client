package cn.workbuddy.ldyb5app;

import android.content.Context;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

/**
 * v0.3.9：灵动岛全局悬浮窗 —— 挂在前台服务上的系统级悬浮小机器人。
 *
 * · 覆盖任何界面（小智 app / 桌面 / 其他 app 之上），默认顶部居中
 * · FLAG_NOT_TOUCHABLE：完全不接收触摸，不影响下层操作（连点进设置等）
 * · 小智连接期间（连接/聆听/说话）常驻，断开（待唤醒）消失
 * · 心情同步状态/回复内容；眨眼 + 摇头晃脑
 * · 由 Ldyb5ClientService 持有生命周期：onCreate 挂载，onDestroy 摘除
 * · 需 SYSTEM_ALERT_WINDOW（targetSdk 22 → 安装时自动授予）
 *
 * v0.3.10：
 * · 大小可调（AppSettings.islandSize，48~192dp），setSizeDp 即时生效
 * · 预览模式：设置页打开期间强制显示（哪怕待唤醒），方便拖动大小时间时观察
 *
 * v1.3.51：
 * · 透明度可调（AppSettings.islandAlpha，0.2~1.0），setAlpha 即时生效
 * · 位置可拖动：仅预览模式（设置页打开时）接收触摸 —— 平时保持
 *   NOT_TOUCHABLE，绝不抢下层的点击/通知栏下拉；拖完位置存
 *   AppSettings.islandX/Y（px），重启后保持
 *
 * v0.6.2：
 * · 显示区与触摸区分开 —— 拆成两个窗口：
 *     ① 显示窗口 view：完整 16:9，恒 NOT_TOUCHABLE，只画不摸；
 *     ② 触摸窗口 touchView：透明空 View，宽 = 显示宽/4 居中一条，
 *        高度整条，只有它可点击/拖动。
 *   于是鱼身两侧（占 3/4 宽）的点击直接落到后面的应用，不再误触。
 *   拖动时两个窗口同步位移（syncTouchLP），拖完仍存 islandX/Y。
 */
public final class IslandOverlay {

    private static final String TAG = "L5CLIENT";
    // TYPE_APPLICATION_OVERLAY = 2038（API26+）；老系统用 TYPE_PHONE
    private static final int TYPE_OVERLAY = 2038;
    private static final String PREVIEW_STATE = "预览";

    private static RobotIsland view;
    /** v0.6.2：触摸热区窗口（透明空 View，只有它接收触摸） */
    private static View touchView;
    private static WindowManager wm;
    private static WindowManager.LayoutParams lp;
    private static WindowManager.LayoutParams tlp;
    /** v0.6.2：热区宽度 = 显示宽度的 1/4（居于正中），最小 28dp 保底 */
    private static final int TOUCH_W_DIV = 4;
    private static final int TOUCH_W_MIN_DP = 28;
    private static Context ctx;
    private static String lastState = null;
    private static String lastLlm = null;
    private static boolean lastOn = false;
    private static boolean preview = false;   // v0.3.10：设置页预览中
    /** v0.5.4g：互动模式开启（平时也可拖动/点击，不再强制 NOT_TOUCHABLE） */
    private static boolean interactOn = false;
    /** v0.5.4：当前生效外观的描述，供设置页显示 */
    private static String skinStatus = "默认（未加载）";
    // v0.5.4e：待机常驻 / 人声驱动 的上次值（开关变化也触发重 apply）
    private static boolean lastIdleAlways = false;
    private static boolean lastVoiceDriven = false;
    private static boolean lastVoiceRecent = false;
    private static boolean lastSpeaking = false;
    /** v0.6.4：上次的媒体种类（音乐/有声书/电台），变化时换专属动作 */
    private static int lastMediaKind = MusicPlayer.K_NONE;
    /** 距离上次真人声多久之内算「正在听人说话」（ms） */
    private static final long VOICE_RECENT_MS = 1500L;
    /** v0.6.11：本次「聆听中」会话起点 —— 人声取证窗口的起点，会话内听到过人声就一直算在听 */
    private static long listenEnterAt = 0L;

    /** v1.3.51：拖动态 —— 按下时的触点与窗口原点 */
    private static float dragTouchX, dragTouchY;
    private static int dragOrigX, dragOrigY;
    private static boolean dragging;
    private static boolean dragStarted;   // v0.5.4g：本次手势是否已进入真拖动

    private static final Handler h = new Handler(Looper.getMainLooper());
    /** v0.5.4g：状态兜底轮询间隔（主动 notify 为主，轮询仅兜底漏网的性能/静态变化） */
    private static final long POLL_MS = 150L;
    private static final Runnable poll = new Runnable() {
        public void run() {
            tick();
            h.postDelayed(this, POLL_MS);
        }
    };

    private IslandOverlay() {
    }

    /** 挂载悬浮窗（幂等；失败只警告不崩服务） */
    public static void start(Context c) {
        if (view != null) {
            return;
        }
        try {
            ctx = c.getApplicationContext();
            wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) {
                return;
            }
            view = new RobotIsland(ctx);
            reloadSkin(c);   // v0.5.4：启动时读一次外观包（未开启 / 空目录 / 失败 → 默认）
            int type = android.os.Build.VERSION.SDK_INT >= 26
                    ? TYPE_OVERLAY : WindowManager.LayoutParams.TYPE_PHONE;
            interactOn = AppSettings.islandInteract(ctx);   // v0.5.4g
            int size = dp(AppSettings.islandSize(ctx));
            // v0.6.1：素材是 16:9 宽屏，窗口也按 16:9 —— 否则按高度缩满时
            //   宽度算出 1.78×高、超出正方形窗口左右各裁 39%，带文字气泡的动画被砍。
            //   高度仍用 islandSize（鱼的高度不变），宽度等比放大。
            int sw = size * 16 / 9;
            // v0.6.2：显示窗口只画不摸 —— 恒 NOT_TOUCHABLE，触摸全交给下面的热区窗口
            int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            lp = new WindowManager.LayoutParams(sw, size, type, flags, PixelFormat.TRANSLUCENT);
            // v1.3.51：位置可拖动 → 改用 TOP|START + 绝对坐标（原来是 TOP|CENTER）
            lp.gravity = Gravity.TOP | Gravity.START;
            applyStoredPos();
            view.setAlpha(AppSettings.islandAlpha(ctx));   // v1.3.51：透明度

            // v0.6.2：触摸热区窗口 —— 透明空 View，仅中间 1/4 宽可摸
            touchView = new View(ctx);
            touchView.setOnTouchListener(touchListener);   // v1.3.51/v0.5.4g：拖动/点击
            int tflags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
            boolean touchable = interactOn || preview;
            if (!touchable) {
                tflags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            }
            tlp = new WindowManager.LayoutParams(1, size, type, tflags, PixelFormat.TRANSLUCENT);
            tlp.gravity = Gravity.TOP | Gravity.START;
            syncTouchLP();

            wm.addView(view, lp);
            wm.addView(touchView, tlp);
            lastState = null;
            lastLlm = null;
            h.post(poll);
            Log.i(TAG, "island overlay attached size=" + AppSettings.islandSize(ctx)
                    + "dp alpha=" + AppSettings.islandAlpha(ctx)
                    + " pos=(" + lp.x + "," + lp.y + ")"
                    + " touch=" + tlp.width + "x" + tlp.height
                    + "@(" + tlp.x + "," + tlp.y + ") touchable=" + touchable);
        } catch (Throwable t) {
            Log.w(TAG, "island overlay attach failed: " + t);
            // v0.6.2：两层窗口可能只挂上了一层 —— 回滚干净，别留孤儿热区
            try {
                if (touchView != null && wm != null) {
                    wm.removeView(touchView);
                }
            } catch (Throwable ignore) {
            }
            try {
                if (view != null && wm != null) {
                    wm.removeView(view);
                }
            } catch (Throwable ignore) {
            }
            view = null;
            touchView = null;
            wm = null;
            lp = null;
            tlp = null;
        }
    }

    /**
     * v0.5.4：重新读取自定义外观包。
     * 服务 start() 时调一次（= 用户说的「重启应用就替换」）；设置页开关切换 /
     * 「重新加载」也调它，免重启。开关关闭 / 目录为空 / 解码失败 → setSkin(null)
     * 回退内置机器人，绝不因为一份坏外观把灵动岛搞没。
     */
    public static void reloadSkin(final Context c) {
        final Context ac = c == null ? ctx : c.getApplicationContext();
        if (ac == null) return;
        Runnable job = new Runnable() {
            public void run() {
                if (!AppSettings.islandSkinOn(ac)) {
                    skinStatus = "默认（自定义外观未开启）";
                    if (view != null) {
                        view.setSkin(null);
                        view.invalidate();
                    }
                    return;
                }
                try {
                    RobotSkin s = RobotSkin.load(ac);
                    skinStatus = s.status;
                    if (view != null) {
                        view.setSkin(s.valid ? s : null);
                        view.invalidate();
                    }
                    Log.i(TAG, "robot skin: " + s.status);
                } catch (Throwable t) {
                    skinStatus = "默认（加载异常：" + t + "）";
                    if (view != null) {
                        view.setSkin(null);
                        view.invalidate();
                    }
                    Log.w(TAG, "robot skin reload failed: " + t);
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) job.run();
        else h.post(job);
    }

    /** 设置页显示：当前生效的是自定义还是默认、以及原因 */
    public static String skinStatus() {
        return skinStatus;
    }

    /**
     * v0.3.46：立刻刷新一次显隐（并重置轮询节奏）。
     * 静音/恢复要求图标当场消失或出现，不能等那 500ms 轮询。
     */
    public static void refreshNow() {
        h.removeCallbacks(poll);
        tick();
        h.postDelayed(poll, POLL_MS);
    }

    /**
     * v0.5.4g：状态刚变化就主动刷一次动画——说话/待机切换不再等轮询，零延迟。
     * 可从任意线程调用（SessionController 的音频/工作线程），内部 post 到主线程。
     */
    public static void notifyState() {
        if (view == null || ctx == null) {
            return;
        }
        h.post(new Runnable() {
            public void run() {
                tick();
            }
        });
    }

    /** 摘除悬浮窗 */
    public static void stop() {
        h.removeCallbacks(poll);
        try {
            if (touchView != null && wm != null) {
                wm.removeView(touchView);   // v0.6.2：热区窗口先摘
            }
        } catch (Throwable ignore) {
        }
        try {
            if (view != null && wm != null) {
                wm.removeView(view);
            }
        } catch (Throwable ignore) {
        }
        view = null;
        touchView = null;
        wm = null;
        lp = null;
        tlp = null;
        preview = false;
    }

    /**
     * v0.3.10：调整图标大小（dp）—— 设置页拖动条实时调用。
     * 改 LayoutParams + updateViewLayout，RobotIsland.onDraw 按新尺寸重绘。
     * v1.3.51：用户没拖过位置时顺手重新居中（大小变了，老中点会偏）。
     */
    public static void setSizeDp(int dp) {
        if (view == null || wm == null || lp == null) {
            return;
        }
        try {
            boolean wasAuto = AppSettings.islandX(ctx) < 0;
            // v0.6.1：宽度按 16:9 随高度等比（与 start() 一致），避免调大小后又变正方形裁字幕
            lp.height = dp(dp);
            lp.width = lp.height * 16 / 9;
            if (wasAuto) {
                centerX(lp);
            } else {
                clampPos(lp);
            }
            updateViews();   // v0.6.2：显示层 + 热区层一起更新（热区随宽度重算）
        } catch (Throwable t) {
            Log.w(TAG, "island resize failed: " + t);
        }
    }

    /**
     * v1.3.51：调整图标透明度（0.2~1.0）—— 设置页拖动条实时调用。
     */
    public static void setAlpha(float a) {
        if (view == null) {
            return;
        }
        try {
            view.setAlpha(Math.max(0.2f, Math.min(1f, a)));
        } catch (Throwable t) {
            Log.w(TAG, "island alpha failed: " + t);
        }
    }

    /** v1.3.51：恢复默认位置（顶部居中）—— 设置页「重置位置」按钮 */
    public static void resetPosition() {
        if (view == null || wm == null || lp == null || ctx == null) {
            return;
        }
        try {
            AppSettings.clearIslandPos(ctx);
            centerX(lp);
            lp.y = dp(4);
            updateViews();   // v0.6.2：热区一起回到中间
            Log.i(TAG, "island pos reset -> top-center");
        } catch (Throwable t) {
            Log.w(TAG, "island pos reset failed: " + t);
        }
    }

    /** 当前窗口坐标（调试/日志用） */
    public static String posInfo() {
        return (lp == null) ? "na" : ("(" + lp.x + "," + lp.y + ")");
    }

    /**
     * v0.3.10：预览开关 —— 设置页打开时置 true：强制显示图标（哪怕待唤醒），
     * 关闭设置页置 false：恢复按 ScreenBus 状态自动显隐。
     * v1.3.51：预览同时切换可触摸性 —— 只有预览期（设置页里）才收拖动，
     * 平时 NOT_TOUCHABLE，绝不抢下层的点击和通知栏下拉。
     */
    public static void setPreview(boolean on) {
        if (preview == on) {
            return;
        }
        preview = on;
        if (touchView != null && wm != null && tlp != null) {
            // v0.5.4g：互动开启时，退出预览也要保持可触摸
            // v0.6.2：只切热区窗口的 flags，显示窗口恒 NOT_TOUCHABLE
            applyTouchable();
        }
        lastState = null;   // 迫使下一 tick 重新 apply
        h.post(poll);
    }

    /**
     * v0.5.4g：互动开关 —— 开启后平时也能拖动大肥鱼、点击播互动动画。
     * 与预览模式共用「可触摸」标志：任一开启即可接收触摸。
     */
    public static void setInteract(boolean on) {
        interactOn = on;
        if (touchView == null || wm == null || tlp == null) {
            return;
        }
        applyTouchable();
        Log.i(TAG, "island interact=" + interactOn + " -> touchable="
                + (interactOn || preview));
    }

    /** v0.6.2：热区窗口的可触摸开关（互动/预览任一开启 → 收事件） */
    private static void applyTouchable() {
        if (touchView == null || wm == null || tlp == null) {
            return;
        }
        try {
            boolean touchable = interactOn || preview;
            tlp.flags = touchable
                    ? (tlp.flags & ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
                    : (tlp.flags | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
            syncTouchLP();   // v0.6.2：预览 → 整条热区；退出预览 → 收回中间 1/4
            wm.updateViewLayout(touchView, tlp);
        } catch (Throwable t) {
            Log.w(TAG, "island touchable toggle failed: " + t);
        }
    }

    /** v1.3.51/v0.5.4g：拖动支持 —— 预览期或互动开启时能收到事件 */

    private static final View.OnTouchListener touchListener =
            new View.OnTouchListener() {
        public boolean onTouch(View v, MotionEvent e) {
            if (wm == null || lp == null) {
                return false;
            }
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    dragTouchX = e.getRawX();
                    dragTouchY = e.getRawY();
                    dragOrigX = lp.x;
                    dragOrigY = lp.y;
                    dragging = true;
                    dragStarted = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (!dragging) {
                        return false;
                    }
                    // v0.5.4g：移动超过阈值才算真拖动 → 播「被拎起悬空」动画
                    if (!dragStarted && interactOn
                            && (Math.abs(e.getRawX() - dragTouchX) > 12f
                                || Math.abs(e.getRawY() - dragTouchY) > 12f)) {
                        dragStarted = true;
                        if (view != null) view.drag();
                    }
                    lp.x = (int) (dragOrigX + (e.getRawX() - dragTouchX));
                    lp.y = (int) (dragOrigY + (e.getRawY() - dragTouchY));
                    clampPos(lp);
                    // v0.6.2：显示层跟手的同时把热区搬到同样的中心
                    updateViews();
                    return true;
                case MotionEvent.ACTION_UP:
                    if (dragging) {
                        dragging = false;
                        AppSettings.setIslandPos(ctx, lp.x, lp.y);
                        // v0.5.4g：几乎没移动 = 点击 → 播互动动画；真拖动了只存位置
                        float dx = e.getRawX() - dragTouchX;
                        float dy = e.getRawY() - dragTouchY;
                        if (dragStarted) {
                            if (view != null) view.stopDrag();
                            Log.i(TAG, "island DRAG end -> stopDrag");
                        } else if (interactOn && Math.abs(dx) < 12f && Math.abs(dy) < 12f) {
                            if (view != null) {
                                view.poke();
                            }
                            Log.i(TAG, "island TAP -> poke");
                        }
                        dragStarted = false;
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    if (dragStarted && view != null) view.stopDrag();
                    dragging = false;
                    dragStarted = false;
                    return true;
                default:
                    return false;
            }
        }
    };

    /** 状态变化才 apply，500ms 轮询足够（ScreenBus 是 volatile 直读） */
    private static void tick() {
        if (view == null || ctx == null) {
            return;
        }
        String s = preview ? PREVIEW_STATE
                : (ScreenBus.state == null ? "" : ScreenBus.state);
        String llm = preview ? null : ScreenBus.llm;   // 预览固定「注视」表情
        boolean on = AppSettings.islandOn(ctx);
        boolean idleAlways = AppSettings.islandIdleAlways(ctx);
        boolean voiceDriven = AppSettings.islandVoiceDriven(ctx);
        // v0.6.11：进入「聆听中」时记录会话起点（人声取证窗口起点）
        if ("聆听中".equals(s) && !"聆听中".equals(lastState)) {
            listenEnterAt = android.os.SystemClock.elapsedRealtime();
        }
        // v0.6.11：本次聆听会话内听到过真人声就一直算「在听」，整个聆听态持续播聆听动画；
        // 旧逻辑只认最近 1.5s，聆听动画播到一半就被降级回待机。
        boolean voiceRecent = voiceDriven && "聆听中".equals(s)
                && SessionController.lastUserVoiceAt >= listenEnterAt
                && listenEnterAt > 0;
        // v0.5.4g：本地喇叭是否还在播 TTS 尾巴（tts stop 后状态已切 LISTENING，但话没说完）
        boolean speaking = SessionController.ttsAudioStillPlaying();
        // v0.6.4：正在播什么（K_SONG/K_BOOK/K_RADIO；没播 = K_NONE）
        int mediaKind = MusicPlayer.playingKind();
        if (!s.equals(lastState) || !String.valueOf(llm).equals(String.valueOf(lastLlm))
                || on != lastOn || idleAlways != lastIdleAlways
                || voiceDriven != lastVoiceDriven || voiceRecent != lastVoiceRecent
                || speaking != lastSpeaking || mediaKind != lastMediaKind) {
            lastState = s;
            lastLlm = llm;
            lastOn = on;
            lastIdleAlways = idleAlways;
            lastVoiceDriven = voiceDriven;
            lastVoiceRecent = voiceRecent;
            lastSpeaking = speaking;
            if (mediaKind != lastMediaKind) {
                Log.i(TAG, "island media kind -> " + mediaKind
                        + " (1=song 2=radio 3=book, -1=none)");
            }
            lastMediaKind = mediaKind;
            view.apply(s, llm, on, idleAlways, voiceDriven, voiceRecent, speaking, mediaKind);
        }
    }

    // ---------------- v1.3.51：位置工具 ----------------

    /**
     * v0.6.2：按显示窗口的几何重算热区窗口 —— 宽度取 1/4 居中、等高、同 y。
     * 只改 tlp 字段，提交由 updateViews() 统一做。
     */
    private static void syncTouchLP() {
        if (lp == null || tlp == null) {
            return;
        }
        int tw = lp.width / TOUCH_W_DIV;
        // v0.6.2：设置页预览时整条可拖（正在调外观/大小，误触无所谓）；平时只留中间 1/4
        if (preview) {
            tw = lp.width;
        }
        int minPx = 0;
        if (ctx != null) {
            try {
                minPx = dp(TOUCH_W_MIN_DP);
            } catch (Throwable ignore) {
            }
        }
        if (tw < minPx) {
            tw = minPx;                 // 鱼很小时也留一条能捏住的热区
        }
        if (tw > lp.width) {
            tw = lp.width;
        }
        tlp.width = tw;
        tlp.height = lp.height;
        // 热区在显示区正中：左右各留 (宽-热区宽)/2，可摸的只有中间一条
        tlp.x = lp.x + (lp.width - tw) / 2;
        tlp.y = lp.y;
    }

    /** v0.6.2：提交两个窗口的新几何（拖动 / 改大小 / 重置位置都走这里） */
    private static void updateViews() {
        if (wm == null || lp == null) {
            return;
        }
        try {
            if (view != null) {
                wm.updateViewLayout(view, lp);
            }
        } catch (Throwable t) {
            Log.w(TAG, "island display update failed: " + t);
        }
        if (touchView != null && tlp != null) {
            syncTouchLP();
            try {
                wm.updateViewLayout(touchView, tlp);
            } catch (Throwable t) {
                Log.w(TAG, "island touch update failed: " + t);
            }
        }
    }

    /** 应用存储的位置；未设置（-1）= 默认顶部居中 */
    private static void applyStoredPos() {
        int sx = AppSettings.islandX(ctx);
        int sy = AppSettings.islandY(ctx);
        if (sx < 0 || sy < 0) {
            centerX(lp);
            lp.y = dp(4);
        } else {
            lp.x = sx;
            lp.y = sy;
            clampPos(lp);
        }
    }

    /** 水平居中（用当前 lp.width） */
    private static void centerX(WindowManager.LayoutParams p) {
        p.x = (screenW() - p.width) / 2;
    }

    /** 夹在屏幕内（允许伸进状态栏区，但不整个跑出屏幕） */
    private static void clampPos(WindowManager.LayoutParams p) {
        int sw = screenW();
        int sh = screenH();
        if (p.x < -p.width / 2) {
            p.x = -p.width / 2;
        }
        if (p.x > sw - p.width / 2) {
            p.x = sw - p.width / 2;
        }
        if (p.y < -p.height / 2) {
            p.y = -p.height / 2;
        }
        if (p.y > sh - p.height / 2) {
            p.y = sh - p.height / 2;
        }
    }

    private static int screenW() {
        return ctx.getResources().getDisplayMetrics().widthPixels;
    }

    private static int screenH() {
        return ctx.getResources().getDisplayMetrics().heightPixels;
    }

    private static int dp(double v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5);
    }
}
