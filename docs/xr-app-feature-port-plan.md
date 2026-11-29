# 手机应用功能移植到 PICO 4 XR：落地方案

> 调研日期：2026-11-14。本文是实施设计，不表示新功能已实现或已验收。范围以本仓库当前代码和现有真机记录为准；底层 XR 渲染方案与历史测量见 [xr-openxr-feasibility.md](xr-openxr-feasibility.md)，若历史阶段记录互相矛盾，以代码、最新带日期的实测证据及后续复测为准。

## 1. 结论与目标

保留现有 **`:xrapp` 独立 APK + `:avatar-xr` 原生 OpenXR 宿主**，继续复用已有 SDK；将手机 app 内真正跨端的配置、资料库和业务用例抽到新的 Android library `:avatar-companion`，由手机和 XR 各自装配。手机 Compose 页面、XR 空间界面、设备输入和宿主生命周期各自独立。**`:xrapp` 不依赖 `:app`，共享库也不反向依赖任一 application。** 不引入 Unity 或 Spatial SDK 重建工程。

首个可用版本覆盖：AI 配置、人物卡与模型切换、世界书、对话上下文、拟人感、动作和表情；PICO 4 手柄可完成常用操作，复杂文字及文件输入有经过真机验证的路径。先建立可交互面板及跨端服务，再逐项接入，避免在 XR 中复制手机 Activity。

**默认产品决策**：手机和头显资料独立；先支持头显本地配置/内置资料，随后提供用户主动执行的版本化导入导出，默认不包含密钥。不预设实时同步，也不把同名 preferences 当成共享存储。首版不承诺手机所有功能逐项平移；第 3 节列出本次范围与明确延后项。

## 2. 现状与证据

| 层次 | 已有能力 | 本次差距 |
|---|---|---|
| 构建 | [settings.gradle.kts](../settings.gradle.kts)、[xrapp/build.gradle.kts](../xrapp/build.gradle.kts) 已分 `:app`、`:xrapp`、`:avatar-xr`、`:corelib`、`:avatar-orchestrator`；XR 是 arm64、独立 applicationId | 目前 XR 构建从手机 assets 复制一个 VRM 和少量动画；需要可维护的公共资产供应及角色目录 |
| 会话 | [XrBrainHost.kt](../xrapp/src/main/java/com/neethu/aiavatar_xr/XrBrainHost.kt) 已构造 `AvatarSession`、云 ASR、LLM/TTS、动作工具；SDK 有人物卡/世界书解析和 Room 历史 | XR 当前 session 未注入持久化 store、memoryStore、relationshipStore，历史默认在进程内；装配与 prefs 映射和手机重复，卡、书、上下文等手机应用层编排还未接到 XR |
| 设置与数据 | [AiChat.kt](../app/src/main/java/com/neethu/aiavatar_sdk/AiChat.kt)、[MotionSettings.kt](../app/src/main/java/com/neethu/aiavatar_sdk/MotionSettings.kt)、[CardLibrary.kt](../app/src/main/java/com/neethu/aiavatar_sdk/CardLibrary.kt)、[LorebookLibrary.kt](../app/src/main/java/com/neethu/aiavatar_sdk/LorebookLibrary.kt) 包含手机规则和持久化；[XrAiPrefs.kt](../xrapp/src/main/java/com/neethu/aiavatar_xr/XrAiPrefs.kt) 当前只读 AI 键 | 手机与 XR 的 `demo_settings` 虽同名、部分键相同，但应用沙箱独立；文件和 Room 也不共享。XR 保存后，部分构造时快照及适配器需要重建 |
| XR 交互 | [SubtitlePanel.kt](../xrapp/src/main/java/com/neethu/aiavatar_xr/SubtitlePanel.kt) 将 Canvas 写入 Surface，经 OpenXR quad 合成；手柄、PTT、位置操作等已有入口 | 字幕是单向文本绘制，**没有通用控件、射线命中、焦点或键盘**；不能直接认定可交互设置页已存在 |
| 动画与角色 | [MainActivity.kt](../xrapp/src/main/java/com/neethu/aiavatar_xr/MainActivity.kt) 当前加载固定 VRM；[XrCommands.kt](../xrapp/src/main/java/com/neethu/aiavatar_xr/XrCommands.kt) 已有动作入口 | `play_anim` 当前走 idle 动画路径；corelib 已有 `playVrmaAnimation(loop=false)`，但 XR 需接线并验证自然播完后的恢复；切模型需处理异步资源、会话绑定与回滚 |

