# Pico 4 落地 XR:Kotlin + Filament + OpenXR 原生输出层

> 目标：戴 Pico 4 的人在彩色透视(VST)画面里看到**等身**虚拟人站在自家地板上：能走动、能对视、能语音对话，脚下有接触阴影。复用现有 corelib 渲染器(VRM/MToon/弹簧骨骼/VRMA/走动/碰撞)和 orchestrator 大脑，**不引入 Unity**。
>
> 日期:2026-11-06 · 设备基线:Pico 4(骁龙 XR2 Gen1 / Adreno 650,Pico OS 基于 Android 10 = API 29,单眼 2160×2160,72/90Hz,6DOF,彩色透视，无深度传感器)· 软件基线:Filament 1.68.3、SDK 0.1.5、全模块 minSdk 29 · 状态：S0 + P1 批次一/二与 P2 首批已落地(2026-11-12 回填;佩戴态验收与装配遗留见文末「P1 批次二与 P2 首批(2026-11-11)结果」)

---

## 0. 与 11-06 口头结论的差异

口头结论是“Filament 自带双目(INSTANCED),补 JNI 调眼矩阵”。落文档前把 AAR 和 Filament v1.68.3 头文件逐项核了一遍，主方案随之改了：

| 项 | 口头结论 | 核实后 |
|---|---|---|
| 立体方案 | INSTANCED 单遍立体 + JNI 调 `setEyeModelMatrix` | **双 View 多遍渲染**(每眼一个普通单目 View):纯 Java API,零 JNI。INSTANCED 降为 P2 条件项 |
| 改的原因 | — | `View.h` 明写立体模式**不支持后处理、阴影、点光源/聚光灯**。本项目三灯全是 SPOT,MToon 依赖调色管线，AR 落地感靠阴影，三样全撞上 |
| gltfio 预编译材质 | “头号未知数” | 已拆包：只含 INSTANCED 立体变体，**无 multiview**(§2.2)。多遍方案用普通变体，问题不复存在 |
| MToon/VFX 运行时材质 | “要 JNI 设 `MaterialBuilder::stereoscopicType`” | filamat 默认就是 INSTANCED、2 眼，无需改动;多遍方案下也用不到 |

## 1. 结论与范围

**结论：可行。工作量集中在两处，一是用 C++ 写 OpenXR 会话和帧循环(约 1.5k 行),二是在 corelib 开 4 类接缝(渲染面抽象、抽出 `tick()`、相机位姿来源、虚拟地面)。** Filament 侧要用的能力(共享 EGL 上下文、导入外部 GL 纹理作渲染目标、非对称投影、透明背景)Java API 全有(§2.1)。

| 阶段 | 内容 |
|---|---|
| S0 spike(≈6~8 人日) | 在 Pico 4 上打通 OpenXR 会话、透视和真 SDK 渲染器，出等身 VRM,72Hz、世界锁定不漂。过门禁(§7)才往下做 |
| P1 MVP(≈14~19 人日) | 放置、PTT 对话、走动(扳机指地 / 说「过来」)、对视、空间音频 v1、接触阴影、活动范围限制、调试通道 |
| P2(按需) | 手势、字幕面板、命名空间锚点、HRTF、注视点渲染，以及 INSTANCED、零等待提交等性能项 |
| P3 / 不做 | P3:多人 Stage/脱口秀上头显、坐真家具(依赖场景理解)、Quest/Android XR flavor。不做 Unity,不做 OST 眼镜 |

## 2. 已核实的事实(2026-11-06 实测)

### 2.1 Filament 1.68.3 能力(javap 拆 AAR + nm 查导出符号 + v1.68.3 头文件)

| 能力 | API(Java 可用) | 用途 |
|---|---|---|
| 共享 GL 上下文 | `Engine.Builder.sharedContext(Object)` | Filament 驱动线程的上下文与 OpenXR 绑定的上下文同属一个共享组，swapchain 纹理互通 |
| 导入外部纹理 | `Texture.Builder.importTexture(long)` | 把 OpenXR swapchain 图像(GL 纹理名)包装成 Filament `Texture` |
| 自定义渲染目标 | `RenderTarget.Builder.texture(…)`、`View.setRenderTarget` | 每眼渲染到本眼 swapchain 图像 |
| 非对称投影 | `Camera.setProjection(Projection, l, r, b, t, near, far)` | OpenXR 每眼 FOV 是四个不对称角 |
| 相机位姿 | `Camera.setModelMatrix(double[])` | 每眼位姿(已换算到世界单位) |
| 透明合成 | `View.setBlendMode(TRANSLUCENT)`、`Skybox.Builder.color(r,g,b,a)` | 背景 alpha=0,叠到透视层上。View.h 原文：带自定义 RT 的 View 不能依赖 `ClearOptions`,要用 skybox |
| 无窗口 SwapChain | `Engine.createSwapChain(w, h, flags)` | `beginFrame` 需要一个 SwapChain;真正的输出走 RT |
| GPU 栅栏 | `Engine.createFence()`、`Fence.wait`、`Engine.flushAndWait()` | 交还 swapchain 图像前确认 Filament 已画完 |
| 阴影接收面 | filamat `MaterialBuilder.shadowMultiplier(boolean)` | UNLIT 材质的输出乘阴影因子，就是 AR 隐形接影地面(Filament 材质文档写明的用途) |
| 单遍立体 | 有 `Engine.Config.stereoscopicType`、`View.setStereoscopicOptions`。`Camera::setEyeModelMatrix` / `setCustomEyeProjection` / `Engine::isStereoSupported` **只有 C++ 符号**(libfilament-jni.so 已导出，见附录 A) | 仅 P2 INSTANCED 要用，需 dlsym 小桥 |

**立体模式限制**(`filament/include/filament/View.h` @v1.68.3 原文):"Currently, the following features are not supported with stereoscopic rendering: post-processing, shadowing, punctual lights"。RELEASE_NOTES 里的立体相关条目只有 v1.42.0(初版 instanced)、v1.47.0(最多 4 眼并排)、v1.49.3(FL0 立体变体)、v1.51.8(`getEyeIndex`)、v1.57.0(材质 `stereoscopicType` 参数)。**直到 1.68.3,这三条限制都没有解除。**

### 2.2 gltfio ubershader 立体变体(拆包结论)

`libgltfio-jni.so` 里嵌着一个 zstd 归档(偏移 409472,解压后 12,005,650 字节),共 12 个材质:lit/unlit/specularGlossiness × opaque/fade/masked,外加 sheen/transmission/volume。统计结果:`GL_EXT_clip_cull_distance` 19 次，`gl_ClipDistance[0/1]` 38 次(INSTANCED 并排立体的分眼裁剪特征),`GL_OVR_multiview` 0 次。

→ **预编译 ubershader 只带 INSTANCED 立体，不带 MULTIVIEW。** 多遍方案用的是普通单目变体，不受影响。

### 2.3 仓库现状(file:line 为锚点)

| 事实 | 位置 | 对 XR 的影响 |
|---|---|---|
| 全模块 minSdk 29 | `corelib/build.gradle.kts:9-13` 等 | Pico OS(Android 10)可直接安装 |
| 唯一的原生构建是模板桩 | `corelib/build.gradle.kts:17-21,33-38`、`NativeLib.kt:9`(零引用) | NDK/CMake 环境现成;OpenXR 原生代码放新模块，不碰 corelib |
| `Engine.create()` 只有两处，没用 `Engine.Config` | `SoulLinkRenderer.kt:124`、`Stage.kt:90` | 加一个引擎注入点就能开共享上下文 |
| ModelViewer 有不绑视图的主构造 | 上游 `ModelViewer.kt:65-68`(`engine, uiHelper`) | XR 模式拿它当资产/场景容器，不调它的 `render()`,`modelViewer.renderer` 照用 |
| 每帧逻辑全部内联在 `doFrame` 里 | `SoulLinkRenderer.kt:687-825`(渲染在 `:822`) | 要抽出 `tick(frameTimeNanos)`,改由 XR 帧驱动 |
| 9 处读相机位姿 | `:232-234`(VFX 朝向)、`:3129`(手柄相对方向)、`:3217,:3588`(剖切)、`:3800-3806`(`cameraLookAt` → `AvatarController.kt:1151` → `FaceDriver.kt:347` 对视)、`:4009,:4067,:4081`(运镜) | 收口成“相机位姿来源”,XR 下返回头部位姿 |
| `surfaceView` 24 处引用，耦合很浅 | 10 处只取 `context.assets`;触摸;销毁守卫;尺寸/宽高比(运镜手势换算) | 抽一个 `RenderSurface`,约 1 人日。**✅ 批次二已落**:`internal/RenderSurface.kt` 五面接口 + `SurfaceViewRenderSurface` 单条委托;收口后行号漂移——触摸 `:1057`(注册 `:1059`)、销毁守卫 `:2833-2840`、尺寸/宽高比 `:4415,:4434,:4637,:4920,:5196`(2026-11-12 核实,以代码为准) |
| 模型被统一缩到 2 单位高 | `:1460` `transformToUnitCube`(上游 `ModelViewer.kt:246-257`,中心 (0,0,−4));代码里把 1 单位当 1 米用 | VRM 原始单位就是米，所以**米/单位 s = 1/k**(k 是单位立方缩放系数);`hipsRenderScale()`(`:2644-2659`)已能读到 k |
| 没有场景就拒绝行走 | `:2835,:2922` 返回 `NO_SCENE` | AR 没有场景 GLB,需要“虚拟地面”模式 |
| 灯光 rig 固定瞄准 (0,0.9,−4) | 常量 `:634-659`(key 光内/外锥 0.35/0.7 rad);建灯 `:931-946,:1051-1066` | 虚拟人在房间里走远会出内锥、变暗，XR 下 rig 要跟人平移。**批次二修正**:XR 默认模型为 MToon(UNLIT 类)完全无视场景灯——「变暗」对 MToon 不成立;rig 平移跟随保留,实际作用=PBR 回退(非 MToon)资产与手机端受光几何逐位一致 + 为接影定向影灯提供方向参照(见 §3.6 与文末批次二结果) |
| 后处理/调色配置 | `:1099-1182`;MToon 强制 Linear 色调映射 `:1177-1181` | 两只眼的 View 要同样配置;色彩空间见 §3.3 |
| TTS 用单声道 AudioTrack 播放 | `AudioTrackPlaybackQueue.kt:229-251`(`CHANNEL_OUT_MONO`),写循环 `:139-163` | 空间音频 v1 改立体声，按块做声像 |
| 口型驱动 FaceDriver 自带 Choreographer | `FaceDriver.kt:92-104` | 沉浸会话下 Choreographer 是否照常回调，是 spike 验证项 |
| ASR 默认走云端 | `AiChat.kt:352-366`(`AsrEngine.CLOUD`) | Pico 没有 GMS,系统识别靠不住，以云端为主 |
| 最小接入样板 | `SimpleDemoActivity.kt`(199 行，只用公开 API) | XR 宿主接大脑照抄 |
| 推 key 脚本包名写死 | `.agents/skills/push-api-keys/scripts/push_api_keys.sh:10-11` | 参数化 PKG/PREFS 即可复用 |

## 3. 关键技术决策

### 3.1 立体方案：双 View 多遍(主)

| 方案 | 做法 | 代价 | 结论 |
|---|---|---|---|
| **A. 双 View 多遍** | 两个普通 View 共用同一个 Scene,各配一台相机，各自渲染到本眼 swapchain 图像 | CPU 绘制调用 ×2,阴影图 ×2。单人、无场景时可接受 | **采用**。纯 Java、零 JNI,灯光、阴影、后处理全保留 |
| B. INSTANCED 单遍 | 一个 View 用实例化把两眼并排画出 | 要 dlsym 调 3 个 C++ 符号;不支持后处理、阴影、SPOT 光;依赖 Adreno 650 的 `GL_EXT_clip_cull_distance`(未验证) | P2,仅当实测 CPU 成为瓶颈再做 |
| C. MULTIVIEW | 纹理数组，每层一眼 | ubershader 不含 multiview 代码，得自己编 gltfio 材质 | 不做 |

方案 A 怎么给投影和位姿:`xrLocateViews` 返回每眼位姿和 `XrFovf`(四个角)。投影直接 `setProjection(PERSPECTIVE, tan(angleLeft)·n, tan(angleRight)·n, tan(angleDown)·n, tan(angleUp)·n, n, f)`;位姿是每眼相机 `setModelMatrix(映射后的眼位姿)`。不需要“头 + 眼偏移”那一套。

### 3.2 线程与帧节拍

现有不变量:SDK 状态和 Filament 引擎都归 Android 主线程(由主线程 Choreographer 驱动)。XR 不改这条，只新增一个 XR 线程专管 OpenXR:

```
XR 线程(C++,上下文 C1 常驻 current)          主线程(SDK + Filament)                Filament 驱动线程(C2,与 C1 共享)
xrWaitFrame → xrBeginFrame → xrLocateViews
→ acquire/wait 两眼图像
→ 投递 Frame{t, 眼位姿, FOV, 图像索引} ───────► tick(t):动画/弹簧/表情/走动/碰撞…
                                                设两眼相机 → beginFrame
                                                render(左) render(右) endFrame ─────────► 执行 GL 命令
                                                createFence → 交回 XR 线程
fence 等待 ◄───────────────────────────────────┘
→ release 两眼图像 → xrEndFrame(透视层 + 投影层)
```

