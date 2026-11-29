# R1 小智客户端 —— 架构设计（Plan A 定案版）

> **历史文档标注（2026-11-06）**：本文是早期「斐讯 R1 / `cn.workbuddy.r1client`」项目的架构定案（RK3229 / Android 5.1.1 / API 22 / 512 MB / 无屏），**不是当前 LDY-B5 工程的设计文档**。当前工程为 `cn.workbuddy.ldyb5app`，设备是 MT8167 / Android 8.1.0 / 7 英寸带屏 / ≈1 GB RAM。保留作技术资料；当前实现与版本记录见 `README.md`，设备考证见 [设备考证_LDY-B5.md](../设备考证_LDY-B5.md)。

## 已实测确认的前提

| 项 | 实测结果 | 出处 |
|---|---|---|
| 麦克风并发 | ✅ 可用（原厂引擎运行时 rms 11~215 正常） | probe 1479 条 MIC 日志 |
| msgcenter 总线 | ✅ 无 root 可挂（8 种 type 全部 REGISTERED） | probe REGISTERED 行 |
| 唤醒事件上总线 | ❌ **证伪**（4096 全是灯效，无唤醒事件） | probe 总线流量统计 |
| CPU 架构 | ARMv7 32bit (armeabi-v7a)，4×A7@1.2G | 设备信息 |
| 内存 | 489.7MB total / 247.8MB avail | probe 环境 |
| Android | 5.1.1 API 22 | 设备信息 |
| KWS 模型 | sherpa-onnx 流式 zipformer，已从官方 APK 提取 | assets/kws/ |

## 架构

```
┌─────────────────────────────────────────────────────┐
│ R1Client (cn.workbuddy.r1client, armeabi-v7a)       │
│                                                     │
│  ┌──────────────┐   16k PCM 60ms 帧   ┌──────────┐  │
│  │ AudioCapture │──────────────────▶│  KwsEngine│  │
│  │ AudioRecord  │                    │ sherpa-  │  │
│  │ 16k/16bit/1ch│                    │ onnx     │  │
│  └──────┬───────┘                    └────┬─────┘  │
│         │                                 │ 唤醒    │
│         │ 环形预缓冲 500ms                 ▼        │
│         │                          ┌────────────┐  │
│         └─────────────────────────▶│ SessionCtl │  │
│                                    │ 状态机     │  │
│                                    └─────┬──────┘  │
│                                          │         │
│  ┌──────────┐  opus 60ms    ┌───────────▼───────┐  │
│  │TtsPlayer │◀──────────────│  XiaoZhiWs       │  │
│  │AudioTrack│   opus 解码   │  WebSocket 客户端 │  │
│  └──────────┘               └───────────────────┘  │
└─────────────────────────────────────────────────────┘
                    │ wss://api.tenclass.net/xiaozhi/v1/
                    ▼
              官方 xiaozhi 服务器
```

## 连接策略：按需连接（关键决策）

**背景**：C3 实战已证实官方服务器会踢空闲 WS（70s listening-idle prompt + 80s session-close）。

```
IDLE（无连接）──[KWS 唤醒]──▶ CONNECTING ──[hello]──▶ LISTENING
  ▲                                                      │
  │                                              [VAD 检出人声]
  │                                                      ▼
  │                                                  SPEAKING
  │                                                      │
  │◀─────────[TTS stop + 10s 静默]──── 主动 close ────────┘
```

- 空闲零连接 → 官方服务器**无机会踢出**
- 每次唤醒走完整「连接→会话→主动断」闭环
- 与 S2 official 固件实测行为一致（TTS-end ~10s 回收）
- 代价：首字延迟 +200~400ms（握手），可接受

**进阶备选**（跑通后再评估）：空闲保持连接 + 应用层 ping 保活（每 30s），绕开「无音频流超时」判定。

## 协议要点（对齐官方 + C3 实战结论）

**① 上行**（设备→服务器）
- 握手：
  ```json
  {"type":"hello","version":1,"transport":"websocket",
   "audio_params":{"format":"opus","sample_rate":16000,"channels":1,"frame_duration":60}}
  ```
- 音频：**二进制帧，裸 Opus 包，无自定义头**
  - ⚠️ C3 的 ASR 单字 bug 根因就是 `[0x01,0x01]` 头污染 vs 对端裸 opus 期望不匹配，R1 版直接发裸包
- 结束：`{"type":"listen","state":"stop"}`

**② 下行**（服务器→设备）
- `{"type":"tts","state":"start"}` → 二进制 opus 流 → `{"type":"tts","state":"stop"}`
- `{"type":"stt","text":"..."}`、`{"type":"llm","emotion":"..."}`

**③ 鉴权**：官方服务器要求 `Authorization: Bearer <token>`，token 经 OTA 激活下发
- OTA：`https://api.tenclass.net/xiaozhi/ota/`
- ⚠️ 这是**唯一预判需要调试的点**，复用 C3 固件已验证的凭据链路

## 关键实现决策（吸取 C3 教训）