[CardBindings.kt](../app/src/main/java/com/neethu/aiavatar_sdk/CardBindings.kt) 已定义卡与模型、音色、开场白绑定；世界书优先级为**当前卡绑定 > 全局书**，并受总开关控制。导入卡时提取内嵌世界书并绑定；卡绑定字段为空时沿用全局值。保留这些行为以及原人物卡字节，不重新发明数据语义。[MotionSettings.kt](../app/src/main/java/com/neethu/aiavatar_sdk/MotionSettings.kt) 当前拟人感范围是呼吸、视线微动和眨眼，不等于手机全部自主行为。

现有记录显示 PICO 上曾创建字幕 quad、跑通云对话；记录同时保留手柄/手势互斥、视觉与性能、VAD、手机回归等待复验项，不能视为完整验收（见 [既有报告的最新回填](xr-openxr-feasibility.md#佩戴回归攻坚2026-11-1314用户佩戴首日反馈)）。先对当前提交重新构建并测量，不沿用历史 APK 的结果作为新版本证据。

## 3. 功能范围和优先级

| 功能 | 首版行为与复用点 | 平台区别/验收重点 |
|---|---|---|
| AI 配置 | 服务商、模型、自定义地址、LLM/ASR/TTS、音色、各服务 Key；抽取 `AiChatPrefs` 规则和公共会话配置工厂 | XR 写自己的设置；云 ASR 优先，系统 ASR 能力不足时显示原因。敏感字段遮罩；保存后明确重建生效并显示失败 |
| 人物卡和切换人物 | 列表、激活/取消、导入、卡绑定模型/音色/开场白；复用 parser/store 及现有绑定规则 | 卡与模型是不同实体：切卡可按绑定切模型，缺失模型时提示并保持当前稳定状态，不静默换错人 |
| 世界书 | 导入、列表、全局/卡绑定、开关、删除；复用解析及匹配 | 正确保持绑定书优先级和重启恢复；删除关联书时清理引用 |
| 对话上下文 | 新建、选择、查看和删除历史，当前会话切换；复用 orchestrator 的 Room 历史和 session | 沿用手机规则：切卡或取消激活会清当前历史（无会话时延迟），不是自动新建 context；LLM 服务商/模型身份变化会新建 context，语音或 Key 变化不轮换；切换不得串写历史或触发误发 |
| 拟人感 | 呼吸、视线微动、眨眼及当前手机参数，支持开关、实时调整与重启恢复 | 先走 `AvatarSession.applyLivenessSettings`，无 session 的 fallback 能力逐项验证；被 XR 相机/注视驱动覆盖的参数必须标明不支持或修复 |
| 动作/表情 | 目录选择、预览、停止/恢复；表情清除；动作单次/循环语义明确 | 需补单次动作完成和恢复、对话动作/手动动作优先级；手动表情走 FaceDriver 时避免被自动驱动覆盖 |
| 不在首版 | 多人场景、全部手机专有工具、手机相机追踪、自动后台同步、商店发布 | 按平台能力和需求后续单列，不以手机界面中存在为隐式承诺 |

首版资料与模型的**导入方式是验收门槛**：先验证 PICO 上 Android 文件选择器/系统键盘在当前沉浸 Activity 的可达性和返回生命周期；若不可用，提供经过验证的头显本地配套导入途径（例如用户主动从本地受控目录导入），并在界面给出操作路径，不能只留下 adb 或无入口的规划。开发调试时 adb 可作为辅助，但不计入普通用户验收。

## 4. 模块划分与依赖

```text
:app (手机 Compose、权限、文件选择器、Activity 装配)
      └─────┐
            ▼
:avatar-companion (新增：跨端用例/数据模型/仓储契约 + Android 存储适配)
            ▲                      │
      ┌─────┘                      ▼
:xrapp (XR 面板/输入/生命周期)  :avatar-orchestrator → :avatar-ai-adapter
      ├── :avatar-xr (OpenXR JNI/会话/输入/合成层)
      └── :corelib (Filament/模型/动作/表情)
```

- **新增 `:avatar-companion`**：Android library（当前 SDK 已是 Android，首版不强行做 KMP）。只暴露稳定业务接口、状态和结果：AI 配置及校验、卡/书库、卡绑定、上下文用例、拟人设置、会话装配策略。Android `SharedPreferences`/filesDir 适配可先同模块分包；若后续确有多个存储后端再拆分。保持现有 preference 键、默认值、卡/书数据格式和 Room schema，先迁移代码位置，不擅自迁移用户数据。
- **保留 `:avatar-orchestrator` / `:avatar-ai-adapter` / `:corelib`**：分别负责会话/资料解析与历史、服务适配、渲染与动作；不将具体 XR UI 或手机 Activity 放入 SDK。已有的 parser、Room、drivers 直接复用，避免复制。`:corelib` 现有 Android/Compose 等依赖不等于 UI 可跨端复用，不在本任务中承诺彻底去 Android 化。
- **`:app`**：保留 `DemoUiState`、Compose 页面、手机权限/选择器，把持久化和业务联动逐步改成调用共享用例；不跨应用访问私有目录。旧版单 Key、baseUrl 和火山双 Key 拆分迁移须原样保留并用旧数据验证。
- **`:xrapp`**：保留 `MainActivity`、`XrBrainHost`、空间面板导航、手柄、权限/输入以及 XR 专属 `XrAnchorBook`；读取共享服务并负责生命周期。`:avatar-xr` 仅提供与 OpenXR 相关的通用宿主能力，不认识人物卡或 AI 配置。
- **公共资产**：增设独立共享 assets 源目录/资源打包模块，并明确授权、清单及体积预算；先让两端构建产物引用同一正本。避免长期由 `xrapp` 指向 `app/src/main/assets`，但不把大型二进制复制成两份源码。具体收录以角色卡的绑定和 XR 性能实测为准。

### 拆取顺序与契约

1. 从 [AiChat.kt](../app/src/main/java/com/neethu/aiavatar_sdk/AiChat.kt) 拆出配置模型、校验、prefs 编解码和 provider/TTS 解析；对照 `XrAiPrefs` 同键同默认值做兼容测试。由平台能力对象决定 ASR 可用性；保留 XR 锚点在 XR 自己的存储中。逐步抽取手机会话工厂与 `XrBrainHost` 重复映射，不把平台专有工具注册一并搬走。
2. 将 `CardLibrary`、`CardBindings`、`LorebookLibrary`、预置卡读取中可共享的存储/规则迁出；暴露 `Flow` 状态和明确的成功/缺文件/解析失败结果。仍使用原有文件名、索引和绑定，先做手机行为等价回归。
3. 抽出 `SelectCharacter`、`SelectContext`、`UpdateAiSettings`、`UpdateLiveness` 等用例；UI 只发意图并观察状态，不直接持有另一端 Activity、Compose state 或 OpenXR 对象。历史/记忆以现有 Room 与 session 接口为正本。保留上表手机的 context/清历史语义；按人物隔离历史属于后续产品决策，不能仅依赖 Room 行上的 characterId。RoomConversationStore 有异步写和内存镜像，切换需明确等待/停止顺序，并测试进程中断。
4. 复用已有 `AvatarActor` 与 XR `XrMountActorBridge` 为宿主边界注入模型、表情及动画操作；共享业务层不持有 Filament Engine、GL context、Android View 或 OpenXR handles。

## 5. XR 空间面板方案

### 5.1 先做技术验证，再固定实现

> **POC 已结题（2026-11-14，真机全项通过）**：技术路线定案 = OpenXR quad + Android Surface + Android View 离屏渲染 + aim pose 射线触摸注入；系统 IME 在面板 View 上不可达，文本输入走内置键盘；PICO neo3 runtime 的 thumbstick Vector2f 通道级缺陷以标量分量兜底。结论、验收矩阵与平台坑清单见 [xr-ui-panel-poc.md](xr-ui-panel-poc.md)。

首选沿用项目已跑通的 **OpenXR quad + Android Surface** 路线，做独立可交互面板层：在合成层展示渲染的 UI，在 XR 输入侧把手柄 aim pose 射线与面板平面求交，转换为面板像素坐标，交给 UI 输入桥。先做一页含按钮、滚动、滑块、文本框、中文和焦点的最小 POC。`SubtitlePanel` 的 Surface 生命周期经验可复用，不能把其 Canvas 文本绘制等同于可点击面板。

UI 技术以 POC 决定：优先验证 Android View/Compose 离屏渲染到 Surface、触摸事件、输入法与无障碍焦点在 PICO 当前系统上的实际可行性；Compose 不能假设在任意 Surface 上天然可交互。若输入法/焦点桥不可用，先做原生绘制控件加头显内虚拟键盘，或使用经验证的系统输入流程。备用方案是 Filament 场景内纹理面板；两种方案都必须独立完成射线命中和输入，而不是认为 quad 自动提供交互。[OpenXR 规范](https://registry.khronos.org/OpenXR/specs/1.1-khr/pdf/xrspec.pdf) 将 quad 定义为带物理尺寸的显示层，应用仍需自行建立交互。

POC 过关标准：佩戴态两眼清晰，中文可读；控制器射线能选、点击、拖动/滚动；文本输入、删除、密码遮罩可用；Home/恢复、session 重建及 Surface 销毁无卡死/崩溃；未聚焦时不继续向失效 Surface 写入；与字幕及人物同时显示时性能满足第 8 节门禁。记录设备 OS、APK commit、Surface 实际尺寸和失败原因后决定技术。

### 5.2 导航与输入仲裁

- 面板默认世界锁定在用户前方适中距离，支持重新定位和关闭；距离、字号、角尺寸由 PICO 4 佩戴测试确定，不把某个猜测值写成硬规范。分为「对话」「人物」「动作/表情」「设置」，设置内再分 AI、世界书、上下文、拟人感。字幕保留独立轻量展示，可折叠。
- 手柄选择、返回、滚动与输入提示必须可见；面板打开且射线命中时，触发键优先给 UI，不能同时执行场景放置/走动或 PTT；关闭/丢焦点时清除捕获状态并恢复原映射。当前 A/B/X/Y 用于 PTT，握把加扳机用于走动/重置；整个按下至释放手势须捕获，先审计 [XrInteraction.kt](../xrapp/src/main/java/com/neethu/aiavatar_xr/XrInteraction.kt) 和 native action 绑定，选择不冲突的菜单入口，不在设计文档虚构空闲按键。一个 interaction profile 的建议绑定需合并维护，避免覆盖已有绑定（既有真机问题见历史记录）。
- 首版手柄为必需输入；手部追踪属于增强项，运行时探测并可关闭，不依赖 PICO 4 Ultra 专属交互配置。文本、文件选择、权限弹窗以及返回沉浸状态必须真机贯通。
- UI 状态独立于 XR session：渲染 Surface 重建时重建视觉资源并恢复页面/未提交内容；停止绘制、释放 surface 与 OpenXR session 的顺序遵守当前字幕实现及真机验证。网络、文件 IO 和模型加载不得阻塞帧循环。

## 6. 状态、切换和数据安全

### 6.1 保存与生效

把配置变更分成三类：①拟人感等可热应用；②服务商、模型、Key、TTS/ASR 等需重建适配器或 `AvatarSession`；③资源/角色切换需重新装载。UI 显示“已保存 / 正在应用 / 已生效 / 失败及原因”，不以写入 prefs 冒充生效。保存时先校验和生成不可变配置快照；异步应用串行化并带 generation ID，旧结果不得覆盖新选择。重新建立会话时，除手机既有规则要求 LLM 服务商/模型身份变更新建 context 外，保留选定 contextId、卡、世界书和需要的历史订阅；停止录音/播放，取消或等待当前回合后关闭旧 session，释放旧队列与观察者，避免旧回调写新会话。失败时保留上一次可用会话及配置或明确恢复旧配置，提供重试。

### 6.2 人物切换事务

1. 检查卡可解析、绑定的模型/音色/书存在且兼容，缺失时提示选择替代或取消；不要先销毁当前人物。
2. 在合适线程准备模型和动画（现有 XR 异步资产加载尚未接线，导入文件的 mount 加载入口还需实现或验证；Filament/GL 操作遵守现有宿主线程约束），显示加载状态、禁止重复提交；为异步加载及取消设代次。
3. 准备成功后在安全帧边界提交 actor/驱动绑定、卡 prompt、世界书、音色、开场白及当前 context 的一致快照；按手机既有语义清当前历史，中止旧轮次与旧回调。重算模型尺度、地面和映射，更新 FaceDriver 表情词表并重绑 actor。开场白只按显式激活策略触发，重建 session 不重复触发。
4. 成功后释放旧模型与驱动；失败或取消则清理新资源、恢复旧角色/会话及当前选择，提示原因。验证连续切换、快速连点、Home、内存不足和资源缺失。禁止旧模型先销毁后失败变黑屏。

双模型并存可能超过 PICO 内存，POC 应测量峰值；若无法同时准备，先验证资源、保存可恢复状态，采用受控卸载/加载，并准备可用默认模型及明确错误页，不能承诺无缝回滚。

### 6.3 数据与导入导出

- `com.neethu.aiavatar_xr` 与手机包是两个 sandbox，即便在同一 Android 设备也无法因 prefs 同名自动共享；不同设备更不会自动同步。首次进入展示当前配置/资料状态与配置入口。
- 一期保持各自数据；二期设计显式导出包，包含 `schemaVersion`、资源清单、稳定 ID、卡/书原文件与绑定、用户选择的设置及可选历史。模型文件体积大且可能有授权限制，按用户选择单独打包或提示缺失；导入先检查版本、大小、路径穿越、完整性和引用，再预览冲突并由用户选择跳过/重命名/覆盖，临时目录写入并在校验通过后提交，失败保留原数据。
- API Key 默认不导出、不写日志/截图或崩溃信息；如未来支持传输凭据，单独设计用户明确选择、加密、传输和清除机制，不复用普通资料包。当前 prefs 中 Key 以现有实现存储，迁移时避免扩大暴露；发布前单独评估 Android Keystore 等安全存储、备份和密钥迁移。
- 聊天历史和人物卡可能含私人内容，导出应明确勾选范围。跨设备持续同步、冲突合并及网络配对不在首版；默认离线本地保存不代表数据自动备份。

## 7. 阶段计划与交付

工时为粗估人日（1 人、已有工程经验，不含外部服务/设备等待），阶段可根据 POC 与真机结果调整，不是承诺。每阶段结束均保留可运行 APK；失败时保留前一阶段状态。

| 阶段 | 任务与主要落点 | 出口 | 粗估 |
|---|---|---|---:|
| 0 基线及交互 POC | 复跑当前构建与已有测试；PICO 4 佩戴测帧率、字幕和输入；完成 §5 的面板/键盘/导入技术验证 | 记录 commit、设备 OS、真实可用输入与性能；明确 UI 路线和失败退路；旧阻塞列清 | 3–5 天 |
| 1 共享业务抽取 | 新建 `:avatar-companion`；迁 AI 配置、拟人设置、卡/书/绑定及会话装配可复用部分；手机端改用新接口 | 手机现有用户数据、默认值和行为不变；模块依赖无环，单测及手机回归通过 | 5–8 天 |
| 2 XR 面板及 AI 设置 | 面板导航、手柄仲裁、文本/Key、权限；接共享设置及可观察的保存/重建 | 头显无需 adb 可配 AI 并完成 ASR→LLM→TTS；重启仍生效，失败可恢复 | 5–8 天 |
| 3 角色、世界书、上下文 | 公共资产目录、导入、人物列表及事务式切换；绑定和世界书；Room 上下文选择 | 两个人物及两个上下文反复切换、重启和缺失资源回退；书优先级正确 | 6–10 天 |
| 4 拟人感、动作表情 | 接实时设置与驱动；接入已有非循环播放、验证自然结束恢复与表情优先级；动作资产目录 | 呼吸/视线/眨眼、表情、一次动作和循环动作真实生效；对话和打断不抢占错误 | 4–7 天 |
| 5 导入导出及整体验收 | 完成 §6.3 的资料包；PICO 4 长时测试、性能和手机回归；整理操作文档 | 首版验收矩阵全绿，未完成项记录及关闭对应入口 | 4–7 天 |

合计约 **27–45 人日**，依赖 POC 成功、已有资产可用、云服务稳定；首次 XR UI 输入法或模型生命周期改造若失败需重新估时。2–4 可在共享契约稳定后并行，但角色切换与会话重建的修改须由同一负责人协调。

> 进度（2026-11-14）：阶段 0 面板/键盘 POC 与阶段 1 共享业务抽取（新增 `:avatar-companion`）已完成，POC 结论见 [xr-ui-panel-poc.md](xr-ui-panel-poc.md)，阶段 2 可直接开工。阶段 0 尚未实测项：佩戴态 p95 帧率正式采样、系统文件选择器可达性——并入阶段 2 首日补测。

> 进度（2026-11-15）：阶段 2 XR 面板及 AI 设置**施工完成**（分片 1-5 代码 + 分片 6 收尾 + 评审修复，至 xrapp `ee0736391`；结题报告 [xr-stage2-panel-navigation.md](xr-stage2-panel-navigation.md)），APK adb 安装 PICO 4（PA8110MGGC170339G）装机冒烟全过；**佩戴验收待人工**（设备未佩戴，未验项一律 needs-wearing 不判 fail，复验清单见下与结题报告 §5）。**已验**：panel 冒烟矩阵全通过（`panel page` 四页数字/中文/越界 clamp、`form` 五字段读写与 Key 恒遮罩回显、`save`→SAVED→APPLYING→APPLIED 代次推进、`status` 四态行、open/close/toggle/place 原子命令不回归）；保存生效链代次语义（同签名保存 contextId 不变；改服务商→`rotated=true`+新 contextId 在 panel status 与 state stores 行双可见）；§6.1 取消在途回合（对话/TTS 播放进行中 `panel save`：旧回合打断、无迟到回调串写、新会话续聊正常，state/字幕双确认）；端到端（计划 §7 阶段 2 行出口）：改服务商重建用新端点（DEEPSEEK→SILICONFLOW 首轮 LLM→TTS 对话+回切续聊）、重启 APK 同配置生效且 contextId 延续、无 Key=「大模型 Key 未配置(demo_settings/CUSTOM),纯 TTS 会话」可理解提示+`send_chat` 明确拒绝、六把 Key 明文全程 logcat 零命中；连按 `panel save` 三轮×3 全串行无并发重建（gen 单调）。**未验（佩戴态门禁：XR session 未出帧，面板打开被「尚无头部位姿」拒绝；结论一律 needs-wearing，不判 fail）**，佩戴复验清单（操作步骤 + 判定标准）：

1. **面板打开与可读性**：佩戴后握把单独长按 600ms（或 `panel open`）打开面板——判定：双眼清晰、中文可读，1024×640 quad、密度钉 160dpi 的字号不因佩戴态变化；`panel place` 重新布置后同样可读。
2. **页签与手势不回归**：`panel page` 四页签 + 面板内点按页签栏切换、扳机点按按钮/编辑框、摇杆滚动设置页长内容、握把长按开合连续 5 次——判定：无卡死、无「重开首按被吞/幻影 UP」僵尸手势（分片 2 复位逻辑）、关闭后场景放置/走动/PTT 恢复原映射；键盘随焦点显隐不闪烁（若闪烁按退路回退常驻）。
3. **APPLYING 内连按 save 的 busy 拒绝回显可见**（adb 广播间隔 > 链时长 ~100-200ms 且主线程串行处理，三连发/并发三发均错过窗口；busy 闸语义由 XrApplyStatusTest JVM 锁定）：佩戴态手指快速连按「保存并生效」——判定：第二次按下的回显/状态行出现「AI 配置保存被拒：正在应用上一次配置，稍后再试」，且不产生并发重建（gen 单调）。
4. **§8 性能采样最终档**：面板关（基线）与面板开+设置页操作两档各 ≥60s——判定：面板开 p95 帧时间增量 ≤ 基线 10% 且不推过刷新周期（xr_frame.cpp 帧统计、UiPanel 绘制耗时 UI-PANEL 日志、AVATAR-FPS）；p95 增量与跳帧如实记录，不以平均 FPS 宣称达标；与分片 2 初采样（被佩戴门禁阻塞，无数值）对照说明。
5. **文件选择器佩戴态弹窗可见性**：佩戴态 `panel probe`——判定：系统文件选择器在头显可见可操作、返回后宿主与 XR session 存活（发起与 CANCELED 返回、宿主存活的未佩戴取证已归档，见 [xr-ui-panel-poc.md](xr-ui-panel-poc.md) §2 探针行）。

证据：XR_CMD 冒烟日志（logcat tag `AvatarXR`，2026-11-15）、本文 §8 所列门禁基线与结题报告（分片/commit/验收矩阵/平台坑全量记录）。

> 进度（2026-11-15）：阶段 3 角色、世界书、上下文**施工完成**（分片 1-5 代码 + 评审修复，至 xrapp `caed51878`；结题报告 [xr-stage3-characters-lorebooks-contexts.md](xr-stage3-characters-lorebooks-contexts.md)），**佩戴验收待人工，真机冒烟 blocked——设备 PA8110MGGC170339G 整个验收窗口不可达（adb 列表空/WiFi 与全网段 5555 全拒/mDNS 无服务/USB 无设备/10×30s 重试无果，环境事实非产品缺陷）**。复跑清单 out/xr-s0/xr-stage3-smoke-replay.md（六步完整命令+预期日志标记）与夹具 out/xr-s0/stage3-cards/（两卡+坏卡+同关键词双书+缺失模型绑定注入脚本，均已本地校验）就绪，设备恢复后按清单补跑；补跑前本表阶段 3 行出口判据（两卡两上下文反复切换/重启/缺失资源回退/书优先级）的真机半边一律未验，§6.2 双模型内存峰值无实测数字（dumpsys meminfo 采样命令已备入清单，未执行，当前实现为受控卸载/加载非双模型并存）。**已验**：自动化门禁绿——每分片编译+目标单测（分片级 56/12+12、17+17+23、12、24+24 全绿），收片实跑 `:xrapp:testDebugUnitTest --rerun-tasks` 221 tests / 0 failures / 0 errors（17 类，含评审修复新增 2 例）；§6.2 四步事务语义状态机转移由 XrCharacterTxTest 17 例锁定（认领先行/校验四臂/AWAIT 选替代/voice 后置持久/失败臂统一），书优先级回显口径（总开关→卡绑定>全局）与 `lore global null` 解绑写法由 XrPanelLoreCmdTest 24 例锁定，切卡清历史为 activate 覆写式语义（JVM 层锁代码路径，真机对拍未执行）；评审 13 条（5 medium+8 low）修复 4 条 medium（导入书即生效/装载拒绝即时出口/activate 失败臂/初始加载窗口闸），余 9 条登记结题报告 §7。**未验（真机）**：人物族/世界书族/上下文族冒烟、重启恢复、坏卡拒绝、Key 明文 grep、内存峰值，佩戴态全部（结题报告 §5 清单：视觉清晰度/射线手感/切换观感/会话帧况/开场白呈现）。

## 8. 测试与验收

### 自动化及构建门禁

- 基线和每阶段至少执行 `./gradlew :xrapp:assembleDebug`、`:app:assembleDebug`，及受改动影响模块测试；本方案涉及共享设置/业务时执行 `./gradlew :app:testDebugUnitTest :xrapp:testDebugUnitTest :avatar-orchestrator:testDebugUnitTest :corelib:testDebugUnitTest :avatar-xr:testDebugUnitTest`，以实际 Gradle task 是否存在为准，记录失败而非当作通过。
- 关键行为测试：旧 prefs/卡索引默认值与新读写兼容；卡绑定 > 全局书；导入损坏/缺失/冲突及回滚；两个 context 的历史隔离、切卡清当前历史及模型身份切换新建 context；快速切换和过期异步回调；session 重建保留卡/书/context；动作完成后恢复；表情手动与自动仲裁。设备特有行为不以 JVM 单测代替。
- 构建依赖检查：`:xrapp` 不依赖 `:app`，`:avatar-companion` 不依赖任一 application、XR native 或手机 UI；手机原有 APK 数据不因模块移动被重置。

### PICO 4 佩戴实测

每条记录 APK commit、设备型号/OS、操作、观察结果与日志/截图证据；截图无法捕捉 XR 合成层时记录限制并以佩戴观察或设备可用的捕获方式取证，不把黑屏截图当作视觉通过。

| 场景 | 通过条件 |
|---|---|
| 启动与面板 | 冷启动、Home/恢复各 5 次；面板和字幕可见、文本清晰，关闭恢复场景操作；无崩溃、无卡死、无错误触发 |
| AI 配置与对话 | 无 Key 有可理解提示；配置服务商/Key 后正常 ASR→LLM→TTS；错误 Key/断网可重试；重启后同配置生效且 UI/日志不泄露 Key |
| 人物/书/上下文 | 两卡绑定不同模型、音色、书，配合两个 context 反复切换并重启；验证实际 prompt/书匹配、切卡清历史及 context 不串；坏文件、模型缺失、取消加载仍可用 |
| 拟人/动作/表情 | 调参可见且重启恢复；单次动作播放完成回到预期状态，循环可停；手动表情在讲话、切换、清除后符合优先级 |
| 输入及数据 | 手柄点击/拖动/滚动、文本输入、文件导入和返回 XR 全通；资料导出再导入且冲突/失败不破坏原数据，默认不含密钥 |
| 稳定性及性能 | 连续对话、反复开关面板和切换角色至少 30 分钟；记录帧率、帧时间、丢帧、内存峰值和温度/降频、音画同步；不应发生持续掉帧、OOM、音频队列/麦克风泄漏 |

性能目标按**设备当前显示刷新周期**制定：以同一设备、同一 OS、佩戴、同一场景和模型采集阶段 0 无面板基线；新增面板关闭/打开、角色切换峰值分别采样不少于 60 秒，比较帧时间分布及 missed frame。目标为常态可维持运行时显示节奏，面板带来的 p95 帧时间增加不超过基线 10%，且不能将 p95 帧时间推过刷新周期；低于目标必须记录瓶颈与可复现退路（降低面板重绘/分辨率、精简模型等），不能仅看平均 FPS 宣称达标。历史报告有不同佩戴状态下性能差异，不能直接以其数字当本次验收。

### 手机回归

用原安装数据升级手机 APK：原 AI 配置、Key、卡/绑定、书、历史及拟人参数保留；切卡、书优先级、上下文、对话、模型/动作/表情正常；渲染、触摸与场景切换不回归。验证构建前后同一数据目录，禁止清数据掩盖迁移问题。

## 9. 主要风险和决策点

| 风险 | 缓解和决策时点 |
|---|---|
| 沉浸 Activity 的输入法/文件选择器不可用或破坏 session | 阶段 0 真机 POC，明确可供普通用户操作的替代路径，再开发完整表单 |
| 模型和资源切换导致 GL 线程错误或内存峰值过高 | 阶段 3 用真实 VRM 测峰值，限制并发，采用代次和安全线程；无法双缓冲时走可恢复的卸载流程 |
| 提取代码意外修改手机的旧数据和语义 | 阶段 1 保留键/格式并做旧数据回归；业务行为先测试再搬，必要时加版本化迁移及回退 |
| 配置变化或快速切换使回调/历史串线 | 统一串行化、代次、显式取消与资源释放；真机测网络慢和连续点击 |
| AI、手动表情、动画、视线控制相互覆盖 | 定义驱动优先级及释放条件；在对话中测试，而非只测静态按钮 |
| 手柄输入与既有 PTT/场景操作冲突 | 面板焦点捕获与释放、统一 action 绑定；手柄为主路径，手势降级不阻断 |
| 平台支持随 OS 和扩展变化 | 运行时枚举与降级；记录 PICO 4 实际系统，不能将 PICO 4 Ultra 的特性视为 PICO 4 已有 |

## 10. 调研依据与限制

- 仓库现有代码与真机记录见第 2 节和 [XR 可行性及佩戴回归](xr-openxr-feasibility.md)。本次为静态调研，未安装 APK、未重新执行佩戴实测或构建测试。
- [PICO OpenXR Quickstart](https://developer.picoxr.com/document/native/openxr-sdk-quickstart/) 将 PICO 4 系列列为支持设备；其当前 SDK 快速开始要求 OS 5.13.0 以上。此要求针对该版 SDK，不能直接推定现有 Khronos loader APK 的最低运行系统版本；实际以设备/loader/runtime 组合验证。
- [PICO OpenXR 发布说明](https://developer.picoxr.com/document/native/release-notes/) 说明从 OS 5.9.0 起可使用 Khronos Android loader；具体扩展必须在目标 runtime 查询，不能因为 SDK 头文件存在就认为设备支持。
- 当前 PICO 知识图谱未能查询：本机选择的图谱不存在，当前会话也未发现所需知识 MCP 工具；本文平台事实以官方资料和仓库实测为依据。需要恢复时可检查 Host 的 `pico-dev-knowledge` 连接及所选图谱，并按环境提示使用 `pico-cli doctor --fix`；不需要为本次调研配置 Spatial 或 Unity 工程。

> 进度(2026-11-28):阶段 4 拟人感、动作表情**施工完成**（五分片 s1-liveness-host/s2-smoke-cmds/s3-motion-executor/s4-panel-pages/s5-assembly-assets + 一轮评审修复；结题报告 [xr-stage4-liveness-actions.md](xr-stage4-liveness-actions.md)），四条缺环全部落地：拟人感 motion_* 七键持久化+UpdateLiveness 热应用+会话(重)建重放+模型重载呼吸重挂；一次动作 loadVrmaAnimation+playVrmaAnimation(loop=false) 自然结束由引擎 handleOneShotCompletion 接管恢复（挥手同链 playOneShotByAsset，旧 play_anim 保持挂 idle 旧语义防双入口漂移）；循环 stopVrmaAnimation(0.2f) 停止面补齐；手动表情 faceDriver.applyManualExpression 唯一仲裁入口+EmotionChanged/ActionStarted 事件观测。收口面=panel liveness/motion/expr 三族冒烟命令（白名单扩至 16 子命令）+动作表情页/拟人感子页（手指路径与冒烟共用同一套命令对象零映射）。自动化门禁绿（落档当日 :xrapp:testDebugUnitTest 实跑 301/0/0/0，21 类）；真机冒烟最终轮 14 步：12 pass/1 fail（初装模型名显示「兜底加载失败」，阶段 3 既有、非本阶段回归）/1 blocked（加载窗口闸经 XR_CMD 广播通道结构性不可达——GL 加载段主线程排队、广播 onReceive 同线程恒排到窗口后，闸语义由单测锁定，补验路径=佩戴面板手指/挥手）；评审 13 条（6 medium+7 low）修复 6 medium+2 low、余 5 low 登记结题报告 §5.1；阶段 3 遗留 #7（保存失败臂不还原卡绑定音色，带 preVoice=null 合并语义边界）与 #8（状态行渗漏，人物事务一族经 XrStatusOwner 收口）同批闭环。**佩戴验收待人工**（结题报告 §6.1：呼吸/视线/眨眼可见效果、动作回待机观感、表情观感、面板手感、挥手触发含加载窗口内被拒，needs-wearing 不判 fail）；评审修复落地于冒烟之后，六处修复面真机未复验（报告 §6.2 单列）；**本阶段全程零 commit**，全部改动以工作树收口，已统一提交 `26266e7cd`（代码）+ 文档一笔。
