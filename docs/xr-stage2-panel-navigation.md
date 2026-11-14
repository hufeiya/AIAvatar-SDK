# XR 阶段 2 结题报告:面板页签导航与 AI 设置

> 2026-11-15 完成。实施设计 [xr-app-feature-port-plan.md](xr-app-feature-port-plan.md)(§5/§6、§7 阶段 2 行),上游 POC 结题报告 [xr-ui-panel-poc.md](xr-ui-panel-poc.md)。本文是阶段 2(面板页签导航、AI 设置页、保存/生效链、冒烟命令)的施工与验收结题记录:六个分片(`61ac3f6bf`→`4ef662fce`)加一轮评审修复(`ee0736391`)。真机冒烟全过,佩戴态交互未验(needs-wearing)。实测设备 PICO 4(PA8110MGGC170339G)。文中门禁与单测结果均为施工期实测记录的转述,本文档不重跑。

## 1. 结论

计划 §7 阶段 2 出口「头显无需 adb 可配 AI 并完成 ASR→LLM→TTS;重启仍生效,失败可恢复」:**命令与数据链路已全部走通,手指操作层待佩戴复验**。XR_CMD 冒烟矩阵全过(页导航/表单读写/保存生效链/状态回显),端到端完成 deepseek-flash 一轮 LLM→TTS,force-stop 重启同配置生效,六把 Key 全程 logcat 零泄漏;保存失败臂恢复语义(含上下文身份还原)由代码路径与 JVM 测试锁定,真机未触发(§6)。设备无人佩戴,OpenXR 会话全程未达 FOCUSED,面板视觉/手势/键盘手感归佩戴复验清单(§5),一律 needs-wearing,不判 fail。

评审发现 10 条(全部核实属实)经 `ee0736391` 修复其中六条,余四条低危未修列遗留(§6):修复=保存失败臂只回写 AI 配置不还原上下文身份、种键时机晚于 SelectContext 构造、旧会话协程僵尸、面板 visibility 翻转不重排(高危)、用法错误回显 Key 泄漏。

## 2. 施工记录(分片与提交)