- 所有 `xr*` 调用都在 XR 线程上，主线程只碰 Filament,两边互不越界。
- 帧请求用异步 Message(`setAsynchronous(true)`)投递，绕开同步屏障，尽量不排在普通消息后面。
- **跨上下文同步是头号技术风险。** runtime 在 C1 上插的栅栏管不到 C2 的命令流，所以交还图像前必须在 CPU 侧等 Filament 的栅栏。S0 先用最简单的 `flushAndWait` 跑通并测帧时间(主线程会被 GPU 时间阻塞);超预算就按 §10 #2 的三级退路升级。
- 批次二补充:第②级已实现为开关 `XR_FENCE_PIPELINE_LEVEL=2`(默认仍第①级)——XR 线程调 `engine.flushAndWait` 等命令流栅栏。跨线程安全性按 filament v1.68.3 **上游源码人工读核实**(仓库/gradle 缓存只有 AAR 二进制,无 C++ 源码落点;上游文件 `filament/src/details/Fence.cpp` FFence::wait 在 `mFenceLock`/`mFenceCondition` 条件变量上等待、任意线程可等,`details/Engine.cpp` 的 `flushAndWait` = driver `finish()`(OpenGL backend 执行 glFinish)+ createFence + fence.wait + purge;交接文档 2026-11-10 节载有上游行链接):纯 createFence+Fence.wait 只等命令流处理不等 GPU,故 GPU 完成语义与第①级相同,仅换等待线程。档位装配、失败降级(等待器缺失/destroyed/异常 → 该帧按未渲染降级为透视)与 teardown 时序约束见文末批次二结果。
- XR 模式下 SoulLinkRenderer 不再给自己投递 Choreographer 回调，改由 XR 帧调用 `tick()`,免得一帧算两遍。

### 3.3 色彩空间与 alpha

OpenXR 规定:sRGB 格式的 swapchain 才会按 sRGB 解码，其他格式一律当线性值。Filament 开着后处理时，最后的调色步骤自己会做一次 sRGB 编码(OETF),结果再写进 sRGB 图像就编码了两遍(画面发灰发白)。所以有两条路：

| 路线 | 做法 | 得失 |
|---|---|---|
| **A(S0 默认)** | 两眼的 View 关掉后处理，渲染目标直接用 `SRGB8_A8` swapchain:Filament 写线性值，由硬件编码 | 色彩正确，开销最小。代价是没了 FXAA/TAA/泛光/景深/AO;MToon 本就强制 Linear 色调映射(`:1177-1181`),观感基本不变;PBR 模型会失去 Filmic/ACES 曲线;无后处理时 MSAA 是否生效待测 |
| B(画质) | 开后处理(MSAA/FXAA/调色)先渲到中间 RGBA8 纹理，再用 `glCopyImageSubData`(GLES 3.2)按位拷进 `SRGB8_A8` swapchain(格式兼容，不做转换) | 画质完整，每眼多一次全屏拷贝(约 1.7k² × 4B),带宽开销到 P1 实测 |

alpha 链路:skybox 设透明色 (0,0,0,0),View 用 `BlendMode.TRANSLUCENT`,Filament 输出预乘 alpha;OpenXR 投影层置 `XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT`(不置 UNPREMULTIPLIED)。发丝、描边这类半透明边缘叠在透视画面上的效果，是 S0 必须近看的项。

### 3.4 坐标与尺度映射(纯数学，可单测)

OpenXR 和 Filament 都是右手系、Y 朝上、−Z 朝前，差别只在单位和原点：

- **尺度**:s = 米/世界单位 = 1/k,k 是 `transformToUnitCube` 的缩放系数。VRM 原始单位就是米，不管 maxExtent 取的是身高还是 T-pose 臂展,1/k 都能还原作者设定的尺寸。例:1.58 m 的角色，k = 2/1.58,s ≈ 0.79。
- **位置**:p_w = R_y(−θ)·(p_t − a) / s + w₀。p_t 是 STAGE 空间(地面 y=0)下的米制坐标;a、θ 是放置点和放置朝向;w₀ = (出生点 x, floorY_w, 出生点 z)。
- **朝向**:q_w = R_y(−θ)·q_t。
- **双眼**:两只眼各自套同一个映射，瞳距自动按 1/s 缩放，立体深度和等身尺寸保持一致。
- **近远平面**:n = 0.05 m / s,f = 100 m / s(换算成世界单位)。
- **速度**:走动标定值的单位是“世界单位/秒”,真实速度 = 标定值 × s(例：1.22 × 0.79 ≈ 0.96 m/s)。脚步和位移用同一单位，不会滑步。
- **曝光**:两眼相机要抄 ModelViewer 的默认曝光 `setExposure(16, 1/125, 100)`(上游 `ModelViewer.kt:36-38,131`),否则两眼之间、和手机端之间亮度都对不上。

### 3.5 透视接入(按优先级探测)

1. `xrEnumerateEnvironmentBlendModes` 含 `ALPHA_BLEND`:直接用核心 API 透视，可移植性最好。
2. 否则用 `XR_FB_passthrough`(社区反馈 Pico 4 支持，以实际枚举为准),建一个透视层垫在投影层下面。
3. 再不行，按 PICO OpenXR SDK 文档用厂商扩展。

S0 第一件事：把实例扩展、blend mode、swapchain 格式、推荐渲染尺寸、可选刷新率全部 dump 到 logcat。

### 3.6 地面、边界与落地感

- **虚拟地面模式**:放开 `NO_SCENE` 守卫(`:2835,:2922`),把合成的碰撞体(floorY = floorY_w)喂给 `sceneCollision.attach`。现有的 CharacterController、登阶、多人分离全部复用。
- **活动范围**:用 `xrGetReferenceSpaceBoundsRect(STAGE)` 取用户划的安全区矩形，生成四面墙碰撞体。安全区一般是空地，虚拟人也就不会穿过真家具。
- **接触阴影**(最重要的落地线索):在虚拟人脚下放一块跟随的地面，材质用 UNLIT + `shadowMultiplier` + 透明，只在有阴影的地方变暗。这只有多遍方案能做。阴影沿用 PCF 1024,别开 PCSS(Adreno 上有性能悬崖,XR2 也是 Adreno)。**批次二实现修正(以代码为准,原配方在 1.68.3 无效):UNLIT 材质的阴影分支被 `VARIANT_HAS_DIRECTIONAL_LIGHTING` 守卫,只接收 DIRECTIONAL 灯的 shadow map,三盏 SPOT 的 punctual 阴影 unlit 不采样——照原样接影会是全透明无效。守卫出处=上游着色器 `shaders/src/surface_shading_unlit.fs` 的 `evaluateMaterial`(路径见 `XrShadowCatcherGround.kt` KDoc 引用;人工读上游源码,仓库内无 shader 源码落点,未本地复核)。故接影地面(`XrShadowCatcherGround`)自带一盏 castShadows=true 的定向影灯:方向=key 灯同款行进方向(接触阴影方向与主光一致)、强度压到 500 lux 量级近零——相对 key 灯 100k lux 量级,MToon=UNLIT 完全无视场景灯、PBR 回退模型也几乎不被提亮(`XrShadowCatcherGround.kt:36` KDoc 原话),阴影明暗只由几何遮挡决定;ShadowOptions mapSize=1024/screenSpaceContactShadows=false/stable=true;PCF 1024、全程无 PCSS 与本条承诺一致;无灯/View 阴影关/未 receiveShadows 三缺一面片输出 vec4(0) 安全隐形,无黑盘风险。**
- **三盏 SPOT / rig 平移在 XR 下到底改变什么(批次二澄清)**:对 MToon 主模型视觉无影响(UNLIT 无视场景灯);rig 刚性平移跟随的实际作用=①PBR 回退(非 MToon 资产)与手机端受光几何逐位一致、②保持各灯 position−target 相对偏移不动(MToon 观感与灯几何解耦,但接影影灯方向取自 key 灯行进方向)、③未来接入受光内容时保持本节原语义。XR 模式 IBL 关闭(冒烟日志 `IBL=false`,hostRenderer 接管场景)。
- **灯光**:三盏 SPOT 保留，XR 模式下保持原相对偏移、跟着虚拟人平移。IBL 强度给一个“匹配房间亮度”的旋钮(普通应用多半拿不到透视相机画面，做不了光照估计，以 PICO 文档为准)。
- **遮挡**:Pico 4 没有深度传感器，真人和家具挡不住虚拟人。P1 接受这个限制，出生点选在空地上规避。

## 4. 架构

### 4.1 模块划分

```
┌──────────────── :xrapp(新 application,Pico 先行)────────────────┐
│ XrActivity ── AIAvatarSdk / AvatarSession(大脑原样复用)           │
│   │  XR_CMD 广播调试 · PTT · 放置/指地交互 · FeatureFlags          │
└───┼─────────────────────────────────┬─────────────────────────────┘
    │ :avatar-xr(新 library)          │ corelib(开接缝，不依赖 OpenXR)
    │ C++:会话/swapchain/透视/         │ SoulLinkRenderer.tick()
    │     动作/帧循环(XR 线程)         │ xr/XrStereoRenderer:2×View+Camera、
    │ Kotlin:OpenXrHost、EGL 创建、    │   importTexture→RenderTarget、接影地面
    │     XrWorldMapping(纯数学)       │ CameraPoseSource · RenderSurface · 虚拟地面
    ▼                                  ▼
 PICO OpenXR runtime ◄── swapchain GL 纹理(EGL 共享组)── Filament 驱动线程
```

原则:**corelib 只认“给我 GL 纹理和位姿，我画进去”,不认识 OpenXR**。OpenXR 全部关在 `:avatar-xr` 里。好处有两个：以后换 Quest/Android XR,只改 `:avatar-xr` 里的透视扩展和 loader,corelib 不动;发到 Maven 的 corelib 也不用带 OpenXR loader。

### 4.2 corelib 接缝清单

| # | 接缝 | 现状锚点 | 改法 | 人日 | 状态(2026-11-12) |
|---|---|---|---|---|---|
| C1 | 引擎注入 | `SoulLinkRenderer.kt:122-127` | XR 模式用 `Engine.Builder().sharedContext(eglCtx).build()`;ModelViewer 走 `(engine, uiHelper)` 主构造,不绑视图 | 0.5 | S0 已落 |
| C2 | 抽出 `tick()` | `:687-825` | 抽 `internal fun tick(frameTimeNanos)`,包含除 `:822` 渲染和自投递以外的全部逻辑;手机端 doFrame 改成 tick + render,行为不变 | 1 | S0 已落 |
| C3 | RenderSurface | 24 处 `surfaceView` | 10 处 assets 改用构造参数里的 context;触摸、尺寸、销毁守卫走接口,XR 实现返回眼 RT 尺寸,不提供触摸 | 1 | **✅ 批次二完成**(`internal/RenderSurface.kt` 五面接口 + `SurfaceViewRenderSurface` 单条委托逐位等价;`xr/XrEyeRenderSurface.kt` 已备未接线,遗留见文末) |
| C4 | CameraPoseSource | 9 处 `getLookAt`、`projectToScreen :3824-3832`、景深 `:1162-1166`、skybox 曝光 `:1266` | 收口成一个接口。XR 下返回头部位姿;运镜、剖切、景深、屏幕投影在 XR 下停用 | 1 | **✅ 批次一完成**(`internal/CameraPoseSource.kt` + `xr/XrHeadCameraPoseSource.kt`,9 组直读位姿点收口) |
| C5 | 多 View 设置 | `applyViewSettings :1099-1182` | 改为对“目标 View 列表”应用(手机 1 个,XR 2 个) | 0.5 | S0 已落 |
| C6 | 虚拟地面 | `:2835,:2922` | 新增 `setVirtualFloor(floorY, bounds)`,用合成碰撞体 | 1(计入 P1) | **✅ 批次一完成**(`internal/BoundsWalls.kt` 地板+安全区四墙;Pico 实机 STAGE bounds 未设置时只挂无界地板) |
| C7 | XrStereoRenderer | 新增 `corelib/.../xr/` | 双 View 与相机、RT 池(眼数 × swapchain 图像数)、深度纹理、接影地面、灯光跟随、曝光同步 | 2~3(计入 P1) | S0 已落骨架;**✅ 批次二完整版落地**(接影地面+定向影灯、灯 rig 平移跟随、曝光三处同源核实;双眼阴影默认开已接线;佩戴态验收未做,见文末) |
| C8 | 公共实验 API | 新增 | `@ExperimentalXrApi AvatarXrRenderer(context, config, eglContext)`,暴露 `controller`、`attachSwapchains(...)`、`renderFrame(frame): Fence`、`destroy()` | 0.5 | 本批未涉及 |

### 4.3 `:avatar-xr` 原生层

- **依赖**:优先用 Khronos 官方 loader(`org.khronos.openxr:openxr_loader_for_android`,prefab AAR);Pico 不认就换 PICO OpenXR SDK 自带的 loader(S0.1 第一个测)。`abiFilters "arm64-v8a"`。
- **C++**(估约 1.5k 行):
  - `xr_instance.cpp`:实例、系统、扩展探测、`xrInitializeLoaderKHR`
  - `xr_session.cpp`:GLES 绑定、STAGE/VIEW 空间、会话状态机
  - `xr_swapchain.cpp`:每眼一条、格式选择、图像枚举
  - `xr_passthrough.cpp`:§3.5 三级探测
  - `xr_input.cpp`:动作集(扳机、握把、A 键、摇杆、手柄位姿)
  - `xr_frame.cpp`:§3.2 帧循环
  - `jni_bridge.cpp`
- **Kotlin**:
  - `OpenXrHost`:管 XR 线程生命周期;用 `EGL14` 建 GLES3 上下文，把句柄同时交给 Filament 和 C++
  - `XrFrame`:数据类
  - `XrWorldMapping`:§3.4 的映射，纯 JVM
  - `XrInputEvents`
