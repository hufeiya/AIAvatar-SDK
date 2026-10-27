# 电影级运镜可行性:无遮挡取景、面向半球特写、AI 导播

> 2026-10-27 预研(代码盘点 + dream_bedroom 真机复现)。回答四个主诉:①人物运动时家具/地板/墙遮挡;②AI 控制跑动远近失控;③AI 说话不一定切特写;④特写拍后脑勺、躺姿特写失效,而"跟随面部"又会撞上遮挡。
> 关联文档:`docs/dream-bedroom-integration.md`(墙体剖切/交互点)、`docs/collision-feasibility.md`(场景 collider 四期,几何源复用)、`docs/multi-avatar-feasibility.md`(Stage 相机/GROUP_SHOT)、`docs/gamepad-control-feasibility.md`(手柄 look 通道,手动优先级成员)。
> **范围钉死**:本文的"运镜"=机位决策(何时、什么景别、从哪个方位看)+位姿解算(无遮挡、合法、平滑到达)。执行层闭环三段原语(strafe-pan/orbit/scroll)已成熟**不动**;不含镜头语言 DSL/时间线编排/动态模糊等观感升级(§10)。

---

## 0. 结论速览

1. **四个主诉各有一个确定性代码根因,全部真机复现**(§1,截图 14 张归档 `out/camera-feasibility/`,已拷 `docs/images/camera-feasibility/`):
   - 遮挡:剖切候选集=墙+天花板(`dream_bedroom.cutaway.json` 五组,`alwaysVisibleNodes:["FLOOR"]`,床/桌/柜零覆盖),且 [OcclusionFlipGate] 在身体/相机任一运动窗口**冻结全部显隐**(`SceneOcclusionController.update` :187 提前 return)——运动期新出现的墙体遮挡要等静止+0.25s 才解除(实测整帧绿墙,图 t6b_wall_frozen)。
   - 远近:AI 行走与相机**零联动**(`LocomotionDriver` 无任何 camera 引用),唯一自动行为是"角色逼近静态机位 <0.9m 切 FOLLOW"(`SoulLinkRenderer.kt` :3372-3382),反向(走远出画)无人管(实测人物跑向窗边后完全出画,图 t4_run_far_*)。
   - 说话:相机决策完全委托 LLM 自发 `<cam:>` 标签(`AvatarSession.dispatchCues` :1343),本地说话事件无联动——实测本次模型自发的是 `<cam:medium>` 不是特写,且人物 heading 停在朝东,说话画面是 3/4 侧身(图 t5_speaking_full2)。
   - 后脑勺/躺姿:`shotPose` 全部 preset **yaw=世界固定角**(CU/MS/FS/LS yaw=0,OS yaw=38°,`SoulLinkRenderer.kt` :3862-3935),与角色朝向零相关——背对时特写 100% 后脑勺(图 t2);躺姿下同款世界角水平机位怼在躯干上(图 t3_lie_closeup),全景拍两只鞋底(图 t3_lie_full)。
2. **方案 = 三层,分工铁律「人 > LLM(景别意图) > 导播(时机) > Solver(方位与遮挡)」**:新增 **ShotSolver** 纯函数层(面朝半球候选弧 + 线段-AABB 视线遮断检测,复用 `OcclusionMath` + 场景 colliders 几何源),新增 **CameraDirector** 事件导播(走/说/姿势事件→景别,监督 tick 出画/遮断重取景,参考 DebateCameraDirector 仲裁骨架),执行层做两处小改(shotPose 接受 Solver 位姿注入;FlipGate 单向化:hide 即时、unhide 需 settle)。**LLM 标签语义降级为"景别请求"**,方位永远本地解算——这是同时解决③"不可靠"和④" naive 跟脸会撞床"的关键。
3. **不引入渲染级 raycast**:遮挡检测=线段 vs 保守 AABB(纯 JVM 可单测,仓库传统);几何源优先复用 `dream_bedroom.colliders.json`(15 条棱柱,含床/桌/柜/墙,正是墙以外缺的那批);dream_bedroom_2/_3 无 colliders,用 `colliders_scan` autogen 补(§8-P2)。
4. 分期:**P0 站姿链闭环 3.5~4.5 人日**(Solver+说话自动特写+走路自动跟拍+面向半球),**P1 姿态感知+监督 2~3 人日**(躺/坐弧线候选+接触家具豁免+FlipGate 单向化+出画重取景),**P2 AI 协议与多场景 2~2.5 人日**。合计 ≈8~10 人日(§8)。
5. 侧发现(非相机,真机实锤,建议单独修):跑步转弯过冲把角色推到东墙**外侧**(x=4.41 > 墙外缘 4.21)且碰撞未回推,人物滞留墙外(§7)。

