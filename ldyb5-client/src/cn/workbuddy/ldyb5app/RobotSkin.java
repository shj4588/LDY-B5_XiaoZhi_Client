package cn.workbuddy.ldyb5app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Movie;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Environment;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * v0.5.4：可更换的灵动岛外观包 —— 从外部目录读 PNG 部件 + skin.json，
 * 由 RobotIsland 的同一套动画参数驱动绘制，所以「和默认一样可动」
 * （弹出缩放 / 摇头 / 轻颠 / 天线弹跳 / 眨眼 / 心情切换全部保留）。
 *
 * 目录：<内置 SD 卡根>/robot_skin/
 *   = /storage/emulated/0/robot_skin（等价于 /sdcard/robot_skin）
 *   直接在内置存储根下新建这一个文件夹，文件管理器打开就看得见，
 *   不用钻 Android/data 的 app 专属目录。
 *   需要 READ/WRITE_EXTERNAL_STORAGE（targetSdk 22 → 安装时自动授予）。
 *   face.png                     必选，透明底
 *   eye_open.png eye_closed.png   睁眼 / 闭眼（眨眼）
 *   eye_happy.png eye_sad.png     心情眼（可选，缺省回退睁眼）
 *   mouth_listen.png mouth_think.png mouth_smile.png
 *   mouth_happy.png mouth_sad.png 各心情嘴（可选，缺省回退 smile）
 *   antenna.png                   天线小球（可选，会跟着弹跳）
 *   skin.json                     可选；所有字段都有默认值，不写就与默认机器人同节奏
 *
 * v0.5.4b：GIF 整段外观模式（吃社区素材，如 dsh-pet 大肥鱼）——
 *   skin.json 写 "mode":"gif" + "states":{"idle":"xx.gif","listen":"yy.gif",...}
 *   时按心情切整段 GIF 动画（android.graphics.Movie），键与心情一致：
 *   idle/listen/think/speak/smile/happy/sad（缺的键回退 idle）。
 *   states 的值可以是单个文件名字符串，也可以是文件名数组（随机池）——
 *   池里每段播完自动随机换下一段（v0.5.4d，模仿 dsh-pet 的随机小动作链）。
 *   弹出缩放 / 轻颠 / 摇头仍由 RobotIsland 的变换层提供，GIF 自带逐帧动画。
 *
 * 目录不存在时自动创建（方便按设置页显示的路径投放文件）。
 * 任何一步失败 → valid=false + status 说明原因，IslandOverlay 自动回退默认外观。
 */
public final class RobotSkin {

    private static final String TAG = "L5CLIENT";
    public static final String DIR_NAME = "robot_skin";

    /** 归一化部件矩形（0~1，相对 view 宽高） */
    private static final class Box {
        final float x, y, w, h;

        Box(float x, float y, float w, float h) {
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
        }

        RectF at(int vw, int vh) {
            return new RectF(x * vw, y * vh, (x + w) * vw, (y + h) * vh);
        }

        static Box parse(JSONObject o, Box def) {
            if (o == null) return def;
            return new Box((float) o.optDouble("x", def.x),
                    (float) o.optDouble("y", def.y),
                    (float) o.optDouble("w", def.w),
                    (float) o.optDouble("h", def.h));
        }
    }

    /** 心情 → 约定文件名；skin.json 的 eyes/mouths 可整体覆盖 */
    private static final String[] EYE_KEYS =
            {"listen", "think", "smile", "happy", "sad", "closed"};
    private static final String[] EYE_FILES =
            {"eye_open.png", "eye_open.png", "eye_open.png",
                    "eye_happy.png", "eye_sad.png", "eye_closed.png"};
    private static final String[] MOUTH_KEYS =
            {"listen", "think", "smile", "happy", "sad"};
    private static final String[] MOUTH_FILES =
            {"mouth_listen.png", "mouth_think.png", "mouth_smile.png",
                    "mouth_happy.png", "mouth_sad.png"};

    public boolean valid = false;
    public String status = "默认";
    public int parts = 0;
    public File dir;

    // ---- 动画参数（skin.json 可覆盖，缺省 = 内置机器人节奏）----
    public float blinkPeriod = 3.4f;
    public float swayHz = 1.6f;
    public float happySwayHz = 2.6f;
    public float swayAmp = 0.08f;
    public float thinkSwayAmp = 0.05f;
    public float bobDp = 1.5f;
    public float ballBounceDp = 2.5f;

