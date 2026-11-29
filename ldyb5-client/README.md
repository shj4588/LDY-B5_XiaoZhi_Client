# LDY-B5 小智客户端 —— 源码说明

中国移动「和家小荷」LDY-B5 带屏智能音箱（**携住酒店定制 flavor**）上的
小智（xiaozhi）语音助手客户端，包名 `cn.workbuddy.ldyb5app`。复用原厂云知声 Uni4mic 四麦通路 + 自建 sherpa-onnx KWS 双模唤醒。

设备实测：MediaTek **MT8167** / **Android 8.1.0（API 27）** / ≈1 GB RAM / 7 英寸触摸屏（物理 600×1024，横屏 1024×600）/ `armeabi-v7a` 32 位 / SELinux Permissive；`brand=Pandora`、`model=A2-CM`、`manufacturer=emdoor`，原厂 Launcher 版本 `v6.9.0.4-xiezhuCM`。

> **文档归属与勘误（2026-11-06）**：本文件前半部分沿用早期「斐讯 R1 / `cn.workbuddy.r1client`」项目的历史文档。凡出现 `R1`、`r1-client/`、`R1ClientService`、RK3229、Android 5.1.1 / API 22、AK7755、`RK_tinyAlsa` 等，**均指另一台设备与另一个工程**，不是当前代码。当前工程是 `ldyb5-client/` → `src/cn/workbuddy/ldyb5app/` → `Ldyb5ClientService`。同目录 `DEPLOY.md`、`DESIGN.md` 同样是 R1 时期历史文档。完整取证与名称辨析见 [设备考证_LDY-B5.md](../设备考证_LDY-B5.md)。

---

## 一、这份源码是什么

一个**不依赖 Gradle** 的纯手写 Android 工程，用 `aapt2 + d8 + jarsigner` 直接出 APK。
之所以这样搞，是因为目标是跑在 2017 年的老设备上，用现代 AGP 反而麻烦。

### 目录结构

```
r1-client/
├── src/cn/workbuddy/r1client/     ← 全部 Java 源码（10 个文件）
│   ├── R1ClientService.java       前台服务：组件装配与生命周期
│   ├── AudioCapture.java          16kHz/16bit/mono 采集 + 500ms 环形预缓冲
│   ├── OpusCodec.java             Opus 编解码 JNI 封装
│   ├── XiaoZhiWs.java             小智官方 WebSocket 协议客户端
│   ├── OtaClient.java             OTA 激活（拿 token）
│   ├── SessionController.java     会话状态机 + 上行调度
│   ├── WakeupBridge.java          ★ 监听原厂云知声唤醒事件（msgcenter 总线）
│   ├── KwsEngine.java             ★ 自建 sherpa-onnx 流式 KWS
│   ├── TtsPlayer.java             AudioTrack 播放 + jitter buffer
│   └── BootReceiver.java          开机自启
├── jni/r1opus.c                   Opus JNI 实现（链接 libopus 静态库）
├── AndroidManifest.xml
├── build.sh                       构建脚本（6 步）
├── DESIGN.md                      架构设计说明
├── DEPLOY.md                      完整踩坑记录 ★★ 强烈建议先读
└── TEST-v1.2.2.md                 实机验证清单
```

### 不在包里的东西（体积大，需自行准备）

| 文件 | 大小 | 来源 |
|---|---|---|
| `jniLibs/armeabi-v7a/libonnxruntime.so` | 10.7 MB | ORT 官方 maven 1.17.1，**需打补丁**（见下） |
| `jniLibs/armeabi-v7a/libsherpa-onnx-jni.so` | 3.4 MB | sherpa-onnx 官方 AAR v1.13.8 |
| `jniLibs/armeabi-v7a/libr1opus.so` | 0.3 MB | 用 `jni/r1opus.c` + NDK r21e 自编 |
| `assets/kws/*.onnx` | 13 MB | 官方小智 APK 里的 KWS 模型 |
| `libs/*.jar` | 2.5 MB | kotlin-stdlib / okhttp / okio / sherpa-onnx-classes |

> **轻量包**（`r1-client-src-lite-v1.2.2.zip`）只有源码 + 文档，54 KB。
> **完整包**（`r1-client-src-v1.2.2.zip`）额外含上述 so/jar，9.4 MB。

---

## 二、核心设计：双模唤醒

R1 有个独特优势 —— **固件里本来就跑着一套云知声四麦唤醒引擎**。
每次唤醒它会往 `msgcenter` 系统总线投递事件。与其自己抢麦克风再跑一份模型，
不如直接搭这趟车。

```java
// WakeupBridge.java
getSystemService("msgcenter")                    // → android.os.MessageDispatchManager
    .registerMessageReceiver(proxy, 33554432)    // type=33554432 是唤醒事件域
// 回调方法名：notifyMsg  →  payload 反射 getValue() 取 JSON
// {"data":{"wakeupWord":"小讯小讯","wakeupType":1},"from":"unisound","key":"wakeup"}
```

| 模式 | 常量 | 唤醒词 | 原理 |
|---|---|---|---|
| 仅总线 | `MODE_BUS_ONLY=1` | 小讯小讯 | 复用原厂引擎，零 CPU 开销，唤醒率最高 |
| 仅 KWS | `MODE_KWS_ONLY=2` | 小智小智 | 自建 sherpa-onnx，唤醒词自由 |
| **双模** | `MODE_HYBRID=3` | 两个都行 | **默认**，800ms 去抖防重复触发 |

切换开关在 `R1ClientService.java` 的 `WAKEUP_MODE`。

> **如果 KWS 一直起不来，把 `WAKEUP_MODE` 改成 `MODE_BUS_ONLY`** ——
> 这一档完全不碰 sherpa/ORT，稳定性最高。

---

## 三、msgcenter 总线协议速查

踩了很久才摸清的完整 type 字典：

| type | 含义 | 备注 |
|---|---|---|
| `33554432` | **唤醒事件域** | subType 区分；`key=wakeup` 才是真唤醒 |
| `4096` | 灯效 | subType=1~24，arg1=0 灭 / 1 亮 |
| `32768` | 设备状态 | |
| `16384` | UDID 回复 | |
| `256` | 按键注入 | |
| `8` | player → 引擎：音乐状态 | |
| `4` | 引擎 → player：音乐指令 | |
| `2097220` | player 注册掩码 | |
| `2097152` | MQTT 域 | |

### 两个必踩的坑

**① 接口名是内部类，不是顶层类**

```java
// ❌ ClassNotFoundException
Class.forName("android.os.IMessageReceiver")
// ✅
Class.forName("android.os.MessageDispatchManager$MessageReceiver")
```

**② 不能给原始类型返回 null**

系统会对 proxy 调 `equals()` 并对结果做 boolean 拆箱 —— 返回 null 就是：

```
NullPointerException: Expected to unbox a 'boolean' primitive type but was returned null
```

所以 `equals/hashCode/toString/asBinder` 必须显式实现，其余方法按返回类型给兜底值。

---

## 四、ORT 二进制补丁（最硬核的一步）

`sherpa-onnx-jni.so` 是按 ORT **1.28.2** 的 ABI 编译的，它的 `.gnu.version_r` 明确要求
`VERS_1.28.2`。但直接换 ORT 1.28.2 在 Android 5.1 上装不起来 —— **三条件互斥**：

| 条件 | 谁提的 | 能否伪造 |
|---|---|---|
| 导出 `VERS_1.28.2` | sherpa 的 verneed | ✅ 纯元数据，可改 |
| 有 `DT_HASH`（SysV） | Android 5.1 linker 强制 | ✅ 1.17.1 自带 |
| 不依赖 `__register_atfork` | bionic 先天没有 | ❌ **只能换版本** |

