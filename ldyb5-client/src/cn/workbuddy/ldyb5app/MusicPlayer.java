package cn.workbuddy.ldyb5app;

import android.content.Context;
import android.util.Log;

import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * v0.2.5：本地电台播放器（NAS 曲库功能已按需求移除）。
 *
 * 电台列表来自 JSON 导入，按优先级依次找：
 *   1. /sdcard/Android/data/cn.workbuddy.ldyb5app/files/radio.json（外部私有目录，adb 直接推）
 *   2. 内部 files/radio.json
 *   3. APK assets/radio.json（内置种子）
 * 接受两种形态：
 *   {"radios":[{"name":"CNR-1 中国之声","url":"http://..."}, ...]}
 *   [{"name":"...","url":"..."}, ...]
 *
 * 播放内核 media3 ExoPlayer 1.3.1（DefaultLoadControl 50s 缓冲），电台直连 CDN。
 *
 * ★ 播放中 MusicPlayer.playing = true，SessionController.idleWindowMs() 据此
 *   把会话空闲窗口拉长 —— 否则长节目被「主动断开连接」掐了。
 * ★ TTS 开始时 duck(true) 把电台压到 30%，否则听不见小智说话。
 */
public class MusicPlayer {

    private static final String TAG = "MusicPlayer";

    /** 单例引用，供 XiaoZhiWs 同步查询 */
    public static volatile MusicPlayer I = null;

    /** 播放中（会话空闲看门狗要看） */
    public static volatile boolean playing = false;

    // ---------------- v0.6.4：媒体种类（灵动岛据此换专属动作） ----------------
    /** 数值与 MediaServer.KIND_* 保持一致，方便 playUrl(kind) 直接透传 */
    public static final int K_NONE = -1;
    public static final int K_SONG = 1;
    public static final int K_RADIO = 2;
    public static final int K_BOOK = 3;

    /** 当前播放内容种类；-1 = 没有在播 */
    private volatile int curKind = K_NONE;

    /**
     * v0.6.4：给灵动岛用 —— 没在播返回 K_NONE，否则返回当前种类。
     * 用 static playing 兜底：暂停/停止后即使 curKind 残留也不算在播。
     * v0.6.10：doPause() 只 setPlayWhenReady(false)，state 仍是 READY、playing
     * 标志不动 → 暂停后这里仍返回种类，岛一直放媒体动画。补上 ExoPlayer 真实
     * 状态判断：playWhenReady=true 且 READY/BUFFERING 才算在播（BUFFERING 算是
     * 为了网络欠载抖动不闪回 idle）；用户暂停 / TTS 让路暂停 / ENDED / 出错都不算。
     */
    public static int playingKind() {
        MusicPlayer p = I;
        if (p == null || !playing) return K_NONE;
        ExoPlayer ep = p.ep;
        if (ep == null) return K_NONE;
        try {
            int st = ep.getPlaybackState();
            boolean real = ep.getPlayWhenReady()
                    && (st == Player.STATE_READY || st == Player.STATE_BUFFERING);
            if (!real) return K_NONE;
        } catch (Throwable t) {
            return K_NONE;
        }
        return p.curKind;
    }

    /**
     * v0.6.6：当前载入的内容种类（**暂停也算**，-1=没有）。
     * 定点播放/进度播报要在暂停时也能工作，所以不能用 playingKind()。
     */
    public int kindNow() {
        return ep == null ? K_NONE : curKind;
    }

    /** v0.6.6：是否已有播放器实例（可 seek / 查进度 / 查时长） */
    public boolean loaded() {
        return ep != null;
    }

    /** v0.6.6：播放器当前载入的标题（切集期间仍是上一集，用于等「目标集」真正就位） */
    public String loadedTitle() {
        return mediaTitleText;
    }

    /** TTS 期间的压音量（线性增益倍数） */
    private static final float DUCK_GAIN = 0.30f;

    private static class Station {
        String name;
        String url;
    }

    private final Context ctx;

    private ExoPlayer ep = null;
    private final List<Station> stations = new ArrayList<Station>();
    /** 当前台游标，-1=未播 */
    private int cursor = -1;