---

## 1. 四问题真机复现(2026-10-27,dream_bedroom,Doubao_SideSweptBob 模型)

### 1.1 主诉①:家具/地板遮挡 + 运动期墙体不剖切

| 图 | 操作 | 结果 |
|---|---|---|
| t1_tv_full / t1_tv_medium | `walk_to (0.25,-1.72)`(电视前)→ `camera_shot full/medium` | 画面底部整条电视柜顶面(带手柄)挡住双脚小腿;中景在阅读椅前时脚凳/扶手挡住整个下半身 |
| t6b_wall_frozen | `pad move 0 1 8`(连续走动)+ 立即 `orbit 314`(相机甩到房外北侧)→ 立即截图 | **整帧纯绿墙**,人物在墙后行走完全不可见——翻转闸门在运动窗口冻结显隐,该藏的墙不藏 |
| t6b_wall_settled | 同上,相机停稳落进室内后 | 墙恢复正常显隐逻辑,人物可见 |

根因三层:候选集没有家具(`SceneOcclusionController` 只吃 cutaway 组,furniture 永不隐藏;地板被 `alwaysVisibleNodes` 显式锁死);闸门全冻结(`OcclusionFlipGate.update` 任一运动源为真 → `settledForSeconds` 归零 → `flipsAllowed=false` → `SceneOcclusionController.update` :187 直接 return,hide 也一并冻结);相机本身无碰撞(`orbit/scroll` 可以穿墙穿家具停在非法位姿——T6 的 orbit 直接把 eye 送到了 `(0,0,-9)` 墙外 1.3m)。

**结构性事实**:凸房间里相机在一侧时,眼→身体射线恒穿同一面墙,角色在室内怎么走都不改变"哪面墙该藏"——闸门冻结的可见伪影集中在**相机换侧飞行窗口**(运镜穿越时错墙状态持续整个飞行期+0.25s)。这把"修闸门"的风险面压小了:只在运镜期高频翻转,而那正是要新做的窗口。

### 1.2 主诉②:AI 跑动远近失控

| 图 | 操作 | 结果 |
|---|---|---|
| t4_run_far_mid / t4_run_far_arrived | `camera_shot full` 落位后 `walk_to (3.35,-5.25) 1.9`(跑向窗边) | 静态全景相机原地不动,**人物完全出画**,两张图里只剩床头柜和书桌 |
| walk_to 回显 | 任意 walk 命令 | `"pair with camera_shot follow for a tracking camera"`——行走与运镜只有文案级联动 |

根因:全链路无一处"主体距离管理"。FOLLOW 的距离语义是 `max(当前距离, 2.5×span)` 保底(`shotPose` :3909-3918),激活时贴脸就跟得贴脸;0.9m approach guard 只处理"走近静态机位"单方向,且本场景默认机位在墙外(z=+1),bounds maxZ=-0.85,最近approach ≈1.85m——**guard 在 dream_bedroom 永远不会触发**。LLM 侧唯一手段是 prompt 教的自发 `<cam:follow>`(`PromptTexts.kt` :444 等四处),模型忘发就出画。

### 1.3 主诉③:AI 说话不一定切特写

