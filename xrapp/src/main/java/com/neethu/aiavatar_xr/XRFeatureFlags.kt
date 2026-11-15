package com.neethu.aiavatar_xr

/**
 * XR 宿主红线开关(docs/xr-openxr-feasibility.md §4.4「按 app/companion 的红线
 * 开关模式另立一份」)。val 常量:构建期定值,不做设置页——XR 宿主无 2D 设置
 * 界面,改行为改这里重装。
 */
object XRFeatureFlags {

    /**
     * 透视(批次一,S0 已落地):核心 API ALPHA_BLEND 投影层叠在透视层上
     * (§11 定案 2)。false = 启动即置不透明投影层(盖住透视,诊断用,
     * 等价于 XR_CMD opaque 打开后的稳态)。
     */
    const val XR_PASSTHROUGH: Boolean = true

    /**
     * 空间音频 v1(批次二):AudioTrackPlaybackQueue 立体声 + 等功率声像 +
     * 距离衰减(§5)。**true = 批次二启用**(消费路径由空间音频工位接线;
     * 接线缺失时按单声道直放降级,不阻塞主流程)。
     */
    const val XR_SPATIAL_AUDIO: Boolean = true

    /**
     * 接触阴影接影地面(C7 完整版已落,§3.6):UNLIT+shadowMultiplier 隐形
     * 接影地面 + 定向影灯(PCF 1024 / 禁 PCSS)。**已接线**(xrapp 装配侧把本值
     * 传进 XrStereoRenderer.shadowCatcherEnabled 总闸,并作 `--ei shadow` 旋钮
     * 的默认值):true = 双眼阴影开 + 接影面片可见;false = 双眼阴影关 + 接影
     * 面片不建。`--ei shadow 0/1` 可在启动时覆盖,用于性能和观感对照。
     */
    const val XR_SHADOW_CATCHER: Boolean = false

    /**
     * 跨上下文同步档位(批次二帧节拍,docs/xr-openxr-feasibility.md §10 风险 2
     * 三级退路 + §11 待定 #4):1 = 第①级「主线程 flushAndWait」(**默认**,S0
     * 装机口径,行为逐位不变);2 = 第②级「XR 线程等 Filament 栅栏(Fence.wait
     * 跨线程),主线程先跑下一帧」。是否把默认升到 2 由**佩戴态 G5 分段真值**
     * 决定(本轮无佩戴数据,维持 1);装配决策在 XrBrainHost.armFrameSyncLevel
     * ——经 OpenXrHost.crossThreadGpuWaiter 装配桥 + XrStereoRenderer.
     * deferGpuWaitToXrThread 成对写入;非法值如实回落第①级并打日志。
     */
    const val XR_FENCE_PIPELINE_LEVEL: Int = 1

    /**
     * 模型加载后台化(批次二,S0 遗留 13/19;分片2 接线,2026-11-15 真机冒烟
     * 判失败回退默认 false):true = 初始装配与 load_model 切换走
     * XrAvatarMount.loadAvatarFromAssetsAsync——**注意 2026-11-15 真机取证**:
     * Filament 1.68.3 线程契约禁后台 GL(gltfio asyncBeginLoad 经 JobSystem
     * 提交,非引擎线程 SIGABRT「This thread has not been adopted」,PICO 4
     * PICOA8110/5.13.7 启动即崩);该方法已修订为门控+主线程排队执行,行为
     * ≈同步路径(主线程 GL 段期间 XR 循环同样无法出帧),翻转 true 无收益
     * 且等待 Filament 升级/ModelViewer 分叉前不应再开。false = 现行同步
     * 加载(loadAndAssembleSync 路径装配序与分片2 前完全一致),1.2~10.2s
     * 主线程阻塞窗口为已知基线。
     */
    const val XR_BACKGROUND_LOAD: Boolean = false

    /**
     * 字幕/聊天面板(批次二 P2,docs/xr-openxr-feasibility.md §6 P2 表):
     * XR_KHR_android_surface_swapchain 把 Android Surface(Canvas 会话文本,
     * [SubtitlePanel])渲成 XrCompositionLayerQuad(avatar-xr xr_subtitle.cpp)。
     * **true = 默认开**:装配期建 SubtitlePanel 并创建 surface swapchain;扩展
     * 未启用/创建失败/runtime 拒绝一律 loudly 降级([XR-SUBTITLE] 日志 + state),
     * 渲染主链路照常。**false = 一键关**:装配缝不注册,全程不触碰 native 面,
     * 零开销。启用前提已落:xr_instance.cpp wanted 清单含
     * XR_KHR_ANDROID_SURFACE_SWAPCHAIN_EXTENSION_NAME(required=false,runtime
     * 不提供时仍 loudly 降级,不 fatal)。
     */
    const val XR_SUBTITLE_PANEL: Boolean = true

    /**
     * UI 面板 POC(阶段0,docs/xr-app-feature-port-plan.md §5.1):第二个
     * surface swapchain quad 层承载可交互 Android View 树([UiPanel]:按钮/
     * 滑杆/滚动/文本框/焦点/内置键盘),射线求交+触摸注入([UiPanelInputBridge]),
     * 握把单独长按开/关。**true = 装配**(§5.1 技术验证本体);false = 一键关:
     * 装配缝不注册、挂点不接,输入路径与无挂点逐位一致。失败一律 loudly 降级
     * ([XR-PANEL]/[POC-IME] 日志),渲染主链路照常。
     */
    const val XR_UI_PANEL: Boolean = true

    /** state 快照用的一行摘要(backgroundLoad 已接线,分片2)。 */
    fun describe(): String =
        "passthrough=$XR_PASSTHROUGH spatialAudio=$XR_SPATIAL_AUDIO " +
            "shadowCatcherDefault=$XR_SHADOW_CATCHER " +
            "fenceLevel=$XR_FENCE_PIPELINE_LEVEL " +
            "backgroundLoad=$XR_BACKGROUND_LOAD " +
            "subtitlePanel=$XR_SUBTITLE_PANEL uiPanel=$XR_UI_PANEL"
}
