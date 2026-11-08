# 用 Pico 4 WebXR 头戴录制补齐道具系统生活细动作动画——调研

日期:2026-10-26 · 状态:**调研完成,可行性判定=成立(有前置修复项)** · 关联:docs/prop-system-feasibility.md §6.3 动画缺口、docs/arbitrary-motion-feasibility.md(外置通道/fbx2vrma)

一句话:本地 445 精选+1510 全库搜尽仍缺的生活细动作(坐姿看书/躺玩手机/打手柄/递花/站立书写),可以用现成的 Pico 4 WebXR 手势录制项目(`~/antigravity/valiant-noether`,WebXR 手势录制器 → VRMA)逐条**演**出来——录制→VRMA→入库→真机播放这条链**已经被验证过**(assets 里 7 个手势 VRMA 就是它产的,猜拳技能真机在用);缺的不是链路,是三个内容级缺口:①录制不含腿(用「供体剪辑合并」解,零 app 改动);②拇指映射疑似有 bug(写字/刷屏/握物前必修,有手柄合成兜底);③躺姿的 HMD 启发式按直立躯干设计(半躺录制+试录验证)。

---

## 1. 背景与要解决的问题

道具系统 P0~P2 已全部落地(activities.json 52 条+道具 47 件),动画缺口是最后剩下的内容短板:

- **P1 已证伪本地源库**:445 精选+1510 全库多轮关键词搜尽,**坐姿看书/躺玩手机/打手柄/递花/站立书写 5 个全没有**(Mixamo 本就不收生活细动作),按文档渠道 3 兜底用近似剪辑顶着(见 §3 表)。
- **P2 长尾再证伪一次**:17 个 P2 行(嗑瓜子/梳妆/吃泡面/吃冰淇淋/吃苹果/爆米花/端盘子/白板讲解/夹板记录/吹泡泡/玩魔方/画画/跳绳/羽毛球/呼啦圈/拍篮球/擦眼泪)渠道 1 再扫零命中,文档兜底=「外采(Mixamo 同样不收)或砍」——两条外采路都已被实测堵死。
- 头戴自录是第三条路:**这些动作本质上就是"一个人做一件小事"**,而 Pico 4 头显+裸手追踪恰好就是"一个人",动作库搜不到的动作,自己演一遍就有。且自录产物版权干净(自制,无 Mixamo 许可条款问题)。

## 2. 录制项目现状解剖(`~/antigravity/valiant-noether`,Gemini 开发)

`webxr-hand-recorder` v1.0.0,WebXR + three.js,在 Pico 4 浏览器(或 Wolvic Chromium)里跑 `immersive-vr` 会话,PC 侧 vite HTTPS 服务(`npm run dev`,局域网访问)。

### 2.1 采集范围:44 根人骨,三路合成

| 部位 | 采集方式 | 骨骼 | 真实度 |
| --- | --- | --- | --- |
| 双手 15×2 指 | **裸手光学追踪**:WebXR 25 关节逐关节四元数,经 basis 变换映到 VRM 指骨(`recordFingersFromSource`) | 拇/食/中/无名/小 ×3 节 ×2 手 | 10 指自由度,精细(拇指除外,见 §4.3) |
| 双臂 | **2-bone 解析 IK**:腕位取自裸手 wrist 或手柄 gripSpace,肩位由 HMD 位置启发式推出,余弦定理解肘(`ArmIKSolver.solveArmIK`,带 pole vector 防肘翻) | shoulder/upperArm/lowerArm/hand ×2 | 位置准确,肘向启发式(后下偏外) |
| 躯干+头 | **HMD 姿态启发式**:pitch/yaw/roll 按固定比例摊到 spine(0.10/0.12/0.08)→chest(0.12/0.12/0.08)→neck(0.20/0.20/0.10),head=头部世界旋转减去颈链 | hips(恒 identity)/spine/chest/upperChest/neck/head/shoulder ×2 | 朝向正确,**前倾/侧弯只有小系数,深弯腰录不出**;hips 旋转恒 identity、无位移(见 §4.2) |
| 腿 | **不采集**,导出时未录骨骼直接不写通道 | 无 | — |

双输入模式:①**裸手**(光学 25 关节,手指真实);②**手柄**(trigger/grip 按压值驱动手指合成预设 `recordSynthesizedFingers`,拇指是欧拉合成——**本身可弯**,是拇指 bug 的天然兜底,见 §4.3)。

### 2.2 工作流(已打通,含 PC 遥控)