    private Bitmap face;
    private Bitmap antenna;
    private final Map<String, Bitmap> eyes = new HashMap<String, Bitmap>();
    private final Map<String, Bitmap> mouths = new HashMap<String, Bitmap>();

    // ---- v0.5.4b：GIF 整段外观模式 ----
    public boolean gifMode = false;

    /** 一个心情对应一个 GIF 池（数组配置）；单文件 = 池里只有一段。
     *  v0.5.6：list 存文件名而非 Movie —— 冷启动只解析 JSON，首次绘制某段才懒解码，
     *  避免 114 段同步 decode 阻塞主线程 6 秒触发 ANR。 */
    private static final class Pool {
        final List<String> list = new ArrayList<String>();
        int idx = 0;
        long start = 0;
        boolean started = false;
        /** v0.6.12：当前段已完整播过的遍数（>=passLoop 才随机换下一段） */
        int passCount = 0;
    }

    private final Map<String, Pool> pools = new HashMap<String, Pool>();
    /** 解码缓存：文件名 -> Movie，首次用到才解码，全程只解一次。
     *  v0.5.6：主线程绘制 + 后台预热线程都会访问，must be thread-safe。 */
    private final Map<String, Movie> decoded = Collections.synchronizedMap(new HashMap<String, Movie>());

    // ---- v0.5.4g：点击互动动画 ----
    /** 互动动画播放到的时刻（uptimeMillis）；now < 它时优先播 interact 池 */
    private long interactUntil = 0L;
    private Movie interactMovie = null;
    private long interactStart = 0L;
    /** v0.5.4g：拖动中的「被拎起悬空」动画（松手前循环播） */
    private Movie dragMovie = null;
    private long dragStart = 0L;

    // ---- v0.6.0：WebP 序列帧模式（替代 GIF，体积减半 + 载入快）----
    public boolean webpMode = false;
    private int webpFps = 12;  // skin.json 的 fps，默认 12
    /** v0.6.12：skin.json 的 loopPasses —— 每段循环播几遍才随机换下一段（往复式动作源） */
    private int passLoop = 3;

    /** 一段 WebP 序列 = 一个 zip（000.webp...119.webp）。ZipFile 打开后常驻，
     *  只缓存「当前帧」一张 Bitmap（320×180≈230KB），按帧号实时解码，无需整段预热。 */
    private static final class WebpClip {
        ZipFile zip = null;
        String zipName = null;
        int frames = 0;
        int lastFrame = -1;
        Bitmap frame = null;   // 当前帧缓存（帧号不变就复用，避免重复解码）
    }

    private final WebpClip mainClip = new WebpClip();
    private final WebpClip interactClip = new WebpClip();
    private final WebpClip dragClip = new WebpClip();
    private long webpInteractStart = 0L;
    private long webpInteractUntil = 0L;
    private long webpDragStart = 0L;

    // 默认矩形与内置机器人的头/眼/嘴/天线位置一一对齐
    private Box faceBox = new Box(0.20f, 0.24f, 0.60f, 0.60f);
    private Box eyeBox = new Box(0.27f, 0.40f, 0.46f, 0.16f);
    private Box mouthBox = new Box(0.38f, 0.62f, 0.24f, 0.12f);
    private Box antBox = new Box(0.44f, 0.08f, 0.12f, 0.18f);

    private RobotSkin() {
    }

    /** 供设置页显示：外观目录绝对路径 */
    public static String skinDirPath(Context c) {
        return new File(baseDir(c), DIR_NAME).getAbsolutePath();
    }

    private static File baseDir(Context c) {
        // v0.5.4：按用户要求直接在「内置 SD 卡根」下建一个文件夹放外观，
        // 即 /storage/emulated/0/robot_skin，不再套 ldyb5 子目录。
        File ext = null;
        try {
            ext = Environment.getExternalStorageDirectory();
        } catch (Throwable ignored) {
        }
        if (ext == null) {
            try {
                ext = c.getExternalFilesDir(null);
            } catch (Throwable ignored) {
            }
        }
        if (ext == null) ext = c.getFilesDir();
        return ext;
    }

