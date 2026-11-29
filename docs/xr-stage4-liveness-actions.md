# XR 阶段 4 结题报告:拟人感、动作与表情

> 2026-11-29 完成。实施设计 [xr-app-feature-port-plan.md](xr-app-feature-port-plan.md)(§6.1 ①热应用类/§7 阶段 4 行),上游结题报告 [xr-stage3-characters-lorebooks-contexts.md](xr-stage3-characters-lorebooks-contexts.md)。本文是阶段 4(XR 宿主层四条缺环补全:拟人感七键持久化+热应用+会话重放+模型重载呼吸重挂、一次动作自然结束恢复、循环动作停止、手动表情通道与 AI 情绪事件观测;panel liveness/motion/expr 冒烟族+动作表情页/拟人感子页)的施工与验收结题记录:五个分片加一轮评审修复(13 条发现)。**与阶段 2/3 不同,本阶段全程零 commit**——全部改动以工作树形态收口(git status 实测 10 modified + 10 untracked,HEAD 仍在 `bab6aaac2`),提交时点归收片流程,已收片提交 `26266e7cd`(2026-11-29,代码一笔、本文档与计划进度注一笔)。自动化门禁全绿(**本文档落档当日全量实跑 `./gradlew :xrapp:testDebugUnitTest --rerun-tasks` → 301/0/0/0,21 类**,§3.1);真机冒烟最终轮 14 步:**12 pass / 1 fail(初装模型名显示,阶段 3 既有、非本阶段回归)/ 1 blocked(加载窗口闸经 XR_CMD 广播通道结构性不可达,闸语义由单测锁定)**(§3.2)。评审 13 条(6 medium + 7 low)修复 6 medium + 2 low,余 5 low 遗留(§5.1)。**冒烟跑在评审修复前的 APK 上(11-29 00:05 构建),修复后代码线未再上真机**——修复面行为由单测锁定,真机复验项单列(§6.2)。佩戴验收全部待人工(§6.1)。文中分片级门禁结果为施工期实测记录的转述,全量单测、崩溃/错误复扫与 Key 明文复扫为本文档落档当日实跑(命令与计数见 §3.1/§3.2),其余未跑/未验项逐处如实标注。

## 1. 结论

计划 §7 阶段 4 出口「呼吸/视线/眨眼、表情、一次动作和循环动作真实生效;对话和打断不抢占错误」:**代码与 JVM 层全部落地;真机可判半边全绿(冒烟步 1-7 证据在案),观感半边按惯例 needs-wearing 留人工**。四条已读码证实的缺环逐一收口:①拟人感——`UpdateLiveness(sp)` 与 avatar-companion MotionSettings 七键同键同默认零改写(XrCompanionHost.kt:124),面板/冒烟写路径收口 `XrLivenessLine.parseValue` 唯一解析/clamp 正本(XrLivenessLine.kt:139-155),活会话热应用不重建会话(XrCompanionHost.applyLiveness,XrCompanionHost.kt:724),会话(重)建重放(XrBrainHost.kt:394/1007),模型重载呼吸三连挂重挂(XrAvatarPipeline.kt:339-348);②一次动作——`loadVrmaAnimation`→`playVrmaAnimation(loop=false)`,自然结束由引擎 `handleOneShotCompletion` 淡入 idle 接管、宿主零恢复调用(XrMotionControl.kt:395-411,语义由 XrMotionControlTest 锁定),挥手入口同链 `playOneShotByAsset`(XrInteraction.WAVE_ANIM_ASSET),旧 `play_anim` 保持挂 idle 旧语义防双入口漂移;③循环停止——`stopVrmaAnimation(0.2f)` 淡出回待机,真机步 6 实证停后 `anim=无(未派发动作)` 无残留;④手动表情——`session.faceDriver.applyManualExpression/clearManualExpression` 唯一仲裁入口禁直写 setExpression(XrMotionControl.kt:42-56 KDoc),`EmotionChanged`/`ActionStarted`/`TagRejected`/`UnknownTag` 四事件观测分支补齐(XrBrainHost.kt:1384-1414)。收口面 = panel liveness/motion/expr 三族冒烟命令(11 成员白名单,PanelSmokeCmd.kt:140)+ UiPanelMotionPage/UiPanelPersonaPage 两页(手指路径与冒烟共用同一套命令对象与执行正本,零映射)。评审发现 13 条(6 medium+7 low),修复 6 medium+2 low(见 §2 评审修复行、§5.1 遗留清单);真机冒烟另登记一项既有显示缺陷(步 0 附,§5.3)。本阶段验收判定:「施工完成、自动化门禁绿(301/0/0/0)、真机冒烟 12/14(1 fail 既有缺陷 + 1 blocked 通道限制)、评审修复后真机未复验(§6.2)、佩戴验收待人工」。

## 2. 实现地图(分片与落点)

分片纪律沿用阶段 2/3:每分片只跑编译+目标单测,全量门禁归脚本;**唯一差异 = 本阶段按任务禁令全程零 commit**,下表「commit」列以工作树文件面代替。

