#!/usr/bin/env python3
"""Generate the app-side interaction-anchor sidecar for the dream bedrooms.

Reads the asset package's interactions.json (authoritative contact geometry,
GLB coordinates) and projects it into the compact schema the demo app parses
(`scene/<name>.interactions.json`):

- coordinates converted to SDK world meters (gltfPosition + [0,-1,-4]);
- sit/lie anchors get their approach anchor (walk target), sitting VRMA clips
  and the hips lift; stand anchors keep their yaw for turn-in-place arrival;
- look targets (glTF) converted to SDK world for the gaze hint;
- device-measured app-side overlays (ANCHOR_PATCHES / EXTRA_ANCHORS) merged in.

The generated files are committed into app/src/main/assets/scene/ — re-run this
script only when an asset package's interactions.json changes. Never hand-edit
the generated files: put on-device calibration into the overlays instead.
"""

import json
import math
import os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

# scene name -> (asset package dir, scene glb file name)
SCENES = {
    "dream_bedroom": ("dream_bedroom", "dream_bedroom.glb"),
    "dream_bedroom_2": ("dream_bedroom_2", "dream_bedroom_2.glb"),
    "dream_bedroom_3": ("dream_bedroom_3", "dream_bedroom_3.glb"),
    # talkshow 双人脱口秀舞台:3 锚点全 stand 类(出生点+左右表演位),无坐躺点
    "talkshow": ("talkshow", "talkshow.glb"),
}

SDK_OFFSET = (0.0, -1.0, -4.0)

# sit loop clip per furniture vibe (transition / stand-up are shared);
# WINDOW_SEAT is dream_bedroom_2's window bench — the bench-swinging idle
SIT_IN = "animations/06_坐姿/Standing To Sitting Transition.vrma"
STAND_UP = "animations/06_坐姿/Standing Up From Seated Position.vrma"
SIT_LOOP = {
    "BED_SIT": "animations/06_坐姿/Sit With Fidgeting Feet.vrma",
    "DESK_SEAT": "animations/06_坐姿/Seated Idle With Hands On A Table.vrma",
    "READING_SEAT": "animations/06_坐姿/Elbows On Legs Leaning Forward.vrma",
    "WINDOW_SEAT": "animations/06_坐姿/Little Girl Sitting On A Bench Swinging Her Legs.vrma",
    # dream_bedroom_3 桃隐仙居:茶席蒲团面朝矮茶桌,莲台为盘腿打坐
    "TEA_SEAT": "animations/06_坐姿/Seated Idle With Hands On A Table.vrma",
    "MEDITATION_SEAT": "animations/06_坐姿/Sitting Cross Legged.vrma",
}

# anchors that are pure walk targets (walk + turn, no contact pose)
STAND_KINDS = {"stand", "approach", "waypoint"}

# calibration / hand-IK references, not actionable positions
SKIPPED_ANCHORS = {"BED_HEAD", "GAME_PICKUP"}

# app-side overlays measured on device after the packages shipped (SDK world
# meters, not glTF): collision P2D dismount points and prop-system P1 §6.2
# world-mount anchors. They live here so a re-run reproduces the committed
# sidecars byte for byte instead of wiping them.
ANCHOR_PATCHES = {
    ("dream_bedroom", "BED_SIT"): {"dismount": [-0.65, -0.97, -4.65], "note": "P2D 下床落点:dismount=bed_approach 实测三轴(y=-0.97=meta spawn 实高,即 colliders.json floorY,不从 offsetY 推算);起身 EXITING 平移目标换此点,旋转仍回 stand 矩阵"},
    ("dream_bedroom", "BED_LIE"): {"dismount": [-0.65, -0.97, -4.65], "note": "P2D 下床落点:同 bed_sit(bed_approach 侧床边地板),床中段起身滑向床边不再弹回床垫"},
    ("dream_bedroom_3", "BED_SIT"): {"dismount": [0.15, -0.998, -4.4], "note": "P2D 下床落点:dismount=bed_approach 实测三轴(y=-0.998 为本场景床侧地板实高,同 entry/north_aisle;本场景尚无 colliders.json,标定到位时 floorY 应取此实测值,不从 offsetY 推算)"},
    ("dream_bedroom_3", "BED_LIE"): {"dismount": [0.15, -0.998, -4.4], "note": "P2D 下床落点:同 bed_sit(bed_approach 侧床边地板),床中段起身滑向床边不再弹回床垫"},
}