`__register_atfork` 是 **glibc 独有符号，bionic 从来没实现过**。
ORT ≥1.24 的官方 Android 构建全都引入了它 —— 这不是 API 22 的问题，任何 Android 都装不上。

**结论：只有 ORT 1.17.1 是干净的**，它唯一缺的就是符号版本名。

### 补丁内容（等长原地改写，文件大小/段布局零变化）

| 位置 | 原值 | 新值 |
|---|---|---|
| `.gnu.version_d` entry#2 `vd_ndx` | `2` | `3` |
| `.gnu.version_d` entry#2 `vd_hash` | `0x027bef81` | `0x027bfe82` |
| `.dynstr` 里 `VERS_1.17.1` | 12 字节 | `VERS_1.28.2`（同长） |
| 3 个 `Ort*` 符号的 `.gnu.version` | `2` | `3` |

`vd_hash` 是版本名的 ELF hash，**改名必须同步重算**，否则 linker 按 hash 匹配会落空。

改完后 `.gnu.version` 直方图从 `{0:1,1:5,2:3,3:159,4:46,5:5}`
变成 `{0:1,1:5,3:162,4:46,5:5}` —— **`ver_ndx==2` 一个不剩，无悬空引用**。

> 侧记：`objdump -T` 会把 libc 的 UND 符号错标成 `VERS_1.28.2`（它偷懒只按 verdef 线性映射）。
> **这是显示瑕疵，运行时 bionic 查导入走 verneed，不受影响。**

### 验证方法

```bash
objdump -T libonnxruntime.so | grep OrtGetApiBase      # 必须用 objdump -T，不是 readelf --dyn-syms
readelf -V libonnxruntime.so | grep -A4 version_d      # 应看到 Index: 3  Name: VERS_1.28.2
readelf -l libonnxruntime.so | grep -A1 DYNAMIC        # 验证动态段（readelf -d 会误导）
```

---

## 五、KWS 的路径陷阱（真正的崩溃根因）

官方 Java API 只有：

```java
public KeywordSpotter(AssetManager, KeywordSpotterConfig)
```

它内部调 native 的 `newFromAsset`，而 native 侧直接导出：

```
AAssetManager_fromJava / AAssetManager_open / AAsset_getBuffer
```

**说明 config 里的路径被当作 assets 相对路径喂给 `AAssetManager_open()`。**

```java
// ❌ 绝对路径 → open 失败 → 无效 handle → 解引用 null+0xc → SIGSEGV
cfg.setEncoder("/data/data/.../files/kws/encoder.onnx");

// ✅ assets 相对路径（模型不需要释放到 filesDir）
cfg.setEncoder("kws/encoder-epoch-12-avg-2-chunk-16-left-64.onnx");
```

崩溃栈长这样（`fault addr 0xc` 就是解引用 `null+12`）：

```
F/libc : Fatal signal 11 (SIGSEGV), code 1, fault addr 0xc
I/DEBUG: #06 pc 000e3d4d libsherpa-onnx-jni.so
         (Java_com_k2fsa_sherpa_onnx_KeywordSpotter_newFromAsset+260)
```

---

## 六、构建

### 环境要求

- JDK 8+（`javac`，源码按 `-source 8 -target 8` 编译）
- Android SDK build-tools：`aapt2` + `r8.jar` + `android.jar`
- NDK r21e（仅编译 `libr1opus.so` 时需要）

### 构建步骤（`build.sh` 已封装）

```bash
bash build.sh
```

6 步流程：

```
[1/6] javac        编译全部 .java
[2/6] classes.jar  打包 class
[3/6] d8           dex 化（--min-api 21）
[4/6] aapt2 link   打包资源 + AndroidManifest + assets
[5/6] 合入         zip 进 classes.dex 和 lib/*.so
[6/6] 签名         jarsigner（debug keystore）+ 强制校验签名存在
```

### 需要改的路径

`build.sh` 顶部几个变量按你的环境改：

```bash
SDK=/opt/android-sdk                                   # aapt2 / r8.jar / android.jar 所在
ORGJSON=/tmp/dl/orgjson.jar                            # org.json（仅编译期依赖，运行时用系统的）
KEYSTORE=/path/to/debug.keystore                       # 签名用
```

### 编译 JNI

```bash
NDK=/usr/lib/android-sdk/ndk/21.4.7075529
$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/armv7a-linux-androideabi21-clang \
  -shared -O2 -fPIC \
  -I$NDK/sysroot/usr/include \
  -o jniLibs/armeabi-v7a/libr1opus.so \
  jni/r1opus.c -lopus
```

---

## 七、当前状态与已知问题

### 已打通

- ✅ 总线唤醒链路（`WakeupBridge` 注册成功，能收到 `小讯小讯` 事件）
- ✅ OTA 激活（拿到验证码，MAC 地址正确上报）
- ✅ WebSocket 协议 + Opus 编解码
- ✅ KWS 崩溃根因定位（assets 路径）与修复
- ✅ ORT 三角死结打通（1.17.1 + 改 verdef）

### 已知问题 ★

**v1.2.2 在 R1 上 ANR 死循环** —— `R1ClientService.onCreate` 打了第一行日志后
主线程卡死 20 秒 → ANR → 被系统 kill → `START_STICKY` 重启 → 再 ANR。

现场数据（`adb logcat` 里的 ANR 详情）：

```
CPU usage: 2.2%  cn.workbuddy.r1client      ← 几乎零 CPU = 纯阻塞等待
           111%  com.phicomm.speaker.device ← 云知声满载
             52%  usc_record_thre
             43%  usc_fix_thread
             11%  usc_vad_thread
```

**怀疑方向**：原厂小讯正霸占音频 HAL，我们的 `new AudioTrack` / `new AudioRecord`
的 binder 调用阻塞不返回。

**计划修复（v1.2.3）**：

1. `onCreate` 只保留 `startForeground`（必须快，ANR 判定看它）
2. 其余装配（TtsPlayer/mic/wakeup/ws/ota/kws）全部移到后台线程
3. 音频资源**懒加载** —— 首次真正需要时才开，避开初始化期的资源争抢

**临时绕过**：把 `WAKEUP_MODE` 改成 `MODE_BUS_ONLY`。

---

## 八、推荐的阅读顺序

1. **`DEPLOY.md`** —— 完整踩坑史，从 v1.0.1 到 v1.2.2 每一层的根因分析
2. **`DESIGN.md`** —— 架构设计决策
3. `WakeupBridge.java` —— 最有价值的一个文件，msgcenter 逆向的成果
4. `KwsEngine.java` —— 注意路径陷阱的注释
5. `R1ClientService.java` —— 装配顺序与异步隔离设计
6. `SessionController.java` —— 状态机与防自环

---

## 九、背景参考

- 小智协议：`wss://api.tenclass.net/xiaozhi/v1/`，OTA `https://api.tenclass.net/xiaozhi/ota/`
- hello 报文：`{"type":"hello","version":1,"transport":"websocket","audio_params":{"format":"opus","sample_rate":16000,"channels":1,"frame_duration":60}}`
- 上行音频：**裸 Opus 包，无帧头**
- （历史 R1 项目）RK3229（4×Cortex-A7 @1.2GHz）、512MB RAM、Android 5.1.1（API 22）——**不是本机**
- （本项目 LDY-B5 实测）MT8167（4×Cortex-A35）、≈1GB RAM、Android 8.1.0（API 27）、7 英寸 1024×600、`ro.product.model=A2-CM`；详见 [设备考证_LDY-B5.md](../设备考证_LDY-B5.md)

---

## 十、v0.3.51：MCP 设备 / 程序控制（2026-11-06）

新增 6 个 `self_*` 工具，`tools/list` 从 38 → **44 tools**（实测服务端已拉到）：

