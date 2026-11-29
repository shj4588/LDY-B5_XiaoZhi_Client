# 第三方组件与来源声明（Third-Party Notices）

本仓库（LDY-B5 小智客户端，包名 `cn.workbuddy.ldyb5app`）**自己的代码**以
**PolyForm Noncommercial 1.0.0** 发布（全文见 [`LICENSE`](LICENSE)，仅限非商业用途）。
下面列的是它**用到的别人的东西**，以及**与本项目有渊源、但不含其代码**的项目。
分发 APK 或源码时请连同本文件一起带上 —— Apache-2.0 / JSON License / MIT 都要求保留声明。

---

## 一、打进 APK 的依赖库

APK 打包时这些库以 jar/aar 形式合入（D8 脱糖，无 native 组件除 sherpa-onnx 外）：

| 组件 | 来源 | 许可 | 用途 |
|---|---|---|---|
| **OkHttp / Okio** | [square/okhttp](https://github.com/square/okhttp) | **Apache-2.0** | HTTP / WebSocket 传输 |
| **Kotlin stdlib** | [JetBrains/kotlin](https://github.com/JetBrains/kotlin) | **Apache-2.0** | OkHttp 依赖 |
| **Guava + failureaccess** | [google/guava](https://github.com/google/guava) | **Apache-2.0** | 并发 / 集合工具 |
| **androidx.annotation** | Google / AOSP | **Apache-2.0** | 注解 |
| **Media3 / ExoPlayer** | [androidx media3](https://developer.android.com/media/media3) | **Apache-2.0** | 音乐、电台、有声书播放 |
| **sherpa-onnx** | [k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) | **Apache-2.0** | 本地 KWS 关键词唤醒 |
| **JSON-java** | [stleary/JSON-java](https://github.com/stleary/JSON-java) | **JSON License** | JSON 解析 |

> JSON License 附带「仅用于善（good）」条款，非 OSI 认证；与主许可的「非商业」立场一致。

---

## 二、协议参考（**不含其代码**）

本项目是**独立实现的客户端**：Java 单包工程，与上游没有代码继承关系。
只是遵循小智公开的 **WebSocket 文本 / 二进制帧格式与 JSON 字段**（`hello` / `listen` /
`tts` / `stt` / `mcp` / OTA 配网等）—— 这类协议事实本身不受版权保护，任何客户端都可以实现。

### 2.1 小智原项目 `78/xiaozhi-esp32` —— MIT

- 设备身份、OTA 激活、音频上行（Opus / CELC c2 帧）与 MCP 工具调用均按其公开协议实现；
- **本项目不含该项目的任何源码片段**；若你 fork 本项目后又拷贝了上游代码，
  那些片段仍归原作者、按 MIT 使用，须保留其版权与许可声明；
- 上游是真开源（MIT），商用合法 —— 想商业落地的请直接用上游，本项目不做商业授权。

> ⚠️ 本项目「非商业」是作者自己的选择，与 `78/xiaozhi-esp32`、xiaozhi.me 及 Espressif 无关；
> **不要暗示**本项目获得原作者或厂商的官方认证。本项目与「和家小荷 / 携住」原厂亦无任何关联。

上游 MIT 全文（原文照录）：

```
MIT License

Copyright (c) 2025 Shenzhen Xinzhi Future Technology Co., Ltd.
Copyright (c) 2025 Project Contributors

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

### 2.2 自建服务端 `xinnan-tech/xiaozhi-esp32-server` —— MIT

本客户端按同一协议兼容该社区服务端（含其 MCP 接入 `xinnan-tech/mcp-endpoint-server`，MIT），
两者是**独立程序、各按自身许可**：服务端部署在你自己的机器上，其许可与使用义务归服务端项目，
本声明不覆盖也不改变它们。

---

## 三、运行环境说明

- 本客户端**不包含** LDY-B5 原厂（中国移动「和家小荷」/ 携住）的任何代码、固件或资源文件；
  它是普通 APK，安装于设备自身的存储之上，使用系统公开 API 与原厂四麦音频通路。
- 示例桌宠素材（见发布包）另有各自授权：大肥鱼（dsh-pet）CC BY-NC-SA 4.0、
  香企鹅（oc-claw）、AI 桌宠（aboutme-pets）按其原始项目声明，均不含商业授权。