1. `npm run dev` → Pico 4 浏览器开 `https://<PC IP>:5173`(自签证书)→ Enter VR;
2. **PC 终端 `node record-cli.js` 遥控**:Enter=开始/停止+自动保存,`set_scope` 可按左臂/右臂/躯干勾选录制范围,`set_gesture` 切手指预设(裸手模式不用),文件名随命令下发;
3. 停止后自动平滑(四元数滑动平均)+自动上传 PC `recordings/<名>.vrma`,头显里 HUD 实时显示帧数/骨骼数/诊断日志;
4. 录制参考系:首帧标定(取头部水平朝向为正前,WebXR -Z 前映到 VRM +Z 前),**录制开始时脸朝哪,模型的正面就是哪**;全程 baseOrigin 固定,身体不要整体挪位。

### 2.3 导出格式:标准 VRMA,与 app 解析器逐项兼容

`VRMAExporter.js` 产 GLB+`VRMC_vrm_animation` specVersion 1.0:44 根人骨的 `humanoid.humanBones` 映射(标准 VRM 1.0 命名)+**纯 rotation 通道**(无 hips translation)+未录骨骼不写通道+rest 全 identity(标准人体 rest 偏移)。与 app 侧逐项核对(`VrmaParser.kt`):

| 校验点 | 结论 |
| --- | --- |
| humanBones 映射解析(`buildHumanoidNodeMap`) | ✓ 直接读 |
| 表情轨道缺省(`buildExpressionNodeMap` 空容错) | ✓ 无 expressions 也解析 |
| rest 归一化(`parentWorldRot·raw·inv(boneWorldRot)`,对齐 three-vrm) | ✓ 录制骨架 rest 全 identity → 归一化直通,逐模型 rest 差异由引擎侧 retarget 消化 |
| hips translation 缺失 | ✓ 引擎按无位移剪辑处理;hips rest 高度取 humanBones.hips 节点静态 translation,导出器有写(0.82) |
| **链路已被真机验证** | ✓ **assets/animations/11_技能_猜拳/gesture_rock·scissor·paper、12_技能_看这边/gesture_up·down·left·right 共 7 个就是本工具产出**(解剖 gesture_rock.vrma 实证:25 通道/44 humanBones/无腿/无 translation,与导出器代码一致),猜拳/看这边技能真机在用——**格式→解析→播放→绑定全链无未知数** |

顺带:`recordings/` 里还有 gesture_love(比心)/gesture_shake_left·right(摇手)三个已录未入库,可零成本顺手收编。

## 3. 五个缺口动作 vs 头戴录制的对应关系

当前兜底(道具系统 P1 落地记录)与录制替换方案:

| 缺口动作 | 现兜底(近似) | 兜底的观感问题 | 头戴录制后 |
| --- | --- | --- | --- |
| 坐姿看书 | book→Elbows On Legs Leaning Forward(sitLoop,坐下即出书) | 空手撑膝,没有持书/翻页 | 双手持书+翻页细节,腿/hips 取同锚点供体,**观感原地升级** |
| 躺玩手机 | Laying On A Bed Idle(躺姿循环绑 phone) | 手放肚子上"凭空刷手机",且 2.12s 太短 | 举机+拇指滑动;腿/hips 取 Laying 供体 |
| 打手柄 | gamepad→Sitting To Typing | 打字手势冒充打游戏 | 真握手柄的握持+按压节奏(**手柄模式天然适配**:真握两个手柄=握游戏手柄) |
| 递花 | flowers→Taking An Item And Examining It | "端详"冒充"递出" | 双手捧花前伸→停→收回,一次性,播完 VrmaFinished 收花(现成语义) |
| 站立书写 | pen→Male Writing While Seated(坐姿写,站着播=姿势错) | 坐姿写站播 | 站立执笔书写循环,左手托夹板 |

## 4. 三个内容级缺口与解法(调研核心结论)

### 4.1 腿部缺失 → 「供体剪辑合并」(推荐,零 app 改动)

录制不含腿,直接当 base 槽播的话,引擎只写有轨道的骨骼(`VrmaAnimationEngine` 逐轨道采样写入),腿会**冻结在切换前一帧**——站立类动作恰好可用(腿冻在站立 idle 姿≈没差),**坐/躺类不行**(腿会从坐姿循环的中间帧定住,且录制剪辑的 hips identity 通道会顶掉供体坐姿的 hips 倾角,上半身弹直)。

**解法:离线合并脚本**(放 `tools/vrma-factory/` 或录制项目内,Node,~150 行,复用导出器的 GLB 组装代码反向做):