| 工具 | 触发口令（写进 description） | 行为 |
|---|---|---|
| `self_screen_stay_on` | 开启屏幕常亮 / 不要息屏 / 别熄屏 / 屏幕别关 / 一直亮着 / 保持亮屏 | 系统级常亮 |
| `self_screen_stay_off` | 关闭屏幕常亮 / 可以息屏了 / 恢复自动息屏 | 精确恢复原设置 |
| `self_screen_brightness` | 亮一点 / 暗一点 / 调到50% / 百分之三十 / 最亮 / 最暗 / 80 | 调亮度；空参数=查询 |
| `self_go_home` | 回到桌面 / 回桌面 / 回主页 / 打开桌面 | 切到系统默认桌面 |
| `self_exit_app` | 你下班吧 / 我不要你了小智 / 退出小智 / 关闭小智 / 小智下线 | 完全关闭小智 |
| `self_device_status` | — | 常亮/亮度/息屏超时/唤醒锁状态 |

### 实现（`DeviceController.java`）

屏幕常亮**直接调用 Android 系统功能**，不自建常亮服务：

1. `Settings.Global.STAY_ON_WHILE_PLUGGED_IN = 7` —— 系统「充电时保持唤醒」（`svc power stayon true`，开发选项同款），带屏音箱常插电；
2. `Settings.System.SCREEN_OFF_TIMEOUT = Integer.MAX_VALUE` —— 系统休眠超时 ≈24.8 天，拔电也生效；
3. 叠加 `PowerManager.WakeLock(SCREEN_BRIGHT_WAKE_LOCK | ON_AFTER_RELEASE)` 兜底：无 root 或系统设置被别的 App 改回去时，进程存活期间仍不灭屏。

优先用系统 Java API `Settings.*.putInt`；普通第三方 App 无 `WRITE_SETTINGS`，会抛 `SecurityException`，自动退回 root shell 的 `settings put` / `svc power stayon`（仍是系统自带设置功能）。写入后**回读校验**。关闭时把两项设置恢复成开启前保存的值（SP `ldyb5_device`），不硬编码 5 分钟。

亮度：`SCREEN_BRIGHTNESS_MODE=0` 关自动亮度 → 写 `SCREEN_BRIGHTNESS`（0~100% 映射到 20~255，下限 20 防黑屏）；支持阿拉伯/中文数字、相对增减、极值口语。

回桌面：`resolveActivity(ACTION_MAIN + CATEGORY_HOME)` 拿默认 HOME（本机 `com.ss.squarehome2`），若解析到小智自己（ScreenUI 也声明了 HOME）则跳过取其他 HOME。

退出：复用 `SettingsUI` 的「完全关闭」流程 —— 先回 MCP 结果、播本地退出提示音，2s 后 `stopService`（onDestroy 释放麦克风/KWS/WS/TTS、摘悬浮岛）→ `killProcess`。**停服务会断 WebSocket，服务端道别 TTS 来不及播**，故用本地提示音；重新点 App 或重启设备可再次启动。

### 本地调试入口（不必真的说话）

```bash
adb shell am startservice -n cn.workbuddy.ldyb5app/.Ldyb5ClientService \
  --es dev_tool self_screen_stay_on
adb shell am startservice -n cn.workbuddy.ldyb5app/.Ldyb5ClientService \
  --es dev_tool self_screen_brightness --es dev_query '调到50%'
adb shell logcat -d | grep L5CLIENT-DEVDBG
```

### 实测（v0.3.51，192.168.2.16）

- 常亮开 → `screen_off_timeout=2147483647`、`stay_on_while_plugged_in=7`、`mStayOn=true`、`mWakeLockSummary=0x23`；关 → 精确回到 `300000` / `0`、`mStayOn=false`。
- 亮度 `调到50%` → 系统值 138、`dumpsys display` 的 `mScreenBrightness=138`；`亮一点` 50→70%、`暗一点` 70→50%、`最亮` 255、`最暗` 20、`百分之三十` 91、`80` 208；空参数回报当前值。
- 回桌面 → `mCurrentFocus` 从酷我/小智变成 `com.ss.squarehome2/.MainActivity`。
- 退出 → 日志 `Ldyb5ClientService onDestroy` / `ws closed: service-destroy`、进程消失，再 `am startservice` 可正常拉起。
- v0.3.50 修过一个解析 bug：「百分之三十」的「百」被当成 100 算成 130% → 钳到 100%（v0.3.51 已先剥离「百分之」前缀）。

### 限制

- 无 root：系统设置写不进去，只剩 WakeLock 兜底；亮度调节和「恢复原设置」会提示需要 Root。常亮是**全局系统设置**，退出小智后仍生效，需明确说「关闭屏幕常亮」。
- 若用户在系统设置里手工改过息屏时间，`stay_off` 会按小智记录的旧值恢复（覆盖手工改动）。
- `self_screen_lock` / `self_screen_unlock`（锁屏、点亮）仍是原来的工具，不要和常亮混淆。

## 十一、TTS 说话卡顿排查与修复 + KWS 灵敏度设置（v0.3.52）

### 取证（用户反馈「小智说话有时候会卡顿一下」）

- 设备本地日志 `files/ldyb5app.log(.old)`（11-06 17:33~18:20，48 句）：`silenceMs>0` 有 **47 句**，中位 240ms、最大 600ms；但 `maxGapMs` 中位只有 **175ms** / p90 367ms / 最大 526ms —— 卡顿量与帧到达抖动对不上。
- `dumpsys cpuinfo`：小智进程常驻 **134% CPU**（116% user + 17% kernel），4 核 A7、load average ≈10。
- 线程级 `/proc/<pid>/task/*/stat` 采样（4 秒增量）：`L5MicReader` 254 jiffies、`mic-acquire` 212（后者是四麦 HAL 原生 pthread，继承创建者线程名，见 `KwsEngine` 注释），合计 ≈120% CPU；`R1TtsPlayer` 空闲只有 1 jiffy。
- **根因**：`AudioCapture` 把 `L5MicReader` 设成 `Thread.MAX_PRIORITY`（nice -8），而 TTS 播放线程只是 NORM（nice 0）。CPU 饱和时播放线程被采集/HAL 线程压着，`AudioTrack.write()` 偶发推迟 → 512ms 硬件缓冲见底 → 听感「卡顿一下」。

### 修复（`TtsPlayer.java`）

1. 播放线程 `Process.setThreadPriority(THREAD_PRIORITY_URGENT_AUDIO)` + `Thread.MAX_PRIORITY`。实测 nice：`R1TtsPlayer -19` > `AudioTrack -16` > `L5MicReader -8` > HAL 线程 `0`。**只改调度优先级，不动任何时序/音频链路逻辑。**
2. AudioTrack 缓冲 `16384B(512ms)` → `32768B(1s)`，吃掉调度抖动；`abort()` 的 flush 反而清得更干净。起播延迟不变。
3. 统计口径修正：`silenceMs` 拆成 `midSilenceMs`（距最后一帧 <300ms 补的，真卡顿）与 `tailSilenceMs`（句尾等 `DRAIN_TIMEOUT_MS=600` 空窗补的数字静音，只是句子后的留白）。历史那 240~300ms 几乎全是 tail，不是句中卡顿；日志追加 `wm=` 当前水位。

### 可重复探针（静音、不出声、不必真的说话）

```bash
adb shell am startservice -n cn.workbuddy.ldyb5app/.Ldyb5ClientService \
  --es tts_sim 60 --es sim_jitter 200
adb shell logcat -d | grep -E "playback started|TTS drained"
```

`TtsPlayer.simulate()` 按 1.0x 实时节奏喂静音 PCM，走完整播放链路（起播水位→欠载→drained→hold-silence）。`sim_jitter` = 每 10 帧额外停 N ms，模拟供给抖动。

