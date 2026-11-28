# 双人脱口秀直播间：可行性分析与落地计划

> 目标：豆包 + 大肥鱼两名虚拟主播在 `scene/talkshow.glb` 舞台上做脱口秀直播，
> 接入抖音直播间弹幕/点赞/礼物/关注事件，轮流发言、互相接话；礼物触发才艺表演；
> 每个主持人可独立配置 LLM / TTS / 人设上下文。录屏开播由用户自理，本方案不覆盖推流。

## 1. 结论与范围

- **可行，且大部分积木已存在**。辩论赛（`docs/debate-feasibility.md`）已经验证了
  「多虚拟人 + 每人独立 LLM/TTS 会话 + 轮次引擎 + 自动镜头导演」整条链路；本方案
  是把辩论的「固定赛程游标」换成「弹幕事件驱动 + 轮流令牌」，把九人削减为两人站立演出。
- **最大的不确定性只有一处**：`live-room-watcher`（cool.scx:live-room-watcher 0.5.3）
  是 JVM 库但其默认依赖链（Playwright 1.55.0、GraalVM polyglot-js）在 Android ART 上
  大概率跑不起来。方案给出「Android 直嵌（带依赖排除）为 P1 spike、PC sidecar 推事件
  为已设计好的兜底」双路线，用 `DanmakuSource` 接口隔离，任何一条通都不影响其余模块。
- 范围：`talkshow` 目录（app 层）+ `orchestrator/talkshow` 引擎（纯 JVM 可单测）+
  场景资产已就位（五件套已生成未提交）。不含：推流/录屏（用户自理）、大肥鱼正式模型
  （先由现有 VRM 代打）、爱心类 VFX（库中暂无，P2 可加贴图）。

## 2. 需求清单 → 方案映射

| 需求 | 方案 | 复用 |
| --- | --- | --- |
| 双人脱口秀舞台 | `TalkShowRig` 显式 `loadScene("scene/talkshow.glb")` + 按 anchors 站位 | 辩论 DebateRig 装配范式 |
| 轮流发言 | `TalkShowEngine` 单令牌轮次（A 主说 + B 接话为一轮，交替主导） | DebateEngine 单令牌/epoch 防迟到范式 |
| 两人互相听见 | 共享 transcript 窗口，生成 prompt 注入对方最近发言 | DebateAiSpeech `transcriptEntries.takeLast(8)` 先例 |
| 接弹幕讨论 | 弹幕池 + 聚合窗口 + 话题选择器（礼物>关注>弹幕簇>兜底话题池） | 新增；DanceRequestRouter 规则→白名单范式 |
| 回应点赞/关注 | 点赞合并计里程碑播报；关注即时插答谢轮 | 新增（薄层） |
| 礼物→才艺表演 | `gift_map.json` 礼物→(动画,VFX,台词模板) 映射 + 表演插幕 | activities.json/VFX presets/团播插幕范式 |
| 每人独立 LLM/TTS/上下文 | per-person `ChatConfig` + `talkshow_host_{a,b}_*` prefs 键 | DebateSpeech + StageChat 槽位 prefs 范式 |
| 镜头方案 | 默认双人同框；发言者特写但限时轮换；表演切全身机位 | `setGroupShotFitted` + DebateCameraDirector 仲裁范式 |
| 开关直播 | Activity 内设置面板（不进主界面全局设置） | MultiAvatarActivity 面板 + StageChat 键值模式 |
| 独立启动入口 | 抽屉菜单项 + Manifest 注册 | `MainActivity.kt:4564-4619`、`AndroidManifest.xml:64-70` |

## 3. 已核查的项目基础

### 3.1 场景资产（已就位，未提交）

`app/src/main/assets/scene/talkshow.glb`（1.2 MiB / 28,848 tris）五件套齐全，源包在
`assets/talkshow/`（含 Blender 源、预览图、验证报告，glTF Validator 0 错误）：

- SDK 平移 `[0,-1,-4]`，舞台面 SDK 世界 `Y=-1`；站位（SDK 坐标）：
  中央 `spawn(0,-1,-4.9)`、左 `left_performer(-1.45,-1,-4.45)`、右 `right_performer(1.45,-1,-4.45)`，
  全部 `yawDeg=0` 面向观众（+Z，相机侧）。
- 桌子（`FURN_TABLE_LEFT/RIGHT`）和麦克风（`PROP_MIC_LEFT/RIGHT`）是**场景内置节点**，
  不需要像辩论赛那样逐人挂手持麦配件（`DebateRig.attachMics` 环节可省）。