EXTRA_ANCHORS = {
    "dream_bedroom": [
        {"id": "yoga_spot", "label": "东侧空地瑜伽点", "labelEn": "yoga spot", "kind": "stand", "x": 1.9, "y": -0.932, "z": -2.5, "yawDeg": 0, "note": "P1 §6.2 世界摆件锚点:瑜伽垫(卷,半径 0.068)落地即 y=地面+0.068;人面向电视同 rug_watch_tv"},
        {"id": "desk_side", "label": "书桌东侧站立点", "labelEn": "desk side", "kind": "stand", "x": 1.85, "y": -1.0, "z": -5.7, "yawDeg": 180, "note": "P1 场景层:书桌侧站位(椅子东侧),倒饮料待客在这里;面向桌面同 desk_approach"},
        {"id": "desk_top", "label": "书桌桌面摆件点(茶具组)", "labelEn": "desk top", "kind": "prop", "x": 1.5, "y": -0.164, "z": -6.43, "yawDeg": 0, "note": "P1 §6.2 纯摆放锚点(kind=prop 不进 FSM 词汇表):桌面工作面 y=-0.172(场景 GLB prim 实测)+托盘半厚 0.008;茶具组托盘 X 长边沿桌沿"},
        {"id": "rug_meditate", "label": "地毯打坐点", "labelEn": "rug meditation", "kind": "sit", "x": 0.45, "y": -0.961, "z": -3.3, "yawDeg": 0, "hipsLift": 0.09, "sitInClip": SIT_IN, "sitLoopClip": "animations/06_坐姿/Sitting Cross Legged.vrma", "standUpClip": STAND_UP, "note": "P1 场景层:地毯上盘腿打坐(rug 面 y=-0.961 实测),面向电视;dream_bedroom_3 的莲台打坐走 meditation_seat"},
    ],
}


def sdk(p):
    return [round(p[0] + SDK_OFFSET[0], 6), round(p[1] + SDK_OFFSET[1], 6), round(p[2] + SDK_OFFSET[2], 6)]


def project_scene(scene, package_dir, scene_glb):
    src_path = os.path.join(ROOT, "assets", package_dir, "interactions.json")
    out_path = os.path.join(ROOT, "app", "src", "main", "assets", "scene", f"{scene}.interactions.json")
    with open(src_path, "r", encoding="utf-8") as f:
        src = json.load(f)

    by_id = {a["id"]: a for a in src["anchors"]}
    out_anchors = []
    for a in src["anchors"]:
        aid = a["id"]
        if aid in SKIPPED_ANCHORS:
            continue
        pos = sdk(a["gltfPosition"])
        rec = {
            "id": aid.lower(),
            "label": a["label"],
            "labelEn": aid.lower().replace("_", " "),
            "kind": a["kind"],
            "x": pos[0],
            "y": pos[1],
            "z": pos[2],
            "yawDeg": a["yawDeg"],
        }
        kind = a["kind"]
        if kind in ("sit", "lie"):
            # approach = the sibling *_APPROACH stand point (walk target first)
            base = aid
            for suffix in ("_SIT", "_SEAT", "_LIE"):
                if base.endswith(suffix):
                    base = base[: -len(suffix)]
                    break
            rec["approach"] = (base + "_APPROACH").lower()
            assert rec["approach"] in [x["id"].lower() for x in src["anchors"]], rec["approach"]
            rec["hipsLift"] = 0.09
            if kind == "sit":
                rec["sitInClip"] = SIT_IN
                rec["sitLoopClip"] = SIT_LOOP[aid]
                rec["standUpClip"] = STAND_UP
        rec.update(ANCHOR_PATCHES.get((scene, aid), {}))
        look = a.get("gltfLookTarget")
        if look:
            rec["look"] = sdk(look)
        out_anchors.append(rec)
    out_anchors.extend(EXTRA_ANCHORS.get(scene, []))

    doc = {
        "schemaVersion": 1,
        "scene": scene_glb,
        "title": src["title"],
        "anchorCount": len(out_anchors),
        "anchors": out_anchors,
    }
    os.makedirs(os.path.dirname(out_path), exist_ok=True)
    with open(out_path, "w", encoding="utf-8") as f:
        json.dump(doc, f, ensure_ascii=False, indent=2)
        f.write("\n")
    print(f"wrote {out_path}: {len(out_anchors)} anchors")
    for a in out_anchors:
        print(f"  {a['id']:20s} {a['kind']:9s} approach={a.get('approach', '-'):20s} yaw={a['yawDeg']}")


def main():
    for scene, (package_dir, scene_glb) in SCENES.items():
        project_scene(scene, package_dir, scene_glb)


if __name__ == "__main__":
    main()