    /**
     * 加载外观包。永不抛异常：失败返回 valid=false 的壳，status 写明原因。
     * 必须在非 UI 长耗时场景之外调用（这里只有几张小 PNG，同步解码可接受）。
     */
    public static RobotSkin load(Context c) {
        RobotSkin s = new RobotSkin();
        s.dir = new File(baseDir(c), DIR_NAME);
        if (!s.dir.exists()) {
            try {
                s.dir.mkdirs();
            } catch (Throwable ignored) {
            }
            s.status = "默认（外观目录为空：" + s.dir.getAbsolutePath() + "）";
            return s;
        }
        if (!s.dir.isDirectory()) {
            s.status = "默认（robot_skin 不是目录）";
            return s;
        }
        // 目录里一张 PNG 都没有（空目录 / 只有 json）→ 先看是不是 GIF 包；
        // 两个都不是再按「目录为空」回退默认，和设置页文案对得上。
        JSONObject cfg = null;
        File cfgFile = new File(s.dir, "skin.json");
        if (cfgFile.isFile()) {
            String txt = readText(cfgFile);
            if (txt != null) {
                try {
                    cfg = new JSONObject(txt);
                } catch (Throwable t) {
                    // 配置写错不致命：忽略它，按默认参数 + 约定文件名继续加载
                    Log.w(TAG, "robot skin.json invalid, using defaults: " + t);
                }
            }
        }
        if (cfg != null && "webpseq".equalsIgnoreCase(cfg.optString("mode", ""))) {
            // v0.6.0：WebP 序列帧模式 —— 只登记文件名 + 打开 zip 读帧数，零解码
            s.applyConfig(cfg);
            s.passLoop = Math.max(1, cfg.optInt("loopPasses", 3));
            s.loadWebpSeq(cfg.optJSONObject("states"), cfg.optInt("fps", 12));
            return s;
        }
        if (cfg != null && ("gif".equalsIgnoreCase(cfg.optString("mode", ""))
                || cfg.optJSONObject("states") != null)) {
            s.applyConfig(cfg);
            s.passLoop = Math.max(1, cfg.optInt("loopPasses", 3));
            s.loadGifs(cfg.optJSONObject("states"));
            s.prewarm();   // v0.5.6：后台懒预热，避免冷启动 ANR + 切段卡顿
            return s;
        }
        File[] fs = s.dir.listFiles();
        boolean anyPng = false;
        if (fs != null) {
            for (File f : fs) {
                if (f.isFile()
                        && f.getName().toLowerCase(java.util.Locale.US).endsWith(".png")) {
                    anyPng = true;
                    break;
                }
            }
        }
        if (!anyPng) {
            s.status = "默认（外观目录为空：" + s.dir.getAbsolutePath() + "）";
            return s;
        }

        s.applyConfig(cfg);

        String faceFile = cfg == null ? "face.png" : cfg.optString("faceFile", "face.png");
        s.face = png(new File(s.dir, faceFile));
        if (s.face == null) {
            s.status = "默认（缺少 " + faceFile + " 或解码失败：" + s.dir.getAbsolutePath() + "）";
            return s;
        }
        s.parts = 1;
        s.loadParts(cfg);
        s.valid = true;
        s.status = "自定义（" + s.parts + " 个部件 · " + s.dir.getAbsolutePath() + "）";
        return s;
    }

    private void applyConfig(JSONObject j) {
        if (j == null) return;
        blinkPeriod = (float) j.optDouble("blinkPeriod", blinkPeriod);
        swayHz = (float) j.optDouble("swayHz", swayHz);
        happySwayHz = (float) j.optDouble("happySwayHz", happySwayHz);
        swayAmp = (float) j.optDouble("swayAmp", swayAmp);
        thinkSwayAmp = (float) j.optDouble("thinkSwayAmp", thinkSwayAmp);
        bobDp = (float) j.optDouble("bobDp", bobDp);
        ballBounceDp = (float) j.optDouble("ballBounceDp", ballBounceDp);
        faceBox = Box.parse(j.optJSONObject("face"), faceBox);
        eyeBox = Box.parse(j.optJSONObject("eye"), eyeBox);
        mouthBox = Box.parse(j.optJSONObject("mouth"), mouthBox);
        antBox = Box.parse(j.optJSONObject("antenna"), antBox);
    }