| 分片 | 落点(工作树文件) | 要点 |
|---|---|---|
| s1-liveness-host | XrLivenessLine.kt(新,纯 JVM)/XrLivenessLineTest.kt(新)/XrCompanionHost.kt/XrBrainHost.kt/XrAvatarPipeline.kt | 七字段枚举 Field(主名+短名别名+大小写容错)+parseField/parseOnOff/parseValue 纯函数(开关 on/off/true/false/1/0;数值域 AMP 0~2/RATE 8~30/JITTER 0~0.25/IVL 1~8,**NaN/Infinity 等非有限值一律拒**)+FaceDriver 二次钳制域对拍常量(ivl 域 [1,8]⊆(0.5,12)、jitter 域 [0,0.25]⊆(0,1),测试锁兼容不变量)+APPLIED_ECHO「已生效(热应用,不重建会话)」+valuesLine/stateLine 文案正本;XrCompanionHost:`val liveness=UpdateLiveness(sp)`(同 demo_settings 实例,七键与 MotionSettings.kt:32-49 同键同默认)+applyLiveness(持久+热应用+LIVENESS 观测行,**§6.1①热应用类不认领状态机不设 busy 闸**)+describeLiveness;**阶段 3 遗留 #7 同批收口**:apply() 在 updateAiSettings.apply 前捕获 preVoice=bindings.forCard(cards.activeFile)?.voice,SAVED 失败臂与 rebuild 失败臂经 restoreCardVoiceOnFailure(XrCompanionHost.kt:307-311)还原激活卡绑定音色,preVoice=null 边界(CardBindings.update 字段级合并语义无法表达「清回未绑定」)如实写入该私有方法 KDoc;XrBrainHost:start()/adoptRebuiltSession 在 onSessionAvailable 同位补 `companionHost?.liveness?.applyTo(s)`(XrBrainHost.kt:394/1007),buildSession 增 actionCatalogProvider/describeMotionFace 两缝,describeState 增 liveness 行(:1466-1467)与 motion 行(:1470);XrAvatarPipeline 增 breathSettings/idleAssetProvider 两带默认值构造参数(默认 null=逐位旧行为),装配收尾呼吸三连挂/待机按持久值重挂(:339-348),两 provider 主线程闭包 KDoc 载明。 |
| s2-smoke-cmds | XrPanelPersonaCmd.kt(新,纯 JVM)/PanelSmokeCmd.kt/XrPanelPersonaCmdTest.kt(新)/PanelSmokeCmdTest.kt | XR_CMD 冒烟命令面三族(liveness/motion/expr)解析与回显正本,对齐 XrPanelLoreCmd 纪律:三族唯一入口 parse(family,rest),liveness 字段白名单直引 XrLivenessLine 正本(值原样透传执行侧解析,不预判 clamp);motion 族 list/play/loop/stop/idle/state(`idle null` 清待机写法=lore global null 同款剥引号+大小写不敏感);expr 族 list/set/clear(权重缺省 1.0、clamp 0~1、**非有限数拒绝臂**:XrPanelPersonaCmd.kt:280-284);motionListRow/exprListRow 行文本正本(motion 行 id 不截断,按 id 定位目标);KDoc 载明旧 play_anim 保持旧语义、expr 走 applyManualExpression 唯一仲裁入口禁直写 setExpression、加载窗口内拒收不落「接受但不生效」假象;PanelSmokeCmd SUBS 增三族(11 成员,PanelSmokeCmd.kt:140)+PANEL_SUBS_TEXT 16 段+USAGE 尾串 XrPanelPersonaCmd.USAGE;XrCommands 未触碰(PANEL_SMOKE_SUBS 直引用、help 引 PANEL_SUBS_TEXT 自动跟随)。 |
| s3-motion-executor | XrMotionControl.kt(新,465 行,纯 JVM 零 android import)/XrMotionControlTest.kt(新) | 动作/表情执行正本,全部依赖 lambda 注入:playOneShot/playLoop=闸→mount→id 解析(精确全路径>精确文件名去 .vrma>文件名唯一前缀,resolveId,XrMotionControl.kt:433-443)→exists→loadVrmaAnimation→playVrmaAnimation(loop=false/true),成功恰两次引擎调用且宿主零恢复调用;playOneShotByAsset=同一私有链跳过解析(S5 挥手入口);stop=stopVrmaAnimation(0.2f);setIdle(id)=引擎 setVrmaIdleAnimation 成功才 saveIdle(带 animations/ 前缀 XR 口径,与手机不带前缀口径差异 KDoc 声明)、setIdle(null)=清持久键+重挂默认待机不落 rest pose;setExpression=闸→会话就绪闸→非有限权重兜底拒(:223-227)→faceApply→双观测行(EXPR: manual+EMOTION: manual,引擎手动链不 emit 事件的宿主补位),clear=闸→faceClear;expressions()=双来源徽标(faceEmotions 缝接线时)/合并缝降级;describe()=「motion: anim=…(最近派发/未佩戴) idle=…(持久\|默认) one-shot 进行中未知(引擎无查询缝,佩戴判定)」;buildCatalog=sanitizeActionTag 本地正本与 app LlmActionCatalog.kt:19-23 同规则(&→and 先于符号折叠,纯中文转空跳过,tag 去重,分类=一级子文件夹),不 import :app;两族统一前置闸 busyGate 非零=全族零引擎调用零 prefs 写,固定拒绝回显 GATE_MOTION_ECHO/GATE_EXPR_ECHO(:510/513)。 |
| s4-panel-pages | XrStatusOwner.kt(新,纯 JVM)/XrStatusOwnerTest.kt(新)/UiPanelMotionPage.kt(新)/UiPanelPersonaPage.kt(新)/UiPanel.kt/UiPanelSettingsPage.kt | XrStatusOwner:settingsStatusLine(status,charTxInFlight) 唯一正本——**阶段 3 遗留 #8 收口**:人物事务在途恒 null(AI 四态行不渗设置页),不在途=statusLine() 原文,ctx 操作渗漏残留(状态机无 owner 字段)如实声明不扩;UiPanelMotionPage(对齐 UiPanelLorebookPage 形态):动作行列表(每行 播一次\|循环\|设待机 三按钮,clickWhenDetached UP 直调)+顶部停止+引擎状态行(正本=XrMotionControl.describe,与 `panel motion state` 同源)+表情词表行(每行 Set w=1.0)+清除+当前表情回显;UiPanelPersonaPage:呼吸/视线/眨眼三开关(现读现翻转+立即持久热应用)+幅度/频率/抖动/间隔四滑杆(SeekBar,拖动中回显随动、仅 onStopTrackingTouch 提交,步长 0.05/0.5/0.01/0.1)+七值回显行(valuesLine 正本)+瞬时状态行(APPLIED_ECHO 正本)——不走共享 XrApplyStatusMachine、七值快照类型=MotionSettings 正本本体、全部写路径收口 XrLivenessLine.parseValue;UiPanel:MOTION/PERSONA 占位替换为两页装配+构造器尾部六个带默认值缝参数(默认空实现=未接线语义)+open()/switchTab(MOTION)/switchSettingsSub(PERSONA) 进页刷新+onMotionOpCompleted/onPersonaOpCompleted+onApplyStatus 转发设置页时附带 charTxInFlight(UiPanel.kt:715/755)。 |
| s5-assembly-assets | MainActivity.kt/XrInteraction.kt/xrapp/build.gradle.kts | 装配收口:XrMotionControl 按最终签名装配(exists/listAnimations 带 animations/ 前缀统一口径/mount/faceApply/faceClear/faceList/faceEmotions 四缝接 FaceDriver.applyManualExpression 等/busyGate=modelSwitchBusy/defaultIdleAsset=IDLE_ASSET/loadIdle/saveIdle);**构造点先于 brain.start()**(actionCatalogProvider 在 buildSession 主线程同步取值,晚装配=首个会话空目录;面板缝仍在 setupUiPanel 同期传入,KDoc 载明);brain.actionCatalogProvider={motion.buildCatalog(listVrmaAssets())}(:224)、brain.describeMotionFace={motion.describe().removePrefix("motion: ")}(:228,S4 行首前缀与 S3 正本前缀的拼合点)、brain.onSessionReplaced 接线(:217-219);onWaveGreet 改 motion.playOneShotByAsset(WAVE_ANIM_ASSET)(:254,旧 setIdleAnimationFromAssets 永久顶掉待机缺陷消除);panelSmokeControl 增三族分派(:868-881,personaLiveness/personaMotion/personaExpr :898/936/964,完成即刷 onPersonaOpCompleted/onMotionOpCompleted);armModelPipeline 补传 breathSettings/idleAssetProvider(评审修复后按 idleOn 收口,MainActivity.kt:575-585);assembleScene 初始待机改 persisted?:IDLE_ASSET+呼吸初挂;XrInteraction.kt 文案四处改 one-shot 表述(git diff 实证零逻辑改动);build.gradle.kts copyXrAvatar animations 段追加四文件(共 7 件,≈0.77MB,逐文件字节实测,授权沿用声明)。 |
| 评审修复(6 处置,与分片同在工作树,零 commit) | 见左列各文件 | ①expr set 非有限权重拒绝:parseExprSet 臂(XrPanelPersonaCmd.kt:280-284)+执行正本兜底臂(XrMotionControl.kt:223-227,防非面板入口 NaN 直通 FaceDriver/EmotionBlender HOLD_NO_RESET);②删六个零生产调用且与活体分叉的死缝(resolveId+MotionIdMatch/motionStateLine/acceptEcho/busyGateEcho/exprNameNotFoundEcho),motionIdNotFoundEcho/motionIdAmbiguousEcho 改为活执行体真消费(XrMotionControl.unknownIdEcho :455-465),相关 KDoc 订正(XrPanelPersonaCmd.kt:65-70/319-322、UiPanelMotionPage.kt:14-16/35-39);③三族错误回显收口 echoSafe:XrLivenessLine.parseValue 三条 Fail reason(kt:143/148/151)、XrMotionControl.setExpression 回显+EMOTION: 观测行名字(kt:242-244)、unknownIdEcho 经 S2 脱敏构造;④armModelPipeline 两 provider 按 idleOn 收口(MainActivity.kt:575-585,breathSettingsSeam/idleAssetSeam 在 idle=0 诊断旋钮下置 null,pipeline 回落构造参数 breathEnabled=false/idleAsset=null)——idle=0 后任一次 load_model 不再复开呼吸/复挂持久待机;⑤expr 族会话就绪拒绝臂:faceApply/faceClear 闭包改返回 Boolean=会话就绪事实(MainActivity.kt:175-197,faceDriver 空或 applyStatus busy→false),setExpression/clear 收 false 如实拒绝(XrMotionControl.kt:229-237/255-259)零簿记零 EMOTION 行;⑥手动表情跨会话重建清簿记:XrMotionControl.onSessionReplaced(kt:275-282,有簿记补观测行,不重放——手动 hold 是 FaceDriver 会话态,重放会与新会话 AI 情绪仲裁时序纠缠)+XrBrainHost.onSessionReplaced 缝(kt:197,三触发点=adoptRebuiltSession 末尾 :1010/重建双失败 :970/close :1350)+MainActivity 接线(:217-219,在页即刷)。 |

