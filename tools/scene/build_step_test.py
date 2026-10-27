#!/usr/bin/env python3
"""3 级台阶测试场景生成器(期 P1《楼梯+寻路》T3,docs/collision-feasibility.md §8)。

本机无 blender:纯 python 手写 glTF 2.0(glTF JSON + GLB 容器,stdlib 零依赖),
几何 = 轴对齐盒体集合(每盒 24 顶点 36 索引,面法线),顶点直接烘成**世界坐标**
(placement 恒等:meta offsetX/Y/Z=0、yawDeg=0),collider id 与 GLB 节点名一一
对应(--validate 逐棱柱对拍 AABB)。

楼梯作者端表达(§8.1):3 个 kind:"step" 低矮棱柱逐级排开(单级 h=0.16m、
进深 0.3m、宽 1.4m),零新碰撞数学零新动画;顶层平台 + 底层由围栏表达(§8.3)
——底层三面实墙(相机侧 +Z 开放给镜头,bounds 兜底),顶层台沿东西两道护栏,
平台背面与 bounds 北缘齐平。§8.2 优雅感三来源落两项:登阶吸附平滑(T1
GroundSnapFollower)+楼梯限速(T1 isStairSlope cap);落脚不下蹲不处理
(§8.2-3,VRMA 步态自带起伏)。平台前缘台阶宽度之外是 0.48m 落差(>snapDown
0.35)= 悬崖阻挡测试面(snapDown 手感调参用)。

生成物(app/src/main/assets/scene/):step_test.{glb,meta.json,colliders.json,
anchors.json}。场景面板扫 scene/*.glb 自动发现,零 Kotlin 改动;cutaway/
interactions 两件按需缺省(测试台无坐点、无剖切需求)。

用法:
  python3 tools/scene/build_step_test.py             # 生成 4 件套
  python3 tools/scene/build_step_test.py --validate  # 生成 + 自检(退出码非 0 = 红)

--validate 对拍项(借 add-scene 校验思路,不走完整 integrate 流程):
  1. GLB 容器/JSON/BIN chunk 结构 + buffer 长度一致;
  2. 盒体几何:逐节点 POSITION accessor min/max == 布局表(轴对齐盒,顶点全落界);
  3. colliders ↔ GLB 节点:逐条 id 对节点、足迹/垂直区间 == 节点 AABB;
  4. 锚点:名字唯一/links 可解析/落 bounds 内/不与 wall 足迹相交/站立层 == 设计值;
  5. §4.3 地面高度场采样重放(纯 python 对拍):走廊线 x=0 登顶 0.48 逐级
     rise ≤ stepHeight 且回程 drop ≤ snapDown;悬崖线 x=1.1 在台缘触发阻挡;
  6. meta:bounds 覆盖舞台、spawn.y == floorY(坑 6 显式标定)。
"""

import argparse
import json
import math
import struct
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
OUT_DIR_DEFAULT = REPO / "app/src/main/assets/scene"

# ── 布局(世界系米;+Y 上,+Z 朝相机)─────────────────────────────────────
# (节点名, collider kind, min(x,y,z), max(x,y,z), baseColor RGB)
FLOOR_Y = 0.0          # 底层地板顶面(世界高,坑 6 显式标定进 colliders.json)
STEP_H = 0.16          # 单级台阶高(≤ stepHeight 0.25 可登,≤0.2 视觉可信 §8.2-3)
STEP_DEPTH = 0.3       # 单级进深
STEP_WIDTH = 1.4       # 台阶总宽(x∈[-0.7,0.7],走廊即登顶通道)
TOP_H = 3 * STEP_H     # 顶层平台面高 0.48(> snapDown 0.35 的悬崖测试面在台缘)
PLATFORM_X = 1.5       # 平台半宽
FENCE_H = 0.62         # 护栏高(顶层围栏,§8.3)
WALL_H = 2.2           # 底层实墙高
BOUNDS = {"minX": -3.0, "maxX": 3.0, "minZ": -4.0, "maxZ": 2.5}
SPAWN = {"x": 0.0, "y": FLOOR_Y, "z": -2.2, "yawDeg": 0.0}  # 面向相机(add-scene 惯例)

