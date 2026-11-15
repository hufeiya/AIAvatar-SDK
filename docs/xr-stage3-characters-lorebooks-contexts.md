# XR 阶段 3 结题报告:人物卡、世界书与上下文

> 2026-11-15 完成。实施设计 [xr-app-feature-port-plan.md](xr-app-feature-port-plan.md)(§6.2/§6.3、§7 阶段 3 行),上游结题报告 [xr-stage2-panel-navigation.md](xr-stage2-panel-navigation.md)。本文是阶段 3(上下文装配底座、模型装卸、人物切换事务、人物页/世界书页 UI、卡与书导入、冒烟命令族)的施工与验收结题记录:五个分片(`b8b082465`→`553575686`)加一轮评审修复(`caed51878`)。自动化门禁全绿(收片时全量实跑 221/221,§3.1);**真机冒烟初轮 blocked——设备 PA8110MGGC170339G 整个验收窗口不可达**(§3.2);**同日设备恢复后按复跑清单补跑完成,真机半边全过,另修两项冒烟期真缺陷(`fff630d0e`/`b939df0f5`),详见 §8**。佩戴验收全部待人工(§5)。文中分片级门禁结果为施工期实测记录的转述,全量单测为本文档落档当日实跑(命令与计数见 §3.1),其余未跑/未验项逐处如实标注。

## 1. 结论

计划 §7 阶段 3 出口「两个人物及两个上下文反复切换、重启和缺失资源回退;书优先级正确」:**代码与 JVM 层全部落地;初轮真机冒烟因设备不可达 blocked,同日设备恢复后按复跑清单补跑完成——双人物切换/双上下文切换/重启恢复/缺失资源回退/书优先级五项真机全过,出口判据达成**(结果矩阵与两项冒烟期修复见 §8:异步装配 Filament 线程契约 SIGABRT `fff630d0e`、世界书 selective 空次键 `b939df0f5`)。已坐实的部分:人物切换事务按 §6.2 四步语义实现并由 XrCharacterTxTest 17 例锁定状态机转移(校验四臂/认领先行/voice 后置持久/各失败臂统一);书应用链「总开关→卡绑定>全局」口径由 XrPanelLoreCmdTest 24 例锁回显正本;卡/书导入仲裁按评审定夺收进唯一分流缝;模型装卸机制三层闸+代次由 XrModelSwitcherTest 12 例锁定。评审发现 13 条(5 medium+8 low),`caed51878` 修复 4 条 medium,余 1 条 medium unconfirmed+8 条 low 登记遗留(§7)。本阶段验收判定:「施工完成、自动化门禁绿、真机冒烟补跑全过(§8)、佩戴验收待人工」。

## 2. 施工记录(分片与提交)