- **调用顺序坑**:创建会话前必须先调 `xrGetOpenGLESGraphicsRequirementsKHR`。
- **清单**:`<meta-data android:name="pvr.app.type" android:value="vr"/>`(PICO 文档要求);intent 类别 `org.khronos.openxr.intent.category.IMMERSIVE_HMD`;权限 `RECORD_AUDIO`、`INTERNET`。其余以 PICO OpenXR 文档为准。

### 4.4 `:xrapp` 宿主

- **接大脑**:照抄 `SimpleDemoActivity.kt`,用 `AIAvatarSdk` + `AvatarSession`;注册 `move_to`、`stop_moving` 等工具时，锚点换成 AR 锚点(§5)。
- **偏好**:沿用 `demo_settings` 里的同名键(`ai_api_key_*`);新包名暂定 `com.neethu.aiavatar_xr`;`push_api_keys.sh` 改成可以传入 `PKG`/`PREFS`。
- **调试通道走广播 `XR_CMD`,不走 `am start`**:`am start` 会让沉浸会话失焦闪断(手机端已有“am start 闪断 onPause”的前科)。先做一个精简命令集:`state`(含 XR 帧率、丢帧、尺度、放置点)、`send_chat`、`speak`、`walk_to`、`play_anim`、`xr place`、`xr floor ±cm`、`xr scale`。
- **FeatureFlags**:按 app/companion 的红线开关模式另立一份，含 `XR_PASSTHROUGH`、`XR_SPATIAL_AUDIO`、`XR_SHADOW_CATCHER`。

## 5. 交互设计(P1)

| 交互 | 实现 |
|---|---|
| 放置 | 启动时出生在用户前方 1.5 m,面向用户;握把+扳机指地 = 重新放置(瞬移并转向) |
| 「走过去」 | 扳机射线和地面(y=0)求交，映射到世界坐标后调 `controller.startWalk(x, z, …)` |
| 「过来」 | 新增伪锚点 `user`:目标是用户位置沿视线反方向退 1 m(保持社交距离，不贴脸),走 `LocomotionDriver.walkTo`,到了转身面向用户 |
| 对视 | `CameraPoseSource` 返回头部位姿，FaceDriver 的 `GazeMode.CAMERA`(`FaceDriver.kt:347`)自然就看向用户的眼睛 |
| 语音 | 按住 A 键说话(`VoiceRecorder`,优先用 `VOICE_COMMUNICATION` 音源，借硬件回声消除)→ 云端 ASR → LLM。自由对话放 P2:头显扬声器离麦克风很近，回声风险高 |
| 空间音频 v1 | `createTrack` 改成 `CHANNEL_OUT_STEREO`;写循环里每一块按“虚拟人头相对用户头”的方位角做等功率声像，加距离衰减(最小距离 0.5 m)。帧数不变，口型时钟(`positionSeconds`)不受影响。方位由主线程 tick 写入 `@Volatile` 字段。批次二已落:纯 JVM `SpatialPan`(avatar-orchestrator 同包,不可变 `Pose(azimuthDegrees, distanceMeters)`);`AudioTrackPlaybackQueue` 开 `@Volatile spatialEnabled`(`:38`)/`@Volatile spatialPose`(`:46`)两缝,声道配置按 item 起播瞬间定死、增益每块重读位姿(`:163-164`),立体声 write 短计数按 shr1 折算帧——口型时钟口径不变;方位由 `XrBrainHost` 50ms 主线程 tick 按 cameraLookAt 视线系 atan2 写入,位姿未喂=该 item 单声道降级 |
| 手柄摇杆(可选) | `setDriveAxis` 的“相机相对”变成“头部朝向相对”(`:3129` 改走 CameraPoseSource 后自动生效) |
| 停用项 | `.Camera` 内联标签和 `setCameraShot*` 在 XR 下不做任何事;剖切、景深、天空盒、思考气泡投屏全部关闭 |

## 6. 分阶段计划与估时

### S0 Spike(≈6~8 人日，过门禁才继续)

| 步 | 内容 | 人日 |
|---|---|---|
| S0.1 | OpenXR 骨架：实测 loader,建实例/会话/STAGE 空间，能力 dump,每眼清成纯色提交，开透视 | 1.5~2 |
| S0.2 | Filament 接 XR:EGL 共享上下文，swapchain 纹理导入为 RT,双 View 多遍,FOV 投影 + 眼位姿;渲一个静态 GLB,验证世界锁定 | 1.5~2 |
| S0.3 | 挂真渲染器：做 C1、C2 的最小版，跑 VRM + MToon + 弹簧骨骼 + VRMA idle;按 s = 1/k 等身;透明背景，色彩走路线 A | 2~2.5 |
| S0.4 | 按门禁(§7)测量，把结论回填本文 | 0.5~1 |

### P1 MVP(≈14~19 人日)