LAYOUT = [
    ("FLOOR", None, (-3.0, -0.2, -4.0), (3.0, FLOOR_Y, 2.5), (0.78, 0.74, 0.68)),
    ("PLATFORM", "furniture", (-PLATFORM_X, FLOOR_Y, 0.0),
     (PLATFORM_X, TOP_H, BOUNDS["maxZ"]), (0.55, 0.38, 0.24)),
    ("STEP_1", "step", (-STEP_WIDTH / 2, FLOOR_Y, -3 * STEP_DEPTH),
     (STEP_WIDTH / 2, STEP_H, -2 * STEP_DEPTH), (0.62, 0.66, 0.72)),
    ("STEP_2", "step", (-STEP_WIDTH / 2, FLOOR_Y, -2 * STEP_DEPTH),
     (STEP_WIDTH / 2, 2 * STEP_H, -STEP_DEPTH), (0.52, 0.56, 0.63)),
    ("STEP_3", "step", (-STEP_WIDTH / 2, FLOOR_Y, -STEP_DEPTH),
     (STEP_WIDTH / 2, TOP_H, 0.0), (0.42, 0.47, 0.55)),
    ("FENCE_EAST", "wall", (PLATFORM_X, TOP_H, 0.0),
     (PLATFORM_X + 0.1, TOP_H + FENCE_H, BOUNDS["maxZ"]), (0.30, 0.32, 0.36)),
    ("FENCE_WEST", "wall", (-PLATFORM_X - 0.1, TOP_H, 0.0),
     (-PLATFORM_X, TOP_H + FENCE_H, BOUNDS["maxZ"]), (0.30, 0.32, 0.36)),
    ("WALL_SOUTH", "wall", (BOUNDS["minX"] - 0.1, FLOOR_Y, BOUNDS["minZ"] - 0.1),
     (BOUNDS["maxX"] + 0.1, WALL_H, BOUNDS["minZ"]), (0.86, 0.84, 0.80)),
    ("WALL_EAST", "wall", (BOUNDS["maxX"], FLOOR_Y, BOUNDS["minZ"] - 0.1),
     (BOUNDS["maxX"] + 0.1, WALL_H, BOUNDS["maxZ"] + 0.1), (0.86, 0.84, 0.80)),
    ("WALL_WEST", "wall", (BOUNDS["minX"] - 0.1, FLOOR_Y, BOUNDS["minZ"] - 0.1),
     (BOUNDS["minX"], WALL_H, BOUNDS["maxZ"] + 0.1), (0.86, 0.84, 0.80)),
]

# 锚点(只放 stand/spawn 类走位锚点;links 直连=两点直线不穿墙 §7.2)
# ground 列 = 设计站立层(--validate 锁):floorY / 三级台阶顶 / 平台面
ANCHORS = [
    ("spawn", 0.0, -2.2, "中央出生点", "spawn", FLOOR_Y,
     ["stairs_base", "floor_south", "floor_west", "floor_east"]),
    ("floor_south", 0.0, -3.4, "底层南侧", "floor south", FLOOR_Y,
     ["spawn", "floor_west", "floor_east"]),
    ("floor_west", -2.2, -1.6, "底层西侧(绕行起点)", "floor west", FLOOR_Y,
     ["spawn", "floor_south"]),
    ("floor_east", 2.2, -1.6, "底层东侧(绕行起点)", "floor east", FLOOR_Y,
     ["spawn", "floor_south"]),
    ("stairs_base", 0.0, -1.4, "台阶正前(第一级前 0.5m)", "stairs base", FLOOR_Y,
     ["spawn", "stairs_top"]),
    ("stairs_top", 0.0, -0.35, "台阶顶(第三级上,栅格最深可走格)", "stairs top", 2 * STEP_H,
     ["stairs_base", "platform_top"]),
    ("platform_top", 0.0, 0.9, "顶层平台中央(0.48m)", "platform top", TOP_H,
     ["stairs_top", "platform_edge"]),
    ("platform_edge", 1.1, 0.5, "平台前缘悬崖角(朝 -Z 走=snapDown 悬崖阻挡)", "platform edge", TOP_H,
     ["platform_top"]),
]

STEP_HEIGHT_M = 0.25   # colliders.json stepHeight(默认档,单级 0.16 舒适登)
SNAP_DOWN_M = 0.35     # SceneCollisionMath.SNAP_DOWN_M(悬崖判定,§8.3)