- 剖切组 `WALL_NORTH`（后景墙）+ `FLOOR` 常显。
- ⚠ 资产 README 明确：**尚未做 Android/Filament 真机渲染与虚拟人贴合验证**；多人模式
  不会自动使用新锚点——`TalkShowRig` 必须像 DebateRig 那样显式 `loadScene` + 显式
  `AvatarSpawn`（P0 第一项验收就是两人站上台、不穿桌）。

### 3.2 可直接复用的能力清单（file:line 为现状锚点）

| 能力 | 锚点 | 对本项目的意义 |
| --- | --- | --- |
| 轮次引擎范式（单令牌、epoch+turnId 防迟到回调、暂停恢复） | `avatar-orchestrator/.../debate/DebateEngine.kt`（963 行，纯 JVM） | TalkShowEngine 照此骨架写，单测零 Android 依赖 |
| 每参与者独立 LLM+TTS 会话 | `app/.../debate/DebateRig.kt:360-418`（ParticipantChat）、`DebateSpeech.kt:11-23` | 两人各自 voice/persona 已被辩论赛真机验证 |
| AI 台词生成 + 备用稿兜底 | `DebateAiSpeech.kt`（字数上限、`<think>`/标签清洗、超时回落） | TalkShowPrompt 直接改写 |
| 镜头仲裁（autoSpecProvider + 手动 lock/hold_ms + 签名去重） | `DebateCameraDirector.kt:21-109` | TalkShowCameraDirector 同构改写 |
| 拟合取景（单人=头胸特写；多人=视锥拟合同框，正前方俯角 8° 持续跟踪） | corelib `Stage.kt:1236-1312` `setGroupShotFitted` | 双人同框与单人特写各一行调用 |
| 全身机位 | `CameraShot` 枚举 `corelib/.../CameraShot.kt:14-72`（FULL_SHOT/GROUP_SHOT…） | 表演镜头 |
| 站姿 idle/说话手势切换 | `DebateRig.kt:343-350`（`setVrmaIdleAnimation` 说话时换 talk 剪辑） | 站立演出比辩论还简单（无坐站姿态链） |
| 字幕（SentenceStarted 事件驱动） | `DebateRig.kt:402-411` | 直播字幕直接沿用 |
| 抽屉入口 | `MainActivity.kt:4564-4619`（AppDrawerContent NavigationDrawerItem） | 加一项「脱口秀直播间」 |
| Intent 控制协议（adb 可驱动） | `DebateControlRouter.kt`（singleTop + onNewIntent 同一入口） | TalkShowControlRouter 同构 |
| 插幕不打断（enqueueAct） | `multiavatar/show/ShowDirector.kt:255` | 礼物表演插队的先例语义 |
| 动作/特效白名单运行时扫描 | `show/DanceShowController.kt:593`（scanAnimationWhitelist） | 「后续加卖萌 vrma 即生效」的机制基础 |
| 表情组合情绪 13 种 + `<emo:>` 行内标签 | `orchestrator/face/EmotionBlender.kt:44-150`；`speak()` 内标签生效 | 台词里带情绪标签，直播表现力 |

### 3.3 动作库盘点（礼物业可用素材）

`app/src/main/assets/animations/` 共 **347 个 vrma**：

- 舞蹈（`08_舞蹈与表演/` 82 个）：`The Popular K-Pop Dance`、`Doing The Shuffling Dance`、
  `Silly Dancing The Twist`、`Belly Dancing Variation Three`、`Hip Hop Dance Moonwalk`、
  `Doing The Chicken Dance` 等。
- 卖萌（`05_情绪表达/` 36 个）：`Being Bashful While Standing`（害羞）、
  `Standing Pout Gesture`（嘟嘴）、`Super Excited`、`Ecstatic Jumping With Both Legs And Arms`、
  `Happy Idle Variation 1`。
- 答谢/互动（`03_打招呼与礼仪/` 8 个 + `04_交流手势/` 37 个）：`Blowing A Kiss`（飞吻）、
  `Being Thankful While Standing`、`Waving`、`Quick Informal Bow`、`Giving Thumbs Up`。
- 注：无「比心」专门动画（activities.json 的「比心飞吻」用的就是 Blowing A Kiss）。

### 3.4 礼物答谢现成配方（零采购）

- VFX 12 种（`vfx/presets.json`）：`confetti`（彩带）、`petals`（花瓣）、`spark_burst`（星尘）、
  `lightstick_spark`（应援星光）、`stage_lights`、`spotlight`。⚠ 无爱心类，需贴图+新 preset（P2 可选）。