    private void loadParts(JSONObject cfg) {
        JSONObject eyesCfg = cfg == null ? null : cfg.optJSONObject("eyes");
        JSONObject mouthsCfg = cfg == null ? null : cfg.optJSONObject("mouths");
        Map<String, Bitmap> cache = new HashMap<String, Bitmap>();
        Set<String> loaded = new HashSet<String>();  // parts 按「不同文件」计数
        for (int i = 0; i < EYE_KEYS.length; i++) {
            String fn = eyesCfg == null ? EYE_FILES[i]
                    : eyesCfg.optString(EYE_KEYS[i], EYE_FILES[i]);
            Bitmap b = cachedPng(cache, fn);
            if (b != null) {
                eyes.put(EYE_KEYS[i], b);
                if (loaded.add(fn)) parts++;
            }
        }
        for (int i = 0; i < MOUTH_KEYS.length; i++) {
            String fn = mouthsCfg == null ? MOUTH_FILES[i]
                    : mouthsCfg.optString(MOUTH_KEYS[i], MOUTH_FILES[i]);
            Bitmap b = cachedPng(cache, fn);
            if (b != null) {
                mouths.put(MOUTH_KEYS[i], b);
                if (loaded.add(fn)) parts++;
            }
        }
        String antFn = cfg == null ? "antenna.png" : cfg.optString("antennaFile", "antenna.png");
        antenna = cachedPng(cache, antFn);
        if (antenna != null && loaded.add(antFn)) parts++;
    }

    private Bitmap cachedPng(Map<String, Bitmap> cache, String fn) {
        if (fn == null || fn.length() == 0) return null;
        if (cache.containsKey(fn)) return cache.get(fn);
        Bitmap b = png(new File(dir, fn));
        cache.put(fn, b);   // 不存在也记下来，避免重复解码
        return b;
    }

    /** v0.6.0：读 WebP 序列帧模式。states 值与 GIF 版同构（文件名/数组池），
     *  只是值指向 .zip。这里只登记文件名并抽查首段帧数，不解码任何帧（冷启动 O(1)）。 */
    private void loadWebpSeq(JSONObject states, int fps) {
        if (states == null) {
            status = "默认（WebP 外观缺 states 表：" + dir.getAbsolutePath() + "）";
            return;
        }
        webpFps = fps > 0 ? fps : 12;
        Iterator<String> it = states.keys();
        Set<String> loaded = new HashSet<String>();
        while (it.hasNext()) {
            String key = it.next();
            Pool p = new Pool();
            Object v = states.opt(key);
            if (v instanceof JSONArray) {
                JSONArray arr = (JSONArray) v;
                for (int i = 0; i < arr.length(); i++) addPoolGif(p, arr.optString(i, ""), loaded);
            } else {
                addPoolGif(p, states.optString(key, ""), loaded);
            }
            if (!p.list.isEmpty()) pools.put(key, p);
        }
        if (pools.isEmpty()) {
            status = "默认（WebP 外观加载失败：" + dir.getAbsolutePath() + "）";
            return;
        }
        webpMode = true;
        valid = true;
        status = "自定义 WebP序列（" + parts + " 段 · " + dir.getAbsolutePath() + "）";
        Log.i(TAG, "robot skin webpseq: " + parts + " segments, fps=" + webpFps);
    }

    /** 打开（或复用）一个 clip 的 zip，读帧数。失败返回 null。 */
    private WebpClip openClip(WebpClip c, String fn) {
        if (fn == null || fn.length() == 0) return null;
        if (c.zip != null && fn.equals(c.zipName)) return c;  // 已打开同一段
        closeClip(c);
        try {
            File f = new File(dir, fn);
            if (!f.isFile()) return null;
            ZipFile z = new ZipFile(f);
            c.zip = z;
            c.zipName = fn;
            c.frames = 0;
            // 数 000.webp 开始的连续帧
            for (int i = 0; i < 1200; i++) {
                if (z.getEntry(String.format(Locale.US, "%03d.webp", i)) == null) break;
                c.frames++;
            }
            c.lastFrame = -1;
            c.frame = null;
            return c.frames > 0 ? c : null;
        } catch (Throwable t) {
            Log.w(TAG, "robot skin webp open failed: " + fn + " " + t);
            closeClip(c);
            return null;
        }
    }