| 分片 | commit | 要点 |
|---|---|---|
| 1 装配底座+设置子导航+上下文页 | `b8b082465` | XrCompanionHost 装配 CardLibrary(appContext)/LorebookLibrary(appContext)(与 XrAiPrefs.PREFS_NAME 同文件不同键,键名契约不动)+SelectCharacter 全端口如实直通(voiceRestore 走 saveAiPrefs 直落盘不触发重建、modelRestore 恒 no-op+日志=分片 3 tx 独占、knownModels=assets.list("vrms")、userAlias 对拍 PromptTexts.kt:392 正本);XrApplyStatusMachine.markFailed 扩为接受 SAVED‖APPLYING(代次闸不变),deleteContext DAO 抛错与 apply() 抛错统一走 SAVED 臂(整份还原);XrBrainHost.start() 首建与 adoptRebuiltSession 均调 selectCharacter.onSessionAvailable(开场白只随 pendingGreeting 延迟补播,greeted 闸不变);通用重建入口 switchContext/newContext/deleteContext:有会话=requestApplySave 认领→XrPreApplySnapshot→落库→rebuildSession(kind=CONTEXT_SWITCH),无会话=一律不认领直接落 Room+回显「重建延迟到下次装配」;XrRebuildKind 三枚举(AI_CONFIG 文案保持阶段 2 原措辞);SettingsSubTab 四子页枚举+UiPanel 子导航按钮行/FrameLayout 叠放(drawOnce 重排收口不变,进设置页恒落 AI 子页);UiPanelContextPage+XrContextRows(纯 JVM 行构造);ctx 冒烟族 XrPanelCtxCmd(list/new/switch/delete/view,USAGE 末段 const 引用防漂移,echoSafe 同款脱敏)+PanelSmokeCmd 委托+MainActivity 分派;SubtitlePanel.reset() 新增(ctx 操作成功后调用);阶段 2 低危#2/#3 顺手收口(§6)。ctx 回显两段式(同步 echo「已接受」+IO 线程取/主线程异步回显结果,Room 读不阻塞帧循环)。 |
| 2 模型装卸机制 | `c71751961` | XrModelSwitcher.kt(纯 JVM 状态机 IDLE/SWITCHING/RECOVERING/FELLBACK,CAS 推进;代次=认领+1、恢复程不变、收口+1,旧尝试重复回调按代次失配落丢弃臂);XrAvatarPipeline.kt(执行体=三层闸:主闸 frameSink=null 透视保节拍→辅闸 tickHandler=null→桥 pauseForLoad;成功臂 remap 继承旧 placement/原点→onMappingReplaced→bindStereoRenderer 重绑→重挂→关闸(桥→tick→新 sink 先建后原子换)→brain.onModelReloaded 重捕词表;失败臂恢复程还原旧 sink 零 remap 零重锚;兜底臂载默认 VRM;三连失败关闸透传);MainActivity 拆 loadAndAssembleSync(XR_BACKGROUND_LOAD=false 一键回退,装配序逐位一致)/loadAndAssembleAsync(异步初始装配,失败 loudly 上屏);XrBrainHost 桥增 inLoadWindow+pauseForLoad/resumeAfterLoad,全部委托方法窗口内落既有「未接线安全空档」语义,feedSpatialPose 同期收口;XrCommands 增 load_model+MOUNT_GATE_CMDS(walk_to/come/place/floor/scale/play_anim/anchor)窗口前置拒绝(state/send_chat/speak/panel/load_model 放行=观察通道);XR_CMD 触碰类命令与交互层三手势加窗口 busy 闸;onDestroy 先 pipeline.shutdown+savedSink 挂回再 host.stop(防 stop() 的 Filament 半场按 frameSink 判空整段跳过销毁,§4-3);corelib XrStereoRenderer mapping val→var+remap()(只换引用不重建 View/RT 池);xrapp/build.gradle.kts:16-19 落档资产正本/体积预算(≤25MB/模型增量、总数≤3)/授权沿用(即阶段 2 评审#11「公共资产不迁独立源目录」决策变更的落档);XrModelSwitcherTest 12 例。 |
| 3 人物切换事务 | `234fdb6ef` | XrCharacterTx.kt(纯 JVM 决策机七态 Idle/Validated/AwaitModelChoice/Preparing/Committing/Applied/Failed;校验四臂=卡可解析/绑定书∈书库/绑定模型∈knownModels/音色空=沿用全局且 null=不写音色维度,书/卡不可恢复臂前置于可恢复的模型臂;取消只在校验/选择阶段,Preparing 起拒绝=装载窗口不可中断如实);事务执行体按评审定夺顺序:requestApplySave 认领先行(连发激活被拒者零 prefs 写动)→双快照(XrPreApplySnapshot+AiChatPrefs 全量)→纯机器校验→AWAIT 挂起(char model <n>/char cancel 续行)→PREPARING 经装载缝发起 pipeline.switchTo 等收口(成功才写 voice:loadAiPrefs.copy(voice)→saveAiPrefs)→rebuildSession(kind=CHARACTER_SWITCH,失败臂=阶段 2 机制+本侧补还原 voice 写动)→APPLIED 后 selectCharacter.activate(entry)(setActive+卡人设+lorebooks.applyTo+clearHistory+开场白三策略/chooser,手机正本语义);装载收口观察=XrModelSwitchSeam 缝+主线程轮询 150ms(60s 超时兜底,不动 XrAvatarPipeline;收口判据=busy 清零,成败按 currentAsset==目标裁决);XrPanelCharCmd 七子命令(listRow 正本供分片 4 复用)+PanelSmokeCmd 委托;describeState 增 tx 行。XrCharacterTxTest 17 例+XrPanelCharCmdTest 17 例+PanelSmokeCmdTest 23 例。 |
| 4 人物页 UI+卡导入 | `e56316759` | UiPanelCharacterPage.kt(卡列表行 listRow 正本/开场白选择区(chooser 意图非空才 VISIBLE,40 字预览按钮组,无弹窗)/事务区(状态行 describeCharTx 正本,AWAIT 消费=替代候选按钮组+取消,busy 窗口激活类按钮禁用而 AWAIT 例外)/导入区(收件箱待导清单+SAF kind=CARD));XrImportInbox.kt(纯文件面:getExternalFilesDir(null)/import+done/ 子目录,25MB 上限防误放 VRM,防穿越(名含 / \ .. 一律拒),成功移 done/ 同名加序号,Snapshot 清单);XrDocumentImporter.kt(XrImportKind 双码正本 CARD=4002/BOOK=4003,回传只转发 kind+Uri 不读内容);XrCompanionHost 增 ImportRoute 密封产物+routeImport 唯一分流正本(卡成功内嵌书提取自动绑定,OMate 同款);MainActivity 双码 onActivityResult 转发+10 条人物页缝。导入仲裁升级提问定夺:统一收口缝 routeImport 带 kind 提示——SAF 直入(4002 只试卡/4003 只试书,失败如实报错禁止跨类静默兜底),inbox 先卡后书+唯一修正=JSON 双解析都成功判书(探针只解析不落库零副作用);理由=「先卡后书字节仲裁」会把带顶层 name 的 ST 世界书正本吞成空壳卡(CharacterCardParser.fromFlatObject 只看顶层 name,而真实卡 V1/V2/V3/PNG 顶层无 entries 反向不成立)。XrImportInboxTest 12 例(文件面 6+分流 6,锁 ST 书落书库/真实卡 V2 内嵌书提取绑定/SAF kind 直入失败如实报错三事实)。 |
| 5 世界书页+书应用链+lore 冒烟 | `553575686` | XrPanelLoreCmd.kt(SUBS=list/global/bind/enable/delete/import/active;`lore global null` 解绑写法(大小写不敏感+剥引号)单测锁定;行文本正本 listRow+生效书行 activeLine(总开关关=不注入,开=卡绑定>全局,LorebookLibrary.injectionFor 口径));UiPanelLorebookPage.kt(总开关 toggle 现读现翻转持久+热应用/生效书行/书列表行内四按钮/SAF 导入 kind=BOOK(双码 4003 消费分片 4 已落转发,未碰 XrImportInbox/XrDocumentImporter));XrCompanionHost 五书操作入口 setLorebookEnabled/setLorebookGlobal/bindLorebook/unbindLorebook/deleteLorebook——每个写操作=库落盘+hotApplyLorebook()(有活会话直写 session.lorebook/lorebookEnabled 两 @Volatile 字段,无会话=仅持久,重启由库 prefs+filesDir 正本经 onSessionAvailable 重放);删除用 LorebookLibrary.delete 正本语义(清卡绑定与全局位);bind/unbind 校验在库,本无绑定=零写动;书操作不设 busy 闸(不触碰历史/重建链,类 KDoc 载明);describeState 增 lore 行;XrPanelLoreCmdTest 24 例+PanelSmokeCmdTest 24 例。 |
| 评审修复 | `caed51878` | 评审 13 条中 4 条 medium 收口(§3.1/§7):①独立世界书导入两臂(SAF BOOK 直入与 inbox 仲裁书臂)只落库不生效→routeImport 落点判定收口(落库与落生效位一体,有激活卡 bindCard、无卡 setGlobal),两条导入入口 hotApplyLorebook 热应用活会话,回显声明落点,XrImportInboxTest +2 例锁两臂(12→14);②prepareAndCommit 不消费装载缝受理/拒绝回显→XrAvatarPipeline 增 switchToOutcome 结构化回执(受理/已是当前/拒绝,闸序与回调链不动),见拒绝即按 SAVED 臂即时释放认领,不解析文案;③selectCharacter.activate 为全链唯一无失败臂推进步(抛错崩进程或 tx 机楔死 Committing)→包 commitFailed 臂:tx 机出口+激活卡按激活前值还原(setActive 是 activate 唯一持久写动且异常必发生在其后,还原后重试收敛),回显如实声明人物面可能只完成一部分;④XR_BACKGROUND_LOAD=true 初始装配加载窗口内 modelPipeline 尚未装配、mountBusy 缝恒 null、MOUNT_GATE_CMDS 与手势闸全放行→加初始加载窗口旗(发起加载前置位,回调到达与发起被拒臂即清),modelSwitchBusy 与 mountBusy 缝同源窗口内报忙。 |

分片纪律与阶段 2 相同:每分片只跑编译+目标单测,全量门禁归脚本;提交均在门禁绿后落。

## 3. 验收矩阵

### 3.1 自动化门禁

| 层 | 结果 |
|---|---|
| 分片 1(`b8b082465`) | `./gradlew :xrapp:compileDebugKotlin :xrapp:compileDebugUnitTestKotlin -q` 退出码 0;五类目标单测 56/56(SettingsSubTabTest 4/XrContextRowsTest 7/XrPanelCtxCmdTest 11/PanelSmokeCmdTest 22/XrApplyStatusTest 12,逐类 XML 实测) |
| 分片 2(`c71751961`) | `./gradlew :corelib:compileDebugKotlin :xrapp:compileDebugKotlin -q` 通过(中途修 2 编译错);XrModelSwitcherTest XML tests=12 failures=0;`./gradlew :xrapp:assembleDebug -q` exit=0,产物 vrms/ 含两模型(18,000,160+29,741,920 字节);corelib 测试无 XrStereoRenderer 引用(grep 核实),本片 corelib 改动不触及其 JVM 测试面 |
| 分片 3(`234fdb6ef`) | compile 双任务退出码 0;XrCharacterTxTest 17/17、XrPanelCharCmdTest 17/17、PanelSmokeCmdTest 23/23(XML 实测) |
| 分片 4(`e56316759`) | `./gradlew :xrapp:compileDebugKotlin -q` 退出码 0;XrImportInboxTest XML tests=12 failures=0 errors=0 |
| 分片 5(`553575686`) | `./gradlew :xrapp:compileDebugUnitTestKotlin` BUILD SUCCESSFUL(首跑抓出测试助手缺双参重载,修复复跑绿);XrPanelLoreCmdTest 24/24+PanelSmokeCmdTest 24/24 |
| 评审修复(`caed51878`) | 提交当时未单独留档门禁记录(如实声明);由本文档落档当日全量实跑补证 ↓ |
| **全量(收片实跑,2026-11-15 12:32)** | `./gradlew :xrapp:testDebugUnitTest --rerun-tasks` → BUILD SUCCESSFUL exit=0;逐类 XML 聚合:**221 tests / 0 failures / 0 errors / 0 skipped**,17 类(PanelSmokeCmdTest 24、PanelTabsTest 4、SettingsFormStateTest 17、SettingsSubTabTest 4、SubtitleTranscriptTest 14、UiPanelMathTest 10、XrAiPrefsCompatTest 9、XrAnchorBookTest 12、XrApplyStatusTest 12、XrCharacterTxTest 17、XrContextRowsTest 7、XrFreeDialogFsmTest 13、XrImportInboxTest 14、XrModelSwitcherTest 12、XrPanelCharCmdTest 17、XrPanelCtxCmdTest 11、XrPanelLoreCmdTest 24)。XrImportInboxTest 12→14 即评审修复新增两例,计数对得上 |
| 计划 §8 其余模块门禁(:app/:corelib/:avatar-companion/:avatar-orchestrator 等) | 未在本阶段实跑(分片未触碰 xrapp 之外的业务源码;分片 2 动过 corelib XrStereoRenderer 一处,其 JVM 测试面经 grep 核实无引用)——如实标注,不代跑不宣称 |

### 3.2 真机冒烟:overall=blocked(设备不可达,非产品缺陷)

APK=xrapp-debug.apk(2026-11-15 12:17,79,343,025B,含评审修复)在位未安装。设备 PA8110MGGC170339G 在整个验收窗口内六路不可达:①`adb devices` 空列表;②历史 WiFi adb(192.168.2.23:5555,xr-s0-jitter-debug-handoff.md 记录)Connection refused(主机 ICMP 存活,推测设备重启后 tcpip 模式失效);③本机网段 192.168.2.0/24 全部 254 地址扫 5555 无一开放;④`adb mdns services` 无服务;⑤`lsusb` 无 PICO 厂商设备;⑥10 次×30s 有界重试(12:19:54~12:24:24)均空。按收片路径判 blocked,不挂起运行。

复跑材料(host 侧已就绪并本地校验,设备恢复即按 [out/xr-s0/xr-stage3-smoke-replay.md](../out/xr-s0/xr-stage3-smoke-replay.md) 从上到下原样重放):

| # | 步骤(复跑清单原文) | 判定 | 说明 |
|---|---|---|---|
| 0 | 设备连接与前置检查(install -r、keep-awake/prox 看门狗、logcat 全程录) | **fail(环境)** | 设备六路不可达,证据见上;keep-awake.sh/prox-watch.sh 用法已写入清单 §0 |
| 1 | 夹具与复跑清单准备(host 侧) | **pass** | out/xr-s0/stage3-cards/ 六件:card_a_suisui.png(「岁岁」ccv3+chara 双 chunk 2492B 元数据)、card_b_gloria.png(「Gloria, PA」4276B)、card_broken.png(68B 假 PNG,预期触发 IMPORT 拒绝留置臂)、lore_global_test.json/lore_bound_test.json(同关键词 XRTEST7F3A 不同正文,ST World Info 字段按 LorebookParser 构造)、inject_missing_model_binding.py(向 demo_settings 合并 modelFile=不存在模型);两卡本机解析已实跑验证 |
| 2 | 人物族:inbox push→`panel lore import` 导卡(坏卡拒绝)→`panel char activate 1/2` 切卡(事务八步日志、绑定模型装载、切卡清历史、开场白策略)→绑定不存在模型的卡 AWAIT_MODEL_CHOICE→`panel char cancel` | **not-run** | 全部命令与预期日志标记已落清单 §2;切卡前后 `dumpsys meminfo` 采样命令已备 |
| 3 | 世界书族:导两书→`panel lore global/bind`→`send_chat` 后 LlmPrompt grep 验「卡绑定书压过全局书」→enable off 回落全局→delete 引用清理→重启恢复 | **not-run** | 清单 §3 |
| 4 | 上下文族:两上下文各写记忆→互相切换问答验历史隔离→force-stop 重启全量恢复(card/lore/form 行+Key 遮罩回显) | **not-run** | 清单 §4 |
| 5 | 全程六把 Key 明文 grep(secrets.properties 值逐把+sk-/ark- 形态兜底) | **not-run** | 清单 §5 脚本就绪 |
| 6 | needs-wearing 佩戴补验 | **not-run** | 清单 §6=本文 §5 |

**内存峰值数字:未测得,不编造。** 计划 §6.2「双模型并存可能超过 PICO 内存,应测量峰值」与 §9 风险行要求的真机内存采样,因设备不可达零执行——复跑清单 §2 已备切卡前后 `dumpsys meminfo` 取 TotalPss/NativeHeap 的命令,但没有任何实测数字可报。当前实现形态也如实声明:切换链是「受控卸载/加载」(三层闸内先卸旧 sink 再装新模型,旧 modelViewer 资产与新装载不相交),不是双模型并存;峰值是否超标只能等真机采样。唯一落档的体积数字:APK 79,343,025B;打包 VRM 两模型 18,000,160B(默认 29MB 档口径内的 Doubao_SideSweptBob)+29,741,920B(第二模型 4705834820915235427.vrm,18MB 增量),预算 ≤25MB/模型增量、总数 ≤3 落档 xrapp/build.gradle.kts:16-19。

### 3.3 事务语义验证记录(§6.2 四步/书优先级/切卡清历史)

计划 §6.2 人物切换事务四步,逐条对照落地与验证状态(「JVM」=单测锁定,「真机」=归复跑清单):

| §6.2 步 | 落地 | 验证 |
|---|---|---|
| ① 校验先行,缺失提示替代或取消,不先销毁当前人物 | XrCharacterTx.validate()+resolveBoundVoice() 四臂收在 Preparing 之前;书/卡不可恢复臂前置于可恢复的模型臂(理由落机 KDoc);绑定模型缺失→AWAIT_MODEL_CHOICE 挂起,char model <n> 选替代(仅本次生效不回写绑定)/char cancel 取消;XR-STATE card 行 activeCard 保持原值 | JVM:XrCharacterTxTest 校验四臂+AWAIT+取消恢复(17 例)。真机:AWAIT 提示与替代选择观感=清单 §2-5 |
| ② 异步装载+代次+禁止重复提交 | 认领先行 requestApplySave(CAS busy 拒绝零副作用,单尝试内推进不改代次);装载走分片 2 三层闸管线;收口观察=XrModelSwitchSeam 缝+主线程轮询 150ms,60s 超时兜底;`caed51878` 后装载拒绝为结构化回执 switchToOutcome,见拒绝即 SAVED 臂即时出口(不再白等别人的装载) | JVM:代次单调/busy 拒绝含连发零副作用/pipelineSettled(false)/commitFailed 转移(17 例内)。真机:装载窗口观感与时长=清单 §2+§5-3 |
| ③ 安全帧边界提交一致快照:卡 prompt/世界书/音色/开场白/清当前历史,开场白不重复触发 | 装载成功才 voice 持久(loadAiPrefs.copy(voice)→saveAiPrefs,rebuild 的 buildSession 现读即得)→rebuildSession(kind=CHARACTER_SWITCH)→APPLIED 后 selectCharacter.activate(setActive+卡人设+lorebooks.applyTo+clearHistory+开场白三策略/chooser,手机正本语义);onModelReloaded 只重捕表情词表不重播开场白;greeted 闸不变 | 执行体链(prefs/rebuild/greeting)在 Android 依赖面,JVM 不可达=由代码路径+真机冒烟承担(主动延后#1 的口径);真机:切卡清历史+开场白=清单 §2,重启恢复=§4 |
| ④ 失败/取消清理新资源恢复旧人物,不黑屏 | 各臂统一:校验失败=SAVED 臂零写动;装载失败=SAVED 臂(voice 尚未写零还原,旧模型恢复臂归分片 2);rebuild 失败=阶段 2 restoreContextIdentity+本侧 saveAiPrefs(preTxPrefs) 还原 voice;activate 抛错=commitFailed 臂(还原激活卡,echo 明示人物面可能部分完成,重试收敛——主动延后#2 最小修复取舍);取消=SAVED 臂(PREPARING 起拒绝并明示窗口不可中断) | JVM:各失败臂与 XrApplyStatusMachine 同形状对拍。真机:失败臂触发观感=清单 §2-5(缺失模型绑定) |

**书优先级**(§7 阶段 3 出口「书优先级正确」):实现=LorebookLibrary.injectionFor 口径,总开关关=不注入,开=卡绑定>全局;书操作热应用直写 session.lorebook/lorebookEnabled,无会话=仅持久由 onSessionAvailable 重放。JVM 层:XrPanelLoreCmdTest 24 例锁 activeLine 四形态与 `global null` 写法回显口径;LorebookLibrary 本体语义由 avatar-companion 既有测试覆盖(库文件本阶段未改)。**真机对拍(卡绑定正文压过全局正文→关绑定书回落全局→删除后两书正文都不再出现)未执行**,命令已备清单 §3。

**切卡清当前历史**:语义=activate 内 clearHistory(覆写式,重试收敛);ctx view 记切卡前后条数的步骤在清单 §2,未执行。另如实记录边界:对已激活卡再次「激活」会跑完整事务但 activate 同卡早退,清历史/开场白/人设应用均不发生而成功回显宣称全做了(评审 low,未修,§7)——「切卡清历史」的真机验证须用**不同卡**互切,与该边界不冲突。

## 4. 新发现的平台坑(阶段 4 必读)

1. **初始异步装配窗口内,闸源本身不存在**:XR_BACKGROUND_LOAD=true(本阶段新默认)下 modelPipeline 要到加载完成回调才装配,此前 mountBusy 缝恒 null——MOUNT_GATE_CMDS 与手势闸全部放行,play_anim/挥手会在主线程触碰加载线程独占的 SoulLink 动画状态(写写竞争,违反 XrAvatarMount 加载窗口合同)。修=初始加载窗口旗(modelSwitchBusy 与 mountBusy 同源,`caed51878`)。**教训:窗口闸的闸源必须在「发起加载」前置位,不能依赖「装配完成后才有闸」的对象。**
2. **OpenXrHost.stop() 的 Filament 半场按 frameSink 判空**(OpenXrHost.kt:236-242):模型切换窗口内退出应用,窗口期摘下的 sink 不在位会整段跳过 sink.destroy,破坏「stereo 销毁先于 xrDestroySwapchain」次序。修=onDestroy 先把 savedSink 挂回再 stop()(挂回安全:sink.destroy 在 hostScene 模式只触 XrStereoRenderer 私有对象,与在途加载线程的 modelViewer 资产不相交)。
3. **ST 世界书正本会被卡解析器吞成空壳卡**:带顶层 name+entries 的 LorebookLibraryTest.stBytes 形态,CharacterCardParser.fromFlatObject 只看顶层 name 就收下;而真实卡(V1/V2/V3/PNG)顶层无 entries,LorebookParser 对卡字节恒 null——「先卡后书」单向成立。字节仲裁正本=routeImport:SAF kind 直入禁止跨类静默兜底,inbox 先卡后书+JSON 双解析都成功判书。另留固有边界:SAF CARD 直入遇到 ST 书字节仍会按 V1 平面形态被卡解析器收下(直入臂不做判书例外,测试注释注明不锁)。
4. **pipeline 收口是主线程同步段**:「switcher 收口→assembleAndSettle→currentAsset 赋值」在同一主线程回调内完成,主线程轮询协程(Main.immediate)观测不到中间态——这是「缝+轮询」收口判据成立的线程模型前提;若日后把装配收口挪离主线程,分片 3 的轮询判据(currentAsset==目标)会失效,先改观察缝再动线程模型。
5. **事务超时后管线自转的错位窗口**:装载收口 60s 超时判事务失败回滚,但 pipeline 按其 KDoc 超时后继续自转——随后装载成功仍会换装目标模型并广播,形成「卡未激活、音色未写、画面已是绑定模型」的不一致窗口(评审 low 未修,KDoc 已声明取舍;重试 activate 可自愈:目标已装载则收口直接成功)。
6. 工程坑三条:①Kotlin 块注释可嵌套,KDoc 里写「*.png/*.json」的 `/*` 会把注释吃掉(Unclosed comment,分片 4 踩,文案改「与」);②嵌套 data object 名 `List` 遮蔽 kotlin.List(分片 3 踩,回显入参改 Collection);③Android 单元测试的 TemporaryFolder/MemPrefs 桩要用嵌套类注入风格,顶层同名桩类会跨测试类冲突(XrAiPrefsCompatTest 前车)。

## 5. 佩戴验收清单(人工复验,设备恢复后与 §3.2 复跑同窗做)

阶段 2 §5 六条佩戴复验仍全部未验,叠加本阶段新增五条(与复跑清单 §6 同源):

1. **视觉清晰度**:模型/字幕/面板文字在 1.5m place 锚点距离下是否清晰、无重影。
2. **射线交互手感**:面板按钮点击/拖动/摇杆滚动的命中与跟手度;新增四子页(人物/世界书/上下文/拟人感占位)的滚动与按钮命中。
3. **模型切换观感**:切卡/load_model 的「加载窗口人物暂隐+透视保节拍」体感(三层闸首次真机验证;新模型按既有行为在用户前方 1.5m 重锚出生,恢复臂零重锚)。
4. **佩戴态 session 帧况复测**:seethrough 设置页占前台时是否零帧(keep-awake.sh 只兜底不熄屏,不代证)。
5. **开场白字幕与 TTS 语音佩戴态观感**:开场白三策略/chooser 选择后的实际呈现。

## 6. 阶段 2 遗留 4 条 low 的现状

| 阶段 2 遗留 low | 现状 |
|---|---|
| ① 音色循环清单按表单的 LLM 服务商拼引用(SettingsFormState.kt:121),ttsSameProvider=false 时循环出的音色全落回默认 | **未触碰**(不在本阶段触碰面,分片 1 明确 #1/#4 未碰),原样遗留 |
| ② XrAiPrefs.kt:13 KDoc「AI 配置键 XR 侧只读不写」被证伪 | **已闭环**:分片 1(`b8b082465`)按「XR 侧经保存链全量写回」如实改写 |
| ③ rebuildSession beginApply 认领后、try 之前的段无异常兜底(卡 APPLYING 到重启) | **半闭环**:分片 1 把 beginApply→handOver 段包进 try-catch(markFailed 释放认领+错误上屏,返回 FAILED_NO_SESSION 但旧会话保留,此段未触 teardown,KDoc 写明);但同族后半段 adoptRebuiltSession(onSessionAvailable 卡重放)仍在全部 try 之外,本阶段评审新登记为 low(§7 遗留#9)——**两段合起来才是完整闭环,未完** |
| ④ APPLYING 期间编辑框未禁用(UiPanelSettingsPage 仅禁保存按钮),窗口内输入静默丢失 | **未触碰**,原样遗留;且本阶段评审#11 显示人物事务借共享状态机时设置页状态行显示「已保存」(AI 配置语义渗到无关页面)——同族 UI 语义问题两件合并归后续(§7) |

## 7. 评审遗留与阶段 4 衔接

### 评审发现处置汇总(13 条:5 medium+8 low)

`caed51878` 修复 4 条 medium:独立世界书导入零生效、装载拒绝不消费白等、activate 无失败臂、初始加载窗口闸失效(要点见 §2 评审修复行,验证=XrImportInboxTest +2 例+全量 221/221)。**余 9 条未修**:

1. **(medium,unconfirmed)设置页保存快照覆写绑定音色**:保存以「进设置页时的 loadAiPrefs 快照」为 previous,而阶段 3 新增了表单外的 AI 配置写入者(人物事务落卡绑定音色、voiceRestore)——草稿期间激活带音色绑定的卡再保存,快照旧 voice 会覆盖刚落的绑定音色,卡绑定档案仍记新值,「换卡=换人」音色被静默回滚(评审标注 unconfirmed,未复核未修;手机端以实时 aiPrefs 为 previous 无此形态)。
2. (low)对已激活卡再次激活跑完整事务但 activate 同卡早退,清历史/人设/开场白不发生而成功回显宣称全做了;手机正本对同卡是切换为取消激活。
3. (low)上下文写操作「无会话」分支只判 session==null 不认领共享状态机——保存链或人物事务已认领且会话尚为 null 时绕过 busy 闸直写 ai_context_id,在途链失败臂会静默回滚这次切换。
4. (low)事务装载收口 60s 超时回滚后 pipeline 自转,随后装载成功仍换装目标模型——「卡未激活、画面已是绑定模型」错位窗口(KDoc 已声明取舍,重试自愈;§4-5)。
5. (low)conversationStore(currentContextId()) 不传 characterId,历史/上下文行缺「该上下文所用卡」信息字段;CompanionStores 两句「XR 尚无人物卡」契约注释已过时失真。
6. (low)rebuildSession 成功/恢复路径的 adoptRebuiltSession 在全部 try 之外,抛错则状态机永久卡 APPLYING 且协程异常崩(阶段 2 低危#3 的后半段,§6)。
7. (low)AI 配置保存失败臂不还原 UpdateAiSettings 写进激活卡绑定的音色(ai_card_bindings),违背「同一次保存写动的键全部还原」自述契约。
8. (low)人物事务借共享状态机认领后,设置页四态状态行在整个 AWAIT/PREPARING 窗口显示「已保存」、char cancel 后显示失败——AI 配置语义渗到无关页面。
9. (low)state 命令 avatar 行在切换窗口读 soulLink 裸字段(isWalking/virtualFloorStageY)构成无同步读竞态——ART 上无撕裂、仅明细行可能陈旧, observational;闸纪律口径未收口。

**主动延后两条**(非缺陷,口径声明):①装载拒绝消费臂/activate 失败臂/初始加载窗口旗三处的**执行体接线验证**在 Android 依赖面 JVM 不可达,状态机转移已由 XrCharacterTxTest 17 例锁定,接线归真机冒烟口径(与分片 3 测试边界一致);②activate 失败臂只还原激活卡不还原 prefs 音色与会话人物面——最小修复取舍:异常时点不同对应残留集合不同,整份还原要么过度要么不可靠,还原激活卡已保证重试收敛(applyCardTo/applyTo/clearHistory 均覆写式),echo 明示残留。

### 阶段 4 衔接

- **真机债先行**:§3.2 复跑清单(六步+夹具)设备恢复即补跑,内存峰值/切换 RSS/帧时间峰值与佩戴清单(§5)同窗产出;复跑不随阶段 4 自动关闭。
- **拟人感页即占位缝**:SettingsSubTab.LIVENESS 为阶段 4 预留页容器(分片 1 四子页树);接实时设置与驱动时复用本阶段三件基建——XrRebuildKind(kind 化失败文案)、XrApplyStatusMachine 共享认领(SAVED‖APPLYING busy 闸)、模型装载缝(switchToOutcome 回执)。
- **状态行语义收口点名**:遗留#7(保存失败臂不还原卡绑定音色)与#8(状态行语义渗漏)建议与阶段 4 拟人感页表单落地同批收口——拟人感是「可热应用」类配置,会引入第三类写入者,快照 previous 语义与状态行归属届时一并理清。
- **评审遗留 9 条**(§7 清单)不阻塞阶段 4 开工,但#2(同卡激活边界)在阶段 4 动作表情页若复用 activate 链须先知。
- 分片纪律/门禁/提交节奏沿用;UiPanel 五页树、XrCommands 冒烟命令白名单(help 正本自动跟)、describeState 行族(card/tx/lore)均已就位,阶段 4 增量走同一正本体系。

## 8. 真机冒烟补跑结果(2026-11-15 设备恢复,§3.2 复跑清单执行)

> 设备 PA8110MGGC170339G 当日插回 USB 后按 out/xr-s0/xr-stage3-smoke-replay.md 全程重放(logcat 全程录制 out/xr-s0/stage3-live-logcat.txt)。**先修两项冒烟期真缺陷再跑通**(§8.1),修后全项通过(§8.2);Key 明文全程零命中(§8.4)。

### 8.1 补跑期修复(两项,均有 commit)

1. **启动即崩(高)**:`fff630d0e`——`XR_BACKGROUND_LOAD=true` 默认下首次真机启动 SIGABRT:gltfio `ResourceLoader.asyncBeginLoad` 经引擎 JobSystem 提交解码任务,Filament 1.68.3 对非引擎线程 panic「This thread has not been adopted」(FEngine getState:334,AvatarXR-Load 线程;同线程 destroyModel/createAsset 均通过——引擎 API 是命令队列,唯 JobSystem 用户不可越线程,公开 API 无线程收养入口)。修法:`loadAvatarFromAssetsAsync` 保留门控与回调契约,加载段改主线程 Handler 排队执行,`XR_BACKGROUND_LOAD` 默认回退 false(注释落取证);两处窗口合同注释随语义修正。**后台 GL 加载与「加载窗口透视保节拍」的用户价值在 1.68.3 上不可兼得,留给 Filament 升级后重估**。
2. **导入 ST 世界书全哑火(产品 bug,双端同源)**:`b939df0f5`——`LorebookMatcher.matches` 把「selective=true 且 keysecondary 空」实现成永不命中,而 ST UI 默认导出正是该形态;ST 语义=无次键回落仅主键判定。补正反两例回归测试;修后真机注入 lore=68ch(§8.2-书3)。手机端同一 orchestrator 模块,同批受益。

### 8.2 结果矩阵(修后全过)

| 复跑项 | 结果 | 关键证据(logcat) |
|---|---|---|
| 导入 2 正卡+1 坏卡 | ✅ | 岁岁/Gloria 入库(共 2 张);坏卡「不是可解析的角色卡或世界书(卡/书解析均失败)(文件留置收件箱)」 |
| 激活卡A+开场白 | ✅ | 事务 gen=2 重建,回显「卡人设+世界书+清当前历史」,TTS 开口「客官,里边请~」(单开场白自动播) |
| send_chat 人设应答 | ✅ | LLM(Qwen3-VL-32B,卡音色绑定生效切 SILICONFLOW)以岁岁人设第一人称应答,多句 TTS |
| 切卡B/切回A+清历史 | ✅ | 切后 ctx view「暂无历史消息」;回切后再清;多开场白卡走「开场白待选:char greeting [n]」chooser |
| 缺失模型回退 | ✅ | 绑 Nonexistent_Model_Smoke.vrm 激活→「不在可用清单;候选:1.… 2.…;char model <n> 选替代(仅本次生效,不回写绑定)或 char cancel」,不静默换人 |
| 替代模型换装 | ✅ | `char model 2`→loadAvatar OK k=1.1037+「模型已切换:…(人物回到面前,透视节拍无中断)」,事务带模型完成 |
| 内存峰值 | ✅ | Native Heap:基线 62516KB→同模型双卡切换 64952KB(+2.4MB)→换装 Doubao 70532KB(+5.6MB,单模型常驻,无泄漏迹象) |
| 书导入即生效(caed51878 修复的真机实证) | ✅ | 「已导入世界书…已绑定激活卡(岁岁…)」+「LORE: 已热应用会话(lorebook=true enabled=true)」 |
| 书优先级(卡绑定>全局) | ✅ | key 聊天→REQUEST lore=68ch,仅含 CARD-BOOK-CONTENT-B2,全局内容缺席 |
| 总开关 off/on | ✅ | off→lore=0ch 零注入;on→B2 再注入 |
| 删除绑定书+引用清理 | ✅ | 删绑定书→后续请求回落全局书(GLOBAL-BOOK-CONTENT-A1,lore=71ch),B2 消失;lore 行卡绑定=无 |
| 双上下文+历史隔离 | ✅ | ctx new×2;B 上下文 REQUEST history=2 仅 B 轮;ctx view 按上下文分别 1 条/3 条 |
| 重启全量恢复 | ✅ | contextId=56f63340/activeCard=岁岁/cards=2/lore(1 本全局,卡绑定=无)/memory=on 全部持久 |
| Key 遮罩 | ✅ | `form get key`→「已配置(长度 51,尾 2 位:…ac)」 |

观测注记(非缺陷):双上下文互问名字时答案受**长期记忆全局共享**干扰(两轮 remember 的身份行都进提示词)——CompanionStores 记忆跨上下文为阶段 2 已声明设计,历史隔离本身以 ctx view/REQUEST history 计数取证,不受影响。复跑清单 §3 的「lore enable off 2」预期有误:冒烟命令 `lore enable` 只有总开关无索引参数,per-book 开关走页 UI(实测用法错误回显同时验证了 `echoSafe` 脱敏在真实路径生效)。

### 8.3 补跑期设备态坑(阶段 4 冒烟前必读)

1. **pm clear 会吊销运行时权限→PICO VR 权限框(VrGrantPermissionsActivity)成为隐形幽灵任务**:无人佩戴无法点授权,对话框压在任务顶,后续所有 `am start` 被「投递给已存在的 top-most 实例」吞掉,进程永不孵化且无任何崩溃日志(`am start -W` 仍报 Status: ok/TotalTime: 0)。判别=`am stack list` 看 taskId 的 topActivity 是否 permissioncontroller;解法=`pm grant` + `am stack remove <taskId>`。**冒烟前 pm clear 后必须先 `pm grant android.permission.RECORD_AUDIO`**。
2. **Asleep 窗口内 `am start` 被静默吞**(系统受理但不孵化进程);keep-awake.sh 唤醒后会 `am start` 拉起目标组件——**看门狗可能把崩溃中的应用反复拉起**(13:50 的第三次 native crash 即重装前的旧包被它唤醒拉起)。改 APK 后建议 force-stop 看门狗或确认其目标为新包。
3. adb 多词引号坑两次复发:`--es cmd "panel char list"` 在经 adb shell 转发时引号被剥(intent 落成 `pkg=char`),必须内外双引号/嵌套引号;`run-as sh -c 'cat > path'` 同理,重定向须留在远端引号层内。

### 8.4 Key 明文终扫

六把 Key(secret.properties 全量)对全程 logcat 录制文件逐一检索:0 命中;`sk-…|ark-…` 形态兜底扫描:0 命中。caed51878 的 echoSafe 在真实用法错误回显路径现场验证(余段不回显)。

### 8.5 阶段判定更新

阶段 3 出口五项真机判据全过(§8.2),验收判定更新为「施工完成+门禁绿+真机冒烟全过+佩戴验收待人工」。佩戴清单(§5)不变,待用户佩戴窗口执行;阶段 4(拟人感/动作表情)按 §7 衔接开工,§7「真机债先行」一条已由本节清偿。