- 道具 50 个 glb（`accessories/accessory.json`）：礼物盒、花束、应援棒、气球、麦克风、仙女棒。
- activities.json 52 条活动里已有 `blow_kiss`、`lightstick_cheer`、`give_flowers`、
  `balloon_hold`、`clap_cheer` 等答谢向配方可作 gift_map 初始映射来源。

### 3.5 live-room-watcher 调研结论（2026-11-05 抓取）

- 坐标 `cool.scx:live-room-watcher:0.5.3`（Maven Central，jar，MIT + **「仅供学习不可商用」**）。
- **抖音(Hack) 能力全齐**：弹幕 onChat / 点赞 onLike（带次数）/ 礼物 onGift（名称+数量）/
  关注 onFollow / 进入 onUser / 原始流地址。TikTok/快手未实现。
- 用法：`DouYinHackLiveRoomWatcher` 链式注册回调 + `startWatch()`；需要
  **cookie + WebSocket 地址**两种输入，来源二选一：
  `DouYinHackWebSocketOptionsProvider.ofPlaywright(...)`（桌面）或 **`ofWebSocketURL(...)`**
  （手工提供，仓库自带 Chrome 插件从直播间页面复制）。
- **Android 直嵌风险点（依赖树）**：
  | 依赖 | Android 可用性 |
  | --- | --- |
  | `com.microsoft.playwright:1.55.0`（compile，未标 optional） | ❌ 桌面浏览器自动化，必须排除 |
  | `org.graalvm.polyglot` + `polyglot-js` | ❌ 大概率不可用（Truffle 在 ART 上未支持），须排除并验证 ofWebSocketURL 路径不触达 |
  | `dev.scx:scx-websocket-x:0.10.0` | ⚠ 未知——若基于 `java.net.http`（JDK11 API）Android 缺失；若是 OkHttp/自有 socket 则可行 |
  | `protobuf-java`、`jsoup`、`slf4j-api` | ✅ 常规可用 |
- 二次风险：Hack 逆向随抖音更新随时失效（作者自己声明）；cookie 连接存在**账号风控**
  可能，验收一律用小号。

## 4. 推荐架构与职责

沿四层架构，新增两块（与 debate 完全同构）：

```
avatar-orchestrator/src/main/java/com/neethu/orchestrator/talkshow/
  TalkShowModels.kt      DanmakuEvent/TurnKind/ShowState/TranscriptEntry（纯 JVM）
  TalkShowConfig.kt      DTO：两个主持人(model/voice/persona/context) + 直播参数 + 话题池 + 礼物映射
  TalkShowEngine.kt      轮次状态机（唯一事实源，仿 DebateEngine 约束，见 §5）
  TalkShowPrompt.kt      台词生成消息组装 + 清洗（仿 DebateAiSpeech）

app/src/main/java/com/neethu/aiavatar_sdk/talkshow/
  TalkShowActivity.kt    横屏 singleTop；Compose 覆盖层（字幕/弹幕横幅/控制栏/设置面板）
  TalkShowRig.kt         装配：场景+双 Avatar+每人 Chat+引擎两缝+镜头+弹幕源接线
  TalkShowCameraDirector.kt  镜头仲裁（同框/特写轮换/表演全身，见 §8）
  TalkShowControlRouter.kt   adb Intent 协议（load/start/stop/dm/gift/camera/settings）
  danmaku/
    DanmakuSource.kt     接口 + DanmakuEvent 定义（弹幕接入的唯一抽象，见 §6）
    MockDanmakuSource.kt assets/talkshow/danmaku_sim.json 回放 + adb 注入（单测/无网验收）
    WatcherDanmakuSource.kt  live-room-watcher 直嵌实现（P1 spike 产物）
    SidecarDanmakuSource.kt  PC sidecar WebSocket 客户端（兜底实现）
  TalkShowSettings.kt    talkshow_* prefs 键读写（仿 StageChat.kt:45-96 槽位模式）
  GiftPerformer.kt       礼物→表演插幕执行（动画+VFX+机位+串场词）

app/src/main/assets/talkshow/
  talkshow_default.json      默认配置（两主持人/话题池/gift_map 内联或引用）
  gift_map.json              礼物名→(动画/特效/台词模板) 映射，热加条目零代码
  danmaku_sim.json           模拟弹幕脚本（验收用）
```

职责红线（继承辩论赛纪律）：