| 探针 | 水位 | 首字 waited | mid | tail | maxGap |
|---|---|---|---|---|---|
| 60 帧 1.0x | 400 | 366ms | **0** | 300 | 341 |
| 60 帧 +200ms | 400 | 366 | 1020 | 300 | 338 |
| 120 帧 +200ms | 400 | 367 | 2220 | 300 | 335 |
| 60 帧 1.0x | 600 | 546 | **0** | 120 | 341 |
| 60 帧 +200ms | 600 | 544 | 840 | 300 | 310 |

结论：真实 1.0x 供给下 **mid=0**；把水位 400→600 只让抖动 mid 降 18%，首字却多等 180ms，**默认水位保持 400**。`files/tsbuf<N>`（100..2000）仍可调，若仍偶发卡顿可放 `tsbuf600`，代价是首字延迟。模拟「供给慢于实时」时任何有限缓冲都会补静音，属物理限制。

### 设置页「唤醒灵敏度」

- 「语音」区新增 5 档滑块 + 「保存灵敏度并重启小智」。档位同时调 `KwsEngine.threshold` 与 `score`（两者协同，见 `KwsEngine.score` 注释的离线复算）：

| 档 | 名称 | threshold | score |
|---|---|---|---|
| 0 | 迟钝（抗误唤醒） | 0.25 | 2.0 |
| 1 | 偏低 | 0.15 | 4.0 |
| 2 | **标准（默认）** | 0.05 | 6.0 |
| 3 | 灵敏 | 0.03 | 8.0 |
| 4 | 很灵敏（易误唤醒） | 0.02 | 10.0 |

- 持久化 `AppSettings.kwsSensitivity`（SP `ldyb5app/kws_sens`）；`Ldyb5ClientService.buildPipeline()` **开头**调 `applyKwsSensitivity()`，位置在 `files/kwsthr<N>|kwsscore<N>` 解析之前，保证调试 flag 仍能覆盖 UI 设置。
- threshold/score 只在 `KwsEngine.init()` 构造 `KeywordSpotter` 时读取，所以保存后按钮自动 `stopService` + 延迟 1.2s `startService`，让引擎用新参数重建。实测档 0：`KwsEngine ready ... thr=0.25 score=2.0` → `kws wired to session: true (mic -> always-on)`；调回档 2 → `thr=0.05 score=6.0`。服务重启不影响 MCP 工具表（44 tools）与前台 Activity。

### 实测与现场（v0.3.52，192.168.2.16）

- `0.3.52-ldyb5`（versionCode 56，186 类）；启动日志 `TtsPlayer started ... buf=32768 prio=URGENT_AUDIO`；DEBUG_WAKE → `ws open` / `mcp tools/list -> 44 tools`；`self_device_status` 正常。
- 设备已恢复：灵敏度「标准」、水位 400、无 `tsbuf` flag、息屏 300s、stayon=0、亮度 255、MyTV 关闭（10591 不通）、前台 `ScreenUI`。
- 限制：四麦 HAL + `L5MicReader` 常驻 ~120% CPU 是功能固有开销，未改动；卡顿靠调度优先级 + 更大缓冲解决。更灵敏档可能增加误唤醒，超出离线复算范围，建议从「标准」逐档试。

## 十二、服务重启完成提示（v0.3.53 / v0.3.54）

「保存灵敏度并重启小智」原先只弹「正在重启小智…」，之后没有任何完成反馈。v0.3.53 补上**真实完成事件**，不是盲等固定延迟：

- `Ldyb5ClientService`：新增 `onRestartReady` 回调 + `restartNotifyPending` 一次性标志 + `notifyRestartReady()`。触发点：`buildPipeline()` 末尾的非 KWS 分支、`startKwsAsync()` 的引擎 init 完成回调（新 `KeywordSpotter` 挂到 session 之后）、20s native 卡死超时兜底。开机自启 / 外部拉起不会误弹。
- `SettingsUI`：`armRestartReadyNotice(msg)` 挂回调，完成后弹长 Toast；25s 兜底弹「重启超时」；`onDestroy` / 自动重启失败时清回调防泄漏。
- **重启范围**：只 `stopService` + 1.2s 后 `startService`，同进程、PID 不变、Activity 不重建；只有「完全退出」才 `finishAffinity + killProcess`。

v0.3.54：把「保存唤醒词」接到同一套机制 —— 以前只提示「重启服务后生效」要用户自己重启，现在自动重启并弹「小智服务已重启完成，唤醒词「XXX」已生效」；`armRestartReadyNotice` 参数化完成文案，灵敏度传自己的文案。

| 版本 | versionCode | 产物 | 状态 |
|---|---|---|---|
| 0.3.53-ldyb5 | 57 | `ldyb5-client-v0.3.53-ldyb5.apk` | 已刷机，用户确认提示出现 |
| 0.3.54-ldyb5 | 58 | `ldyb5-client-v0.3.54-ldyb5.apk` | 已刷机，用户确认提示出现（189 类） |

实测现场：保存后服务 `onCreate v0.3.54-ldyb5` → `KwsEngine ready ... thr=0.05 score=6.0`，SP `kws_sens=2`、`wake_word=小智小智`。

坑：用 `input swipe` 滚设置页时，起点若落在 SeekBar 上会被当成拖动滑块、改掉灵敏度档位（本次把「标准」拖成「偏低」，已点回并保存）；`uiautomator dump` 抓不到 TYPE_TOAST 窗口文本，Toast 需目视 / 截图确认。

## 十三、句中卡顿取证修正（v0.3.55，纯诊断、零时序改动）

用户把卡顿定位到「**嘉兴**」两个字（「明天嘉兴是多云转中雨…」第 3~4 字，约起播后 0.4~0.8s），推翻了此前「`mid=0` 所以播放没断」的判断。

**统计口径漏洞**：`TtsPlayer.loop()` 原来在补静音当场用「距最后一帧 <300ms」判 mid，否则 tail。天气那句 `maxGapMs=503ms > wm=400`，任何发生在这个间隙里的补静音 `now-lastPushTime` 都 >300ms，全被错判成 tail，于是 `mid=0 tail=420` 看起来像「只有句尾留白」。同水位下其它 24~145 帧的句子 `silenceMs` 都是 240~300，唯独这句 420（多 120ms ≈ 2 次补静音）。

**A/B 实测（2026-11-06 19:20~19:23，用 `tts_sim` 探针复现供给间隙）**：

| 场景 | wm | 起播 | silenceMs | mid | tail |
|---|---|---|---|---|---|
| 100 帧 / 每 10 帧 503ms 间隙 | 400 | 366ms | 4260 | 3060 | 1200 |
| 同上 | 500 | 482ms | 4080 | 2400 | 1680 |
| 19 帧 / 开局单次 ~360ms 间隙（贴近「嘉兴」） | 400 | 362ms | 600 | 180 | 420 |
| 同上 | 500 | 483ms | 480 | 180 | 300 |

结论：**抬水位对单次开局间隙无效**（mid 都是 180，只少补句尾留白，首字还 +121ms）；只在反复抖动时略有帮助。因此 `tsbuf500` 不保留，现场恢复默认 wm=400、无 flag。另发现 `startWatermarkMs` 是静态字段，同进程 `stopService`/`startService` 不会重置 —— 撤 flag 必须用显式 `tsbuf400` 或重启进程才能真正回默认。

