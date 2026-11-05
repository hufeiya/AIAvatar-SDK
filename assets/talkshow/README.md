# 双人脱口秀舞台 · Two Voices

开放式双人站立演出舞台。前方与顶部开放，背景位于后方；舞台外不含室外环境模型，可使用宿主已有的天空盒。两张独立桌采用薄台面和镂空支架，每张桌上有一支麦克风。桌子朝前没有实心挡板，便于镜头看到表演者的身体。

## 交付文件

| 文件 | 用途 |
| --- | --- |
| `talkshow.blend` | Blender 源文件，含预览相机和灯光 |
| `talkshow.glb` | 运行时场景，独立家具、麦克风及交互点保留命名节点 |
| `talkshow.meta.json` | SDK 场景平移、可走矩形和出生点配置 |
| `talkshow.anchors.json` | SDK 行走点与双向通道，坐标为 SDK 世界坐标 |
| `talkshow.cutaway.json` | 后景可隐藏组、实际可渲染节点、平面位置与法线 |
| `interactions.json` | 交互点、朝向、桌子和麦克风包围盒及导航图 |
| `floorplan.png` / `floorplan.svg` | 舞台平面示意 |
| `interaction_map.png` / `interaction_map.svg` | 站位和导航连线示意 |
| `talkshow_preview.png` | Blender 渲染预览 |
| `validation.json` / `validation.txt` | 基于导出 GLB 的坐标、导航和分组验证结果 |
| `gltf_validation.json` | Khronos glTF Validator 格式检查报告 |

## 坐标与演出站位

单位为米。GLB 使用右手坐标系、`+Y` 向上，舞台面为 `Y=0`。舞台正面及观众方向为 `+Z`，背景在 `-Z`。Blender `(x,y,z)` 导出后转换为 glTF `(x,z,-y)`，导入 GLB 后不需要再次旋转 90°。

| 位置 | GLB 坐标 `(X,Y,Z)` | 说明 |
| --- | --- | --- |
| 中央站立点 | `(0,0,-0.9)` | 脚底站位，面向 `+Z` |
| 左侧表演者 | `(-1.45,0,-0.45)` | 脚底站位，面向 `+Z` |
| 右侧表演者 | `(1.45,0,-0.45)` | 脚底站位，面向 `+Z` |

两张桌子位于表演者前方，台面中心约在 `Z=0.35`，台面高约 `1.02` 米；麦克风偏置于桌侧，给人物正面留出空间。站位是脚底参考点，并非通用的虚拟人根节点坐标。模型的根节点、身材和动画各不相同，实际使用时应根据脚底和嘴部位置调整角色及麦克风，避免穿模。

朝向 `yawDeg=0` 表示面向 `+Z`，正角度从 `+Z` 向 `+X` 转：

```text
forward = [sin(yaw), 0, cos(yaw)]
```

SDK 场景平移为 `[0,-1,-4]`，yaw 为 0，保持米制尺寸：

```text
sdkWorld = gltfPosition + [0,-1,-4]
```

对应舞台面为 SDK 世界 `Y=-1`，两个脚底参考点分别为 `(-1.45,-1,-4.45)` 和 `(1.45,-1,-4.45)`。带 `sdkWorld` 字样的坐标和行走锚点已应用平移，不要再叠加一次。读取 GLB 中子节点时应累乘父节点变换，使用节点世界矩阵，而非直接把局部 `translation` 当作世界坐标。

这三个站位分别有 `ANCHOR_SPAWN`、`ANCHOR_LEFT_PERFORMER` 和 `ANCHOR_RIGHT_PERFORMER` 空节点，配套的 `FACING_*` 节点在其前方 0.5 米。`FURN_TABLE_LEFT`、`FURN_TABLE_RIGHT`、`PROP_MIC_LEFT` 和 `PROP_MIC_RIGHT` 为独立定位节点；完整坐标及实际网格包围盒见 `interactions.json`。

## 后景显隐

`WALL_NORTH` 是后景分组，`FLOOR` 保留显示。需要隐藏后景时，按照 `talkshow.cutaway.json` 中 `groups[].renderableNodes` 控制该组实际网格，或递归控制全部可渲染后代；仅隐藏空的分组父节点不能保证 Filament 中的子网格随之隐藏。GLB 本身不会根据镜头自动剖切。

## 接入 AIAvatar-SDK

本目录是场景资产包，复制到应用之前不会改变默认场景。要在主界面使用，将 `talkshow.glb`、`talkshow.meta.json` 和 `talkshow.anchors.json` 放入 `app/src/main/assets/scene/` 后重新打包。主界面按场景名加载 placement 和行走锚点；切换场景时会更新锚点。`bounds` 只是移动范围的矩形约束，并不等同于碰撞或防止穿过桌子。`meta.spawn` 由应用用来设置模型根节点位置，脚底与根节点的相对位置取决于角色归一化及动作，因此应在实际角色上标定，不能保证开箱即落在舞台面上。

资产包的 `interactions.json` 描述 GLB 坐标、SDK 坐标及节点语义；主界面交互解析器读取的是 `scene/talkshow.interactions.json`，它需要以 SDK 世界坐标为基础的另一种 `anchors` 格式，不能仅把资产包的 `interactions.json` 改名使用。

当前多人模式初始化时仍通过无场景参数的 `loadWalkAnchors(context)` 读取默认 `home.anchors.json`；复制本包锚点并切换场景不会让多人会话自动使用新锚点。多人表演还需要显式配置角色出生位置与对应的场景导航数据。

## 导航与验证

三个可走点由两条双向连线连接；中央站位分别连接左右表演位。验证脚本读取 GLB 实际网格、节点及累积世界矩阵，检查站位和朝向、SDK 偏移、锚点和双向图，以及后景显隐组。静态路径以 0.22 米角色半径检查独立桌脚的扩张包围盒；这不覆盖任意起点到图的路径、桌面、角色手臂、其他道具或动态避障，也不是运行时碰撞系统。

在仓库根目录复验：

```bash
python tools/blender/validate_talkshow.py
```

重导 GLB 后可以运行 `python tools/blender/validate_talkshow.py --update-bounds` 刷新家具和桌脚包围盒并验证；几何坐标的一致性容差为 0.00002 米，不代表角色接触达到这一精度。建模重建脚本为 `tools/blender/build_talkshow.py`。

当前验证结果为通过，包含 3 个行走点和 2 条双向路径；Khronos glTF Validator 报告 0 错误、0 警告，另有 32 条信息提示。GLB 约 1.2 MiB，包含 28,848 个三角形、14 个 mesh 和 10 种材质。尚未进行 Android/Filament 真机渲染、具体虚拟人动作和接触贴合验证。

## 渲染与限制

材质使用 glTF PBR；Blender 的预览灯光和相机不等同于运行时灯光。发光材质本身不会照亮周围物体，宿主应配置环境光、光源和阴影；实际显示会与预览不同。站位与静态几何检查不能替代特定 VRM、动作及摄像机的实测，也不代表自动嘴部对准、手部 IK、动态避障或碰撞系统已经实现。