    private void closeClip(WebpClip c) {
        if (c.zip != null) {
            try { c.zip.close(); } catch (Throwable ignored) {}
            c.zip = null;
        }
        if (c.frame != null) { c.frame.recycle(); c.frame = null; }
        c.zipName = null;
        c.frames = 0;
        c.lastFrame = -1;
    }

    /** 取 clip 在 elapsedMs 时刻的帧 Bitmap（帧号不变则复用缓存）。*/
    private Bitmap frameAt(WebpClip c, long elapsedMs) {
        if (c == null || c.zip == null || c.frames <= 0) return null;
        int frameMs = 1000 / webpFps;
        if (frameMs < 1) frameMs = 1;
        int idx = (int) ((elapsedMs / frameMs) % c.frames);
        if (idx < 0) idx = 0;
        if (idx == c.lastFrame && c.frame != null) return c.frame;
        try {
            ZipEntry e = c.zip.getEntry(String.format(Locale.US, "%03d.webp", idx));
            if (e == null) return c.frame;
            InputStream in = c.zip.getInputStream(e);
            Bitmap b = BitmapFactory.decodeStream(in);
            in.close();
            if (b != null) {
                if (c.frame != null) c.frame.recycle();
                c.frame = b;
                c.lastFrame = idx;
            }
            return c.frame;
        } catch (Throwable t) {
            Log.w(TAG, "robot skin webp frame failed: " + c.zipName + "#" + idx + " " + t);
            return c.frame;
        }
    }

    private int clipDurationMs(WebpClip c) {
        return c == null || c.frames <= 0 ? 1500 : c.frames * (1000 / webpFps);
    }

    /** v0.5.4b/d：读 "states" 表；值可为单个文件名或文件名数组（随机池） */
    private void loadGifs(JSONObject states) {
        if (states == null) {
            status = "默认（GIF 外观缺 states 表：" + dir.getAbsolutePath() + "）";
            return;
        }
        Iterator<String> it = states.keys();
        Set<String> loaded = new HashSet<String>();   // parts 按「不同文件」计数
        while (it.hasNext()) {
            String key = it.next();
            Pool p = new Pool();
            Object v = states.opt(key);
            if (v instanceof JSONArray) {
                JSONArray arr = (JSONArray) v;
                for (int i = 0; i < arr.length(); i++) {
                    addPoolGif(p, arr.optString(i, ""), loaded);
                }
            } else {
                addPoolGif(p, states.optString(key, ""), loaded);
            }
            if (!p.list.isEmpty()) pools.put(key, p);
        }
        if (pools.isEmpty()) {
            status = "默认（GIF 外观加载失败：" + dir.getAbsolutePath() + "）";
            return;
        }
        gifMode = true;
        valid = true;
        status = "自定义 GIF（" + parts + " 段 · " + dir.getAbsolutePath() + "）";
    }

    private void addPoolGif(Pool p, String fn, Set<String> loaded) {
        if (fn == null || fn.length() == 0) return;
        // v0.5.6：只登记文件名，不解码（文件存在性首次解码时校验）
        if (p.list.add(fn) && loaded.add(fn)) parts++;
    }

    /** v0.5.6：懒解码 —— 首次用到某段时才 decode，之后走缓存。
     *  后台预热线程也会调用，用 synchronized(decoded) 防重复解码同一段。 */
    private Movie movieOf(String fn) {
        if (fn == null) return null;
        Movie hit = decoded.get(fn);   // fast-path：已缓存直接返回，不等锁
        if (hit != null || decoded.containsKey(fn)) return hit;
        synchronized (decoded) {
            Movie m = decoded.get(fn);
            if (m == null && !decoded.containsKey(fn)) {
                m = gif(new File(dir, fn));
                decoded.put(fn, m);   // 解码失败也记 null，避免反复尝试
            }
            return m;
        }
    }

