# PICO 4 可交互 UI 面板 POC 结题报告

> 2026-11-14 完成,同日真机验收全项通过。对应实施设计 [xr-app-feature-port-plan.md](xr-app-feature-port-plan.md) §5.1「先做技术验证,再固定实现」;本文是阶段 0 面板/键盘/输入技术验证的结论记录,阶段 2(面板导航与 AI 设置)按此开工。实测设备:PICO 4(A8110,PUI/Android 10,build smartcm.1761755159),USB serial PA8110MGGC170339G。

## 1. 结论

**「OpenXR quad + Android Surface + Android View 离屏渲染」路线可行**,POC 过关标准(计划 §5.1)逐条通过:佩戴态双眼清晰、中文可读;控制器射线可选、点击、拖动/滚动;文本输入、删除、密码遮罩可用(内置键盘路径);Home/恢复与连续开关无卡死;变化驱动绘制,非聚焦不写失效 Surface。技术路线定案:**XrCompositionLayerQuad + runtime Surface + View 树离屏 `draw()` + aim pose 射线求交注入 MotionEvent**。

系统输入法在面板 View 上**不可达**(`showSoftInput=false`,面板 View 不在窗口上,POC-IME 日志实证)——阶段 2 文本输入走**面板内置键盘**,系统 IME 桥如需要属专项攻关,不作为默认路径。

## 2. 验收矩阵