- **引擎是唯一事实源**：谁在说话、下一个话题、是否插队，只有引擎说了算；LLM 只生产台词。
- **LLM 不碰镜头/走动**：ChatConfig `enableLlmCamera=false, enableLlmMove=false`
  （`DebateSpeech.kt:19-20` 同款，配置层禁用而非靠提示词自觉）。
- **镜头不发令牌**：TalkShowCameraDirector 只读引擎状态出图，与发言权完全解耦。
- corelib 零改动；aiadapter 零改动。

## 5. 轮次引擎设计（TalkShowEngine）

### 5.1 与辩论引擎的差异

辩论是「固定赛程游标」（开篇→攻辩→自由辩→总结，剧本先验可知）；脱口秀是
「事件驱动 + 轮流保底」，没有剧本终点。骨架约束全部沿用（单令牌 / epoch+turnId
防迟到 / 同步蹦床串行 / 播完回调才换人），替换的是**话题来源与轮次生成器**：

```
状态机：IDLE → LOADING → READY → RUNNING ⇄ PAUSED → STOPPED
RUNNING 主循环（无固定游标，事件驱动）：
  1. topic = TopicPicker.pick(弹幕池, 待处理事件队列, 话题池, transcript)
     优先级：PRIORITY_EVENT(大额礼物/关注) > 弹幕簇(聚合窗口内) > 普通弹幕(先进先出)
             > 话题池兜底(配置 json 预置,池空循环)
  2. speaker = 轮流令牌（与 lastSpeaker 交替；答谢轮由事件对象决定谁答谢，
     若答谢人==lastSpeaker 则另一位附和接话，保证画面不单调）
  3. leadTurn  ：主讲人针对 topic 生成台词（≤48 字）并播放
  4. reactTurn ：搭档接话（抬杠/补充/玩梗，prompt 明确禁止复述）并播放
     ——一「轮」= lead+react 两段，完成后令牌交替。轻话题可只 lead 无 react（配置阈值）。
  5. 回到 1。弹幕池空且话题池耗尽 → IDLE_CHAT（寒暄/催互动话术循环）
```

### 5.2 关键机制

- **弹幕节流**：Chat 事件进池不即时消费；拾取时按聚合窗口（默认 8s，可配）取一批，
  prompt 里呈现为「弹幕墙」（最多 6 条摘要 + 原文），主播可点名感谢（「谢谢 xx 的提问」）。
  点赞合并：窗口内 count 累加，跨过里程碑（配置，如 500/1000）才生成播报轮。
- **插队语义（P0 从简）**：大额礼物/关注标记为 PRIORITY_EVENT，当前 reactTurn 播完
  立即插入答谢轮，**不打断句中**。句中打断（`speak()` 分句特性）留 P2，风险是打断后
  话题线头断掉，收益存疑。
- **表演插幕**：礼物答谢轮分两段——先口播答谢（带礼物名/数量/台词模板），随后
  `GiftPerformer` 播才艺（一次性 vrma + VFX + 全身机位），播完回 idle 再继续常规轮。
  引擎侧对应新 `TurnKind.GIFT_PERFORM`，占用令牌直到 `vrmaFinished`。
- **台词安全网**：生成 `withTimeout(10s)`；超时/空文本/超长 → 备用短句池
  （寒暄类兜底稿）；清洗复用 `DebateAiSpeech.clean` 的 `<think>`/括号/Markdown 剥除。
- **长播稳定性**：transcript 只保留最近 16 条进 prompt（环形窗口）；
  `InMemoryConversationStore`（直播无历史包袱，重启即清）；轮次计数无上限，
  烤机 2h 验收内存（见 §13）。
- **双人互听**：leadTurn/reactTurn 的 prompt 都注入对方最近发言（transcript 窗口），
  接话人额外注入「对方刚说的话」高权重段落——这是「互相听得见」的全部实现，
  辩论赛九人互听已真机验证同构方案。

### 5.3 单测门禁（纯 JVM，无 Android 依赖）

`TalkShowEngineTest`：轮换交替性 / PRIORITY_EVENT 插队次序 / epoch 防迟到 /
聚合窗口节流 / 表演轮占用与 `vrmaFinished` 收尾 / 暂停恢复账目。
`TalkShowPromptTest`：互听注入 / 弹幕墙截断 / 清洗。
`GiftMapTest`：gift_map.json 解析 + 白名单校验（动画不存在时拒绝并记日志，不炸直播）。

## 6. 弹幕接入方案（唯一的高风险外部依赖）

### 6.1 抽象先行

