#!/usr/bin/env python3
"""从交付包的 jar 离线生成 CycloneDX SBOM（不依赖 trivy / 网络 / 漏洞库）。

为什么需要它：
  trivy 生成组件 SBOM 必须先初始化漏洞库（vuln scanner 复用其依赖解析），
  而漏洞库要从 ghcr.io / mirror.gcr.io 拉，受限网络下拉不到。
  但交付包的 6 个 Spring Boot fat jar 内部 `BOOT-INF/lib/*.jar` 本身就是完整依赖清单，
  每个 lib jar 的 `META-INF/maven/<g>/<a>/pom.properties` 有 groupId/artifactId/version。
  ⇒ 组件 SBOM 可以完全离线产出；**CVE 匹配仍然需要漏洞库，本脚本不产出 CVE**。

边界（必须如实告知使用方）：
  - 本脚本只产出「组件清单」，不产出漏洞结论。
  - 无 pom.properties 的 jar（本项目自身模块、被裁剪的 starter）退化为文件名解析，
    group 缺失，该组件 properties 里标记 `groupIdInferred=true`（metadata 另记推断计数）。
"""
import argparse
import hashlib
import io
import json
import os
import re
import sys
import uuid
import zipfile
from datetime import datetime, timezone

TOOL_NAME = "gen-jar-sbom"
TOOL_VERSION = "1.0.0"

# 文件名形如 name-1.2.3.jar / name-1.2.3-SNAPSHOT.jar / name-1.2.3-SNAPSHOT-all.jar
NAME_VER_RE = re.compile(r"^(?P<name>.+?)-(?P<ver>\d+(?:\.\d+)*(?:[-.][A-Za-z0-9_.]+)*)$")


def parse_pom_props(raw):
    """解析 pom.properties（java properties 的极简子集）。"""
    out = {}
    for line in raw.splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        out[k.strip()] = v.strip()
    return out


def comp_from_pom(props):
    g = props.get("groupId")
    a = props.get("artifactId")
    v = props.get("version")
    if g and a and v:
        return {"group": g, "name": a, "version": v, "inferred": False}
    return None


def comp_from_filename(stem):
    m = NAME_VER_RE.match(stem)
    if not m:
        return None
    return {"group": None, "name": m.group("name"), "version": m.group("ver"), "inferred": True}


def inspect_jar_bytes(data, label):
    """从一个 jar 的字节内容里提取组件。

    返回 (self_component, deps)。

    三种打包形态都要覆盖：
      1. Spring Boot fat jar：依赖在 `BOOT-INF/lib/*.jar`，各自内含 pom.properties；
         自身 pom 在 `META-INF/maven/<自身>/...`。
      2. shade/uber jar（如 `-all.jar`）：类被展开、**没有** BOOT-INF/lib，
         但**每个被 shade 的依赖都留下** `META-INF/maven/<g>/<a>/pom.properties`。
         ⚠️ 只读第一个 pom.properties 会把这类 jar 的其余依赖全部漏掉
         （实测 nexus-core-2.78.1-SNAPSHOT-all.jar 有 118 个，漏检 117 个）。
      3. 普通 jar：通常只有自身一个 pom.properties。
    """
    deps = []
    try:
        z = zipfile.ZipFile(io.BytesIO(data))
    except Exception:
        return None, deps

    names = z.namelist()

    # ① 所有 META-INF/maven/**/pom.properties —— 这是 shade jar 唯一的依赖来源
    pom_comps = []
    for n in names:
        if n.startswith("META-INF/maven/") and n.endswith("pom.properties"):
            try:
                c = comp_from_pom(parse_pom_props(z.read(n).decode("utf-8", "replace")))
            except Exception:
                c = None
            if c:
                c["from"] = os.path.basename(label)
                pom_comps.append(c)

    # ② fat jar 的 BOOT-INF/lib
    libs = [n for n in names if n.startswith("BOOT-INF/lib/") and n.endswith(".jar")]
    for lib in libs:
        stem = os.path.splitext(os.path.basename(lib))[0]
        c = None
        try:
            inner = zipfile.ZipFile(io.BytesIO(z.read(lib)))
            for n in inner.namelist():
                if n.endswith("pom.properties"):
                    c = comp_from_pom(parse_pom_props(inner.read(n).decode("utf-8", "replace")))
                    if c:
                        break
        except Exception:
            c = None
        if c is None:
            c = comp_from_filename(stem)
        if c:
            c["from"] = os.path.basename(label)
            deps.append(c)

    # ③ 自身组件：从文件名解析出 name，在 pom_comps 里找同名 artifactId
    stem = os.path.splitext(os.path.basename(label))[0]
    by_name = comp_from_filename(stem)
    self_c = None
    if by_name:
        for c in pom_comps:
            if c["name"] == by_name["name"]:
                self_c = {"group": c["group"], "name": c["name"], "version": c["version"], "inferred": False}
                break
    if self_c is None and pom_comps:
        # 文件名匹配不上（版本后缀被改过等），退化为 pom_comps 第一个
        c = pom_comps[0]
        self_c = {"group": c["group"], "name": c["name"], "version": c["version"], "inferred": False}
    if self_c is None:
        self_c = by_name

    # ④ 依赖 = pom_comps（排除自身）+ BOOT-INF/lib 组件
    for c in pom_comps:
        if self_c and c["name"] == self_c["name"] and c["version"] == self_c["version"]:
            continue
        deps.append(c)

    return self_c, deps


