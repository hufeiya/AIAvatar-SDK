# Pico 4 XR S0:开发完成状态 + 未解决抖动问题完整交接

> 面向接手开发者(或 AI)的自包含文档。目标:不重走弯路,直接从当前状态继续。
> 日期:2026-11-08 ~ 11-10(两天集中开发+调试)· 设备:Pico 4(PICOA8110,Android 10/API 29,PicoOS 5.13.7,骁龙 XR2 Gen1/Adreno 650)· 序列号 PA8110MGGC170339G
> 方案文档:`docs/xr-openxr-feasibility.md`(先读)· 本文是其 S0 实施后的增量交接

## 2026-11-10 接手复核（优先于下文历史推断）

- XR demo 默认模型现已按用户要求切为 `Doubao_SideSweptBob_BlackHair_ARKit52_v4.vrm`；构建时从 `app/src/main/assets/vrms` 拷入生成资产目录，不在仓库中重复存放。真机确认 PBR 模型、待机动画和透视画面均可显示；近距离移动观察期间 runtime 报约 39–45 FPS。下文其他性能和抖动实测数据主要针对旧的 `10.vrm`，不能直接代表新模型。
- 用户已在 `spring=0 idle=0` 会话确认：转头时人物整体仍抖。佩戴者的眼位姿只写入相机，并未反馈到人物骨骼；“转头给发丝施加惯性”没有代码依据。
- 原代码的 `Engine.createFence()` + `Fence.waitAndDestroy(FLUSH)` **不是 GPU 完成栅栏**。Filament 1.68.3 的 `FFence` 只在 CPU 驱动命令队列执行到标记时唤醒主线程；GPU 仍可能在写眼纹理。跨 EGL 上下文交给 OpenXR 前必须确认 Filament GPU 完成。`Engine.flushAndWait()` 会先排入 `driver.finish()`，再等待 CPU 队列；OpenGL backend 的 `finish()` 执行 `glFinish()`。
  - 一手依据：[Fence.cpp](https://github.com/google/filament/blob/v1.68.3/filament/src/details/Fence.cpp#L45)、[Engine.cpp](https://github.com/google/filament/blob/v1.68.3/filament/src/details/Engine.cpp#L708)、[OpenGLDriver.cpp](https://github.com/google/filament/blob/v1.68.3/filament/backend/src/opengl/OpenGLDriver.cpp)。下文“栅栏已排除半成品帧”的结论无效。
- 另一个确定缺陷：`Renderer.beginFrame(false)` 时原代码不绘制，但宿主仍将旧纹理配新 pose 提交。加计数后的前 1,000 帧 `beginFrameFalse=0`，但后续同一会话持续运行时出现大量跳帧：例如请求 11,795 帧、实际绘制 9,415 帧、跳过 2,380 帧；OpenXR 仍报告 72 FPS。该错误路径确实会发生，是否单独导致所有抖动无法仅凭计数判断。Filament 官方允许忽略 false 的跳帧建议，继续 `render` 两眼并 `endFrame`；离屏 renderer 关闭自身 frame pacing，由 OpenXR 控制节拍。
- 原“真流水线”注释与实际顺序不符：代码先收割并 `endFrame(N)`，再 `waitFrame(N+1)`；所谓“时钟偏置”把预测显示视界当作时钟差，没有使用 OpenXR 时钟转换扩展，不可据此偏移 pose 时间。
- 修前计数 APK / 日志存于 `out/xr-jitter-fix/instrumentation-before.apk`、`instrumentation-before-logcat.txt`。它只加计数，未改变原渲染决策，用于回退对照；请勿当作修复包。

### 本次修复与验证结果

- `XrStereoRenderer` 的双眼渲染后使用 `engine.flushAndWait()` 真正等待 GPU；只有双眼渲染并完成 GPU 同步才将成功状态交给宿主。即使 Filament 建议跳帧，也会绘制当前双眼图像，避免旧图像配新 pose。非法索引和失败路径不提交投影层。
- OpenXR 帧泵按单帧 wait/begin、渲染、完成 GPU、release/end 顺序运行，删除错误的自节拍时钟校准。超时只能取消尚未开始的渲染；已开始的任务必须完成才能释放图像。`shouldRender=false`、无效位姿及未渲染帧不会提交旧投影图像。
- 探针只观察已获取的真实图像，不再向尚未 acquire 的 swapchain 图像写入；弹簧参数在加载模型后才设置，`idle=0` 同时关闭呼吸层。
- Pico 4 佩戴 A/B：原版 `spring=0 idle=0` 时人物整体仍抖；修复版同一隔离条件下用户确认“明显稳定，不再抖动”。恢复动画和弹簧骨后，用户确认正常左右转头稳定。`0.55` 和 `0.7` 渲染比例都明显模糊，`0.7` 快速移动抖动没有改善，因此恢复原 `0.8`（1203×1203/眼）。
- **性能未达标**：修复前的 CPU Fence 不能证明 GPU 完成，因此先前 72 FPS 数字不能证明正确同步下的有效吞吐。修复后实测随场景变化明显，0.55 动画版约 29–50 FPS，恢复 0.8 后启动阶段约 23–26 FPS；不能声称已稳定 72 FPS。`tickStride=2` 仍将动画采样降至渲染频率的一半。后续优化需保留跨上下文 GPU 完成保证，并以佩戴状态复测画质和帧率。
- 完整门禁 `:avatar-ai-adapter:test :avatar-orchestrator:testDebugUnitTest :app:testDebugUnitTest :corelib:testDebugUnitTest :avatar-xr:testDebugUnitTest :xrapp:assembleDebug` 通过；新增两项跨线程帧交接测试，覆盖排队取消和开始渲染后不可取消。手机端实机回归仍未做。

### 后续：快速上下移动

- 用户对恢复原分辨率的动画版反馈：左右转头稳定，上下起身仍抖；关闭阴影后缓慢起身不抖，快速起身与快速转头仍抖。不能将整体抖动问题视为完全解决。
- Pico 运行默认关闭双眼阴影以降低 GPU 负载，`--ei shadow 1` 可恢复；手机端观感设置不受此开关影响。
- `GlbMToon.patchGlb` 跳过没有实际描边的 primitive 副本，同时保留表面材质布局。原分辨率、关闭阴影的真机对照，用户反馈快速移动仍抖但可能有所改善；性能随取景变化较大，不能只用头显静止时的 72 FPS 证明达标。
- 深度层 A/B 已失败并回退：提交 `XR_KHR_composition_layer_depth` 时，两眼 DEPTH24 采样显示人物深度最大值 0.0431、背景 0，与约 1.2m 距离相符；但用户反馈快速移动抖动更严重，透视消失且背景变黑。实验代码已移除；勿把支持扩展或深度纹理正确当作 Pico 能正确合成该层的证据。日志：`out/xr-jitter-fix/depth-experiment-logcat.txt`。
- 固定注视点渲染 A/B：设备支持 `XR_FB_foveation` 和 `GL_QCOM_texture_foveated`，双眼低强度配置成功，用户反馈画面正常但快速运动抖动差不多，日志未显示帧率稳定改善。该实验代码已撤回，日志：`out/xr-jitter-fix/ffr-experiment-logcat.txt`。
- 将 `xrLocateViews` 预测时间前移一个显示周期的 A/B，用户反馈快速移动抖动差不多，已撤回；最终版按 `xrWaitFrame` 给出的 `predictedDisplayTime` 定位。日志：`out/xr-jitter-fix/pose-lead-experiment-logcat.txt`。
- 排查建议：固定人物相对位置及头部运动，分别测 GPU timer query、CPU/GPU 等待、提交和合成器漏帧的逐帧分布。`flushAndWait` 的耗时包含队列与同步等待，不能直接等同纯 GPU 绘制时间。Filament 1.68.3 Android 的双目 multiview 不只是一个开关：当前两眼独立 swapchain，需要重做 array swapchain、JNI 绑定和兼容材质，再重新验证投影、alpha 与透视；收益尚未验证。
- 启用 Wi-Fi 调试可避免测试起身时拔线中断：设备地址 `192.168.2.23:5555`，地址可能随 DHCP 改变。

---

## 1. 项目与目标

在 Pico 4 彩色透视(VST)里渲染等身 VRM 虚拟人(复用仓库 corelib 的 Filament/MToon/弹簧骨骼/VRMA 栈),Kotlin + Filament 1.68.3 + OpenXR,不用 Unity。S0 尖兵范围 = OpenXR 会话 + 透视 + 真 SDK 渲染器等身输出 + 门禁测量。门禁 G1~G5 见方案文档 §7。

## 2. 当前代码状态(全部未 git commit)

### 新模块
| 模块 | 内容 |
|---|---|
| `:avatar-xr` | C++ OpenXR 层:`avatar-xr/src/main/cpp/{xr_instance,xr_session,xr_swapchain,xr_passthrough,xr_frame,jni_bridge}.cpp` + `xr_common.h`;Kotlin:`OpenXrHost`(EGL/XR 线程/帧泵)、`XrFrame`。**模块红线:不依赖 Filament**(跨模块传 Filament 类型直接编译错,用闭包隔离) |
| `:xrapp` | 宿主 app,包名 `com.neethu.aiavatar_xr`,`MainActivity.kt`(339 行,装配/帧槽/探针/广播命令全在这) |
| corelib 增量 | `xr/` 包:`XrStereoRenderer`(双 View+相机+RT 池+渲染)、`XrWorldMapping`(STAGE 米制↔世界单位纯数学)、`XrProjection`(非对称 FOV)、`XrAvatarMount`(VRM 装载/等身标定/tick 桥)、`XrPoseMatrix`(位姿→列主序矩阵)、`XrStereoFrame` |
| corelib 改动 | `SoulLinkRenderer`:C1 引擎注入(`injectedEngine`)、C2 抽 `tick()`(XR 不走 Choreographer)、C5 多 View(`xrTargetViews`)、`xrMode`、`springStride`/`tickStride` 旋钮、tick 分段剖析日志;`XrAvatarMount`:出生点重锚;`VrmSpringBoneManager`:`substepTargetHz`/`collidersEnabled` 旋钮 |

### 已接入 settings.gradle.kts:`:avatar-xr`、`:xrapp`

### 测试状态
全量门禁 `./gradlew :avatar-ai-adapter:test :avatar-orchestrator:testDebugUnitTest :app:testDebugUnitTest :corelib:testDebugUnitTest :xrapp:assembleDebug` 全绿。新增单测:XrWorldMappingTest(13)、XrProjectionTest(8)、XrPoseMatrixTest(8)。

---

## 3. 已修复并有真机验证的 bug(接手者必读,勿重蹈)

| # | 症状 | 根因 | 修法 |
|---|---|---|---|
| 1 | 运行 ~7 秒后黑屏 | `String.format` 拼接优先级炸弹:`"a"+"b"+"c".format(args)` 只 format 最后一段字面量,Long 撞 `%f` 抛异常→XR 循环 FATAL 拆会话(OpenXrHost 帧分段日志行) | 整段拼接加括号再 `.format` |
| 2 | 眼像内大量残影(“很多虚拟人”)+ 背景盖黑 | **Filament `View.BlendMode.TRANSLUCENT` 语义=不清屏直接叠画**,自定义 RT 上历史帧全烙进 swapchain | 改 `BlendMode.OPAQUE`(skybox 色 (0,0,0,0) 恢复覆盖式清屏);与透视层的合成由 OpenXR 层标志管,不经 View blendMode。⚠View 无 setClearOptions;上游明示 ClearOptions 只作用于 SwapChain,自定义 RT 背景只能靠 Skybox |
| 3 | 虚拟人落在世界 z≈−4(5 米外) | 上游 `transformToUnitCube()` 默认 centerPoint=(0,0,−4),bbox 中心落 (0,0,−4);装载只抬 Y 不动 x/z | `XrAvatarMount.loadAvatarFromAssets` 按 bbox 水平中心反解 anchorX/Z 归零 |
| 4 | 出生点随 guardian 重画“瞬移” | 出生点锚在 STAGE 原点(=guardian 中心)而非用户实际位置 | `XrWorldMapping.reanchorFromHead(headX,headZ,headYaw)`:首帧把放置点挪到头部前方 1.5m、θ=头部 yaw;数学性质=相机恒落世界 (0,·,1.596/s)。⚠触发用布尔标志(frameIndex==1 永不成立:XR 循环在 frameSink 接上之前已跑百余帧) |
| 5 | 刷新率在 90/72Hz 间漂,GPU 热节流迟帧 | runtime 自适应 | `xrRequestPreferredRefreshRate` 锁 72Hz(XR_FB_display_refresh_rate;nativeCreate+首个可见帧各请求一次)。真机生效:`FPS=72/72` |
| 6 | 帧相位对 vsync 网格滑移 → 迟/准帧交替(详见 §4) | **Pico `xrWaitFrame` 不吸收渲染溢出**(实测立即返回);渲染周期 16.5ms>槽距 13.9ms → 相位漂 | ①真流水线:投递帧 N 后立即 waitFrame(N+1),下一迭代开头才 latch+release+endFrame;②自节拍:投递后 `LockSupport.parkNanos` 到「显示槽前 3ms」;③时钟校准:见下条 |
| 7 | park 睡过头(FPS 8/72、MTP 104ms) | **Pico `predictedDisplayTime` 相对 `System.nanoTime` 有固定正偏置 ~26-28ms**(其传感→显示补偿视界) | lead=predictedDisplayTime−now;无偏时 lead=displayPeriod,超出即偏置;EWMA(9:1)平滑后从 park 目标扣除。已验证:FPS=72/72 锁定、FrmEarly=0、FrmLate=0-1 |

已实证的 Pico 平台规则(违反即炸):
- **endFrame 前必须 release** 引用的 swapchain 图像(deferred release → `XR_ERROR_LAYER_INVALID`),因此 GPU 完成等待必须在 release 之前,且放在**主线程**(GPU 与主线程后半段并发,尾随仅 ~2ms;挪到 XR 线程变成纯串行 +8ms=53fps 全超窗)
- GPU 栅栏(`engine.createFence`+`Fence.waitAndDestroy(FLUSH)`)必须:**runtime 的 release 时同步只覆盖它自己绑定的 EGL 上下文,管不到 Filament 自建共享上下文(C2)**;撤栅栏=合成器读半成品帧(用户实测抖动回归)。已销毁的 Fence 二次引用=use-after-free SIGSEGV
- **PICO runtime 枚举类 API(xrEnumerateViewConfigurationViews 等)capacityInput>0+views=nullptr 直接 SIGSEGV**,一律两段式
- 未佩戴时接近传感器让会话恒 IDLE,shell 只给佩戴态沉浸焦点;`adb settings` 291 项无可远程改的开关。佩戴后 `adb shell am start -n com.neethu.aiavatar_xr/.MainActivity` 可见
- 未佩戴 `adb screencap` 全黑;**佩戴态能截到合成层**(含左右眼内容,4320×2160)
- `screenrecord` 同样可用(佩戴态);`adb shell screenrecord --time-limit N /sdcard/x.mp4` + `adb pull`
- 前台是 VRGuardianActivity(边界设置)时沉浸 app 起不来(`am start` 报 "kept for the user" 且进程不创建)
- am start 会闪断沉浸会话 → 调试命令走广播 `XR_CMD`(已实现 place/opaque)

---

## 4. 未解决问题:转头剧烈抖动(当前唯一 open bug)

### 4.1 症状(用户多轮实测,全部第一手)
1. **完全静止(身体+头都不动)= 完全不抖**
2. **转头(无论快慢)= 剧烈抖动/漂移感**;走路也抖(平移无补偿属预期,但转头抖是核心异常)
3. **Pico 系统自己的透视画面转头时很稳**(设备合成器管线正常)
4. **关键线索:8fps 版本(时钟未校准,park 睡过头)完全不抖**(只是卡顿);**72fps 后抖动回归** —— 帧率与抖动正相关!
5. 走近虚拟人、绕到背后都正常(位置跟踪/近大远小已验证工作)
6. 静止时虚拟人会“呼吸”(idle 动画+呼吸层,正常功能)

### 4.2 已彻底排除(有实验数据,勿重查)
| 假设 | 排除实验 | 结果 |
|---|---|---|
| alpha 混合层不被 ATW | `XR_CMD opaque` 广播切不透明层实时 A/B | 不透明层同样抖 |
| 清屏/残影 | TRANSLUCENT→OPAQUE 修复 | 修好后与抖动无关 |
| 位姿数据链路 | EYEPOSE 三段打点(STAGE→world→camT 每秒)| 用户走动 1.65m 全程精确跟随;poseFlags=0xf(6DOF 全有效)|
| 姿态数学 | 人工审计 mapOrientation(四元数乘法)/poseToColumnMajor(列主序展开) | 均正确 |
| 帧调度 | PxrMetric:FrmEarly=0、FrmLate=0-1、FPS=72/72 锁定 | 完美仍抖 |
| GPU 半成品帧 | 主线程栅栏 vs 无栅栏 A/B | 去栅栏=抖动回归(半成品帧是真问题之一,但修好栅栏后仍抖)|
| 提交时序 | endFrame 窗口内化(自节拍) | 抖动仍在 → 时序不是(唯一)根因 |
| 刷新率 | 72Hz 锁定 | 无关 |

### 4.3 剩余候选根因(按嫌疑排序)
**H1(当前首嫌疑):弹簧骨骼内容自振**。证据链:
- tick 分段剖析(`XR tick profile` 日志,已内置):total 9.5~10.7ms,**弹簧块独占 9~10ms**(动画 0.39/蒙皮 0.08/表情 0.18 全便宜)
- 病理两层:①`VrmSpringBoneManager.update` 子步进 `ceil(dt×120Hz)` 最多 8 次 × 61 链 ~450 关节 × 每关节 12+ FloatArray 分配 + 2 次 getWorldTransform JNI + 矩阵求逆 = 每帧 ~2 万分配(JNI/GC 风暴);②**转头惯性甩动发丝链 + 碰撞体互推失稳**——转头=惯性输入,静止=无输入,8fps 时弹簧 4Hz 近冻结=安静:**完美解释症状 1/2/4**
- 仓库有同病前科:豆包模型头发频闪=弹簧碰撞球互推,缩球(head 0.071→0.060/neck 0.038→0.034)后频闪指标改善 27 倍(见 memory `doubao-hair-flicker-collider-fix`)
- **决定性隔离实验已备好未完成**:`am start -S -n com.neethu.aiavatar_xr/.MainActivity --ei spring 0 --ei idle 0`(全关=绝对静止雕像);用户上轮未看雕像就报告了(测的是前一个 session)。**接手第一件事:重跑此实验,盯着虚拟人转头**
- 若雕像转头不抖=弹簧病 → 修:批量矩阵读取/零分配/碰撞体互推(参考豆包修法)/降刚度;若雕像也抖 → 转 H2

**H2:Pico ATW 不补偿第三方 app 层**。8fps 不抖的另一解释=帧更新太慢,用户没感知;转头时我们的层内容永远滞后 ~36ms(ATW 只管系统层)。若 H1 排除:做「renderPose 前瞻补偿」——xrLocateViews 的时间戳加 1×displayPeriod(内容预测到实际显示槽),已定位修改点 `xr_frame.cpp` li.displayTime。
**H3:透传层在 app 层共存时的自身稳定性**(可测:录屏里房间地标轨迹平滑度,app 内 vs Pico 主页)。

### 4.4 现成 A/B 旋钮(全部已实现,启动参数)
```bash
adb shell am start -S -n com.neethu.aiavatar_xr/.MainActivity \
  --ei spring 0        # 弹簧骨开关(0=关)
  --ei idle 0          # VRMA idle+呼吸开关(0=关;两者全关=绝对静止雕像)
  --ei colliders 0     # 弹簧碰撞体开关(失稳 A/B)
  --ef subhz 45        # 弹簧子步目标 Hz(默认 120;45=dt27.8ms→2 步)
  --ei step 33         # 探针步长
  --ei frames 120      # 装配期合成帧探针帧数
  --ei engine 1        # 0=不共享 EGL 上下文(隔离 C1 变量)
```
广播:`adb shell am broadcast -a com.neethu.aiavatar_xr.XR_CMD --es cmd place`(重锚到当前头部前方 1.5m)/ `--es cmd opaque`(切不透明层)。

### 4.5 测量工具(全部现成)
- `logcat -s AvatarXR`:`帧统计`(XR 循环自计数 fps/跳帧,10s 一条)、`帧分段[10s]`(tick/CPU/GPU/栅栏分段+时钟偏置)、`EYEPOSE`(位姿三段,每秒)、`PxrMetric`(runtime 视角:FPS/MTP/**FrmEarly/FrmLate 相位健康度**/GPU/温度)
- 录屏:`adb shell screenrecord --time-limit 30 /sdcard/x.mp4` + pull;帧提取 `ffmpeg -i x.mp4 -vf "crop=2160:2160:0:0,scale=270:270" -r 15 frames/sq_%03d.png`
- ⚠录屏分析教训:先确认虚拟人在视野(HSV 粉色检测会把房间的粉色被子算进去);静止判别=逐帧灰度差分

---

## 5. 性能数据快照(72Hz 锁定、相位锁定后)

| 项 | 值 |
|---|---|
| FPS | 72/72 锁定,FrmEarly=0,FrmLate=0-1 |
| tick | 5.5~6ms(其中弹簧块 9~10ms 已被 tickStride=2 掩盖;tickStride=1 时裸露超预算)|
| Filament CPU | 0.6~0.8ms;GPU 提交 ~0ms;栅栏(GPU 并发尾随)~2-3ms |
| MTP | 36~43ms(runtime 报告;含 72Hz 下 1-2 槽结构时延)|
| GPU | 99%@587MHz、68~79°C(1504² 双遍;降 1203² 后 53~71%)|
| 已知代价 | tickStride=2 → 动画 36Hz 采样=用户可见“卡顿”(待 §4.3-H1 弹簧优化后恢复 72Hz)|

---

## 6. 构建/部署/调试命令速查

```bash
# 构建+安装(WiFi adb:192.168.2.23:5555;有线:PA8110MGGC170339G)
./gradlew :xrapp:assembleDebug
adb -s <serial> install -r xrapp/build/outputs/apk/debug/xrapp-debug.apk
adb -s <serial> shell am start -n com.neethu.aiavatar_xr/.MainActivity

# 全量门禁(改 corelib 必跑)
./gradlew :avatar-ai-adapter:test :avatar-orchestrator:testDebugUnitTest \
  :app:testDebugUnitTest :corelib:testDebugUnitTest :xrapp:assembleDebug

# 调试
adb shell am broadcast -a com.neethu.aiavatar_xr.XR_CMD --es cmd place   # 重锚
adb shell am broadcast -a com.neethu.aiavatar_xr.XR_CMD --es cmd opaque  # 切不透明层
adb logcat -s AvatarXR            # 主日志
adb shell screenrecord --time-limit 30 /sdcard/x.mp4 && adb pull /sdcard/x.mp4

# WiFi adb(有线时开启)
adb tcpip 5555 && adb shell ip -f inet addr show wlan0 && adb connect <ip>:5555
# ⚠设备休眠/离开 WiFi 会掉线("No route to host"),回网重连即可;IP 是 DHCP 的
```

关键文件锚点:
- 帧循环:`avatar-xr/src/main/java/com/neethu/avatarxr/OpenXrHost.kt` runLoop(真流水线+自节拍+时钟校准全在此)
- C++ 帧:`avatar-xr/src/main/cpp/xr_frame.cpp`(begin/end 时序、层组装)
- 渲染:`corelib/.../xr/XrStereoRenderer.kt`(renderFrame/清屏/栅栏)、`xr_swapchain.cpp`(kRenderScale)
- 内容:`corelib/.../xr/XrAvatarMount.kt`(重锚/旋钮)、`SoulLinkRenderer.kt`(tick/tickStride/剖析)
- 数学:`corelib/.../xr/XrWorldMapping.kt`、`XrProjection.kt`、`XrPoseMatrix.kt`
- 证据目录:`out/xr-s0/`(各轮 logcat/截图/布防脚本)

---

## 7. 给接手者的建议路线(优先级)

1. **跑隔离实验定案 H1**:`--ei spring 0 --ei idle 0` 启动 → 戴上 → 盯着雕像转头 → 抖/不抖。(若 8fps 线索可信,大概率不抖=弹簧病)
2. **若 H1 成立**:修 `VrmSpringBoneManager.update`:子步降载(已留 `substepTargetHz` 旋钮)→ 批量 `getWorldTransform`(一次取父链,增量算世界矩阵)→ 热循环零分配(scratch 复用)→ 碰撞体互推调参(参考豆包缩球修法)→ 修好后 `tickStride=1` 恢复 72Hz 动画,验证「不抖+不卡」
3. **若雕像也抖(H2/H3)**:renderPose 前瞻补偿(xr_frame.cpp li.displayTime += displayPeriod,一行实验);无效则录屏像素分析(虚拟人在视野内!)测滑移波形(振荡=合成器交替;恒定=纯时延)
4. 手机端回归(corelib 改动需小米真机五项:渲染/触摸/走动/切场景/fps;xrMode 默认值门禁设计上不影响手机,但未实测)
5. S0 门禁收尾:G1 近看边缘、G3 绕行漂移、G4 等身(全部依赖佩戴,人工判)+ G2(72Hz 已实测达标)
6. 未提交。改动量大(两模块新增+corelib 多处),建议分层 commit

## 8. 本次已确认达成的 S0 实质能力

OpenXR 会话/透视/swapchain 全链 ✅ · Filament 双目渲染到 swapchain ✅ · MToon VRM 等身渲染(静止)✅ · 世界锁定(静止/平移)✅ · 走近绕行 ✅ · 72Hz 锁定+相位锁定 ✅ · 出生点跟随用户 ✅ · 全量单测+编译门禁绿 ✅ · 平台坑清单(§3)✅

**一句话现状:距离「能安心给人看的 S0」只差转头抖动这一个 bug;所有基础设施、测量仪器、A/B 旋钮都已就位,勿推倒重来。**
