#!/usr/bin/env python3
"""Check the exported talk-show stage and its sidecars against actual GLB data.

This uses the bedroom validator's GLB reader, so Blender is not needed. It is a
static geometry check, not a glTF conformance test or a runtime physics test.
"""
from __future__ import annotations

import argparse
from collections import Counter
import hashlib
import json
import math
from pathlib import Path

from validate_dream_bedroom import Glb, delta, normalized, segment_hits_expanded_aabb

ROOT = Path(__file__).resolve().parents[2]
EPS = 2e-5


def update_bounds(folder: Path):
    """Refresh semantic-object and table-leg AABBs from the exported GLB."""
    glb = Glb(folder / "talkshow.glb")
    path = folder / "interactions.json"
    manifest = json.loads(path.read_text(encoding="utf-8"))
    off = manifest["sdkPlacement"]

    def rounded(values):
        return [round(x, 6) for x in values]

    def bounds(name):
        return {k: rounded(v) for k, v in glb.bounds(name).items()}

    names = [("FURN_TABLE_LEFT", "左侧桌子"), ("FURN_TABLE_RIGHT", "右侧桌子"),
             ("PROP_MIC_LEFT", "左侧麦克风"), ("PROP_MIC_RIGHT", "右侧麦克风")]
    records = []
    for name, label in names:
        origin = glb.position(name)
        world = [origin[0] + off["offsetX"], origin[1] + off["offsetY"], origin[2] + off["offsetZ"]]
        records.append({"node": name, "label": label, "gltfOrigin": rounded(origin),
                        "sdkWorldOrigin": rounded(world), "yawDeg": 0,
                        "forward": [0, 0, 1], "gltfBounds": bounds(name)})
    manifest["objects"] = records
    manifest["navigation"]["obstacles"] = [
        {"node": f"TABLE_{side}_LEG_{i}", "gltfBounds": bounds(f"TABLE_{side}_LEG_{i}")}
        for side in ("LEFT", "RIGHT") for i in range(4)]
    path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def validate(folder: Path):
    glb = Glb(folder / "talkshow.glb")
    def read(name):
        return json.loads((folder / name).read_text(encoding="utf-8"))
    manifest = read("interactions.json")
    meta = read("talkshow.meta.json")
    walk = read("talkshow.anchors.json")["anchors"]
    cutaway = read("talkshow.cutaway.json")
    errors, checks = [], Counter()

    def expect(ok, message, kind):
        checks[kind] += 1
        if not ok:
            errors.append(message)

    def close(actual, expected, message, kind):
        expect(len(actual) == len(expected) and delta(actual, expected) <= EPS,
               f"{message}: actual={actual}, expected={expected}", kind)

    theta = math.radians(meta.get("yawDeg", 0))
    c, s = math.cos(theta), math.sin(theta)
    offsets = [meta["offsetX"], meta["offsetY"], meta["offsetZ"]]

    def sdk(p):
        return [c*p[0]+s*p[2]+offsets[0], p[1]+offsets[1], -s*p[0]+c*p[2]+offsets[2]]

    expect(not glb.duplicates, f"Duplicate GLB node names: {glb.duplicates}", "uniqueNodeNames")
    for key in ("offsetX", "offsetY", "offsetZ", "yawDeg"):
        expect(manifest["sdkPlacement"][key] == meta[key], f"sdkPlacement differs from meta: {key}", "sdkPlacement")

    for record in manifest["objects"] + manifest["anchors"]:
        node = record["node"]
        expect(node in glb.names, f"Missing GLB node: {node}", "nodeExists")
        if node not in glb.names:
            continue
        is_anchor = "id" in record
        pkey, skey = ("gltfPosition", "sdkWorldPosition") if is_anchor else ("gltfOrigin", "sdkWorldOrigin")
        actual = glb.position(node)
        close(actual, record[pkey], f"Node world position: {node}", "worldPosition")
        close(sdk(actual), record[skey], f"SDK world position: {node}", "sdkWorldPosition")
        yaw = math.radians(record["yawDeg"])
        forward = [math.sin(yaw), 0, math.cos(yaw)]
        close(record["forward"], forward, f"Manifest forward: {node}", "declaredForward")
        close(glb.forward(node), forward, f"GLB +Z forward: {node}", "nodeForward")
        if is_anchor:
            facing = record["facingNode"]
            expect(facing in glb.names, f"Missing facing node: {facing}", "nodeExists")
            if facing in glb.names:
                direction = [a-b for a, b in zip(glb.position(facing), actual)]
                close(normalized(direction), forward, f"Facing direction: {facing}", "facingDirection")
                expect(abs(math.sqrt(sum(x*x for x in direction))-0.5) <= EPS,
                       f"Facing node is not 0.5 m ahead: {facing}", "facingDistance")
            extras = glb.nodes[glb.names[node]].get("extras", {})
            for k, v in [("anchorId", record["id"]), ("contact", record["contact"]), ("navigable", record["navigable"])]:
                expect(extras.get(k) == v, f"GLB extras mismatch: {node}.{k}", "anchorExtras")
        elif "gltfBounds" in record:
            bounds = glb.bounds(node)
            for k in ("min", "max"):
                close(bounds[k], record["gltfBounds"][k], f"Object {node} bounds {k}", "objectBounds")

    anchors = {a["id"]: a for a in manifest["anchors"]}
    expect(len(anchors) == len(manifest["anchors"]), "Duplicate interaction IDs", "anchorIDs")
    walking = {w["name"]: w for w in walk}
    expect(len(walking) == len(walk), "Duplicate walking names", "walkingSidecar")
    navigable = {a["id"].lower() for a in manifest["anchors"] if a["navigable"]}
    expect(set(walking) == navigable, "Walking names differ from navigable interaction IDs", "walkingSidecar")
    for name, w in walking.items():
        a = anchors.get(name.upper())
        if not a:
            continue
        close([w["x"], w["z"]], [a["sdkWorldPosition"][0], a["sdkWorldPosition"][2]],
              f"Walking point {name}", "walkingSidecar")
        b = meta["bounds"]
        expect(b["minX"] <= w["x"] <= b["maxX"] and b["minZ"] <= w["z"] <= b["maxZ"],
               f"Walking point outside bounds: {name}", "walkingBounds")
    edges = {tuple(sorted(e)) for e in manifest["navigation"]["edges"]}
    walking_edges = set()
    for name, w in walking.items():
        for link in w.get("links", []):
            expect(link in walking, f"Unknown walking link: {name}->{link}", "walkingLinks")
            expect(name in walking.get(link, {}).get("links", []), f"Nonreciprocal walking link: {name}->{link}", "walkingLinks")
            walking_edges.add(tuple(sorted((name.upper(), link.upper()))))
    expect(edges == walking_edges, "Manifest and walking graph edges differ", "walkingLinks")
    expect("SPAWN" in anchors and "spawn" in walking, "SPAWN must be navigable", "graphConnectivity")
    reached, todo = set(), ["SPAWN"]
    while todo:
        current = todo.pop()
        if current in reached:
            continue
        reached.add(current)
        for edge in edges:
            if current in edge:
                todo.extend(x for x in edge if x not in reached)
    expect(reached == {x.upper() for x in navigable}, "Navigation graph is disconnected", "graphConnectivity")
    radius = manifest["navigation"]["agentRadius"]
    collisions = []
    for obstacle in manifest["navigation"].get("obstacles", []):
        node = obstacle["node"]
        expect(node in glb.names, f"Missing obstacle node: {node}", "navigationBounds")
        if node not in glb.names:
            continue
        bounds = glb.bounds(node)
        for k in ("min", "max"):
            close(bounds[k], obstacle["gltfBounds"][k], f"Obstacle {node} bounds {k}", "navigationBounds")
        for edge in sorted(edges):
            if all(a in anchors and anchors[a]["node"] in glb.names for a in edge):
                p, q = (glb.position(anchors[a]["node"]) for a in edge)
                if segment_hits_expanded_aabb(p, q, bounds, radius):
                    collisions.append({"edge": list(edge), "obstacle": node})
    expect(not collisions, f"Navigation intersects expanded obstacles: {collisions}", "edgeClearance")

    rendering = manifest["rendering"]
    expect(cutaway["groups"] == rendering["cutawayGroups"], "Cutaway groups differ between sidecar and manifest", "cutawaySidecar")
    expect(cutaway["alwaysVisibleNodes"] == rendering["alwaysVisibleNodes"], "Always-visible list differs", "cutawaySidecar")
    for node in cutaway["alwaysVisibleNodes"]:
        expect(node in glb.names, f"Missing always-visible node: {node}", "cutawayNodes")
    owners = set()
    protected = set()
    for node in cutaway["alwaysVisibleNodes"]:
        if node in glb.names:
            protected |= glb.descendants(glb.names[node])
    for group in cutaway["groups"]:
        node = group["node"]
        expect(node in glb.names, f"Missing cutaway group: {node}", "cutawayNodes")
        if node not in glb.names:
            continue
        descendants = glb.descendants(glb.names[node])
        renderables = {glb.nodes[i].get("name") for i in descendants if "mesh" in glb.nodes[i]}
        declared = set(group["renderableNodes"])
        expect(renderables == declared, f"Cutaway renderables mismatch: {node}", "cutawayRenderables")
        expect(not (owners & renderables), f"Cutaway groups overlap: {node}", "cutawayDisjoint")
        expect(not (descendants & protected), f"Cutaway group contains protected node: {node}", "cutawayDisjoint")
        owners |= renderables
    for image in glb.doc.get("images", []):
        expect("bufferView" in image and "uri" not in image, "GLB image is not embedded", "embeddedTextures")
    primitives = [p for mesh in glb.doc.get("meshes", []) for p in mesh["primitives"]]
    triangles = sum(glb.doc["accessors"][p["indices"]]["count"] // 3 for p in primitives if p.get("mode", 4) == 4 and "indices" in p)
    return {"status": "PASS" if not errors else "FAIL", "asset": "talkshow.glb",
            "sha256": hashlib.sha256(glb.raw).hexdigest(), "byteLength": len(glb.raw),
            "counts": {"sceneNodes": len(glb.world), "meshes": len(glb.doc.get("meshes", [])),
                       "primitives": len(primitives), "triangles": triangles, "materials": len(glb.doc.get("materials", [])),
                       "interactionAnchors": len(anchors), "navigableAnchors": len(walking), "edges": len(edges)},
            "toleranceMeters": EPS, "agentRadiusMeters": radius, "checks": dict(checks),
            "navigationCollisions": collisions, "errors": list(dict.fromkeys(errors)),
            "limitations": ["Static graph paths are checked only against declared obstacle meshes; arbitrary movement and dynamic collision are not simulated.",
                            "No Android/Filament device rendering or avatar-specific pose fitting was performed."]}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--asset-dir", type=Path, default=ROOT / "assets/talkshow")
    parser.add_argument("--update-bounds", action="store_true", help="Refresh table/microphone and separate table-leg bounds from the GLB")
    args = parser.parse_args()
    if args.update_bounds:
        update_bounds(args.asset_dir)
    result = validate(args.asset_dir)
    (args.asset_dir / "validation.json").write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    lines = [f"Talkshow validation: {result['status']}", f"GLB SHA-256: {result['sha256']}",
             f"Counts: {json.dumps(result['counts'])}", f"Coordinate tolerance: {EPS} m; navigation radius: {result['agentRadiusMeters']} m"]
    lines += [f"ERROR: {e}" for e in result["errors"]]
    lines += [f"LIMITATION: {w}" for w in result["limitations"]]
    (args.asset_dir / "validation.txt").write_text("\n".join(lines) + "\n", encoding="utf-8")
    print("\n".join(lines))
    return 0 if result["status"] == "PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())