```
sealed interface DanmakuEvent {
    data class Chat(val user: String, val text: String)
    data class Like(val user: String, val count: Int)
    data class Gift(val user: String, val gift: String, val count: Int)
    data class Follow(val user: String)
    data class Enter(val user: String)
}
interface DanmakuSource {
    val events: SharedFlow<DanmakuEvent>
    suspend fun start(options: TalkShowLiveOptions)   // 房间URL/cookie/WS地址/轮询参数
    fun stop()
}
```

引擎与 Rig 只认接口。三条实现按优先级落地：

### 6.2 路线 A（已判死，2026-11-06 spike 结论）：Android 直嵌 live-room-watcher

- **spike verdict = no_go**，两条独立的死因：
  1. 计划采用的 0.5.3 只在 GitHub 源码、未发 Maven Central（侦察时误报为「整个
     库不存在」——修正：**Central 上有 0.5.2**，但只是 PC 路线可用）；
  2. 实测 Central 0.5.x 全系字节码 **Java 25**（class major 69）、0.4.x 为 Java 24，
     Android ART 根本无法加载；叠加 Playwright/GraalVM 依赖链不可用。判死成立。
- 无兜底修补价值，`WatcherDanmakuSource` 未实现；设置面板选 watcher 模式只报状态。

### 6.3 路线 B（已实现并真机 E2E 验收）：PC sidecar 推事件

实现位于 `tools/talkshow-sidecar/`（独立 Gradle JVM 工程，与 Android 根构建无关，
JDK 25 工具链自动下载），细节见其 README。要点：

- PC 侧：`DouYinHackLiveRoomWatcher(roomUrl)`（0.5.2，Central 直接引用）五个回调
  → `EventJson` 映射「一行一事件 JSON」→ Java-WebSocket 服务端广播给全部连接；
  另有 `--mock` 模式循环发模拟事件（无直播间/cookie/浏览器即可联调）。
  0.5.2 的 `startWatch()` 内部硬走 Playwright（弹出可见 Chromium 抓 webcast WS
  地址+cookie），首次使用先 `playwrightInstall` 装 chromium。
- app 侧：`SidecarDanmakuSource`（OkHttp WS 客户端，http 自动升级 ws，断线 1s→30s
  指数退避重连，状态横幅播报）。事件契约与 mock schema 相同（§6.1），引擎无感切换。
- **连接方式**：Android 默认禁明文，`network_security_config.xml` 只放行回环
  （保持全 app https 纪律）→ 手机用 `adb reverse tcp:19046 tcp:19046` + 地址
  `ws://127.0.0.1:19046`（推荐，零防火墙）；局域网直连需放行防火墙并把 PC IP 加进
  NSC 白名单。
- 缺点：直播时要多开一台电脑；优点：完全绕开 Android 依赖地狱，watcher 升级零移动端成本。

### 6.4 路线 C（测试基建，P1 第一步就交付）：Mock

`MockDanmakuSource` 读 `assets/talkshow/danmaku_sim.json`（时间轴+事件序列）定时回放；
另由 adb Intent（`dm`/`gift`/`like`/`follow` 命令）即时注入。无网真机即可验收 §7/§8/§9
全部逻辑——**弹幕链路万一长期不可用，产品主体价值不受钳制**。

### 6.5 风控与合规

- cookie 连接属逆向 Hack，存在账号风控可能：验收与演示一律用小号；文档与代码注释
  声明学习用途、遵守上游 MIT+不可商用声明。连不上自动指数退避重连（上游 README 建议重试）。

## 7. 台词生成与人格（互相接话的关键）

prompt 结构（`TalkShowPrompt.messages`，改写 `DebateAiSpeech.kt:24-49`）：

- **system**：直播间人设 = persona（设置面板可编辑）+ 固定直播纪律：
  「你在做双人脱口秀直播，搭档是 xx；每次只说一到两句中文、≤48 字；口语化、有梗；
  不复述搭档刚说的话，要接话/抬杠/抛新梗；读弹幕时自然点名；
  只输出可朗读台词，不输出思考/括号动作/Markdown/工具调用。」
- **user**：本次任务（LEAD 接弹幕 / REACT 接话 / GIFT_THANKS / FOLLOW_THANKS /
  LIKE_MILESTONE / IDLE_CHAT）+ 弹幕墙（本批 ≤6 条）+ 对方最近发言（互听窗口）+
  最近 transcript 摘要（≤8 条，`DebateAiSpeech` 同款）。
- **情绪表现力**：台词允许携带 `<emo:happy:0.8>` 行内标签（`speak()` 原生支持），
  prompt 里声明可用情绪清单（happy/surprised/shy/smug 等 13 种）。