实测时序:`send_chat` → 回合开场模型自发 `chat: CameraChanged MEDIUM_SHOT`(切了档,但不是特写)→ `cameraShot=MEDIUM_SHOT`。三个事实:①切不切、切什么完全看模型自觉(DeepSeek 系 toolRounds=0/忘发标签有前科,见 `docs/nl-action-reliability.md`);②即使切了,**朝向不管**——当时 heading 停在朝东(上一条被打断的跑腿遗留),说话画面是 3/4 侧身;③视频模式独有的 TurnCompleted→延时回特写(`MainActivity.kt` :1487-1499)是唯一本地自动化,普通模式没有。无 agent 相机工具(`AgentToolCatalog` 只有读视角 `getCurrentView` 和观察 `observe_camera`)。

### 1.4 主诉④:特写后脑勺 / 躺姿失效

| 图 | 操作 | 结果 |
|---|---|---|
| t2_backhead_closeup | `walk_to (0,-6)`(直线向北,停下面朝 -z,`walk_state` heading=-179°)→ `camera_shot closeup` | **100% 后脑勺**,面部零像素 |
| t3_lie_closeup | `tools_call interact_with bed_lie` → `camera_shot closeup` | 相机怼在髋/大腿上,脸不在画面 |
| t3_lie_full | 同上 → `camera_shot full` | 床尾视角两只鞋底占满画面,人头在远端枕头处 |

根因:CU/MS/FS/LS 的 `yaw=0f` 是**世界坐标方位**(相机永远从 +Z 侧看),不是"当前视角"也不是"角色面向"。角色转身即后脑勺。而"改成角度始终跟随面部"的朴素修法撞上几何事实:躺床时面朝上,水平面内的"面朝方向"无意义;相机若贴脸方位插进床沿以下,画面就是床垫/地板(t3 实测的固定世界角已经是这个失败的温和版)。**正确解是带遮挡检测的候选弧搜索,且躺姿要换解算域(俯拍弧),不是换跟随目标**(§4)。

---

## 2. 现有运镜体系盘点(复用什么、改什么)

| 部件 | 位置 | 状态 | 处置 |
|---|---|---|---|
| Manipulator 原语 + 闭环三段 | `SoulLinkRenderer.kt` :3769-3854(strafe-pan :3801 / orbit :3820 / scroll :3833,常数钉扎 :493-510) | 成熟,到位判定 :3851 | **不动**(换算公式依赖常数) |
| 8 shot 枚举 + span 缩放 preset | `CameraShot.kt`、`shotPose` :3862-3935 | yaw 世界固定=问题根源 | 保留枚举与距离语义,yaw/pitch/eye 改由 Solver 注入 |
| FOLLOW 跟拍 | :3909-3918(pivot 骑身+yaw/pitch 激活快照+距离 max(现值,2.5×span)) | 唯一跟拍,但距离/角度无语义 | 距离改 Solver 按速度档定;快照 yaw 改 Solver 面向角 |
| 0.9m approach guard | :3372-3382(Stage 侧孪生 `AvatarRuntime.kt` :976) | 唯一自动联动,单方向 | 收编为导演规则之一,补"走远/出画"反方向 |
| 墙体剖切 | `SceneOcclusionController`(检测线眼→头/胸/臀,组 AABB,0.25s 回显)+ `OcclusionMath.segmentIntersectsAabb/transformAabb/expand` + `OcclusionFlipGate` | 墙+天花 only;运动窗口全冻结 | 剖切保留为兜底;**FlipGate 单向化**;`OcclusionMath` 直接复用为遮挡查询原语 |
| 场景 colliders | `dream_bedroom.colliders.json` 15 条(4 wall+8 furniture+3 prop,floorY=-0.97)、`SceneColliders.kt`、`scanRenderableWorldAabbs`(全场景 AABB 扫描,T4 autogen 源) | **家具几何数据已在**,dream_bedroom_2/_3 缺 | Solver 遮挡体的首选几何源;_2/_3 用 colliders_scan 补 |
| LLM 相机标签 | `TagCapabilityRegistry.kt` :104-109(8 shot 词表)、`AvatarSession.dispatchCues` :1343(吐字即执行)、`enableLlmCamera` :192、prompt 教学 `PromptTexts.kt` :444/:650/:977/:1201 | 即时执行、无仲裁 | 保留入口,语义降级"景别请求",落位走 Solver |
| 多人 Stage 相机 | `Stage.kt` :1204-1483(`setGroupShotFitted` 视锥拟合 `GroupFrameMath` :23-74,GROUP_SHOT yaw 固定常量) | 与单人**复制粘贴级孪生** | 本期只复用 `GroupFrameMath`(出画检测直接用);驱动收敛列技术债(§10) |
| 辩论导播骨架 | `DebateCameraDirector.kt`(ShotSpec+signature 去重+lock/auto/holdMs)、事件源 `DebateRig.bindCamera` :261-314 | 事件→机位查表,无遮挡无过渡 | CameraDirector 的仲裁骨架参考,抽公共语义不直接复用类 |
| 事件回调 | `AvatarEvent.CameraChanged`(app 层合成);渲染层 shot 无 onArrive/onInterrupt(超时只打 Log :3777,实测 3 次 "Camera shot transition timed out") | 导演层无法感知 glide 完成 | 补两个回调(P1,编排需要) |
| 视锥包含数学 | `GroupFrameMath.frame`(33° 竖 FOV+实时 aspect,单人分支取头胸采样点) | 已有 | 出画检测直接调用 |

