package cn.workbuddy.ldyb5app;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.Button;
import android.widget.SeekBar;
import android.widget.TextView;

/**
 * ldyb5 v0.5.0：Material Design 3 视觉系统（纯代码实现，API21+）。
 *
 * 设备是 Android 5.1 / API22，既没有 MaterialComponents 主题也没有 Material You
 * 动态取色，所以这里按 M3 规范自己落地一套：
 *   · 角色色板（color roles）：primary / surface 五级容器 / on-* / outline …
 *     深色与浅色两套，按设置里的「浅色外观」开关切换；
 *   · tonal elevation：卡片靠 surfaceContainer 色阶分层，不画阴影；
 *   · 形状：卡片 16dp 圆角、按钮全圆角（胶囊）、列表选中项 12dp 圆角；
 *   · state layer：RippleDrawable 按压水波，圆形 mask 保证不溢出圆角；
 *   · typography：display/headline/title/body/label 字阶 + 字距；
 *   · 组件：filled / tonal / outlined / text 四级按钮，tinted slider。
 *
 * 所有界面（ScreenUI / SettingsUI / 悬浮音量条）共用这里，避免风格割裂。
 */
public final class Md3 {

    private Md3() {}

    // ---------------- 色板 ----------------

    /** M3 color roles。字段公开只读，构建 UI 时取一份快照即可。 */
    public static final class Palette {
        public final boolean light;
        public final int surface, surfaceDim, surfaceContainerLowest,
                surfaceContainerLow, surfaceContainer, surfaceContainerHigh,
                surfaceContainerHighest;
        public final int onSurface, onSurfaceVariant, outline, outlineVariant;
        public final int primary, onPrimary, primaryContainer, onPrimaryContainer;
        public final int secondary, onSecondary, secondaryContainer, onSecondaryContainer;
        public final int tertiary, onTertiary, tertiaryContainer, onTertiaryContainer;
        public final int error, onError;

        Palette(boolean light,
                int surface, int surfaceDim, int lowest, int low, int container,
                int high, int highest, int onSurface, int onSurfaceVariant,
                int outline, int outlineVariant,
                int primary, int onPrimary, int primaryContainer, int onPrimaryContainer,
                int secondary, int onSecondary, int secondaryContainer, int onSecondaryContainer,
                int tertiary, int onTertiary, int tertiaryContainer, int onTertiaryContainer,
                int error, int onError) {
            this.light = light;
            this.surface = surface; this.surfaceDim = surfaceDim;
            this.surfaceContainerLowest = lowest; this.surfaceContainerLow = low;
            this.surfaceContainer = container; this.surfaceContainerHigh = high;
            this.surfaceContainerHighest = highest;
            this.onSurface = onSurface; this.onSurfaceVariant = onSurfaceVariant;
            this.outline = outline; this.outlineVariant = outlineVariant;
            this.primary = primary; this.onPrimary = onPrimary;
            this.primaryContainer = primaryContainer;
            this.onPrimaryContainer = onPrimaryContainer;
            this.secondary = secondary; this.onSecondary = onSecondary;
            this.secondaryContainer = secondaryContainer;
            this.onSecondaryContainer = onSecondaryContainer;
            this.tertiary = tertiary; this.onTertiary = onTertiary;
            this.tertiaryContainer = tertiaryContainer;
            this.onTertiaryContainer = onTertiaryContainer;
            this.error = error; this.onError = onError;
        }
    }

    /** 深色：基线 M3 dark scheme，主色取青蓝（沿用设备识别色，但压到 tonal 80）。 */
    private static final Palette DARK = new Palette(false,
            0xFF13171B, 0xFF0E1216, 0xFF0B0F13, 0xFF1B2026, 0xFF1F242B,
            0xFF2A3038, 0xFF353C45, 0xFFE4E7EB, 0xFFBFC7D0,
            0xFF89919B, 0xFF3F4750,
            0xFF7FCFE8, 0xFF003544, 0xFF004D63, 0xFFC3E8FF,
            0xFFB8C9D6, 0xFF23313B, 0xFF394852, 0xFFD7E5F0,
            0xFFE8C18A, 0xFF452B00, 0xFF614200, 0xFFFFDDB3,
            0xFFFFB4AB, 0xFF690005);