def box_verts(mn, mx):
    """轴对齐盒 → (positions[24*3], normals[24*3], indices[36])。每面 4 顶点
    独立法线(面法线,免平滑),顶点序保证外向三角(P/renderer 默认背面剔除)。"""
    x0, y0, z0 = mn
    x1, y1, z1 = mx
    faces = [
        # (normal, 四角逆时针自外看)
        ((1, 0, 0), [(x1, y0, z1), (x1, y0, z0), (x1, y1, z0), (x1, y1, z1)]),
        ((-1, 0, 0), [(x0, y0, z0), (x0, y0, z1), (x0, y1, z1), (x0, y1, z0)]),
        ((0, 1, 0), [(x0, y1, z1), (x1, y1, z1), (x1, y1, z0), (x0, y1, z0)]),
        ((0, -1, 0), [(x0, y0, z0), (x1, y0, z0), (x1, y0, z1), (x0, y0, z1)]),
        ((0, 0, 1), [(x0, y0, z1), (x1, y0, z1), (x1, y1, z1), (x0, y1, z1)]),
        ((0, 0, -1), [(x1, y0, z0), (x0, y0, z0), (x0, y1, z0), (x1, y1, z0)]),
    ]
    pos, nrm, idx = [], [], []
    for n, corners in faces:
        base = len(pos) // 3
        for c in corners:
            pos.extend(c)
            nrm.extend(n)
        idx.extend([base, base + 1, base + 2, base, base + 2, base + 3])
    return pos, nrm, idx


def build_glb():
    """手写 glTF 2.0 → GLB 二进制(单 buffer:JSON chunk + BIN chunk)。"""
    gltf = {
        "asset": {
            "version": "2.0",
            "generator": "tools/scene/build_step_test.py (hand-written glTF 2.0, zero blender)",
        },
        "scene": 0,
        "scenes": [{"name": "step_test", "nodes": list(range(len(LAYOUT)))}],
        "nodes": [{"name": name, "mesh": i} for i, (name, *_rest) in enumerate(LAYOUT)],
        "meshes": [],
        "materials": [],
        "accessors": [],
        "bufferViews": [],
        "buffers": [],
    }
    # 材质:FLOOR/PLATFORM/三梯级(色阶读高度)/FENCE/ WALL 共用
    mat_index = {}
    for name, _kind, _mn, _mx, color in LAYOUT:
        key = name if name.startswith("STEP_") else ("WALLS" if name.startswith("WALL_") else name)
        if key not in mat_index:
            mat_index[key] = len(gltf["materials"])
            gltf["materials"].append({
                "name": key,
                "pbrMetallicRoughness": {
                    "baseColorFactor": [color[0], color[1], color[2], 1.0],
                    "metallicFactor": 0.0,
                    "roughnessFactor": 0.9,
                },
            })
    blob = bytearray()

    def push(data, target):
        # 4 字节对齐(GLB/accessor 组件对齐),零填充不计入视图
        pad = (-len(blob)) % 4
        blob.extend(b"\x00" * pad)
        view = {
            "buffer": 0,
            "byteOffset": len(blob),
            "byteLength": len(data),
            "target": target,
        }
        blob.extend(data)
        return view

    for i, (name, _kind, mn, mx, _color) in enumerate(LAYOUT):
        pos, nrm, idx = box_verts(mn, mx)
        pos_bytes = struct.pack(f"<{len(pos)}f", *pos)
        nrm_bytes = struct.pack(f"<{len(nrm)}f", *nrm)
        idx_bytes = struct.pack(f"<{len(idx)}H", *idx)
        pos_view = push(pos_bytes, 34962)
        nrm_view = push(nrm_bytes, 34962)
        idx_view = push(idx_bytes, 34963)
        a_pos = {
            "bufferView": len(gltf["bufferViews"]), "componentType": 5126,
            "count": len(pos) // 3, "type": "VEC3", "min": list(mn), "max": list(mx),
        }
        gltf["bufferViews"].append(pos_view)
        a_nrm = {
            "bufferView": len(gltf["bufferViews"]), "componentType": 5126,
            "count": len(nrm) // 3, "type": "VEC3",
        }
        gltf["bufferViews"].append(nrm_view)
        a_idx = {
            "bufferView": len(gltf["bufferViews"]), "componentType": 5123,
            "count": len(idx), "type": "SCALAR",
        }
        gltf["bufferViews"].append(idx_view)
        base_acc = len(gltf["accessors"])
        gltf["accessors"] += [a_pos, a_nrm, a_idx]
        gltf["meshes"].append({
            "name": name,
            "primitives": [{
                "attributes": {"POSITION": base_acc, "NORMAL": base_acc + 1},
                "indices": base_acc + 2,
                "material": mat_index[name if name.startswith("STEP_")
                                      else ("WALLS" if name.startswith("WALL_") else name)],
                "mode": 4,
            }],
        })
    gltf["buffers"] = [{"byteLength": len(blob)}]

    json_bytes = json.dumps(gltf, separators=(",", ":")).encode("utf-8")
    json_pad = (-len(json_bytes)) % 4
    json_bytes += b" " * json_pad
    bin_pad = (-len(blob)) % 4
    bin_bytes = bytes(blob) + b"\x00" * bin_pad
    total = 12 + 8 + len(json_bytes) + 8 + len(bin_bytes)
    glb = struct.pack("<III", 0x46546C67, 2, total)
    glb += struct.pack("<II", len(json_bytes), 0x4E4F534A) + json_bytes
    glb += struct.pack("<II", len(bin_bytes), 0x004E4942) + bin_bytes
    return glb