## 3. 验收矩阵

### 3.1 自动化门禁

| 层 | 结果 |
|---|---|
| 分片 s1(转述施工期实测) | `./gradlew :xrapp:compileDebugKotlin :xrapp:compileDebugUnitTestKotlin :xrapp:testDebugUnitTest --tests "com.neethu.aiavatar_xr.XrLivenessLineTest"` → BUILD SUCCESSFUL,XrLivenessLineTest 14 例全绿(评审修复后增至 15) |
| 分片 s2(同上) | compile 双任务 BUILD SUCCESSFUL;PanelSmokeCmdTest 27/0(含新增 3 测:三族委托/SUBS+USAGE 覆盖/echoSafe 长文件名)、XrPanelPersonaCmdTest 18/0(评审修复后删死 resolver 断言+增非有限权重用例=17) |
| 分片 s3(同上) | `:xrapp:compileDebugUnitTestKotlin` BUILD SUCCESSFUL;XrMotionControlTest 32/0(评审修复后增至 38) |
| 分片 s4(同上) | compile 双任务 BUILD SUCCESSFUL;XrStatusOwnerTest 6/0 |
| 分片 s5(同上) | `./gradlew :xrapp:compileDebugKotlin :xrapp:assembleDebug` → BUILD SUCCESSFUL,产物 assets/animations 7 件+vrms 2 件(unzip -l 留档;本会话复验同口径:animations 7+vrms 2 在包) |
| 评审修复 | 六处置各自跑目标测试类: XrPanelPersonaCmdTest 17/0+XrMotionControlTest 38/0+XrLivenessLineTest 15/0(--rerun-tasks)+compileDebugKotlin 绿(转述) |
| **全量(落档当日实跑,2026-11-29)** | `./gradlew :xrapp:testDebugUnitTest --rerun-tasks` → **BUILD SUCCESSFUL exit=0**;逐类 XML 聚合:**301 tests / 0 failures / 0 errors / 0 skipped,21 类**(PanelSmokeCmdTest 27、PanelTabsTest 4、SettingsFormStateTest 18、SettingsSubTabTest 4、SubtitleTranscriptTest 14、UiPanelMathTest 10、XrAiPrefsCompatTest 9、XrAnchorBookTest 12、XrApplyStatusTest 12、XrCharacterTxTest 17、XrContextRowsTest 7、XrFreeDialogFsmTest 13、XrImportInboxTest 14、XrLivenessLineTest 15、XrModelSwitcherTest 12、XrMotionControlTest 38、XrPanelCharCmdTest 17、XrPanelCtxCmdTest 11、XrPanelLoreCmdTest 24、XrPanelPersonaCmdTest 17、XrStatusOwnerTest 6)。对阶段 3 收片 221/17 类的增量:新类 4 个(+76)+PanelSmokeCmdTest +3+SettingsFormStateTest +1(该 +1 为阶段 3 结题后 `bab6aaac2`「XR 火山引擎添加更多音色」带入的基线增量,git show 实证其触碰 SettingsFormStateTest,非本阶段改动) |
| 计划 §8 其余模块门禁(:app/:corelib/:avatar-companion/:avatar-orchestrator 等) | 未在本阶段实跑——五个分片均未触碰 xrapp 之外的业务源码(XrMotionControl KDoc 明证:KEY_IDLE_ANIMATION 本地常量声明不 import :app),如实标注,不代跑不宣称 |
| 施工期并行分片编译竞争(如实注记) | 各分片门禁首跑曾多次被并行分片在途编辑阻塞(S1 记 18 连红、S2 记三次、S3 记 29-32 错、S4 记 3 次,错误全部位于他人文件,涉 MainActivity/UiPanel*/XrMotionControl 中途态/XrPanelPersonaCmdTest 中间态),各片轮询至并行收敛后各自全绿;属并行执行现象,终态以落档当日全量 301/0/0/0 为准 |