**v0.3.55 改动**（只动统计与日志，播放时序一行未改）：
- mid/tail 改为**延迟归类**：补的静音先挂 `pendingSilenceMs`，之后又来真帧 → `mid`（句中）；直到 drained 都没新帧 → `tail`（句尾）。判据与间隙长度无关，不再漏报。
- `stats()` 新增 `gaps=[距起播ms:间隔ms]`（帧到达间隔 >250ms，最多 8 条）与 `fills=[距起播ms:距末帧ms]`（补静音事件，最多 8 条）。下次用户说「卡在 XX 两个字」，日志能直接把间隙对到句子的时间位置。
- `resetStats()` 一并清理新字段。

| 版本 | versionCode | 产物 | 状态 |
|---|---|---|---|
| 0.3.55-ldyb5 | 59 | `ldyb5-client-v0.3.55-ldyb5.apk` | 已刷机（189 类），探针自测通过 |

刷机后用 `tts_sim 19 --es sim_jitter 300` 自测，日志已带新字段：

```
tts play summary (frames=19 silenceMs=600 mid=60 tail=540 maxGapMs=360 wm=400
  gaps=[616:360,1243:322]
  fills=[600:344,1244:202,1244:202,1260:218,1585:543,...])
```

`gaps=[616:360]` = 起播后 616ms 出现 360ms 帧间隙（正是注入的抖动），证明能把卡顿对到句子时间位置。旧判据同一场景给出 `mid=180 tail=420`，新延迟归类给出 `mid=60 tail=540`。

后续方向（等抓到带 `gaps=` 的**真实**天气问答日志再动时序）：起播后前 1s 提高保留量 / 批量帧一次性灌入硬件缓冲，避免全局抬水位拖慢首字。

## 十四、v0.3.56：完全不缓冲实验（用户要求「试试完全不缓冲」）

定义：软件起播水位 `startWatermarkMs = 0` —— 第一帧到达立即写 AudioTrack，不做任何预攒。**AudioTrack 自身 1s 硬件缓冲是系统层、无法归零**；句尾 4s 数字静音续播是防回声自环所需，保持不变。所以「零缓冲」只针对软件起播水位。

改动（纯参数 + 一处边界修正 + 日志，播放策略未变）：
- `Ldyb5ClientService.java`：`tsbuf` flag 下限 100 → 0，`files/tsbuf0` 现在生效。
- `TtsPlayer.java`：`loop()` 第一段加 `queue.isEmpty()` 守卫。wm=0 时 `bufferedMs()` 恒 ≥0，不加守卫会让**空队列**也 `playing=true`，紧接着 poll 到 null 被误判 drained、统计被切碎；加后语义是「第一帧到达即起播」，wm>0 行为不变。
- `TtsPlayer.java`：新增 `maxGapAtMs`（最大帧间隙距起播时刻）。`gaps=` 只留最早 8 条，长回复里最大的间隙常被挤掉，这个字段保证能对到字。
- 版本号 60 / `0.3.56-ldyb5`，产物 `ldyb5-client-v0.3.56-ldyb5.apk`（189 类）已刷机。

**同一版本 A/B 探针**（`tts_sim`，纯数字静音、不出声）：

| 场景 | wm | 首字 `tts-first-frame->play-start` | silenceMs | mid | tail |
|---|---|---|---|---|---|
| 100 帧 / 每 10 帧 503ms 抖动 | 400 | 363ms | 4260 | 3780 | 480 |
| 同上 | 0 | **0ms** | 4620 | **4140** | 480 |
| 19 帧 / 开局单次 ~360ms 间隙（贴近「嘉兴」） | 400 | 365ms | 600 | 60 | 540 |
| 同上 | 0 | **0ms** | 960 | **420** | 540 |

结论：**首字从 ~364ms 降到 0**，但句中补静音明显变多 —— 单次开局间隙 `mid` 60→420（7 倍），持续抖动 3780→4140。wm=0 的 `fills=[3:3,60:60,720:113,780:173,840:233,901:294,960:353,...]` 显示**起播后 3ms 就开始补静音、之后几乎每 60ms 一次**：轨内余量长期贴在 `MIN_RESERVE_MS=60`，队列一空就补 60ms，等于把每个帧间隔都塞进一段静音，音频被拉长、听感会持续「一字一顿」。零缓冲换取的是首字零延迟，代价是整句都在断续，不是消除卡顿。

恢复默认：`rm files/tsbuf0` 后**必须**显式放 `files/tsbuf400` 并重启服务（或杀进程重启）——`startWatermarkMs` 是静态字段，仅删 flag 重启服务不会复位到 400。

### 14.1 wm=550 实验（用户「试试 550ms」，19:41~19:43）

同一 v0.3.56、同组探针，三档汇总：

| 场景 | wm | 首字 | silenceMs | mid | tail |
|---|---|---|---|---|---|
| 100 帧 / 每 10 帧 503ms 抖动 | 0 | 0ms | 4620 | 4140 | 480 |
| 同上 | 400 | 363ms | 4260 | 3780 | 480 |
| 同上 | **550** | **543ms** | 4080 | **3600** | 480 |
| 19 帧 / 开局单次 ~360ms 间隙 | 0 | 0ms | 960 | 420 | 540 |
| 同上 | 400 | 365ms | 600 | 60 | 540 |
| 同上 | **550** | **542ms** | 420 | **0** | 420 |

- **单次间隙型微顿被消掉**：19 帧场景 `mid` 60 → **0**，`fills` 全落在句尾 drain 段（tail），正是「嘉兴」/「好」字那类一次迟到 500ms 的情形。稳态余量≈水位，550 > 536 能盖住。
- **首字代价 +178~180ms**（365 → 542ms）；持续抖动场景收益有限（mid 3780→3600，只 -180），因为每 10 帧一次 503ms 间隙会反复耗光水位。
- ⚠️ **勘误**：第十三节曾用旧判据（补静音当场按「距末帧 <300ms」分 mid/tail）得出「抬水位对单次开局间隙无效（mid 都是 180）」。v0.3.55 改成延迟归类后重测，旧判据把间隙里的补静音误判成 tail 才显示 mid 不变；新口径下 400→550 是 **60→0**，抬水位对单次间隙确实有效。第十三节表格数据保留作历史记录，结论以本节为准。
- 操作坑：`su -c 'rm -f tsbuf0; touch tsbuf550'` 里的 `touch` 会 `Permission denied`（同串多命令提权不稳），要单独 `su -c 'touch ...'`；`echo > file` 的重定向不走 root，也别用。删旧 flag 后若没建上新 flag，`wm` 会**保持上一次的静态值 0**（不会回默认 400）。
- 用户实听反馈「卡顿似乎没有了」：19:46~19:48 真实日志每句 `mid=0`、`wm=550`，`fills` 全在句尾 drain 段，60 秒故事里那次「好」字后的 60ms 微顿未再出现。首字真实值 371~434ms（比探针的 542ms 低，服务端开局会批量推帧）。

### 14.2 wm=600（用户「缓冲调到600ms」，20:05）

| 场景 | wm | 首字 | silenceMs | mid | tail |
|---|---|---|---|---|---|
| 19 帧 / 开局单次 ~360ms 间隙 | 550 | 542ms | 420 | 0 | 420 |
| 同上 | **600** | **544ms** | 420 | **0** | 420 |
| 100 帧 / 每 10 帧 503ms 抖动 | 550 | 543ms | 4080 | 3600 | 480 |
| 同上 | **600** | **545ms** | **3900** | 3600 | 300 |

600 相对 550：单次间隙场景完全一样（mid=0、首字差 2ms），持续抖动少补 180ms 静音。**首字没有明显额外代价**（服务端开局批量推帧，实测 542→544ms）。当前设备保持 `files/tsbuf600` / wm=600。

## 十五、v0.3.57：亮度调节加固（用户报「亮度调节失效」）