| 分片 | commit | 要点 |
|---|---|---|
| 1 宿主基建 | `61ac3f6bf` | XrApplyStatus.kt(纯 JVM 状态机:IDLE/SAVED/APPLYING/APPLIED/FAILED,CAS 推进,代次单调,busy=SAVED‖APPLYING);XrCompanionHost.kt 用例装配(CardBindings/SelectContext/UpdateAiSettings,init 两步=种 ai_context_id=xr_default+采纳身份,反向 brain.attachCompanion);XrBrainHost.rebuildSession(代次认领→APPLYING→停录音/撤事件与旧会话 Job→ContextHandover flush→close→build,失败臂按 pre-apply 快照恢复);staleCallback 代次+引用+busy 三重闸;describeState 增 stores/apply 行。XrApplyStatusTest 5 例 |
| 2 页签骨架 | `41bd2e3dd` | UiPanelTabs.kt(CHAT/CHARACTER/MOTION/SETTINGS 枚举正本,页导航与 describe 回显共用);UiPanel 重构(页签栏+四页容器,渲染机制逐位保留;对话页=会话状态摘要;人物/动作表情=阶段 3/4 占位;设置页占位;切页清焦点+滚动复位+键盘随焦点显隐;POC 验证控件删除);UiPanelInputBridge 僵尸手势复位(wasOpen 跳变+onAimPose 每帧兜底+onTrigger 已关整套复位);XrFilePickerProbe.kt(ACTION_OPEN_DOCUMENT,PANEL-PICKER 日志,URI 只记数量与 scheme 不读内容);MainActivity 装配+panel probe 子命令。PanelTabsTest 4 例;首日补测真机取证:探针发起可达+宿主存活,p95 初采样因佩戴门禁未取得 |
| 3 AI 设置表单 | `1280d3a7f` | SettingsFormState.kt(五字段草稿:provider 目录循环/model 当前商循环+CUSTOM 键盘透传/customBaseUrl 仅 CUSTOM 显示/apiKey 按商路由+切商重载/voice 拼存储引用循环;maskSecret 只示长度+尾 2 位,短串只报长度;toLogSummary 无明文;mergeInto 五字段覆盖其余逐位保留);UiPanelSettingsPage.kt(‹›循环按钮、三编辑框接内置键盘、Key 框 PasswordTransformationMethod、保存按钮占位禁用);describe() 对密码框只报字符数(Key 不进 panel state 回显)。SettingsFormStateTest 17 例 |
| 4 保存生效链接线 | `b147f74c8` | XrCompanionHost.apply 收口(busy 拒绝走状态机文案正本;pre-apply 快照现读 SP;contextRotated/newContextId 穿透);XrBrainHost.rebuildSession 签名收口+APPLIED 日志附轮换标记;设置页「保存并生效」实接+四态状态行(statusLine 正本:已保存/正在应用…/已生效/失败:<原因>,轮换附新上下文 id)+busy 禁用保存按钮+草稿定稿语义(APPLIED 后重载对齐落盘,FAILED 不重载保留提交稿=「重试=再按保存」)。XrApplyStatusTest 5→9 例 |
| 5 冒烟子命令收口 | `1cd85e521` | PanelSmokeCmd.kt(纯 JVM:page/form get/form set/save/status/probe/usage 解析正本,数字/中文双写法归一,五字段白名单,回显恒经 maskSecret/toLogSummary,Key 明文不进任何回显);XrCommands routePanel(10 子命令,open/close/toggle/place/state 走原面保持旧严格性,冒烟段原样大小写透传;XR-STATE 快照增 panel 行);UiPanel smoke 缝(与手指编辑同一条草稿数据路径,form set 不落 prefs);MainActivity 装配。PanelSmokeCmdTest 18 例;权限现状核对=本阶段零新增(RECORD_AUDIO+INTERNET 两项已集齐) |
| 6 收尾 | `4ef662fce` | 无代码(git diff 2 docs +13/-2):POC 报告 §2 系统键盘/文件选择器可达性拆行+§5 同步;计划 §7 阶段 2 进度注落档(含佩戴复验清单);全量门禁退出码 0(§3.1) |
| 评审修复 | `ee0736391` | 评审 10 条中六条收口(§4):保存失败全量还原(XrPreApplySnapshot 扩为 AI 配置+上下文身份,SelectContext.restoreIdentity 先于恢复重建回写,XrBrainHost.kt:842)、种键挪到 SelectContext 声明前 init 块(XrCompanionHost.kt:55-62)、会话级协程每会话 SupervisorJob 收口(摘要压缩/记忆提炼等会话级协程不随 close 死,重建步②/关闭/构造抛错路径整颗撤,XrBrainHost.kt:603-620)、面板重排 drawOnce 收口(UiPanel.kt:204/:338)、用法回显 echoSafe 脱敏(PanelSmokeCmd.kt:112)。SelectContextTest +2 例、PanelSmokeCmdTest +3 例;提交记录::avatar-companion 与 :xrapp testDebugUnitTest 及全仓 testDebugUnitTest 通过 |

分片纪律:每分片只跑编译+目标单测,全量门禁归脚本;提交均在门禁绿后落。

## 3. 验收矩阵

### 3.1 自动化门禁(施工期实测记录,本文不重跑)

| 层 | 结果 |
|---|---|
| 分片级单测 | XrApplyStatusTest 9/9(分片 1 建 5 例+分片 4 增至 9)、PanelTabsTest 4/4、SettingsFormStateTest 17/17、PanelSmokeCmdTest 18/18;评审修复另加 SelectContextTest 2 例(上下文身份还原语义)、PanelSmokeCmdTest 3 例(用法回显脱敏) |
| 全量门禁(分片 6) | `./gradlew :app:assembleDebug :xrapp:assembleDebug :app:testDebugUnitTest :xrapp:testDebugUnitTest :avatar-companion:testDebugUnitTest :avatar-orchestrator:testDebugUnitTest :corelib:testDebugUnitTest :avatar-xr:testDebugUnitTest :avatar-ai-adapter:test` 退出码 0;偏差::avatar-ai-adapter 是纯 JVM 模块无 testDebugUnitTest 任务,按计划 §8「以实际 Gradle task 是否存在为准」用 :test 替代;195/205 up-to-date(分片 6 无代码改动) |
| 评审修复(`ee0736391`) | 提交记录::avatar-companion 与 :xrapp 的 testDebugUnitTest 及全仓 testDebugUnitTest 通过 |