### 3.2 真机冒烟(最终轮,2026-11-28 夜~29 凌晨,设备 PA8110MGGC170339G)

**判定:12 pass / 1 fail / 1 blocked(共 14 步)。** APK=xrapp-debug.apk(11-29 00:05,68,028,215B,评审修复前代码线;修复后重建 APK 67,238,158B@01:25 未再上真机)。全程 logcat 留档 out/xr-s4/stage4-live-logcat.txt(本会话 wc -c 实测 27,038,955B;证据行时间戳与素材记录逐位一致,本会话抽查 8 行命中,含 00:19:11.024 one-shot 派发、00:22:27.678 EXPR: manual、00:24:43.034 已装载 4705834820915235427、00:30:35.967 MOTION-ACT tag=greet)。命令通道=out/xr-s4/xrcmd.sh(内外双层引号,阶段 3 §8.3 坑 3 第三次复发的规避写法)。

| # | 步骤 | 判定 | 证据要点 |
|---|---|---|---|
| 0 | 前置(构建/安装/授权/看门狗/录制/孵化) | pass | assembleDebug exit 0;install -r Success(保数据);pm grant RECORD_AUDIO;WAKEUP 后 Awake;am start -W COLD pid 6786;am stack list topActivity=.MainActivity(无阶段 3 §8.3 坑 1 幽灵任务);keep-awake.sh 看门狗常开;就绪标记齐(COMPANION/BRAIN 装配完成+llm/ttsKey=true+loadAvatar OK+idlePlaying=true+开场白 TTS 三句) |
| 0 附 | 步 0 附带缺陷(初装模型名显示) | **fail** | 初装后 XR-STATE avatar 行恒「model=无(兜底加载失败,透传态)」而实际 loadAvatar OK:初装路径 assembleScene(MainActivity.kt:370-411)不经 pipeline,pipeline.currentAsset 仅切换/恢复臂赋值,无初装回填缝;阶段 3 录制同文案 3 处=**既有显示缺陷非本阶段回归**;load_model 切换一次后显示恢复正确。修复建议=assembleScene 收口回填或改 describeCurrentModel 空态文案(§5.3) |
| 1 | 呼吸开关+实时调整(热应用无重建) | pass | `panel liveness set breath off/on` 各带双标记(XR_CMD「已生效(热应用,不重建会话)」+LIVENESS「已应用…」);breathRate 24→rate=24.0、breathAmp 0.3→amp=0.30 即时生效且 XR-STATE liveness 行同步;全程 grep「重建」仅命中「不重建会话」文案本身,XR-STATE apply: phase=IDLE gen=0 不变(§6.1①热应用实证)。胸肩起伏可视=佩戴 |
| 2 | 视线/眨眼开关 | pass | 五发全过(saccade off/on、blink off/on、blinkIvl 1.5);XR 相机注视覆盖结论=三项全支持(UiPanelPersonaPage.kt:50-52 GazeMode.CAMERA 基准=XR 头部位姿=「看向用户」语义天然成立);注视锁定无微动/眨眼变化=佩戴 |
| 3 | 重启恢复(七值持久) | pass | force-stop→COLD 重启后逐字段 get 回显与关前逐位一致(breath=on/amp=0.30/rate=24.0/saccade=on/jitter=0.080/blink=on/ivl=1.5);XR-STATE 行同;启动段无 LIVENESS 报错 |
| 4 | 一次动作播放完成自然恢复 | pass | `panel motion play "Being Thankful While Standing"`→MOTION: one-shot(非循环,引擎播完自动淡入待机;宿主不补恢复)+Loaded VRMA 3.0s;3.0s+0.25s 淡入后 STATUS idlePlaying=true 持续;宿主日志零恢复调用=引擎 handleOneShotCompletion 接管(VrmaAnimationEngine.kt:564);回待机无 A-pose 停格=佩戴 |
| 5 | 对话不抢占错误(播放中对话) | pass | one-shot 播放中 send_chat 正常回合(EMOTION cue/TTS/回合完成),动作播完回待机;samba 循环中 send_chat 回合正常,随后 motion stop 仍可停;全程 MOTION-ERR/TagRejected/RESOURCE_LOAD_FAILED/SIGABRT/FATAL=0 命中。共享引擎槽语义如实:interrupt 停手势槽与手机同,本轮语音打断未触发,打断观感=佩戴 |
| 6 | 循环动作可停 | pass | motion loop→MOTION: loop(循环,stop 或换片才停);stop→MOTION: stop(0.2s 淡出回待机/rest);停后 state→anim=无(未派发动作)无残留 |
| 7 | 手动表情优先级全链 | pass | expr set happy→双行 EXPR: manual+EMOTION: manual;等 12s 无归零(HOLD_NO_RESET);speak 无 <emo:> 句不被覆盖;send_chat→EMOTION: ai cue=happy w=0.80(句子开播时刻应用)覆盖手动;expr set sad→expr clear→EXPR: clear(缓动回中性) |
| 8 | 待机持久化+模型重载存续+清待机+重启 | pass | motion idle Greeting→持久化回显;load_model 4705834820915235427 装载 4.4s,装载后 idle=Greeting(持久)+rate=24.0 存续(breathSettings/idleAssetProvider 重挂实证);回切 HatsuneMikuNT 亦成;idle null→回默认 Neutral Idle 非 rest pose;两次 force-stop 重启存续/清键均正确 |
| 8 闸 | 步 8 窗口闸(motion/expr 两族同拒) | **blocked** | 三次尝试共 16 发 motion/expr 全部零落窗:根因=logcat「loadAvatarFromAssetsAsync: 主线程排队加载…(Filament 线程契约禁背景 GL)」——GL 加载段经主线程排队执行(fff630d0e),XR_CMD 广播 onReceive 同主线程,**结构上恒排到加载段+完成回调之后,广播通道无法落窗**;闸代码路径与拒绝文案存在(XrMotionControl.kt:510/513 GATE_*_ECHO),语义由 XrMotionControlTest/XrPanelPersonaCmdTest 全绿锁定(本窗口闸语义佐证当轮实跑);补验路径=佩戴态面板手指路径(窗口内点按动作/表情页按钮)或佩戴挥手。**通道结构性限制非闸缺陷**(§4-1) |
| 9 | LLM 对话动作观察(目录注入+挥手) | pass | panel motion list→共 7 个全列(XR 打包全集);send_chat「跟我打个招呼吧」→MOTION-ACT: tag=greet label=Greeting While Standing(00:30:35.967,模型实际调用注入目录)+回合完成,播完回待机;TagRejected/UNKNOWN_NAME 零命中 |
| 10 | Key 明文终扫+全程崩溃/错误扫 | pass | 素材终扫:七把 Key(SILICONFLOW/VOLCANO_TTS/VOLCANO_ARK/OPENROUTER/GITHUB_TOKEN/DEEPSEEK_OFFICIAL/ALIYUNBAILIAN)逐把 grep -F 全 0 命中+sk-/ark- 形态兜底 0/0;**本会话独立复扫同口径:plaintext_hits=[]、sk=0、ark=0(比对只在本地 shell 内进行,键值未写入设备或本报告)**;FATAL EXCEPTION/SIGABRT/SIGSEGV/AndroidRuntime=0(本会话复扫) |
| 11 | 收口登记(需求佩戴清单+门禁口径) | pass | 出口判据真机可判半边全绿(步 1-7);未 commit(工作树保持原状);佩戴项按阶段 2/3 口径登记 needs-wearing 不判 fail(§6.1);评审修复后未复验真机项单列(§6.2) |