现象与取证：
- 用户 19:47~19:50 反复「最亮 / 最暗 / 80%」，工具每次都返回成功（日志 `mcp tool self_screen_brightness -> ...`），但屏幕看不出变化；用户补充「**调到最暗后出现调不了亮度**」「**小智退出后之前设的亮度调节就起效了**」「当时屏幕是亮的」。
- 排除：MCP 调用与参数正常；`screen_brightness_mode=0`；无窗口级覆盖（`mScreenBrightnessOverrideFromWindowManager=-1`、`mTemporaryScreenBrightnessSettingOverride=-1`）；`SCREEN_BRIGHT_WAKE_LOCK`（常亮锁）持有时调 30% 依然立刻生效（settings/mBrightness/节点全 91）；亮屏时 `settings put` → `mBrightness` → `/sys/class/leds/lcd-backlight/brightness` 链路完全正常。
- 根因判断：**调到最暗（系统值 20）后屏幕接近全黑并进入息屏**，第一次抓到的 `dumpsys` 正是 `policy=OFF / screenBrightness=20 / mScreenBrightness=0 / 背光节点=0`。息屏时写 settings 只改数据库、背光恒 0，工具却回报成功 → 假成功；直到退出小智、显示状态变化，系统才把之前写的值应用上。另外设备本来常在 255，「调到最大」是空操作，工具文案「已调到 100%」也会误导。

改动（`DeviceController.java`、`WakeScreenActivity.java`）：
- `writeBrightness()`：息屏时先 root `input keyevent 224` 点亮，点亮动作会把亮度拉到 255，因此**点亮后重写一次 settings**；随后调用 `writeBacklightAsync()`。
- `writeBacklightAsync(raw, repeats)`：后台线程直接把目标值写进背光节点（兼容 `/sys/class/backlight/*` 与 MTK `/sys/class/leds/lcd-backlight`，按 `max_brightness` 缩放），立即一次 + 每 600ms 补写，共 3 次 —— 抵消唤醒点亮 / 窗口变化把亮度拉回。
- `WakeScreenActivity.onCreate()`：点亮后 300ms 调 `DeviceController.reapplyBrightness()`，每次唤醒重新套用用户设定的亮度（2 次补写）。
- 反馈：目标值 == 当前值时改回「当前已经是 X%（系统值 N/255），没有变化，已经是最大亮度了」，不再假报「已调到」；息屏时注明「已点亮屏幕」。
- `status()` 新增「系统值 / 背光节点 / 屏幕亮灭」，以后能一眼分辨「写进数据库」还是「真的亮了」。
- 版本 61 / `0.3.57-ldyb5`（191 类），已刷机。

实测：`最暗 → 最亮` settings/mBrightness/节点 20→20→255→255 全程同步；`80%` → settings=208、节点=208；`status()` 输出「亮度 80%（系统值 208/255，背光节点 208），屏幕=亮，息屏超时 永不，常亮锁=持有」。息屏路径未强制复测（用户当前开着常亮，不主动打断）。

现场：`0.3.57-ldyb5`、`tsbuf600` / wm=600、亮度 80%（208）、屏幕常亮开启、前台 `ScreenUI`。

## 十六、实听验证：wm=600 定档 + 亮度链路复测通过（20:08~20:21）

用户反馈「似乎是不卡顿了」，拉 20:00~20:21 全量日志核对（v0.3.57 / wm=600）：

- **16 条真实播放全部 `mid=0`**，唯一两条 `mid>0` 是我跑的 `tts_sim` 探针（20:05:55 的 19 帧、20:06:12 的 100 帧），不是真人对话。
- 覆盖长回复：`frames=745`（约 45 秒故事）`mid=0 tail=60`、`frames=558`（约 33 秒）`mid=0 silenceMs=0`；v0.3.55 时同类 60 秒故事在 20.46s 处有一次 60ms 句中补静音（「好」字后），现在没有。
- 真实 `maxGapMs` 分布 338~342ms 为主，另有 **405 / 422 / 449 / 504ms** 的迟到批次；除探针外，这些都没有产生句中 `fills` —— 600ms 水位把它们全盖住了，这是比探针更直接的证据。
- 所有 `fills=` 都落在句尾 drain 段（如 `frames=745` 的 `fills=[44640:548]`），即句尾留白，不计卡顿。

**重要修正（关于「代价」）**：探针里 wm 400→600 首字 363→545ms（+180ms），那是匀速 60ms/帧喂数据的极端情况；**真实服务端开局批量推帧（每 ~340ms 一批 ≈ 360ms 音频）**，实测首字 `lat: tts-first-frame->play-start` 集中在 **282~432ms**（另有热路径 30 / 94ms，个别网络抖动 609 / 724ms），与 400ms 水位时期基本同量级。也就是说抬到 600 在真实场景几乎不增加开口延迟，之前「+180ms 代价」的说法只适用于探针，已在结论中更正。

亮度修复也由用户语音实测通过：20:15:07「最亮」→ 20:15:43「最暗」→ 20:15:55「最亮」，三次 MCP 调用全部成功（255 → 20 → 255），随后 `self_screen_lock` / `self_screen_unlock` 正常；20:21 复查 `settings=255`、`mBrightness=255`、背光节点 255、`mWakefulness=Awake`。这正是上一轮担心的「最暗之后调不回来」路径，v0.3.57 已闭环。

**当时定档**：`files/tsbuf600` / wm=600 为推荐值，flag 落在 app 私有目录，服务/进程重启都会重新扫描生效，不依赖 APK 版本。已在 v0.3.58 固化进代码，见第十七节。

## 十七、v0.3.58：把 600ms 固化为代码默认值

用户确认「改成默认600」。改动（纯默认值 + 注释，无播放时序变化）：

| 文件 | 改动 |
|---|---|
| `TtsPlayer.java` | `startWatermarkMs = 400` → **600**，注释补上 v0.3.55~v0.3.57 的逐帧取证结论与「探针 +180ms 不适用于真实批量推帧」的口径修正 |
| `Ldyb5ClientService.java` | `tsbuf<N>` flag 注释改为「默认 600，NAS 可用 180~250；同进程内删 flag 不复位静态字段，需显式 `tsbuf600` 回写或杀进程」 |
| `SessionController.java` | 两处「默认 400」注释改为 600，并说明唤醒应答音总长变为 660ms |
| `AndroidManifest.xml` | versionCode 62 / `0.3.58-ldyb5` |

**不会新增副作用**：`buildWakeAckPcm()` 总长是 `max(WAKE_ACK_MS=260, startWatermarkMs + 60)`，设备在 flag 实验态跑 wm=600 时唤醒「叮」就已是 660ms PCM（160ms 声音 + 500ms 静音补齐，静音只用于跨过播放水位、不拖慢听感）。固化只是把当前行为写进默认值。

验证：`ldyb5-client-v0.3.58-ldyb5.apk`（191 类）已刷机；**先删掉 `files/tsbuf600`**，安装 APK 触发全新进程（静态字段重新初始化），启动服务后跑短探针得到 `TTS sim fed frames=6 jitter=0ms wall=366ms wm=600` —— 证明 600 来自代码默认而非 flag。`files/` 目录现无任何 `tsbuf` / `ttshold` flag。

flag 覆盖机制保留：需要实验时放 `tsbuf0` / `tsbuf400` / `tsbuf180` 等（0..2000），同进程内删 flag 不会让静态字段自动回落，需显式放 `tsbuf600` 或杀进程重启。

刷机后现场已恢复：`0.3.58-ldyb5`、前台 `ScreenUI`、服务在跑、亮度 255（settings/mBrightness/背光节点一致）、`screen_off_timeout=2147483647`、`stay_on_while_plugged_in=7`、`ldyb5:StayOn` 常亮锁持有、屏幕 `Awake`、KWS 标准档、唤醒词「小智小智」。

