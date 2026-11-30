#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""FWA-8: read-only scan of the pack's mod jars for everything that touches Iroh's block-animation targets.

Reports (nothing is written, no jar is modified, no game is launched):
  1. every mixin class (config -> class, nested jars to depth 2) that targets one of the FWA target classes
     (ChestLidController, the four block-entity renderers, ClientLevel, LevelChunk, the door/gate/lever/lantern/chain
     blocks, the block-entity dispatcher ...), with the target methods it names (refmap-resolved or by name);
  2. every class entry that mentions `fr/madu59/fwa` (the stock Fancy World Animations API);
  3. every block/renderer class that extends a vanilla animated class (DoorBlock, TrapDoorBlock, FenceGateBlock,
     LanternBlock, ChainBlock, ...): which modded blocks the class-first classification catches.

Usage: python3 -I tools/anim_compat_scan.py [--mods DIR] [--md]
Names are shown as Mojang names when the loom mappings file exists, intermediary otherwise.
"""
import glob, io, json, os, re, struct, sys, zipfile, collections

MODS = os.path.expanduser("~/.local/share/atlauncher/instances/Vulkan/mods")
MD = False
a = sys.argv[1:]
while a:
    x = a.pop(0)
    if x == "--mods": MODS = a.pop(0)
    elif x == "--md": MD = True

TARGETS = {  # mojang class -> methods of interest (empty = any)
    "net/minecraft/world/level/block/entity/ChestLidController": {"getOpenness"},
    "net/minecraft/client/renderer/blockentity/ChestRenderer": set(),
    "net/minecraft/client/renderer/blockentity/ShulkerBoxRenderer": set(),
    "net/minecraft/client/renderer/blockentity/BellRenderer": set(),
    "net/minecraft/client/renderer/blockentity/LecternRenderer": set(),
    "net/minecraft/client/renderer/blockentity/BlockEntityRenderDispatcher": set(),
    "net/minecraft/client/multiplayer/ClientLevel": {"sendBlockUpdated", "setBlocksDirty"},
    "net/minecraft/world/level/chunk/LevelChunk": {"replaceWithPacketData", "setBlockState"},
    "net/minecraft/client/multiplayer/ClientPacketListener": {"handleBlockUpdate", "handleChunkBlocksUpdate", "handleLevelChunkWithLight"},
    "net/minecraft/client/renderer/block/BlockRenderDispatcher": set(),
    "net/minecraft/client/renderer/block/ModelBlockRenderer": set(),
    "net/minecraft/world/level/block/DoorBlock": set(),
    "net/minecraft/world/level/block/TrapDoorBlock": set(),
    "net/minecraft/world/level/block/FenceGateBlock": set(),
    "net/minecraft/world/level/block/LeverBlock": set(),
    "net/minecraft/world/level/block/LanternBlock": set(),
    "net/minecraft/world/level/block/ChainBlock": set(),
    "net/minecraft/world/level/block/ChestBlock": set(),
    "net/minecraft/world/level/block/BellBlock": set(),
    "net/minecraft/world/level/block/LecternBlock": set(),
    "net/minecraft/world/level/block/ShulkerBoxBlock": set(),
}
# vanilla block classes whose subclasses the class-first classification adopts
ANIM_SUPERS = ["DoorBlock", "TrapDoorBlock", "FenceGateBlock", "LeverBlock", "ButtonBlock", "LanternBlock", "ChainBlock",
               "ChestBlock", "ShulkerBoxBlock", "BellBlock", "LecternBlock", "CampfireBlock", "ComposterBlock"]

CM, MM = {}, collections.defaultdict(dict)  # intermediary class -> named ; intermediary class -> {inter method: named}
for tiny in glob.glob(os.path.expanduser("~/.gradle/caches/fabric-loom/1.21.1/*/mappings.tiny"))[:1]:
    cur = None
    for l in open(tiny):
        if l.startswith("c\t"):
            p = l.rstrip("\n").split("\t"); cur = p[2]; CM[p[2]] = p[3]
        elif l.startswith("\tm\t") and cur:
            p = l.rstrip("\n").split("\t")
            if len(p) >= 6: MM[cur][p[4]] = p[5]
NAMED2INTER = {v: k for k, v in CM.items()}
def disp(c): return CM.get(c, c)

def utf8s(data):
    """Utf8 constants of a class file (minimal constant-pool walk)."""
    if data[:4] != b"\xca\xfe\xba\xbe": return []
    n = struct.unpack(">H", data[8:10])[0]; i = 10; out = []; k = 1
    while k < n:
        t = data[i]
        if t == 1:
            ln = struct.unpack(">H", data[i + 1:i + 3])[0]
            out.append(data[i + 3:i + 3 + ln].decode("utf-8", "replace")); i += 3 + ln
        elif t in (3, 4, 9, 10, 11, 12, 17, 18): i += 5
        elif t in (5, 6): i += 9; k += 1
        elif t in (7, 8, 16, 19, 20): i += 3
        elif t == 15: i += 4
        else: return out
        k += 1
    return out


def mixin_targets(data):
    """Targets named by the class-level @Mixin annotation: internal class names (value=..., targets=...)."""
    if data[:4] != b"\xca\xfe\xba\xbe": return []
    n = struct.unpack(">H", data[8:10])[0]; i = 10; pool = {}; k = 1
    while k < n:
        t = data[i]
        if t == 1:
            ln = struct.unpack(">H", data[i + 1:i + 3])[0]; pool[k] = data[i + 3:i + 3 + ln].decode("utf-8", "replace"); i += 3 + ln
        elif t in (3, 4, 9, 10, 11, 12, 17, 18): i += 5
        elif t in (5, 6): i += 9; k += 1
        elif t in (7, 8, 16, 19, 20): i += 3
        elif t == 15: i += 4
        else: return []
        k += 1
    i += 6
    ni = struct.unpack(">H", data[i:i + 2])[0]; i += 2 + 2 * ni
    for _ in range(2):  # fields, methods
        cnt = struct.unpack(">H", data[i:i + 2])[0]; i += 2
        for _ in range(cnt):
            i += 6; ac = struct.unpack(">H", data[i:i + 2])[0]; i += 2
            for _ in range(ac):
                ln = struct.unpack(">I", data[i + 2:i + 6])[0]; i += 6 + ln
    ac = struct.unpack(">H", data[i:i + 2])[0]; i += 2
    out = []
    def elem(i):
        tag = chr(data[i]); i += 1
        if tag in "BCDFIJSZs": return i + 2, []
        if tag == "e": return i + 4, []
        if tag == "c":
            return i + 2, [pool.get(struct.unpack(">H", data[i:i + 2])[0], "")]
        if tag == "@":
            i += 2; np = struct.unpack(">H", data[i:i + 2])[0]; i += 2
            for _ in range(np): i += 2; i, _r = elem(i)
            return i, []
        if tag == "[":
            c = struct.unpack(">H", data[i:i + 2])[0]; i += 2; r = []
            for _ in range(c): i, x = elem(i); r += x
            return i, r
        return i, []
    for _ in range(ac):
        name = pool.get(struct.unpack(">H", data[i:i + 2])[0], ""); ln = struct.unpack(">I", data[i + 2:i + 6])[0]; j = i + 6; i = j + ln
        if not name.startswith("Runtime"): continue
        na = struct.unpack(">H", data[j:j + 2])[0]; j += 2
        for _ in range(na):
            ty = pool.get(struct.unpack(">H", data[j:j + 2])[0], ""); np = struct.unpack(">H", data[j + 2:j + 4])[0]; j += 4
            for _ in range(np):
                en = pool.get(struct.unpack(">H", data[j:j + 2])[0], ""); j += 2
                # string-valued `targets` use 's' elements: read them directly
                tag = chr(data[j])
                if tag == "[":
                    c = struct.unpack(">H", data[j + 1:j + 3])[0]; jj = j + 3
                    for _ in range(c):
                        if chr(data[jj]) == "s" and ty.endswith("/Mixin;") and en == "targets":
                            out.append(pool.get(struct.unpack(">H", data[jj + 1:jj + 3])[0], "").replace(".", "/"))
                        jj, x = elem(jj)
                        if ty.endswith("/Mixin;") and en == "value": out += [y[1:-1] if y.startswith("L") else y for y in x]
                    j = jj
                else:
                    jj, x = elem(j)
                    if ty.endswith("/Mixin;") and en == "value": out += [y[1:-1] if y.startswith("L") else y for y in x]
                    j = jj
    return out

def super_of(data):
    """(this_class, super_class) internal names of a class file."""
    n = struct.unpack(">H", data[8:10])[0]; i = 10; pool = {}; k = 1
    while k < n:
        t = data[i]
        if t == 1:
            ln = struct.unpack(">H", data[i + 1:i + 3])[0]; pool[k] = ("u", data[i + 3:i + 3 + ln].decode("utf-8", "replace")); i += 3 + ln
        elif t == 7: pool[k] = ("c", struct.unpack(">H", data[i + 1:i + 3])[0]); i += 3
        elif t in (3, 4, 9, 10, 11, 12, 17, 18): i += 5
        elif t in (5, 6): i += 9; k += 1
        elif t in (8, 16, 19, 20): i += 3
        elif t == 15: i += 4
        else: return None, None
        k += 1
    i += 2  # access
    this, sup = struct.unpack(">HH", data[i:i + 4])
    nm = lambda x: pool[pool[x][1]][1] if x in pool and pool[x][0] == "c" else None
    return nm(this), nm(sup)

def walk(zf, label, depth=0):
    yield label, zf
    if depth >= 2: return
    for n in zf.namelist():
        if n.endswith(".jar"):
            try:
                with zipfile.ZipFile(io.BytesIO(zf.read(n))) as inner:
                    yield from walk(inner, label + "!" + os.path.basename(n), depth + 1)
            except Exception:
                pass

def mixin_configs(zf):
    out = []
    try:
        fm = json.loads(zf.read("fabric.mod.json"))
    except Exception:
        return out
    for m in fm.get("mixins", []):
        out.append(m if isinstance(m, str) else m.get("config"))
    return [c for c in out if c]

hits, fwa, subs = [], [], collections.defaultdict(list)
SUPER, WHERE = {}, {}
for jar in sorted(glob.glob(MODS + "/*.jar")):
    try:
        z = zipfile.ZipFile(jar)
    except Exception:
        continue
    with z:
        for label, zf in walk(z, os.path.basename(jar)):
            names = set(zf.namelist())
            # 2. fwa API references: any class entry or resource mentioning fr/madu59/fwa
            for n in names:
                if n.endswith(".class") or n.endswith(".json"):
                    try: d = zf.read(n)
                    except Exception: continue
                    if b"fr/madu59/fwa" in d or b"fr.madu59.fwa" in d: fwa.append((label, n))
            # 1. mixins
            for cfg in mixin_configs(zf):
                if cfg not in names: continue
                try: cj = json.loads(zf.read(cfg))
                except Exception: continue
                pkg = cj.get("package", "").replace(".", "/")
                refmap = {}
                if cj.get("refmap") and cj["refmap"] in names:
                    try: refmap = json.loads(zf.read(cj["refmap"])).get("mappings", {})
                    except Exception: pass
                for key in ("mixins", "client", "server"):
                    for m in cj.get(key) or []:
                        if not isinstance(m, str): continue
                        path = f"{pkg}/{m.replace('.', '/')}.class"
                        if path not in names: continue
                        data = zf.read(path)
                        us = utf8s(data)
                        blob = "\n".join(us)
                        mt = set(mixin_targets(data))
                        for tgt, meths in TARGETS.items():
                            inter = NAMED2INTER.get(tgt, tgt)
                            if inter not in mt and tgt not in mt: continue
                            found = set()
                            for mm in (meths or set()):
                                if mm in blob: found.add(mm)
                            for im, nm in MM.get(inter, {}).items():
                                if meths and nm not in meths: continue
                                if im in blob: found.add(nm)
                            if not meths:  # any: show the method names the mixin resolved through its refmap
                                for k, v in refmap.get(path[:-6].replace("/", "."), {}).items():
                                    found.add(k.split("(")[0].replace("method_", "m_")[:60])
                            if meths and not found:
                                # class targeted but not by a method of interest: still worth noting once
                                found.add("(other methods)")
                            hits.append((label, f"{pkg}/{m}".replace("/", "."), tgt.rsplit("/", 1)[-1], sorted(found)))
            # 3. subclasses of vanilla animated block classes
            for n in names:
                if not n.endswith(".class") or n.startswith("META-INF"): continue
                if "mixin" in n.lower(): continue
                try: d = zf.read(n)
                except Exception: continue
                this, sup = super_of(d) if d[:4] == b"\xca\xfe\xba\xbe" else (None, None)
                if not sup: continue
                SUPER[this] = sup; WHERE[this] = label

for cls in SUPER:
    c, depth = SUPER[cls], 0
    while c and depth < 12:
        sn = disp(c).rsplit("/", 1)[-1]
        if c.startswith(("net/minecraft/", "com/mojang/")) or c in CM:
            if sn in ANIM_SUPERS: subs[WHERE[cls]].append((cls, sn))
            break
        c = SUPER.get(c); depth += 1
def p(s=""): print(s)
if MD:
    p("| jar | mixin class | target | methods |"); p("|---|---|---|---|")
    for h in hits: p(f"| {h[0]} | {h[1]} | {h[2]} | {', '.join(h[3])} |")
else:
    p("== 1. mixins on FWA targets ==")
    for h in hits: p(f"{h[0]}\t{h[1]}\t{h[2]}\t{','.join(h[3])}")
    if not hits: p("(none)")
p()
p("== 2. fr/madu59/fwa references ==")
for f in fwa: p("\t".join(f))
if not fwa: p("(none)")
p()
p("== 3. block subclasses of vanilla animated classes (class-first classification) ==")
for lab, lst in sorted(subs.items()):
    p(f"{lab}: " + ", ".join(f"{t.rsplit('/', 1)[-1]}<{s}" for t, s in sorted(set(lst))[:40]) + (" ..." if len(set(lst)) > 40 else ""))
if not subs: p("(none)")