### 3.3 四条缺环的落地与验证对照

| 缺环(任务目标) | 落地 | 验证 |
|---|---|---|
| ① 拟人感:motion_* 七键持久化+UpdateLiveness 热应用+会话重放+模型重载呼吸重挂 | 七键同键同默认零改写(XrCompanionHost.kt:118-124);写路径唯一收口 XrLivenessLine.parseValue(解析+clamp+非有限值拒绝);applyLiveness=持久+applyTo(brain.session) 热应用(XrCompanionHost.kt:724,不认领状态机);start()/adoptRebuiltSession 重放(XrBrainHost.kt:394/1007);pipeline breathSettings 三连挂重挂(XrAvatarPipeline.kt:339-348) | JVM:XrLivenessLineTest 15 例(白名单/clamp/非有限值/FaceDriver 域子集不变量/文案正本)。真机:步 1(热应用双标记+apply: gen=0 不变)/步 2(开关五发)/步 3(重启七值逐位恢复)/步 8(重载存续)全过 |
| ② 一次动作:loadVrmaAnimation+playVrmaAnimation(loop=false),自然结束由引擎接管(替代 applyPlayAnim 只挂 idle 循环) | XrMotionControl.playOneShot/dispatchPlay(恰两次引擎调用,宿主零恢复调用,XrMotionControl.kt:395-411);挥手 playOneShotByAsset(旧 setIdleAnimationFromAssets 永久顶掉待机缺陷消除);旧 play_anim 保持旧语义防双入口漂移(XrPanelPersonaCmd.kt:47-49 KDoc) | JVM:XrMotionControlTest 锁「成功恰两次引擎调用+宿主零恢复」。真机:步 4(one-shot 派发→3.25s 后 idlePlaying=true+零恢复日志)/步 9(MOTION-ACT tag=greet)全过 |
| ③ 循环停止:XR 补 stopVrmaAnimation 调用面 | XrMotionControl.stop()=stopVrmaAnimation(0.2f) 淡出回待机/rest(lastDispatched 清空);panel motion stop + 动作页停止按钮同链 | JVM:单测锁定。真机:步 5/步 6(循环中可停,停后 anim=无 无残留)全过 |
| ④ 手动表情:faceDriver.applyManualExpression 通道零调用+EmotionChanged 无观测 | set/clear 全经 faceApply/faceClear 闭包走 applyManualExpression/clearManualExpression(EmotionBlender HOLD_NO_RESET),禁直写 controller.setExpression;引擎手动链不 emit 事件由宿主补双观测行;onEvent 四分支 EmotionChanged/ActionStarted/TagRejected/UnknownTag(XrBrainHost.kt:1384-1414);评审修复后另配会话就绪拒绝臂+重建清簿记(§2 修复⑤⑥) | JVM:XrMotionControlTest(就绪拒绝/非有限权重/onSessionReplaced 清簿记)。真机:步 7(手动 HOLD 不归零/不被无标签句覆盖/被 AI cue 按时点覆盖/clear 回中性)/步 9(EMOTION: ai cue)全过;重建清簿记真机未触发(§6.2) |