### 3.2 真机冒烟(2026-11-15,PICO 4 PA8110MGGC170339G,判定 overall=all-pass)

APK=xrapp-debug.apk(0.1.0-s0,versionCode 1,构建于 11-15 02:11,与评审修复提交 `ee0736391`(02:11:14)同窗;冒烟记录未标注源码线,分片 6 前次冒烟为 `1cd85e521` 线)。

| # | 步骤 | 判定 | 证据要点 |
|---|---|---|---|
| 1 | 安装并拉起(install -r → am start 一次) | ✅ | Streamed Install Success;BRAIN 装配日志 llm=true ttsReady=true;全会话控制走 XR_CMD 广播 |
| 2 | run-as 写 xr 包 prefs(6 把 Key) | ✅ | push-api-keys 脚本写入 demo_settings 并回读校验 6 个,输出全程掩码;独立复核 run-as cat 可见 6 个 ai_api_key_* 条目,无明文落日志/返回文本 |
| 3a | help/state/panel open/四页导航 | ✅ | help 命令表全;panel page 0-3 与中文页签均回显「已切到」;panel open 未佩戴回「尚无头部位姿,暂缓打开」——session 从未 FOCUSED(系统 com.pvr.seethrough.setting 在 am start 之前占前台与主会话,环境事实非缺陷) |
| 3b | 表单读写+保存+状态回显 | ✅ | form get 五字段,Key 恒遮罩(长度 35+尾 2 位);form set voice 写草稿(未落 prefs);panel save→gen=2 重建→prefs 落盘 ai_voice→panel status「apply 已生效」 |
| 3c | send_chat 一轮 LLM→TTS | ✅ | deepseek-flash ttfb=1000ms、cached=2176(前缀缓存命中);Edge-TTS 3 句 clip 3.12/1.70/4.01s 回合完成 interrupted=false;模型误发标签被协议过滤器拒绝不朗读 |
| 3d | force-stop 重启持久验证 | ✅ | 进程清零重启后同配置生效且 Key 仍在(遮罩回显),草稿载入一致;验收后 voice 还原为留空并 save 还原设备 |
| 4 | panel probe 文件选择器探针 | ✅(发起侧) | probe 发起无异常,PickActivity task 已建,但 PICO VDM「delay start activity in SeeThrough」延后启动未到前台;弹窗可见性与返回行为归佩戴态(needs-wearing,不算 fail) |
| 5 | 无人佩戴处置(keep-awake/prox) | ✅ | 看门狗全程在跑并触发 2 次唤醒;prox 事件近态;session 仍未 FOCUSED——相关项标 needs-wearing |
| 6 | logcat 泄漏审计(6 把 Key) | ✅ | 全程日志逐把 grep 全值/首 6 位/尾 4 位共 18 次全部 0 命中(SILICONFLOW/VOLCANO-ARK/VOLCANO-TTS/OPENROUTER/DEEPSEEK/BAILIAN);maskSecret 与错误路径脱敏在实测日志中成立 |

环境事实两条:①本机 adb 不对广播参数做 shell 转义,多词子命令必须内外双层引号 `--es cmd "'panel page 3'"`;②无人佩戴下系统 seethrough 设置页持续占前台,OpenXR 会话从未 FOCUSED。

### 3.3 佩戴态(needs-wearing,不判 fail)

设备未佩戴,渲染/交互层零触发(ASR asr(req/succ/fail)=0/0/0 全程未跑);KEYCODE_WAKEUP 唤醒窗口仅约 4 秒即被 shell 收回(分片 2 已证),无人值守通道无法代测,复验清单见 §5。

## 4. 新发现的平台坑(阶段 3 必读)