- **双 LLM 各自独立**：lead/react 均由「当下发言人自己」的 provider/model 生成
  （per-person ChatConfig），两个 AI 性格差异由 persona 驱动——这是「设置界面每人一套
  LLM」需求的直接实现。

## 8. 镜头方案（TalkShowCameraDirector）

复用舞台拟合取景 + 辩论仲裁骨架，规则表：

| 时机 | 镜头 | 实现 |
| --- | --- | --- |
| 默认/空闲/话题收尾 | 双人同框（正前方，俯角 8°，视锥拟合） | `setGroupShotFitted([A,B])` |
| 发言起播（SentenceStarted） | 发言者头胸特写 | `setGroupShotFitted([speaker])` |
| 特写防粘连 | 单次特写最长 `maxCloseupMs`（默认 8s，可配）到期**即使没说完也回同框**；同一人连续主导 ≤2 轮后强制一轮「同框+反应镜头」（搭档听讲的表情） | 导演内计时器 + 签名去重 |
| 礼物表演 | 表演者全身机位，固定时长 = 动作时长 | `setCameraShot(CameraShot.FULL_SHOT, performer)` |
| 搭档接话瞬间 | 接话人特写（自然轮换，天然满足「不长特写一人」） | 同发言起播规则 |
| 手动接管 | adb/按钮 `camera wide|a|b|perform` | `lock(spec, holdMs)`，hold 到期回自动（DebateCameraDirector 原语义） |

不引入 ShotSolver（那是单人渲染器链路，舞台链路用不上，`Stage.kt:1208` 预设位姿足够）。

## 9. 礼物→才艺映射（gift_map.json）

```json
{
  "schemaVersion": 1,
  "rules": [
    {"match": ["灯牌", "粉丝团灯牌"], "performer": "recipient",
     "animation": "animations/03_打招呼与礼仪/Waving.vrma", "loop": false,
     "vfx": "lightstick_spark", "prop": "lightstick",
     "lines": ["谢谢 {user} 的{gift}，举灯牌应援给你们看！"]},
    {"match": ["小心心", "玫瑰"], "animation": "animations/03_打招呼与礼仪/Blowing A Kiss.vrma",
     "vfx": "petals", "lines": ["mua~ 谢谢 {user} 的{gift}！"]},
    {"match": ["嘉年华", "火箭", "抖音1号"], "priority": "high",
     "animation": "animations/08_舞蹈与表演/The Popular K-Pop Dance.vrma",
     "vfx": "confetti", "lines": ["哇！{user} 太豪横了！这波必须上才艺！"],
     "bothReact": true},
    {"fallback": true, "animation": "animations/03_打招呼与礼仪/Being Thankful While Standing.vrma",
     "lines": ["谢谢 {user} 的{gift}，爱你！"]}
  ]
}
```

- 匹配：礼物名精确/子串匹配 → 规则；未命中走 fallback。`priority: high` 生成
  PRIORITY_EVENT 插队；普通礼物在当前轮完成后消费。
- 台词模板 `{user}/{gift}/{count}` 注入；答谢口播走发言人 TTS，随后 `GiftPerformer`
  起动作+VFX+全身机位；`bothReact: true` 时搭档也来一句惊叹（双人互动感）。
- **后续加卖萌 vrma 即生效**：新动画放进 `animations/` 后往 gift_map 加一条规则即可，
  启动时白名单校验（`scanAnimationWhitelist` 同款扫描）兜住拼写错误。

## 10. 配置与设置界面

### 10.1 存储键（仿 `StageChat.kt:73-97` 槽位模式）

```
talkshow_host_a_{name,model,provider,llm_model,voice,persona,context}
talkshow_host_b_{...}            // 同上
talkshow_live_{room_url,cookie,ws_url,sidecar_url,mode}   // mode=mock|watcher|sidecar
talkshow_camera_max_closeup_ms    // reaction_enabled 开关未实现：强制同框反应轮恒开（§8），暂不提供关闭项
talkshow_topic_pool              // 兜底话题 json（可空,用 assets 默认）
```

- `persona` = 人设 system prompt；`context` = 开场语境（直播间主题、今天聊什么、开场白
  素材），OPENING 阶段作为首轮 LEAD 的 user 上下文注入。