def make_component(c, jar_name=None):
    name = c["name"]
    ver = c["version"]
    grp = c.get("group")
    comp = {"type": "library", "name": name, "version": ver}
    if grp:
        comp["group"] = grp
        comp["purl"] = f"pkg:maven/{grp}/{name}@{ver}"
    else:
        comp["purl"] = f"pkg:generic/{name}@{ver}"
    props = []
    if c.get("inferred"):
        props.append({"name": "groupIdInferred", "value": "true"})
    if jar_name:
        props.append({"name": "bundledIn", "value": jar_name})
    if props:
        comp["properties"] = props
    return comp


def main():
    ap = argparse.ArgumentParser(description="从交付包 jar 离线生成 CycloneDX SBOM")
    ap.add_argument("bundle_dir", help="交付包目录（含 jars/）")
    ap.add_argument("--out", required=True, help="输出 JSON 路径")
    ap.add_argument("--name", default="nexuschain-delivery-bundle", help="BOM 主体名")
    ap.add_argument("--version", default=None, help="BOM 主体版本（默认读 manifest.json chartVersion）")
    args = ap.parse_args()

    bundle = os.path.abspath(args.bundle_dir)
    jars_dir = os.path.join(bundle, "jars")
    if not os.path.isdir(jars_dir):
        print(f"找不到 jars 目录: {jars_dir}", file=sys.stderr)
        return 2

    # 主体版本：优先 manifest.json
    ver = args.version
    if not ver:
        mf = os.path.join(bundle, "manifest.json")
        if os.path.isfile(mf):
            try:
                ver = json.load(open(mf, encoding="utf-8")).get("chartVersion")
            except Exception:
                ver = None
    ver = ver or "unknown"

    jar_files = sorted(f for f in os.listdir(jars_dir) if f.endswith(".jar"))
    if not jar_files:
        print(f"jars 目录为空: {jars_dir}", file=sys.stderr)
        return 2

    seen = {}
    roots = []
    n_with_deps = 0
    for jf in jar_files:
        p = os.path.join(jars_dir, jf)
        with open(p, "rb") as fh:
            data = fh.read()
        self_c, deps = inspect_jar_bytes(data, jf)
        if deps:
            n_with_deps += 1
        if self_c:
            comp = make_component(self_c)
            comp["type"] = "application"
            comp["hashes"] = [{
                "alg": "SHA-256",
                "content": hashlib.sha256(data).hexdigest(),
            }]
            roots.append(comp)
        for d in deps:
            key = (d.get("group") or "", d["name"], d["version"])
            if key not in seen:
                seen[key] = make_component(d, d.get("from"))
        print(f"  {jf}: 自身={'OK' if self_c else 'NONE'}, 依赖={len(deps)}")

    components = sorted(seen.values(), key=lambda c: (c.get("group") or "", c["name"], c["version"]))
    inferred = sum(1 for c in components if any(p["name"] == "groupIdInferred" for p in c.get("properties", [])))

    bom = {
        "bomFormat": "CycloneDX",
        "specVersion": "1.6",
        "serialNumber": f"urn:uuid:{uuid.uuid4()}",
        "version": 1,
        "metadata": {
            "timestamp": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "tools": {
                "components": [{
                    "type": "application",
                    "name": TOOL_NAME,
                    "version": TOOL_VERSION,
                }]
            },
            "component": {
                "type": "application",
                "name": args.name,
                "version": ver,
            },
            "properties": [
                {"name": "sbom:generator", "value": f"{TOOL_NAME} {TOOL_VERSION}（离线，基于 jar 内 pom.properties）"},
                {"name": "sbom:scope", "value": "components-only"},
                {"name": "sbom:cve", "value": "not-included（需漏洞库，本脚本不产出）"},
                {"name": "sbom:jarsScanned", "value": str(len(jar_files))},
                {"name": "sbom:jarsWithDeps", "value": str(n_with_deps)},
                {"name": "sbom:components", "value": str(len(components))},
                {"name": "sbom:groupIdInferred", "value": str(inferred)},
            ],
        },
        "components": roots + components,
    }

    os.makedirs(os.path.dirname(os.path.abspath(args.out)) or ".", exist_ok=True)
    with open(args.out, "w", encoding="utf-8") as fh:
        json.dump(bom, fh, ensure_ascii=False, indent=2)
        fh.write("\n")

    print()
    print(f"jar 扫描 {len(jar_files)} 个（含依赖 {n_with_deps} 个）")
    print(f"组件 {len(components)} 个（groupId 靠文件名推断 {inferred} 个）")
    print(f"输出 {args.out} ({os.path.getsize(args.out)} bytes)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
