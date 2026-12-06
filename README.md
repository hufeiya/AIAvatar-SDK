<p align="center">
  <img src="docs/images/logo.png" width="180" alt="AIAvatar SDK" /><br/>
  简体中文 | <a href="README_EN.md">English</a>
</p>

# AIAvatar-SDK

[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](https://opensource.org/licenses/Apache-2.0)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.hufeiya/corelib.svg?label=Maven%20Central&color=orange)](https://central.sonatype.com/artifact/io.github.hufeiya/corelib)
[![Platform](https://img.shields.io/badge/Platform-Android%2010%2B%20%2F%20API%2029%2B-green.svg?logo=android)](https://developer.android.com)
[![GitHub release](https://img.shields.io/github/v/release/hufeiya/AIAvatar-SDK?logo=github)](https://github.com/hufeiya/AIAvatar-SDK/releases)

开源 Android 3D 虚拟人 SDK：**Filament PBR / MToon 渲染 + 纯客户端 AI 对话（LLM / TTS 直连 OpenAI 兼容 API）+ 端侧口型 / 表情 / 微动作驱动**——没有自建服务端，语音合成、口型同步、情绪表达、视线、呼吸、眨眼全部在端侧完成。虚拟人能在 3D 场景里走动、坐下、使用道具，多个虚拟人可以同台对话，同一套 SDK 也能跑进 PICO 4 头显。

> **v1.4 / SDK 0.1.6**：渲染引擎升级到 Filament 1.81；新增 PICO 4 XR 应用、3D 场景与物理碰撞、道具与活动系统、多虚拟人同台（圆桌 / 脱口秀 / 辩论赛）、SillyTavern 世界书支持、灵伴陪伴应用。完整更新记录见 [GitHub Releases](https://github.com/hufeiya/AIAvatar-SDK/releases)。

| | |
|---|---|
| 渲染 | Filament 1.81（PBR 写实 + MToon 卡通，按模型材质自动切换）、VRM / GLB 模型、弹簧骨骼物理、IBL 环境光、360° 天空盒、GPU 粒子 VFX、多机位运镜 |
| 身体 | 3D 场景、自由走动、物理碰撞（防穿模 / 登阶 / 寻路）、坐躺定姿、道具与配饰、手柄摇杆控制 |
| 对话编排 | LLM 流式 → 智能断句 → 并发 TTS → 顺序播放 → 口型 / 表情全端侧驱动；多虚拟人圆桌、脱口秀、辩论赛的轮次引擎 |
| 多模态行内标签 | `<emo:happy>` 表情、`<act:aj_waving_gesture>` 动作（VRMA）、`<move:reading_seat>` 走位，LLM 单流直出；另有 20 多个原生工具可调用（走位 / 家具交互 / 道具 / 特效 / 记忆 / 设备） |
| 语音 | TTS：Edge-TTS（**免费无 Key**）/ OpenAI 兼容 / 火山引擎 / 阿里云百炼；ASR：系统内置（免 Key）/ OpenAI 兼容 / 百炼；LLM：任意 OpenAI 兼容端点 |
| 其他 | SillyTavern 人物卡与世界书、长期记忆、多语言（zh / en）、技能框架（猜拳 / 看这边 / 模仿我）、PICO 4 XR |

## 特性一览

| 弹簧骨骼 | 拟人微动作 | 52 表情 |
|:---:|:---:|:---:|
| <img width="240" height="533" alt="Image" src="https://github.com/user-attachments/assets/0e0f838b-524c-41eb-adff-7aa9f356ea2d" /><br>**弹簧骨骼物理**<br>头发 / 衣物 / 饰品随动作实时摆动，拖拽身体、呼吸起伏都会联动 | <img width="240" height="533" alt="Image" src="https://github.com/user-attachments/assets/0f13976f-6beb-4df7-8e38-0dfe1078bdad" /><br>**拟人微动作**<br>呼吸（说话时加快）、眼球 saccade 微动、注视镜头、自然眨眼、口型同步——全部端侧驱动 | <img width="240" height="533" alt="Image" src="https://github.com/user-attachments/assets/37ce0d3a-7c97-4b2f-aae4-f31b8ead3db5" /><br>**52 表情驱动**<br>ARKit 52 blendshapes + VRM 预设情绪，LLM 行内 `<emo:>` 直出，缺失 morph 自动降级 |
| <img width="240" height="533" alt="Image" src="https://github.com/user-attachments/assets/6a684307-00a4-42f6-b4b2-59f9a1d9a6b7" /><br>**导入人物卡**<br>SillyTavern V1 / V2 / V3 PNG 卡即点即用，内置 18 张预置角色，人设与提示词可覆写 | <img width="240" height="533" alt="Image" src="https://github.com/user-attachments/assets/0913f847-b61f-4b84-852e-9183d57ca0e9" />**虚拟人技能**<br>猜拳（本地出拳 + 看图 / MediaPipe 裁判）、看这边（转头反应游戏）、模仿我（摄像头动作镜像模仿），框架可扩展 | <img width="240" height="533" alt="Image" src="https://github.com/user-attachments/assets/b487b97f-927e-45cb-a97c-06c0cf19e479" /><br>**多机位运镜**<br>面部特写 / 中景 / 全景 / 远景等预设机位平滑切换，支持走路跟拍，手势自由观察 |

> 注：动图中的商业模型仅供演示，因版权问题不内置在项目内，可导入自己的 VRM 模型使用。
>
> Demo 里的「实时运镜」（LLM `<cam:>` 标签自动切镜）与「自主走动」暂时下线：体验未达标，代码保留，由 `FeatureFlags` 控制可随时恢复。SDK 侧的 `<cam:>` 标签能力不受影响（`ChatConfig.enableLlmCamera` 默认开启）；手柄与自然语言指令驱动的走动照常可用。

**更多特性**

#### 对话与记忆

- **纯客户端对话管线**：LLM 流式 → 智能断句 → 并发 TTS → 顺序播放，无自建服务端
- **免费开箱即说**：Edge-TTS（免 Key）+ 系统内置 ASR（免 Key），一个 Key 都不填也能语音对话
- **服务商内置目录**：硅基流动 / 火山引擎 / OpenRouter / DeepSeek / 阿里云百炼一键切换（模型下拉实时拉取 `/models` 目录并标注视觉模型），任意 OpenAI 兼容端点 `baseUrl` 覆盖；火山 TTS 内置 91 个中文音色
- **多模态行内标签**：`<emo:happy>` 表情、`<act:aj_waving_gesture>` 动作（内置 340+ 个 VRMA 动画）、`<move:reading_seat>` 走位、`<cam:close_up>` 运镜，LLM 单流直出
- **原生工具调用**：模型可直接调用 20 多个工具——走位 `move_to`、家具交互 `interact_with` / `stand_up`、活动 `start_activity`、配饰 `wear_accessory`、特效 `play_effect`、记忆 `remember` / `recall` / `forget`、设备能力（手电、震动、拍照、环境音等）；端点不支持工具时自动降级
- **SillyTavern 角色卡完整支持**：V1 / V2 / V3 PNG / JSON 卡，世界书（卡内嵌 `character_book` 与 ST World Info JSON 均可，按关键词扫描注入），开场白与示例对话，聊天记录 jsonl 导入导出，Markdown 气泡
- **长期记忆与关系**：对话里的事实自动提炼入库（向量检索，没有向量服务时降级为关键词），跨上下文共享；可叠加好感度、纪念日、专属称呼的关系状态
- **历史摘要压缩**：超出上下文窗口的早期对话滚动摘要成「前情提要」，长对话不丢剧情
- **对话历史持久化**：Room 存储、多上下文管理、人物卡跨会话重建自动重放
- **语音输入三种形态**：按住说话 / 连续聆听（VAD 自动断句）/ 系统 ASR
- **视频通话模式**：摄像头注视（看镜头 / 跟随你的脸）、表情跟随、动作模仿
- **中英双语**：提示词、默认音色、UI 文案全量 zh / en

#### 形象与场景

- **3D 场景与家具交互**：内置 6 个 3D 场景，墙体随视角自动剖切不挡镜头；角色能走到家具前坐下、躺下、起身
- **自由走动**：步态驱动的真实位移（脚步不滑步），起停与拐弯自然加减速，支持跑步、侧移和沿行走点的多段路径
- **物理碰撞**：自研轻量 CharacterController，不穿墙不穿家具，能上楼梯，自动绕障寻路，多角色互不重叠
- **道具与活动**：52 条活动目录 + 47 件 CC0 道具（日常、乐器、节日、古风），道具随动画自动出现与收起
- **VFX 特效**：12 个内置 GPU 粒子预设（雪、雨、火、花瓣、彩带、舞台灯、护盾、法阵等），可锚定世界点或骨骼
- **手柄控制**：左摇杆走动、右摇杆转镜头；AI 指令与手柄共用同一条模拟量通道，人一碰摇杆即接管
- **一屏多虚拟人**：N 个 VRM 同场景渲染、各自独立对话，圆桌导演制轮流发言、互相注视
- **导入外部 VRM 模型**：文件选择器导入即换人，也支持直接传字节数组加载；表情目录自动刷新、对话上下文自动轮换
- **MToon 卡通渲染**：VRM 0.x / 1.0 的 MToon 材质自动走赛璐璐卡通管线（两档着色 + 轮廓描边 + Matcap + Rim 光），与 three-vrm 参考渲染逐像素对齐；同一模型的非 MToon 材质仍走 PBR，也可在设置中手动切换
- **开箱即亮的渲染**：内置 IBL 环境光零资产；Compose（`AvatarView`）与传统 View（`AvatarSurfaceView`）双入口

行内标签的有效名称以当前运行时能力目录为准，以上动作仅为示例。每次 LLM 请求（含工具续答）都会携带完整人设和当前协议；历史回放会清除未知、畸形及已失效的控制标签，原始记录仍保留用于排查。详见[可靠性方案](docs/inline-tag-reliability.md)。

## MToon 卡通渲染

写实 PBR 之外，SDK 内置 VRM 标准 MToon 卡通渲染：赛璐璐两档着色、轮廓描边（inverted hull）、Matcap、Rim 光、透明三变体（OPAQUE / MASK / BLEND）、逐贴图 UV 变换全部支持，VRM 0.x 与 VRM 1.0 通吃。渲染模式按模型材质自动判定——带 MToon 材质的模型自动走卡通管线，纯 PBR 模型不受影响；也可通过 `AvatarRenderSettings.renderMode` 手动指定（切换会重载模型）。

MToon 着色器以 three-vrm 的实现为基准移植，并与 three.js + @pixiv/three-vrm v3.5.1 的参考渲染做了多模型逐像素比对：

**VRM 1.0 基线模型 —— 整体 RMSE 0.53 / 255，像素级一致**

<img width="3080" height="1024" alt="Image" src="https://github.com/user-attachments/assets/fe6e0deb-1cc3-4c2c-ace7-5bf008abf034" />

**VRM 0.x 模型（半透明 + 世界坐标轮廓 + 轮廓宽度遮罩）—— RMSE 6.60 / 255，差异集中在发丝边缘**

<img width="3080" height="1024" alt="Image" src="https://github.com/user-attachments/assets/37d55f7d-d3d0-47f0-b8db-44c04eabbedc" />

> 每组图从左到右：three.js + three-vrm 参考渲染 ｜ Filament MToon 渲染 ｜ 差异热图。对比所用模型仅作验证，不随 SDK 分发。

## 3D 场景与身体：走动、碰撞、道具

虚拟人不只是站在镜头前。SDK 让她在房间里走动、在家具前坐下、拿起道具做事——这些能力都收在 `AvatarController` 的公开 API 里，并以原生工具的形式暴露给 LLM：

| 能力 | 说明 | SDK 入口 |
|---|---|---|
| 3D 场景 | GLB 场景与模型同场景渲染；可选同名 sidecar 描述对位与可走范围（`.meta.json`）、行走点（`.anchors.json`）、墙体剖切组（`.cutaway.json`，挡住镜头时自动隐藏）、碰撞体（`.colliders.json`） | `loadScene(assetPath, placement, colliders)` |
| 自由走动 | 步态驱动的真实位移，起停与拐弯平滑加减速，走动中可叠加上半身手势；跑步、侧移、多段路径 | `setWalkGait` · `startWalk` / `stopWalk` · `walkFinished` |
| 物理碰撞 | 自研轻量 CharacterController：防穿模、沿墙滑行、楼梯登阶、栅格寻路、多角色分离 | `SceneCollidersSpec` · `setSceneCollisionEnabled` · `getCollisionField` |
| 坐躺定姿 | 走到家具前坐下 / 躺下 / 起身，含过渡动画与朝向对齐 | `applyContactPose(ContactPoseRequest)` · `clearContactPose()` |
| 道具与配饰 | GLB 挂到骨骼或摆进世界，随动画自动出现与收起（播「玩手机」时手里出现手机） | `attachAccessory(AccessorySpec)` · `bindAccessoryToAnimation` |
| VFX 特效 | GPU 粒子系统与舞台灯，12 个内置预设，可锚定世界点或骨骼 | `playVfx(VfxPresets.snow)` · `stopVfx(id)` |
| 手柄 / 摇杆 | 左摇杆走动、右摇杆环绕缩放；AI 指令与手柄共用一条模拟量通道 | `setDriveAxis` · `setLookAxis` · `setDriveRun` · `clearDrive` |

场景 sidecar 的 JSON 由 Demo 的 `SceneMetaParser` 解析，SDK 接收的是解析后的 `ScenePlacement` / `SceneCollidersSpec`——可以沿用这套文件格式，也可以自己生成。

Demo 内置 6 个 3D 场景：梦境卧室、星潮玻璃小屋、桃隐仙居三间卧室，脱口秀舞台与辩论大厅（均为 Blender 建模），以及最初的 home 场景；另有 52 条活动目录（窝在椅上看书、抱吉他弹唱、雨天撑伞、持剑演武……覆盖日常 / 工作 / 娱乐 / 社交 / 运动 / 饮食 / 节日 / 仙侠八类）和 47 件 CC0 道具。对 LLM 来说这些都是工具：`move_to`、`interact_with`、`stand_up`、`start_activity`、`wear_accessory`、`play_effect`——像「别玩手机了，看会书吧」这样的请求，模型会直接调用对应工具来完成。

## 一屏多虚拟人与同台演出

渲染层的 `AvatarStage` 把 N 个 VRM 放进同一个 Filament Scene，每个演员一个 `AvatarHandle`；会话层每个演员各持一个独立的 `AvatarSession`（人设、服务商、音色、上下文、记忆互不干扰），`RoundtableSession` 负责「这句话该给谁」：

```kotlin
val stage = rememberAvatarStage()
AvatarStageView(modifier = Modifier.fillMaxSize(), stage = stage)

// stage.attached 变为 true 后再加载演员（引擎随视图创建）
val alice = stage.loadAvatar(AvatarSpec(modelAssetPath = "vrms/alice.vrm", spawn = AvatarSpawn.LEFT))
val bob = stage.loadAvatar(AvatarSpec(modelAssetPath = "vrms/bob.vrm", spawn = AvatarSpawn.RIGHT))
alice.lookAt(bob)                         // 注视对方
stage.setGroupShot(listOf(alice, bob))    // 双人同框

val roundtable = RoundtableSession(
    scope = scope,
    slots = listOf(
        StageSlotSpec(id = "A", displayName = "小柔") to sessionA,   // 每个 slot 一个独立 AvatarSession
        StageSlotSpec(id = "B", displayName = "小刚") to sessionB,
    ),
)
roundtable.sendFromUser("@小柔 今天过得怎么样？")   // @ 点名直授；未点名按默认规则路由
roundtable.startRoundtable("周末去哪玩")            // 开题：导演逐轮仲裁发言权
```

- **人机路由**：`@名字` 点名直授发言权，未点名时交给默认槽位或导演
- **圆桌对话**：规则 / LLM 两档导演可运行时热切换；轮数上限、复读检测、END 收场三道守卫不依赖模型自觉
- **倾听接力**：不发言的人看向发言者，回合结束回看镜头
- **空间编排**：可选的开题走位、对谈位互相对着、双人同框取景

Demo 把这套能力做成了三个页面：

- **多虚拟人舞台**（`MultiAvatarActivity`）—— 双人圆桌对话 + 团播演出：JSON 节目单驱动独舞、齐舞、走位、串场词与背景音乐，支持自然语言点播
- **双人脱口秀直播**（`TalkShowActivity`）—— 两位主播轮流主讲与接话，按弹幕、点赞、礼物、关注事件出题，礼物触发才艺表演。默认回放内置模拟弹幕，不联网也能跑通；接真实直播间需在电脑上运行 [tools/talkshow-sidecar](tools/talkshow-sidecar) 推送事件
- **4v4 辩论赛**（`DebateActivity`）—— 主持人加正反方各四人共九席，从主持开场到总结陈词七个阶段，台词可由 LLM 实时生成或使用固定稿，镜头自动导播（配音需要火山豆包语音 Key）

## PICO 4 XR（OpenXR）

`xrapp` 是一个独立的 XR 应用：通过 OpenXR 彩色透视把等身大的虚拟人放进你的真实房间，Filament 双目渲染，不用 Unity；对话、口型、表情、走动与手机端共用同一套 SDK。已在 PICO 4 真机跑通核心链路。

- **透视与双目**：投影层叠在彩色透视之上，每只眼睛一个 Filament View
- **交互**：握把 + 扳机指向地面让她走过来或重新摆放、免按键自由对话（默认开启）、手部追踪挥手打招呼、字幕面板、空间音频、「来到我身边」
- **头显内设置面板**：空间中的可交互 Android View 面板与内置键盘，分「对话 / 角色 / 动作表情 / 设置」四页——AI 服务商、模型、音色、角色卡导入与切换、世界书、上下文管理都能戴着头显完成
- **拟人感与动作**：待机呼吸、眼球微动、眨眼可逐项调节；一次性 / 循环动作、手动表情
- **架构**：OpenXR 全部隔离在 `:avatar-xr`（Khronos 官方 loader + 自写 JNI 层，公开类 `OpenXrHost`）；corelib 只提供与 OpenXR 无关的渲染接缝（`XrStereoRenderer` / `XrAvatarMount`），手机路径零改动

```bash
./gradlew :xrapp:assembleDebug                 # 仅 arm64-v8a
adb install -r xrapp/build/outputs/apk/debug/xrapp-debug.apk
adb shell am start -n com.neethu.aiavatar_xr/.MainActivity
```

需要 PICO 4（PicoOS 5.9 及以上，实测 5.13.7）并开启开发者模式；启动时必须戴着头显，系统只在佩戴时授予沉浸焦点。已知限制：PICO 4 没有深度传感器，真实人物和家具不会遮挡虚拟人；语音打断尚未实现；挥手手势、空间音频听感、免按说话的灵敏度等佩戴态体验项仍在复验中。详见 [docs/xr-openxr-feasibility.md](docs/xr-openxr-feasibility.md)。

## 灵伴（Companion）

`companion` 是基于 SDK 公开 API 搭建的独立陪伴应用（独立包名与版本线，`:app` 继续作为 SDK Demo），面向 SillyTavern 玩家与 AI 伴侣用户——让你的角色卡活过来：3D 立体、开口说话、有口型和表情，卡、世界书、聊天记录、API Key 全部自带。

- **资产搬家**：导入 PNG / JSON 角色卡与世界书，自定义 OpenAI 兼容端点，SillyTavern 聊天记录 jsonl 导入导出
- **卡级绑定**：每张卡记住自己的音色、模型与开场白，切卡即整体换人
- **关系与记忆**：好感度、相识纪念日、专属称呼；可查看、搜索、清空的记忆库
- **多卡群聊**：从卡库选 2~4 张卡同台圆桌对话，@ 点名、开题与停题
- **约会模式**：一键切换灯光、特效与音乐的氛围
- **后台问候通知**：虚拟人不定时发来问候（默认关闭，在设置里开启）

```bash
./gradlew :companion:assembleDebug      # 产物 companion/build/outputs/apk/debug/Companion-v<版本>-debug.apk
adb shell am start -n com.neethu.companion/.CompanionActivity
```

## 架构

```
应用    :app                Demo：主界面 + 最小接入样例 + 多虚拟人舞台 / 辩论赛 / 脱口秀
        :companion         灵伴：陪伴应用，只依赖 SDK 公开 API
        :xrapp             PICO 4 XR 应用
          │
          ├──────────────> :avatar-xr            OpenXR 宿主（JNI + Khronos loader，仅 :xrapp 使用）
          │
          ▼
共享层  :avatar-companion   跨端业务层：AI 配置 / 卡库 / 世界书库 / 用例（源码模块，:app 与 :xrapp 使用）
          │
          ▼
SDK     :avatar-orchestrator ★   会话编排：LLM 流 / TTS 管线 / 表情仲裁 / 技能框架
          │                        + AIAvatarSdk 高阶门面 + 圆桌 / 脱口秀 / 辩论引擎
          │                        + 长期记忆 / 关系状态 / 工具注册表 / 世界书
          ├──> :avatar-ai-adapter ★   LlmAdapter / TtsAdapter / AsrAdapter 接口与实现
          │
          └──> :corelib ★            Filament 渲染底座：AvatarController
                                      + AvatarView（Compose）/ AvatarSurfaceView（传统 View）
                                      + AvatarStage（多虚拟人舞台）/ 走动 / 碰撞 / 道具 / VFX
                                      + 与 OpenXR 无关的渲染接缝

★ = 已发布到 Maven Central
```

依赖方向只允许向下：adapter 不感知渲染，corelib 不感知 AI，OpenXR 全部关在 `:avatar-xr`。

## 快速开始

### 0. 环境要求

- Android Studio（AGP 8.13+ / Kotlin 2.4+），`minSdk 29`，`compileSdk 37`
- `:corelib` 含 NDK 原生构建：源码集成时装好 NDK 后 Gradle 自动编译（Maven 依赖已带预编译产物，无需 NDK）

### 1. 集成模块

**方式 A：Maven 依赖（推荐）**——三个库模块已发布到 Maven Central：

```kotlin
// 你的 app/build.gradle.kts
dependencies {
    implementation("io.github.hufeiya:corelib:0.1.6")                 // 渲染底座
    implementation("io.github.hufeiya:avatar-orchestrator:0.1.6")     // 会话编排（含 AIAvatarSdk 门面）
    // io.github.hufeiya:avatar-ai-adapter 会作为 orchestrator 的传递依赖自动引入
}
```

**方式 B：源码集成**——把 `corelib/`、`avatar-ai-adapter/`、`avatar-orchestrator/` 三个目录拷入（或 git submodule 引入）你的工程：

```kotlin
// settings.gradle.kts
include(":corelib", ":avatar-ai-adapter", ":avatar-orchestrator")

// 你的 app/build.gradle.kts
dependencies {
    implementation(project(":corelib"))
    implementation(project(":avatar-orchestrator"))
}
```

> `:avatar-companion`（跨端业务层）与 `:avatar-xr`（OpenXR 宿主）未发布到 Maven，需要时按源码引入。

### 2. 几行代码，先显示虚拟人

```kotlin
class DemoActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val controller = rememberAvatarController()

            AvatarView(
                modifier = Modifier.fillMaxSize(),
                controller = controller,
                config = AvatarConfig(), // 内置默认环境光，零资产开箱即亮
            )

            LaunchedEffect(Unit) {
                controller.loadModel("model.vrm") // assets/ 里放你自己的 VRM 模型
            }
        }
    }
}
```

传统 View（非 Compose）工程用 `AvatarSurfaceView`：

```kotlin
val avatarView = AvatarSurfaceView(this)               // 生命周期自动绑定 Activity
setContentView(avatarView)
avatarView.controller.loadModel("model.vrm")
```

模型就绪状态通过 `controller.state`（`Idle → Loading → Ready / Error`）观察。

### 3. 让她开口说话（免费，无需任何 Key）

```kotlin
val scope = rememberCoroutineScope()
val session = remember {
    AvatarSession(
        scope = scope,
        llm = null,                    // 不传 LLM = 纯说话会话
        tts = EdgeTtsAdapter(),        // 微软 Edge 朗读接口，免费
        controller = controller,
    ).apply {
        ttsConfig = TtsConfig(
            model = "edge-readaloud",
            voice = "zh-CN-XiaoxiaoNeural",
            responseFormat = "mp3",
        )
    }
}

// 模型就绪后：启动口型/表情/眨眼/呼吸驱动，说一句开场白
LaunchedEffect(state) {
    if (state is AvatarState.Ready) {
        session.startFaceDriving()
        session.speak("<emo:happy>你好呀！很高兴见到你。") // 行内标签会变成表情
    }
}
```

### 4. 开启对话（填一个 API Key）

**方式 A：`AIAvatarSdk` 门面（推荐）**——adapter 工厂、配置解析、会话重建全部收拢，一条 `configure` 开聊：

```kotlin
val chat = AIAvatarSdk(scope, controller, applicationContext)

// 内置五家服务商目录（硅基流动 / 火山引擎 / OpenRouter / DeepSeek / 阿里云百炼），模型/音色留空 = 服务商默认（默认模型=视觉优先）
chat.configure(AIAvatarSdk.ChatConfig(apiKey = "sk-...", ttsEngine = TtsEngine.EDGE))

chat.send("今晚吃什么好？")            // LLM 流式回复，逐句 TTS 播报
chat.interrupt()                       // 随时打断
```

配置（key/模型/音色/语言/上下文 id…）任何变化在下一次 `configure` 时自动重建会话；自定义 OpenAI 兼容端点传 `baseUrl` 覆盖即可，模型名原样透传。

**方式 B：直接装配 `AvatarSession`**（要更细的控制时）：

```kotlin
val session = remember {
    AvatarSession(
        scope = scope,
        llm = OpenAiCompatibleLlmAdapter(           // 任意 OpenAI 兼容端点
            baseUrl = "https://api.siliconflow.cn/v1",
            apiKey = "sk-...",
        ),
        tts = EdgeTtsAdapter(),
        controller = controller,
    ).apply {
        ttsConfig = TtsConfig(model = "edge-readaloud", voice = "zh-CN-XiaoxiaoNeural", responseFormat = "mp3")
        llmConfig = LlmConfig(
            baseUrl = "https://api.siliconflow.cn/v1",
            apiKey = "sk-...",
            model = "Qwen/Qwen3.8-27B",
        )
    }
}

session.send("今晚吃什么好？")        // LLM 流式回复，逐句 TTS 播报
session.interrupt()                  // 随时打断（LLM + TTS + 播放三层即刻静默）
```

用户消息经 `session.events`（`SharedFlow<AvatarEvent>`）回吐全过程：`SentenceQueued / SentenceStarted / EmotionChanged / TurnCompleted / TurnFailed…`。

> 完整可运行的对照实现：[app/src/main/java/com/neethu/aiavatar_sdk/SimpleDemoActivity.kt](app/src/main/java/com/neethu/aiavatar_sdk/SimpleDemoActivity.kt)（约 200 行，只 import SDK 公开 API）。

## 资产准备

| 资产 | 必须 | 说明 |
|---|---|---|
| VRM / GLB 模型 | ✅ | 放 `assets/`，`controller.loadModel("model.vrm")`；本地文件用 `loadModelFromFile()`，已有字节数组用 `loadModelBytes()` |
| IBL 环境光（.ktx） | 可选 | **内置默认环境光**（`AvatarConfig()` 零资产即得）；要自定义时放 `assets/` 传 `AvatarConfig(iblPath = …)`，传 `AvatarConfig.IBL_NONE` 关闭 |
| 360° 全景天空盒 | 可选 | 等距圆柱投影全景图（JPG/PNG/WebP，宽高比 ≈ 2:1）放 `assets/`，`controller.setSkybox("skybox/beach.jpg")` 即成 360° 背景（GPU 转 cubemap）；`AvatarConfig(skyboxPath = …)` 启动即载，`clearSkybox()` 恢复纯色，`setSkyboxBrightness(f)` 调亮度（1.0=与原图一致，渲染器自动抵消 IBL 耦合的亮度衰减） |
| 3D 场景（.glb + sidecar） | 可选 | Blender 等导出的场景放 `assets/scene/`，`controller.loadScene("scene/room.glb", placement, colliders)`；可选同名 sidecar：`.meta.json`（对位 / 可走范围 / 出生点）、`.anchors.json`（行走点）、`.cutaway.json`（墙体剖切）、`.colliders.json`（碰撞体）、`.interactions.json`（家具交互点），解析见 Demo 的 `SceneMetaParser` |
| 道具（.glb） | 可选 | `attachAccessory(AccessorySpec)` 挂到骨骼或摆进世界；Demo 的挂载规格在 `assets/accessories/accessory.json`，全部 CC0 |

口型同步、眨眼、呼吸、表情仲裁由会话内建的 FaceDriver 自动驱动，无需额外接线。VFX 的 12 个内置预设直接写在代码里（`VfxPresets`），不需要任何资产。

## API 速查

**`AvatarController`**（渲染，corelib）

- 模型：`loadModel / loadModelFromFile / loadModelBytes` · `state: StateFlow<AvatarState>` · `detectedRenderMode`（按模型材质判定的渲染模式）
- 表情与动作：`setExpression` · `loadVrmaAnimation / playVrmaAnimation / setVrmaIdleAnimation` · `setLookAtTarget` · `setMimicPose` · `setBreathEnabled`
- 场景与走动：`loadScene(assetPath, placement, colliders)` · `setSkybox / setSkyboxYaw / setSkyboxBrightness / clearSkybox`（360° 全景背景；亮度倍率 1.0=与原图一致）· `setWalkGait` · `startWalk / stopWalk` · `walkFinished` · `setDriveAxis / setLookAxis`（摇杆模拟量）
- 碰撞与定姿：`setSceneCollisionEnabled` · `getCollisionField` · `applyContactPose / clearContactPose`（坐 / 躺 / 起身）
- 道具与特效：`attachAccessory / detachAccessory / bindAccessoryToAnimation` · `playVfx / stopVfx`
- 相机与设置：`setCameraShot / clearCameraShot` · `orbitCamera / panCamera / zoomCamera / resetCamera` · `captureFrame` · `updateRenderSettings`

**渲染入口**（corelib）
`AvatarView(modifier, controller, config)` Compose · `AvatarSurfaceView(context, attrs, style, config, controller)` 传统 View（生命周期自动绑定 Activity/Fragment，`controller` 属性取控制器）

**多虚拟人舞台**（corelib）
`AvatarStage`：`loadAvatar(AvatarSpec)` 返回 `AvatarHandle`（每个演员一套动画 / 表情 / 走动 / 注视 API）· `setCameraShot(shot, target)` / `setGroupShot` · `loadScene` · `loadProp` · `playVfx`；入口是 `AvatarStageView`（Compose 与传统 View 双形态）与 `rememberAvatarStage()`

**`AIAvatarSdk`**（高阶门面，orchestrator）
`configure(ChatConfig, modelReady)` 装配/重建会话 · `send(text, images)` · `speak(text)` · `interrupt()` · `events / phase`（当前会话事件与阶段）· `setCharacterCard(card)`（跨重建自动重放）· `setLorebook(book)` · `clearHistory()` · `close()`。
`ChatConfig` 主要字段：`provider`（内置目录：SILICONFLOW / VOLCANO / OPENROUTER / DEEPSEEK / BAILIAN，或自定义端点）· `baseUrl`（自定义端点覆盖）· `apiKey` · `llmModel`（留空=默认）· `ttsEngine`（EDGE 免费 / OPENAI_COMPATIBLE）· `ttsProvider / ttsApiKey / ttsModel / voice` · `lang` · `enableLlmCamera` / `enableLlmMove` · `contextId`（换历史段落）· `characterId` · `persona` · `historySummaryEnabled`。

**`AvatarSession`**（低阶会话，orchestrator）
`send(text, images)` LLM 回合 · `speak(text)` 纯 TTS 播报（免 LLM）· `interrupt()` · `startFaceDriving()` · `setCharacterCard(card)` · `locomotionAnchors`（`<move:>` 词表）· `actionCatalog` · `tools: ToolRegistry`（注册原生工具）· `memoryCoordinator` · `skills` · `events: SharedFlow<AvatarEvent>`（`SentenceStarted / EmotionChanged / ActionStarted / WalkArrived / ToolCallFinished / TurnCompleted / TurnFailed…`）· `phase: StateFlow<ConversationPhase>`

**多人与节目编排**（orchestrator）
`RoundtableSession`（多会话路由 + 发言令牌 + 圆桌导演）· `TalkShowEngine`（脱口秀轮次引擎）· `DebateEngine`（辩论赛赛程引擎）

**记忆 / 人物卡 / 工具**（orchestrator）
`MemoryStore` / `RoomMemoryStore` · `MemoryCoordinator` · `RelationshipStore` · `CharacterCardParser` · `LorebookParser / LorebookMatcher` · `ToolRegistry` / `AgentToolCatalog`

**适配器**（adapter）

- LLM：`OpenAiCompatibleLlmAdapter(baseUrl, key)` —— 任何 OpenAI 兼容端点
- TTS：`EdgeTtsAdapter()` 免费 · `OpenAiCompatibleTtsAdapter(baseUrl, key)` 硅基流动 / OpenRouter 等 · `VolcanoEngineTtsAdapter(key)` 火山 seed-tts · `BailianTtsAdapter(key)` 阿里云百炼
- ASR：`OpenAiCompatibleAsrAdapter(baseUrl, key)` · `BailianAsrAdapter(baseUrl, key)`
- 向量：`OpenAiCompatibleEmbeddingAdapter`（长期记忆检索，可缺省）

## Demo 与示例应用

Demo APK 里有五个页面，从抽屉菜单切换：

- **`MainActivity`** —— 主界面，默认场景是梦境卧室：语音输入（按住说话 / 连续聆听 / 系统 ASR）、视频通话模式（摄像头注视 / 动作模仿 / 表情跟随）、技能（猜拳 / 看这边 / 模仿我）、场景切换与家具交互、道具与活动、VFX、手柄控制（坐下 / 躺下 / 用道具等由 LLM 工具触发）、画质与渲染风格（PBR / MToon）设置、人物卡与世界书、长期记忆、对话历史
- **`SimpleDemoActivity`** —— 本 README 的最小接入对照样例（约 200 行，只 import SDK 公开 API）
- **`MultiAvatarActivity`** —— 多虚拟人舞台：双人圆桌对话 + 团播演出
- **`DebateActivity`** —— 4v4 辩论赛
- **`TalkShowActivity`** —— 双人脱口秀直播

```bash
./gradlew :app:assembleDebug      # 产物 app/build/outputs/apk/debug/AIAvatar-v<版本>-debug.apk

adb shell am start -n com.neethu.aiavatar_sdk/.SimpleDemoActivity
adb shell am start -n com.neethu.aiavatar_sdk/.multiavatar.MultiAvatarActivity
adb shell am start -n com.neethu.aiavatar_sdk/.debate.DebateActivity
adb shell am start -n com.neethu.aiavatar_sdk/.talkshow.TalkShowActivity
```

**签名打包**：在仓库根目录放一个 `keystore.properties`（四行：`storeFile` / `storePassword` / `keyAlias` / `keyPassword`，文件与密钥库都被 .gitignore 排除），`./gradlew :app:assembleRelease` 即产出正式签名的 `app/build/outputs/apk/release/AIAvatar-v<版本>-release.apk`；没有该文件时自动回落 debug 签名，克隆即跑。正式签名一经上架请永久保管密钥库——签名变了无法覆盖安装。

## 文档

`docs/` 收录各功能的设计方案与真机验收记录（中文），与本次更新相关的入口：

| 主题 | 文档 |
|---|---|
| 行内标签可靠性 | [inline-tag-reliability.md](docs/inline-tag-reliability.md) |
| 走动 / 碰撞 / 场景接入 | [locomotion-feasibility.md](docs/locomotion-feasibility.md) · [collision-feasibility.md](docs/collision-feasibility.md) · [dream-bedroom-integration.md](docs/dream-bedroom-integration.md) |
| 道具 / 配饰 / VFX | [prop-system-feasibility.md](docs/prop-system-feasibility.md) · [accessory-feasibility.md](docs/accessory-feasibility.md) · [vfx-feasibility.md](docs/vfx-feasibility.md) |
| 多虚拟人 / 团播 / 脱口秀 / 辩论 | [multi-avatar-feasibility.md](docs/multi-avatar-feasibility.md) · [multi-dance-feasibility.md](docs/multi-dance-feasibility.md) · [talkshow-feasibility.md](docs/talkshow-feasibility.md) · [debate-feasibility.md](docs/debate-feasibility.md) |
| 酒馆资产 / 灵伴 / 记忆 | [tavern-companion-feasibility.md](docs/tavern-companion-feasibility.md) · [memory-feasibility.md](docs/memory-feasibility.md) |
| PICO 4 XR | [xr-openxr-feasibility.md](docs/xr-openxr-feasibility.md) · [xr-app-feature-port-plan.md](docs/xr-app-feature-port-plan.md) |
| 手柄 / 智能体化 | [gamepad-control-feasibility.md](docs/gamepad-control-feasibility.md) · [agent-feasibility.md](docs/agent-feasibility.md) |
| 上手指南 | [project-guide.md](docs/project-guide.md) · [dev-onboarding.md](docs/dev-onboarding.md) |

其余为架构交接、调试协议等维护者文档。

## 参考项目与致谢

本项目的实现大量受益于以下开源项目与资产来源：

**渲染与模型格式**

- [Filament](https://github.com/google/filament)（Google）— PBR 渲染引擎，`:corelib` 的渲染底座
- [three-vrm](https://github.com/pixiv/three-vrm)（pixiv）— VRM 运行时语义的参照实现（表情权重、hips 拖拽、视线等行为对齐），MToon 卡通着色器亦以其渲染结果为对齐基准
- [VRM](https://vrm.dev/)（VRM Consortium）— 开放 3D 虚拟人模型格式与 VRMA 动画规范
- [OpenXR](https://www.khronos.org/openxr/)（Khronos Group）— XR 开放标准与官方 OpenXR loader，`:avatar-xr` 的运行时底座

**编排与「生命感」算法**

- [AIRI](https://github.com/moeru-ai/airi)（moeru-ai）— 对话编排与微动作算法的参照实现：流式断句、元音口型驱动、眼球 saccade、系统提示词组装等多处逐常量移植，口型标定 profile 直接复用

**AI 服务与协议**

- [edge-tts](https://github.com/rany2/edge-tts) — Edge-TTS 免费语音合成协议的开源实现，`Sec-MS-GEC` 鉴权算法的对齐来源
- [SillyTavern](https://github.com/SillyTavern/SillyTavern) — 人物卡（Tavern Card）格式定义；内置预置卡含官方 5 张（[SillyTavern-Content](https://github.com/SillyTavern/SillyTavern-Content)）

**端侧感知**

- [MediaPipe](https://developers.google.com/mediapipe)（Google）— 手势 / 人脸 / 姿态 Landmarker，猜拳判定、看这边、动作模仿的感知底座

**动作与道具资产**

- [Mixamo](https://www.mixamo.com/)（Adobe）— 内置 VRMA 动画库的原始动作来源（FBX → VRMA 转换）
- [Kenney](https://kenney.nl/) — Furniture Kit 中的 CC0 家具用作部分内置道具（其余道具为程序化生成，同样以 CC0 提供）

以及 Kotlin Coroutines / Jetpack Compose / OkHttp / Room 等开源基础设施——一并致谢。

## License

[Apache License 2.0](LICENSE)