```
合并 = 录制剪辑(臂/指/躯干/头轨道) + 供体循环(hips[旋转+平移]/双腿/双脚轨道)
时长:以录制为准,供体轨道按循环周期平铺(tiling),接缝处交叉淡化 2~3 帧
输出:标准 VRMA,走常规入库三件套(assets/animations/<类别>/ + activities.json animation 字段 + bindings.json 条目)
```

- **hips 轨道整体取供体**(含平移)——坐/躺的"身体下降"本来就是 hips 平移+腿弯,录制永远采不到(§4.2),供体里现成;
- 供体优先选**同锚点的 sitLoopClip**(看书→Elbows On Legs,躺机→Laying On A Bed Idle):与就位链定姿完全同源,坐定后合并剪辑顶替 base 时 hips/腿无缝;
- 站立一次性类(递花/书写)可不合并直接播(腿冻结≈站立),追求干净就合并任意站立 idle 供体;
- app 侧备选方案(不推荐先做):activity schema 加 `upperBodyOverlay` 字段,执行器改调 `playVrmaAnimation(boneMask=UPPER_BODY_BONES)` 叠在锚点循环上(`AvatarRuntime.kt:999` mask 通路现成)——腿持续动更干净,但要动 `ActivityExecutor`+schema+单测,~30 行+回归;**先走合并脚本,验证不足再上 overlay**。

### 4.2 hips 恒 identity、无位移 → 全部由供体承担,不修录制器

`solveUpperBody` 里 hips 恒 identity、导出器不写 translation 通道,意味着**躯干的升降/深度前倾录不进去**( spine 前倾只有头部 pitch 的 10%+12% 系数)。这是设计如此(头显无法感知躯干绝对位置),不值得去修——合并方案下 hips/腿全归供体,录制器只需要把"手臂+头+手指"演对。深弯腰类动作(本清单没有)不适用此路,不做能力承诺。

### 4.3 拇指不能弯 → P0 必修,理由与修法

现象(用户实测):裸手录制时拇指不弯。代码定位:`main.js recordFingersFromSource`(:840)对全部 15 指统一用 `VRM_LEFT/RIGHT_FINGER_CONVERSION`(±90°Y basis 变换)——四指的 rest 轴向符合"+X 沿骨"假设,**VRM 1.0 拇指三节(metacarpal/proximal/distal)的 rest 轴向是斜向前(+Z 分量大),不在同一约定里**(three-vrm 官方加载器对 thumb 有单独分支),统一变换把拇指弯曲轴映射错→视觉僵直。

- **修法**:拇指三节单列一套 conversion,按 T-pose 下 WebXR thumb 关节朝向与 VRM 拇指 rest 轴向实测标定(建议拿"握拳"和"竖拇指"两个已知姿势当答案对拍,接 model-viewer/three-vrm 网页预览目检);0.5 人日量级。
- **影响面**:看书(持书)/躺机(拇指滑动)/书写(三脚架执笔)/嗑瓜子·玩魔方·古筝(指尖精细)都依赖,**不修则这批只能出手柄合成兜底或降级**;打手柄不受影响(手柄模式拇指本来就是合成欧拉)。
- **兜底**:若 Pico 光学对拇指根节的原始数据本身质量差(光学手追对拇指根普遍偏弱,需试录判定),退路=对拇指采用"姿态预设插值"(合成路径的拇指欧拉逻辑移植到裸手模式),牺牲真实度保可用。

### 4.4 躺姿录制的姿势学约束

`solveUpperBody` 的肩位估计按"直立躯干"设计(肩=头位 ±0.18m 水平偏移),完全平躺时头部 pitch≈-90° 会经摊配链条把躯干"仰"到约 50~60°、肩位贴头——**恰好近似"靠床头半躺刷手机"**。实践建议:躺椅/枕头垫高到 45° 半躺录制(舒适+角度对口),腿/hips 由 Laying 供体给完整平躺。P0 试录一条 5s 样片合并后 model-viewer 目检再定案,不行就退"坐姿举臂过头顶"近似。

### 4.5 腿追(Pico 自研,SteamVR 串流 VRChat 可用)为什么本期用不上

准确的边界是**机型+浏览器**,不是 WebXR 协议本身:PICO 官方 WebXR 文档写明 **WebXR Full Body Tracking 仅在 PICO 4 Ultra 的 PICO 浏览器上支持**(标准 Pico 4 的浏览器不暴露);WebXR body tracking 规范本身已有草案且 Babylon.js 已实现,设备侧不开口才是关键。标准 Pico 4 的腿估数据(OS 5.11 起 AI 估计)只走 native/PCVR 链路——串流时桥接为 SteamVR tracker pose 给 VRChat 消费,Web 层摸不到;另有 PICO Motion Tracker 实体硬件走 OpenXR 原生 API。