---

## 3. 设计原则

1. **分工铁律**:手动操作(触摸/手柄 look/ai_cmd camera_shot)> LLM 标签(景别意图)> 导播规则(时机)> Solver(方位、距离、遮挡——纯本地权威)。上层只声明"要什么景别",永远不声明"从哪边拍"。
2. **遮挡三防线,按优先级**:①解算避让(选本来就不被挡的机位,家具不隐藏所以这是唯一家具防线);②墙体剖切兜底(已有,单向化后运镜期也工作);③监督重取景(主体出画/视线被遮 → 重解算)。
3. **不可回退约束**:闭环常数钉扎不动(手势/运镜换算依赖);`CameraShot` 枚举、`ai_cmd camera_shot`、`<cam:>` 词表对外兼容;触摸即时取消 steering 的交互保留。
4. **纯函数可对拍**:Solver 与出画检测全部是 JVM 纯几何(无 Filament 依赖),单测锁已知答案(仓库传统,`OcclusionMath`/`GroupFrameMath` 已是此风格)。
5. **崩溃红线**:P2 真机验收 3/3 Filament panic 的前科是 layerMask/castShadows 翻转风暴(`OcclusionFlipGate.kt` 头注)。单向化+限流后必须重跑剖切场景回归(§6、§9)。

---

## 4. L1:ShotSolver(新 corelib `camera/ShotSolver.kt`,纯函数)

### 4.1 输入/输出

```kotlin
data class SolverInput(
    val shot: CameraShot,              // 景别意图(距离/构图语义)
    val head: FloatArray, val chest: FloatArray, val hips: FloatArray,  // 世界锚(现 boneAnchor)
    val poseKind: PoseKind,            // STANDING / SITTING / LYING(来自 ContactPose 状态机,app 已有)
    val faceYawRad: Float,             // 面向方位(§4.4)
    val occluders: List<Aabb>,         // 遮挡体(§4.3,墙按当前显隐态过滤)
    val roomBounds: WalkBounds?,       // 复用 meta bounds clamp
    val floorY: Float?, val ceilingY: Float?,
    val currentCameraYawRad: Float,    // 过渡代价用
)
data class ShotPose(val pivot: FloatArray, val distance: Float, val yawRad: Float, val pitchRad: Float)  // 与现 ShotPose 同形
```

### 4.2 候选生成(关键:姿态分域)

