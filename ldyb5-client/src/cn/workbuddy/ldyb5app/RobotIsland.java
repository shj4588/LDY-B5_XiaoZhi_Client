package cn.workbuddy.ldyb5app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;

import android.os.SystemClock;
import android.view.View;

/**
 * v0.3.9：灵动岛小智机器人 —— 小智聆听/说话/连接时屏幕顶部中央的小图标。
 *
 * 全程序化绘制（无图片资源），「一个会动的小图标」：
 *   · v0.3.10：透明底无外框（按反馈去掉方形圆角底），只画机器人本身；
 *     白脸加一圈细深色描边，保证浅色主界面背景下也看得见
 *   · 机器人脸：白圆头 + 天线小球；会眨的眼睛；摇头晃脑（正弦摆动 + 轻颠）
 *   · 心情同步小智状态/回复内容：happy(开心) / smile(微笑) / sad(难过) /
 *     listen(注视) / think(思考)；嘴巴为静态弧线，不做开合动画
 * 空闲（待唤醒）自动隐藏；可在设置里整体关闭、拖动调大小。
 */
public class RobotIsland extends View {

    private static final long FRAME_MS = 33; // ≈30fps
    private static final int C_FACE = 0xFFFFFFFF;
    private static final int C_EYE = 0xFF16222C;
    private static final int C_BALL = 0xFFF7CF4E;
    private static final int C_TEAR = 0xFF6EC6FF;

    private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path curve = new Path();

    /** v0.5.4：自定义外观包；null = 内置程序化机器人 */
    private RobotSkin skin = null;
    // 动画参数（外观包的 skin.json 可覆盖；缺省与内置机器人节奏完全一致）
    private float blinkPeriod = 3.4f;
    private float swayHzNorm = 1.6f, swayHzHappy = 2.6f;
    private float swayAmpNorm = 0.08f, swayAmpThink = 0.05f;
    private float bobDp = 1.5f, ballBounceDp = 2.5f;

    private String state = "";
    private String mood = "listen"; // happy/smile/sad/listen/think
    private boolean enabled = true;
    private boolean visible = false;
    private float appear = 0f;

    private final Runnable loop = new Runnable() {
        public void run() {
            tick();
            invalidate();
            postDelayed(this, FRAME_MS);
        }
    };

    public RobotIsland(Context c) {
        super(c);
        setVisibility(GONE);
    }

    /**
     * v0.5.4：注入自定义外观包；null / invalid 一律回退内置机器人。
     * 动画参数也随外观包的 skin.json 覆盖，保证两种渲染器同节奏。
     */
    public void setSkin(RobotSkin s) {
        skin = (s != null && s.valid) ? s : null;
        RobotSkin k = skin;
        blinkPeriod = k == null ? 3.4f : k.blinkPeriod;
        swayHzNorm = k == null ? 1.6f : k.swayHz;
        swayHzHappy = k == null ? 2.6f : k.happySwayHz;
        swayAmpNorm = k == null ? 0.08f : k.swayAmp;
        swayAmpThink = k == null ? 0.05f : k.thinkSwayAmp;
        bobDp = k == null ? 1.5f : k.bobDp;
        ballBounceDp = k == null ? 2.5f : k.ballBounceDp;
        invalidate();
    }

    /** v0.5.4g：被点击 —— 转发给外观包播互动动画；默认机器人则弹一下 */
    public void poke() {
        if (skin != null) {
            skin.poke();
            return;
        }
        // 内置机器人没有互动 GIF，用一次额外的弹跳作为反馈
        appear = 0.55f;
        invalidate();
    }

    /** v0.5.4g：拖动开始/结束 —— 播/停「被拎起悬空」动画 */
    public void drag() {
        if (skin != null) skin.drag();
    }

    public void stopDrag() {
        if (skin != null) skin.stopDrag();
    }

    /**
     * 刷新状态。v0.3.9 修正：小智连接期间（连接/聆听/说话之间来回切）保持显示，
     * 不重复弹出；只有断开（待唤醒/已退出）才消失。心情仍随状态/回复内容更新。
     */
    public void apply(String st, String llm, boolean on) {
        apply(st, llm, on, false, false, false, false);
    }

    /** v0.5.4e 兼容签名（无 speaking 信号） */
    public void apply(String st, String llm, boolean on,
                      boolean idleAlways, boolean voiceDriven, boolean voiceRecent) {
        apply(st, llm, on, idleAlways, voiceDriven, voiceRecent, false);
    }