| 决策 | 理由 |
|---|---|
| 裸 Opus 上行，零帧头 | C3 ASR 单字 bug 根因 |
| jitter buffer 先 push 再判可播 | C3 死锁根因：`dlAvail()>=6600` 判在 `fifoPush` 之前 |
| 16k/60ms/opus（不降级 CELT） | R1 是 4 核 A7，非单核瓶颈；官方默认帧长兼容性最好 |
| KWS 与上行共用同一 AudioRecord | 实测并发可用，单路避免 HAL 二次打开 |
| KWS 持续运行（不随会话暂停） | 支持 barge-in（TTS 播放中唤醒打断） |
| 环形预缓冲 500ms | 唤醒瞬间带上唤醒词前音频，避免吞字 |

## 唤醒词

`assets/kws/keywords.txt` 已含 4 种拼音变体，直接复用：
```
x iǎo zh ì x iǎo zh ì @小智小智
x iǎo zh x iǎo zh @小智小智
x iǎo z ì x iǎo z ì @小智小智
x iǎo z x iǎo z @小智小智
（另含「你好，小智」4 变体）
```

## 源文件清单

```
src/cn/workbuddy/r1client/
├─ R1ClientService.java   # 前台服务 + 组件装配
├─ AudioCapture.java      # AudioRecord 16k/16bit/mono + 环形预缓冲
├─ KwsEngine.java         # 官方 KeywordSpotter Java API 封装
├─ SessionController.java # 状态机
├─ XiaoZhiWs.java         # WebSocket 客户端（含按需连接）
├─ OpusCodec.java         # opus 编解码（JNI → libr1opus.so）
├─ TtsPlayer.java         # AudioTrack + jitter buffer
├─ OtaClient.java         # OTA 激活拿 Bearer token
└─ BootReceiver.java      # 开机自启
jni/r1opus.c              # opus JNI 胶水（静态链接 libopus.a）
build.sh                  # 构建脚本（aapt2 + d8，无 Gradle）
```

## 原生依赖（armeabi-v7a）—— 实测定案

| 库 | 大小 | 来源 | 依赖 |
|---|---|---|---|
| libsherpa-onnx-jni.so | 3.2MB | maven `com.bihe0832.android:lib-sherpa-onnx:8.6.10` (v7a) | libonnxruntime |
| libonnxruntime.so | 18.4MB | maven `com.bihe0832.android:lib-onnx:8.5.4` (v7a) | — |
| libr1opus.so | 313KB | **自编译**：opus 1.4 + NDK r21e 胶水（jni/r1opus.c） | 静态内联 opus |

> **实现路线变更记录**：原计划自写 sherpa-onnx JNI，实际发现同款安卓客户端
> （com.huihongcloud.xiaozhi）直接使用官方 `com.k2fsa.sherpa.onnx.KeywordSpotter` Java API。
> 因此改为复用官方 Java 类 + 官方预编译 v7a so，只在 opus 这一环自编 JNI。

Java 侧依赖（打进 dex）：`sherpa-onnx-classes.jar`（官方 Java 类）、
`kotlin-stdlib-1.9.22.jar`（sherpa 类是 Kotlin 编写的）、`okhttp-3.12.13.jar`、`okio-1.15.0.jar`。
编译期额外依赖：`org.json`（Android 系统自带，**不打包**）。


## 构建

```bash
bash /workspace/r1-client/build.sh
# 产物: /workspace/r1-client/r1-client-v1.0.0.apk (23.3MB)
```

关键构建约束（踩坑记录）：
- android.jar 是 **API16 stub**：`FLAG_IMMUTABLE`(API23) 用字面量 `0x04000000`，
  `startForegroundService`(API26) 直接改用 `startService`
- `OnlineStream.acceptWaveform` 官方签名是 **2 参** `(float[], int)`，不是 3 参
- d8 用 `--lib orgjson.jar`（只解析不打包）；校验 dex 内无 `JSONException` 字符串即为干净
- R1 是 **armeabi-v7a**，所有 so 必须是 32 位 ARM

## 部署

```
adb install -r r1-client.apk
adb shell am startservice cn.workbuddy.r1client/.R1ClientService
```

开机自启（BOOT_COMPLETED）+ 前台服务（避免被 ROM 杀）。
APK 用 debug.keystore 签名。

**首次激活（唯一预判需要调试的点）**：OTA 若返回 `activation.code`，
需到 https://xiaozhi.me 输入该码绑定设备；绑定后 token 缓存到 SharedPreferences，
后续启动直接复用。

### 验证命令

```
# 安装并启动
adb install -r /workspace/r1-client/r1-client-v1.0.0.apk
adb shell am startservice cn.workbuddy.r1client/.R1ClientService

# 看日志（全部）
adb logcat -s R1CLIENT:V AndroidRuntime:E

# 只看崩溃
adb logcat -d -b crash

# 只看 OTA 响应（排查 token）
adb logcat -s R1CLIENT:V | grep -iE "OTA|token"
```

## 配置汇总

| 项 | 值 |
|---|---|
| 唤醒词 | 小智小智 ✅ |
| WS 地址 | `wss://api.tenclass.net/xiaozhi/v1/` ✅ |
| OTA | `https://api.tenclass.net/xiaozhi/ota/` |
| 连接策略 | 按需连接（唤醒连、TTS end + 10s 断） |
| 上行格式 | opus 16kHz / 1ch / 60ms，裸包无帧头 |
| barge-in | 开启 |