- 模型/音色下拉沿用现有组件：`SettingsModelDropdownRow`（实时拉 `/models`）+
  火山音色目录（`ChatProviders.kt`，2026-11-28 起官方 2.0 全量 91 音色，原辩论厅
  9 音色手工子集已放开；豆包默认女声 `zh_female_vv_uranus_bigtts`、
  大肥鱼默认男声 `zh_male_m191_uranus_bigtts` 仍可解析；**目录外音色会被静默换默认**，下拉限制可选集）。

### 10.2 UI 形态

- 设置入口：TalkShowActivity 顶栏「⚙ 设置」弹出半屏面板（仿 `ui/SettingsScreen.kt`
  的 `CollapsibleSection` 行组件，但**独立于主界面全局设置**——只读写 talkshow_* 键）。
  两个 Tab（主持人 A / 主持人 B）+ 一个「直播间」Tab。
- 改动即时落盘，重启 Activity 生效（与辩论赛「重新载入」同语义，避免热重建舞台）。

### 10.3 默认模型

- 豆包 → `asset:vrms/Doubao_SideSweptBob_BlackHair_ARKit52_v4.vrm`（ARKit52 表情全，
  口型表现好；该文件未入库未真机验证，P0 验证渲染，异常回落辩论赛用过的
  `asset:vrms/4705834820915235427.vrm`）。
- 大肥鱼（暂缺）→ `asset:vrms/FreeTestCharacterAsuna_1024.vrm` 代打，配置可换；
  正式模型到位后改一行默认配置。

## 11. adb Intent 控制协议（验收与演示的驱动器）

`TalkShowControlRouter`（cmd extra 主键 `talkshow_cmd`，兼容 `cmd`；singleTop/onNewIntent
同一入口，同构 `DebateControlRouter.kt`）。⚠ 命令必须用 `-n` 显式组件送达（两个 Stage
Activity 都不声明 intent-filter，纯 `-a` 隐式 Intent 会报 unable to resolve；显式组件下
action 可省，辩论赛同款约定）：

```bash
# 载入默认配置并上台（不 start 则停在 READY）
adb shell am start -n com.neethu.aiavatar_sdk/.talkshow.TalkShowActivity
# 控制命令统一形态：-n 显式组件 + clear-top/single-top flags；页面前台时经 onNewIntent 送达
adb shell am start --activity-clear-top --activity-single-top -n com.neethu.aiavatar_sdk/.talkshow.TalkShowActivity --es talkshow_cmd start
adb shell am start --activity-clear-top --activity-single-top -n com.neethu.aiavatar_sdk/.talkshow.TalkShowActivity --es talkshow_cmd dm --es user 小明 --es text 你们谁更帅
adb shell am start --activity-clear-top --activity-single-top -n com.neethu.aiavatar_sdk/.talkshow.TalkShowActivity --es talkshow_cmd gift --es user 小明 --es gift 嘉年华 --ei count 1
adb shell am start --activity-clear-top --activity-single-top -n com.neethu.aiavatar_sdk/.talkshow.TalkShowActivity --es talkshow_cmd follow --es user 小明   # / like --ei count 50
adb shell am start --activity-clear-top --activity-single-top -n com.neethu.aiavatar_sdk/.talkshow.TalkShowActivity --es talkshow_cmd camera --es shot wide|a|b|perform
adb shell am start --activity-clear-top --activity-single-top -n com.neethu.aiavatar_sdk/.talkshow.TalkShowActivity --es talkshow_cmd pause   # / resume / stop / state
```

UI 控制按钮与 Intent 走同一条命令通道（辩论赛先例），演示时一键隐藏按钮只留字幕。

## 12. 实施顺序与工作量

| 阶段 | 任务 | 产出/验收 | 估时 |
| --- | --- | --- | --- |
| **P0 骨架（无弹幕可跑）** | ① orchestrator `talkshow/` 引擎+prompt+单测门禁 | 引擎绿 | 1 人日 |
| | ② `TalkShowActivity/Rig`：loadScene+双模型上台站位+站姿 idle/talk 手势+字幕+抽屉入口+Manifest | 两人站上台不穿桌、轮流空谈 10 轮不卡 | 1.5 人日 |
| | ③ 镜头导演（同框/特写轮换/手动 lock）+ 控制路由 | adb 全命令可用 | 0.5 人日 |
| **P1 弹幕接入** | ④ Mock 源 + sim json + 注入协议 | 无网真机跑通事件链 | 0.5 人日 |
| | ⑤ **watcher spike（路线 A 判生死）** | 结论记入 §13；失败切路线 B | 0.5~1 人日 |
| | ⑥ 话题选择器+聚合节流+PRIORITY 插队+互听 prompt | 弹幕驱动讨论、接话不复述 | 1 人日 |
| | ⑦ 点赞里程碑/关注/进直播间回应 | 各事件各验收一条 | 0.5 人日 |
| | （若 spike 失败）⑦' sidecar 程序+SidecarDanmakuSource | PC 推流 E2E | +1 人日 |
| **P2 才艺+设置+打磨** | ⑧ gift_map+GiftPerformer（动画/VFX/全身机位/bothReact） | 三类礼物表演验收 | 1 人日 |
| | ⑨ 设置面板（双 Tab+直播间 Tab+落盘） | 改配置重启生效 | 1 人日 |
| | ⑩ 打磨：开场白流程/反应镜头/话题池默认值/异常兜底横幅 | 长播体验 | 0.5 人日 |
| **验收** | ⑪ 真机验收矩阵 + 2h 烤机（内存/fps/泄漏） | 记录入 §13 | 0.5 人日 |