    /**
     * v0.5.4e：待机常驻 + 人声驱动。
     * @param idleAlways  待唤醒/已退出也显示并播 idle 待机动作（静音仍强制隐藏）
     * @param voiceDriven LISTENING 态若 voiceRecent=false（没听到人声）则降为 idle 待机动作
     * @param voiceRecent 最近 VOICE_RECENT_MS 内是否真的听到人说话（由 IslandOverlay 算）
     * @param speaking    v0.5.4g：本地喇叭仍在播 TTS（状态已切回 LISTENING 但话没说完）
     */
    public void apply(String st, String llm, boolean on,
                      boolean idleAlways, boolean voiceDriven, boolean voiceRecent,
                      boolean speaking) {
        apply(st, llm, on, idleAlways, voiceDriven, voiceRecent, speaking, MusicPlayer.K_NONE);
    }

    /**
     * v0.6.4：增加「正在播什么」维度 —— 音乐 / 有声书 / 电台各有一套专属动作。
     *
     * 挑选原则：不打扰。媒体播放期间若小智在说话/思考/情绪反馈，一律让位给会话动作；
     * 只有落到 idle / listen（没什么事发生时）才换成 music/book/radio 池。
     * 播放时即使没开「待机常驻」也让图标露面 —— 否则专属动作没人看得见。
     */
    public void apply(String st, String llm, boolean on,
                      boolean idleAlways, boolean voiceDriven, boolean voiceRecent,
                      boolean speaking, int mediaKind) {
        enabled = on;
        String s = st == null ? "" : st;
        // v0.3.46：静音后图标必须消失 —— 「已静音」不是会话状态，别被当成活跃。
        // v0.5.4e：待机常驻时「待唤醒/已退出」也算活跃，播 idle 待机动作。
        boolean idleState = "待唤醒".equals(s) || "已退出".equals(s);
        // v0.6.4：在播媒体（音乐/有声书/电台）本身就是一个「活跃」理由
        boolean mediaActive = on && mediaKind > 0 && !"已静音".equals(s);
        boolean active = mediaActive
                || (on && !s.isEmpty() && !"已静音".equals(s)
                    && (!idleState || idleAlways));
        String m = moodFor(s, llm);
        // v0.5.4e：待机常驻的空闲态强制 idle（播随机小动作池）
        if (idleState && idleAlways) {
            m = "idle";
        }
        // v0.5.4e：人声驱动 —— LISTENING 没听到人声时做待机动作，听到才做聆听动作
        if (voiceDriven && active && !idleState && "listen".equals(m) && !voiceRecent) {
            m = "idle";
        }
        // v0.5.4g：话还没说完（本地 TTS 音频未排空）→ 若当前被判成了
        // listen/idle（状态提前切回聆听 + voiceDriven 再降级），纠正回 speak，
        // 绝不中途跳待机动作；happy/sad 等情绪态保留。
        if (speaking && active && ("listen".equals(m) || "idle".equals(m))) {
            m = "speak";
        }
        // v0.6.4：媒体播放中且没在说话/思考/情绪反馈 → 换专属动作
        if (active && mediaKind > 0 && ("idle".equals(m) || "listen".equals(m))) {
            m = mediaMood(mediaKind);
        }
        if (state.equals(s) && visible == active && mood.equals(m)) {
            return;
        }
        boolean pop = active && !visible; // 仅 GONE→VISIBLE 时弹一次
        state = s;
        mood = m;
        visible = active;
        if (active) {
            if (pop) {
                appear = 0f;
            }
            setVisibility(VISIBLE);
        } else {
            setVisibility(GONE);
        }
    }

    /**
     * v0.6.4：媒体种类 → 动作池键名。skin.json 里没有对应键时，RobotSkin.clipFor
     * 会自动回退到 idle 池，不会因为外观包没更新就变成空白。
     */
    private static String mediaMood(int kind) {
        switch (kind) {
            case MusicPlayer.K_SONG: return "music";
            case MusicPlayer.K_BOOK: return "book";
            case MusicPlayer.K_RADIO: return "radio";
            default: return "idle";
        }
    }

    /**
     * 心情：连接=思考；聆听=注视；说话=按回复内容分 开心/难过/说话（v0.5.4d）。
     * 「speak」在分层 PNG 模式自动回退 smile 嘴（视觉不变），GIF 模式切碎碎念池。
     */
    private static String moodFor(String state, String llm) {
        if (state.contains("连接")) {
            return "think";
        }
        if (!state.contains("说话")) {
            return "listen";
        }
        String t = llm == null ? "" : llm;
        if (t.contains("😢") || t.contains("😭") || t.contains("难过")
                || t.contains("抱歉") || t.contains("对不起") || t.contains("哭")) {
            return "sad";
        }
        if (t.contains("😄") || t.contains("😀") || t.contains("哈哈")
                || t.contains("开心") || t.contains("好呀") || t.contains("棒")
                || t.contains("喜欢")) {
            return "happy";
        }
        return "speak";
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        post(loop);
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(loop);
        super.onDetachedFromWindow();
    }