## 十八、V1.0.1 正式版发布（双轨版本号 + 设置页 UI）

用户定版要求：正式版 `V1.0.1` 发布到 `F:\玩机\ldyb5\LDY-B5_XiaoZhi_Client_Release`，**内测版版本号保持 `0.` 开头**；设置页标题旁显示版本号、页底加项目地址。

双轨实现（避免正式版 versionCode 高于内测版导致降级覆盖失败）：

| 版本线 | versionName | versionCode | 构建命令 |
|---|---|---|---|
| 内测主线 | `0.3.59-ldyb5` | 63 | `bash build-win.sh v0.3.59-ldyb5` |
| 正式发布 | `V1.0.1` | **63（相同）** | `bash build-win.sh V1.0.1 V1.0.1` |

`build-win.sh` 增加可选第 2/3 参数（versionName / versionCode）：指定时复制一份 `build/wbuild/AndroidManifest.release.xml` 只替换版本号再交给 aapt2，**主线 `AndroidManifest.xml` 仍是 0.x**。两个 APK 同 versionCode，可以直接互相覆盖安装。已用 `aapt2 dump badging` 核验：`0.3.59-ldyb5` / `V1.0.1` 均为 versionCode 63。

`SettingsUI.java` 改动：顶栏把 `title` 从 `weight=1` 改为 `WRAP_CONTENT`，紧随其后加 `versionLabel()`（读 `PackageManager.getPackageInfo(...).versionName`，不写死常量），再用 spacer 把「返回」推到右侧；页底「退出小智」之后加可点击的项目地址 `https://github.com/shj4588/LDY-B5_XiaoZhi_Client`（`Intent.ACTION_VIEW`，无浏览器时 toast）。

实测（内测版刷机）：`uiautomator dump` 抓到 `text="⚙ 小智设置"` / `text="0.3.59-ldyb5"` / `text="返回"`，滚到底抓到 `text="项目地址：https://github.com/shj4588/LDY-B5_XiaoZhi_Client"`，截图确认排版无重叠。注意 `SettingsUI` 是非 exported Activity，`am start` 必须走 `su -c` 才能从 adb 打开。

## 附录 A：四麦拾音与降噪实现方法

面向用户的完整说明见 `../LDY-B5_XiaoZhi_Client_Release/README.md` 第二章，这里记技术要点与源码位置。

**分工**：物理 4 麦阵列 → 原厂云知声 Uni4mic HAL（系统 `/system/lib` 的 `libUni4micHalJNI.so`、`libUniMicArray.so`、`libuni4michal.so` 等；本机 ALSA 声卡 `mt-snd-card`，**DSP 芯片型号未核实**）做波束成形 / 降噪 / AGC / 回声抑制；Java 层**没有自研波束/DOA，也没有 WebRTC NS、Speex、RNNoise、NoiseSuppressor**。HAL 内部算法在 `.so` 内，未反编译。

> 勘误：`AK7755EN` 是**斐讯 R1** 拆机确认的 DSP，不能套用到本机；Java 日志里的 `"RK_tinyAlsa"` 是云知声 SDK 跨平台遗留字符串，本机并非 Rockchip 平台。详见 [设备考证_LDY-B5.md](../设备考证_LDY-B5.md) 第 1.3、6 节。

- `AudioCapture.java`：`SAMPLE_RATE=16000`、`CHANNELS=1`、`FRAME_SAMPLES=960`(60ms)、`FRAME_BYTES=1920`；`RAW_CHANNELS=2`（HAL 输出其实是 2 声道，不是 4），`downmix()` (1087-1107) 默认 `(L+R)>>1`；`files/hal_ch0` 只取 ch0。
- `minBufSize=4096` 固定、`bufBytes=16384`，刻意不调 `getMinBufferSize()`（mediaserver 死锁时同步 Binder 不返回）；读线程 `L5MicReader` 为 `MAX_PRIORITY`；`uplinkGain=16` 只是等比放大，不改 SNR；`preroll=500ms` 唤醒前音频补发。
- 三种音源（481-493 行）：默认 `AudioRecord(VOICE_COMMUNICATION)`（决定 HAL 是否接真实麦阵）、`files/src_uni4mic` 走 `Uni4micHalJNI.openAudioIn(2)` 直连原厂 HAL（保留算法）、`files/src_bridge` 走 TCP `127.0.0.1:5013` 从 player 进程注入的 Cap4mic 取流（SELinux `untrusted_app` 摸不到 `/dev/snd`，abstract LocalSocket 被拒故改 TCP）。
- 系统 `AcousticEchoCanceler` 默认关（`aecEnabled=false`，会把近端人声一起压掉）；服务端 AEC 由官方服务器跑，hello **不带** `features.aec`（`XiaoZhiWs.java:370-380`，带上官方服务器对 hello 静默）。
- 唤醒 `KwsEngine.java`：sherpa-onnx `KeywordSpotter` zipformer2 int8 / `FeatureConfig(16000,80)`，默认 `threshold=0.05` `score=6.0` `maxActivePaths=8` `numThreads=1`；词表 `assets/kws/keywords.txt`；设置页 5 档灵敏度；KWS 自带静音门控（省 CPU，非 AEC）；`WakeupBridge` 另接原厂 msgcenter `TYPE_WAKEUP`。
- **自研防自环链路**（`SessionController.java` / `TtsPlayer.java`）：TTS 期 `suppressUplink=true` 关上行；`holdSilenceMs=4000` 续写数字静音保持播放流活跃（HAL 只在活跃播放流时启用回声抑制）；`onTtsStop()` 装 echoGate 并等 `isDrained()` 才恢复上行（250~900ms 轮询 + 死锁兜底）；`echoRms=8000` / `echoClearFrames=8` / `echoGateHoldMs=1200` / `echoGateMaxMs=4000`；`wakeAckEchoDropMs=0`（旧 320ms 硬丢会剪掉连读指令首词）；不发 `listen/detect`；barge-in 默认关；KWS 打断时 `TtsPlayer.abort()` + `preroll` 2.04s 补发；TTS <2s 被打断判定自环熔断；桥模式丢 >1500ms 陈旧帧。
- 上行 `OpusCodec.java`：`libld5opus.so`，16k / 24kbps CBR / 60ms，WebSocket 发裸 opus 包零帧头。
- TTS 侧抗抖：`startWatermarkMs=600`（v0.3.58 固化）、AudioTrack 1s 硬件缓冲、`R1TtsPlayer` `THREAD_PRIORITY_URGENT_AUDIO`、逐帧 `gaps=/fills=/maxGapAtMs=` 埋点。

## 附录 B：全部可用 MCP 工具（63 个）

唯一注册点 `XiaoZhiWs.java:535-618` 的 `String[][] defs`，恰好 44 项；`inputSchema` 所有参数恒为 `{"type":"string"}`，枚举/范围只写在 description 文本里。`?` = 可选参数。完整 description 见发布 README 第三章。