## 4. 新发现的平台坑(阶段 5 必读)

1. **XR_CMD 广播通道结构性无法落入加载窗口**:GL 加载段经主线程 Handler 排队执行(fff630d0e 修订,Filament 1.68.3 线程契约禁背景 GL),而 XR_CMD 广播 onReceive 同在主线程——窗口内发出的命令恒排到加载段+完成回调之后(步 8 闸三轮 16 发零落窗实证)。**教训:窗口类闸的「真机可判通道」必须在设计期选一个不受主线程排队影响的通道**(面板手指路径/手势),否则闸只能靠单测锁定语义,真机半边永远 blocked。
2. **加载窗口内 expr 的「接受但不生效」机理比 motion 深一层**:faceApply 落 FaceDriver 会话态不触 mount,但 morph 写出经桥被窗口闸吞(XrBrainHost setExpression 窗口内直接 return)而 FaceDriver sent 簿记照记(FaceDriver.kt:396-409),关窗后 dedup 抑制重写=手动表情静默丢失——expr 族因此与 motion 同闸(XrMotionControl.kt:32-40 KDoc),不能因「不触 GL」就放行。
3. **NaN/Infinity 字面量穿透链**:Float.parseFloat 认得 NaN/+NaN/-NaN/Infinity,而 Float.coerceIn 对 NaN 两向比较皆 false 原样返回——一条「解析层以为 clamp 了」的通道可以把 NaN 从面板直通 EmotionBlender HOLD_NO_RESET 逐帧写 NaN 永久毁掉该 morph 通道(评审 medium 实证,jshell+读码)。XrLivenessLine.parseValue 有拒绝臂,同族新数值路径必须复刻同款(本阶段 expr set 漏过一次,已修);执行正本入口再加兜底臂防非面板入口。
4. **echoSafe 脱敏必须在「错误回显构造点」收口,不能只覆盖 Usage 路径**:三族执行侧回显若不经 echoSafe 构造正本,用户粘贴 token 原样落 logcat(评审 medium #7);Usage 路径脱敏不等于执行失败臂脱敏——「错误回显沿用 echoSafe」的契约要在每个回显构造点逐个核对,或让执行体消费同一个脱敏构造正本(修复②③的收口方式)。
5. **诊断旋钮要按启动口径收口所有装配期 provider**:armModelPipeline 的 breathSettings/idleAssetProvider 若不看 idle=0,任一次 load_model 会复开呼吸/复挂持久待机,无声推翻 assembleScene 的 if (idleOn) 收口(评审 medium #8)——同一条旋钮语义要在「初始装配」与「重载装配」两条路径逐处核对。
6. **会话态与宿主簿记的寿命不同**:手动表情 hold 是 FaceDriver 会话态(HOLD_NO_RESET 随会话实例销毁),宿主簿记不随清则页面复显过期口径——凡「宿主侧簿记某会话态」的设计都要配会话替换通知缝(本阶段落 onSessionReplaced,评审 medium #12)。
7. **adb 引号坑第三次复发**:单层引号经 adb shell 转发被剥,intent 落成残缺命令静默未达(步 1 前两发);规避写法照旧=内外双层引号(out/xr-s4/xrcmd.sh),冒烟脚本必须固化该写法。
8. **渲染层缓存呼吸参数跨模型重载保留,但别据此「简化」**:SoulLinkRenderer.kt:264-267 缓存 breathEnabled/AmplitudeScale/RateBpm(声明即「the setting survives model switches」),每次 loadModelBytes 按缓存值重放(SoulLinkRenderer.kt:2147-2158)——pipeline 三连挂的真实必要性不是「防打回引擎默认」(那是 XrAvatarPipeline.kt:73-81 KDoc 的错误立论,§5.1-①),而是**把 prefs 现值对齐为正本**:加载窗口内 panel 改值被桥闸吞、渲染层缓存停留窗口前旧值,窗口后靠重挂拉平。据此删幅度/频率重挂会破坏窗口内改值的对齐。

## 5. 已知边界与延后

### 5.1 评审遗留(5 条 low 未修,如实登记)

1. **XrAvatarPipeline.kt:73-81 breathSettings KDoc 立论与引擎实际行为矛盾**(评审 low):KDoc 称「loadModelBytes 清 breathEngine,只挂单开关会把幅度/频率打回引擎默认」,而 SoulLinkRenderer 渲染层缓存并按缓存重放(§4-8)——三连挂行为无害且确有必要,但文档前提错误会误导后续维护(如据此简化掉幅度/频率重挂反而破坏 prefs 对齐);KDoc 未订正。
2. **切换失败恢复臂不重挂 gait/idle,失败恢复后人物落 rest pose**(评审 low,分片 2 既有行为早于阶段 4,非本片引入):RECOVER_PREV 臂关窗只还原 sink,而失败目标模型的 loadModelBytes 前段已清 idleSource/activeGait(SoulLinkRenderer.kt:1992-2003),breath 因渲染层缓存幸存——「load_model 失败→恢复臂成功」后待机不播、walkToStage NO_GAIT,直到下次切换或重启;同缝顺手可修(恢复臂复用 idlePath/setWalkGait 三行)。
3. **XrCommands.kt:31 文件头命令表 panel 行漏 liveness/motion/expr 三族**(评审 low):功能面无害(help 实打与路由自动跟随),纯人工摘要滞后,与 16 子命令白名单不一致。
4. **持久待机回落分支两条观测行互相矛盾**(评审 low):MainActivity.kt:438-441 先 Log.w「挂载失败…回落默认」再无条件 Log.i「持久待机生效」——按日志判定会被误导;若默认 IDLE_ASSET 也挂载失败则此后无任何如实记录。
5. **liveness get 单字段读回格式正本被复制而非消费**(评审 low):MainActivity.livenessFieldValue(:919)逐字段复制 XrLivenessLine.valuesLine 格式,靠 KDoc「逐字段同款」文档锚定,无测试无编译期联动——S1 改格式时复制体静默漂移;修复方向=XrLivenessLine 补单字段读回正本并让此处消费。

### 5.2 主动延后与 JVM 不可达面(非缺陷,口径声明)

- **Android 依赖面 JVM 不可达由真机冒烟承担**(分片任务已点名):XrCompanionHost.applyLiveness/#7 失败臂、XrBrainHost 三处接线(重放/缝/onEvent/describeState)、XrAvatarPipeline 两 provider 运行时语义、S5 全部装配缝——代码路径+真机冒烟步 1-9 覆盖,未单独断言处如实归 §6.2。
- **UI 页面手感全归佩戴**(§6.1):两新页为 Android View 构建面,页面手感/动作行刷新/滑杆 StopTracking 提交/瞬时状态行显隐/clickWhenDetached 点击,JVM 不可测。
- **#7 失败臂已知边界**:保存前本无绑定(preVoice=null)时 CardBindings.update 字段级合并语义(null=保留)无法表达「清回未绑定」,失败臂只覆盖「已有绑定音色被静默覆盖」主害;与手机正本同语义,不扩 CardBindings API(XrCompanionHost.kt:301-306 KDoc 载明)。
- **looping 徽标恒 false**:引擎无循环查询缝、XrMotionControl 簿记无可读循环在播态,motionListRow 的 looping 参数已就位待引擎查询缝补后回填;describe 的「one-shot 进行中未知(引擎无查询缝,佩戴判定)」同口径如实。
- **ai_idle_animation 值口径两端差异**:XR 存带 animations/ 前缀路径,手机存不带前缀 relativePath(XrMotionControl.kt:58-65 KDoc)——两端 sandbox 独立且阶段 4 无导入导出,不构成行为冲突;**阶段 5 导入导出若涉该键须按端内口径转换**。
- **面板动作页无「清待机」按钮**:`motion idle null` 清待机属冒烟面语义,ask 仅要求每行三按钮+顶部停止,页面未加第四按钮(需要时补)。
- **UnknownTag 观测前缀 TAG-UNKNOWN 为分片定夺**:共享契约只点名 TAG-REJECT,UnknownTag 按「warn 行,词表外可见」落 Log.w+events 环缓冲(模型自造名字是常态,不构成失败信号;冒烟等价判定只认 RESOURCE_LOAD_FAILED)。
- **数值格式化用 String.format 默认 locale**(与仓内既有 XR-STATE 行同款约定):非点号小数符 locale 设备上「amp=1.00」类正本会变体为逗号形,冒烟 grep 对拍需注意。
- **装配点偏离注**:ask 字面「setupUiPanel 同期装配」与 actionCatalogProvider 时序冲突(buildSession 主线程同步取值,brain.start() 在 setupUiPanel 之前)——XrMotionControl 构造提前到 brain.start() 前,面板缝仍在 setupUiPanel 同期传入,KDoc 载明防首个会话空目录。
- **闸回显常量未脱敏改造**:GATE_MOTION_ECHO/GATE_EXPR_ECHO 为无用户 token 的常量正本,不构成泄漏,未改文本防破真机冒烟已验证形态。
- **S3 faceEmotions 增补缝**(任务 deps 清单外):「双来源徽标」在 faceList 单缝下不可实现,增补后 S5 已接线 faceDriver.knownEmotionNames,未接线时徽标降级为「合并缝」并如实声明。

### 5.3 既有缺陷与阶段 2/3 遗留现状

- **初装模型名显示缺陷**(步 0 附 fail):初装路径不回填 pipeline.currentAsset,XR-STATE model 行误显示「兜底加载失败,透传态」——阶段 3 已有、非本阶段回归;纯显示缺陷,不影响装载/动作/切换;修复建议=assembleScene 收口回填或改 describeCurrentModel 空态文案。
- **阶段 3 遗留 #7(保存失败臂不还原卡绑定音色)**:**已闭环**——本阶段 s1 restoreCardVoiceOnFailure 收口(带 preVoice=null 边界声明,§5.2)。
- **阶段 3 遗留 #8(人物事务借共享状态机时四态渗漏)**:**半闭环**——XrStatusOwner 收口人物事务一族(charTxInFlight),但 ctx 操作(上下文切换/新建/删除)认领期间的渗漏残留仍在:状态机无 owner 字段无法判别在途态归属,扩 owner 字段归后续(缺陷范围与收口前相同不劣化)。
- 阶段 2 遗留 ①③④与阶段 3 其余 low(#2 同卡激活边界等)未触碰,原样遗留;#2 在动作表情页未复用 activate 链,未构成新风险。

## 6. 复验清单

### 6.1 佩戴验收清单(人工复验,needs-wearing 不判 fail)

阶段 2 §5 六条与阶段 3 §5 五条佩戴复验仍全部未验,叠加本阶段新增(冒烟步 11 登记):

1. **拟人感可见效果**:呼吸开关与幅度/频率变频变幅的胸肩起伏变化;视线微动(注视锁定下无微动=锁定生效、解锁后微动);眨眼开关与间隔变化。
2. **一次动作回待机观感**:播完经引擎淡入回待机循环,无 A-pose 停格;动作中对话/回合完成不打断错误(步 5 已过日志半边,打断观感待佩戴)。
3. **循环停后观感**:stop 0.2s 淡出回待机循环无残留姿态。
4. **表情观感**:happy/sad 手动表情可见性与保持;AI 情绪句开播时覆盖手动;clear 缓动回中性;句后回中性。
5. **面板手感**:动作表情页滚动/行内三按钮命中/顶部停止;拟人感子页滑杆拖动回显随动与松手提交、开关翻转;两页与冒烟回显的一致观感。
6. **挥手手势触发**:佩戴挥手触发 one-shot(含**加载窗口内挥手被拒**的闸观感——步 8 闸 blocked 的人工补验路径,§4-1)。
7. **xrSyncActions 聚焦态帧况**。

### 6.2 评审修复后未复验真机项(修复面由单测锁定,真机未跑)

评审修复落地于冒烟之后,以下六处在修复后代码线上未经真机复验,复跑时逐项取证:

1. `panel expr set happy NaN`(及 ±NaN/Infinity/1e999)→ 落 Usage 拒绝、回显无 w=NaN(修复①)。
2. `panel motion play <短前缀>`/未命中长 token → 回显走脱敏构造正本,长 token 不落明文(修复②③)。
3. 三族错误回显粘贴长串 → logcat 无明文(修复③;真机广播长串实测未跑)。
4. idle=0 启动 + load_model → STATUS 行 idlePlaying/breath 保持 false 不复开(修复④)。
5. 会话重建 handOver 窗口/重建双失败(session=null)后 `panel expr set` → 如实拒绝「会话未就绪」零 EMOTION: manual 行(修复⑤)。
6. `expr set happy` 后做一次会话重建再进动作表情页 → 显示「无手动表情」且有一条簿记清零观测行(修复⑥)。

### 6.3 阶段 5 衔接

- **真机债先行**:§6.1/§6.2 与阶段 2/3 佩戴清单同窗产出;评审遗留 5 条 low(§5.1)不阻塞开工,其中 ②(恢复臂 rest pose)与 ④(矛盾日志)建议随阶段 5 模型/日志面顺手收口,① 订正 KDoc 一行,⑤ 由 XrLivenessLine 补正本。
- **ai_idle_animation 值口径**:阶段 5 导入导出涉该键须按端内前缀口径转换(§5.2)。
- **阶段 5 出口**「首版验收矩阵全绿」以计划 §8 佩戴实测表为准;本阶段四缺环的日志半边已就位,观感半边全部待佩戴。
- 分片纪律/门禁/UiPanel 六页树/XrCommands 冒烟命令白名单(16 子命令)/describeState 行族(liveness/motion/card/tx/lore/stores)均已就位,阶段 5 增量走同一正本体系;**本阶段全部改动待统一 commit**(工作树 10 modified+10 untracked,含本文档与进度注)。