    private void tick() {
        if (visible && appear < 1f) {
            appear = Math.min(1f, appear + 0.14f);
        }
    }

    @Override
    protected void onDraw(Canvas cv) {
        if (!visible) {
            return;
        }
        int w = getWidth();
        int h = getHeight();
        float t = SystemClock.uptimeMillis() / 1000f;

        // 弹出动画：缩放 + 上移淡入
        float ease = 1f - (1f - appear) * (1f - appear);
        float sc = 0.72f + 0.28f * ease;
        float dy = (1f - ease) * h * 0.3f;
        int save = cv.save();
        cv.scale(sc, sc, w / 2f, h / 2f);
        cv.translate(0f, dy);

        // ---- v0.5.4：动画参数层（默认 / 自定义外观共用）----
        //   · 弹出缩放与上移已在上面做；
        //   · 轻颠改成整层 translate —— 原来只在默认绘制里给 cy 加偏移，
        //     自定义图片会「不动」，所以上提到变换层让两种渲染器同步获得；
        //   · 摇头旋转、天线弹跳量、眨眼相位都在这里算好传下去。
        float bob = (float) (Math.sin(t * 2.2f) * dp(bobDp));
        cv.translate(0f, bob);

        float base = Math.min(w, h);
        float cx = w / 2f;
        float cy = h * 0.54f;
        float hs = base * 0.60f;
        float half = hs / 2f;
        float hz = "happy".equals(mood) ? swayHzHappy : swayHzNorm;
        float amp = "think".equals(mood) ? swayAmpThink : swayAmpNorm;
        float sway = (float) Math.sin(t * hz) * amp;
        float bounce = Math.abs((float) Math.sin(t * 3.2f)) * dp(ballBounceDp);
        float blinkPhase = (t / blinkPeriod) % 1f;
        boolean closed = blinkPhase > 0.97f;

        cv.save();
        cv.rotate(sway * 57.3f, cx, cy + hs * 0.72f);
        if (skin != null) {
            skin.draw(cv, w, h, mood, closed, bounce, pen);
        } else {

        // 天线 + 弹跳小球
        pen.setStyle(Paint.Style.STROKE);
        pen.setStrokeWidth(dp(2));
        pen.setColor(C_FACE);
        cv.drawLine(cx, cy - half, cx, cy - half - dp(5), pen);
        float ballY = cy - half - dp(5) - dp(3.5f) - bounce;
        pen.setStyle(Paint.Style.FILL);
        pen.setColor(C_BALL);
        cv.drawCircle(cx, ballY, dp(3), pen);

        // 头（白圆角方 + 细深色描边：透明底下保证浅色背景也看得见）
        pen.setColor(C_FACE);
        cv.drawRoundRect(cx - half, cy - half, cx + half, cy + half,
                dp(8), dp(8), pen);
        pen.setStyle(Paint.Style.STROKE);
        pen.setStrokeWidth(dp(1.4));
        pen.setColor(C_EYE);
        cv.drawRoundRect(cx - half, cy - half, cx + half, cy + half,
                dp(8), dp(8), pen);

        // 眼睛（眨眼周期由动画层统一算好，随 skin.json 可调；happy 弯成 ^；sad 半垂）
        float eyeR = hs * 0.13f;
        float eyeDy = -hs * 0.1f;
        float eyeDx = hs * 0.25f;
        pen.setColor(C_EYE);
        pen.setStyle(Paint.Style.FILL);
        if (closed) {
            float eh = eyeR * 0.16f;
            cv.drawRoundRect(cx - eyeDx - eyeR, cy + eyeDy - eh,
                    cx - eyeDx + eyeR, cy + eyeDy + eh, eh, eh, pen);
            cv.drawRoundRect(cx + eyeDx - eyeR, cy + eyeDy - eh,
                    cx + eyeDx + eyeR, cy + eyeDy + eh, eh, eh, pen);
        } else if ("happy".equals(mood)) {
            // 弯月眼 ^_^
            pen.setStyle(Paint.Style.STROKE);
            pen.setStrokeWidth(dp(2.2f));
            pen.setStrokeCap(Paint.Cap.ROUND);
            curve.rewind();
            curve.moveTo(cx - eyeDx - eyeR, cy + eyeDy + eyeR * 0.4f);
            curve.quadTo(cx - eyeDx, cy + eyeDy - eyeR * 0.8f,
                    cx - eyeDx + eyeR, cy + eyeDy + eyeR * 0.4f);
            cv.drawPath(curve, pen);
            curve.rewind();
            curve.moveTo(cx + eyeDx - eyeR, cy + eyeDy + eyeR * 0.4f);
            curve.quadTo(cx + eyeDx, cy + eyeDy - eyeR * 0.8f,
                    cx + eyeDx + eyeR, cy + eyeDy + eyeR * 0.4f);
            cv.drawPath(curve, pen);
            pen.setStyle(Paint.Style.FILL);
        } else {
            float lookY = "think".equals(mood) ? -eyeR * 0.45f : 0f;
            float lookX = (float) Math.sin(t * 0.9f) * eyeR * 0.25f;
            if ("sad".equals(mood)) {
                lookY = eyeR * 0.3f;
            }
            cv.drawCircle(cx - eyeDx + lookX, cy + eyeDy + lookY, eyeR, pen);
            cv.drawCircle(cx + eyeDx + lookX, cy + eyeDy + lookY, eyeR, pen);
            // 高光
            pen.setColor(C_FACE);
            float pr = eyeR * 0.32f;
            cv.drawCircle(cx - eyeDx + lookX - pr * 0.6f,
                    cy + eyeDy + lookY - pr * 0.6f, pr, pen);
            cv.drawCircle(cx + eyeDx + lookX - pr * 0.6f,
                    cy + eyeDy + lookY - pr * 0.6f, pr, pen);
            pen.setColor(C_EYE);
        }
        // sad 时眼睛上方加两道耷拉眉
        if ("sad".equals(mood) && !closed) {
            pen.setStyle(Paint.Style.STROKE);
            pen.setStrokeWidth(dp(1.6f));
            pen.setStrokeCap(Paint.Cap.ROUND);
            curve.rewind();
            curve.moveTo(cx - eyeDx - eyeR, cy + eyeDy - eyeR * 1.6f);
            curve.quadTo(cx - eyeDx, cy + eyeDy - eyeR * 1.1f,
                    cx - eyeDx + eyeR, cy + eyeDy - eyeR * 1.7f);
            cv.drawPath(curve, pen);
            curve.rewind();
            curve.moveTo(cx + eyeDx - eyeR, cy + eyeDy - eyeR * 1.7f);
            curve.quadTo(cx + eyeDx, cy + eyeDy - eyeR * 1.1f,
                    cx + eyeDx + eyeR, cy + eyeDy - eyeR * 1.6f);
            cv.drawPath(curve, pen);
            pen.setStyle(Paint.Style.FILL);
        }

        // ---- 嘴巴：静态心情弧线（不做动画）----
        float my = cy + hs * 0.22f;
        float mw = hs * 0.34f;
        pen.setStyle(Paint.Style.STROKE);
        pen.setStrokeWidth(dp(2.2f));
        pen.setStrokeCap(Paint.Cap.ROUND);
        curve.rewind();
        if ("happy".equals(mood) || "smile".equals(mood) || "speak".equals(mood)) {
            // 大笑嘴（happy 用填充 D 形）
            if ("happy".equals(mood)) {
                pen.setStyle(Paint.Style.FILL);
                curve.moveTo(cx - mw / 2f, my);
                curve.quadTo(cx, my + hs * 0.22f, cx + mw / 2f, my);
                curve.close();
                pen.setColor(C_EYE);
                cv.drawPath(curve, pen);
            } else {
                curve.moveTo(cx - mw / 2f, my - hs * 0.02f);
                curve.quadTo(cx, my + hs * 0.12f, cx + mw / 2f, my - hs * 0.02f);
                cv.drawPath(curve, pen);
            }
        } else if ("sad".equals(mood)) {
            curve.moveTo(cx - mw / 2f, my + hs * 0.08f);
            curve.quadTo(cx, my - hs * 0.1f, cx + mw / 2f, my + hs * 0.08f);
            cv.drawPath(curve, pen);
            // 泪滴
            pen.setColor(C_TEAR);
            pen.setStyle(Paint.Style.FILL);
            float tr = eyeR * 0.4f;
            float ty = cy + eyeDy + eyeR * 1.4f
                    + (float) Math.sin(t * 3f) * dp(1.2f);
            cv.drawCircle(cx - eyeDx, ty, tr, pen);
            pen.setColor(C_EYE);
        } else {
            // listen / think：抿嘴小线（think 略歪）
            if ("think".equals(mood)) {
                cv.drawLine(cx - mw / 2f, my, cx + mw / 4f, my + hs * 0.02f, pen);
            } else {
                cv.drawLine(cx - mw / 2f, my, cx + mw / 2f, my, pen);
            }
        }
        }
        cv.restore();
        cv.restoreToCount(save);
    }

    private int dp(double v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5);
    }
}