1. **本机 adb 不转义广播参数**:多词 XR_CMD 子命令被空格分词,必须内外双层引号 `--es cmd "'panel page 3'"`(对应 XrCommands.kt:33 起的防分词设计;实测踩到一次)。
2. **无人值守自动化在 PICO 上不可行**:KEYCODE_WAKEUP 后会话 IDLE→READY→SYNCHRONIZED→VISIBLE→FOCUSED 仅约 4 秒即被 shell VISIBLE→SYNCHRONIZED→STOPPING→IDLE 收回(与 xr-openxr-feasibility.md:447「已试尽 psensor props/亮屏/category intent/虚拟屏启动等远程手段」一致);且系统 com.pvr.seethrough.setting 在 am start 之前即占前台与主会话。佩戴态项必须人测。
3. **未 attach View 树的 visibility 翻转不触发重排**(POC §3-3「View.post 永不执行」同族坑,本阶段高危评审项):布局唯一入口 layoutTree 只在 onPanelSurface/open/Surface 尺寸不符时调用,visibility 翻转与文本变化的 requestLayout 在未 attach 树上静默失效,GONE 子树的 measure/layout 被整段跳过——面板开着切页签=新页从零边界画(空白页)、聚焦编辑框时键盘区域空白(键盘建树即 GONE 从未被布局,POC 时代键盘常驻所以无此坑)、CUSTOM 表单行与保存四态状态行不可见。修复=drawOnce 收口(UiPanel.kt:84 KDoc、:204/:338):每次重画前统一 measure/layout,小树亚毫秒成本换正确性。
4. **虚拟屏上系统 Activity「发起可达」≠「可达前台」**:ACTION_OPEN_DOCUMENT 从沉浸 Activity 发起成功、PickActivity task 建立,但 PICO VDM 以「delay start activity in SeeThrough」延后启动,前台始终是 seethrough 设置页——探针结论须拆「发起可达/返回生命周期/弹窗可见性」三段分别取证,不可合并成一行「可达」。
5. 工程坑一条:Kotlin `substringBefore` 第二参数是「缺分隔符时的返回值」而非分隔符缺省——裸子命令(如 `panel save`)被切成空串落 else 分支(PanelSmokeCmd 解析首跑抓出,已修+回归用例;冒烟命令解析改动必读)。

## 5. 佩戴验收清单(人工复验,操作步骤+判定标准)

与计划 §7 进度注同一清单;前次冒烟未佩戴,以下全部未验:

1. **面板打开与可读性**:佩戴后握把单独长按 600ms(或 `panel open`)打开面板——判定:双眼清晰、中文可读,1024×640 quad、密度钉 160dpi 的字号不因佩戴态变化;`panel place` 重新布置后同样可读。(前次冒烟:session 全程未 FOCUSED,open 走「尚无头部位姿」拒绝路径。)
2. **页签与手势不回归**:`panel page` 四页签+面板内点按页签栏切换、扳机点按按钮/编辑框、摇杆滚动设置页长内容、握把长按开合连续 5 次——判定:无卡死、无「重开首按被吞/幻影 UP」僵尸手势(分片 2 复位逻辑)、关闭后场景放置/走动/PTT 恢复原映射;键盘随焦点显隐不闪烁(drawOnce 重排修复后的首次真机验证;若闪烁按退路回退常驻)。
3. **APPLYING 内连按 save 的 busy 拒绝回显可见**:佩戴态手指快速连按「保存并生效」——判定:第二次按下的状态行出现「AI 配置保存被拒:正在应用上一次配置,稍后再试」,且不产生并发重建(gen 单调)。(adb 广播到达间隔大于链时长且主线程串行处理,三连发/并发三发均错过窗口;busy 闸语义由 XrApplyStatusTest JVM 锁定。)
4. **§8 性能采样最终档**:面板关(基线)与面板开+设置页操作两档各 ≥60s——判定:面板开 p95 帧时间增量 ≤ 基线 10% 且不推过刷新周期(xr_frame.cpp 帧统计、UI-PANEL 绘制耗时、AVATAR-FPS);p95 增量与跳帧如实记录,不以平均 FPS 宣称达标;与分片 2 初采样(被佩戴门禁阻塞,无数值)对照说明。
5. **文件选择器佩戴态弹窗可见性**:佩戴态 `panel probe`——判定:系统文件选择器在头显可见可操作、返回后宿主与 XR session 存活,补 PANEL-PICKER 返回行(resultCode/docs)。(发起可达+CANCELED 返回+宿主存活的未佩戴取证已归档:xr-ui-panel-poc.md §2 探针行。)
6. **系统 seethrough 设置页抢占前台是否为本次摆放状态特有**:正常佩戴启动环境对照——判定:正常佩戴下面板会话可达 FOCUSED,不与系统设置页争抢前台。