def colliders_json():
    """§4.1 schema:floorY 必填(坑 6 显式 0,不从 offsetY 推算——placement 恒等);
    楼梯 = 3 个 kind:step 棱柱逐级排开(§8.1),平台 furniture(栅格绕行走台阶
    走廊——顶层非 step,栅格不误广告登阶越不过的面),围栏/实墙 wall(§8.3)。"""
    cols = []
    for name, kind, mn, mx, _color in LAYOUT:
        if kind is None:  # FLOOR 不入库:地板由 floorY 表达(§4.1 房间级大板豁免)
            continue
        cols.append({
            "id": name,
            "kind": kind,
            "x": round((mn[0] + mx[0]) / 2, 4),
            "y": round(mn[1], 4),
            "z": round((mn[2] + mx[2]) / 2, 4),
            "hx": round((mx[0] - mn[0]) / 2, 4),
            "hz": round((mx[2] - mn[2]) / 2, 4),
            "h": round(mx[1] - mn[1], 4),
            "yawDeg": 0,
        })
    return {
        "_note": "由 tools/scene/build_step_test.py 生成(--validate 对拍 GLB 节点 AABB);手改会被重生成冲掉。"
                 "楼梯=3×kind:step 逐级棱柱(§8.1);平台前缘台阶宽度外落差 0.48>snapDown 0.35=悬崖测试面(§8.3)。",
        "floorY": FLOOR_Y,
        "stepHeight": STEP_HEIGHT_M,
        "colliders": cols,
    }


def meta_json():
    return {
        "_note": "由 tools/scene/build_step_test.py 生成;placement 恒等(GLB 顶点即世界坐标),bounds=舞台三面墙+相机侧开放缘。",
        "offsetX": 0, "offsetY": 0, "offsetZ": 0, "yawDeg": 0,
        "bounds": BOUNDS,
        "spawn": SPAWN,
    }


def anchors_json():
    return {
        "anchors": [
            {"name": name, "x": x, "z": z, "label": label, "labelEn": label_en,
             "links": links}
            for (name, x, z, label, label_en, _ground, links) in ANCHORS
        ]
    }


# ── --validate 自检(纯 python 对拍)────────────────────────────────────

class CheckError(AssertionError):
    pass


def check(cond, msg):
    if not cond:
        raise CheckError(msg)


def parse_glb(glb):
    check(len(glb) >= 20, "GLB 头不完整")
    magic, version, total = struct.unpack("<III", glb[:12])
    check(magic == 0x46546C67, f"magic 错: {magic:#x}")
    check(version == 2, f"version 错: {version}")
    check(total == len(glb), f"总长不一致: header={total} file={len(glb)}")
    jlen, jtype = struct.unpack("<II", glb[12:20])
    check(jtype == 0x4E4F534A, "JSON chunk 类型错")
    js = json.loads(glb[20:20 + jlen])
    off = 20 + jlen
    blen, btype = struct.unpack("<II", glb[off:off + 8])
    check(btype == 0x004E4942, "BIN chunk 类型错")
    binchunk = glb[off + 8:off + 8 + blen]
    check(js["buffers"][0]["byteLength"] <= len(binchunk),
          f"buffer.byteLength {js['buffers'][0]['byteLength']} > BIN chunk {len(binchunk)}")
    return js, binchunk


