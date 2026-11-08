# talkshow-sidecar：双人脱口秀 PC 弹幕桥

把抖音直播间的弹幕/点赞/礼物/关注/进场事件从 PC 推给手机 app（路线 B，
docs/talkshow-feasibility.md §6.3）。PC 上跑完整依赖的
[live-room-watcher](https://github.com/scx567888/live-room-watcher)
（Playwright 在桌面 JVM 原生可用——这正是路线 B 存在的理由：该库字节码 Java 25 +
Playwright/GraalVM 全家桶进不了 Android）。

## 前置条件

- JDK 21+ 与 Android 侧同仓库的 gradlew（首次构建自动下载 JDK 25 工具链到
  `~/.gradle/jdks/`——live-room-watcher 0.5.x 字节码 major 69，JDK 21 跑不了）
- 接真实直播间前装一次 Playwright 浏览器：

```bash
./gradlew -p tools/talkshow-sidecar playwrightInstall
```

## 运行

```bash
# 推荐：run 任务自动用对 JDK
./gradlew -p tools/talkshow-sidecar run --args="--room https://live.douyin.com/xxxx"

# 联调模拟弹幕（无需直播间/cookie/浏览器）
./gradlew -p tools/talkshow-sidecar run --args="--mock"

# 打独立包（~236MB，含 playwright 驱动与 graal 运行时）
./gradlew -p tools/talkshow-sidecar distZip
# 解压后需 JAVA_HOME 指向 JDK 25+ 再跑 bin/talkshow-sidecar
```

参数：`--room <直播间URL>`（douyin 模式）/ `--mock` / `--port`（默认 19046）/
`--interval <秒>`（mock 间隔，默认 4）。

douyin 模式会**弹出一个 Chromium 窗口**（watcher 0.5.2 内部用它抓 webcast WS 地址
与 cookie），运行期间别关。⚠ 账号风控：Hack 路线请用小号；上游声明仅供学习。

## 手机侧连接

设置面板「直播间」Tab：mode 选 `sidecar`，地址二选一：

1. **推荐：USB 隧道**（免防火墙、断网无线也能用）
   ```bash
   adb reverse tcp:19046 tcp:19046
   ```
   地址填 `ws://127.0.0.1:19046`（app 的 network_security_config 已放行回环）。
2. **局域网直连**：地址填 `ws://<PC局域网IP>:19046`，同时 PC 防火墙放行该端口，
   并把 PC 的 IP 加进 `app/src/main/res/xml/network_security_config.xml` 的
   `domain-config`（Android 默认禁明文，回环之外的 ws:// 会被拦截）。

## 事件协议（与 app DanmakuCodec.parseEvent 一致）

WS 文本帧，一行一个 JSON，多余字段忽略、坏行跳过：

| 事件 | JSON |
| --- | --- |
| 弹幕 | `{"type":"chat","user":"昵称","text":"内容"}` |
| 点赞 | `{"type":"like","user":"昵称","count":N}` |
| 礼物 | `{"type":"gift","user":"昵称","gift":"礼物名","count":N}` |
| 关注 | `{"type":"follow","user":"昵称"}` |
| 进场 | `{"type":"enter","user":"昵称"}` |

断线重连在 app 侧自理（1s→30s 指数退避），本端零状态、广播给全部连接。
2026-11-06 已真机 E2E 验证：mock 模式 → adb reverse → 弹幕/礼物/关注全链消费、
礼物答谢 + 才艺表演 + confetti VFX 正常。