    private int volPct = 70;
    private boolean ducked = false;
    private boolean userPaused = false;
    // v0.4.3：让路暂停（可恢复）—— 用音量=0 而不是 doStop，保住 ExoPlayer 的播放位置
    private boolean yieldPaused = false;
    private String yieldPausedTitle = null;
    private boolean yieldPausedMedia = false;
    /**
     * v0.4.7：**sticky 让路期**（小智正在说话）。只由 pauseForYield/resumeYield 置位/清除，
     * 用户主动的 playUrl/radio/seek/pause/stop 调 cancelYield() 时【不清它】。
     *
     * 修的就是「媒体为小智让路没起效」：旧实现只在 pauseForYield 里对当前 ep
     * 做一次 setVolume(0f)，随后 TTS 期间语音点歌/点集触发 playUrl() → cancelYield()
     * 把让路标记清掉 → start() 新建的 ExoPlayer 按 ducked 音量正常起播，于是
     * 「小智说话的时候媒体还在播」。现在让路期是跨起播的持久状态：
     *   · 让路期内新建的播放器一律音量 0 + setPlayWhenReady(false)；
     *   · 让路结束（resumeYield）再统一放开音量与播放。
     */
    private boolean ttsYieldActive = false;
    private String lastError = null;

    // v0.4.0：媒体服务器播放（歌/书）。复用同一 ExoPlayer，但不进电台列表。
    private volatile boolean mediaMode = false;
    private volatile String mediaTitleText = null;
    private volatile long pendingSeekMs = 0;   // v0.4.1：起播 seek（有声书续播）

    // ---------------- v0.6.6：定点播放目标（跨「加载中被覆盖 / 播放器重建」保活） ----------------
    // 实测坑：刚切集时 seek 会被加载流程打回 0；服务端降级链换源时还会重建 ExoPlayer，
    // 连 pendingSeekMs 一起丢。所以把「用户要跳到哪儿」记成目标，起播后自检位置，
    // 对不上就补跳（最多 3 次），标题变了（换集/换歌）立刻作废。
    private volatile long seekGoalMs = 0;
    private volatile String seekGoalTitle = null;
    private ExoPlayer seekGoalOn = null;
    private int seekRetry = 3;

    public MusicPlayer(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        I = this;
    }

    // ============================ 电台列表加载 ============================

    /** 后台加载电台 JSON；失败只记日志，不影响其它功能。 */
    public void loadRadiosAsync() {
        new Thread(new Runnable() {
            public void run() {
                loadRadios();
            }
        }, "radio-load").start();
    }