    /** v0.5.6：后台预热 —— 依次解码所有段填缓存，避免播放时每切段卡 600ms。
     *  低优先级 + 延迟 1.5s 启动（让首帧先画完），不阻塞 UI。 */
    private void prewarm() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(1200);
                    // v0.5.6：不用 MIN_PRIORITY —— 预热抢不到 CPU 会拖到 80 秒，
                    // 改略低于默认，约 30 秒填满缓存，且不明显抢主线程资源。
                    Thread.currentThread().setPriority(Thread.NORM_PRIORITY - 1);
                } catch (Throwable ignored) {
                }
                // 先各状态第一段（最可能被播到），再补齐其余
                List<String> ordered = new ArrayList<String>();
                String[] keys = {"idle", "speak", "listen", "think", "happy", "sad", "drag", "interact"};
                for (String k : keys) {
                    Pool p = pools.get(k);
                    if (p != null && !p.list.isEmpty() && !ordered.contains(p.list.get(0)))
                        ordered.add(p.list.get(0));
                }
                for (Pool p : pools.values()) {
                    for (String fn : p.list) if (!ordered.contains(fn)) ordered.add(fn);
                }
                int n = 0;
                for (String fn : ordered) {
                    if (Thread.currentThread().isInterrupted()) break;
                    // 锁外解码，避免持有 decoded 锁 600ms 卡住主线程
                    if (decoded.containsKey(fn)) continue;
                    Movie m = gif(new File(dir, fn));
                    synchronized (decoded) { decoded.put(fn, m); }
                    n++;
                    if (n % 10 == 0) Log.d(TAG, "robot skin prewarm " + n + "/" + ordered.size());
                }
                Log.i(TAG, "robot skin prewarm done " + n + " segments");
            }
        }, "skin-prewarm").start();
    }

    private static Movie gif(File f) {
        if (f == null || !f.isFile()) return null;
        try {
            FileInputStream in = new FileInputStream(f);
            Movie m = Movie.decodeStream(in);
            in.close();
            return (m != null && m.width() > 0 && m.height() > 0) ? m : null;
        } catch (Throwable t) {
            Log.w(TAG, "robot skin gif failed: " + f.getName() + " " + t);
            return null;
        }
    }

    /**
     * 由 RobotIsland.onDraw 在「弹出缩放 / 轻颠 / 摇头」等 Canvas 变换之后调用。
     * bouncePx 是天线弹跳量（向上为正），与内置小球完全同步。
     */
    public void draw(Canvas cv, int w, int h, String mood, boolean closed,
                     float bouncePx, Paint pen) {
        pen.setAntiAlias(true);
        pen.setFilterBitmap(true);
        pen.setAlpha(255);
        if (webpMode) {
            drawWebp(cv, w, h, mood, pen);
            return;
        }
        if (gifMode) {
            drawGif(cv, w, h, mood, pen);
            return;
        }
        if (face != null) cv.drawBitmap(face, null, faceBox.at(w, h), pen);
        if (antenna != null) {
            RectF r = antBox.at(w, h);
            r.offset(0, -bouncePx);
            cv.drawBitmap(antenna, null, r, pen);
        }
        Bitmap e = closed ? eyes.get("closed") : pick(eyes, mood, "listen");
        if (e != null) cv.drawBitmap(e, null, eyeBox.at(w, h), pen);
        Bitmap m = pick(mouths, mood, "smile");
        if (m != null) cv.drawBitmap(m, null, mouthBox.at(w, h), pen);
    }

    private static Bitmap pick(Map<String, Bitmap> map, String key, String fallback) {
        Bitmap b = map.get(key);
        if (b == null) b = map.get(fallback);
        return b;
    }

    /** v0.5.4g：是否配置了互动动画池 */
    public boolean hasInteract() {
        Pool p = pools.get("interact");
        return p != null && !p.list.isEmpty();
    }

    /**
     * v0.5.4g：被点击 —— 随机播一段互动动画（dsh-pet 的害羞/敲桌/被抓等），
     * 播完自动回到当前状态动画。由 RobotIsland.poke() 调。
     */
    public void poke() {
        Pool p = pools.get("interact");
        if (p == null || p.list.isEmpty()) {
            return;
        }
        int n = p.list.size() == 1 ? 0 : (int) (Math.random() * p.list.size());
        long now = SystemClock.uptimeMillis();
        if (webpMode) {
            if (openClip(interactClip, p.list.get(n)) == null) return;
            webpInteractStart = now;
            webpInteractUntil = now + clipDurationMs(interactClip);
            Log.i(TAG, "robot skin poke -> webp interact[" + n + "] " + clipDurationMs(interactClip) + "ms");
            return;
        }
        interactMovie = movieOf(p.list.get(n));
        if (interactMovie == null) return;
        interactStart = now;
        int dur = interactMovie.duration();
        interactUntil = interactStart + (dur > 0 ? dur : 1500L);
        Log.i(TAG, "robot skin poke -> interact[" + n + "] " + (dur > 0 ? dur : 1500) + "ms");
    }

    /** v0.5.4g：拖动开始 —— 循环播「被拎起悬空」动画（skin.json 的 drag 键） */
    public void drag() {
        if (webpMode) {
            Pool p = pools.get("drag");
            if (p == null || p.list.isEmpty() || openClip(dragClip, p.list.get(0)) == null) return;
            webpDragStart = SystemClock.uptimeMillis();
            webpInteractUntil = 0;   // 拖动优先于点击互动
            return;
        }
        Movie m = firstGif("drag");
        if (m == null) return;
        dragMovie = m;
        dragStart = SystemClock.uptimeMillis();
        interactMovie = null;   // 拖动优先于点击互动
    }

    /** v0.5.4g：拖动结束 —— 停掉悬空动画，回常态 */
    public void stopDrag() {
        dragMovie = null;
        closeClip(dragClip);
    }

    /** 取某个 mood 池的第一段 GIF（drag 用单段） */
    private Movie firstGif(String key) {
        Pool p = pools.get(key);
        return (p == null || p.list.isEmpty()) ? null : movieOf(p.list.get(0));
    }

    /**
     * v0.5.4b/d：按心情挑 GIF 池逐帧播放；等高缩放、水平居中，缺键回退 idle。
     * 池里每段播完随机换下一段（避免与当前重复），模仿 dsh-pet 的随机小动作链。
     * v0.5.4g：拖动态 > 点击互动 > 当前 mood 的优先级播放。
     */
    private void drawGif(Canvas cv, int w, int h, String mood, Paint pen) {
        long now0 = SystemClock.uptimeMillis();
        // v0.5.4g：拖动中优先 —— 循环播悬空动画
        if (dragMovie != null) {
            int ddur = dragMovie.duration();
            if (ddur <= 0) ddur = 1000;
            drawOneGif(cv, w, h, dragMovie, (int) (now0 - dragStart) % ddur, pen);
            return;
        }
        if (interactMovie != null && now0 < interactUntil) {
            int idur = interactMovie.duration();
            if (idur <= 0) idur = 1500;
            drawOneGif(cv, w, h, interactMovie, (int) (now0 - interactStart) % idur, pen);
            return;
        }
        if (interactMovie != null) {
            interactMovie = null;   // 互动结束，回常态
        }
        Pool p = pools.get(mood);
        if (p == null) p = pools.get("idle");
        if (p == null) {
            Iterator<Pool> it = pools.values().iterator();
            p = it.hasNext() ? it.next() : null;
        }
        if (p == null || p.list.isEmpty()) return;
        long now = SystemClock.uptimeMillis();
        if (!p.started) {
            p.started = true;
            p.start = now;
        }
        Movie m = movieOf(p.list.get(p.idx));
        // v0.5.6：懒解码失败（文件缺失/损坏）时往后找一段可用的
        if (m == null && p.list.size() > 1) {
            for (int k = 1; k < p.list.size(); k++) {
                p.idx = (p.idx + 1) % p.list.size();
                m = movieOf(p.list.get(p.idx));
                if (m != null) break;
            }
        }
        if (m == null) return;
        int dur = m.duration();
        if (dur <= 0) dur = 1000;
        long el = now - p.start;
        if (el >= dur && p.list.size() > 0) {
            // v0.6.12：与 WebP 模式一致 —— 每段循环播 loopPasses 遍再随机换
            p.passCount++;
            if (p.passCount < passLoop || p.list.size() <= 1) {
                p.start = now;
                el = 0;
            } else {
                p.passCount = 0;
                if (p.list.size() > 1) {
                    int n = (int) (Math.random() * p.list.size());
                    if (n == p.idx) n = (n + 1) % p.list.size();
                    p.idx = n;
                }
                p.start = now;
                el = 0;
                Movie m2 = movieOf(p.list.get(p.idx));
                if (m2 != null) { m = m2; dur = m.duration(); if (dur <= 0) dur = 1000; }
            }
        }
        drawOneGif(cv, w, h, m, (int) (el % dur), pen);
    }

    /** v0.6.0：WebP 序列帧播放。优先级：拖动 > 点击互动 > 当前 mood 池。
     *  每池每段按 fps 逐帧解码，播完随机换下一段（与 GIF 版同逻辑）。 */
    private void drawWebp(Canvas cv, int w, int h, String mood, Paint pen) {
        long now = SystemClock.uptimeMillis();
        // 1) 拖动中：循环播悬空段
        if (dragClip.zip != null) {
            Bitmap b = frameAt(dragClip, now - webpDragStart);
            if (b != null) { drawBitmapFit(cv, w, h, b, pen); return; }
        }
        // 2) 点击互动：播完自动回常态
        if (interactClip.zip != null && now < webpInteractUntil) {
            Bitmap b = frameAt(interactClip, now - webpInteractStart);
            if (b != null) { drawBitmapFit(cv, w, h, b, pen); return; }
        }
        // 3) 主状态池
        Pool p = pools.get(mood);
        if (p == null) p = pools.get("idle");
        if (p == null) {
            Iterator<Pool> it = pools.values().iterator();
            p = it.hasNext() ? it.next() : null;
        }
        if (p == null || p.list.isEmpty()) return;
        if (!p.started) { p.started = true; p.start = now; }
        if (openClip(mainClip, p.list.get(p.idx)) == null) {
            // 该段缺失/损坏：换下一段再试
            if (p.list.size() > 1) {
                p.idx = (p.idx + 1) % p.list.size();
                p.start = now;
                if (openClip(mainClip, p.list.get(p.idx)) == null) return;
            } else return;
        }
        long el = now - p.start;
        int dur = clipDurationMs(mainClip);
        if (el >= dur) {
            // v0.6.12：往复式动作源 —— 每段循环播 loopPasses 遍再随机换下一段
            p.passCount++;
            if (p.passCount < passLoop || p.list.size() <= 1) {
                p.start = now;          // 同段再播一遍（frameAt 取模续播）
                el = 0;
            } else {
                p.passCount = 0;
                int n = (int) (Math.random() * p.list.size());
                if (n == p.idx) n = (n + 1) % p.list.size();
                p.idx = n;
                p.start = now;
                el = 0;
                openClip(mainClip, p.list.get(p.idx));
            }
        }
        Bitmap b = frameAt(mainClip, el);
        if (b != null) drawBitmapFit(cv, w, h, b, pen);
    }

    /** 等比按高度缩放、水平居中画一帧（与 drawOneGif 的变换一致） */
    private static void drawBitmapFit(Canvas cv, int w, int h, Bitmap b, Paint pen) {
        float k = h / (float) b.getHeight();
        float dw = b.getWidth() * k;
        int save = cv.save();
        cv.translate((w - dw) / 2f, 0f);
        cv.scale(k, k);
        cv.drawBitmap(b, 0, 0, pen);
        cv.restoreToCount(save);
    }

    /** 画一段 GIF 的指定帧：等高缩放、水平居中（v0.5.4g 抽出供互动段复用） */
    private static void drawOneGif(Canvas cv, int w, int h, Movie m, int timeMs, Paint pen) {
        m.setTime(timeMs);
        float k = h / (float) m.height();
        float dw = m.width() * k;
        int save = cv.save();
        cv.translate((w - dw) / 2f, 0f);
        cv.scale(k, k);
        m.draw(cv, 0, 0, pen);
        cv.restoreToCount(save);
    }

    private static Bitmap png(File f) {
        if (f == null || !f.isFile()) return null;
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap b = BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            if (b == null) return null;
            int max = Math.max(b.getWidth(), b.getHeight());
            if (max > 640) {
                float k = 640f / max;
                Bitmap small = Bitmap.createScaledBitmap(b,
                        Math.max(1, Math.round(b.getWidth() * k)),
                        Math.max(1, Math.round(b.getHeight() * k)), true);
                b.recycle();
                return small;
            }
            return b;
        } catch (Throwable t) {
            Log.w(TAG, "robot skin png failed: " + f.getName() + " " + t);
            return null;
        }
    }

    private static String readText(File f) {
        try {
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            return new String(out.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            Log.w(TAG, "robot skin read json failed: " + t);
            return null;
        }
    }
}