| 分组 | 工具名 | 参数 |
|---|---|---|
| 本地电台（9） | `self_radio_play`(query)、`self_radio_pause`、`self_radio_resume`、`self_radio_stop`、`self_radio_next`、`self_radio_prev`、`self_radio_status`、`self_radio_list`、`self_radio_reload` | 见左 |
| 音量（1） | `self_volume` | `?pct` 0~100，留空=查询 |
| 酷我（17） | `self_kuwo_play`(query)、`self_kuwo_pause`、`self_kuwo_resume`、`self_kuwo_next`、`self_kuwo_prev`、`self_kuwo_status`、`self_kuwo_mute`、`self_kuwo_mode`(mode)、`self_kuwo_random`、`self_kuwo_favorites`(`?query`)、`self_kuwo_lrc`(query)、`self_kuwo_theme`(query)、`self_kuwo_favorite`、`self_kuwo_collect`(on)、`self_kuwo_exit`、`self_kuwo_quality`(level)、`self_kuwo_candidates` | `mode`=one/order/circle/random；`level`=0/1/2；`on`=true/false |
| 电视（9） | `self_tv_open`、`self_tv_close`、`self_tv_play`(query)、`self_tv_next`、`self_tv_prev`、`self_tv_random`、`self_tv_status`、`self_tv_list`(`?query`)、`self_tv_source`(query) | 台号按默认源顺序；`self_tv_source` 仅在用户明确要求换源时调用 |
| 屏幕/设备/程序（8） | `self_screen_lock`、`self_screen_unlock`、`self_screen_stay_on`、`self_screen_stay_off`、`self_screen_brightness`(`?query`)、`self_go_home`、`self_exit_app`、`self_device_status` | 亮度支持「亮一点」「百分之三十」「最亮/最暗」等口语 |

分发：`tools/call` 入口 `XiaoZhiWs.java:661`，`self_tv_*` 走 `ldyb5-tv` 线程、设备类 6 个走 `ldyb5-dev` 线程（异步，避免阻塞 WS 读线程），其余 29 个同步；结果统一 `sendToolResult()` → `sendMcpResult()` 经 `type:"mcp"` 回包。`DeviceController.TOOLS` / `TvController.handle()` 只是分发白名单，不注册工具。

## 附录 C：Root 权限作用范围

开关：设置页「其他 → Root 功能」，`AppSettings.KEY_ROOT_ON="root_on"`，`rootEnabled()` 默认 **true**；统一封装 `DeviceController.shell()` = `Runtime.exec(new String[]{"su","-c",cmd})`。

| 位置 | 命令 | 用途 |
|---|---|---|
| `XiaoZhiWs.lockScreen()` | `input keyevent 26` | 锁屏 |
| `DeviceController.writeSystem()` | `svc power stayon true`、`settings put global stay_on_while_plugged_in`、`settings put system screen_off_timeout` | 屏幕常亮（先试 Java API） |
| `DeviceController.writeBrightness()` | `settings put system screen_brightness(_mode)`、`input keyevent 224` | 亮度写入、息屏先点亮 |
| `DeviceController.writeBacklightAsync()` | `echo <v> > /sys/class/backlight/*/brightness`（兼容 `leds/lcd-backlight`，按 max 缩放，立即 + 每 600ms 共 3 次） | 直写背光抵消系统回拉 |
| `DeviceController.readBacklight()` | `cat .../brightness` | 状态回报读真实背光 |
| `KuwoController.randomPlayViaDb()` / `playFavoritesViaDb()` | `cat /data/data/cn.kuwo.kwmusiccar/databases/kwmusiccar.db` | 收藏 / 随机整单播放 |
| `TvController.postPlay()` | `am start -n com.github.mytv.android/...PlayerActivity` | 换台后重启播放器（与 UI 点击同一状态总线） |
| `TvController.tvAlive()` | `ps \| grep com.github.mytv.android` | 探活 |
| `TvController.startHttpService()` | `am startservice -n .../HttpServerService` | 补起 `exported=false` 的 HTTP 服务 |
| `TvController.forceStop()` | `am force-stop com.github.mytv.android` | 关电视 / 换源后强杀 |

`TvController` 的 `GET/POST http://127.0.0.1:10591/api/configs` 是纯本地 HTTP，不需要 root。开机自启（`BootReceiver` → `startService`）是普通广播，也不需要 root；Janus / SELinux 域只在注释里作为 player 进程 Cap4mic 注入的背景出现，不是本 APK 的 root 用途。

**关掉 Root 会失去**：锁屏、亮度调节、常亮的系统设置写入、背光节点补写/读数、酷我收藏整单播放、电视的播放器重启 / HTTP 服务补起 / 强杀（换台仍可 deeplink 降级）。

**关掉 Root 仍可用**：整条语音链路（采集 / HAL / KWS / opus / TTS / 回声闸门）、63 个工具的注册与分发、电台全部 9 个、音量、绝大多数酷我控制、点亮屏幕、回桌面、退出小智、状态查询、电视频道表读取与 deeplink 切台、开机自启、所有 UI 功能。

## 十九、V1.0.2 正式版发布（2026-11-29）

自本版起主线 `AndroidManifest.xml` 直接携带正式版版本号（`versionName=V1.0.2` / `versionCode=72`），构建正式版不再需要第 2 个参数覆盖：`bash build-win.sh V1.0.2` 即可；要打内测版用第 2 个参数覆盖 versionName。相对 V1.0.1（versionCode=63）的主要变化：

- **可换桌宠外观（RobotSkin）**：外观目录 `/sdcard/robot_skin/`，三种模式 —— PNG 部件拼装、GIF 整段（`"mode":"gif"`）、WebP 序列帧 zip 池（`"mode":"webpseq"`，每段一个 zip 内含 `%03d.webp`）。心情键 idle/speak/listen/think/happy/sad/drag/interact/music/book/radio 均可配单文件或随机池；`loopPasses` 控制每段循环遍数。懒解码防 ANR（冷启动不再同步解码全部段）。
- **灵动岛增强**：待机常驻、听人声才做聆听动作（人声取证窗口）、可拖动 + 点击互动、大小/透明度实时调节。
- **歌词面板**：双层窗口（显示层 NOT_TOUCHABLE + 1/4 宽居中热区层），16:9 等比。
- **真实播放判定**：ExoPlayer 暂停态（`doPause()` 只 `setPlayWhenReady(false)`，state 仍 READY）不再触发桌宠媒体动画；媒体让路父子开关联动。
- **TimeSpeech**：中文口语时间/时长解析（「三分二十秒」「一个半小时」「一半」「百分之N」），定点播放本地换算，不依赖云端 LLM 数字换算。
- **MediaServer**：MyXiaoZhi_MediaServer 接入层（播放历史 / 续播上报，设备身份与媒体服务器同源）。
- **设备 ID**：统一取 `/sys/class/net/wlan0/address`（真实 WiFi MAC，12 位大写 hex），Android 6+ 的 `WifiManager.getMacAddress()` 占位 `02:00:00:00:00:00` 一律过滤；兜底链 WifiManager→ANDROID_ID→持久化随机 12 位。
- **MCP 工具 44 → 63**：新增 `self_media_book_ep`（指定集数）、`self_media_book_online`、`self_media_search/seek/progress/lyric`、`self_media_local(_list)`、`self_tv_source`、`self_screen_stay_on/off`、`self_session_quit`（退下/小智下线，含 40 余种口语触发）等。
- **KWS**：新增 `keywords_empty.txt`（关闭唤醒词模式）。

## 二十、V1.0.2-R2 修订（2026-11-30）

`versionName=V1.0.2-R2` / `versionCode=73`，基线 manifest 已带此版本号，`bash build-win.sh V1.0.2-R2` 即可构建。相对 V1.0.2 的变化：

- **「媒体库」总开关**（`AppSettings.mediaLibOn`，设置页媒体服务器区块）：开启后 `tools/list` 声明全部 `self_media_*` 工具并在点歌类描述末尾追加禁令「★本机已启用自建媒体服务器…禁止调用云端内置 search_music/play_music」；关闭则 `tools/list` 不声明任何 `self_media_*`，`tools/call` 也拒绝。默认关，需手动开。
- **点歌描述增强**（参考 R1 客户端 `self.r1player.*` 的详尽写法）：`self_media_search` 加「点名直接调别先试探说找不到 / 指定歌手传歌手名连播 / 歌手+歌名整句原样传 / 电台走 kind=radio」。
- `MediaServer.searchSongs` 加耗时与结果日志（`searchSongs q=[..] OK n=xx ms`）。