    /** 浅色：同一 hue 的 tonal 40/90 组合。 */
    private static final Palette LIGHT = new Palette(true,
            0xFFF8FAFC, 0xFFD8DDE2, 0xFFFFFFFF, 0xFFF1F4F7, 0xFFEBEFF3,
            0xFFE5EAEE, 0xFFDFE5EA, 0xFF191C20, 0xFF42474E,
            0xFF72777F, 0xFFC3C7CF,
            0xFF00677F, 0xFFFFFFFF, 0xFFB8EAFF, 0xFF001F2A,
            0xFF4B5F6B, 0xFFFFFFFF, 0xFFCFE4EF, 0xFF0B1D26,
            0xFF825500, 0xFFFFFFFF, 0xFFFFDDB3, 0xFF2A1800,
            0xFFBA1A1A, 0xFFFFFFFF);

    public static boolean isLight(Context c) {
        return AppSettings.md3Light(c);
    }

    public static Palette of(Context c) {
        return isLight(c) ? LIGHT : DARK;
    }

    /** Activity 主题：浅色外观下用 Light 变体，让 Switch/EditText/Dialog 也跟着走。 */
    public static int theme(Context c) {
        return isLight(c) ? android.R.style.Theme_Material_Light_NoActionBar
                : android.R.style.Theme_Material_NoActionBar;
    }

    /** 取 alpha 通道替换后的颜色，state layer 用。 */
    public static int alpha(int color, int a) {
        return (color & 0x00FFFFFF) | ((a & 0xFF) << 24);
    }

