package cn.workbuddy.ldyb5app;

import android.content.Context;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * v0.4.0：MyXiaoZhi_MediaServer 接入层。
 *
 * 服务端协议（V1.7.56，实测契约见 LDY-B5_XiaoZhi_Client_Release/MEDIASERVER_PLAN.md）：
 *   /index.json          → radios[{name,url}]
 *   /api/search?q=       → list[{title,artist,source,rid,url}]
 *   /api/ab/pick?q=&ep=  → {ok,url,ep,title,dur,offset,book,narrator,items[{ep,title,url}]}
 *   /api/lyric?rid=&source= → {lines:[{time,text}],lrc,via}（服务端已代理洛雪源）
 *   POST /v1/pos         → 进度 + 播放记录（字段 devId/devName/kind/q/book/ep/pos/dur/fin/title/rid）
 *   /v1/resume?q=&dev=   → {found,ep,pos,off}（续播，off 已回退10秒）
 *
 * 注意：不要用 /ap/ 前缀、不要带 dev=ap 或 ?fmt=，否则服务端回 8bit 裸 PCM（给 ESP32 的），
 * 我们要原始 mp3/m4a 直链给 ExoPlayer。
 *
 * 无服务端（地址未配置）时所有方法返回空/本地数据，不抛异常；电台始终可用（本地 radio.json）。
 */
public final class MediaServer {

    private static final String TAG = "L5CLIENT";
    private static final long PERIOD_MS = 15000;      // 进度上报周期（与 R1 一致 15s）

    public static final int KIND_NONE = 0;
    public static final int KIND_SONG = 1;
    public static final int KIND_RADIO = 2;
    public static final int KIND_BOOK = 3;

    public static volatile MediaServer I;

    private Context app;
    private OkHttpClient http;
    private String devId = "";
    private String devName = "LDY-B5";
    /** v0.4.8：旧版占位 MAC 身份，续播查询兜底用（换 ID 后旧进度不至于断掉） */
    private static final String LEGACY_DEV_ID = "020000000000";
    private String base = "";                         // 每次请求前从 AppSettings 读（设置即时生效）

    // 播放源状态
    private volatile int kind = KIND_NONE;
    private volatile String q = "";
    private volatile String title = "";
    private volatile String rid = "";
    private volatile String source = "";
    private volatile String book = "";
    private volatile String series = "";          // pick 的 series（合集名，用于本地书库匹配）
    private volatile boolean localBook = false;   // 当前章节表来自本地书库（/m/ 直链）
    private volatile boolean localMusic = false;  // v0.4.3：当前歌单来自服务端本地音乐库 /m/
    private volatile String resSrc = "";          // v0.4.3：/api/src 给出的权威来源码
    private volatile int ep = 0;
    private volatile List<Entry> entries = new ArrayList<Entry>();
    // v0.4.6：当前播放项在 entries 里的下标（-1=无）—— 供 ScreenUI 列表精确高亮
    private volatile int curEntryIdx = -1;
    private volatile List<LyricLine> lines = new ArrayList<LyricLine>();
    private volatile int curIdx = -1;
    private volatile int lastReportSec = -1;
    private volatile long durSec = 0;
    private volatile long baseSec = 0;                // 续播起点偏移（集内秒）
    // v0.6.7 ★ 起播锚点：换集/换源瞬间播放器位置不可信（旧实例=上一集末尾，新实例=0），
    // 这段时间上报一律用「本次起播的集内起点」，否则会把上一集的位置写成这一集的进度，
    // 用户下次「继续听」就会直接落到末尾，还会一级一级往后传染。
    private volatile long startAnchorSec = 0;
    private volatile long posGuardUntil = 0L;          // 锚点保护窗结束时刻（ms）
    private volatile boolean lastPlaying = false;      // v0.6.7：上一轮是否「在播」（暂停跃变检测）
    private volatile String pickUrl = "";             // /api/ab/pick 顶层可播地址（含续播偏移）
    private volatile String playUrl = "";             // v0.4.3：当前实际播放地址（供 /api/src 判来源）
    // v0.4.6：切到电台页前保存的媒体列表快照 —— 供电台页「歌单/节目」按钮返回
    private volatile int savedKind = KIND_NONE;
    private volatile List<Entry> savedEntries = new ArrayList<Entry>();
    private volatile int savedCurIdx = -1;

    // v0.4.7：在线有声书（忽略本地）+ 章节分页续播
    private volatile boolean onlineOnly = false;   // 本轮书单是否「在线-only」（不碰本地书库）
    private volatile boolean bookPaged = false;    // 章节列表是否分页模式
    private volatile int bookPage = 1;
    private volatile int bookPageSize = 200;
    private volatile int bookTotal = 0;
    private volatile boolean bookHasMore = false;
    private volatile String bookQuery = "";        // 翻页用的书名（服务端认得的那本）
    private volatile String bookSource = "";
    private volatile String bookAlbumId = "";
    private static final int BOOK_PAGE_SIZE = 200; // /api/ab/episodes 的 size 上限即 200
    /** v0.6.6：最近一次起播请求时刻 —— 「刚下单还没出声」的窗口里，跳转要等一下而不是直接拒绝 */
    private volatile long lastPlayReqAt = 0L;
    private volatile boolean running = true;
    private Thread tickThread;
    // v0.4.3：上报统一在后台线程执行（playIndex 可能由界面点击在主线程触发）
    private final java.util.concurrent.ExecutorService reportExec =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    /** 列表项：display=右栏文字，sub=副信息（可空），url/rid/source/ep 供点播 */
    public static final class Entry {
        public final String display;
        public final String url;
        public final String rid;
        public final String source;
        public final int ep;
        public final String title;
        public final String artist;
        public final long startSec;   // 续播集内偏移（秒），0 表示从头
        Entry(String display, String url, String rid, String source, int ep, String title, String artist) {
            this(display, url, rid, source, ep, title, artist, 0);
        }
        Entry(String display, String url, String rid, String source, int ep, String title,
              String artist, long startSec) {
            this.display = display; this.url = url; this.rid = rid; this.source = source;
            this.ep = ep; this.title = title; this.artist = artist; this.startSec = startSec;
        }
    }

    public static final class LyricLine {
        public final float time;
        public final String text;
        LyricLine(float time, String text) { this.time = time; this.text = text; }
    }

    private MediaServer() {
    }

    public static MediaServer get(Context c) {
        if (I == null) {
            synchronized (MediaServer.class) {
                if (I == null) I = new MediaServer();
            }
        }
        I.init(c);
        return I;
    }

    private void init(Context c) {
        if (app == null) {
            app = c.getApplicationContext();
            http = new OkHttpClient.Builder()
                    .connectTimeout(8, TimeUnit.SECONDS)
                    .readTimeout(15, TimeUnit.SECONDS)
                    .writeTimeout(10, TimeUnit.SECONDS)
                    .build();
            devId = mac12(app);
            devName = "LDY-B5-" + (devId.length() >= 4 ? devId.substring(devId.length() - 4) : "0000");
            Log.i(TAG, "MediaServer init devId=" + devId + " devName=" + devName);
        }
        // v0.4.9：Ldyb5ClientService.onDestroy() 会调 onDestroy() 把 running 置 false
        // 并 interrupt tick 线程；但本类是静态单例，Service 重启后 init() 里
        // 「app != null → return」会让 startTick() 永远不再执行 —— 于是歌词停在
        // 第一行、进度也不再上报（真机 /proc 里 media-tick 线程直接消失）。
        // 改成每次 get() 都检查线程存活性，死了就复活。
        ensureTick();
    }

    /** 保证后台进度/歌词 tick 线程存活；被 Service 生命周期停掉后可自愈重启。 */
    private synchronized void ensureTick() {
        if (running && tickThread != null && tickThread.isAlive()) return;
        running = true;
        startTick();
        Log.i(TAG, "media tick (re)started");
    }

    /**
     * v0.4.8：设备唯一标识 —— 不再用 WifiManager 的占位 MAC。
     *
     * Android 6+ 起 WifiInfo.getMacAddress() 恒定返回 02:00:00:00:00:00，于是所有
     * ldyb5 都上报同一个 devId=020000000000：服务端设备列表里两台机器显示成同一台、
     * 播放进度互串，名字后缀还恰好是 0000。而 /sys/class/net/wlan0/address 能读到
     * 真实 MAC（OtaClient.deviceId() 就是这么取的），两处身份统一后每台机器都唯一。
     *
     * 优先级：① sysfs 真实 MAC（wlan0 → eth0 → 其余接口）→ ② WifiManager（同样
     * 过滤占位）→ ③ ANDROID_ID → ④ 持久化随机 12 位（每设备一次，绝不用固定 0000）。
     */
    private static String mac12(Context c) {
        String m = sysfsMac();
        if (m == null) {
            try {
                WifiManager wm = (WifiManager) c.getSystemService(Context.WIFI_SERVICE);
                WifiInfo wi = wm == null ? null : wm.getConnectionInfo();
                m = normMac12(wi == null ? null : wi.getMacAddress());
            } catch (Throwable ignored) {
            }
        }
        if (m == null) {
            try {
                String aid = Settings.Secure.getString(c.getContentResolver(),
                        Settings.Secure.ANDROID_ID);
                String h = aid == null ? null : aid.toUpperCase().replaceAll("[^0-9A-F]", "");
                if (h != null && h.length() >= 12) m = h.substring(0, 12);
            } catch (Throwable ignored) {
            }
        }
        if (m == null) m = stableRandom12(c);
        return m;
    }