- **STANDING/SITTING**:方位角在 `faceYaw ± 70°` 半球内取 N=9 扇区(正脸、±17°、±35°、±52°、±70°),pitch 固定 preset 值(CU 6°/MS 4°…);每扇区 2 档距离(preset × 1.0 / ×1.35,防贴墙退无可退)→ ≤18 候选。OS 的 ±38° 天然落在此域内。
- **LYING(躺)**:水平"面向"无意义,改**俯拍弧**:方位角全圆 N=8,pitch ∈ [35°, 60°] 两档,高度 clamp `≥ 床面估计 +0.3m`(床面=接触 collider 顶面,拿不到就 floorY+0.6);距离仍按 preset(CU 特写从上前方 45° 俯拍 = 电影里标准的"床戏特写"机位)。
- **通用 clamp**:eye 不出 roomBounds(扩 0.3m)、`floorY+0.15 ≤ eye.y ≤ ceilingY-0.1`、eye 与任一遮挡体 AABB 膨胀 0.15m 相交则弃用(相机不进墙/床/柜)。
- **FOLLOW**:距离改 `按速度档`:walk ≥2.2×span、run ≥3.2×span(替换 max(现值,2.5×span));yaw=Solver 面向角而非激活快照(角色转弯跟拍缓随,pitch clamp ±60° 保留)。

### 4.3 遮挡检测与几何源

- 判定:候选 eye→head、eye→chest 两条线段,对每个遮挡体 AABB 跑 `OcclusionMath.segmentIntersectsAabb`(含 `expand` 0.06m,与剖切同余量)。任一命中 → 候选不可用。
- 遮挡体集合 = 场景 colliders(furniture/prop/wall 棱柱,按 yaw 保守包成世界 AABB——yaw≠0 的少数体会偏胖,宁过度避让不穿帮;P2 可选补 segment-vs-rotated-prism 提精度)+ 剖切组 AABB(墙按**当前显隐态**过滤:已隐藏的墙不算遮挡)。地板不进集合(水平视线永远不脚朝下;俯拍弧由 pitch 域保证不拍穿地板)。
- **接触家具豁免**:坐/躺时角色所接触的家具(当前 ContactPose 的 anchor 反查最近 collider id)从集合剔除——否则坐阅读椅永远判"被椅子挡"。床沿对躺姿 CU 的半遮挡(床沿挡胸口以下)是**构图**不是失效,由打分的可见面积项处理,不做几何特判。
- dream_bedroom 无 colliders 数据的场景退化:遮挡集只含剖切组 AABB(= 现状墙兜底),Solver 仍解决后脑勺/朝向/距离,家具遮挡留给监督 tick 的出画重取景。

### 4.4 faceYaw 的权威来源(标定项)

头骨世界矩阵的水平前向(-Z 或 +X 逐模型轴向不一,VRM0 右手系 180° 前科见配饰 P0)→ 退化链:head 骨 yaw → hips 骨 yaw → 根节点 heading(`walk_state` 已有)。躺姿取骨盆 up 向量判断"仰/俯"进入 LYING 分域。**首个接入模型必须真机标定一次**(`ai_cmd state` 的 lookAt yaw 与画面朝向对拍),错则加逐模型校准表(同配饰 4705 phone 180°Y 的既有先例)。

### 4.5 打分与降级

`score = 2.0·朝向对齐(与 faceYaw 夹角,正脸最优) − 1.0·过渡代价(与当前相机 yaw 差角) − 0.5·俯角超限(CU 俯视 >25° 罚) + 0.3·可见面积估计(头胸采样点在候选视锥内的比例,复用 GroupFrameMath 采样思路)`。全候选不可用时降级:取"遮挡线最晚命中"(穿透深度最小)的候选 + 距离 ×1.6 拉远,并回报 degraded=true 给导演层(导演可改切 FS 远景兜底)。

成本:≤26 候选 × ≤20 体 × 2 线段 ≈ 千次 slab 测试/次解算,微不足道;解算时机=切镜头时+监督 tick 失效时(≠每帧),频率由导演层限 2Hz。

---

## 5. L2:CameraDirector(新 app `camera/CameraDirector.kt`,事件导播)

参考 `DebateCameraDirector` 的 signature 去重 + lock/auto 两态骨架,扩成三态优先级:

```
手动锁存 MANUAL(触摸/pad look/ai_cmd camera_shot 显式) — 2.5s 无操作后自动回落 AUTO
LLM 请求 <cam:shot> —— 定景别,Solver 落位;enableLlmCamera=false 时忽略
自动规则 AUTO —— 事件表 + 监督 tick
```