def node_aabbs(js, binchunk):
    """逐节点读 POSITION accessor min/max 与顶点实体(轴对齐盒 = 每轴恰两个值)。"""
    out = {}
    for node in js["nodes"]:
        mesh = js["meshes"][node["mesh"]]
        check(len(mesh["primitives"]) == 1, f"{node['name']}: 应单 primitive")
        acc = js["accessors"][mesh["primitives"][0]["attributes"]["POSITION"]]
        mn, mx = acc["min"], acc["max"]
        view = js["bufferViews"][acc["bufferView"]]
        data = binchunk[view["byteOffset"]:view["byteOffset"] + view["byteLength"]]
        floats = struct.unpack(f"<{acc['count']*3}f", data)
        xs, ys, zs = floats[0::3], floats[1::3], floats[2::3]
        for axis, vals, lo, hi in ((0, xs, mn[0], mx[0]), (1, ys, mn[1], mx[1]), (2, zs, mn[2], mx[2])):
            check(min(vals) >= lo - 1e-5 and max(vals) <= hi + 1e-5,
                  f"{node['name']} 轴{axis}: 顶点出 accessor 界")
            check(len({round(v, 4) for v in vals}) == 2,
                  f"{node['name']} 轴{axis}: 非轴对齐盒(顶点值 {len(set(vals))} 种)")
            check(abs(min(vals) - lo) < 1e-5 and abs(max(vals) - hi) < 1e-5,
                  f"{node['name']} 轴{axis}: min/max 与顶点实体不符")
        out[node["name"]] = (tuple(mn), tuple(mx))
    return out


def ground_height_at(x, z, feet_y, colliders, floor_y, step_h):
    """§4.3 步骤 2 纯 python 重放(yaw 全 0,足迹判 AABB 含点;与
    SceneCollisionMath.groundHeightAt 同式——对拍基准)。"""
    best = None
    for c in colliders:
        top = c["y"] + c["h"]
        if top > feet_y + step_h:
            continue
        if abs(x - c["x"]) <= c["hx"] and abs(z - c["z"]) <= c["hz"]:
            if best is None or top > best:
                best = top
    return floor_y if best is None else best


class Cliff(Exception):
    pass


def replay_line(x0, z0, x1, z1, colliders, floor_y, step_h, expect_cliff):
    """沿直线小步推进,feetY 跟随地面场:rise>stepH 或 drop>snapDown = 悬崖
    (该帧水平归零,§4.3 步骤 3)。expect_cliff=False 时悬崖即红。
    出发 feetY = 起点下最高可踩顶面(无棱柱 = floorY)——起点在平台上时
    必须带平台层起步,否则 feetY+stepHeight 带过滤会把平台过滤出局。"""
    dist = math.hypot(x1 - x0, z1 - z0)
    n = max(2, int(dist / 0.02))
    feet = floor_y
    for c in colliders:
        top = c["y"] + c["h"]
        if abs(x0 - c["x"]) <= c["hx"] and abs(z0 - c["z"]) <= c["hz"] and top > feet:
            feet = top
    rises, drops = [], []
    for i in range(1, n + 1):
        t = i / n
        g = ground_height_at(x0 + (x1 - x0) * t, z0 + (z1 - z0) * t, feet, colliders, floor_y, step_h)
        d = g - feet
        if d > step_h or d < -SNAP_DOWN_M:
            if expect_cliff:
                return rises, drops, (x0 + (x1 - x0) * t, z0 + (z1 - z0) * t, d)
            raise CheckError(f"意外悬崖 @({x0 + (x1-x0)*t:.2f},{z0 + (z1-z0)*t:.2f}) 落差 {d:.2f}")
        if d > 1e-6:
            rises.append(round(d, 4))
        elif d < -1e-6:
            drops.append(round(d, 4))
        feet = g
    check(not expect_cliff, "预期悬崖未触发")
    return rises, drops, None