对本清单(5 核心+13 长尾)腿全是静态姿势,供体合并已覆盖:**标准 Pico 4 → 本期不引入腿数据;若设备是 Ultra,值得顺手测一次 PICO 浏览器的 WebXR Full Body Tracking**(比 SteamVR 采集路线便宜得多,可作录制器后续增强);未来录全身舞蹈/运动再走 SteamVR 采集 tracker pose→BVH→`fbx2vrma` 另立调研。

## 5. 录制动作清单(主交付)

### 5.1 核心 5 条(替换现有兜底,P1 遗留缺口)

| # | 动作(活动 id) | 姿势/供体(腿+hips) | 采集模式 | 录制要点 | 时长/loop | 现兜底(将替换) |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | 坐姿看书 `reading` | 坐阅读椅/直背椅;供体=Elbows On Legs Leaning Forward(同锚点 sitLoop) | 裸手 | 空手演:双手持书于胸前一臂,视线落手,周期性翻页(拇指参与,**依赖拇指修复**);身体不挪位 | 20~30s 循环 | Elbows On Legs 空手撑膝 |
| 2 | 躺玩手机 `bed_phone` | 45° 半躺(枕/躺椅垫高);供体=Laying On A Bed Idle | 裸手 | 举手机至脸斜上方,另一手托或同手持,拇指周期滑动;先试录 5s 目检(§4.4),不行退坐姿举臂 | 10~15s 循环 | Laying 2.12s 手放肚子 |
| 3 | 打手柄 `game_time` | 坐姿(游戏机前);供体=Seated Idle With Hands On A Table(或 Sitting To Typing) | **手柄模式** | 双手真握两个手柄置于腹前≈握手柄,间歇按扳机(grip/trigger 驱动合成手指,拇指天然可弯);头部随屏幕微动 | 15~25s 循环 | Sitting To Typing 打字手势 |
| 4 | 递花 `give_flowers` | 站立;供体=任一站立 idle(或免合并直播) | 裸手 | 双手捧花于胸前→前伸递出→停 0.5s→收回;一次性,播完道具自动收(petals VFX 照旧) | 3~5s 一次性 | Taking An Item And Examining It |
| 5 | 站立书写 `clip_board`(#32) | 站立;供体=站立 idle | 裸手 | 左手托夹板于腰前,右手三脚架执笔短行程书写,头部低垂看手(**强依赖拇指修复**);周期性停顿看远处 | 10~15s 循环 | Male Writing While Seated 坐姿错播 |

### 5.2 长尾可录 13 条(P2 行,按需逐条上线,每条≈0.5 人日含入库)

| # | 动作(场景表行) | 姿势/供体 | 采集模式 | 要点 | 拇指依赖 |
| --- | --- | --- | --- | --- | --- |
| 6 | 吃泡面(#16) | 桌坐;供体=Seated Idle With Hands On A Table | 裸手 | 握叉挑面送嘴,吹凉停顿 | 中 |
| 7 | 舔冰淇淋(#18) | 站立;供体=站立 idle | 裸手 | 持筒于胸,间歇凑嘴舔 | 低 |
| 8 | 吃苹果(#19) | 站立;供体=站立 idle | 裸手 | 持果咬合+咀嚼(头部配合) | 低 |
| 9 | 嗑瓜子(#12) | 地毯坐姿看电视;供体=Holding An Object Idle 对应坐姿 | 裸手 | 捏取送嘴节奏,视线朝"电视" | 高(捏取) |
| 10 | 爆米花(#23) | 坐姿;供体=坐姿 idle | 裸手 | 抓取→送嘴循环 | 中 |
| 11 | 梳头(#15) | 站/坐;供体=对应 idle | 裸手 | 持梳从额向后在发区划过,换边 | 中 |
| 12 | 擦眼泪(#57) | 站立;供体=站立 idle | 裸手 | 纸巾轻拭眼角,头微低 | 低 |
| 13 | 玩魔方(#41) | 坐姿;供体=坐姿 idle | 裸手 | 双手胸前转方块,手指细节最重,**拇指修复后再录** | 最高 |
| 14 | 画画(#42) | 站立(画架前);供体=站立 idle | 裸手 | 右手悬腕短弧,左手间歇伸出蘸取 | 高 |
| 15 | 白板讲解(#31) | 站立;供体=站立 idle | 裸手或手柄 | 指示棒指点+空手比划,头朝"白板" | 低 |
| 16 | 吹泡泡(#40) | 站立;供体=站立 idle | 裸手 | 持棒平举缓挥,嘴部前送(表情轨道另说) | 低 |
| 17 | 弹古筝(#63) | 坐姿;供体=Sitting Cross Legged(同锚点) | 裸手 | 双手于腿前拨弦轮指,现兜底=静坐抱筝观感差距大,**收益最高的一条** | 高(拨弦) |
| 18 | 耍折扇(#64) | 站立;供体=站立 idle | 裸手 | 腕部开合扇+换手,拇指食指捏扇骨 | 高 |

### 5.3 明确不录(头戴单人不适用,维持外采或砍)

| 场景表行 | 原因 |
| --- | --- |
| 跳绳(#47) | 全身跳跃,腿是主体,腿追未接入 |
| 羽毛球挥拍(#48) | 跨步弓步全身发力(仅挥臂可录但失真大,不值得) |
| 呼啦圈(#49) | 髋部画圆是主体,hips 恒 identity 录不出(§4.2) |
| 拍篮球(#50) | 运球下蹲+重心大幅移动 |
| 端盘子(#24) | 行走+托盘,`Holding An Object While Walking` 现成已够 |

顺手项(零录制成本):`recordings/` 里已录未入库的 gesture_love(比心)/gesture_shake_left·right(摇手)可收编进 04_交流手势 或 12_技能 目录,供 `<act:>`/比心场景调用。

## 6. 落地计划

| 阶段 | 内容 | 工作量 | 门禁 |
| --- | --- | --- | --- |
| P0 前置 | ①拇指 conversion 修复+标定(握拳/竖拇指对拍,model-viewer 目检);②合并脚本 v1(tiling+hips/腿取供体);③试录验证:看书一条全链(录→合并→入库→`ai_cmd activity` 真机) | 1~1.5 人日 | 试录条真机全链过=道具随动画出没+循环+stop 收场干净 |
| P1 核心 | §5.1 五条批量录制+合并+入库(新类别目录建议 `13_生活细动作/`,activities.json 五行 animation 字段替换,bindings.json 五条新条目——**新路径零 1:1 冲突**,旧兜底条目删除) | 2.5~3 人日 | 每条:真机活动全链+截图;旧兜底无引用残留(`ActivitiesAssetsTest` 资产树对拍自然锁) |
| P2 长尾 | §5.2 按 0.5 人日/条按需上线(优先:古筝>魔方>嗑瓜子>其余) | 按需 | 同上口径 |

工作流固定为:**演**(Pico 录,PC Enter 控制)→ **存**(自动落 `recordings/`)→ **看**(model-viewer/three-vrm 网页先目检,烂条重录)→ **合**(供体合并脚本)→ **入库**(资产三件套)→ **验**(真机活动全链)。外置通道(`getExternalFilesDir`+adb push,MainActivity.kt:798)可作免重打包的灰度验证入口,稳定后择优入 assets。

## 7. 风险与边界

| # | 风险 | 等级 | 缓解 |
| --- | --- | --- | --- |
| 1 | 拇指修复后仍不理想(Pico 光学拇指根数据本身弱) | 中 | 合成兜底(姿态预设插值);手柄模式场景先录 |
| 2 | 躺姿录制观感(§4.4)不确定 | 中 | P0 试录样片先裁决,退路=坐姿举臂近似 |
| 3 | 演技质量:对着空气演持物,幅度/节奏全凭想象 | 中 | model-viewer 预览快筛重录;循环类多录几条挑;道具由绑定表挂手,轻微不精确可被道具遮住 |
| 4 | 合并脚本边界(时长对齐/接缝跳变/hips 平移取供体的相位差) | 中 | tiling+2~3 帧交叉淡化;hips 平移整段取供体不做逐帧混合;单测用两段已知 VRMA 锁行为 |
| 5 | VRM0.x 模型(4705)未抽验 | 低 | 解析层归一化对 rest 差异鲁棒;入库前 4705 各播一遍(ai_cmd play)即可 |
| 6 | 录制参考系:身体整体转向会被记为头部相对旋转,半躺时 yaw 基准漂 | 低 | 录制纪律:开录时正对目标方向,全程身体不挪位不转体 |
| 7 | 录制器散落 repo 外(`~/antigravity/valiant-noether`),机器一换即失传(同 fbx2vrma 前科) | 中 | 收编进 `tools/vrma-factory/webxr-recorder/`(或至少 README 指路+git 托管),拇指修复一并落在收编后版本 |