事件映射表(全部是已有事件,零新协议):

| 事件 | 导演动作 |
|---|---|
| WalkStarted(speed) | 无锁定时切 FOLLOW,Solver 定距(§4.2);LLM 本回合已发 `<cam:>` 则尊重之 |
| WalkArrived / WalkInterrupted | 会话 SPEAKING → CU/MS(Solver 面向解算);否则回 FS 静观 |
| SentenceStarted(本地说话事件,已有) | 当前距离 > CU 档 ×1.3 且 LLM 本回合未发标签 → 切 CU(minHold 4s 防断句抖动) |
| TurnCompleted | 延时 1.5s 回 MS(对齐视频模式既有体验 :1487-1499,推广到全模式) |
| interact ENTERING/EXITING(坐/躺链) | ENTERING 完成 → 按 PoseKind 重解算当前景别(躺→俯拍弧);EXITING → 预回 FS |
| 相机监督 tick(0.5s) | 三查:①主体出画/裁切(head+feet 世界点投视锥,`GroupFrameMath` 采样复用);②眼→head 视线遮断(Solver 遮挡集);③距离越档(> 档位 ×1.6)。连续 2 tick 失效才动(hysteresis),重解算当前 shot |

配套小改:渲染层 shot 增加 `onArrive/onInterrupt` 回调(现在超时只打 Log,导演编排不了"到了再说话"这类时序);0.9m approach guard 收编为 tick 的距离规则,原逻辑删除(避免双写)。

---

## 6. L3:执行层两处改造

1. **位姿注入**:`setCameraShot(shot)` 重载 `setCameraShot(shot, ShotPose)`,steering 目标用注入位姿;无注入时回落现 `shotPose`(=世界角,兼容旧调用)。pivot 仍每帧收骨骼锚(呼吸/微动不脱框),yaw/pitch/distance 用 Solver 解。
2. **FlipGate 单向化**:`flipsAllowed=false` 只冻结 **unhide**,hide(消除遮挡)即时放行;加每帧 ≤1 组翻转限流。崩溃风险对策:P2 前科是"身体动+相机动窗口的双向翻转风暴",单向化砍半翻转量+限流防同帧多组;真机回归=碰撞四期的剖切场景验收走查(墙组显隐+窗外雾景,`docs/dream-bedroom-integration.md` §验收)+ 10 分钟连续运镜烤机。若仍崩,退路=hide 也排队到下一帧边界批量执行(1 帧延迟不可感知)。

---

## 7. 侧发现(真机实锤,非相机域,建议单独跟进)

1. **跑步过冲穿墙滞留**:`walk_to (0.3,-1.6) 1.9` 起跑时角色面朝东,转弯过冲把 root 推到 x=4.41(东墙棱柱外缘 4.21 之外),`collision blocked by wall_east at (4.41,-3.25)` 两次后 `stopWalk at (4.41,-1.90)`,人物**滞留墙外**且碰撞推离没有把她送回室内(SoulLinkRenderer 日志实锤)。与已知缺口"walkBlockedNotice 无消费方""blocked 停步落点不回拉"同族,建议:blocked 归因时目标点朝室内回拉一步。
2. **walk_to 默认速度漂移**:同命令 `walk_to --ef ai_x 0 --ef ai_z -6.0` 一次走 1.2m/s(WALK)一次跑 1.9m/s(RUN,`startWalk ... speed=1.90 gait=RUN`),未传 ai_arg 时疑似复用上次速度/按距离启发,待复核。
3. **POSE_ACTIVE 拒绝 walk_to**:自主模式把角色留在阅读椅坐姿时,`walk_to` 直接 `rejected: POSE_ACTIVE`——AI 通道需先 stand_up;LLM prompt 是否教了这个顺序待核(自主 FSM 自身有退出链,外部命令没有)。
4. 相机状态查询的 `cameraTarget` 曾出现 `(0,0,-8)`(pivot 被带离 MODEL_CENTER 4m)——orbit 与 scroll 组合后 pivot 语义漂移,做 Solver 时以 `getLookAt` 实测为准,别信"target=模型中心"的假设。