## 6. 遗留与阶段 3 衔接

### 遗留

**评审未修低危四条**(`ee0736391` 修六条;余四条评审核实属实、未改):

1. 音色循环清单按表单的 LLM 服务商拼引用(SettingsFormState.kt:121),手机正本按解析后 TTS 服务商出清单;ttsSameProvider=false(仅手机端可设)时 XR 循环出的音色在 TTS 解析处全部落回默认,数据格式(composeVoiceRef 完整引用)不破坏——阶段 3+ 若 XR 侧开放 ttsSameProvider 须先收敛清单来源。
2. XrAiPrefs.kt:13 类 KDoc「AI 配置键 XR 侧只读不写(头显无设置页)」已被本阶段证伪(XR 设置页经 apply→saveAiPrefs 全量写 AI 配置键),契约注释失真未更新,易误导后续按「XR 永不写」做的迁移/对拍判断。
3. rebuildSession 在 beginApply 认领(APPLYING)之后、try 之前的段(prefs 重取/recorder.cancel/fsm.abort/撤 Job)无异常兜底——try 仅包 handOver(XrBrainHost.kt:829),前段抛出会让状态机永久卡在 APPLYING(busy 拒绝一切后续保存直到重启);当前无 CoroutineExceptionHandler,实际表现为未捕获协程异常直接崩。
4. APPLYING 期间编辑框未禁用(UiPanelSettingsPage 仅禁保存按钮,:229-230):窗口内输入写旧草稿对象,APPLIED 到达时 reloadDraft+refresh 把编辑框内容吸附到已存配置,窗口内按键静默丢失。

**其余未验/未触发**:

- 失败臂(RESTORED_TO_PREVIOUS/FAILED_NO_SESSION)真机未触发:本机六商 Key 全配、CUSTOM 坏 baseUrl 构造不抛(HTTP 惰性,装配兜底走纯 TTS 会话);恢复语义由代码路径(XrBrainHost.kt:829-874 pre-apply 快照+restoreContextIdentity)与状态机 JVM 测试锁定,真机触发归佩戴清单后续。
- model 冒烟写入读回差异(set deepseek-chat 读回 deepseek-flash)经读码定性为设计行为:llmModel 存储原样,显示/解析走 resolveLlmModel 清单外落默认,与手机端下拉口径一致。
- 佩戴态全部未验项(§5 清单六条)。

### 阶段 3 衔接

- **用例宿主已就位**:XrCompanionHost 已装 CardBindings/SelectContext/UpdateAiSettings 并反向 attachCompanion;apply 恒走 rebuild(五字段均属需重建类),阶段 3 卡/书/上下文用例接入同一宿主,若引入热应用类配置再在 apply 分流。
- **上下文语义已验证**:种键 xr_default(XrCompanionHost.kt:55-62,声明序约束已载明 KDoc)+身份轮换语义(改 LLM 商/模型轮换 contextId,语音/Key 不轮换)已在保存链真机对拍(轮换/未轮换两形态+新 contextId 双可见);阶段 3 上下文选择/切卡清历史直接复用 SelectContext。
- **文件导入路径**:文件选择器发起可达已两轮实证(分片 2 首日+分片 6 复跑),卡/书导入按计划归阶段 3/5 落地,弹窗可见性佩戴复验(§5-5)先行。
- **UI 占位即接缝**:人物/动作表情两页为阶段 3/4 预留页容器,页签正本 UiPanelTabs(XR_CMD page 导航与 describe 回显共用);阶段 3 人物列表/事务式切换在该树上扩页,渲染机制(密度钉 160dpi/lockCanvas 先 CLEAR/drawOnce/变化驱动绘制)不变。
- **佩戴清单先行**:§5 六条(尤其 1/2 交互层)建议在阶段 3 手指交互类施工前复验闭环;按计划 §7,阶段 2-4 可在共享契约稳定后并行,会话重建类改动由同一负责人协调。