    public static int dp(Context c, int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
                v, c.getResources().getDisplayMetrics());
    }

    // ---------------- 形状与状态层 ----------------

    /** 圆角矩形（可带描边）。radiusPx 传 dp() 结果。 */
    public static GradientDrawable shape(int fill, float radiusPx,
                                         int strokeColor, int strokePx) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(fill);
        g.setCornerRadius(radiusPx);
        if (strokePx > 0) g.setStroke(strokePx, strokeColor);
        return g;
    }

    /** 带按压水波的圆角背景；mask 保证水波不溢出圆角。 */
    public static Drawable ripple(int fill, float radiusPx,
                                  int strokeColor, int strokePx, int rippleColor) {
        GradientDrawable content = shape(fill, radiusPx, strokeColor, strokePx);
        GradientDrawable mask = shape(Color.WHITE, radiusPx, 0, 0);
        ColorStateList csl = ColorStateList.valueOf(rippleColor);
        return new RippleDrawable(csl, content, mask);
    }

    /** M3 filled card：16dp 圆角，tonal elevation 靠色阶，不画阴影。 */
    public static Drawable card(Context c, Palette p) {
        return shape(p.surfaceContainerLow, dp(c, 16), 0, 0);
    }

    // ---------------- 按钮 ----------------

    public static final int FILLED = 0;    // 主要动作：primary / onPrimary
    public static final int TONAL = 1;     // 次要动作：secondaryContainer
    public static final int OUTLINED = 2;  // 弱动作：透明 + outline 描边
    public static final int TEXT = 3;     // 最低层级：纯文字
    public static final int ACTIVE = 4;   // 状态激活（静音中）：tertiaryContainer

    /** 给 Button 套 M3 组件样式：全圆角胶囊 + state layer + label large。 */
    public static void styleButton(Button b, Context c, Palette p, int kind) {
        float r = dp(c, 20);
        int fill, textColor, stroke = 0, strokePx = 0, ripple;
        switch (kind) {
            case FILLED:
                fill = p.primary; textColor = p.onPrimary;
                ripple = alpha(p.onPrimary, 48); break;
            case ACTIVE:
                fill = p.tertiaryContainer; textColor = p.onTertiaryContainer;
                ripple = alpha(p.onTertiaryContainer, 40); break;
            case OUTLINED:
                fill = Color.TRANSPARENT; textColor = p.primary;
                stroke = p.outline; strokePx = Math.max(1, dp(c, 1));
                ripple = alpha(p.primary, 28); break;
            case TEXT:
                fill = Color.TRANSPARENT; textColor = p.primary;
                ripple = alpha(p.primary, 24); break;
            case TONAL:
            default:
                fill = p.secondaryContainer; textColor = p.onSecondaryContainer;
                ripple = alpha(p.onSecondaryContainer, 32); break;
        }
        b.setBackground(ripple(fill, r, stroke, strokePx, ripple));
        b.setTextColor(textColor);
        type(b, LABEL_L);
        b.setAllCaps(false);
        // M3 按钮按下不抬高，去掉 Holo/Material 默认的 z 位移动画
        try {
            b.setStateListAnimator(null);
        } catch (Throwable ignored) {
        }
    }

    /** 动态切换按钮语义（静音 ⇄ 恢复）。 */
    public static void restyle(Button b, Context c, Palette p, int kind) {
        styleButton(b, c, p, kind);
    }

    // ---------------- 字阶 ----------------

    public static final int DISPLAY = 0, HEADLINE = 1, TITLE_L = 2, TITLE_M = 3,
            TITLE_S = 4, BODY_L = 5, BODY_M = 6, BODY_S = 7,
            LABEL_L = 8, LABEL_M = 9;

    private static Typeface medium() {
        try {
            Typeface t = Typeface.create("sans-serif-medium", Typeface.NORMAL);
            if (t != null) return t;
        } catch (Throwable ignored) {
        }
        return Typeface.DEFAULT_BOLD;
    }

    private static Typeface light() {
        try {
            Typeface t = Typeface.create("sans-serif-light", Typeface.NORMAL);
            if (t != null) return t;
        } catch (Throwable ignored) {
        }
        return Typeface.DEFAULT;
    }

    /** M3 type scale：字号(sp) / 字重 / 字距(em)。 */
    public static void type(TextView t, int role) {
        float size, ls = 0f;
        Typeface tf = Typeface.DEFAULT;
        switch (role) {
            case DISPLAY:  size = 57; tf = light();   ls = -0.005f; break;
            case HEADLINE: size = 32; tf = medium();  ls = 0f;      break;
            case TITLE_L:  size = 22; tf = medium();  ls = 0f;      break;
            case TITLE_M:  size = 18; tf = medium(); ls = 0.008f;  break;
            case TITLE_S:  size = 16; tf = medium(); ls = 0.006f;  break;
            case BODY_L:   size = 16; tf = Typeface.DEFAULT; ls = 0.005f; break;
            case BODY_M:   size = 14; tf = Typeface.DEFAULT; ls = 0.018f; break;
            case BODY_S:   size = 12; tf = Typeface.DEFAULT; ls = 0.033f; break;
            case LABEL_L:  size = 14; tf = medium(); ls = 0.007f;  break;
            case LABEL_M:
            default:       size = 12; tf = medium(); ls = 0.04f;    break;
        }
        t.setTextSize(size);
        t.setTypeface(tf);
        try {
            t.setLetterSpacing(ls);
        } catch (Throwable ignored) {
        }
    }

    /** 只改字号不改字阶其它属性（时间/日期字号允许用户在设置里覆盖）。 */
    public static void size(TextView t, float sp) {
        t.setTextSize(sp);
    }

    // ---------------- Slider ----------------

    /** M3 slider：4dp 圆头轨道（onSurface 12% 不透明）+ primary 已走部分 + primary thumb。 */
    public static void tintSeek(SeekBar s, Palette p) {
        try {
            float r = dp(s.getContext(), 2);
            GradientDrawable track = shape(alpha(p.onSurface, 0x30), r, 0, 0);
            GradientDrawable fill = shape(p.primary, r, 0, 0);
            ClipDrawable clip = new ClipDrawable(fill, Gravity.LEFT,
                    ClipDrawable.HORIZONTAL);
            LayerDrawable layers = new LayerDrawable(new Drawable[]{track, clip});
            layers.setId(0, android.R.id.background);
            layers.setId(1, android.R.id.progress);
            // 轨道只在中间 ~6dp：给每层单独 inset，否则 progressDrawable 被拉伸到
            // SeekBar 全高，变成一条粗块。setLayerInset 是 API1 就有的稳定接口。
            int vInset = dp(s.getContext(), 7);
            layers.setLayerInset(0, 0, vInset, 0, vInset);
            layers.setLayerInset(1, 0, vInset, 0, vInset);
            s.setProgressDrawable(layers);
            s.setThumbTintList(ColorStateList.valueOf(p.primary));
        } catch (Throwable ignored) {
            // 个别 ROM 上自定义 progressDrawable 失败时，退回 tint 方案
            try {
                s.setProgressTintList(ColorStateList.valueOf(p.primary));
                s.setThumbTintList(ColorStateList.valueOf(p.primary));
            } catch (Throwable ignored2) {
            }
        }
    }
}