合计 **7~9.5 人日**（含 sidecar 兜底触发时 +1）。P0 完成即有可演示的「双人空谈直播」。

## 13. 验证与验收标准

自动化：`TalkShowEngineTest` / `TalkShowPromptTest` / `GiftMapTest` 三套纯 JVM 单测
进现有门禁（现状 2086+ 单测基线不回退）。

真机矩阵（Mock 源驱动，无需直播间）：

1. 上台：场景加载、站位贴合、桌子无穿模（talkshow.glb 首次真机渲染验证）；
2. 轮流发言：10 轮令牌严格交替、字幕正确、说话手势切换、两人互听（接话引用对方原话）；
3. 镜头：同框↔特写轮换符合 §8 规则表，特写单次 ≤ maxCloseupMs；
4. 弹幕：dm 注入 → 下轮回应点名；簇聚合（连发 5 条同类）合并成一个话题；
5. 礼物：三档礼物（灯牌/小心心/嘉年华）各自触发对应表演+VFX+机位；高优先级插队次序正确；
6. 关注/点赞里程碑答谢各一条；
7. 设置：改 B 的 voice/persona 重启后生效；两人用不同 provider 各自生成正常；
8. 稳定性：Mock 连发 500 事件不崩、不产生 TTS 队列雪崩；烤机 2h 内存平稳、fps 无衰减；
9. （spike 成功时）真实自开直播间：手机开播 → 第二台设备发弹幕/礼物 → 全链路回应。

## 14. 风险与决策

| # | 风险 | 等级 | 对策 |
| --- | --- | --- | --- |
| 1 | watcher Android 直嵌失败（playwright/graalvm/java.net.http 三道坎） | 高 | §6 spike 先判生死；sidecar 路线已设计且引擎无感；Mock 保证其余功能不被钳制 |
| 2 | 抖音风控（cookie Hack 连接） | 中 | 小号验收；指数退避重连；断线横幅提示 |
| 3 | 上游逆向随抖音更新失效 | 中 | DanmakuSource 隔离，修复只动一条实现；关注上游 commit |
| 4 | 弹幕洪泛 → TTS 队列雪崩 | 中 | 聚合窗口+单令牌+池上限（丢最旧），引擎侧天然串行 |
| 5 | 双 TTS 并发 429（bailian 前科） | 低 | 火山 seed-tts-2.0 双会话各 `ttsMaxConcurrent=2`（辩论九人先例） |
| 6 | talkshow.glb 未真机验证（站位/桌面高度/剖切） | 中 | P0 第一验收项；spawn 按实际模型根节点微调（README 已声明需标定） |
| 7 | 新豆包 VRM 渲染异常 | 低 | 回落 4705834820915235427.vrm（辩论真机用过） |
| 8 | 大肥鱼模型缺失 | 低 | Asuna 代打，配置一行切换 |
| 9 | 长播 transcript/内存增长 | 低 | 环形窗口 16 条 + InMemoryStore + 烤机验收 |
| 10 | 台词生成超时冷场 | 低 | 10s 超时 + 备用短句池（辩论备用稿先例） |

## 15. 已定决策与待定项

- **已定**：走辩论赛同构路线（orchestrator 引擎 + app rig）；弹幕抽象先行；礼物映射
  数据驱动（gift_map.json）；设置独立面板不动全局 SettingsScreen；站立演出、无坐姿链；
  场景内置麦克风不挂手持麦。
- **待定（实现时定）**：lead+react 是否每次都要 react（按话题「分量」配置阈值）；
  句中打断是否值得做（P2 评估）；Enter 事件默认聚合欢迎还是静默；爱心 VFX 是否补贴图。