    /** 读 sysfs 真实 MAC：优先 wlan0 / eth0，再遍历其余接口；过滤占位与无效值 */
    private static String sysfsMac() {
        String[] prefer = {"wlan0", "eth0"};
        for (int i = 0; i < prefer.length; i++) {
            String m = readIfMac(prefer[i]);
            if (m != null) return m;
        }
        try {
            java.io.File dir = new java.io.File("/sys/class/net");
            String[] all = dir.list();
            if (all != null) {
                for (int i = 0; i < all.length; i++) {
                    String iface = all[i];
                    if ("lo".equals(iface) || "wlan0".equals(iface) || "eth0".equals(iface)) continue;
                    String m = readIfMac(iface);
                    if (m != null) return m;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String readIfMac(String iface) {
        java.io.BufferedReader r = null;
        try {
            r = new java.io.BufferedReader(new java.io.FileReader(
                    "/sys/class/net/" + iface + "/address"));
            return normMac12(r.readLine());
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (r != null) {
                try {
                    r.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 规范化为 12 位大写十六进制；全零 / Android 占位 02:00:00:00:00:00 / 组播位判无效 */
    private static String normMac12(String raw) {
        if (raw == null) return null;
        String s = raw.toUpperCase().replaceAll("[^0-9A-F]", "");
        if (s.length() < 12) return null;
        s = s.substring(0, 12);
        if ("000000000000".equals(s) || "020000000000".equals(s)) return null;
        int first = Integer.parseInt(s.substring(0, 2), 16);
        if ((first & 1) != 0) return null;   // 组播/非单播地址，不是真实硬件 MAC
        return s;
    }

    /** 最后兜底：持久化随机身份，写一次后永远复用，保证每设备唯一且稳定 */
    private static String stableRandom12(Context c) {
        android.content.SharedPreferences sp =
                c.getSharedPreferences("ldyb5app", Context.MODE_PRIVATE);
        String saved = sp.getString("media_dev_id", null);
        if (saved != null && saved.length() == 12) return saved;
        String v = java.util.UUID.randomUUID().toString()
                .replace("-", "").substring(0, 12).toUpperCase();
        sp.edit().putString("media_dev_id", v).apply();
        Log.w(TAG, "device identity: no real MAC, stable random " + v);
        return v;
    }

    /** 服务端是否可用（配置了地址） */
    public boolean available() {
        if (app == null) return false;
        base = trimBase(AppSettings.mediaServerUrl(app));
        return base.length() > 0;
    }

    private static String trimBase(String s) {
        if (s == null) return "";
        String v = s.trim();
        while (v.endsWith("/")) v = v.substring(0, v.length() - 1);
        return v;
    }

    private static String enc(String s) {
        try {
            return java.net.URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Throwable t) {
            return s == null ? "" : s;
        }
    }

    // ---------------- HTTP 基础 ----------------

    private String getRaw(String path, int timeoutMs) throws Exception {
        String b = trimBase(AppSettings.mediaServerUrl(app));
        if (b.length() == 0) throw new IllegalStateException("媒体服务器未配置");
        Request req = new Request.Builder()
                .url(b + path)
                .header("X-Dev-Mac", devId)
                .header("X-Dev-Name", devName)
                .header("User-Agent", "Ldyb5Client/0.4")
                .build();
        OkHttpClient use = timeoutMs > 0
                ? http.newBuilder().connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .readTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
                : http;
        Response resp = use.newCall(req).execute();
        try {
            if (!resp.isSuccessful()) throw new IllegalStateException("HTTP " + resp.code());
            ResponseBody body = resp.body();
            return body == null ? "" : body.string();
        } finally {
            resp.close();
        }
    }

    private JSONObject getJson(String path) throws Exception {
        String s = getRaw(path, 0);
        return new JSONObject(s);
    }

    private JSONObject getJson(String path, int timeoutMs) throws Exception {
        String s = getRaw(path, timeoutMs);
        return new JSONObject(s);
    }

    private JSONObject postJson(String path, JSONObject body) throws Exception {
        String b = trimBase(AppSettings.mediaServerUrl(app));
        if (b.length() == 0) throw new IllegalStateException("媒体服务器未配置");
        RequestBody rb = RequestBody.create(MediaType.parse("application/json; charset=utf-8"),
                body.toString());
        Request req = new Request.Builder()
                .url(b + path)
                .header("X-Dev-Mac", devId)
                .header("X-Dev-Name", devName)
                .post(rb)
                .build();
        Response resp = http.newCall(req).execute();
        try {
            String s = resp.body() == null ? "" : resp.body().string();
            return new JSONObject(s);
        } finally {
            resp.close();
        }
    }

    // ---------------- 列表拉取（返回给 ScreenUI 右栏） ----------------

    /** 当前右栏标题 */
    public String listTitle() {
        switch (kind) {
            case KIND_SONG: return "歌单 " + entries.size() + " 首";
            // v0.6.6：用户口径统一叫「节目」（有声书/播客/评书都算，说「章节」太窄）
            case KIND_BOOK: return bookPaged && bookTotal > 0
                    ? "节目 " + entries.size() + "/" + bookTotal + " 集 · 第" + bookPage + "页"
                    : "节目 " + entries.size() + " 集";
            case KIND_RADIO: return "电台 " + entries.size() + " 个";
            default: return "媒体";
        }
    }

    /** 当前右栏列表（UI 直接遍历 Entry.display） */
    public List<Entry> listEntries() {
        return entries;
    }

    /** 列表是否被媒体源接管；false 时 ScreenUI 回退到本地电台列表 */
    public boolean hasMediaList() {
        return (kind == KIND_SONG || kind == KIND_BOOK) && !entries.isEmpty();
    }

    public int currentKind() { return kind; }
    public String currentTitle() { return title; }

    /** v0.4.8：调试/排障用 —— 当前上报给媒体服务器的设备身份 */
    public String deviceInfo() {
        return "devId=" + devId + " devName=" + devName;
    }

    /** v0.4.6：当前播放项的下标（-1=无），供右栏列表高亮「正在播放」项 */
    public int currentEntryIndex() {
        if (curEntryIdx < 0 || curEntryIdx >= entries.size()) return -1;
        return curEntryIdx;
    }

    /** 搜歌 → 填入歌单列表，返回提示 */
    public String searchSongs(String query) {
        long _t0 = android.os.SystemClock.elapsedRealtime();
        Log.i(TAG, "searchSongs q=[" + query + "]");
        try {
            JSONObject o = getJson("/api/search?q=" + enc(query) + "&n=30&source=all");
            JSONArray arr = o.optJSONArray("list");
            List<Entry> list = new ArrayList<Entry>();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject it = arr.optJSONObject(i);
                    if (it == null) continue;
                    String t = it.optString("title", "");
                    String a = it.optString("artist", "");
                    String u = it.optString("url", "");
                    String r = it.optString("rid", "");
                    String s = it.optString("source", "");
                    if (t.length() == 0 && u.length() == 0) continue;
                    String disp = (i + 1) + ". " + t + (a.length() > 0 ? " - " + a : "");
                    list.add(new Entry(disp, u, r, s, 0, t, a));
                }
            }
            if (list.isEmpty()) {
                Log.w(TAG, "searchSongs EMPTY q=[" + query + "] " + (android.os.SystemClock.elapsedRealtime() - _t0) + "ms");
                return "没找到「" + query + "」的歌";
            }
            Log.i(TAG, "searchSongs OK q=[" + query + "] n=" + list.size() + " " + (android.os.SystemClock.elapsedRealtime() - _t0) + "ms");
            entries = list;
            kind = KIND_SONG;
            localMusic = false;
            q = query;
            ScreenBus.mediaTick++;
            return "找到 " + list.size() + " 首，已列在右侧";
        } catch (Throwable t) {
            Log.w(TAG, "searchSongs failed: " + t);
            return "搜索失败：" + t.getMessage();
        }
    }

    /**
     * v0.4.3：本地音乐（服务端 /music 目录，/api/lib.local[]）—— 与 R1 的 index.json 本地段同源。
     * 关键：绝不能把「随机播放本地音乐」当搜索词发给 /api/search（会播到在线歌）。
     */
    private List<Entry> localEntries() throws Exception {
        JSONObject o = getJson("/api/lib", 12000);
        JSONArray arr = o.optJSONArray("local");
        List<Entry> list = new ArrayList<Entry>();
        if (arr == null) return list;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject it = arr.optJSONObject(i);
            if (it == null) continue;
            String t = it.optString("title", "");
            String a = it.optString("artist", "");
            String u = it.optString("url", "");
            if (t.length() == 0 || u.length() == 0) continue;
            list.add(new Entry((i + 1) + ". " + t + (a.length() > 0 ? " - " + a : ""),
                    u, "", "local", 0, t, a));
        }
        return list;
    }

    /**
     * v0.4.5：在线音乐库的歌（/api/lib.online[]，100 首，与 R1 index.json 同源）。
     * 与「随机播放本地音乐」对称：在线随机绝不能把「随机播放」当搜索词发给
     * /api/search（会返回一堆歌名带「随机」字样的在线搜索结果 + 重复项）。
     */
    private List<Entry> onlineEntries() throws Exception {
        JSONObject o = getJson("/api/lib", 12000);
        JSONArray arr = o.optJSONArray("online");
        List<Entry> list = new ArrayList<Entry>();
        if (arr == null) return list;
        java.util.HashSet<String> seen = new java.util.HashSet<String>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject it = arr.optJSONObject(i);
            if (it == null) continue;
            String t = it.optString("title", "");
            String a = it.optString("artist", "");
            String u = it.optString("url", "");
            String r = it.optString("rid", "");
            String s = it.optString("source", "");
            if (t.length() == 0 || u.length() == 0) continue;
            // 过滤名字里带「随机 / 随機 / 随便 / random / shuffle」的条目
            String low = t.toLowerCase(java.util.Locale.ROOT);
            if (low.contains("随机") || low.contains("随機") || low.contains("随便")
                    || low.contains("random") || low.contains("shuffle")) continue;
            // 去重：优先 rid（无 rid 用 url），再退到 title+artist
            String key = r.length() > 0 ? (s + ":" + r) : u;
            if (key.length() == 0) key = t + "|" + a;
            if (!seen.add(key)) continue;
            list.add(new Entry(t + (a.length() > 0 ? " - " + a : ""), u, r, s, 0, t, a));
        }
        return list;
    }

    /** v0.4.5：随机播放在线曲库（去重、过滤「随机」字样）；count<=0 = 整库洗牌 */
    public String playOnlineRandom(int count) {
        if (!available()) return "媒体服务器未配置";
        try {
            List<Entry> all = onlineEntries();
            if (all.isEmpty()) return "服务端在线音乐库是空的";
            java.util.Collections.shuffle(all);
            List<Entry> use = (count > 0 && count < all.size())
                    ? new ArrayList<Entry>(all.subList(0, count)) : all;
            entries = use;
            kind = KIND_SONG;
            localMusic = false;
            q = "在线音乐";
            book = "";
            series = "";
            title = "";
            rid = "";
            source = "";
            ep = 0;
            baseSec = 0;
            pickUrl = "";
            playUrl = "";
            resSrc = "";
            ScreenBus.mediaTick++;
            String played = playIndex(0);
            return "在线音乐库共 " + all.size() + " 首，随机播放 " + use.size() + " 首，" + played;
        } catch (Throwable t) {
            Log.w(TAG, "playOnlineRandom failed: " + t);
            return "随机播放在线音乐失败：" + t.getMessage();
        }
    }

    /** 报出本地音乐库里有哪些歌（只读，不改变当前播放） */
    public String listLocal() {
        if (!available()) return "媒体服务器未配置";
        try {
            List<Entry> list = localEntries();
            if (list.isEmpty()) return "服务端本地音乐库是空的";
            StringBuilder sb = new StringBuilder("本地音乐库共 " + list.size() + " 首：");
            for (int i = 0; i < list.size(); i++) {
                sb.append("\n").append(list.get(i).display);
            }
            return sb.toString();
        } catch (Throwable t) {
            return "读取本地音乐库失败：" + t.getMessage();
        }
    }

    /** 随机播放本地音乐；count<=0 = 整库洗牌。返回可直接播报的中文文案。 */
    public String playLocalRandom(int count) {
        if (!available()) return "媒体服务器未配置";
        try {
            List<Entry> all = localEntries();
            if (all.isEmpty()) return "服务端本地音乐库是空的";
            java.util.Collections.shuffle(all);
            List<Entry> use = (count > 0 && count < all.size())
                    ? new ArrayList<Entry>(all.subList(0, count)) : all;
            entries = use;
            kind = KIND_SONG;
            localMusic = true;
            q = "本地音乐";
            book = "";
            series = "";
            title = "";
            rid = "";
            source = "local";
            ep = 0;
            baseSec = 0;
            pickUrl = "";
            ScreenBus.mediaTick++;
            String played = playIndex(0);
            return "本地音乐库共 " + all.size() + " 首，随机播放 " + use.size() + " 首，" + played;
        } catch (Throwable t) {
            Log.w(TAG, "playLocalRandom failed: " + t);
            return "播放本地音乐失败：" + t.getMessage();
        }
    }

    /** 搜书 → 章节列表（本地优先：本地书库 → 服务端缓存 → 在线，统一由 /api/ab/pick 降级） */
    public String searchBook(String query) {
        return searchBook(query, 0);
    }

    /**
     * epHint>0：拉「包含该集的那一页」而不是续播集所在页（供「播第N集」定位）。
     * v0.5.1：query 一律先清洗成纯书名再发给服务端 —— 带「第N集」的脏查询
     * 会让服务端模糊回退到别本书（实测《凡人修仙传第5集》→ 右栏列出《遮天》）。
     */
    public String searchBook(String query, int epHint) {
        String clean = cleanBookQuery(query);
        if (clean.length() == 0) clean = query == null ? "" : query.trim();
        // v0.5.5 ★ 换书必须清掉上一本的分页身份：bookAlbumId/bookSource 是按「书名」
        // 重新搜书时的残留。fetchBookPageJson 只要带上旧的 albumId，服务端就按旧
        // albumId 返回【上一本书】的章节（实测 q=遮天 + albumId=凡人91699665 → 返回
        // 凡人修仙传章节），而 applyBookPick 的 pickUrl 又是新书的 → 播的是遮天、
        // 右栏却列凡人。searchBookOnline 早在 632-633 行就清了，这里漏了。
        bookAlbumId = "";
        bookSource = "";
        try {
            JSONObject pick = getJson("/api/ab/pick?q=" + enc(clean) + "&ep=0");
            if (!pick.optBoolean("ok", false)) {
                return "没找到有声书「" + clean + "」";
            }
            applyBookPick(pick, clean);
            // v0.5.1：服务端偶尔把模糊查询回退到别本书（实测点《凡人修仙传》
            // 右栏却列出《遮天》3366 集）。pick 认定的书名与用户说的完全不沾边
            // 时不采信它的续播上下文，强制用干净书名重新拉集表。
            // 只对 >=3 字的书名启用，避免误伤「三体 → 地球往事Ⅰ」这类子书名。
            if (clean.length() >= 3 && book.length() > 0
                    && !book.contains(clean) && !clean.contains(book)
                    && disjointChars(book, clean)) {
                Log.w(TAG, "pick book mismatch q=" + clean + " pick=" + book
                        + " -> force clean book");
                book = clean;
                series = "";
                title = "";
                ep = 1;
                durSec = 0;
                baseSec = 0;
                pickUrl = "";
                entries = new ArrayList<Entry>();
                q = clean;
                kind = KIND_BOOK;
            }
            // pick.items 只有续播当集（epCount 可能为 1），完整章节表走 /api/ab/episodes
            onlineOnly = false;
            int hint = epHint > 0 ? epHint : ep;
            fetchBookEpisodes(book.length() > 0 ? book : clean, 1, hint);
            ScreenBus.mediaTick++;
            return "《" + (book.length() > 0 ? book : clean) + "》共 "
                    + (bookTotal > 0 ? bookTotal : entries.size()) + " 集，已列在右侧";
        } catch (Throwable t) {
            Log.w(TAG, "searchBook failed: " + t);
            return "搜书失败：" + t.getMessage();
        }
    }

    /**
     * v0.4.7：语音明确要求「在线」有声书/节目时，忽略设备本地书库。
     *
     * 只走服务端 /api/ab/episodes —— 该接口本身就是「永久磁盘缓存优先、miss 回源在线」，
     * 集表里的 /r/ 惰性地址点击时同样由服务端走缓存→在线取链；整条链不碰 /api/abl/*，
     * 也不经本地优先的 /api/ab/pick。设备端只负责「不选本地」这一件事，策略仍在服务端。
     */
    public String searchBookOnline(String rawQuery) {
        return searchBookOnline(rawQuery, 0);
    }

    /** epHint>0：直接定位到含该集的页（「播第N集」用），不再查续播 */
    public String searchBookOnline(String rawQuery, int epHint) {
        String query = cleanBookQuery(rawQuery);
        if (query.length() == 0) query = rawQuery == null ? "" : stripOnlineWords(rawQuery).trim();
        try {
            // 无集号指令时：有续播记录 → 用 ep= 定位到那一页，并从回退 10 秒处起播
            int wantEp = epHint > 0 ? epHint : 0;
            long seekSec = 0;
            if (wantEp <= 0) {
                try {
                    JSONObject rs = resumeJson(query, 6000);
                    if (rs.optBoolean("found", false)) {
                        wantEp = rs.optInt("ep", 0);
                        seekSec = rs.optLong("off", Math.max(0, rs.optLong("pos", 0) - 10));
                        seekSec = clampResumeSec(seekSec, rs.optLong("dur", 0));   // v0.6.7
                    }
                } catch (Throwable ignored) {
                }
            }
            bookSource = "";
            bookAlbumId = "";
            JSONObject o = fetchBookPageJson(query, 1, wantEp);
            if (o == null || o.optJSONArray("episodes") == null) {
                return "没找到在线有声书「" + query + "」";
            }
            onlineOnly = true;
            applyOnlineBookPage(o, query, wantEp, seekSec);
            ScreenBus.mediaTick++;
            return "《" + book + "》在线共 " + bookTotal + " 集，第 " + bookPage
                    + " 页已列在右侧";
        } catch (Throwable t) {
            Log.w(TAG, "searchBookOnline failed: " + t);
            return "搜索在线有声书失败：" + t.getMessage();
        }
    }

    /** v0.4.7：把「在线」等口头修饰词从书名里剥掉 */
    public static String stripOnlineWords(String s) {
        if (s == null) return "";
        return s.replace("在线", "").replace("线上", "").replace("网上的", "")
                .replace("网络", "").replace("不要本地", "").replace("别播本地", "")
                .replace("不听本地", "").replaceAll("\\s+", " ").trim();
    }

    /** v0.4.7：判断语音请求里是否明确说了「在线」 */
    public static boolean isOnlineBookIntent(String s) {
        if (s == null) return false;
        return s.contains("在线") || s.contains("线上") || s.contains("网上的")
                || s.contains("不要本地") || s.contains("不听本地") || s.contains("别播本地");
    }

    // ---------------- v0.5.1：书名 / 集号口语清洗 ----------------

    /**
     * 云端常把「播第五集」当成新书名「凡人修仙传第5集」发过来（实测 2026-11-28
     * 真机日志）。服务端对这种带集号后缀的脏查询会模糊回退到别本书 —— 用户
     * 明明要《凡人修仙传》，右栏却列出《遮天》(3366 集)。设备端必须先拆出集号、
     * 把书名洗干净再请求服务端。
     */
    private static final String EP_NUM = "([0-9零一二三四五六七八九十两百千]+)";
    // 「季/部/篇」也算：云端把「第五集」误写成「第5季」实测出现过，不收就又串书
    private static final String EP_WORD = "(?:集|章|回|期|话|节|部|季|篇|辑|折|卷)";

    /** 从口语里解析目标集号；0 = 不是「第N集」指令 */
    public static int parseEpisodeNo(String s) {
        if (s == null || s.length() == 0) return 0;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("第\\s*" + EP_NUM + "\\s*" + EP_WORD).matcher(s);
        if (!m.find()) return 0;
        return cnNum(m.group(1));
    }

    /** 中文数字 → int（支持 五 / 十五 / 二十三 / 二百零五 / 第2005集 这类） */
    private static int cnNum(String s) {
        if (s == null || s.length() == 0) return 0;
        if (s.matches("[0-9]+")) {
            try { return Integer.parseInt(s); } catch (Throwable t) { return 0; }
        }
        final String digits = "零一二三四五六七八九";
        int total = 0, section = 0, num = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '两') c = '二';
            int d = digits.indexOf(c);
            if (d >= 0) { num = d; continue; }
            int unit = c == '十' ? 10 : c == '百' ? 100 : c == '千' ? 1000 : 0;
            if (unit == 0) continue;
            if (num == 0) num = 1;
            section += num * unit;
            num = 0;
            if (unit >= 100) { total += section; section = 0; }
        }
        return total + section + num;
    }

    /** 两个字符串没有任何共同汉字 —— 用于判断服务端是不是回退到了完全不相干的书 */
    private static boolean disjointChars(String a, String b) {
        for (int i = 0; i < a.length(); i++) {
            if (b.indexOf(a.charAt(i)) >= 0) return false;
        }
        return true;
    }

    /**
     * 把口语洗成干净书名：去「在线」修饰、去「第N集」后缀、去「继续X」前缀
     * 和语气词。洗完不足 2 字（或全是口语虚词）视为「没给书名」，调用方沿用
     * 当前正在听的书。不做通用动词前缀剥离，避免误伤《我要封天》《听雪楼》。
     */
    public static String cleanBookQuery(String s) {
        if (s == null) return "";
        String v = stripOnlineWords(s);
        v = v.replaceAll("第\\s*" + EP_NUM + "\\s*" + EP_WORD + "\\s*", "");
        // 只剥「继续X」这类明确的续播前缀。通用动词前缀（播放/听/我要…）不剥 ——
        // 真书名可能就叫《我要封天》《我欲封天》《听雪楼》，剥了会把书名毁掉；
        // 云端 tools/call 传来的 query 实测本来就是纯书名（不带动词）。
        v = v.replaceAll("^(?:继续播放|继续播|继续听|继续)\\s*", "");
        v = v.replaceAll("(?:开始|开始听|吧|啊|呢)\\s*$", "");
        v = v.replaceAll("[\\s，。！？!?,.、:：]+$", "").trim();
        if (v.length() < 2) return "";
        // 全是口语虚词（「再播」「我」「我要听」这类）→ 视为没给书名，沿用当前书。
        // 用「去掉虚词后是否还剩字」判定，不会误伤《我要封天》《听雪楼》。
        if (v.replaceAll("[我你要听播放来给从再还把请帮想下这那第集开始吧啊呢的了个]", "")
                .length() == 0) return "";
        return v;
    }

    /**
     * v0.5.1：语音「播《书名》第N集」→ 直接播放指定集，不再只列整本书让用户自己点。
     * 用集号当 epHint 请求 /api/ab/episodes，服务端会直接返回包含该集的那一页
     * （实测 ep=205 返回 page=2、ep=500 返回 page=3），再按 Entry.ep 精确点播。
     * @return null 表示这句不是集号指令，调用方继续走原搜书路径
     */
    public String playBookEpisode(String rawQuery) {
        lastPlayReqAt = System.currentTimeMillis();   // v0.6.6
        int epNo = parseEpisodeNo(rawQuery);
        if (epNo <= 0) return null;
        String bookName = cleanBookQuery(rawQuery);
        boolean online = isOnlineBookIntent(rawQuery);
        if (bookName.length() == 0) {
            // 只说了「第N集」→ 沿用当前正在听的书
            if (kind != KIND_BOOK || book.length() == 0) {
                return "还没在听有声书，请把书名一起说，比如「凡人修仙传第5集」";
            }
            bookName = book;
            online = onlineOnly;
        }
        String r = online ? searchBookOnline(bookName, epNo) : searchBook(bookName, epNo);
        if (!r.contains("已列在右侧")) return r;
        int idx = findEpisodeIndex(epNo);
        if (idx < 0) return "《" + bookName + "》没有第 " + epNo + " 集";
        String played = playIndex(idx);
        Log.i(TAG, "playBookEpisode book=" + bookName + " ep=" + epNo
                + " online=" + online + " page=" + bookPage + " idx=" + idx);
        return "《" + bookName + "》第 " + epNo + " 集，" + played;
    }

    /** 按集号在当前列表里找下标（列表可能带本地残卷、ep 不连续，不能直接用 N-1） */
    private int findEpisodeIndex(int epNo) {
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).ep == epNo) return i;
        }
        return -1;
    }

    /** /api/ab/episodes 分页请求；后续页带上 albumId/source 更精确，避免重新搜书 */
    private JSONObject fetchBookPageJson(String query, int page, int epHint) throws Exception {
        StringBuilder sb = new StringBuilder("/api/ab/episodes?q=" + enc(query)
                + "&page=" + page + "&size=" + BOOK_PAGE_SIZE);
        if (bookAlbumId.length() > 0) sb.append("&albumId=").append(enc(bookAlbumId));
        if (bookSource.length() > 0) sb.append("&source=").append(enc(bookSource));
        if (epHint > 0) sb.append("&ep=").append(epHint);
        return getJson(sb.toString(), 15000);
    }

    /** /r/ 惰性地址可能是相对路径，拼上媒体服务器 base */
    private String absMediaUrl(String u) {
        if (u == null || u.length() == 0) return "";
        if (u.startsWith("http://") || u.startsWith("https://")) return u;
        String b = trimBase(AppSettings.mediaServerUrl(app));
        return b + (u.startsWith("/") ? u : "/" + u);
    }

    /**
     * v0.4.8：给媒体服务器自身的播放 URL 挂上设备身份（R1 客户端同款契约）。
     *
     * ExoPlayer 拉流走的是它自己的 HTTP 栈，不会带 getRaw() 里的 X-Dev-Mac /
     * X-Dev-Name 头。服务端 devIdOf() 只能靠 URL 的 ?dev= 认领，histDevice() 在
     * 缺名字时又会把设备默认命名成 "AlphaPi-XXXX" —— 这就是「ldyb5 被识别成
     * alphapi」的直接来源。同时显式 dev=<真实MAC> 会让 isAlphaPi() 明确返回
     * false，不再靠猜，ldyb5 始终拿原始 mp3（不转 8bit/24k PCM）。
     * 只给本媒体服务器地址挂，外部电台/直链不动，免得源站拒绝多余 query。
     */
    private String tagPlayUrl(String u) {
        String url = absMediaUrl(u);
        if (url.length() == 0) return url;
        String b = trimBase(AppSettings.mediaServerUrl(app));
        if (b.length() == 0 || !url.startsWith(b)) return url;
        if (url.contains("dev=")) return url;
        String sep = url.indexOf('?') >= 0 ? "&" : "?";
        return url + sep + "dev=" + enc(devId) + "&devName=" + enc(devName);
    }

    /** 记下一页集表的分页元数据（普通/在线两种模式共用） */
    private void applyBookPageMeta(JSONObject o, String query) {
        String ob = o.optString("book", "");
        // 普通模式沿用 /api/ab/pick 认定的书名（续播上下文绑在它上面）；
        // online-only 没有 pick，直接用在线集表给的书名。
        if (onlineOnly || book.length() == 0) {
            book = ob.length() > 0 ? ob : query;
        }
        bookQuery = ob.length() > 0 ? ob : (book.length() > 0 ? book : query);
        bookTotal = o.optInt("total", 0);
        bookPage = o.optInt("page", 1);
        bookPageSize = o.optInt("size", BOOK_PAGE_SIZE);
        bookHasMore = o.optBoolean("hasMore", false);
        bookSource = o.optString("source", "");
        bookAlbumId = o.optString("albumId", "");
        bookQuery = book.length() > 0 ? book : query;
        bookPaged = true;
        q = bookQuery;
        kind = KIND_BOOK;
    }

    /** online-only 专用：集表直接成列表，不合并本地、不经 /api/ab/pick */
    private void applyOnlineBookPage(JSONObject o, String query, int wantEp, long seekSec) {
        applyBookPageMeta(o, query);
        series = "";
        pickUrl = "";
        baseSec = 0;
        rid = "";
        source = "";
        localBook = false;
        clearLyrics();
        List<Entry> list = new ArrayList<Entry>();
        JSONArray arr = o.optJSONArray("episodes");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject it = arr.optJSONObject(i);
                if (it == null) continue;
                int n = it.optInt("ep", 0);
                if (n <= 0) continue;
                String t = it.optString("title", "第 " + n + " 集");
                String u = absMediaUrl(it.optString("url", ""));
                long off = (wantEp > 0 && n == wantEp) ? seekSec : 0;
                list.add(new Entry(n + ". " + t, u, it.optString("rid", ""),
                        it.optString("source", ""), n, t, "", off));
            }
        }
        entries = list;
        curEntryIdx = -1;
        title = "";
        ep = 0;
        if (wantEp > 0) {
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).ep == wantEp) { curEntryIdx = i; break; }
            }
        }
        Log.i(TAG, "ONLINE book page=" + bookPage + " total=" + bookTotal
                + " hasMore=" + bookHasMore + " shown=" + list.size());
    }

    /** v0.4.7：翻到相邻页并接着播（next 播新页首集 / prev 播新页末集） */
    private String loadAdjacentPage(int page, boolean playLast, String label) {
        try {
            if (onlineOnly) {
                JSONObject o = fetchBookPageJson(bookQuery, page, 0);
                if (o == null || o.optJSONArray("episodes") == null) {
                    return "拉取" + label + "列表失败";
                }
                applyOnlineBookPage(o, bookQuery, 0, 0);
            } else {
                fetchBookEpisodes(bookQuery, page, 0);
            }
            if (entries.isEmpty()) return "拉取" + label + "列表失败";
            int at = playLast ? entries.size() - 1 : 0;
            String r = playIndex(at);
            return "已刷新到第 " + bookPage + " 页，" + r;
        } catch (Throwable t) {
            Log.w(TAG, "loadAdjacentPage failed: " + t);
            return "拉取" + label + "列表失败：" + t.getMessage();
        }
    }

    private void applyBookPick(JSONObject pick, String fallbackBook) {
        JSONArray items = pick.optJSONArray("items");
        List<Entry> list = new ArrayList<Entry>();
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.optJSONObject(i);
                if (it == null) continue;
                int n = it.optInt("ep", i + 1);
                String t = it.optString("title", "");
                String u = it.optString("url", "");
                list.add(new Entry(n + ". " + t, u, "", "", n, t, ""));
            }
        }
        entries = list;
        kind = KIND_BOOK;
        q = fallbackBook;
        book = pick.optString("book", fallbackBook);
        series = pick.optString("series", "");
        title = pick.optString("title", "");
        rid = "";
        source = "";
        ep = pick.optInt("ep", 1);
        durSec = pick.optLong("dur", 0);
        baseSec = pick.optLong("offset", 0);
        pickUrl = pick.optString("url", "");
        if (ep <= 0) ep = 1;
        if (title.length() == 0 && ep > 0 && ep <= list.size()) {
            title = list.get(ep - 1).title;
        }
    }

    /**
     * 拉完整章节表，源优先级（与 R1/AlphaPi 一致）：
     *   1) 服务端本地书库 /api/abl/books + /api/abl/eps  → /m/ 本地文件直链
     *   2) 服务端在线缓存表 /api/ab/episodes            → /r/ 在线代理（已缓存）
     *   3) 在线源回源（同上接口，服务端 miss 时自动回源落盘）
     * 实测：搜「三体」pick 得 book=地球往事Ⅰ/series=三体，本地库有 54 集，
     * 若直接用 /api/ab/episodes 只有 20 集在线源且是 /r/kw/ 代理 —— 必须优先本地。
     * 续播那一集保留 pick 的直链与 offset，保证「继续听」精确。
     */
    private void fetchBookEpisodes(String bookName, int page, int epHint) {
        java.util.Map<Integer, Entry> merged = new java.util.LinkedHashMap<Integer, Entry>();
        // ---- 1) 服务端集表（本地缓存 → 在线回源，统一由服务端判定）----
        // v0.4.7：带 page/size/ep 分页。ep=<续播集> 时服务端直接返回包含该集的页，
        // 并给出 total/page/size/hasMore —— 上下集翻页与「没有上下集了」都据此判定。
        try {
            JSONObject o = fetchBookPageJson(bookName, page, epHint);
            List<Entry> list = buildEntries(o.optJSONArray("episodes"), false);
            for (Entry e : list) merged.put(e.ep, e);
            applyBookPageMeta(o, bookName);
            Log.i(TAG, "book list from ONLINE page=" + bookPage + " total=" + bookTotal
                    + " hasMore=" + bookHasMore + ": " + bookName + " (" + list.size() + " eps)");
        } catch (Throwable t) {
            Log.w(TAG, "online episodes failed: " + t);
        }
        // ---- 2) 本地书库集表：同集号用本地直链覆盖；本地多出的集也并入 ----
        // （online-only 模式不走这里 —— 它用 applyOnlineBookPage 单独建表）
        // v0.5.1：目标集超出第一页时，本地残卷第一页（ep 1~3）不该混进当前页列表，
        // 否则「播第 205 集」的右栏会同时出现第 1~3 集和第 201~400 集，很怪。
        boolean hasLocal = false;
        if (epHint > BOOK_PAGE_SIZE) {
            Log.i(TAG, "skip local merge: target ep " + epHint + " beyond page 1");
        } else {
            try {
                String localId = findLocalBookId(bookName);
                if (localId != null && localId.length() > 0) {
                    JSONObject o = getJson("/api/abl/eps?id=" + enc(localId) + "&page=1&size=200", 12000);
                    List<Entry> list = buildEntries(o.optJSONArray("episodes"), true);
                    for (Entry e : list) {
                        merged.put(e.ep, e);
                        hasLocal = true;
                    }
                    Log.i(TAG, "book list LOCAL merged: " + bookName + " (" + list.size() + " eps)");
                }
            } catch (Throwable t) {
                Log.w(TAG, "local book list failed: " + t);
            }
        }
        // ---- 3) 按集号排序输出 ----
        if (!merged.isEmpty()) {
            List<Entry> sorted = new ArrayList<Entry>(merged.values());
            java.util.Collections.sort(sorted, new java.util.Comparator<Entry>() {
                public int compare(Entry a, Entry b) { return a.ep - b.ep; }
            });
            entries = sorted;
            localBook = hasLocal;
            Log.i(TAG, "book list merged total=" + sorted.size() + " local=" + hasLocal
                    + " for " + bookName);
        }
    }

    /** 在 /api/abl/books 里按 pick 的 book（含合集 subs）匹配本地书 id */
    private String findLocalBookId(String bookName) throws Exception {
        JSONObject o = getJson("/api/abl/books", 8000);
        JSONArray books = o.optJSONArray("books");
        if (books == null) return null;
        String best = null;
        for (int i = 0; i < books.length(); i++) {
            JSONObject b = books.optJSONObject(i);
            if (b == null) continue;
            String id = b.optString("id", "");
            String name = b.optString("name", "");
            String s = b.optString("series", "");
            if (name.equals(bookName)) return id;
            if (s.equals(bookName) || name.equals(series)) best = id;
            // 合集：在 subs 里找子书名（pick 的 book 常是子书名，如「地球往事Ⅰ」）
            JSONArray subs = b.optJSONArray("subs");
            if (subs != null) {
                for (int j = 0; j < subs.length(); j++) {
                    JSONObject sub = subs.optJSONObject(j);
                    if (sub == null) continue;
                    if (sub.optString("name", "").equals(bookName)) return sub.optString("id", "");
                }
            }
            if (name.contains(bookName) && bookName.length() > 1 && best == null) best = id;
        }
        return best;
    }

    /** 把 episodes JSON 数组转成 Entry；续播集用 pick 直链+偏移覆盖 */
    private List<Entry> buildEntries(JSONArray arr, boolean local) {
        List<Entry> list = new ArrayList<Entry>();
        if (arr == null) return list;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject it = arr.optJSONObject(i);
            if (it == null) continue;
            int n = it.optInt("ep", i + 1);
            String t = it.optString("title", "");
            String u = it.optString("url", "");
            String r = local ? "" : it.optString("rid", "");
            String s = local ? "abl" : it.optString("source", "");
            String a = local ? "" : it.optString("artist", "");
            long off = 0;
            if (!local && it.optBoolean("missing", false) && u.length() == 0) continue;
            if (n == ep && pickUrl.length() > 0) {
                u = pickUrl;
                t = title.length() > 0 ? title : t;
                off = baseSec;
            }
            list.add(new Entry(n + ". " + t, u, r, s, n, t, a, off));
        }
        return list;
    }

    // ---------------- 播放 ----------------

    /** 按当前列表下标播放（ScreenUI 点击项 / next / prev 共用） */
    public String playIndex(int idx) {
        lastPlayReqAt = System.currentTimeMillis();   // v0.6.6
        if (idx < 0 || idx >= entries.size()) return "没有这一项";
        curEntryIdx = idx;   // v0.4.6：列表高亮跟随
        Entry e = entries.get(idx);
        if (e.url == null || e.url.length() == 0) return "这一项没有播放地址";
        String url = e.url;
        if (kind == KIND_SONG && (url.contains("/r/") || url.contains("/api/"))) {
            // 惰性地址先取真直链；失败就用惰性地址本身（服务端会代理）
            try {
                JSONObject u = getJson("/api/url?rid=" + enc(e.rid) + "&source=" + enc(e.source)
                        + "&q=128k&title=" + enc(e.title) + "&artist=" + enc(e.artist));
                String real = u.optString("url", "");
                if (real.length() > 0) url = real;
            } catch (Throwable ignored) {
            }
        }
        if (kind == KIND_BOOK && e.ep > 0) {
            ep = e.ep;
            title = e.title;
            q = book.length() > 0 ? book : q;   // 上报书名，不是搜索词（与 R1 一致）
            baseSec = 0;    // 手动点集：不沿用 /api/ab/pick 的续播偏移
            pickUrl = "";
            rid = e.rid;
            source = e.source;
            if (!onlineOnly) {
                // v0.4.6：书集点播统一走服务端 /api/ab/pick 降级链（本地库→缓存→在线）。
                // 本地残卷缺集时服务端自动回源，不再拿本地 /m/ 直链硬点导致「没有这一集/乱播本地」。
                playBookPick(e.ep, e.url);
                return "正在播放 " + title;
            }
            // v0.4.7：online-only 落到下方统一播放路径，直接用集表 /r/ 惰性地址
            // （服务端缓存→在线取链），整条链不碰 /api/abl/* 与 /api/ab/pick。
        } else if (kind == KIND_SONG) {
            // ★ 用干净歌名（e.title），不要 display 里的「1. 」序号 —— 否则
            //   /v1/pos 记成「1. 晴天 - 周杰伦」、歌词也按带序号的名字去搜。
            title = e.title;
            q = e.title;
            ep = idx + 1;   // 歌曲用「第几首」作为 ep 上报
        }
        rid = e.rid;
        source = e.source;
        playUrl = url;
        resolveSrcAsync();
        lastReportSec = -1;
        clearLyrics();
        MusicPlayer mp = MusicPlayer.I;
        markStart(e.startSec);   // v0.6.7：起播锚点 = 本项偏移
        if (mp != null) mp.playUrl(tagPlayUrl(url), title, kind, e.startSec);
        bumpUi();
        reportNow(false);
        if (kind == KIND_SONG) fetchLyricsAsync(e.title, e.artist, e.rid, e.source);
        return "正在播放 " + title;
    }

    /**
     * v0.4.6：按集号让服务端统一解析可播直链（复用服务端「本地库→缓存→在线」降级链）。
     *
     * 服务端 /api/ab/pick?q=<书名>&ep=<集号> 内置降级：本地残卷缺集 → 磁盘缓存 → 在线回源。
     * 设备不再自己判断本地有没有这一集，更不会拿本地 /m/ 直链在残卷上硬点。
     * pick 失败时回退到调用方传入的列表 url（原行为），保证离线/服务端抖动也能播。
     * 网络请求在后台线程执行（playIndex 可能由界面点击在主线程触发）。
     */
    private void playBookPick(final int epNo, final String fallbackUrl) {
        new Thread(new Runnable() {
            public void run() {
                String useUrl = "";
                long useOff = 0;
                try {
                    String bk = book.length() > 0 ? book : q;
                    JSONObject pk = getJson("/api/ab/pick?q=" + enc(bk)
                            + "&ep=" + epNo + "&n=1", 15000);
                    if (pk.optBoolean("ok", false)) {
                        useUrl = pk.optString("url", "");
                        useOff = pk.optLong("offset", 0);
                        durSec = pk.optLong("dur", durSec);
                        boolean local = pk.optBoolean("local", false);
                        Log.i(TAG, "book pick ep=" + epNo + " local=" + local
                                + " dur=" + durSec + " url=" + useUrl);
                    } else {
                        Log.w(TAG, "book pick ep=" + epNo + " failed: "
                                + pk.optString("err", ""));
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "book pick failed: " + t);
                }
                if (useUrl.length() == 0) useUrl = fallbackUrl;
                if (useUrl == null || useUrl.length() == 0) return;
                playUrl = useUrl;
                pickUrl = useUrl;
                baseSec = 0;
                lastReportSec = -1;
                MusicPlayer mp = MusicPlayer.I;
                markStart(useOff);   // v0.6.7
                if (mp != null) mp.playUrl(tagPlayUrl(useUrl), title, KIND_BOOK, useOff);
                bumpUi();
                reportNow(false);
            }
        }, "book-pick").start();
    }

    /**
     * 有声书从服务端续播点起播。
     * /api/ab/pick?ep=0 返回的顶层 url 已含续播集与 ss 偏移，直接用它；
     * 若没有则用本地章节列表的第 ep 集。
     */
    public String playBookResume() {
        lastPlayReqAt = System.currentTimeMillis();   // v0.6.6
        if (kind != KIND_BOOK) return "当前不是有声书";
        lastReportSec = -1;
        clearLyrics();
        MusicPlayer mp = MusicPlayer.I;
        if (pickUrl != null && pickUrl.length() > 0) {
            // v0.5.5 ★ 续播走 pickUrl 单集起播，不经过 playIndex → 必须在这里把
            // 高亮下标同步到正在播的续播集，否则右栏黄标停在上一本书/无高亮。
            // 换书后 entries 已是新书章节表（albumId 已清），按 ep 精确定位。
            int resumeIdx = findEpisodeIndex(ep);
            if (resumeIdx >= 0) curEntryIdx = resumeIdx;
            // baseSec 是集内续播偏移，交给 ExoPlayer seekTo；同时清掉避免 posSec 二次累加
            long off = baseSec;
            baseSec = 0;
            off = clampResumeSec(off, durSec);   // v0.6.7：pick.offset 也可能是坏的旧记录
            markStart(off);   // v0.6.7：续播锚点，起播瞬间上报就记这个值
            if (mp != null) mp.playUrl(tagPlayUrl(pickUrl), title, KIND_BOOK, off);
            bumpUi();
            reportNow(false);
            return "从上次进度继续播放《" + q + "》第 " + ep + " 集";
        }
        // v0.4.7：online-only 没有 pick 直链 —— 用定位好的续播集（Entry.startSec 已带
        // 回退 10 秒偏移）起播，仍然按上次进度续听，只是来源换成在线集表。
        if (onlineOnly && curEntryIdx >= 0 && curEntryIdx < entries.size()) {
            return playIndex(curEntryIdx);
        }
        return playIndex(Math.max(0, ep - 1));
    }

    /**
     * v0.4.7：有声书按页续播 —— 播到当前页最后一集再点下一集，刷新到后面新的一页
     * 并从新页第一集接着播；当前页第一集再点上一集，回到上一页的最后一集。
     * 绝对首集点上集 / 绝对末集点下集给明确提示，不再循环 wrap。
     * 歌曲列表保持原有首尾循环。
     */
    public String next() {
        if (entries.isEmpty()) return "当前没有播放列表";
        int idx = indexOfCurrent();
        if (kind == KIND_BOOK && bookPaged) {
            if (idx < 0) return playIndex(0);
            if (idx < entries.size() - 1) return playIndex(idx + 1);
            if (bookHasMore || bookPage * bookPageSize < bookTotal) {
                return loadAdjacentPage(bookPage + 1, false, "下一集");
            }
            return "没有下集了";
        }
        return playIndex(idx < 0 ? 0 : (idx + 1) % entries.size());
    }

    public String prev() {
        if (entries.isEmpty()) return "当前没有播放列表";
        int idx = indexOfCurrent();
        if (kind == KIND_BOOK && bookPaged) {
            if (idx < 0) return playIndex(0);
            if (idx > 0) return playIndex(idx - 1);
            if (bookPage > 1) return loadAdjacentPage(bookPage - 1, true, "上一集");
            return "没有上集了";
        }
        return playIndex(idx <= 0 ? entries.size() - 1 : idx - 1);
    }

    /**
     * v0.6.6：定点播放 —— 跳到当前内容的指定时间点。
     *
     * 口语解析全部在本机做（云端把「三分二十秒」换算成 200 还是 320 不可控）：
     * 「跳到3分20秒」「第十分钟」「一半」「跳到90」「2:30」都认。
     * 电台是直播流，没有可跳的进度，直接说明原因。
     */
    public String seekTo(String spec) {
        MusicPlayer mp = MusicPlayer.I;
        if (mp == null) {
            return "播放器未就绪";
        }
        // v0.6.6：刚说完「播第N集」就紧跟一句「跳到3分钟」时，直链还在解析、播放器还没起来。
        // 先等 2s（多数情况够），还没起来就把跳转挂到「起播后自动执行」，别回一句「没在播放」。
        if (!mp.loaded() && maybeLoading()) {
            awaitTarget(2000);
        }
        if (!mp.loaded()) {
            if (maybeLoading()) {
                deferSeek(spec);
                return "正在起播，已经记下跳到「" + spec + "」，一开始播放就跳过去";
            }
            return "当前没有在播放，先说要听什么吧";
        }
        int k = mp.kindNow();
        if (k == MusicPlayer.K_RADIO) {
            return "电台是直播流，没有进度可跳；想定点听可以换成歌曲或有声书";
        }
        long dur = mp.durationMs();
        long pos = mp.playbackPosMs();
        long target = TimeSpeech.parseMs(spec, dur);
        if (target < 0) {
            return "没听懂要跳到哪儿，可以说「跳到3分20秒」「跳到一半」或「跳到第十分钟」";
        }
        // 留 3 秒尾巴：停在「还剩 1 秒」会立刻触发 STATE_ENDED 自动跳下一集，
        // 用户说的是「跳到末尾」，不该悄悄换成另一集。
        if (dur > 0 && target > dur - 3000L) {
            target = Math.max(0L, dur - 3000L);
        }
        mp.seekTo(target);
        startAnchorSec = target / 1000L;                      // v0.6.7：锚点跟着跳转走
        posGuardUntil = System.currentTimeMillis() + 800L;     // 800ms 内按目标值上报
        reportNow(false);   // 立刻把新进度写回服务端，续播点跟着走
        String where = "已跳到 " + TimeSpeech.human(target);
        if (dur > 0) {
            where += "（共 " + TimeSpeech.human(dur) + "，还剩 "
                    + TimeSpeech.human(Math.max(0L, dur - target)) + "）";
        }
        SessionLog.i("media seek -> " + target + "ms spec=" + spec);
        return contentLabel() + "，" + where;
    }

    /**
     * v0.6.6：相对快进/快退。dir=+1 快进、-1 快退。
     * 没说时长时给默认值：快进 30 秒、快退 15 秒（有声书回听一句的量）。
     */
    public String seekBy(int dir, String spec) {
        MusicPlayer mp = MusicPlayer.I;
        if (mp == null) {
            return "播放器未就绪";
        }
        if (!mp.loaded() && maybeLoading()) {
            awaitTarget(2000);
        }
        if (!mp.loaded()) {
            if (maybeLoading()) {
                String d = (spec == null || spec.trim().length() == 0)
                        ? (dir > 0 ? "30秒" : "15秒") : spec;
                deferSeek(d);
                return "正在起播，已经记下" + (dir > 0 ? "快进 " : "快退 ") + d + "，一开始播放就执行";
            }
            return "当前没有在播放，先说要听什么吧";
        }
        if (mp.kindNow() == MusicPlayer.K_RADIO) {
            return "电台是直播流，不能快进快退；想拖动进度可以换成歌曲或有声书";
        }
        long expect = dir > 0 ? 30_000L : 15_000L;
        long delta = TimeSpeech.relMsOrDefault(spec, expect);
        long dur = mp.durationMs();
        long pos = mp.playbackPosMs();
        long target = pos + dir * delta;
        if (target < 0) {
            target = 0;
        }
        if (dur > 0 && target > dur - 3000L) {
            target = Math.max(0L, dur - 3000L);
        }
        long real = Math.abs(target - pos);
        if (real < 500L) {
            return (dir > 0 ? "已经到末尾了，没法再往前" : "已经在开头了，没法再往回");
        }
        mp.seekTo(target);
        startAnchorSec = target / 1000L;                      // v0.6.7
        posGuardUntil = System.currentTimeMillis() + 800L;
        reportNow(false);
        String msg = contentLabel() + "，" + (dir > 0 ? "快进 " : "快退 ") + TimeSpeech.human(real)
                + "，现在在 " + TimeSpeech.human(target);
        if (dur > 0) {
            msg += "，还剩 " + TimeSpeech.human(Math.max(0L, dur - target));
        }
        SessionLog.i("media seek " + (dir > 0 ? "forward " : "back ") + delta + "ms -> " + target);
        return msg;
    }

    /**
     * v0.6.6：进度播报 —— 「还有多久」「播到哪了」「剩多少」。
     * 位置/时长都走 MusicPlayer 的 main 线程查询；暂停中也能查（位置保住了）。
     */
    public String progressText() {
        MusicPlayer mp = MusicPlayer.I;
        if (mp == null) {
            return "当前没有在播放";
        }
        if (!mp.loaded() && maybeLoading() && !awaitTarget(2000)) {
            return "当前没有在播放";
        }
        if (!mp.loaded()) {
            return "当前没有在播放";
        }
        int k = mp.kindNow();
        if (k == MusicPlayer.K_RADIO) {
            return "正在播放电台：" + (mp.currentTitle() == null ? "未知频道" : mp.currentTitle())
                    + "（直播流，没有固定时长）";
        }
        long pos = mp.playbackPosMs();
        long dur = mp.durationMs();
        String head = contentLabel();
        String pauseNote = mp.isPaused() || !MusicPlayer.playing ? "（已暂停）" : "";
        if (dur <= 0) {
            return head + pauseNote + "，已播 " + TimeSpeech.human(pos) + "，总时长未知";
        }
        String s = head + pauseNote + "，已播 " + TimeSpeech.human(pos)
                + "，共 " + TimeSpeech.human(dur)
                + "，还剩 " + TimeSpeech.human(Math.max(0L, dur - pos));
        if (kind == KIND_BOOK && bookTotal > ep && ep > 0) {
            s += "；全书还有 " + (bookTotal - ep) + " 集";
        }
        return s;
    }

    /**
     * v0.6.6：等「目标内容」真正载入到播放器（最多 maxMs）。
     * 判据是 MusicPlayer 的标题与 MediaServer 记录的本项标题一致 ——
     * 切集期间旧播放器还挂着，只看 loaded() 会把跳转打到上一集上。
     */
    /**
     * v0.6.6：起播还没就绪时把跳转挂起来 —— 后台最多等 10s，目标内容一载入就立刻执行。
     * 场景：用户连着说「播第500集」「跳到3分钟」，服务端 `/api/ab/pick` 换源要 3~6s。
     */
    private void deferSeek(final String spec) {
        new Thread(new Runnable() {
            public void run() {
                for (int i = 0; i < 50; i++) {
                    MusicPlayer m = MusicPlayer.I;
                    if (m != null && m.loaded()
                            && (title.length() == 0 || title.equals(m.loadedTitle()))) {
                        long dur = m.durationMs();
                        long t = TimeSpeech.parseMs(spec, dur);
                        if (t > 0) {
                            if (dur > 0 && t > dur - 3000L) t = Math.max(0L, dur - 3000L);
                            m.seekTo(t);
                            reportNow(false);
                            SessionLog.i("deferred seek applied: " + spec + " -> " + t + "ms");
                        }
                        return;
                    }
                    try {
                        Thread.sleep(200L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                SessionLog.i("deferred seek gave up: " + spec);
            }
        }, "seek-defer").start();
    }

    /** v0.6.6：是否可能正在起播（已选好内容 / 刚下过播放请求 8s 内） */
    private boolean maybeLoading() {
        return kind == KIND_SONG || kind == KIND_BOOK
                || (lastPlayReqAt > 0
                    && System.currentTimeMillis() - lastPlayReqAt < 8000L);
    }

    private boolean awaitTarget(long maxMs) {
        long end = System.currentTimeMillis() + maxMs;
        while (System.currentTimeMillis() < end) {
            MusicPlayer m = MusicPlayer.I;
            if (m != null && m.loaded()) {
                String lt = m.loadedTitle();
                if (title.length() == 0 || title.equals(lt)) return true;
            }
            try {
                Thread.sleep(120L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /** v0.6.6：当前内容的口语称呼（歌名/书名第几集/电台名） */
    private String contentLabel() {
        int k = MusicPlayer.I == null ? KIND_NONE : MusicPlayer.I.kindNow();
        if (k == MusicPlayer.K_BOOK) {
            String bn = book.length() > 0 ? book : title;
            return "正在听《" + bn + "》" + (ep > 0 ? "第" + ep + "集" : "");
        }
        if (k == MusicPlayer.K_RADIO) {
            String rt = MusicPlayer.I.currentTitle();
            return "正在播放电台：" + (rt == null ? "未知频道" : rt);
        }
        if (title.length() > 0) {
            return "正在听《" + title + "》";
        }
        return "当前内容";
    }

    /**
     * v0.5.3：ExoPlayer STATE_ENDED 回调 —— 一首歌 / 一集书播完，自动按列表续播。
     * 由 MusicPlayer 在后台线程调用（playIndex 里的 /api/url 是同步网络请求，
     * 不能放主线程）。歌曲列表首尾循环；有声书按页往后翻，全书最后一集给提示并停。
     */
    // v0.6.8：连续起播失败计数（同一首反复失败只跳 3 首，防止整表快速空转）
    private volatile int errSkipN = 0;
    private volatile String errSkipTitle = null;

    /**
     * v0.6.8：起播失败（直链 502/过期）→ 自动换下一首；连续 3 首失败就停，不空转。
     * 只对歌曲生效 —— 有声书跳一集内容就不连贯了，失败宁可停在原地报错，让用户
     * 自己说「下一集」或重试；电台直播流也不跳。
     */
    public void onPlaybackError() {
        if (kind != KIND_SONG || entries.isEmpty()) {
            return;
        }
        if (errSkipTitle != null && errSkipTitle.equals(title)) {
            errSkipN++;
        } else {
            errSkipN = 1;
            errSkipTitle = title;
        }
        if (errSkipN > 3) {
            SessionLog.i("playback error x" + (errSkipN - 1) + " -> give up, stop skipping");
            errSkipN = 0;
            errSkipTitle = null;
            return;
        }
        SessionLog.i("playback error -> auto skip next (" + errSkipN + "/3): " + title);
        try {
            next();
        } catch (Throwable t2) {
            Log.w(TAG, "error skip failed: " + t2);
        }
    }

    public void autoNextOnEnd() {
        if (kind == KIND_NONE || kind == KIND_RADIO || entries.isEmpty()) {
            Log.i(TAG, "autoNext skipped: kind=" + kind + " entries=" + entries.size());
            return;
        }
        String before = title;
        try {
            String r = next();
            Log.i(TAG, "autoNext: " + before + " -> " + r);
        } catch (Throwable t) {
            Log.w(TAG, "autoNext failed: " + t);
        }
    }

    private int indexOfCurrent() {
        // v0.4.7：播放下标是权威值（列表替换/分页后标题可能还没同步）
        if (curEntryIdx >= 0 && curEntryIdx < entries.size()) return curEntryIdx;
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            if (title.length() > 0 && (title.equals(e.title) || title.equals(e.display))) return i;
            if (kind == KIND_BOOK && e.ep == ep) return i;
        }
        return -1;
    }

    private void bumpUi() {
        ScreenBus.mediaTick++;
        ScreenBus.mediaTitle = title;
    }

    // ---------------- 歌词 ----------------

    private void clearLyrics() {
        lines = new ArrayList<LyricLine>();
        curIdx = -1;
        ScreenBus.lyricLine = null;
    }

    /**
     * v0.4.2：按 R1 的多候选模式取歌词（关键：本地音乐也要能取到）。
     * R1 做法：先用当前曲目的 {source,rid}，再用 /api/search?q=歌名 歌手&n=6&source=all
     * 跨源匹配出一堆候选（同一首歌原版/Live/伴奏有些有词有些没词），逐个试
     * /api/lyric，第一个 lines>0 的采信。ldyb5 原来只试单个 rid，撞上空词就放弃了。
     */
    private void fetchLyricsAsync(final String title, final String artist,
                                  final String rid, final String src) {
        if (app == null || !AppSettings.lyricOn(app)) return;
        if ((title == null || title.length() == 0) && (rid == null || rid.length() == 0)) return;
        new Thread(new Runnable() {
            public void run() {
                try {
                    List<String[]> cands = new ArrayList<String[]>();
                    String t = title == null ? "" : title;
                    String a = artist == null ? "" : artist;
                    // 候选①：当前条目自带的 rid/source（本地文件可能为空）
                    if (rid != null && rid.length() > 0) {
                        cands.add(new String[]{src == null ? "" : src, rid});
                    }
                    // 候选②：服务端 rid 缓存解析 /api/song/resolve —— R1 收藏点播同款，
                    // 本地音乐没有 rid 时用它按歌名+歌手拿权威 {source,rid}，命中即零上游。
                    if (t.length() > 0) {
                        try {
                            JSONObject rj = getJson("/api/song/resolve?title=" + enc(t)
                                    + "&artist=" + enc(a), 8000);
                            if (rj.optBoolean("ok", false)) {
                                String rr = rj.optString("rid", "");
                                String rs = rj.optString("source", "kw");
                                if (rr.length() > 0 && !hasCandidate(cands, new String[]{rs, rr})) {
                                    cands.add(new String[]{rs, rr});
                                }
                            }
                        } catch (Throwable ignore) {
                        }
                    }
                    // 候选③：跨源搜索「歌名 歌手」——本地音乐/冷缓存靠这条拿到在线歌词
                    String q = a.length() > 0 ? t + " " + a : t;
                    if (q.length() > 0) {
                        try {
                            JSONObject sj = getJson("/api/search?q=" + enc(q) + "&n=6&source=all", 7000);
                            JSONArray sl = sj.optJSONArray("list");
                            if (sl != null) {
                                String kt = songKey(t);
                                String ka = songKey(a);
                                List<String[]> loose = new ArrayList<String[]>();
                                for (int i = 0; i < sl.length() && cands.size() < 8; i++) {
                                    JSONObject it = sl.optJSONObject(i);
                                    if (it == null) continue;
                                    String ir = it.optString("rid", "");
                                    String is = it.optString("source", "");
                                    if (ir.length() == 0) continue;
                                    String[] c = new String[]{is, ir};
                                    if (hasCandidate(cands, c)) continue;
                                    boolean okT = kt.length() == 0 || kt.equals(songKey(it.optString("title", "")));
                                    boolean okA = ka.length() == 0 || ka.equals(songKey(it.optString("artist", "")));
                                    if (okT && okA) cands.add(c);       // 严格匹配优先
                                    else if (okT || okA) loose.add(c);  // Live/伴奏等宽松兜底
                                }
                                for (int i = 0; i < loose.size() && cands.size() < 8; i++) {
                                    if (!hasCandidate(cands, loose.get(i))) cands.add(loose.get(i));
                                }
                            }
                        } catch (Throwable ignore) {
                            Log.w(TAG, "lyric candidates search failed: " + ignore);
                        }
                    }
                    // 逐个试，第一个有词的采信
                    String tried = "";
                    for (int i = 0; i < cands.size(); i++) {
                        String[] c = cands.get(i);
                        tried += (tried.length() > 0 ? "," : "") + c[0] + ":" + c[1];
                        try {
                            JSONObject o = getJson("/api/lyric?rid=" + enc(c[1])
                                    + "&source=" + enc(c[0]), 7000);
                            JSONArray arr = o.optJSONArray("lines");
                            if (arr == null || arr.length() == 0) continue;
                            List<LyricLine> ls = new ArrayList<LyricLine>();
                            for (int j = 0; j < arr.length(); j++) {
                                JSONObject ln = arr.optJSONObject(j);
                                if (ln == null) continue;
                                String tx = ln.optString("text", "");
                                if (tx.length() == 0) continue;
                                ls.add(new LyricLine((float) ln.optDouble("time", 0), tx));
                            }
                            if (!ls.isEmpty()) {
                                lines = ls;
                                curIdx = -1;
                                Log.i(TAG, "lyric lines=" + ls.size() + " via " + tried);
                                return;
                            }
                        } catch (Throwable ignore) {
                        }
                    }
                    lines = new ArrayList<LyricLine>();
                    curIdx = -1;
                    ScreenBus.lyricLine = null;
                    Log.w(TAG, "lyric none for " + t + "/" + a + " tried=" + tried);
                } catch (Throwable t) {
                    Log.w(TAG, "lyric failed: " + t);
                }
            }
        }, "media-lyric").start();
    }

    /** 歌名/歌手归一化：去空白、转小写、去常见后缀噪音，用于严格匹配 */
    private static String songKey(String s) {
        if (s == null) return "";
        String v = s.toLowerCase().replaceAll("[\\s　]+", "");
        v = v.replaceAll("[（(][^）)]*[）)]", "");
        return v;
    }

    private static boolean hasCandidate(List<String[]> list, String[] c) {
        for (int i = 0; i < list.size(); i++) {
            String[] x = list.get(i);
            if (x[1].equals(c[1]) && x[0].equals(c[0])) return true;
        }
        return false;
    }

    /** 由 tick 线程调用：按播放秒数定位当前歌词行，变化时写 ScreenBus */
    private void tickLyric(long posSec) {
        if (lines.isEmpty() || app == null || !AppSettings.lyricOn(app)) return;
        int found = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).time <= posSec + 0.5f) found = i; else break;
        }
        if (found >= 0 && found != curIdx) {
            curIdx = found;
            ScreenBus.lyricLine = lines.get(found).text;
        }
    }

    /**
     * v0.4.4：给 ScreenUI 的「时间轴歌词」面板取一个窗口。与 R1 网页一致：
     * 按播放秒数逐行高亮，而不是把每行永久追加进对话记录。
     * 返回 null 表示当前没有可显示的歌词（UI 收起面板、交还对话记录）。
     * v0.5.2：行数不再写死 6 —— 由 ScreenUI 按对话区实际高度传入，
     * 「能显示几排就显示几排」，当前行尽量居中。
     */
    public String lyricPanel() {
        return lyricPanel(6);
    }

    public String lyricPanel(int rows) {
        if (app == null || !AppSettings.lyricOn(app)) return null;
        List<LyricLine> snap = lines;
        if (snap == null || snap.isEmpty()) return null;
        int win = Math.max(1, Math.min(24, rows));
        int cur = curIdx < 0 ? 0 : curIdx;
        if (cur >= snap.size()) cur = snap.size() - 1;
        int above = (win - 1) / 2;
        int from = Math.max(0, cur - above);
        int to = Math.min(snap.size(), from + win);
        // 靠近末尾时窗口不足，把起点往前补，尽量仍填满可用行数
        if (to - from < win) from = Math.max(0, to - win);
        StringBuilder sb = new StringBuilder();
        boolean hasText = false;
        for (int i = from; i < to; i++) {
            String tx = snap.get(i).text;
            if (tx == null) tx = "";
            else tx = tx.trim();
            if (tx.length() > 0) hasText = true;
            if (sb.length() > 0) sb.append('\n');
            // 空行（间奏）保留占位，保证窗口高度稳定、滚动不跳
            sb.append(i == cur ? "▶ " : "   ").append(tx);
        }
        return hasText ? sb.toString() : null;
    }

    /** 当前歌词行序号（切换曲目/歌词时 +1，供 UI 判断重绘） */
    public int lyricTick() { return curIdx; }

    /** DEBUG_MEDIA --es act tick 用：确认后台 tick 线程是否存活（歌词回归排查） */
    public String tickInfo() {
        return "tick running=" + running
                + " alive=" + (tickThread != null && tickThread.isAlive())
                + " kind=" + kind + " lines=" + lines.size()
                + " curIdx=" + curIdx + " lyricOn=" + (app == null ? "?" : AppSettings.lyricOn(app));
    }

    // ---------------- 进度 / 播放记录 ----------------

    /** 当前播放秒数（委托 MusicPlayer 的 ExoPlayer） */
    private long posSec() {
        MusicPlayer mp = MusicPlayer.I;
        long now = System.currentTimeMillis();
        // v0.6.7：起播窗口内位置不可信 —— 旧实例还挂着（位置=上一集末尾）、
        // 新实例未 READY（位置=0）。统一用本次起播的集内起点。
        if (now < posGuardUntil) {
            return Math.max(0, startAnchorSec);
        }
        long p = mp == null ? 0 : mp.playbackPosSec();
        // 刚 READY 时位置可能还停在 0（seek 尚未落定）：续播起点仍在有效期内就继续用它，
        // 避免把「继续听」的进度又冲成 0 秒。
        if (p <= 0 && startAnchorSec > 0 && now < posGuardUntil + 5000L) {
            return startAnchorSec;
        }
        return Math.max(0, p);
    }

    /**
     * v0.6.7：登记本次起播的集内起点，并开启 3 秒保护窗。
     * 保护窗内 posSec() 只认这个起点，绝不读播放器瞬时位置。
     */
    private void markStart(long anchorSec) {
        startAnchorSec = Math.max(0, anchorSec);
        posGuardUntil = System.currentTimeMillis() + 3000L;
        lastReportSec = -1;
        // 上一条内容遗留的跳转目标必须作废 —— 否则同一集重播时会被
        // playUrl 的「重建播放器恢复目标」逻辑当成起播点，直接落到旧位置（常见为片尾）。
        MusicPlayer m = MusicPlayer.I;
        if (m != null) m.clearSeekGoal();
        errSkipN = 0;          // v0.6.8：成功登记起播 → 失败连跳计数清零
        errSkipTitle = null;
    }

    /**
     * v0.6.7：续播点夹取。离结尾不足 30s 时往前挪 —— 否则一开播就 STATE_ENDED，
     * 自动跳到下一集，用户看到的就是「没有回退10秒，直接跳到末尾」。
     */
    private long clampResumeSec(long off, long dur) {
        if (off <= 0) return 0;
        if (dur <= 0) return off;
        long max = Math.max(0, dur - 30);
        return Math.min(off, max);
    }

    /**
     * v0.4.3：起播时问服务端「这条 URL 算本地音乐/在线音乐/本地节目/在线节目」，
     * 权威判定在服务端 /api/src（R1/AlphaPi 同口径），客户端自己不猜。
     * 异步执行，不阻塞起播；结果缓存到 resSrc 供后续 /v1/pos 上报。
     */
    private void resolveSrcAsync() {
        resSrc = "";   // 先清掉上一首的，避免串味
        final String u = playUrl;
        final String query = title;
        if (u.length() == 0 || !available()) return;
        new Thread(new Runnable() {
            public void run() {
                try {
                    JSONObject o = getJson("/api/src?url=" + enc(u) + "&q=" + enc(query)
                            + "&title=" + enc(query), 7000);
                    if (o.optBoolean("ok", false)) {
                        resSrc = o.optString("src", "");
                        Log.i(TAG, "src resolved=" + resSrc + " via " + o.optString("via", ""));
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "src resolve failed: " + t);
                }
            }
        }, "media-src").start();
    }

    /** 立即上报一次（fin=本集是否真播完） */
    public void reportNow(boolean fin) {
        if (!available() || kind == KIND_NONE || kind == KIND_RADIO) return;
        long posNow = posSec();
        if (posNow < 0) posNow = 0;
        // v0.6.7：记录值不得超过本集时长，否则下次续播 off 会落到片尾
        if (durSec > 0 && posNow > durSec - 1) posNow = Math.max(0, durSec - 1);
        final long pos = posNow;
        final JSONObject o = new JSONObject();
        try {
            o.put("devId", devId);
            o.put("devName", devName);
            o.put("kind", kind == KIND_BOOK ? "book" : "song");
            o.put("q", q);
            if (kind == KIND_BOOK) o.put("book", book.length() > 0 ? book : q);
            o.put("ep", ep);
            o.put("pos", pos);
            if (durSec > 0) o.put("dur", durSec);
            o.put("fin", fin);
            if (title.length() > 0) o.put("title", title);
            if (rid.length() > 0) o.put("rid", rid);
            if (resSrc.length() > 0) o.put("src", resSrc);
            else if (source.length() > 0 && !"local".equals(source)) o.put("src", source);
            lastReportSec = (int) pos;
        } catch (Throwable t) {
            Log.w(TAG, "build pos report failed: " + t);
            return;
        }
        reportExec.execute(new Runnable() {
            public void run() {
                try {
                    postJson("/v1/pos", o);
                } catch (Throwable t) {
                    Log.w(TAG, "report pos failed: " + t);
                }
            }
        });
    }

    /**
     * v0.4.8：先按新（真实 MAC）身份查续播；查不到再按旧占位 MAC 查一次。
     * 换设备 ID 后老进度不会凭空消失 —— 「继续听」仍能接上，之后 /v1/pos
     * 上报会自然把进度迁到新 ID 名下。
     */
    private JSONObject resumeJson(String query) throws Exception {
        return resumeJson(query, 0);
    }

    private JSONObject resumeJson(String query, int timeoutMs) throws Exception {
        String path = "/v1/resume?q=" + enc(query) + "&dev=" + enc(devId);
        JSONObject o = timeoutMs > 0 ? getJson(path, timeoutMs) : getJson(path);
        if (!o.optBoolean("found", false) && !LEGACY_DEV_ID.equals(devId)) {
            String legacyPath = "/v1/resume?q=" + enc(query) + "&dev=" + enc(LEGACY_DEV_ID);
            JSONObject legacy = timeoutMs > 0 ? getJson(legacyPath, timeoutMs) : getJson(legacyPath);
            if (legacy.optBoolean("found", false)) {
                Log.i(TAG, "resume falls back to legacy devId " + LEGACY_DEV_ID);
                return legacy;
            }
        }
        return o;
    }

    /** 取续播进度（只读，不播放）。off 是服务端回退10秒后的秒数。 */
    public String resume(String query) {
        if (!available()) return "媒体服务器未配置";
        query = cleanBookQuery(query);
        try {
            JSONObject o = resumeJson(query);
            if (!o.optBoolean("found", false)) return "《" + query + "》没有播放记录";
            int e = o.optInt("ep", 1);
            long p = o.optLong("pos", 0);
            long off = o.optLong("off", Math.max(0, p - 10));
            return "《" + query + "》上次听到第 " + e + " 集 " + p + " 秒，续播将从第 " + off + " 秒（回退10秒）开始";
        } catch (Throwable t) {
            return "查询续播失败：" + t.getMessage();
        }
    }

    /**
     * v0.4.2：真正续播（语音「继续听」入口）。
     * 查 /v1/resume 拿回退10秒后的 off → searchBook 列章节 → 按 off 精确 seek 起播。
     * 服务端 off 已经是 pos-10，pick.offset 同源，二者一致；统一以 resume.off 为准。
     */
    public String resumePlay(String query) {
        lastPlayReqAt = System.currentTimeMillis();   // v0.6.6
        if (!available()) return "媒体服务器未配置";
        query = cleanBookQuery(query);
        try {
            JSONObject o = resumeJson(query);
            if (!o.optBoolean("found", false)) {
                // v0.6.5 ★「继续听遮天」被 ASR 听成「继续听遮田」：服务端按错名查不到
                // 播放记录（found=false），但 /api/ab/pick 的模糊匹配能把真书找回来。
                // 旧代码这时直接 searchBookAndPlay(错名) → pick 当成新搜书、从第一集起播，
                // 用户听到的正是「书对了、集错了」。现在先把真实书名问出来，再用它
                // 重查一次进度；查到就按续播点起播。
                String listed = searchBook(query);
                if (!listed.contains("已列在右侧")) return listed;
                String real = (book != null && book.length() > 0) ? book : query;
                if (!real.equals(query)) {
                    JSONObject o2 = resumeJson(real);
                    if (o2.optBoolean("found", false)) {
                        long off2 = o2.optLong("off", Math.max(0, o2.optLong("pos", 0) - 10));
                        off2 = clampResumeSec(off2, o2.optLong("dur", 0));   // v0.6.7
                        // 用真实书名再 pick 一次 —— 服务端按书名带续播集与 ss 偏移，
                        // 直接 playBookResume 才会落到正确那一集
                        String r2 = searchBook(real);
                        if (!r2.contains("已列在右侧")) return r2;
                        if (off2 > 0) baseSec = off2;
                        Log.i(TAG, "resume retry: q=" + query + " -> " + real
                                + " ep=" + ep + " off=" + off2);
                        SessionLog.i("resume retry: " + query + " -> " + real
                                + " ep=" + ep + " off=" + off2);
                        String played = playBookResume();
                        return "《" + real + "》第 " + ep + " 集，从上次进度回退10秒（第 "
                                + off2 + " 秒）继续，" + played;
                    }
                }
                return "《" + query + "》没有播放记录，我先从头播放：" + playBookResume();
            }
            int e = o.optInt("ep", 1);
            long off = o.optLong("off", Math.max(0, o.optLong("pos", 0) - 10));
            off = clampResumeSec(off, o.optLong("dur", 0));   // v0.6.7：别落到片尾
            String r = searchBook(query);
            if (!r.contains("已列在右侧")) return r;
            // 用服务端回退10秒后的 off 覆盖 pick 偏移，保证精确续播点
            if (off > 0) baseSec = off;
            String played = playBookResume();
            return "《" + (book.length() > 0 ? book : query) + "》第 " + ep + " 集，从上次进度回退10秒（第 " + off + " 秒）继续，" + played;
        } catch (Throwable t) {
            Log.w(TAG, "resumePlay failed: " + t);
            return "续播失败：" + t.getMessage();
        }
    }

    private String searchBookAndPlay(String query) {
        try {
            String r = searchBook(query);
            return r.contains("已列在右侧") ? playBookResume() : r;
        } catch (Throwable t) {
            return "播放失败：" + t.getMessage();
        }
    }

    /** 切到本地电台时清掉媒体源状态（电台进度由本地处理，不上报服务端） */
    public void clearToRadio() {
        // v0.4.6：电台页要能返回刚才的歌单/节目 —— 先存快照再清
        if (kind == KIND_SONG || kind == KIND_BOOK) {
            savedKind = kind;
            savedEntries = entries;
            savedCurIdx = curEntryIdx;
        }
        if (kind != KIND_NONE && available()) reportNow(false);
        kind = KIND_RADIO;
        entries = new ArrayList<Entry>();
        curEntryIdx = -1;
        title = "";
        clearLyrics();
        baseSec = 0;
        pickUrl = "";
        bumpUi();
    }

    /** v0.4.6：电台页是否有可返回的媒体列表（歌单/节目） */
    public boolean hasSavedList() {
        return (savedKind == KIND_SONG || savedKind == KIND_BOOK)
                && savedEntries != null && !savedEntries.isEmpty();
    }

    /** v0.4.6：返回列表类型 → "歌单" / "节目" */
    public String savedListLabel() {
        return savedKind == KIND_BOOK ? "节目" : "歌单";
    }

    /** v0.4.6：从电台页返回刚才的歌单/节目列表（只恢复列表显示，不自动起播） */
    public void restoreSavedList() {
        if (!hasSavedList()) return;
        kind = savedKind;
        entries = savedEntries;
        curEntryIdx = savedCurIdx;
        bumpUi();
    }

    /** 停止播放并结算 */
    public void stopAndReport() {
        if (kind != KIND_NONE && available()) reportNow(false);
        MusicPlayer mp = MusicPlayer.I;
        if (mp != null) mp.stop();
        clearLyrics();
        kind = KIND_NONE;
        curEntryIdx = -1;
        title = "";
        bumpUi();
    }

    // ---------------- 后台 tick（上报 + 歌词） ----------------

    private void startTick() {
        tickThread = new Thread(new Runnable() {
            public void run() {
                long last = System.currentTimeMillis();
                int loops = 0;
                while (running) {
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException e) {
                        break;
                    }
                    long now = System.currentTimeMillis();
                    long pos = posSec();
                    loops++;
                    // v0.4.9：诊断日志改成按轮次打（每 5 秒一次）。旧写法用
                    // (now % 5000) < 1100 碰运气，相位不巧时一次都不打，排查时
                    // 会误以为 tick 线程死了。
                    if (kind == KIND_SONG && lines.size() > 0 && loops % 5 == 1) {
                        MusicPlayer dbg = MusicPlayer.I;
                        Log.i(TAG, "lyricTick pos=" + pos + " curIdx=" + curIdx
                                + " lines=" + lines.size()
                                + " player=" + (dbg == null ? "null" : dbg.describeState()));
                    }
                    tickLyric(pos);
                    // v0.6.7 ★ 从「在播」跌到「暂停/停止」的瞬间，立刻把精确位置写回去。
                    // 旧逻辑只在「位置前进 >=15s」时上报，暂停后位置不动 → 最后这十几秒
                    // 永远上不去，「继续听」就会退回上一次的落盘点（表现为“回退不止 10 秒”）。
                    MusicPlayer mps = MusicPlayer.I;
                    boolean act = mps != null && mps.playing && !mps.isPaused();
                    if (lastPlaying && !act
                            && kind != KIND_NONE && kind != KIND_RADIO && available()) {
                        reportNow(false);
                        SessionLog.i("report on pause: pos=" + pos + "s ep=" + ep);
                    }
                    lastPlaying = act;
                    if (now - last >= PERIOD_MS) {
                        last = now;
                        if (kind != KIND_NONE && kind != KIND_RADIO && available()) {
                            // 同集内前进 >=15s 才报，换集/换源由 reportNow 立即报
                            if (pos - lastReportSec >= 15) reportNow(false);
                        }
                    }
                }
            }
        }, "media-tick");
        tickThread.setDaemon(true);
        tickThread.start();
    }

    public void onDestroy() {
        running = false;
        if (tickThread != null) tickThread.interrupt();
    }
}