| 项 | 人日 | 状态(2026-11-12) |
|---|---|---|
| corelib 接缝 C1~C5、C8 正式化 + 手机端回归 | 3~4 | C4 ✅ 批次一、C3 ✅ 批次二(XR 眼 RT 接线未做);C8 未涉及;手机端小米真机回归仍未做 |
| XrStereoRenderer 完整版 C7(接影地面、灯光跟随、曝光同步、色彩路线 A/B 定案、renderScale) | 2~3 | ✅ 批次二完成(路线 A 维持、renderScale 0.8 未动;佩戴态 §9 #7 验收未做) |
| 虚拟地面 C6 + STAGE 边界四面墙 + 放置 | 1.5~2 | ✅ 批次一完成(冒烟第 1~3 轮放置/重新放置均过) |
| `:xrapp` 宿主(接大脑、PTT、XR_CMD、FeatureFlags、push-api-keys 参数化) | 2~3 | ✅ 批次一完成(冒烟第 3 轮 PTT 对话含口型过) |
| 手柄交互(OpenXR 动作集:指地走、重新放置、PTT、摇杆) | 1.5~2 | ✅ 批次一完成(指地走/重新放置/PTT 冒烟过;摇杆路径未冒烟) |
| 空间音频 v1 | 1~1.5 | ✅ 批次二完成(远程冒烟过声像 az/d 随位移追踪+口型 trace;佩戴态听感未验) |
| 帧节拍优化(栅栏流水线)+ 性能调参 | 1.5~2 | ⚙ 批次二部分:档位②缝 + 加载后台化缝已落(默认第①级/同步加载,接线归装配);远程冒烟 AVATAR-FPS 全窗均值 ≈35.3fps(稳态窗 ≈37.2;基线 71.8),待佩戴复测 |
| 真机验收 + 文档回填 | 1~1.5 | 批次一冒烟 3 轮全过;批次二远程冒烟 12 项 11 过 1 阻塞(画面确认类另列 blocked,待佩戴);本文回填 2026-11-12 已做;§9 完整佩戴态验收未做 |

> 批次一(2026-11-10)交付了上表标注 ✅ 的各项与 C4/C6 两接缝;门禁全绿,真机冒烟 3 轮第 3 轮五项全过。逐文件改动清单、门禁与冒烟全记录见 `docs/xr-s0-jitter-debug-handoff.md`「P1 批次一(2026-11-10)」小节与本文末「P1 批次一结果」小节。
>
> 批次二与 P2 首批(2026-11-11)交付了上表 C3/C7/空间音频(✅)与帧节拍(部分)四行,以及 P2 首批 4 工位(覆盖 P2 表 5 行:手势/字幕/锚点/自由对话/注视点+深度层——注视点与深度层为一工位两项);工作流四波门禁(评审性质,非构建/测试)全过,gradle 构建与全量单测本轮未跑(见文末「门禁结论」);远程冒烟 12 项检查 11 过 1 阻塞。记录见本文末「P1 批次二与 P2 首批(2026-11-11)结果」小节与交接文档同名小节。

### P2(按需，各项独立)

| 项 | 人日 | 状态(2026-11-12) |
|---|---|---|
| 手部追踪手势(挥手回应,`XR_EXT_hand_tracking`) | ≈2 | 主体 ✅ 批次二(检测器 + C++ 关节投递 + 装配三行);真机手势触发未验(冒烟 #12 阻塞,待佩戴挥手) |
| 字幕/聊天面板(用 `XR_KHR_android_surface_swapchain` 把 Android View/Compose 渲成四边形层) | ≈3~4 | 主体 ✅ 批次二(Pico 支持已由 S0 dump 确认,原「待查」解销);quad 层真机未激活——冒烟期实例 wanted 清单未含该扩展走 loudly 降级,扩展行冒烟后已落待复验;观感待佩戴 |
| 用户命名空间锚点,进 `move_to` 枚举 | ≈2 | ✅ 批次二完成(`XrAnchorBook` + `move_to` 重注册 + `demo_settings/xr_anchor_book_v1` 持久化;锚点=虚拟人当前位置) |
| 自由对话 + 半双工 | ≈1.5 | ✅ 批次二完成(`XrFreeDialog` FSM;`XR_FREE_DIALOG` 默认关;VAD 阈值待佩戴调参;无 barge-in 留 P3) |
| HRTF(Pico 是 Android 10,系统 `Spatializer` 要 12L+ 用不了,走开源库) | ≈3 | 未动 |
| 固定注视点渲染 | ≈1~2 | ✅ 批次二完成(C++ `xr_foveation`,缺省 MEDIUM;冒烟 `[XR-FOV]` 生效;FPS 收益未复测) |
| 提交深度层做位置重投影 | ≈1~2 | ⚙ 批次二部分:深度层链路与提交已落(`xr_depth`,冒烟 `[XR-DEPTH]` 就绪 + 热修一崩溃);当前全远深度≈零位置修正,「深度图导入 Filament RT 池」= 逐像素重投影核心收尾,未做 |
| INSTANCED 单遍(条件触发) | ≈3~4 | 未动(条件触发) |
| 定制 Filament Platform,在驱动线程内直接提交、零 CPU 等待(条件触发) | ≈3~5 | 未动(条件触发) |

### P3

- 多人 Stage/脱口秀上头显(Stage 路径同样要开 C1~C5 接缝)
- 坐真沙发等家具交互(依赖设备的场景理解能力)
- Quest / Android XR flavor(换透视扩展和 loader,每家约 2~4 人日)

**合计:S0 + P1 约 20~27 人日。**

## 7. S0 门禁(go/no-go)

| # | 门禁 | 判定 |
|---|---|---|
| G1 | 透视 + 虚拟人合成 | 背景透明，边缘没有黑边/白边，颜色不发灰(sRGB 正确) |
| G2 | 帧率 | 72Hz 持续 60 s,丢帧 < 1%(由 XR 循环自己计数，见 §10 #11) |
| G3 | 世界锁定 | 绕虚拟人走一圈 360°,无漂移、无“游泳感”;脚贴地误差 ±2 cm |
| G4 | 尺度 | 头顶高度和按 2s 算出的身高误差 < 3% |
| G5 | 帧时间拆分 | 分段记录 tick、Filament CPU、GPU、栅栏等待，作为 P1 选帧节拍方案的依据 |

没过门禁时的退路：
- G2 不过：先把 renderScale 降到 0.8、弹簧骨骼隔帧更新(`springStride`)、关 MToon 描边;仍不过，再上 P2 的 INSTANCED 或零等待提交。
- G1 色彩不对：换路线 B。
- loader 或透视不通：换 PICO SDK loader / 厂商扩展。

## 8. 测试策略

- **新增纯 JVM 单测**:
  - `XrWorldMappingTest`:往返映射、瞳距按 1/s 缩放、绕放置点旋转
  - `XrProjectionTest`:FOV 角 → l/r/b/t,含非对称
  - `XrFramePacerTest`:会话状态机，在 READY/SYNCHRONIZED/VISIBLE/FOCUSED/STOPPING 各状态下是否 tick、是否提交
  - `SpatialPanTest`:等功率声像、距离衰减边界
  - `BoundsWallsTest`:STAGE 矩形 → 四面墙碰撞体
- **回归**:C1~C5 改完必须跑全量门禁并全绿(`docs/project-guide.md:282`):
  ```
  ./gradlew :avatar-ai-adapter:test :avatar-orchestrator:testDebugUnitTest :app:testDebugUnitTest :corelib:testDebugUnitTest
  ```
  另外在小米真机上回归手机端：渲染、触摸旋转、手动相机、走动、场景切换，以及 `ai_cmd state` 的 fps 不下降。
- **原生层自检**:启动时把扩展、格式、尺寸打到 logcat(`tag=AvatarXR`);失败时给出明确原因再退出，不要静默黑屏。

## 9. 真机验收清单(Pico 4)

| # | 场景 | 通过标准 |
|---|---|---|
| 1 | 冷启动 | 进入透视，虚拟人在前方 1.5 m 面向用户，等身 |
| 2 | 绕行 | 360° 无漂移;近看(0.8 m)没有明显锯齿闪烁 |
| 3 | 对视 | 用户左右平移时，虚拟人头和眼跟着转 |
| 4 | 对话 | PTT 提问 → 收到回复 → TTS 播放且口型同步;闭上眼能听出声音方位 |
| 5 | 指地走 | 走到指定点，转身面向用户，不出安全区 |
| 6 | 「过来」 | 走到用户前约 1 m 处停下 |
| 7 | 接触阴影 | 脚下阴影随动作变化，在透视地面上清晰可见 |
| 8 | 长稳 | 72Hz 连续运行 10 分钟，记录温度和是否降频 |
| 9 | 生命周期 | 按 Home 出入 ×20、摘下再戴 ×10:不崩溃、不泄漏、画面能恢复 |
| 10 | 手机端回归 | §8 全量门禁全绿，小米真机五项无变化 |

## 10. 风险与坑位预判

| # | 风险/坑 | 等级 | 对策 |
|---|---|---|---|
| 1 | Pico 是否认 Khronos 官方 loader | 中 | S0.1 第一个测;退路是 PICO SDK loader |
| 2 | 跨上下文同步(C2 的命令流 vs runtime 在 C1 上插的栅栏) | 高 | 三级退路:① 主线程 `flushAndWait`(S0 用);② XR 线程等 Filament 栅栏，主线程先跑下一帧;③ 定制 Platform,在驱动线程内直接提交。批次二:②已实现为 `XR_FENCE_PIPELINE_LEVEL=2`(默认仍①),跨线程等栅栏安全性按上游源码核实(§3.2 补充);默认是否升 2 待佩戴态 G5 真值(§11 待定 #4) |
| 3 | 72Hz 预算(XR2 Gen1、双遍、弹簧骨骼、MToon) | 高 | 没有场景 GLB 本身就减负;再加 renderScale、springStride、描边开关三个旋钮;靠 S0 的 G2/G5 判断 |
| 4 | 色彩双重编码 | 中 | §3.3 路线 A/B |
| 5 | 透明边缘(预乘 alpha、TRANSLUCENT、发丝) | 中 | S0 G1 近看验证 |
| 6 | 路线 A 下 MSAA 可能不生效，导致锯齿闪烁 | 中 | 实测;退路是路线 B,或 renderScale 1.2 超采样 |
| 7 | 灯光固定瞄准一点，虚拟人走远会变暗 | 中 | XR 下 rig 跟随虚拟人平移。批次二修正:MToon(UNLIT)无视场景灯、本风险对默认模型不成立,跟随主要为 PBR 回退/未来受光内容(§3.6 澄清) |
| 8 | 沉浸会话下 Choreographer 是否照常回调(口型依赖它) | 中 | S0 验证;退路是由 XR tick 驱动 FaceDriver |
| 9 | 销毁顺序：导入的纹理/RT 必须在 `xrDestroySwapchain` 之前销毁;无视图的 ModelViewer 没有 detach 监听兜底(手机端反而出过双重销毁 SIGABRT) | 中 | 固定 teardown 序列：停 XR 循环 → 销毁 Filament RT/纹理/View → 销毁引擎 → 销毁 swapchain/会话 → 销毁 EGL;验收 #9 反复进出 |
| 10 | 主线程抖动(如 LLM 流式解析)挤占帧时间 | 中 | 用异步 Message;重活继续放在 heavyWorkDispatcher;靠 G5 观测 |
| 11 | 头显上 `adb screencap` 可能截不到合成层，而验收截图依赖它 | 中 | S0 先确定截图方法(系统录屏或投屏);fps 一律以 XR 循环自己的计数为准 |
| 12 | 虚拟人穿过真实家具 | 中 | 用 STAGE 安全区四面墙挡住;P3 再做场景理解 |
| 13 | 头显扬声器的回声误触发收音 | 中 | P1 只做 PTT;自由对话时加半双工。批次二:半双工已落地(免按说话档 `XR_FREE_DIALOG` 默认关;SPEAKING 到来瞬间停录并丢弃在录音频不送 ASR,恢复需 1200ms 冷却+800ms 防抖;免按说话档全程无提示音防 beep 入麦) |
| 14 | 平台扩展碎片化(三种透视机制) | 低 | §3.5 按优先级探测 |
| 15 | 多词广播参数被 adb 分词(手机端出过多词命令被静默丢弃) | 低 | XR_CMD 沿用内外两层引号的写法 |

## 11. 已定决策与待定项

**已定**
1. 不引入 Unity,渲染沿用 corelib 的 Filament。
2. 主方案是双 View 多遍;INSTANCED 只作为 P2 条件项。
3. OpenXR 隔离在 `:avatar-xr`,corelib 不依赖 OpenXR。
4. AR 尺度按 s = 1/k 还原等身。
5. 调试走广播，不走 `am start`。
6. P1 语音只做 PTT。

**待定(S0 后回填)——2026-11-09 回填:1~4 已定案(详细依据见文末「S0 结果」小节)**

| # | 待定项 | 定案 | 依据(S0 实测) |
|---|---|---|---|
| 1 | loader 选哪个 | **Khronos 官方 loader,不换 PICO SDK loader**:`org.khronos.openxr:openxr_loader_for_android:1.1.65`(Maven Central,纯原生 prefab AAR 无 Java 类;CMake `find_package(OpenXR)` → `OpenXR::openxr_loader`;AAR 自动合并 OPENXR 权限与 runtime_broker queries) | PICO 官方博客确认 PicoOS 5.9.0+ 支持标准 loader;实测 PicoOS 5.13.7 于 `/vendor/etc/openxr/1/active_runtime.json` 找到 runtime,runtimeName = Pico(XRT) by Pico et al(impl 3.0.1,协商 API 1.1,请求 1.0 兼容)。坑①:`xrCreateInstance` 必须在 next 链挂 `XrInstanceCreateInfoAndroidKHR{applicationVM, applicationActivity}`,缺了报 XR_ERROR_VALIDATION_FAILURE(APxrRuntime: inst->applicationVM or inst->applicationActivity is NULL)。坑②:PICO runtime 对 `xrEnumerateViewConfigurationViews` 的数量查询 capacityInput>0+views=nullptr 直接 SIGSEGV,必须两段式(先 capacityInput=0) |
| 2 | 透视用哪种机制 | **级别 1 命中(§3.5)**:核心 API 透视——提交时 `environmentBlendMode=ALPHA_BLEND` + 层标志 `TEXTURE_SOURCE_ALPHA`;`XR_FB_passthrough` v4 保留为后备,无需厂商扩展 | `xrEnumerateEnvironmentBlendModes(PRIMARY_STEREO)` = [OPAQUE, ALPHA_BLEND](能力 dump,`out/xr-s0/xr-s0-logcat.txt:73-76`)。该枚举在启用 FB_passthrough/FB_display_refresh_rate 状态下取得,核心扩展单独启用未单独验证(见 S0 结果·遗留 9) |
| 3 | 色彩走路线 A 还是 B | **路线 A**:swapchain 选 `GL_SRGB8_ALPHA8`(0x8C43),两眼 View 关后处理,sRGB 由硬件编码 | swapchain 格式实测 61 个,选定 0x8C43(`out/xr-s0/xr-s0-logcat.txt:91,153`);S0.2 已按 A 落地(透明 Skybox + TRANSLUCENT + 关后处理)。sRGB 近看与透明边缘的 G1 观感依赖佩戴态验收,不过才换路线 B(§7 退路) |
| 4 | 帧节拍用第几级同步 | **第①级(§10 #2 退路①)**:主线程 `flushAndWait`,两段式握手——XR 线程 waitFrame→beginFrame→同步投主线程(tick 槽 + 双眼相机 + render 左/右)→`flushAndWait`→XR 线程 release→`xrEndFrame`;帧分段打点 tick/CPU/GPU/栅栏等待(`OpenXrHost.kt:271-279`) | S0.2 实装即此级,真机 3 帧端到端跑通;G5 分段真值未采到(佩戴依赖),是否升级第②③级由佩戴态 G5 实测数字决定 |

仅剩待定:

5. `:xrapp` 的包名，以及是否上 PICO 商店(决定 targetSdk 和签名流程)。

## 附录 A:P2 INSTANCED 要用的 C++ 符号(libfilament-jni.so 已导出)

| 符号 | 签名(Itanium ABI 下 `this` 作为第一个参数) |
|---|---|
| `_ZN8filament6Camera17setEyeModelMatrixEhRKNS_4math7details6TMat44IdEE` | `void(Camera*, uint8_t eye, const double m[16])`:眼相对头(Camera 模型矩阵)的位姿，不建议每帧调用 |
| `_ZN8filament6Camera22setCustomEyeProjectionEPKNS_4math7details6TMat44IdEEmRS5_dd` | `void(Camera*, const double proj[n][16], size_t n, const double cull[16], double near, double far)`:所有眼的投影要一次设齐，裁剪投影须覆盖全部眼 |
| `_ZNK8filament6Engine17isStereoSupportedENS_7backend8Platform16StereoscopicTypeE` | `bool(const Engine*, uint8_t type)` |

用 `dlsym(RTLD_DEFAULT, …)` 取函数指针，Java 侧用 `camera.getNativeObject()` / `engine.getNativeObject()` 传入原生指针;启动时自检，取不到就禁用 INSTANCED。这些名字和 Filament 版本强绑定，升级 Filament 时要重新跑 `nm -D` 核对。

## 参考

- [PICO OpenXR 原生开发文档](https://sdk.picovr.com/docs/OpenXRMobileSDKv2/en/chapter_four.html)、[PICO 开发者平台](https://developer.picoxr.com/)
- Filament v1.68.3 源码 `filament/include/filament/{View,Camera,Engine}.h`、`libs/filamat/include/filamat/MaterialBuilder.h`、`RELEASE_NOTES.md`([github.com/google/filament](https://github.com/google/filament))
- 本仓库：`docs/gamepad-control-feasibility.md`(帧循环/驱动轴)、`docs/collision-feasibility.md`(碰撞写入点)、`docs/pico4-mocap-recording-feasibility.md`(Pico 4 设备经验)

## S0 结果(2026-11-09 回填)

> 本节把 S0 各阶段轨道交付记录(S0.1 OpenXR 骨架 → S0.2 Filament 接 XR → 性能旋钮与门禁测量)落入文档。回填时已对原始证据复核:能力 dump `out/xr-s0/xr-s0-logcat.txt`(runtimeName、blend modes、格式 61 个、1504²/图像数 3、刷新率 72–90 逐项对上)、`xr-s0-screencap.png`(`file` 实测 4320×2160 PNG)、`rs080s2-build-evidence.txt`、布防捕获 `g2-rs080s2-live.txt`(SELF-TEST: PASS @02:18:31,会话 02:18:20 起 IDLE)与代码锚点(`SoulLinkRenderer.kt:738,852-869`、`XrAvatarMount.kt:66-73`、`avatar-xr/.../OpenXrHost.kt:271-279`、`xr_frame.cpp:210,243-249`、`xr_session.cpp:122`、`Stage.kt:508-530`)。单测与编译结果为对应轨道的交付记录,回填时未重跑。`out/xr-s0/g2-rs080s2-when-worn.txt` 截至回填时未生成(等待佩戴)。

### S0.1 OpenXR 骨架(2026-11-08)

loader 与透视机制定案见 §11 表。能力 dump 要点(logcat tag=AvatarXR,全文 `out/xr-s0/xr-s0-logcat.txt`):

| 项 | 实测 |
|---|---|
| 实例扩展 | 54 个可用:两个 KHR 必需、`XR_EXT_debug_utils` v5、`XR_FB_display_refresh_rate` v1、`XR_FB_passthrough` v4、`XR_FB_foveation`、`XR_FB_space_warp`、`XR_KHR_android_surface_swapchain`、`XR_EXT_hand_tracking`、`XR_BD_body_tracking`、`XR_EXT_local_floor`、`XR_KHR_maintenance1` 等,无 `XR_PICO_*` 前缀;启用 5 个:两 KHR + debug_utils + FB_display_refresh_rate + FB_passthrough |
| 系统属性 | vendorId=42、model="PICO 4 HMD"、maxLayerCount=16、maxSwapchain=16384²、orientation/positionTracking=1;viewConfig type=2(PRIMARY_STEREO) |
| GLES 要求 | min 2.0 / max 3.2,本进程 GLES3 满足 |
| 参考空间 | VIEW / LOCAL / STAGE 全支持,STAGE 作 world 空间(地面 y=0);安全区矩形未设置(`XR_SPACE_BOUNDS_UNAVAILABLE`) |
| 刷新率 | `XR_FB_display_refresh_rate` 可用,[72.0, 90.0],当前 72.0 Hz |
| swapchain | 格式 61 个,选定 `GL_SRGB8_ALPHA8`(0x8C43,§3.3 路线 A);每眼推荐 1504×1504(max 2560×2560,sample 1),图像数 3 |
| 会话状态机 | 实测 IDLE → READY → beginSession → SYNCHRONIZED →(shell 未佩戴即 STOPPING)→ IDLE |

- **截图方法(风险 #11 定案)**:`adb shell screencap -p` 抓到的是 PICO 合成器**双目输出** 4320×2160(左右眼各 2160²,实测含 guardian 立体 UI,非 2D framebuffer——2D shell 窗口在 NS_APP 虚拟屏上,合成结果画到物理 HMD 面板);`screenrecord` 同理出 mp4。前提是面板供电(佩戴自然亮,未佩戴可 `adb shell input keyevent KEYCODE_WAKEUP` 亮屏)。后续阶段直接用这两个命令。证据:`out/xr-s0/xr-s0-screencap.png`(4320×2160 双目)、`xr-s0-screenrecord.mp4`。
- **模块/包名**:`:avatar-xr` library(namespace `com.neethu.avatarxr`,ndkVersion 27.0.12077973,CMake 3.22.1,abiFilters arm64-v8a,prefab=true,依赖 `org.khronos.openxr:openxr_loader_for_android:1.1.65`);`:xrapp` application(applicationId `com.neethu.aiavatar_xr`,minSdk/targetSdk 29,依赖 `:avatar-xr`)。
- **C++ 按 §4.3 拆六文件**:`xr_instance`(loader + 实例 + 系统 + blend mode + 扩展探测)、`xr_session`(GLES 绑定 + 空间 + 状态机)、`xr_swapchain`(格式 + 每眼 + 图像 FBO)、`xr_passthrough`(§3.5 三级探测)、`xr_frame`(waitFrame→beginFrame→locateViews→acquire/wait→清纯色→release→endFrame)、`jni_bridge`。Kotlin:`OpenXrHost`(EGL14 建 GLES3 pbuffer 上下文、XR 线程生命周期、循环调 `nativeFrameOnce`)、`XrFrame` 数据类。
- **JNI 入口**(`com.neethu.avatarxr.OpenXrHost`,`System.loadLibrary("avatarxr")`):`nativeCreate(appContext: Context, eglDisplay: Long, eglContext: Long): Long`(0=失败;失败时 C++ 抛 RuntimeException 带文件行号与 XrResult 名)、`nativeFrameOnce(handle: Long): Int`(0=已提交,1=退出,2=未运行降频,3=不可见空帧,−1=异常)、`nativeStop(handle: Long)`(固定 teardown:透视层→swapchain/FBO→空间→会话→messenger→实例)。
- **帧内容**:左眼 (0.0, 0.65, 0.10, 1) 绿、右眼 (0.75, 0.10, 0, 1) 红,`glClear` 直写 swapchain FBO,不接 Filament。
- **清单**:`pvr.app.type=vr` + `IMMERSIVE_HMD` category + `RECORD_AUDIO`/`INTERNET` 权限 + `vr.headtracking` feature。

### S0.2 Filament 接 XR(2026-11-08/09)

- corelib 新增 **C7 骨架 `XrStereoRenderer`**:双 View 共 Scene + 双 Camera、`Texture.Builder.importTexture` 包 swapchain 图像、RenderTarget 池(眼数 × 每眼图像数)、`XrWorldMapping`/`XrProjection`(非对称投影 + 眼位姿)、透明 Skybox + TRANSLUCENT、双 Camera `setExposure(16, 1/125, 100)`、色彩路线 A 关后处理。
- **帧管线改两段式握手**(= §11 帧节拍定案第①级):`:avatar-xr` C++ 拆 `nativeBeginXRFrame`/`nativeEndXRFrame`,OpenXrHost XR 线程 begin → 同步投主线程(tick 槽 + 双眼相机 + render 左/右 + `flushAndWait`)→ XR 线程 release + `xrEndFrame`;帧分段打点 tick/CPU/GPU/栅栏等待。
- `:xrapp` 挂静态 GLB(DamagedHelmet,用户前方 1 m、0.5 m 高)并接共享上下文引擎。
- **装配期自检 13 项数值断言全 PASS**:投影 tan·n、近远平面 0.05/100÷s、映射往返 Δ=0、相机矩阵 set==get、视口 1504² + TRANSLUCENT + RT 池=3、瞳距 0.064 m。
- 真机 Pico 4 冷启动全链路就绪,xrapp-debug.apk 安装成功;一次 ~2.4 s VISIBLE 窗口内管线端到端跑通 3 帧(begin/locate/acquire → Filament 渲 → `flushAndWait` → release → endFrame)无崩溃,会话干净回 IDLE。
- 帧分段数字与头显内容截图依赖佩戴(Pico shell 只给佩戴态沉浸焦点,40+ 次启动守望仅 3 次 ~1.3 s 窗口且都撞上 GLB 初始化),按升级答复留待用户佩戴验收,2 h 后台守望器持续自动补采中。

### 性能旋钮与门禁测量(第 2 档装机,2026-11-09)

- **本档改动(唯一新旋钮,2 文件)**:
  - `corelib/src/main/java/com/neethu/corelib/internal/SoulLinkRenderer.kt:738` 新增 `@Volatile var springStride = 1L`(默认 = 原每帧行为,手机端共用此类不受影响)+ 私有 seq/accum 计数;`:852-869` 弹簧块改为隔帧步进——`(seq%stride)==0` 帧才调 `springBoneManager.update(dt)`,dt = 自上次步进累计帧间隔一次钳制(0.001~0.05 s),轮空帧跳过弹簧 + 二次蒙皮传播(蒙皮传播每帧照常);机制对齐 Stage 泵同款(`Stage.kt:508-530`,Verlet 一步 ≈ 两小步,注释明示视觉无损)。
  - `corelib/src/main/java/com/neethu/corelib/xr/XrAvatarMount.kt:66-73` init 设 `soulLink.springStride = 2L`(XR 专属桥,手机端不建此桥)并打日志。
  - 第 1 档 renderScale=0.8 保留,两档叠加。`./gradlew :xrapp:assembleDebug` 成功 + `adb install -r` Success;重装后真机日志验证双档同在:02:18:20 springStride=2 打点 + 02:18:31 swapchain=1203x1203(0.8×1504)+ SELF-TEST: PASS(`out/xr-s0/rs080s2-build-evidence.txt` 与 `g2-rs080s2-live.txt:191` 双源)。本次测量期间除该旋钮外未改任何代码。
- **测量侧**:杀 v0.8 布防(结果头已不适用)清干净含孤儿 adb 捕获,重布 v080s2 = `out/xr-s0/g2-worn-measure-080s2.sh`(nohup PID 1746735 常驻,佩戴 ≥60 s 自动测,结果 → `g2-rs080s2-when-worn.txt`,双构建验证行 springStride=2 + swapchain=1203x1203 双源查证);解析器合成样本 PASS 路径(72.0 fps / 丢帧 0.278% → PASS)与空样本如实不完整路径均实测通过。轮询 02:20:36–02:28:36 无触发,捕获内帧统计行 = 0(XR 循环 0 帧),app 存活未 force-stop。
- **正式 60 s 测量第三次被佩戴依赖阻塞**(02:20–02:28 轮询无 VISIBLE/FOCUSED,捕获确认会话自 02:18:20 起 IDLE,`xr_session.cpp:122` 无新状态行)。
- **口径**:fps = Δ已等/60 s(6×10 s displayTime 窗口 = 7 条 `xr_frame.cpp:243-249` 线);丢帧% = Δ跳过/Δ已等;G2 = 6 窗口全 ≥71.5 且丢帧 <1%;G5 = 帧分段[10 s](`OpenXrHost.kt:271-279`)按帧数加权(注意:弹簧步进收益只在步进帧,轮空帧为 0,加权平均反映混合节拍)。

### 门禁 G2/G5 实测数字

```json
{"fps":0,"droppedPct":0,"tickMs":0,"cpuMs":0,"fenceMs":0,"renderScale":0.8,"gatePass":false,"notes":"第 2 档已落地并装机(springStride=2,第 1 档 renderScale=0.8 保留两档叠加),60s 正式测量第三次被佩戴依赖阻塞(02:20–02:28 轮询无 VISIBLE/FOCUSED,捕获确认会话自 02:18:20 起 IDLE,xr_session.cpp:122 无新状态行),数值 0=未取得有效样本非实测。本档改动(唯一新旋钮,2 文件):① corelib/.../internal/SoulLinkRenderer.kt:738 新增 @Volatile var springStride=1L(默认=原每帧行为,手机端共用此类不受影响)+私有 seq/accum 计数;:856-869 弹簧块改为隔帧步进——(seq%stride)==0 帧才调 springBoneManager.update(dt),dt=自上次步进累计帧间隔一次钳制(0.001~0.05s),轮空帧跳过弹簧+二次蒙皮传播(:836 蒙皮传播每帧照常);机制对齐 Stage 泵同款(Stage.kt:508-530,Verlet 一步≈两小步,注释明示视觉无损)。② corelib/.../xr/XrAvatarMount.kt:66-73 init 设 soulLink.springStride=2L(XR 专属桥,手机端不建此桥)并打日志。./gradlew :xrapp:assembleDebug 成功+adb install -r Success;重装后真机日志验证双档同在:02:18:20 springStride=2(§7 退路第 2 档)打点+02:18:31 swapchain=1203x1203(第 1 档 0.8×1504)+SELF-TEST PASS,证据固化 out/xr-s0/rs080s2-build-evidence.txt。测量侧:杀 v0.8 布防(结果头已不适用)清干净含孤儿 adb 捕获,重布 v080s2=out/xr-s0/g2-worn-measure-080s2.sh(nohup PID 1746735 常驻,佩戴≥60s 自动测,结果→g2-rs080s2-when-worn.txt,双构建验证行 springStride=2+swapchain=1203x1203 双源查证);解析器合成样本 PASS 路径(72.0fps/丢帧 0.278%→PASS)与空样本如实不完整路径均实测通过。轮询 02:20:36–02:28:36 无触发,捕获内帧统计行=0(XR 循环 0 帧),app 存活未 force-stop。口径不变:fps=Δ已等/60s(6×10s displayTime 窗口=7 条 xr_frame.cpp:243-249 线)、丢帧%=Δ跳过/Δ已等、G2=6 窗口全≥71.5 且丢帧<1%、G5=帧分段[10s](OpenXrHost.kt:271-279)按帧数加权(本档注意:弹簧步进收益只在步进帧,轮空帧为 0,加权平均反映混合节拍)。renderScale 字段=0.8 为当前实测配置值。旋钮未用尽:用户佩戴后 g2-rs080s2-when-worn.txt 自动出数,仍不过再按 §7 第 3 档关 MToon 描边。本次测量期间除该旋钮外未改任何代码。"}
```

数值 0 = **未取得有效样本,非实测**;`gatePass=false`;`renderScale=0.8` 为当前实测配置值。G2/G5 判定留待佩戴态:用户佩戴后 `out/xr-s0/g2-rs080s2-when-worn.txt` 自动出数(布防常驻),仍不过再按 §7 第 3 档关 MToon 描边。

### 全量单测与编译门禁结果

| 检查 | 结果 |
|---|---|
| `./gradlew :corelib:testDebugUnitTest` | BUILD SUCCESSFUL:45 套件 448 测试,0 失败 0 错误 0 跳过(新增 XrPoseMatrixTest 8 项) |
| `./gradlew :xrapp:assembleDebug` + `adb install -r` | 成功 / Success |
| 装配期自检 | 13 项数值断言全 PASS(见 S0.2) |
| 解析器自检 | 合成样本 PASS 路径(72.0 fps / 丢帧 0.278% → PASS)与空样本不完整路径均实测通过 |
| 手机端真机回归 | 未跑(本轨道无小米设备,见遗留 1/15/20) |

### 遗留问题

> 以下逐条转录自各轨道交付记录(S0.1/S0.2 与后继轨道的累积清单);守望器布防以最新一条为准——回填时核实 `tmp/xr_worn_watch.sh` 已不在,当前常驻布防为 `out/xr-s0/g2-worn-measure-080s2.sh`(nohup PID 1746735)。

1. **手机端真机回归**(渲染/触摸/走动/切场景/fps)本轨道无法执行,行为等价仅以 `git diff -w` 白名单差异静态论证,C5 的 3 处调用方(`:930/:1680/:1774` 现行号)未改签名。
2. `Stage.kt` 自身的多演员版 `applyViewSettings`(`:751` 起)未改 View 列表——ask 锚定的是 SoulLinkRenderer 的 `:1099-1182`;Stage 路径按本文档 §6 属 P3,仅按 ask 完成了 C1 引擎注入。
3. 工作区出现未跟踪的 `avatar-xr/` 目录(并行轨道产物)与 `docs/xr-openxr-feasibility.md`(该轨道只读未改),均未触碰。
4. C2 的 `lastFrameTimeNanos`/`updateFps` 语义随 tick 整体搬移未变;XR 驱动方若跳帧需自行接受 dt clamp(0.001–0.05 s)行为,与手机端一致。
5. **会话激活需佩戴**:PICO shell 只把沉浸焦点给佩戴状态下启动的沉浸 app;`adb am start` 可到 READY→SYNCHRONIZED 但立即被 shell STOPPING 收回(未佩戴,presence 门禁,已试尽 psensor props/亮屏/category intent/虚拟屏启动等远程手段)。验收时佩戴后执行 `adb shell am start -n com.neethu.aiavatar_xr/.MainActivity` 即可看到左右眼纯色(左绿/右红)。
6. 帧循环纯色提交与 FOV/眼位姿首帧 dump 未在真机实际执行(session 未到 VISIBLE),S0.2 佩戴后第一件事验证。
7. `nativeStop` 优雅 teardown 序列未在真机走完整流程(`am stack remove` 是硬杀,无 onDestroy);§10 #9 的销毁顺序待摘头显正常退出时回归。
8. PICO runtime 对 `xrEnumerateViewConfigurationViews` 等枚举函数 capacityInput>0+views=nullptr 的调用会 SIGSEGV(已在 `xr_swapchain.cpp` 注释标注),后续加枚举时一律两段式。
9. 实验性设备属性已复原(`persist.pvr.psensor_checkmode=1`、`persist.pvr.sleep_by_static=1`、`stayon=false`);blend mode 枚举结论是在启用 FB_passthrough/FB_display_refresh_rate 扩展状态下取得,理论上核心扩展单独启用结果一致但未单独验证。
10. 帧时间分段数字与内容截图未采到:两次 ~1.3 s VISIBLE 窗口的唯一一帧都撞上主线程 GLB 初始化(frameSink 未接,日志 `out/xr-s0/xr-s02-live-logcat-28/30.txt`),23:02 的 2.4 s 窗口跑通 3 帧但当时存在 `check()` 格式化 bug 导致分段打 0.00(已修复);样本量极小、不构成 G2/G5 判定,正式测量留给性能测量阶段。2 h 后台守望器(`tmp/xr_worn_watch.sh`,2000 轮)持续运行:检测到 VISIBLE 自动每 2 s 连拍 60 张到 `out/xr-s0/xr-s02-worn2-*.png` 并存全量 logcat,补采数据随下阶段交付。
11. **世界锁定的主观项**(绕行无游泳感、等身观感、sRGB 色彩近看)未验:依赖佩戴,验收时执行 `adb shell am start -n com.neethu.aiavatar_xr/.MainActivity`(守望器会自动留证),头盔内容 = 1 m 前半米高 DamagedHelmet。
12. ModelViewer 式灯光 rig 未接:S0.2 用单平行光(100k lux sunny-16)+ 内置 IBL(corelib/default_env.ktx),投影关闭(castShadows=false,无接影地面);三 SPOT 灯 rig 跟随属 C7 完整版(P1)范畴。
13. 主线程初始化(Engine+GLB ~1.2 s)期间到达的帧会空过(frameSink 未接,告警后 release+endFrame 保节拍):短佩戴窗口首帧可能空,属启动瞬态;后续可把 GLB 移到后台线程或延迟首帧。
14. S0.1 遗留继承:nativeStop 优雅 teardown 未在真机走完整流程(am 硬杀无 onDestroy);`xrEnumerateViewConfigurationViews` 等枚举必须两段式(PICO runtime capacity>0+null 会 SIGSEGV)。
15. 手机端回归未跑(本轨道无小米设备):C5/C2 接缝该轨道零改动,行为等价性沿用前序轨道静态论证。
16. **佩戴态验收 4 项待用户执行**(守望器 v2 pid 1621809 后台运行,检测 VISIBLE 持续 >3 s 自动连拍 60 张到 `out/xr-s0/` + 全量 logcat `xr-s03-worn-live.txt`,补到即随下阶段交付):①真实 XR 帧流经管线的分段真值(帧分段/FIRST-FRAME/AVATAR-FPS 真值);②风险 #8 VISIBLE 持续态一锤定音(现证据 = 非持续态 ~58 Hz 照常回调);③G1 透明边缘近看:预乘 alpha + 发丝半透明叠透视的观感结论(路线 A 链路已就位:skybox 0,0,0,0 + View TRANSLUCENT + 关后处理 + 层标志 `BLEND_TEXTURE_SOURCE_ALPHA_BIT` 不置 UNPREMULTIPLIED,`xr_frame.cpp:210-251`);④头显内容截图(未佩戴 adb screencap 为全黑 4320×2160,佩戴态能否截到合成层未验)。
17. **无渲染纯 tick 循环触发 native 段错误**(已定位边界、交付管线不受影响,根因未穷尽):`Animator.nUpdateBoneMatrices` SEGV_ACCERR,确定性复现(累计 ~90 tick 处,spring=1 时任意步长 33/14 ms、有无 idle、共享/普通引擎均崩;spring=0 全矩阵存活;同机 SimpleDemoActivity 跑同模型 10.vrm + 弹簧骨 30 s 不崩 = 手机端 tick+render 配对无恙;120 帧合成帧全管线探针 tick+render 配对 0 崩溃)。处理:探针改为与交付同构的渲染配对管线,`XrAvatarMount` KDoc 挂警告,crash 全量 logcat 存 `out/xr-s0/xr-s03-crash-full.txt`。
18. **性能**:弹簧骨 38–40 ms/tick + 双目渲染 54.8 ms/帧,合计远超 72 Hz 的 13.9 ms 预算(桌面态),P1 需按文档风险 #3 上 springStride/renderScale 旋钮,且 61 链弹簧数据本身可裁剪。
19. 主线程加载 10.2–10.4 s(26 MB VRM + MToon 补丁 + 弹簧解析,期间到达的帧空过,S0.2 已知瞬态加重):佩戴后启动首 10 秒可能黑/空,后续可后台线程化或先渲占位。
20. 手机端回归未跑(本轨道无小米设备):该阶段对手机路径的全部改动受 `xrMode=false` 默认值门禁(ModelViewer 构造分支/自投递守卫/资源泵/teardown 抽取),手机分支逐位等价,未实测。
21. S0.2 遗留继承:nativeStop 优雅 teardown 未真机走完整流程;装配期自检 13 项断言该轮全 PASS 但整帧内容依赖佩戴。

### P1 建议

- **G2 旋钮未用尽**:已上第 1 档 renderScale=0.8 + 第 2 档 springStride=2;佩戴后 `g2-rs080s2-when-worn.txt` 自动出数,仍不过再上 §7 第 3 档(关 MToon 描边),再不行按 §7 上 P2 INSTANCED 或零等待提交。
- **帧节拍升级**:以佩戴态 G5 分段真值为准,决定是否从第①级(主线程 `flushAndWait`)升级 §10 #2 第②级(XR 线程等 Filament 栅栏)或第③级(定制 Platform,驱动线程内直接提交)。
- **弹簧蒙皮稳定性**:排查 gltfio `updateBoneMatrices` 在无 beginFrame/swapchain 周期下的 skinning 缓冲惰性初始化(遗留 17 的 SEGV 根因未穷尽)。
- **弹簧数据裁剪**:61 链弹簧本身可裁剪(遗留 18 的成本大头)。
- **加载后台化**:GLB/VRM 主线程加载(~1.2 s~10.2 s)后台线程化、延迟首帧或先渲占位(遗留 13/19)。
- **C7 完整版**:三 SPOT 灯 rig 跟随、接影地面、曝光同步(遗留 12;§6 P1 已列)。
- **G1 复核**:佩戴态近看 sRGB 色彩与透明边缘;不过才按 §7 退路换路线 B(§11 定案 3 的附带条件)。
- **手机端回归与 Stage 路径**:按 §8 全量门禁 + 小米真机五项执行;Stage 路径属 P3(遗留 2)。

## P1 批次一结果(2026-11-10 回填)

> P1 按「批次一=交互与接缝主体 / 批次二=音频、画质与性能」分两批交付。门禁全绿;真机(Pico 4 佩戴)冒烟 3 轮——第 1、2 轮各暴露缺陷并当场修复复测,第 3 轮五项(放置/PTT 对话/指地走/「过来」/对视)全过。逐文件改动清单、门禁与三轮冒烟全记录见 `docs/xr-s0-jitter-debug-handoff.md` 末尾「P1 批次一(2026-11-10)」小节。
>
> 行号口径:本小节行号已按 2026-11-12 工作树抽查更新;批次二改动(+2400 余行)后部分批次一锚点已漂移,未逐一重验处以代码为准。

### 批次一完成项

| 项 | 落点 |
|---|---|
| C4 对视接缝 | `corelib/.../internal/CameraPoseSource.kt`(接口五面 + 手机实现 `ManipulatorCameraPoseSource`,逐位委托原读取面)、`xr/XrHeadCameraPoseSource.kt`(双眼中点+半球对齐合成头部位姿);SoulLinkRenderer 9 组直读位姿点收口(VFX 朝向/手柄相对方向/剖切×2/对视根 `cameraLookAt`→FaceDriver `GazeMode.CAMERA`/projectToScreen/运镜×3/景深/skybox 曝光);XR 停用面:projectToScreen 恒 null、景深 no-op、运镜门禁关、曝光=双眼相机同款常量(`XrStereoRenderer.kt:721-723`,2026-11-12 现行行号);头部位姿经 `XrStereoRenderer.onStereoFrame`(`:130`,置于 tick 槽之前,G5 分段口径不变)+`XrAvatarMount.bindStereoRenderer`(`:371`)喂入 |
| C6 虚拟地面+安全区 | `internal/BoundsWalls.kt`(纯 JVM:地板薄板 + STAGE 矩形→四墙,h=2.6m/厚 0.1m)+`SoulLinkRenderer.setVirtualFloor`(`:1669`,attach/关闭复位);NO_SCENE 守卫改 `walkSceneGuardPassed`(`:3477,:3567`,手机端 virtualFloorEnabled 恒 false 行为逐位不变);`XrAvatarMount` 契约 A 六方法(setVirtualFloor `:397`/virtualFloorYStage `:416`/walkToStage `:545`/comeToUser `:583`/reanchorToHead `:612`/isWalking `:629`,2026-11-12 现值)。Pico 实机 STAGE bounds 未设置(S0 dump `XR_SPACE_BOUNDS_UNAVAILABLE`)时只挂无界地板,墙待 bounds 可用 |
| OpenXR 手柄输入(契约 B) | `avatar-xr/src/main/cpp/xr_input.cpp`(动作集 player:primary/trigger/grip/joystick/双手 aim pose;绑定探测 KHR simple_controller 保底→pico/neo3_controller→oculus/touch_controller,生效 profile 经 `xrGetCurrentInteractionProfile` dump 落 `[XR-INPUT]` 日志,失败降级不静默)+`XrInputEvents.kt`(契约 B 接口)+`XrInputDispatcher.kt`(纯 JVM 状态沿提取/卡住按下清理/异常隔离)+`OpenXrHost.inputListener`(事件在 XR 线程回调);每帧轮询挂 `xrBeginFrame` 之后,帧泵结构未动。冒烟期修一处:poseAction 由 grip pose 改绑 aim pose(指地走射线方向,`xr_input.cpp:3,187-188`) |
| xrapp 接大脑/PTT/指地走/「过来」/对视 | `XrBrainHost.kt`(主线程装配 `AvatarSession` 照抄 SimpleDemo;controller=晚绑定 Actor 桥 `XrMountActorBridge`,FaceDriver/口型/对视激活)+`XrAiPrefs.kt`(与 app 同读 demo_settings 同名键)+`XrVoiceInput.kt`(PTT:AAC 16kHz、`VOICE_COMMUNICATION` 音源、SPEAKING 半双工)+`XrInteraction.kt`(右手握把+扳机=指地走 `walkToStage(x,z,true)`、左手握把+扳机=重新放置 `reanchorToHead()`、A 键=PTT;XR 线程事件切主线程)。冒烟期修复:TTS 播放、口型 lip sync、LLM 走动工具注册、FaceDriver 装配 |
| XR_CMD 扩展 | `XrCommands.kt`:新增 `state`(XR-STATE\| 前缀)/`send_chat`/`speak`/`walk_to <x> <z>`/`come`/`floor ±cm`/`scale <f>`/`play_anim <id>`/`help`;`place` 改走契约 A `reanchorToHead` 收口;多词参数=首个空白后整段+成对引号剥离。`floor`/`scale` 无 corelib 写入缝,只记录 pending 不假装成功(遗留) |
| FeatureFlags | `XRFeatureFlags.kt`:`XR_PASSTHROUGH=true`、`XR_SPATIAL_AUDIO=false`、`XR_SHADOW_CATCHER=false`(后两者标注批次二),进启动日志与 `state` |
| push-api-keys 参数化 | `push_api_keys.sh`:参数1=目标包名(默认 `com.neethu.aiavatar_sdk`)、参数2=prefs 名(默认 `demo_settings`),不传参=原行为(`:19-20`);XR 包 `com.neethu.aiavatar_xr` 已实测推 6 key+回读校验过 |

新增纯 JVM 单测:`BoundsWallsTest`(10 项)、`CameraPoseSourceTest`(6 项)、`XrInputDispatcherTest`(12 项)。

### 批次二遗留项

| 项 | 现状 |
|---|---|
| 空间音频 v1 | 未做(TTS 播放仍单声道);FeatureFlags 已留 `XR_SPATIAL_AUDIO=false` 开关位 |
| C7 完整版(接影地面、灯光跟随、曝光同步) | S0 骨架在,完整版未做;真机当前默认关双眼阴影(`--ei shadow 1` 可恢复),接影地面未接 |
| C3 RenderSurface | 未做(§2.3 的 24 处 `surfaceView` 引用未动) |
| 帧节拍优化 + 72Hz G2 复测 | 未做;冒烟期 AVATAR-FPS 22~36,与 S0 末已知性能缺口一致,佩戴态 G2/G5 数字待批次二重采 |

另有三笔批次一已知的非批次二遗留(手机端小米真机五项回归、XR_CMD floor/scale 无写入缝、`xrapp/build.gradle.kts` 越界口径确认),逐条见交接文档「P1 批次一」遗留问题。

> 2026-11-12 回填:上表四项已在批次二交付(帧节拍为部分交付;`floor`/`scale` 写入缝由 P2 首批收口真生效),状态与遗留见文末「P1 批次二与 P2 首批(2026-11-11)结果」。

## P1 批次二与 P2 首批(2026-11-11)结果

> 本节记录 2026-11-11 批次的交付落点、门禁、真机冒烟与遗留:共 8 工位(P1 批次二 4 工位对应 P1 表 4 行 + P2 首批 4 工位对应 P2 表 5 行,注视点与深度层为一工位两项)。素材=各工位交接记录+代码评审;回填(2026-11-12)已在工作树核实落点与评审修复,未验之处如实标注。全部改动未 git commit。逐文件改动清单见 `docs/xr-s0-jitter-debug-handoff.md`「P1 批次二与 P2 首批(2026-11-11)」小节;冒烟证据 `out/xr-batch2/`。

### 交付项与落点

| 项(工位) | 状态 | 落点摘要 |
|---|---|---|
| 空间音频 v1 | ✅ done | 改:`AudioTrackPlaybackQueue.kt`(`@Volatile spatialEnabled` `:38`/`@Volatile spatialPose` `:46` 双缝;立体声按 item 起播定死,写循环每块重读位姿 `:163-164`;单声道路径逐字保留,write 短计数 shr1 折算帧口型时钟不变)、`XrBrainHost.kt`(flag=true 注入空间缝队列 + 50ms 主线程 tick 按 cameraLookAt 视线系 atan2 喂位姿,距离经 `XrAvatarMount.defaultEyeHeightMeters` 标定);增:`SpatialPan.kt`(纯 JVM 等功率声像+距离衰减)+ `SpatialPanTest`。开关关/位姿未喂=单声道逐位不变 |
| C7 XrStereoRenderer 完整版 | ✅ 主体完成(佩戴态验收未做) | 改:`SoulLinkRenderer.kt`(XR tick 尾创建+驱动接影地面 xrShadowFollowTick;灯 rig 刚性平移对齐虚拟人 bbox 中心,各灯相对偏移逐位不变;applyLighting 尾回放 rig 偏移;地面高度随虚拟地面 `:1392-1397`)、`XrStereoRenderer.kt`(shadowCatcherEnabled 总闸 + 逐眼 setShadowingEnabled + 曝光三处同源 KDoc)、`XRFeatureFlags.kt`;增:`XrShadowFollow.kt`(纯 JVM rigOffset/sunDirection/epsilon)+ `XrShadowCatcherGround.kt`(UNLIT 接影面片 + 自带定向影灯,§3.6 修正)+ `XrShadowFollowTest`(实测 13 个 @Test) |
| 手部追踪手势(挥手回应) | ✅ 主体完成(真机未验) | 改:`xr_input.cpp`(手部三级探测 + 每帧 211-float 双手关节包 + 复用缓冲)、`xr_common.h`(kHand* 布局契约)、`XrInputEvents.kt`/`XrInputDispatcher.kt`(handJoints 通道)、`OpenXrHost.kt`(手势装配缝)、`XrInteraction.kt`(onWaveGreet 消费);增:`XrHandWaveDetector.kt`(纯 JVM 状态机:腕≥头−0.15m 抬手 + 掌心 −Z 方位角滑窗峰峰≥0.6rad≥2 反转 + 0.4s 防抖/3s 冷却)+ 测试(实测 13 个 @Test)。冒烟期两处缺口均降级(实例 wanted 未请求手部扩展 + 冒烟 APK 的 XrInputDispatcher 缺 dispatchHandJoints 通道);两者冒烟后均已落(wanted `xr_instance.cpp:159`、通道 `XrInputDispatcher.kt:115`+OpenXrHost `:144-147`),真机端到端仍待佩戴验 |
| 帧节拍优化 + 启动加载后台化(含 floor/scale 写入缝) | ⚙ 部分(默认行为不变) | 增:`FrameSyncLevel.kt`(+测试)、`XrAvatarRootMath.kt`/`XrAvatarLoadGate.kt`(+测试);改:`XrStereoRenderer.kt`(deferGpuWaitToXrThread/跨线程等栅栏 + teardown 时序约束 KDoc `:146-149`)、`XrAvatarMount.kt`(applyFloorOffsetCm/applyAvatarScale/loadAvatarFromAssetsAsync/destroy join 前置)、`OpenXrHost.kt`(crossThreadGpuWaiter 装配桥 + stop() 重排且自清 `:216-247`)、`XRFeatureFlags.kt`(`XR_FENCE_PIPELINE_LEVEL=1`/`XR_BACKGROUND_LOAD=false`)。档位②安全依据=上游 Fence.cpp/Engine.cpp 核实(§3.2 补充);floor/scale 命令收口由 P2 首批完成 |
| C3 RenderSurface | ✅ done(XR 接线未做) | 增:`internal/RenderSurface.kt`(五面接口)+ `xr/XrEyeRenderSurface.kt`(+测试 8 项);改:`SoulLinkRenderer.kt`(surfaceAssets=构造期 context.assets,触摸/守卫/尺寸收口走 renderSurface 单条委托,手机端逐位等价)。`XrEyeRenderSurface` 未接线(装配遗留) |
| P2 自由对话+半双工 与 用户锚点(floor/scale 收口) | ✅ done | 增:`XrFreeDialog.kt`(FSM:VAD 幅度阈值+滞回、SPEAKING 硬边界丢在录音频、1200ms 冷却+800ms 防抖)+ `XrAnchorBook.kt`(内存书+`demo_settings/xr_anchor_book_v1` 持久化)+ 两套测试;改:`XrVoiceInput.kt`(只读新增)、`XrAiPrefs.kt`(新键读写口)、`XrBrainHost.kt`(XR_FREE_DIALOG 默认关 + refreshMoveToTool 重注册 + 开麦失败退避)、`XrCommands.kt`(anchor save/list/goto/remove;floor/scale 改调 applyFloorOffsetCm/applyAvatarScale 真生效,pending/生效分列 state) |
| P2 固定注视点 + 提交深度层 | ⚙ 部分(重投影收尾未做) | 增 C++:`xr_foveation.{h,cpp}`/`xr_depth.{h,cpp}`;Kotlin:`XrFoveationProfile.kt`/`XrDepthLayerConfig.kt`(+测试);改:`xr_instance.cpp`(wanted 注视点行)、`xr_swapchain.cpp`(颜色链 FOVEATION_SCALED_BIN_BIT_FB + 拒绝回退)、`xr_frame.cpp`(end 段挂点)、`OpenXrHost.kt`(SessionInfo 暴露每眼深度纹理)。缺省全开 + loudly 降级;深度 nearZ/farZ 0.05/100 对齐 §3.4;当前全远深度≈零位置修正 |
| 字幕/聊天面板 | ⚙ 主体完成(quad 层真机未激活) | 增 C++:`xr_subtitle.{h,cpp}`;Kotlin:`XrSubtitleQuadPose.kt`(+测试)、xrapp:`SubtitlePanel.kt`(Canvas 软件绘制专用 HandlerThread)/`SubtitleTranscript.kt`(synchronized)+ 测试;改:`xr_frame.cpp`(quad 层组装)、`OpenXrHost.kt`(subtitleListener 装配缝)、`XrBrainHost.kt`(文本钩)、`XRFeatureFlags.kt`(`XR_SUBTITLE_PANEL=true`)。1.1.65 该扩展=runtime 分配 Surface(app 消费);quiesce 有界 join 500ms。冒烟期 wanted 未含该扩展走降级(见冒烟小节),扩展行冒烟后已落 |

新增纯 JVM 单测(数量为 2026-11-12 实测 `grep -c '@Test'`,gradle 未复跑):SpatialPanTest 11;XrShadowFollowTest 13 / XrAvatarRootMathTest 8 / XrAvatarLoadGateTest 6 / XrEyeRenderSurfaceTest 8;XrHandWaveDetectorTest 13 / FrameSyncLevelTest 5 / XrFoveationProfileTest 6 / XrDepthLayerConfigTest 9 / XrSubtitleQuadPoseTest 11;SubtitleTranscriptTest 14 / XrAnchorBookTest 12 / XrFreeDialogFsmTest 13(xrapp 三文件合计 39,与评审清点一致)。工位自述与实测不符处:C7 工位自述「XrShadowFollowTest 52/52 过」(52 与 13 个 @Test 对不上,口径未明)、空间音频工位自述「独立 JVM 全图 834 项全过」、P2 对话工位自述「25 项」(=XrFreeDialogFsmTest 13+XrAnchorBookTest 12 两文件之和,不含 SubtitleTranscriptTest)——均为桩环境自述,未复跑不计为通过,正式口径以集成门禁 gradle 全量为准。

### 门禁结论

- **工作流门禁四波全过**:waveB/waveD/waveF 各 1 轮、waveE 2 轮过(lastFailure 均空)。口径说明:这是本轮动态工作流的逐波评审门禁,记录仅含通过与轮数、无各波内容明细(非编译/测试门禁)——下文 gradle 情形另行如实列出。
- **当前工作树从未构建(本批最大悬空点)**:8 工位全部改动 + 冒烟后落地的评审修复(wanted 两行、MainActivity 影子接线与 onWaveGreet、挥手 gradle 行、影子地面高度修复、开麦退避、teardown 重排、waiter 自清、describe not-wired、xr_depth.h 注释)均未 commit 且未经任何构建/单测验证——冒烟 APK 早于这些落点。**下一轮佩戴复验/小米回归之前必须先跑一次全量门禁**(`:xrapp:assembleDebug` + avatar-ai-adapter/avatar-orchestrator/app/corelib 四模块 test),排期归装配/门禁波次;见遗留清单 A0。
- **代码评审 12 项 findings 全部修复**(评审结论 unfixedCount=0);回填时已在树上逐项核实,证据锚点:影子地面随虚拟地面(`SoulLinkRenderer.kt:1392-1397`)、wanted 11 项含手部/字幕两扩展(`xr_instance.cpp:149-160`)、MainActivity 影子默认+接线(`:268,:279`)与 onWaveGreet(`:127-130`)、xr_depth.h 挂点注释修正(`:61-69`)、describe() not-wired(`XRFeatureFlags.kt:73`)、teardown 时序约束 KDoc(`XrStereoRenderer.kt:146-149`)+stop() 先等帧收口再销毁(`OpenXrHost.kt:216-247`)、waiter 自清(`:244-247`)、眼高只读访问(`XrAvatarMount.kt:827`,`XrBrainHost.kt:521,:1091` 不再手抄)、挥手三行+分发通道(`xr_instance.cpp:159`/`MainActivity.kt:127-130`/`xrapp/build.gradle.kts:19`/`XrInputDispatcher.kt:115`)、开麦失败退避(`XrBrainHost.kt:192-195,:355-370`)。
- **一处争议收口**:帧节拍工位 followUp 称 OpenXrHost 手势装配尾随 lambda 会绑 onError 编译断——`XrHandWaveDetector` 构造参序为 onError(`:34`,默认空实现)在前、onGesture(`:37`)在后,尾随 lambda 绑 onGesture,该结论不成立;四波门禁记录中亦无人提出此问题。因本机无 kotlinc 且 gradle 未跑,「能编译」未经构建证实,以树上现状与下一轮全量门禁为准。
- **测试与构建口径**:gradle 全量门禁本轮未跑(工位实现期按铁律禁跑、评审亦无 gradle 环境);各工位自述的桩环境测试数未复跑,不计为通过,其中 C7 工位「52/52」与实测 @Test 数(13)不符、口径未明(见「交付项与落点」末段)。手机端小米真机五项回归仍未做。
- **冒烟期唯一热修**:`xr_depth.cpp:313` off-by-one(深度信息数组按 3+count 分配却写 4+count,AvatarXR-XR 线程 ArrayIndexOutOfBoundsException,两次冷启动必崩)——经授权改按 tmp.size() 分配(现 `:315-318`,注释注明),重建后 3 次冷启动零崩溃;后续冒烟检查全部基于修复后 APK(注意:该 APK 仍早于冒烟后落地的评审修复,见上文「从未构建」)。

### 真机冒烟结论(Pico 4,2026-11-12 03:15–03:36,未佩戴)

> 远程 adb 冒烟,非佩戴态。环境处置:会话解锁靠临时 `pm disable-user com.pvr.seethrough.setting`(结束已恢复);环境边界 GlobalUI 对话框(compositor 级)pm disable 后仍悬浮于前方 ~1.5m,恰与虚拟人同深度,input tap/DPAD 均不可达;定位追踪错误态(摄像头被遮)无法远程恢复。冒烟总耗时约 27 分钟(热修+guardian 解锁),超 20 分钟预算。watchdog 已 kill 无残留、prox 全程 0.00。

**12 项检查 11 过 1 阻塞**(⑫ 挥手;blocked 另列两类待佩戴项,见后。证据目录 `out/xr-batch2/`):

| # | 检查 | 结果 | 要点 |
|---|---|---|---|
| ① | 安装启动+冷启动出场 | 过(依据=日志,画面未验) | adb install -r Success;3 次连续冷启动零崩溃;MAPPING k=1.1037 s=0.9060 spawn=(0.0,−1.5)m、placement=(−0.48,−1.51)m yaw=16°;SELF-TEST=true、映射往返 Δ=0(均在 logcat)。⚠截图 `xr-b2-03-coldstart-avatar.png`(4320×2160)**只含系统层**——黑底+GlobalUI 环境边界对话框,无应用层/虚拟人(与 blocked#1 一致);冷启动出场的画面确认归佩戴态 |
| ② | 会话 FOCUSED | 过 | `logcat-smoke.txt` 实测:`XR_SESSION_STATE_FOCUSED` 23 处(其中 `oxr_session_manage_state action=4` 进入 FOCUSED 6 处)、显式迁移日志 `session state -> FOCUSED` 3 处。冒烟原记录「全程 16 次」按任一口径都对不上,按实测数记录 |
| ③ | XR_CMD state 回读 | 过 | `XR-STATE\|` 快照(`xr-b2-03-state.txt` 实测 7 行;冒烟原记录「12 行」与文件不符);spatialAudio/shadowCatcher/fenceLevel=1/freeDialog=false 等与设计一致 |
| ④ | place 重新放置 | 过 | reanchorToHead 生效(头部前方 1.5m 面向用户),state 回读 placement 一致(`xr-b2-04-place.txt`) |
| ⑤ | walk_to 指地走 | 过 | `logcat-smoke.txt` 03:26:03 `walkToStage(1.20,−1.00)m -> world(1.63,1.04)u turnAfter=true: STARTED`→WalkArrived×2;spatial az 0°→69° 证实位移被声像追踪。坑:多词参数必须内外两层引号,裸写被 adb 分词(§10 #15 复现) |
| ⑥ | come「过来」 | 过 | `logcat-smoke.txt` 03:27:01 `XR_CMD: come: 走向用户前约 1 m` → `walkToStage(−0.35,−1.03)m -> world(−0.00,0.55)u: STARTED`;WalkArrived×2;全程无 XR_CMD[ERR] |
| ⑦ | speak TTS+口型+空间声像 | 过 | speak 测试句回合完成;FaceDriver t 扫掠+音量包络+元音跟随 trace(`logcat-facedriver.txt`);XR-STATE spatial az=−1°→0°→69°→2°、d=2.37→2.44→1.55m 实时打点 |
| ⑧ | 字幕面板 | 过(仅文本链路) | transcript 3/4→4/4 入缓冲 + SentenceQueued/lastReply 含测试句。⚠冒烟 APK 的实例 wanted 清单未含 `XR_KHR_ANDROID_SURFACE_SWAPCHAIN` → quad 层 loudly 降级(`[XR-SUBTITLE] 降级停用` 日志在案),真机未见字幕层;扩展行冒烟后已落,待复验 |
| ⑨ | 接影地面 | 过(渲染日志判断) | 默认关(`KNOBS: eye shadows disabled`);`--ei shadow 1` 冷启动后 `eyeShadows=true` + state `shadowCatcher=true`(`xr-b2-09-shadow-on.png` 只含系统层,应用层不可见——见阻塞 1) |
| ⑩ | AVATAR-FPS 60s 采样 | 过(数值异常) | `xr-b2-10-fps-60s.txt` 实测 7 条帧统计,Δ提交=373/371/372/372/261/371,合计 2120 帧/60s ≈ **35.3fps**(其中一窗 26.1fps 低谷;稳态窗 37.1~37.3fps——冒烟原记录 headline「≈37.2fps」对应稳态窗,未注明剔除低谷口径);displayPeriod=13.92ms(71.8Hz),跳过累计 +1。对比 2026-11-09 佩戴基线 71.8fps 明显异常,shadow-on 复测再降至 ≈23.6fps;归因未定(未佩戴+追踪错误态+GlobalUI 面板+Pico 5min 强睡打断×4+P2 深度层新提交),需佩戴复测 |
| ⑪ | 生命周期 Home×5 | 过 | `xr-b2-11-home5.txt`:5 轮 pidBefore==pidAfter=23350、fatal=0、top 恒 aiavatar_xr。整场冒烟 logcat 共出现 5 个 AvatarXR 进程(20660/20661/23333/23348/23350,多次冷启动换程;fps 窗期间为 23348,Home 循环期间为 23350) |
| ⑫ | 挥手手势 | **阻塞** | 无 adb 注入/调试打点路径,需真人佩戴挥手;waveReq 计数器在位。冒烟期两处缺口均降级:实例 wanted 未请求手部扩展 + 冒烟 APK 的 `XrInputDispatcher` 缺 `dispatchHandJoints` 通道(`[XR-HAND]` 降级日志两条在案,`logcat-smoke.txt`);两者冒烟后均已落,真机端到端待佩戴验 |

**阻塞项(一律未验,待佩戴/真人):**
1. **视觉层验证**(①⑤⑥⑧⑨ 的画面确认):本机 adb screencap/screenrecord 均截不到应用 XR swapchain 合成层,截图只见系统层(GlobalUI 对话框+边界线;`xr-b2-03-coldstart-avatar.png` 实看即黑底+对话框);out/xr-s0 历史 45 张 `xr-s03-worn-*.png` 佩戴态截图全黑的结论沿用(实测 `ls | wc -l`=45,冒烟原记录「41 张」与目录不符)。需真人佩戴复拍。
2. **挥手手势**:需真人佩戴触发。

### 遗留清单

**A. 接线/装配遗留(代码已备,待装配波次):**

0. **全量门禁补跑(先于一切验收,本批最大悬空点)**:当前工作树从未构建——8 工位改动+冒烟后落地的评审修复全部未 commit 且未经构建/单测(冒烟 APK 早于这些落点)。下一轮佩戴复验/小米回归前必须先跑 `:xrapp:assembleDebug` + 四模块 test 全量门禁,排期归装配/门禁波次。
1. C3 `XrEyeRenderSurface` 接线:XrStereoRenderer 建 swapchain 后把单眼图像 w/h(×renderScale)喂给 XrEyeRenderSurface,XrAvatarMount 装配时传 renderSurfaceOverride,并在宿主停止帧循环后、engine.destroy() 前置 sessionAlive=false(接线前 SoulLink 行为与本波之前逐位一致)。
2. `MainActivity.setupRenderer` 改走 `loadAvatarFromAssetsAsync`(XR_BACKGROUND_LOAD=true 的生效前提):回调(主线程)内续做 load 后全部装配步,核对 FaceDriver.start/onModelReady 时序;接线前 state 的 not-wired 标注防误导。
3. `OpenXrHost.crossThreadGpuWaiter`/`subtitleListener` 静态装配桥正式化(渲染器随宿主实例注入,消除跨模块静态;泄漏面已由 stop() 自清收口)。
4. swapchain renderScale 运行时写入口(需 xr_swapchain.cpp 重建 swapchain,未做;§7 退路第 1 档仍为启动期定值 0.8)。
5. xrapp 装配点接注视点/深度旋钮:`XRFeatureFlags` 加 `XR_FOVEATION`/`XR_DEPTH_LAYER` 开关 + 装配期调 setFoveationProfile/setDepthLayerEnabled(现缺省全开、无旋钮入口);深度层若 VRMA 缩放≠1 需按真实 metersPerWorldUnit 传 nearZ/farZ(旋钮已可配)。
6. `XR_FREE_DIALOG` 常量从 `XrBrainHost.companion` 搬进 `XRFeatureFlags.kt`(describe() 同步加项)。
7. **深度重投影核心收尾**:corelib XrStereoRenderer RT 池导入深度 swapchain 图像作 DEPTH 附着(OpenXrHost.SessionInfo 已暴露每眼纹理名+格式 0x81A6→DEPTH24),把当前「全远深度≈零修正」换成真实逐像素位置重投影。
8. one-shot VRMA「播一遍归位」播放缝(批次一遗留 #3 后半)未动。

**B. 佩戴态验收遗留(远程不可验,一律未验):**

1. §9 #7 接触阴影佩戴验收(脚下阴影随动作、透视地面清晰可见)+ 开阴影后 AVATAR-FPS 复采(阈值/退路 §7 第 3 档)。
2. G5 帧分段真值(帧分段[10s] 加权)→ 决定 `XR_FENCE_PIPELINE_LEVEL` 默认是否升 2(§11 待定 #4;本轮无佩戴数据,默认维持 1)。
3. 冒烟阻塞两项佩戴复验:视觉层截图;挥手手势端到端(wanted 手部扩展+onWaveGreet+动画打包三行冒烟后已落,待 `[XR-HAND]` 首帧关节样本/GESTURE/play_anim 挂载日志验证,阈值集中在 XrHandWaveDetector.Config 可调)。
4. 字幕 quad 层真机观感:runtime 返回 Surface 实际尺寸 vs 请求 1024×320、撕裂(软件 Canvas 低频写入)、预乘 alpha 混合、字号 DPI 可读性、xrEndFrame 对 quad 层接受度(拒绝则一击停用降级);并按 PICO OpenXR SDK 文档核对厂商行为。
5. 空间音频佩戴听感(方位随头转的左右声像、走远变轻的距离衰减、口型时钟无回归——远程已验 az/d 打点与口型 trace,主观听感未验);声像块间无交叉淡化的块边界 zipper 噪声(256ms@16k,v1 接受;可闻则 writeStereoBlock 块首加 ~5ms 线性过渡)。
6. 注视点/深度层收益复测:佩戴态核对 `[XR-FOV]` 固定注视点已启用/`[XR-DEPTH]` 深度层就绪两行(冒烟已在)+ G2 复测看对 AVATAR-FPS 缺口的收益。
7. 免按说话档 VAD 阈值佩戴调参(speechStartAmp 3500/silenceAmp 1800/各时长,`XrFreeDialogFsm.Config` 桌面推定初值)。
8. 手机端小米真机五项回归(渲染/触摸旋转/手动相机/走动/切场景 + ai_cmd fps):本批 corelib 触摸/尺寸/销毁守卫/资产收口须随下次全量门禁真机回归补验。

**C. 语义/参数/增强遗留:**

1. 锚点语义:现实现=存「虚拟人当前位置」(move_to 的走动目标点;「走到用户身边」已有伪锚点 user 含 1m 社交距离);若验收认为应存「用户头位」,改 `XrCommands.anchorSave` 数据源一行(cameraLookAt eye 经同一 unmapPoint)。`move_to(user)` 与 `come_to_user` 语义重叠,LLM 混用时退掉 come_to_user 只留 move_to。
2. XR 会话重建后 corelib 根矩阵复位但 `XrCommands.scaleApplied` 不复位,届时 scale 1.0 重置一次(批次三会话重建挂钩顺手清)。
3. 握拳摇晃防误触(可选):加「食/中指尖−掌关节距离」开口判据,26 关节已全量投递,只改 Kotlin 状态机,C++ 零改动;已知口径:握拳摇晃会命中「抬手+掌心摆动」两要素,<1Hz 缓慢摆动不检出(有意)。
4. `XR_META_foveation_eye_tracked`(v1)眼动注视点作为后续档位(可选);XR_CMD 增加 subtitle 调试子命令(可选);barge-in 语音打断需麦与 TTS 同时开、与半双工互斥,留 P3。
5. 接影面片首版参数(半边 0.6m/最大不透明度 0.85)佩戴态不合适时调 `SoulLinkRenderer` 两常量;S0.2 静态路径(hostScene=null 自建场景)未挂接影地面(legacy,接影只存在于真渲染器模式)。
6. ULTRA 残余缝(评审提示):若未来 XR 应用 ULTRA(`softShadows=true`),`SoulLinkRenderer` 会让影灯走 PCSS,违背「PCF 非 PCSS」承诺——现不可达,留意即可。

**D. 评审未修项:0。** 12 项 findings 全部修复(核实锚点见「门禁结论」);其中 wanted 两行、MainActivity 影子接线、挥手三行、地面高度随虚拟地面、describe not-wired 等属「已知 followUps 的既定动作」,均在冒烟后落地,真机效果待下轮佩戴态复验。

## 佩戴回归攻坚(2026-11-13~14,用户佩戴首日反馈)

> 批次二交付后的佩戴实测暴露 4 类问题,本轮全数定位修复。核心教训两条:①OpenXR 同 profile 多次 `xrSuggestInteractionProfileBindings` 是**整组替换**语义(PICO 实锤),不是按 (action,路径) 合并;②凡 runtime 回传 jobject 的扩展,引用类别/所有权 spec 未规定,一律 `NewGlobalRef` 自持、不删原引用。

### 问题与修复

| # | 症状 | 根因 | 修复 |
|---|---|---|---|
| 1 | 启动即闪退(CheckJNI abort→SIGABRT) | `xr_subtitle.cpp` 对 `xrCreateSwapchainAndroidSurfaceKHR` 返回的 jobject 调 `DeleteLocalRef`——PICO 回传 runtime 持有的 Global(冒烟期扩展未请求故路径休眠未暴露,评审修复轮补 4 个 P2 扩展后首跑即踩) | 只 `NewGlobalRef` 自持+原引用不碰+回传 Kotlin 改 `NewLocalRef` 包装(Venture runtime 参考实现与 Wolvic 双向对拍);重建后 3 次冷启动零崩溃,**字幕 quad 层 PICO 真创建成功** |
| 2 | 手柄交互全灭(放置/指地走/PTT 间歇失效,组合逐会话轮换) | 批次二把 B/Y 追加(2 条)与 value 备用(4 条)各自独立 suggest 到 neo3 profile——整组替换语义下每次都换掉上一组,最终生效只剩最后一次的小集合:primary 活=其余死 ↔ value 活=其余死,与三会话历史逐一吻合 | neo3 改**单次 suggest 合并 18 条**(A/B/X/Y+trigger/squeeze click+value+摇杆+aim pose),`OK(18 条)`;value 折算加施密特迟滞(>0.6 锁存/<0.4 释放)消模拟量抖动假沿(真机 5 秒 8 次 REANCHOR 实锤) |
| 3 | 重置后人物离非常远(P1 时期正确) | `reanchorToHead` 本就只重算映射不传送人物(注释明写「虚拟人世界位不变」)——P1 时人物在出生点所以观感正确,走远后重置追不回 | 非走动态传送根节点回出生点 w₀ 并复位朝向(已应用缩放保留);走动中提示等停下 |
| 4 | 说完话 PTT 按不了(半双工门卡死 9s+) | `TurnCompleted` 与末句起播同毫秒竞态(日志双证):回合流 IDLE 先行,末句播完无人收尾 → 卡死 SPEAKING;期间 15 次 PTT 全被拒 | 自愈哨兵:`SpeechPipeline.hasPendingPlayback()`(合成/排队/播放在途都算)+ `onPlaybackEnded` 时真播完却仍标 SPEAKING 即拉回 IDLE(流式句间隙不误判);PTT 拒绝原因上屏字幕状态行 |
| 5 | 左手 X 按了没反应 | state 文案承诺「X/Y 同效 PTT」但代码把左手主键当未分配动作打点 | 双手主键同效 PTT(与文案对齐) |

### 配置与观感变更

- **手部追踪重新启用**:此前 A/B「启用=手柄点击全灭」结论是在多 suggest 替换 bug 的坏状态下测的,被污染不可信;绑定单次合并修复后重测。若真机确认互斥,再摘除并按 FeatureFlags 定去留。
- **免按说话档默认开**(`XR_FREE_DIALOG=true`):佩戴反馈「功能看不出」后打开,已真机验证自动开麦;VAD 阈值仍是桌面推定值(误触发调 `XrFreeDialogFsm.Config`)。
- **字幕面板半透明**:底色 217→96(≈38%)+`render()` 开头显式清屏(lockCanvas 不清屏,降 alpha 后不清则逐帧叠加回不透明);85% 挡人物,佩戴反馈后改。
- **LLM 切 DeepSeek**:设备 prefs `ai_provider=DEEPSEEK`(用户报硅基流动「一直思考中」);真机实测 `deepseek-flash` ttfb=961ms 全回合通,TTS 自动回落 Edge-TTS。
- **诊断仪表常驻**:XrInputDispatcher isActive 沿打点(6 布尔动作首观察/翻转)、aim pose isActive 沿、profile 变更监控(90 帧比对)、aim pose 首次送达打点——输入类问题排查先看 `[XR-INPUT]` 行。

### 当前待验(佩戴)

1. 手部追踪与手柄的互斥重测结论(本表 #2 修复后);挥手→打招呼动画端到端。
2. 免按说话 VAD 阈值佩戴调参;重置传送观感;value 迟滞后组合键手感。
3. B 组遗留(上节「B. 佩戴态验收遗留」)全部仍开放:视觉截图、G5 帧分段真值、深度逐像素、手机端回归等。