    private synchronized void loadRadios() {
        String json = null;
        String src = null;
        // 1) 外部私有目录（adb push 最方便）
        try {
            java.io.File ext = ctx.getExternalFilesDir(null);
            if (ext != null) {
                java.io.File f = new java.io.File(ext, "radio.json");
                if (f.exists() && f.length() > 0) {
                    json = readFile(f);
                    src = f.getAbsolutePath();
                }
            }
        } catch (Throwable ignored) {
        }
        // 2) 内部 files/radio.json
        if (json == null) {
            try {
                java.io.File f = new java.io.File(ctx.getFilesDir(), "radio.json");
                if (f.exists() && f.length() > 0) {
                    json = readFile(f);
                    src = f.getAbsolutePath();
                }
            } catch (Throwable ignored) {
            }
        }
        // 3) APK 内置种子
        if (json == null) {
            try {
                java.io.InputStream in = ctx.getAssets().open("radio.json");
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bo.write(buf, 0, n);
                }
                in.close();
                json = new String(bo.toByteArray(), "UTF-8");
                src = "assets/radio.json";
            } catch (Throwable t) {
                Log.w(TAG, "no radio json anywhere", t);
                SessionLog.i("radio list not found (assets/files/sdcard)");
                return;
            }
        }
        try {
            String s = json.trim();
            JSONArray arr;
            if (s.startsWith("[")) {
                arr = new JSONArray(s);
            } else {
                JSONObject o = new JSONObject(s);
                arr = o.optJSONArray("radios");
                if (arr == null) {
                    arr = o.optJSONArray("stations");
                }
            }
            List<Station> out = new ArrayList<Station>();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject it = arr.optJSONObject(i);
                    if (it == null) {
                        continue;
                    }
                    Station st = new Station();
                    st.name = it.optString("name", "");
                    st.url = it.optString("url", "");
                    if (st.name.length() > 0 && st.url.length() > 0) {
                        out.add(st);
                    }
                }
            }
            synchronized (this) {
                stations.clear();
                stations.addAll(out);
            }
            String m = "radio list loaded: " + stations.size() + " stations from " + src;
            ScreenBus.musicReady = true;
            ScreenBus.bumpMusic();
            Log.i(TAG, m);
            SessionLog.i(m);
        } catch (Throwable t) {
            lastError = "radio json: " + t;
            Log.w(TAG, "radio json parse failed", t);
            SessionLog.i("radio json parse failed: " + t);
        }
    }

    private static String readFile(java.io.File f) throws Exception {
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        try {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
            }
            return new String(bo.toByteArray(), "UTF-8");
        } finally {
            in.close();
        }
    }

    // ============================ 控制（供 MCP 调用） ============================

    /** 按名称模糊匹配电台并播放（MCP self_radio_play） */
    public void play(String query) {
        radio(query);
    }

    /**
     * v0.4.0：播放媒体服务器给出的任意直链（歌曲/有声书单集）。
     * 复用 start() 的 ExoPlayer 构建，用临时 Station 承载，不进本地电台列表。
     */
    public void playUrl(final String url, final String title, final int kind) {
        playUrl(url, title, kind, 0);
    }

    /** v0.4.1：startSec>0 时起播后 seek 到该秒（有声书续播，服务端 offset 字段） */
    public void playUrl(final String url, final String title, final int kind, final long startSec) {
        final String t = title == null ? "媒体" : title;
        main.post(new Runnable() {
            public void run() {
                cancelYield();   // v0.4.3：起播（新歌/切歌）→ 清掉让路标记
                mediaMode = true;
                // v0.6.4：记下种类（歌/书），灵动岛据此换专属动作
                curKind = (kind == 0) ? K_SONG : kind;
                mediaTitleText = t;
                // v0.6.6：同一集因换源/降级链重建播放器时，刚点的跳转要跟过来
                if (startSec > 0) {
                    pendingSeekMs = startSec * 1000L;
                } else if (seekGoalMs > 0 && t.equals(seekGoalTitle)) {
                    pendingSeekMs = seekGoalMs;
                } else {
                    pendingSeekMs = 0;
                }
                Station s = new Station();
                s.name = t;
                s.url = url;
                start(s);
                Log.i(TAG, "media playUrl kind=" + kind + " title=" + t + " seekMs=" + pendingSeekMs);
            }
        });
    }

    /** v0.4.0：当前播放位置秒数；进度上报与歌词同步都用它 */
    public long playbackPosSec() {
        return playbackPosMs() / 1000L;
    }

    /**
     * v0.4.4e：ExoPlayer 的所有查询必须在创建它的线程（这里是 main）执行。
     *
     * 之前 MediaServer 的 tick / 上报线程直接调 ep.getCurrentPosition()，
     * 命中 `Player is accessed on the wrong thread` 被 catch 后返回 0 ——
     * 这就是「歌词取到了但 ▶ 永远停第一行」真正根因，不是播放器不走时。
     * 这里统一 post 回 main 同步取值，最多等 500ms。
     */
    public long playbackPosMs() {
        final ExoPlayer p = ep;
        if (p == null) return 0;
        final long[] out = new long[]{0};
        runOnMain(new Runnable() {
            public void run() {
                try {
                    out[0] = p.getCurrentPosition();
                } catch (Throwable t) {
                    out[0] = 0;
                }
            }
        });
        return out[0];
    }

    /** v0.4.5：总时长毫秒（直播流通常返回 <=0，UI 据此禁用拖动）。查询回 main 线程。 */
    public long durationMs() {
        final ExoPlayer p = ep;
        if (p == null) return 0;
        final long[] out = new long[]{0};
        runOnMain(new Runnable() {
            public void run() {
                try {
                    long d = p.getDuration();
                    out[0] = d > 0 ? d : 0;
                } catch (Throwable t) {
                    out[0] = 0;
                }
            }
        });
        return out[0];
    }

    /** v0.4.5：拖动进度条跳转（用户主动操作 → 清让路标记）。seek 必须在 main 线程。 */
    public void seekTo(final long ms) {
        main.post(new Runnable() {
            public void run() {
                cancelYield();
                if (ep == null) return;
                seekGoalMs = ms;
                seekGoalTitle = mediaTitleText;
                seekGoalOn = ep;
                seekRetry = 3;
                applySeek(ms);
                main.removeCallbacks(verifySeek);
                main.postDelayed(verifySeek, 1200);
            }
        });
    }

    /** v0.6.7：作废遗留的跳转目标（新起播时调用，避免旧目标被当成本次起播位置） */
    public void clearSeekGoal() {
        main.post(new Runnable() {
            public void run() {
                seekGoalMs = 0;
                seekGoalTitle = null;
                seekGoalOn = null;
                main.removeCallbacks(verifySeek);
            }
        });
    }

    /** 真正下发 seek：播放器还没 READY 就挂到 READY 回调上，否则会被加载流程覆盖 */
    private void applySeek(long ms) {
        ExoPlayer p = ep;
        if (p == null) return;
        try {
            int st = p.getPlaybackState();
            if (ms > 0 && st != ExoPlayer.STATE_READY) {
                pendingSeekMs = ms;
                SessionLog.i("seek deferred -> " + ms + "ms (state=" + st + ")");
                return;
            }
            p.seekTo(ms);
        } catch (Throwable t) {
            Log.w(TAG, "seekTo failed: " + t);
        }
    }

    /**
     * v0.6.6：跳转自检。1.2s 后看位置是否真的落在目标附近（±4s）：
     * · 播放器被重建（换源/降级链）→ 把目标接到新实例上，再等一轮；
     * · 位置被打回 0 / 偏离 → 补跳，最多 3 次；
     * · 标题变了（换集/换歌/停播）→ 目标作废，绝不跨内容乱跳。
     */
    private final Runnable verifySeek = new Runnable() {
        public void run() {
            long goal = seekGoalMs;
            if (goal <= 0) return;
            ExoPlayer p = ep;
            String now = mediaTitleText;
            if (p == null || now == null || !now.equals(seekGoalTitle)) {
                seekGoalMs = 0;
                return;
            }
            if (p != seekGoalOn) {          // 播放器被重建：目标转移过去
                seekGoalOn = p;
                applySeek(goal);
                SessionLog.i("seek rebind to new player -> " + goal + "ms");
                main.postDelayed(this, 1500);
                return;
            }
            long pos = -1;
            try {
                pos = p.getCurrentPosition();
            } catch (Throwable ignore) {
            }
            if (pos >= 0 && Math.abs(pos - goal) <= 4000L) {
                seekGoalMs = 0;
                return;
            }
            if (seekRetry-- <= 0) {
                SessionLog.i("seek verify give up: pos=" + pos + " target=" + goal);
                seekGoalMs = 0;
                return;
            }
            SessionLog.i("seek verify retry: pos=" + pos + " target=" + goal);
            applySeek(goal);
            main.postDelayed(this, 1500);
        }
    };

    /** DEBUG_MEDIA pos 用：把 ExoPlayer 内部状态打出来（同样回 main 线程读） */
    public String describeState() {
        final ExoPlayer p = ep;
        if (p == null) return "ep=null";
        final String[] out = new String[]{"?"};
        runOnMain(new Runnable() {
            public void run() {
                try {
                    out[0] = "state=" + p.getPlaybackState()
                            + " playWhenReady=" + p.getPlayWhenReady()
                            + " isPlaying=" + p.isPlaying()
                            + " pos=" + p.getCurrentPosition()
                            + " dur=" + p.getDuration()
                            + " buffered=" + p.getBufferedPosition()
                            + " yield=" + yieldPaused
                            + " ttsYield=" + ttsYieldActive
                            + " media=" + mediaMode;
                } catch (Throwable t) {
                    out[0] = "describe failed: " + t;
                }
            }
        });
        return out[0];
    }

    /** 在 main 线程同步跑一段查询；已是 main 则直接跑。 */
    private void runOnMain(Runnable r) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            r.run();
            return;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        main.post(new Runnable() {
            public void run() {
                try {
                    r.run();
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            latch.await(500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public void radio(String name) {
        final String q = name;
        main.post(new Runnable() {
            public void run() {
                cancelYield();   // v0.4.3：手动换台 → 清掉让路标记
                doRadio(q);
            }
        });
    }

    public void pause() {
        main.post(new Runnable() {
            public void run() {
                cancelYield();   // v0.4.3：手动暂停 → 让路结束不再自动恢复
                doPause();
            }
        });
    }

    public void resume() {
        main.post(new Runnable() {
            public void run() {
                cancelYield();   // v0.4.3：手动恢复 → 清掉让路标记
                doResume();
            }
        });
    }

    /**
     * v0.3.26：**幂等**暂停 + 返回真实结果文案。
     *
     * 旧实现 `self_radio_pause` 无条件播报「已暂停」——但 pause() 是
     * main.post 异步的，且重复调用/状态已变时播报会与事实相反
     * （用户实测：「在放的时候说暂停了，暂停了说在播放」）。
     * 这里用同步计数等待 pause 真正执行完，再按执行后的真实状态给文案。
     */
    public String ensurePaused() {
        if (isPaused()) {
            return "电台已经是暂停状态";
        }
        if (!playing) {
            pause();
            return "电台当前没有在播放";
        }
        pause();
        return "已暂停电台";
    }

    /** v0.3.26：幂等续播 + 返回真实结果文案（与 ensurePaused 对称）。 */
    public String ensureResumed() {
        if (playing && !isPaused()) {
            return "电台已经在播放";
        }
        resume();
        return "继续播放电台";
    }

    public void stop() {
        main.post(new Runnable() {
            public void run() {
                cancelYield();   // v0.4.3：手动停止 → 让路结束不再自动恢复
                doStop();
            }
        });
    }

    /** 下一台 */
    public void next() {
        main.post(new Runnable() {
            public void run() {
                cancelYield();
                doNext();
            }
        });
    }

    /** 上一台 */
    public void prev() {
        main.post(new Runnable() {
            public void run() {
                cancelYield();
                doPrev();
            }
        });
    }

    /** TTS 期间压低电台，让小智能被听见 */
    public void duck(boolean on) {
        main.post(new Runnable() {
            public void run() {
                ducked = on;
                applyGain();
            }
        });
    }

    /**
     * v0.3.12：电台开播即暂停酷我（音乐/电台互斥）。
     * 挂在「真正出声」的两个点（ExoPlayer STATE_READY / resume 的 play），
     * 因此 MCP、设置页手点、列表手点等所有入口都覆盖 —— 不再依赖各入口自觉。
     * 先 notePauseRequested 上守卫，避免暂停指令在途时酷我的 PLAYING 上报
     * 被 KuwoController 当成「酷我开播」而反停电台。
     */
    private void pauseKuwoIfPlaying() {
        if (KuwoController.isPlaying()) {
            KuwoController.notePauseRequested();
            KuwoController.playPause();
            SessionLog.i("radio audible -> kuwo paused (mutex)");
        }
    }

    /** ldyb5：静态入口（TTS 期压音量，空安全） */
    public static void duckAll(boolean on) {
        MusicPlayer p = I;
        if (p != null) p.duck(on);
    }

    /**
     * v0.4.3「音乐为本人让路」：唤醒即暂停（音量归零、不释放播放器），
     * 小智说完再 resumeYield()。只对「正在出声」的播放生效，已暂停/停止的不碰，
     * 因此手动停播的不会被误恢复。
     *
     * v0.4.7：无论当前有没有在播，都先置 sticky 让路期 —— 之后 TTS 期间新建的
     * 播放器（语音点歌/点集）也必须继续保持静音+暂停，直到 resumeYield()。
     */
    public void pauseForYield() {
        main.post(new Runnable() {
            public void run() {
                ttsYieldActive = true;   // v0.4.7：sticky，先于任何 early-return
                if (!playing || ep == null) return;
                if (!yieldPaused) {
                    yieldPaused = true;
                    yieldPausedTitle = currentTitle();
                    yieldPausedMedia = mediaMode;
                }
                try {
                    ep.setVolume(0f);
                    // v0.4.7：真暂停而不只是静音 —— 否则进度继续走、STATE_READY
                    // 的 applyGain 也可能把音量放开。媒体直链保住 position。
                    ep.setPlayWhenReady(false);
                } catch (Throwable ignored) {
                }
                SessionLog.i("yield pause: " + yieldPausedTitle
                        + " (sticky, playWhenReady held)");
            }
        });
    }

    /**
     * v0.4.7：让路结束 —— 无条件清 sticky 状态，再统一放开音量与播放。
     * 不再以 yieldPaused 作为恢复门槛：TTS 期间语音点歌会走 playUrl()→cancelYield()
     * 清掉 yieldPaused，但那首歌仍应在小智说完后继续播。
     * 手动停播（ep=null）/ 手动暂停（userPaused=true）靠状态位自然不恢复。
     */
    public void resumeYield() {
        main.post(new Runnable() {
            public void run() {
                // 幂等：onTtsStop 里 musicYieldEnd() 与 wakeYieldEnd() 都会调到
                if (!ttsYieldActive && !yieldPaused) return;
                ttsYieldActive = false;   // 无条件清，防止 wakeYield 分支漏调导致永久静音
                yieldPaused = false;
                yieldPausedTitle = null;
                yieldPausedMedia = false;
                if (!playing || ep == null) return;
                applyGain();
                if (!userPaused) {
                    try {
                        ep.setPlayWhenReady(true);
                    } catch (Throwable ignored) {
                    }
                }
                SessionLog.i("yield resume" + (userPaused ? " (user-paused, stay)" : ""));
            }
        });
    }

    /**
     * 任何用户主动的播放/停止/切曲都要作废「让路恢复标记」。
     * v0.4.7：只清 yieldPaused*，**不动 ttsYieldActive** —— 让路期是 sticky 的，
     * 清了就会让 TTS 期间的新起播带着正常音量出声（本次修复的 bug）。
     */
    public void cancelYield() {
        yieldPaused = false;
        yieldPausedTitle = null;
        yieldPausedMedia = false;
    }

    public static void cancelYieldAll() {
        MusicPlayer p = I;
        if (p != null) p.cancelYield();
    }

    /** v0.6.3：是否处于 TTS 让路期（供 SessionController 的延迟恢复回调判断，免把新一轮语音盖掉） */
    public boolean inTtsYield() {
        return ttsYieldActive;
    }

    /** ldyb5：任何播放状态变化后叫一下屏幕 UI */
    private void notifyUi() {
        ScreenBus.bumpMusic();
    }

    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());

    // ==================== ScreenUI 取数接口（ldyb5） ====================

    /** 电台名快照，供屏幕 UI 列表 */
    public synchronized java.util.List<String> radioNames() {
        java.util.List<String> out = new java.util.ArrayList<String>();
        for (Station t : stations) {
            out.add(t.name);
        }
        return out;
    }

    /** 当前播放台名（UI 高亮用，可能为 null）。
     *  v0.3.12：没在播（停止/出错/未开始）返回 null —— 旧实现只看 cursor，
     *  doStop 为 resume 保留 cursor 导致停止后黄标和「♪ 正在播」行赖着不走，
     *  与按钮/实际播放互相矛盾（2026-10-25 用户实测）。 */
    public synchronized String currentTitle() {
        if (!playing) return null;
        if (mediaMode) return mediaTitleText;
        if (cursor < 0 || cursor >= stations.size()) return null;
        return stations.get(cursor).name;
    }

    /** 是否处于暂停（区别于从未播放） */
    public boolean isPaused() { return userPaused; }

    /** 给 MCP self_radio_status 用的同步描述 */
    public String describe() {
        if (cursor < 0 || cursor >= stations.size()) {
            return "当前没有在播放电台";
        }
        // v0.3.3：暂停语义已并入停止 —— 没在播就是「已停止」，按播放可重开
        return (playing ? "正在播放电台：" : "已停止（按播放键重开）：")
                + stations.get(cursor).name;
    }

    // ============================ 内部实现（主线程） ============================

    private void doRadio(String name) {
        mediaMode = false;   // v0.4.0：切回电台，媒体标题不再生效
        mediaTitleText = null;
        if (stations.isEmpty()) {
            loadRadios();
        }
        if (stations.isEmpty()) {
            SessionLog.i("radio: list empty for " + name);
            return;
        }
        Station best = null;
        String q = (name == null) ? "" : name.toLowerCase(Locale.US).trim();
        if (q.length() > 0) {
            // 精确包含优先，其次任意字符命中
            for (Station t : stations) {
                if (t.name.toLowerCase(Locale.US).contains(q)) {
                    best = t;
                    break;
                }
            }
            if (best == null) {
                for (Station t : stations) {
                    boolean all = true;
                    for (int i = 0; i < q.length(); i++) {
                        if (t.name.indexOf(q.charAt(i)) < 0) {
                            all = false;
                            break;
                        }
                    }
                    if (all) {
                        best = t;
                        break;
                    }
                }
            }
        }
        if (best == null) {
            SessionLog.i("radio: no station match " + name);
            notifyUi();
            return;
        }
        cursor = stations.indexOf(best);
        userPaused = false;
        curKind = K_RADIO;   // v0.6.4
        start(best);
    }

    private void doNext() {
        if (stations.isEmpty()) {
            return;
        }
        cursor = (cursor + 1) % stations.size();
        curKind = K_RADIO;   // v0.6.4
        start(stations.get(cursor));
    }

    private void doPrev() {
        if (stations.isEmpty()) {
            return;
        }
        cursor = (cursor - 1 + stations.size()) % stations.size();
        curKind = K_RADIO;   // v0.6.4
        start(stations.get(cursor));
    }

    private void start(Station t) {
        releaseEp();
        userPaused = false;
        try {
            // ExoPlayer：默认 LoadControl 缓冲 50s / 欠载阈值 5s，
            // 网络流欠载恢复远好于 MediaPlayer 8.1（v0.2.3）
            DefaultLoadControl lc = new DefaultLoadControl.Builder()
                    .setBufferDurationsMs(50000, 50000, 2500, 5000)
                    .setPrioritizeTimeOverSizeThresholds(true)
                    .build();
            final ExoPlayer p = new ExoPlayer.Builder(ctx)
                    .setLoadControl(lc)
                    .build();
            // v0.5.3：每个播放器实例只处理一次 STATE_ENDED，防止重复续播
            final boolean[] endedFired = {false};
            p.addListener(new Player.Listener() {
                public void onPlaybackStateChanged(int state) {
                    if (state == Player.STATE_READY) {
                        playing = true;
                        if (pendingSeekMs > 0) {
                            long ms = pendingSeekMs;
                            pendingSeekMs = 0;
                            try { p.seekTo(ms); } catch (Throwable ignored) {}
                        }
                        applyGain();
                        pauseKuwoIfPlaying();   // v0.3.12：互斥 —— 电台出声即停酷我
                        String m = "radio start: " + describe();
                        Log.i(TAG, m);
                        SessionLog.i(m);
                        notifyUi();
                    } else if (state == Player.STATE_ENDED) {
                        playing = false;
                        notifyUi();
                        // v0.5.3：媒体服务器歌曲/有声书播完 → 自动按列表续播。
                        //   · 电台直播流不会 ENDED，不会走到这里；
                        //   · 主动 stop / 切台时 ep 已置空，ep == p 挡住 release 后的迟到回调；
                        //   · playIndex 内含同步网络请求，必须丢到后台线程；新播放器由
                        //     playUrl() 内部 post 回主线程创建，避开在回调栈里 release 自己。
                        if (!endedFired[0] && ep == p && mediaMode && !userPaused) {
                            endedFired[0] = true;
                            final MediaServer ms = MediaServer.I;
                            if (ms != null) {
                                new Thread(new Runnable() {
                                    public void run() {
                                        ms.autoNextOnEnd();
                                    }
                                }, "media-autonext").start();
                                SessionLog.i("track ended -> auto next");
                            }
                        }
                    } else if (state == Player.STATE_BUFFERING) {
                        SessionLog.i("radio buffering (load)");
                    }
                }

                public void onIsPlayingChanged(boolean isPlaying) {
                    if (!isPlaying && playing && !userPaused) {
                        SessionLog.i("radio underrun (.isPlaying=false)");
                    }
                    notifyUi();
                }

                public void onPlayerError(PlaybackException error) {
                    playing = false;
                    lastError = String.valueOf(error);
                    Throwable c = error.getCause();
                    String cd = error.getErrorCodeName();
                    String info = "radio error: " + cd + " | " + lastError
                            + (c == null ? "" : " | cause=" + c.getClass().getSimpleName()
                            + ": " + c.getMessage());
                    SessionLog.i(info);
                    Log.w(TAG, info);
                    notifyUi();
                    // v0.6.8：媒体在播中起播失败（直链 502/过期）→ 交给列表自动跳下一首，
                    // 不让「播完第一首就永远停」；电台直播流与用户已暂停的不跳。
                    if (mediaMode && !userPaused) {
                        final MediaServer ms2 = MediaServer.I;
                        if (ms2 != null) {
                            new Thread(new Runnable() {
                                public void run() {
                                    ms2.onPlaybackError();
                                }
                            }, "media-errskip").start();
                        }
                    }
                }
            });
            String shortUrl = t.url == null ? "null" : (t.url.length() > 160
                    ? t.url.substring(0, 160) + "...(" + t.url.length() + ")" : t.url);
            Log.i(TAG, "player start url=" + shortUrl);
            SessionLog.i("player start url=" + shortUrl);
            p.setMediaItem(MediaItem.fromUri(t.url));
            // v0.4.7：让路期（小智正在说话）内新建的播放器一律静音 + 暂停，
            // 等 resumeYield() 统一放开。否则语音点歌/点集会绕过让路直接出声。
            p.setVolume(ttsYieldActive ? 0f
                    : volPct / 100f * (ducked ? DUCK_GAIN : 1f));
            p.prepare();
            p.play();
            if (ttsYieldActive) {
                try {
                    p.setPlayWhenReady(false);
                } catch (Throwable ignored) {
                }
            }
            ep = p;
            notifyUi();
        } catch (Throwable e) {
            playing = false;
            lastError = String.valueOf(e);
            SessionLog.i("radio open failed: " + e);
        }
    }

    private void doPause() {
        // v0.4.5：暂停语义分流 ——
        //   · 媒体服务器歌曲/有声书（mediaMode）：ExoPlayer 真暂停，保住 position，
        //     配可拖动进度条，下次 resume 从原位续播。
        //   · 本地电台直播流：CDN 不给旧数据，挂解码器没意义，仍按停止处理
        //     （v0.3.3 行为），cursor 保留、再按播放重开当前台。
        ExoPlayer p = ep;
        if (mediaMode && p != null) {
            try {
                p.setPlayWhenReady(false);
                userPaused = true;
                notifyUi();
                SessionLog.i("media paused (position kept)");
                return;
            } catch (Throwable ignored) {
            }
        }
        doStop();
    }

    private void doResume() {
        ExoPlayer p = ep;
        if (p == null) {
            // v0.3.3：停止后再按播放 → 重新连上之前播的台（直播流没有断点，
            // 重开 = 重新起一条流；cursor 在 stop 时保留）
            if (cursor >= 0 && cursor < stations.size()) {
                Station t = stations.get(cursor);
                String m = "radio replay after stop: " + t.name;
                Log.i(TAG, m);
                SessionLog.i(m);
                start(t);
            } else {
                SessionLog.i("radio resume: nothing played before, ignored");
            }
            return;
        }
        try {
            p.play();
            userPaused = false;
            playing = true;
            if (ttsYieldActive) {
                // v0.4.7：让路期内手动点播放也不许出声，等 resumeYield() 放开
                try { p.setPlayWhenReady(false); } catch (Throwable ignored) {}
            }
            applyGain();
            pauseKuwoIfPlaying();   // v0.3.12：互斥 —— 电台恢复播出即停酷我
            SessionLog.i("radio resumed");
            notifyUi();
        } catch (Throwable t) {
            SessionLog.i("radio resume failed: " + t);
        }
    }

    private void doStop() {
        releaseEp();
        playing = false;
        userPaused = false;
        mediaMode = false;
        mediaTitleText = null;
        curKind = K_NONE;   // v0.6.4
        seekGoalMs = 0;     // v0.6.6：停播作废未完成的跳转
        SessionLog.i("radio stopped");
        notifyUi();
    }

    private void applyGain() {
        ExoPlayer p = ep;
        if (p != null) {
            try {
                // v0.4.7：sticky 让路期优先（音量=0），duck / 新建播放器都不能解除静音。
                // 用 ttsYieldActive 而非 yieldPaused：后者会被 cancelYield() 清掉。
                p.setVolume(ttsYieldActive ? 0f
                        : volPct / 100f * (ducked ? DUCK_GAIN : 1f));
            } catch (Throwable ignored) {
            }
        }
    }

    private void releaseEp() {
        ExoPlayer p = ep;
        ep = null;
        playing = false;
        if (p == null) {
            return;
        }
        try {
            p.stop();
        } catch (Throwable ignored) {
        }
        try {
            p.release();
        } catch (Throwable ignored) {
        }
    }
}