def run_validate(out_dir):
    scene = out_dir / "step_test.glb"
    glb = scene.read_bytes()
    js, binchunk = parse_glb(glb)
    names = [n["name"] for n in js["nodes"]]
    check(len(names) == len(set(names)), "节点名重复")
    aabbs = node_aabbs(js, binchunk)

    # 盒体几何对拍布局表
    for name, _kind, mn, mx, _color in LAYOUT:
        check(name in aabbs, f"GLB 缺节点 {name}")
        got_mn, got_mx = aabbs[name]
        check(all(abs(a - b) < 1e-5 for a, b in zip(got_mn, mn) if True)
              and all(abs(a - b) < 1e-5 for a, b in zip(got_mx, mx)),
              f"{name}: AABB {got_mn}/{got_mx} != 布局 {mn}/{mx}")

    # sidecar 三件
    colliders = json.loads((out_dir / "step_test.colliders.json").read_text())
    meta = json.loads((out_dir / "step_test.meta.json").read_text())
    anchors = json.loads((out_dir / "step_test.anchors.json").read_text())
    check(abs(colliders["floorY"] - FLOOR_Y) < 1e-6, "floorY != 设计值(坑 6 显式标定)")
    check(abs(colliders["stepHeight"] - STEP_HEIGHT_M) < 1e-6, "stepHeight != 设计值")
    by_id = {c["id"]: c for c in colliders["colliders"]}
    check(len(by_id) == len(colliders["colliders"]), "collider id 重复")
    steps = [c for c in colliders["colliders"] if c["kind"] == "step"]
    check([c["id"] for c in steps] == ["STEP_1", "STEP_2", "STEP_3"],
          "step 棱柱应为 STEP_1/2/3 逐级(§8.1)")
    for i, c in enumerate(steps, 1):
        check(abs(c["y"] + c["h"] - i * STEP_H) < 1e-6, f"{c['id']} 顶面 != {i*STEP_H}")
        check(abs(c["hz"] * 2 - STEP_DEPTH) < 1e-6, f"{c['id']} 进深 != {STEP_DEPTH}")
        check(abs((c["z"] - c["hz"]) + (4 - i) * STEP_DEPTH) < 1e-6,
              f"{c['id']} 前沿错位(逐级排开应 -0.9/-0.6/-0.3 起沪深 0.3)")
    platform = by_id["PLATFORM"]
    check(abs(steps[-1]["z"] + steps[-1]["hz"] - (platform["z"] - platform["hz"])) < 1e-6,
          "STEP_3 上沿应与平台前沿齐平(地面场 0.48 连续无跳变)")
    check(STEP_H <= colliders["stepHeight"] + 1e-9, "单级 rise 超 stepHeight(登阶越不过)")

    # colliders ↔ GLB 节点对拍(足迹/垂直区间 == 节点 AABB)
    for c in colliders["colliders"]:
        node = c["id"]
        check(node in aabbs, f"collider {node} 无对应 GLB 节点")
        mn, mx = aabbs[node]
        got = (c["x"] - c["hx"], c["y"], c["z"] - c["hz"], c["x"] + c["hx"], c["y"] + c["h"], c["z"] + c["hz"])
        want = (mn[0], mn[1], mn[2], mx[0], mx[1], mx[2])
        check(all(abs(a - b) < 1e-4 for a, b in zip(got, want)),
              f"collider {node} {got} != 节点 AABB {want}")

    # meta:bounds 覆盖舞台/spawn.y == floorY
    b = meta["bounds"]
    check((b["minX"], b["maxX"], b["minZ"], b["maxZ"]) ==
          (BOUNDS["minX"], BOUNDS["maxX"], BOUNDS["minZ"], BOUNDS["maxZ"]), "bounds != 设计值")
    check(abs(meta["spawn"]["y"] - FLOOR_Y) < 1e-6, "spawn.y != floorY(踩地)")
    check(b["minX"] <= SPAWN["x"] <= b["maxX"] and b["minZ"] <= SPAWN["z"] <= b["maxZ"],
          "spawn 出 bounds")

    # 锚点:唯一/links 可解析/bounds 内/不与 wall 相交/站立层 == 设计值
    a_entries = anchors["anchors"]
    a_names = [a["name"] for a in a_entries]
    check(len(a_names) == len(set(a_names)), "锚点名重复")
    walls = [c for c in colliders["colliders"] if c["kind"] == "wall"]
    for a, want in zip(a_entries, ANCHORS):
        check(abs(a["x"] - want[1]) < 1e-6 and abs(a["z"] - want[2]) < 1e-6,
              f"锚点 {a['name']} 坐标漂移")
        check(b["minX"] <= a["x"] <= b["maxX"] and b["minZ"] <= a["z"] <= b["maxZ"],
              f"锚点 {a['name']} 出 bounds")
        for w in walls:
            check(not (abs(a["x"] - w["x"]) <= w["hx"] and abs(a["z"] - w["z"]) <= w["hz"]),
                  f"锚点 {a['name']} 落在 wall {w['id']} 足迹内")
        g = ground_height_at(a["x"], a["z"], want[5], colliders["colliders"], FLOOR_Y, STEP_HEIGHT_M)
        check(abs(g - want[5]) < 1e-6,
              f"锚点 {a['name']} 站立层 {g} != 设计 {want[5]}")
        for link in a.get("links", []):
            check(link in a_names, f"锚点 {a['name']} link {link} 不可解析")

    # §4.3 地面高度场重放:走廊登顶/下行/悬崖面
    corridor_top = (0.0, 0.9)     # spawn → 平台中央(x=0 正对台阶走廊)
    rises_up, _drops_up, _ = replay_line(SPAWN["x"], SPAWN["z"], corridor_top[0], corridor_top[1],
                                         colliders["colliders"], FLOOR_Y, STEP_HEIGHT_M,
                                         expect_cliff=False)
    check(max(rises_up) <= STEP_HEIGHT_M + 1e-6, f"登顶单步 rise {max(rises_up)} > stepHeight")
    check(len(rises_up) == 3 and all(abs(r - STEP_H) < 1e-6 for r in rises_up),
          f"走廊线应恰 3 次 0.16 登阶, got {rises_up}")
    _r, drops_down, _ = replay_line(0.0, 0.9, 0.0, -2.2,
                                    colliders["colliders"], FLOOR_Y, STEP_HEIGHT_M,
                                    expect_cliff=False)
    check(max(drops_down) <= SNAP_DOWN_M + 1e-6, "下行 drop 超 snapDown 窗")
    cliff = replay_line(1.1, 0.5, 1.1, -0.5, colliders["colliders"], FLOOR_Y, STEP_HEIGHT_M,
                        expect_cliff=True)
    check(cliff[2] is not None and abs(cliff[2][2] + (TOP_H - FLOOR_Y)) < 1e-6,
          f"悬崖线落差应为 -{TOP_H}, got {cliff[2]}")

    print(f"[validate] GLB {len(glb)} bytes, 节点 {len(names)}, colliders {len(colliders['colliders'])}"
          f"(step×{len(steps)} wall×{len(walls)} furniture×{len(colliders['colliders'])-len(steps)-len(walls)})"
          f", anchors {len(a_entries)}")
    print("[validate] 走廊线 x=0: 登顶 rises=%s … 下行 drops≤%s;悬崖线 x=1.1 @z=%.2f 落差 %.2f 触发阻挡"
          % (rises_up, SNAP_DOWN_M, cliff[2][1], cliff[2][2]))
    print("[validate] PASS:盒体/colliders↔节点 AABB/锚点净空与站立层/地面场重放(登顶·下行·悬崖)/meta 全对拍")


def main():
    ap = argparse.ArgumentParser(description="3 级台阶测试场景生成(零 blender)")
    ap.add_argument("--validate", action="store_true", help="生成后自检(对拍失败退出码 1)")
    ap.add_argument("--out", type=Path, default=OUT_DIR_DEFAULT, help="输出目录(默认 app assets/scene)")
    args = ap.parse_args()
    out: Path = args.out
    out.mkdir(parents=True, exist_ok=True)
    (out / "step_test.glb").write_bytes(build_glb())
    (out / "step_test.meta.json").write_text(json.dumps(meta_json(), ensure_ascii=False, indent=2) + "\n")
    (out / "step_test.colliders.json").write_text(json.dumps(colliders_json(), ensure_ascii=False, indent=2) + "\n")
    (out / "step_test.anchors.json").write_text(json.dumps(anchors_json(), ensure_ascii=False, indent=2) + "\n")
    print(f"[build] 4 件套 → {out}")
    if args.validate:
        run_validate(out)


if __name__ == "__main__":
    try:
        main()
    except CheckError as e:
        print(f"[validate] FAIL: {e}", file=sys.stderr)
        sys.exit(1)