---

## 8. 分期与验收

| 期 | 内容 | 人日 | 验收(全部 ai_cmd 脚本化,可重放) |
|---|---|---|---|
| P0 | ShotSolver 站姿域(面朝半球+遮挡检测+clamp)+CU/MS/OS/FOLLOW 接注入+导演事件表(Walk/Sentence/Turn)+手动优先级 | 3.5~4.5 | ①背对角色 `camera_shot closeup` → 特写见脸(对照 t2);②`walk_to` 远端跑 → 全程在画(对照 t4 出画);③`send_chat` 无 LLM 标签 → 说话 4s 内切面向特写;④Solver 单测:已知答案布景(遮挡扇区剔除/正脸优先) |
| P1 | 躺/坐分域俯拍弧+接触家具豁免+FlipGate 单向化+监督 tick 出画重取景+onArrive 回调 | 2~3 | ⑤`interact_with bed_lie` → CU 见脸不撞床沿(对照 t3);⑥T6b 重放:运镜穿越期无"整帧墙"帧;⑦对话中把相机手动怼进家具 → 2 tick 内自动脱困;⑧剖切回归走查(墙显隐/窗外雾景)+10min 运镜烤机无崩溃 |
| P2 | LLM 协议文档化(景别请求语义)+prompt 更新+_2/_3 场景 colliders_scan autogen 补标定+faceYaw 逐模型校准表+Stage 复用 Solver 评估 | 2~2.5 | ⑨三场景跑同一脚本①~⑤全过;⑩弱模型(会忘标签的)下说话特写命中率 100%(本地兜底) |

验收基线截图已归档 `docs/images/camera-feasibility/`(t1~t6b 共 14 张),每条验收项括号内即其对照的"现状失败帧"。

---

## 9. 风险与坑清单

- **Filament layerMask 翻转崩溃回归**(最高风险):对策=单向化+每帧限流+烤机;前科与机理见 `OcclusionFlipGate.kt` 头注与道具 P2 验收记录。
- **faceYaw 轴向逐模型漂移**:VRM0/1、ARKit52 模型头骨轴向不一(4705 的 180°Y 前科);必须标定+校准表,否则"面向半球"变"背向半球"比现状更糟。
- **AABB 保守性**:yaw 棱柱包 AABB 偏胖 → 过度避让(机位偏移可感);先接受,P2 按需补旋转棱柱线段测试。
- **遮挡数据缺口**:dream_bedroom_2/_3 无 colliders.json,Solver 家具防线在这两个场景静默退化(与碰撞四期同一缺口,colliders_scan 一次补齐)。
- **镜头抖动**:LLM 标签+导演规则+监督 tick 三方都能触发切镜 → signature 去重+minHold+2 tick hysteresis 三重防抖,否则"呼吸式运镜"。
- **手柄 look 通道互扰**:pad look 是连续模拟量,算手动锁存;`release` 或 2.5s 无输入才回 AUTO(防止 AI pad 命令与导演抢相机——pad 是 AI 通道,但语义上用户在"开手柄")。
- **视频模式**:已有 TurnCompleted→CU 逻辑,导演上线后收编为规则表一行,避免双写(它在 `MainActivity` 层,不在渲染层,注意搬干净)。

---

## 10. 明确不做(本期)

- 渲染级 raycast/三角形检测(AABB 原语够用,纯 JVM 可测)。
- 家具动态剖切(床/桌永不隐藏——剖切组是资产侧契约,家具隐藏的观感破坏场景可信度;一律靠解算避让)。
- 镜头语言 DSL/时间线编排/dolly zoom/手持感噪声等观感层(待三防线稳定后另立文档)。
- 单人/多人两份相机驱动的完全合并(Stage 已参数化 target 且行为有差异,本期只共享 Solver/检测纯函数,合并列技术债)。
- 多人导播(正反打/过肩叙事)——DebateCameraDirector 已覆盖辩论场景,通用化待单人链验证后另立期。