| 计划 §5.1 过关标准 | 结果 | 证据/实现 |
|---|---|---|
| 两眼清晰、中文可读 | ✅ | 1024×640 px ↔ 0.72×0.45 m 同比例,密度钉 160dpi(见 §3-4) |
| 射线能选、点击、拖动/滚动 | ✅ | 扳机轻点/拖动(40px slop 两段手势)、摇杆滚动、▲▼ 按钮兜底 |
| 文本输入、删除、密码遮罩 | ✅ | 内置键盘(字母/空格/⌫/完成);密码框 PasswordTransformation |
| Home/恢复、session 重建、Surface 销毁无卡死 | ✅ | 握把长按开关 + Home×5 + 开关×20 无异常 |
| 未聚焦不向失效 Surface 写入 | ✅ | 变化驱动绘制(输入/文本/滚动/焦点/hover 量化),关闭态停写 |
| 与字幕、人物同显性能 | ✅ | 用户佩戴对比无感知掉帧;绘制耗时日志 UI-PANEL(第 N 次耗时) |
| 系统键盘可达性 | ❌ 已实证不可达 | 面板 View 无窗口归属,`showSoftInput=false`(POC-IME 日志实证);替代路径=内置键盘(已验证) |
| 文件选择器可达性(阶段2 首日补测+分片6 复跑) | ✅ 发起可达、宿主存活(导入实现归阶段3/5,本 POC 不做) | 沉浸 Activity 发起 ACTION_OPEN_DOCUMENT(type */*)成功,返回 CANCELED 且宿主存活(PANEL-PICKER 日志,XR_CMD panel state 可查;2026-11-14 分片2 首日补测未佩戴态取证,2026-11-15 分片6 复跑发起成功,弹窗可见性与操作留佩戴态验证) |

## 3. 平台事实(阶段 2 必读的坑清单)

1. **PICO neo3 runtime 的 thumbstick Vector2f 组合通道是坏的**:xrGetActionStateVector2f 恒 isActive=false 且值 (0,0),click 占位、组合路径(subaction=NULL)查询都救不活;但**轴分量标量通道完全正常**。修复 = thumbstick/x、/y 各绑一个 FLOAT 动作(xr_input.cpp joystickX/YAction,全量集 24 条),Vector2f 死时从双标量折算投递,双手滚动实测通过。**阶段 2 摇杆走动驱动必须走标量路径,不要指望 Vector2f**。与 value 备用路径(布尔死标量活)互为镜像,这类「通道级 isActive 怪癖」在本 runtime 已三见。
2. **thumbstick/click 需要在绑定组里占位**:`stick_click` 哑动作绑上后 click 通道 isActive=true(探针日志证实);布尔/位姿通道无此要求。
3. **未 attach 的 View,`View.post()` 进 HandlerActionQueue 永不执行**:`performClick()` 内部走 post,onClick 永不触发——按压态动画(直接调用)正常,点击回调无声失败。修复 = `clickWhenDetached`(UP 时直调 `performClick()`,公开 API)。SeekBar 不经 post 所以天然能拖,这是当时唯一活着的输入,反推定位了根因。
4. **View 树密度必须钉死**:Surface 是 1024×640 裸像素,sp/dp 若按系统密度(≈2.0)换算全部翻倍,键盘四行吃光面板、滚动区归零。修复 = `createConfigurationContext` 钉 densityDpi=160 + fontScale=1(1dp=1px)。
5. **Material 主题把按钮/EditText 染成 accent 蓝字**,深面板上难辨——显式亮底(#E6E6E6/#F2F2F2)+深字(#161616)。
6. **lockCanvas 不清屏**:半透明底色逐帧叠加,必须先 `drawColor(TRANSPARENT, CLEAR)`(与字幕面板同款)。
7. **手柄仲裁**(阶段 2 输入语义基线):primary(A/B/X/Y)=PTT 语音,XR_FREE_DIALOG=true 时免按自动开麦;扳机=面板点击/拖动(命中时,未命中让路给握把+扳机组合键);摇杆=面板滚动;握把单独长按 600ms=面板开关(扣扳机即取消,走路/重锚不受影响)。**不新增 OpenXR 动作**——xrSuggestInteractionProfileBindings 同 profile 整组替换,新增一律并进单次全量 suggest。

## 4. 实现地图

| 文件 | 职责 |
|---|---|
| avatar-xr `xr_panel.cpp/h` | 第二个 surface swapchain quad 层(与 xr_subtitle 同构:desired 开关停挂层不销毁资源;[XR-PANEL] 日志;endFrame 拒绝一击停用);xr_frame.cpp 层槽 3→4 |
| avatar-xr `OpenXrHost.kt` | `uiPanelListener` 装配缝 + `setUiPanelQuadPose/setUiPanelDesired`;teardown 前同步 quiesce |
| xrapp `UiPanel.kt` | View 树离屏渲染主线程管理、变化驱动绘制、世界锁定布置(XrHeadPoseCache→XrSubtitleQuadPose 数学)、内置键盘、POC-IME 实验 |
| xrapp `UiPanelInputBridge.kt` | PanelHook 实现:逐手命中状态、两段手势(40px slop)、摇杆滚动、hover 准星 24px 量化、suppressCombo 仲裁 |
| xrapp `UiPanelMath.kt`(+Test) | 射线×quad 求交纯 JVM 数学(像素 y 与 quad +Y 反向) |
| xrapp `XrInteraction.kt` | PanelHook 挂点、握把长按、扳机捕获(AtomicIntegerArray 跨线程沿,JVM 无 AtomicBooleanArray) |

已知边界(POC 级,阶段 2 按需处理):未渲染 3D 射线束(准星即命中指示);光标不闪烁(软件渲染无 Choreographer 心跳);准星双手同显只取右手优先;装配缝走 `OpenXrHost` companion 静态变量(与字幕同款临时缝,正式实例注入归装配波次)。

## 5. 阶段 2 开工依据

- 面板导航(对话/人物/动作表情/设置页签)直接在本 View 树上扩页,机制不变;
- 文本/Key 输入 = 内置键盘路线(系统 IME 不可达已实证);文件选择器可达性已实证(§2 探针行:发起可达、宿主存活,分片2 首日补测+分片6 复跑),导入实现按计划归阶段3/5;
- 摇杆类输入一律走标量兜底通道(§3-1);
- 面板几何(1.0m/0.72×0.45m/字号)按佩戴反馈可调,常量集中在 UiPanel companion;
- 性能基线:面板关闭态零绘制开销,打开态变化驱动;阶段 2 页面变复杂后按计划 §8 重新采样 p95。
