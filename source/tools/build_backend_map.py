#!/usr/bin/env python3
import argparse
import datetime
import html
import json
import re
import subprocess
import textwrap
from collections import defaultdict
from pathlib import Path
from string import Template

ROOT = Path(__file__).resolve().parents[1]
JSON_PATH = ROOT / "docs" / "backend-map.json"
HTML_PATH = ROOT / "docs" / "backend-map.html"
CONNECTORS = [
    "App.java", "JcefApp.java", "JcefBridgeHost.java", "JcefLauncher.java",
    "Launcher.java", "WebHost.java", "bridge/Bridge.java",
    "bridge/BridgeHost.java", "bridge/FxBridgeHost.java",
]
TYPE_RE = re.compile(r"\b(class|interface|record|enum)\s+([A-Za-z_$][\w$]*)")
DARK = {"model": "#6EA8FE", "services": "#34D3A5", "engine": "#F5B544", "bridge": "#B794F6", "errors": "#FF6B7A"}
TESTS = [
    ("WindowStateTest", "WindowState geometry validation and persistence."),
    ("DatasetTest", "Engine and CsvParser against the ten-row acceptance dataset."),
    ("InputTypeWireTest", "InputType wire parsing and Engine type detection."),
    ("ParityTest", "Engine results against Rust golden outputs."),
    ("AiParserPromptTest", "AiParser, AiPrompt, and AiService.payloadHash."),
    ("AiServiceTest", "AiService failover, settings, status, and caching."),
    ("BatchRegistryTest", "BatchRegistry and CancellationToken cancellation semantics."),
    ("EngineConcurrencyTest", "Engine limits, item isolation, and callback ordering."),
    ("EngineTest", "Engine batch delivery and cooperative cancellation."),
    ("InvariantsTest", "ItemResult and Engine NotVerified output invariants."),
    ("VerdictCacheTest", "VerdictCache replay, expiry, eviction, and NotVerified entries."),
    ("CsvParserTest", "CsvParser dialects, malformed rows, limits, BOMs, and blank lines."),
    ("UrlRulesTest", "UrlRules and UrlInspector URL heuristic behavior."),
]
GLOSSARY = [
    ("Heuristic", "A local rule that assigns points to a warning sign."),
    ("Verdict", "The assessed risk or a separate NotVerified outcome."),
    ("NotVerified", "The scanner could not assess input; it never means Low risk."),
    ("IPC", "Inter-process communication; here, JSON messages between Java and JavaScript."),
    ("Virtual thread", "A lightweight Java thread suited to waiting and concurrent batch work."),
    ("Semaphore", "A permit counter that limits active batch items."),
    ("Completion service", "A queue that returns finished tasks in completion order."),
    ("LRU cache", "A bounded cache that evicts the least recently used entry."),
    ("TTL", "Time to live; cached verdicts expire after ten minutes."),
    ("Coalescing", "Replacing queued progress snapshots with the newest snapshot."),
]


def source_files():
    files = sorted((ROOT / "core/src/main").rglob("*.java"))
    app = ROOT / "app/src/main/java/com/dac/threatdetector/app"
    return files + [app / name for name in CONNECTORS]


def without_comments(text):
    text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    return re.sub(r"//[^\n]*", "", text)


def discover_types(path):
    text = without_comments(path.read_text(encoding="utf-8"))
    masked = re.sub(r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'', '""', text)
    package = re.search(r"\bpackage\s+([\w.]+)\s*;", text).group(1)
    declarations = []
    for match in TYPE_RE.finditer(masked):
        opening = masked.find("{", match.end())
        semicolon = masked.find(";", match.end())
        if opening < 0 or 0 <= semicolon < opening:
            continue
        depth, end = 0, opening
        for index in range(opening, len(masked)):
            if masked[index] == "{":
                depth += 1
            elif masked[index] == "}":
                depth -= 1
                if depth == 0:
                    end = index + 1
                    break
        declarations.append([match.start(), end, match.group(1), match.group(2)])
    found = []
    for start, end, kind, simple in declarations:
        parents = [item for item in declarations if item[0] < start and end <= item[1]]
        parent = max(parents, key=lambda item: item[0]) if parents else None
        name = (parent[4] + "." if parent else "") + simple
        declarations[declarations.index([start, end, kind, simple])].append(name)
        found.append((name, kind, package))
    return found


def type_inventory():
    result = {}
    for path in source_files():
        for name, kind, package in discover_types(path):
            result[name] = {"kind": kind, "package": package, "path": path}
    return result


def method_name(sig):
    if sig.startswith("plus ") or sig.endswith("(record components)"):
        return None
    before = sig.split("(", 1)[0].strip()
    return before.split()[-1].split(".")[-1]


def check(data):
    errors = []
    inventory = type_inventory()
    classes = {item["name"]: item for item in data["classes"]}
    for path in source_files():
        if path.stem not in classes:
            errors.append(f"missing file class: {path.relative_to(ROOT)}")
    for name, info in inventory.items():
        if name not in classes:
            errors.append(f"missing type: {name} in {info['path'].name}")
    for name, item in classes.items():
        if name not in inventory:
            errors.append(f"unknown class: {name}")
            continue
        text = without_comments(inventory[name]["path"].read_text(encoding="utf-8"))
        for method in item["methods"]:
            method_name_value = method_name(method["sig"])
            if method_name_value and not re.search(r"\b" + re.escape(method_name_value) + r"\s*\(", text):
                errors.append(f"missing method: {name}.{method_name_value}")
        descriptions = [item["role"]] + [m["what"] for m in item["methods"]]
        descriptions += [f["what"] for f in item["fields"]]
        for description in descriptions:
            if len(description.split()) > 20:
                errors.append(f"description over 20 words: {name}: {description}")
    for flow in data["flows"].values():
        for step in flow:
            if len(step["what"].split()) > 20:
                errors.append(f"flow description over 20 words: {step}")
    for sentence in data["concurrency"]:
        if len(sentence.split()) > 20:
            errors.append(f"concurrency sentence over 20 words: {sentence}")
    for builtin in data["builtins"]:
        if len(builtin["what"].split()) > 20:
            errors.append(f"builtin description over 20 words: {builtin['fn']}")
    if errors:
        print("CHECK FAILED")
        print("\n".join(errors))
        return 1
    methods = sum(len(item["methods"]) for item in data["classes"])
    print(f"CHECK OK: {len(source_files())} files, {len(inventory)} types, {methods} method rows, {len(data['builtins'])} built-ins")
    return 0


def esc(value):
    return html.escape(str(value), quote=True)


def ident(name):
    return "class-" + re.sub(r"[^a-z0-9]+", "-", name.lower()).strip("-")


def layer_color(layer):
    return f"var(--layer-{layer})"


def svg_open(title, width, height):
    return (f'<svg viewBox="0 0 {width} {height}" role="img" aria-labelledby="{title[0]}" '
            f'xmlns="http://www.w3.org/2000/svg"><title id="{title[0]}">{esc(title[1])}</title>'
            '<defs>' + "".join(
                f'<marker id="arrow-{layer}" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">'
                f'<path d="M 0 0 L 10 5 L 0 10 z" fill="{DARK[layer]}"/></marker>'
                for layer in DARK) +
            '<marker id="arrow-muted" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">'
            '<path d="M 0 0 L 10 5 L 0 10 z" fill="#9AA8A0"/></marker></defs>')


def split_label(name, limit=23):
    if len(name) <= limit:
        return [name]
    cut = name.rfind(".", 0, limit + 1)
    if cut < 1:
        cut = limit
    return [name[:cut], name[cut:].lstrip(".")]


def big_picture(data):
    layers = [layer["id"] for layer in data["layers"]]
    ordered = [name for name in ("bridge", "engine", "services", "model", "errors") if name in layers]
    names = {layer["id"]: layer["name"] for layer in data["layers"]}
    top = {layer: [c["name"] for c in data["classes"] if c["layer"] == layer and "." not in c["name"]] for layer in ordered}
    arrows = [
        ("Bridge", "bridge", "Engine", "engine", "Bridge.call → Engine.analyzeItem"),
        ("Bridge", "bridge", "CsvParser", "services", "Bridge.analyzeCsv → CsvParser.parseCsvFile"),
        ("Engine", "engine", "Validator", "services", "Engine.analyzeItem → Validator.validateInput"),
        ("Engine", "engine", "UrlInspector", "services", "Engine.analyzeItem → UrlInspector.parse"),
        ("Engine", "engine", "UrlRules", "services", "Engine.analyzeItem → UrlRules.evaluate"),
        ("Engine", "engine", "MessageRules", "services", "Engine.analyzeItem → MessageRules.evaluate"),
        ("Engine", "engine", "Scorer", "services", "Engine.analyzeItem → Scorer.scoreHits"),
        ("Engine", "engine", "ItemResult", "model", "Engine.analyzeItem → new ItemResult"),
        ("Scorer", "services", "Verdict", "model", "Scorer.scoreHits → new Verdict.Assessed"),
        ("UrlRules", "services", "RuleHit", "model", "UrlRules.evaluate → new RuleHit"),
        ("UrlInspector", "services", "ThreatException", "errors", "UrlInspector.parse → ThreatException.malformedUrl"),
        ("ThreatException", "errors", "NotVerifiedReason", "model", "ThreatException.toNotVerifiedReason → NotVerifiedReason"),
    ]
    band = 70 + 19 * (len(arrows) + 1)
    row_h = 31
    height = band + 55 + max(len(v) for v in top.values()) * row_h + 30
    width = 1100
    col_w = width // len(ordered)
    out = [svg_open(("big-picture-title", "Backend layers, top-level classes, and twelve important calls"), width, height)]
    out.append('<text x="20" y="25" class="svg-title">Top-level classes; nested types appear in the class cards below</text>')
    centers = {layer: i * col_w + col_w / 2 for i, layer in enumerate(ordered)}
    for i, (source, sl, target, tl, title) in enumerate(arrows):
        y = 48 + i * 19
        x1, x2 = centers[sl], centers[tl]
        out.append(f'<path d="M{x1},{y} L{x2},{y}" class="arrow" style="stroke:{layer_color(sl)};marker-end:url(#arrow-{sl})"><title>{esc(title)}</title></path>')
        label_x = min(x1, x2) + 7
        out.append(f'<text x="{label_x}" y="{y-3}" class="svg-small">{esc(source)} → {esc(target)}</text>')
    y = 48 + len(arrows) * 19
    out.append(f'<path d="M{centers["engine"]},{y} L{centers["bridge"]},{y}" class="arrow dashed" marker-end="url(#arrow-muted)"><title>Engine sends EventSink callbacks to Bridge.Sink</title></path>')
    out.append(f'<text x="{centers["bridge"]+7}" y="{y-3}" class="svg-small">Engine → Bridge: events</text>')
    for i, layer in enumerate(ordered):
        x = i * col_w + 8
        out.append(f'<rect x="{x}" y="{band}" width="{col_w-16}" height="{height-band-12}" rx="8" class="layer-panel"/>')
        out.append(f'<text x="{x+10}" y="{band+23}" class="svg-title" style="fill:{layer_color(layer)}">{esc(names[layer])}</text>')
        for j, name in enumerate(top[layer]):
            y_box = band + 38 + j * row_h
            out.append(f'<a href="#{ident(name)}"><rect x="{x+7}" y="{y_box}" width="{col_w-30}" height="27" rx="8" class="class-box" style="stroke:{layer_color(layer)};fill:color-mix(in srgb,{layer_color(layer)} 12%,transparent)"/>')
            lines = split_label(name)
            start_y = y_box + (18 if len(lines) == 1 else 12)
            for k, line in enumerate(lines[:2]):
                out.append(f'<text x="{x+15}" y="{start_y+k*11}" class="svg-label">{esc(line)}</text>')
            out.append('</a>')
    out.append(f'<text x="20" y="{height-8}" class="svg-small">Solid = direct call   · · · Dashed = event or callback</text></svg>')
    return "".join(out)


def flow_svg(flow, title_id, title):
    lanes = ["Bridge", "Engine / Services", "Model"]
    width, height = max(1100, len(flow) * 150 + 30), 270
    out = [svg_open((title_id, title), width, height)]
    for i, lane in enumerate(lanes):
        y = 35 + i * 72
        out.append(f'<rect x="8" y="{y}" width="{width-16}" height="64" rx="8" class="lane"/>')
        out.append(f'<text x="18" y="{y+17}" class="svg-small">{lane}</text>')
    previous = None
    for i, step in enumerate(flow):
        who = step["who"]
        lane = 0 if who.startswith("Bridge") else (2 if who.startswith(("ItemResult", "Verdict")) else 1)
        x, y = 24 + i * 150, 44 + lane * 72
        if previous:
            px, py = previous
            out.append(f'<path d="M{px+126},{py+22} L{x-7},{y+22}" class="arrow" marker-end="url(#arrow-muted)"/>')
        out.append(f'<rect x="{x}" y="{y}" width="126" height="44" rx="8" class="flow-box"/>')
        out.append(f'<circle cx="{x+13}" cy="{y+13}" r="10" class="step-circle"/><text x="{x+13}" y="{y+17}" class="step-number">{step["n"]}</text>')
        label = who.split(".")[-1]
        for k, line in enumerate(textwrap.wrap(label, 18)[:2]):
            out.append(f'<text x="{x+28}" y="{y+17+k*13}" class="svg-label">{esc(line)}</text>')
        previous = (x, y)
    out.append('</svg>')
    return "".join(out)


def concurrency_svg():
    out = [svg_open(("concurrency-title", "Batch queue, bounded virtual-thread workers, and UI result stream"), 1100, 260)]
    boxes = [(30, 85, 190, "CSV rows", "services"), (340, 60, 330, "Virtual-thread worker pool", "engine"), (830, 85, 230, "Bridge outbox → page", "bridge")]
    for x, y, w, label, layer in boxes:
        out.append(f'<rect x="{x}" y="{y}" width="{w}" height="70" rx="8" class="class-box" style="stroke:{layer_color(layer)};fill:color-mix(in srgb,{layer_color(layer)} 12%,transparent)"/>')
        out.append(f'<text x="{x+w/2}" y="{y+31}" text-anchor="middle" class="svg-title">{label}</text>')
    out.append('<path d="M220,120 L330,120" class="arrow" marker-end="url(#arrow-muted)"/>')
    out.append('<path d="M670,120 L820,120" class="arrow" marker-end="url(#arrow-muted)"/>')
    out.append('<rect x="385" y="145" width="240" height="40" rx="8" class="flow-box"/><text x="505" y="170" text-anchor="middle" class="svg-label">Semaphore: 1–32 active items</text>')
    for i in range(4):
        out.append(f'<circle cx="{410+i*80}" cy="96" r="15" class="step-circle"/><text x="{410+i*80}" y="101" text-anchor="middle" class="step-number">{i+1}</text>')
    out.append('<path d="M505,60 C505,20 945,20 945,75" class="arrow dashed" marker-end="url(#arrow-muted)"/><text x="725" y="30" text-anchor="middle" class="svg-small">item, progress, batch callbacks</text>')
    out.append('<text x="30" y="225" class="svg-small">Cancel token stops new starts; running items finish or return BatchCancelled.</text></svg>')
    return "".join(out)


def render(data):
    classes = {c["name"]: c for c in data["classes"]}
    used_by = defaultdict(set)
    for item in data["classes"]:
        for target in item["uses"]:
            used_by[target].add(item["name"])
    inventory = type_inventory()
    sections = []
    first_by_layer = set()
    for layer in data["layers"]:
        cards = []
        for item in [c for c in data["classes"] if c["layer"] == layer["id"]]:
            uses = "".join(f'<a class="chip" href="#{ident(name)}">{esc(name)}</a>' for name in item["uses"] if name in classes) or '<span class="muted">None</span>'
            used = "".join(f'<a class="chip" href="#{ident(name)}">{esc(name)}</a>' for name in sorted(used_by[item["name"]]) if name in classes) or '<span class="muted">None</span>'
            fields = "" if not item["fields"] else '<div class="table-wrap"><table><thead><tr><th>Field</th><th>Type</th><th>Purpose</th></tr></thead><tbody>' + "".join(
                f'<tr><td><code>{esc(f["name"])}</code></td><td><code>{esc(f["type"])}</code></td><td>{esc(f["what"])}</td></tr>' for f in item["fields"]) + '</tbody></table></div>'
            methods = '<div class="table-wrap"><table><thead><tr><th>Method</th><th>What it does</th><th>Calls</th></tr></thead><tbody>' + "".join(
                f'<tr><td><code>{esc(m["sig"])}</code></td><td>{esc(m["what"])}</td><td>{"".join(f"<code>{esc(call)}</code>" for call in m["calls"]) or "—"}</td></tr>' for m in item["methods"]) + '</tbody></table></div>'
            source = inventory[item["name"]]["path"]
            lines = len(source.read_text(encoding="utf-8").splitlines())
            opened = " open" if layer["id"] not in first_by_layer else ""
            first_by_layer.add(layer["id"])
            search_parts = [item["name"], item["package"], item["role"]]
            for method in item["methods"]:
                search_parts.extend([method["sig"], method["what"], *method["calls"]])
                qualified = method_name(method["sig"])
                if qualified:
                    search_parts.append(item["name"] + "." + qualified)
            search = esc(" ".join(search_parts).lower())
            cards.append(f'<details class="card class-card" id="{ident(item["name"])}" data-layer="{layer["id"]}" data-search="{search}"{opened}>'
                         f'<summary><span><span class="kind">{esc(item["kind"])}</span> <strong>{esc(item["name"])}</strong></span><span class="summary-role">{esc(item["role"])}</span></summary>'
                         f'<div class="card-body"><p class="meta">{esc(item["package"])} · {esc(source.relative_to(ROOT))} · {lines} lines</p>'
                         f'<div class="chips"><b>Uses</b>{uses}</div><div class="chips"><b>Used by</b>{used}</div>{fields}{methods}</div></details>')
        sections.append(f'<h3 id="layer-{layer["id"]}" class="layer-heading" style="--layer:{layer_color(layer["id"])}">{esc(layer["name"])} <span>{len(cards)} types</span></h3>' + "".join(cards))
    libraries = defaultdict(list)
    for builtin in data["builtins"]:
        libraries[builtin["lib"]].append(builtin)
    builtin_html = "".join(f'<h3>{esc(lib)}</h3><div class="table-wrap"><table><thead><tr><th>Function</th><th>Where used</th><th>What it does</th></tr></thead><tbody>' + "".join(
        f'<tr><td><code>{esc(b["fn"])}</code></td><td>{"; ".join(f"<code>{esc(where)}</code>" for where in b["where"])}</td><td>{esc(b["what"])}</td></tr>' for b in rows) + '</tbody></table></div>' for lib, rows in libraries.items())
    flow_sections = ""
    for key, title, svg_id in [("single", "How one scan works", "single-flow-title"), ("batch", "How a CSV batch works", "batch-flow-title")]:
        steps = "".join(f'<li><code>{esc(step["who"])}</code><span>{esc(step["what"])}</span></li>' for step in data["flows"][key])
        flow_sections += f'<section id="{key}" class="section"><h2>{title}</h2><ol class="steps">{steps}</ol><div class="diagram">{flow_svg(data["flows"][key], svg_id, title + " swimlane")}</div></section>'
    nav_layers = "".join(f'<a class="nav-sub" href="#layer-{layer["id"]}">{esc(layer["name"])}</a>' for layer in data["layers"])
    legend = "".join(f'<span class="legend-item"><i style="--chip:{layer_color(layer["id"])}"></i>{esc(layer["name"])}</span>' for layer in data["layers"]) + '<span class="legend-item"><i style="--chip:var(--builtin)"></i>Built-in/library</span>'
    tests = "".join(f'<li><code>{esc(name)}</code> — {esc(desc)}</li>' for name, desc in TESTS)
    glossary = "".join(f'<li><b>{esc(term)}</b> — {esc(desc)}</li>' for term, desc in GLOSSARY)
    methods = sum(len(c["methods"]) for c in data["classes"])
    try:
        commit = subprocess.check_output(["git", "rev-parse", "--short", "HEAD"], cwd=ROOT.parent, text=True).strip()
    except Exception:
        commit = "unknown"
    template = Template(r'''<!doctype html>
<html lang="en" data-theme="dark"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Threat Detector — Java Backend Map</title><style>
:root{--bg:#0B0F0D;--surface:#121815;--surface-2:#18201C;--border:#26312B;--text:#E8EEEA;--muted:#9AA8A0;--faint:#6B7A72;--accent:#2EC4A0;--layer-model:#6EA8FE;--layer-services:#34D3A5;--layer-engine:#F5B544;--layer-bridge:#B794F6;--layer-errors:#FF6B7A;--builtin:#9AA8A0;color-scheme:dark}
html[data-theme="light"]{--bg:#F6F8F7;--surface:#FFFFFF;--surface-2:#EEF2F0;--border:#D5DDD9;--text:#14201A;--muted:#4D5E56;--faint:#7A8A82;--accent:#0F8F73;--layer-model:#2563EB;--layer-services:#0F8F73;--layer-engine:#B45309;--layer-bridge:#7C3AED;--layer-errors:#C62839;--builtin:#5B6B63;color-scheme:light}
*{box-sizing:border-box}html{scroll-behavior:smooth;scroll-padding-top:16px}body{margin:0;background:var(--bg);color:var(--text);font:15px/1.6 "Inter","Segoe UI Variable Text","Segoe UI",system-ui,sans-serif}code{font:13px "JetBrains Mono","Cascadia Code",Consolas,monospace;overflow-wrap:anywhere}h1{font-size:28px;line-height:1.25;margin:0 0 12px}h2{font-size:20px;font-weight:650;margin:0 0 16px}h3{font-size:16px;font-weight:600;margin:24px 0 8px}a{color:var(--accent)}a:focus-visible,button:focus-visible,summary:focus-visible,input:focus-visible{outline:3px solid var(--accent);outline-offset:3px}.layout{max-width:1348px;margin:auto;display:grid;grid-template-columns:220px minmax(0,1100px);gap:24px;padding:0 16px}.side{position:sticky;top:0;height:100vh;padding:24px 8px;background:var(--bg);z-index:3}.side strong{display:block;margin-bottom:12px}.side a{display:block;color:var(--muted);text-decoration:none;padding:4px 8px;border-radius:6px}.side a:hover{background:var(--surface-2);color:var(--text)}.side .nav-sub{padding-left:24px;font-size:13px}.content{min-width:0;padding:24px 0 48px}.hero,.section{margin-bottom:32px}.summary-lines{color:var(--muted);margin-bottom:16px}.controls{display:flex;gap:8px;flex-wrap:wrap;margin:16px 0}input{min-width:240px;flex:1;padding:8px 12px;border:1px solid var(--border);border-radius:6px;background:var(--surface);color:var(--text)}button{padding:8px 12px;border:1px solid var(--border);border-radius:6px;background:var(--surface-2);color:var(--text);cursor:pointer}.legend{display:flex;gap:8px;flex-wrap:wrap}.legend-item{font-size:13px;color:var(--muted)}.legend-item i{display:inline-block;width:10px;height:10px;border-radius:3px;background:var(--chip);margin-right:4px}.diagram{overflow:auto;border:1px solid var(--border);border-radius:10px;background:var(--surface);padding:8px}svg{display:block;width:100%;min-width:760px;height:auto}.svg-title{fill:var(--text);font:600 13px "Segoe UI",system-ui,sans-serif}.svg-label{fill:var(--text);font:12px "JetBrains Mono",Consolas,monospace}.svg-small{fill:var(--muted);font:12px "Segoe UI",system-ui,sans-serif}.class-box,.flow-box{stroke-width:1.5}.flow-box{fill:var(--surface-2);stroke:var(--border)}.layer-panel{fill:var(--surface);stroke:var(--border)}.lane{fill:var(--surface-2);stroke:var(--border)}.arrow{fill:none;stroke:var(--muted);stroke-width:1.5}.dashed{stroke-dasharray:6 5}.step-circle{fill:var(--accent)}.step-number{fill:var(--bg);font:700 12px system-ui;text-anchor:middle}.steps{list-style:none;padding:0;counter-reset:item}.steps li{display:grid;grid-template-columns:32px minmax(190px,280px) 1fr;gap:12px;align-items:start;padding:8px 0;border-bottom:1px solid var(--border);counter-increment:item}.steps li:before{content:counter(item);display:grid;place-items:center;width:24px;height:24px;border-radius:50%;background:var(--accent);color:var(--bg);font-weight:700}.steps li span{color:var(--muted)}.card{background:var(--surface);border:1px solid var(--border);border-radius:10px;margin:8px 0}.card summary{cursor:pointer;padding:12px 16px;display:grid;grid-template-columns:minmax(240px,1fr) 1.3fr;gap:16px}.kind{font:12px "JetBrains Mono",Consolas,monospace;color:var(--faint);text-transform:uppercase}.summary-role{color:var(--muted);font-size:13px}.card-body{padding:0 16px 16px;border-top:1px solid var(--border)}.meta{color:var(--faint);font-size:12px}.layer-heading{color:var(--layer);margin-top:32px}.layer-heading span{color:var(--faint);font-size:12px}.chips{display:flex;align-items:center;gap:4px;flex-wrap:wrap;margin:8px 0}.chips b{min-width:64px;font-size:12px;color:var(--muted)}.chip{padding:2px 8px;border:1px solid var(--border);border-radius:6px;background:var(--surface-2);font:12px "JetBrains Mono",Consolas,monospace;text-decoration:none}.table-wrap{overflow:auto;margin:12px 0}table{border-collapse:collapse;width:100%}th,td{text-align:left;vertical-align:top;border-bottom:1px solid var(--border);padding:8px}th{color:var(--muted);font-size:12px}td code{display:block;color:var(--text)}.muted{color:var(--muted)}.plain{padding-left:20px}.plain li{margin:4px 0}.footer{border-top:1px solid var(--border);padding-top:16px;color:var(--muted);font-size:13px}.empty{display:none;padding:16px;color:var(--muted)}
@media(max-width:900px){.layout{display:block}.side{position:static;height:auto;padding:8px 0}.side nav{display:flex;gap:4px;flex-wrap:wrap}.side .nav-sub{padding-left:8px}.content{padding-top:0}.card summary{grid-template-columns:1fr}.steps li{grid-template-columns:28px 1fr}.steps li span{grid-column:2}}
@media print{:root,html[data-theme="dark"]{--bg:#F6F8F7;--surface:#FFF;--surface-2:#EEF2F0;--border:#D5DDD9;--text:#14201A;--muted:#4D5E56;--faint:#7A8A82;--accent:#0F8F73;--layer-model:#2563EB;--layer-services:#0F8F73;--layer-engine:#B45309;--layer-bridge:#7C3AED;--layer-errors:#C62839;color-scheme:light}body{background:white}.layout{display:block;max-width:none;padding:0}.side,.controls{display:none!important}.content{max-width:none;padding:0}.section{break-inside:auto}.card,.table-wrap{break-inside:avoid}details:not([open])>*:not(summary){display:block!important}summary{list-style:none}.diagram{overflow:visible}svg{min-width:0}.hero{margin-bottom:16px}a{color:inherit;text-decoration:none}}
</style></head><body><div class="layout"><aside class="side"><strong>Backend map</strong><nav aria-label="Sections"><a href="#big-picture">Big picture</a><a href="#single">Single scan</a><a href="#batch">CSV batch</a><a href="#concurrency">Concurrency</a><a href="#classes">Classes</a>$nav_layers<a href="#builtins">Built-ins</a><a href="#glossary">Glossary & tests</a></nav></aside><main class="content">
<header class="hero"><h1>Threat Detector Java Backend</h1><div class="summary-lines"><div>Checks URLs and messages with local rules; scanning does not fetch web pages.</div><div>Runs CSV rows concurrently, reports progress, and supports cooperative cancellation.</div><div>Connects JavaScript to Java and optionally explains verdicts through external AI providers.</div></div><div class="legend">$legend</div><div class="controls"><input id="search" type="search" placeholder="Search classes, methods, packages…" aria-label="Search classes and methods"><button id="toggle-all" type="button">Expand all</button><button id="theme" type="button">Light theme</button></div><div id="empty" class="empty">No matching classes.</div></header>
<section id="big-picture" class="section"><h2>Big picture</h2><div class="diagram">$big_picture</div></section>$flow_sections
<section id="concurrency" class="section"><h2>Concurrency in one picture</h2><div class="diagram">$concurrency_svg</div><ul>$concurrency</ul></section>
<section id="classes" class="section"><h2>Classes</h2><p class="muted">Each card lists important methods. Record accessors and trivial getters are grouped.</p>$class_sections</section>
<section id="builtins" class="section"><h2>Built-in and library functions</h2>$builtins</section>
<section id="glossary" class="section"><h2>Glossary</h2><ul class="plain">$glossary</ul><h3>Test coverage</h3><ul class="plain">$tests</ul></section>
<footer class="footer">Generated $date · commit <code>$commit</code> · $class_count types · $method_count method rows · $builtin_count built-in functions · 39 source files.</footer></main></div>
<script>
const search=document.getElementById('search');
const cards=[...document.querySelectorAll('.class-card')];
const headings=[...document.querySelectorAll('.layer-heading')];
const toggle=document.getElementById('toggle-all');
const theme=document.getElementById('theme');
search.addEventListener('input',()=>{
 const q=search.value.trim().toLowerCase();let visible=0;
 cards.forEach(card=>{const show=!q||card.dataset.search.includes(q);card.hidden=!show;if(show)visible++;if(q&&show)card.open=true;});
 headings.forEach(h=>{let el=h.nextElementSibling,count=0;while(el&&el.classList.contains('class-card')){if(!el.hidden)count++;el=el.nextElementSibling;}h.hidden=count===0;});
 document.getElementById('empty').style.display=visible?'none':'block';
});
toggle.addEventListener('click',()=>{const open=toggle.textContent==='Expand all';cards.filter(c=>!c.hidden).forEach(c=>c.open=open);toggle.textContent=open?'Collapse all':'Expand all';});
theme.addEventListener('click',()=>{const light=document.documentElement.dataset.theme==='light';document.documentElement.dataset.theme=light?'dark':'light';theme.textContent=light?'Light theme':'Dark theme';});
document.querySelectorAll('a[href^="#"]').forEach(a=>a.addEventListener('click',()=>{const target=document.querySelector(a.getAttribute('href'));if(target?.tagName==='DETAILS')target.open=true;}));
</script></body></html>''')
    return template.substitute(
        nav_layers=nav_layers, legend=legend, big_picture=big_picture(data), flow_sections=flow_sections,
        concurrency_svg=concurrency_svg(), concurrency="".join(f"<li>{esc(s)}</li>" for s in data["concurrency"]),
        class_sections="".join(sections), builtins=builtin_html, glossary=glossary, tests=tests,
        date=datetime.date.today().isoformat(), commit=commit, class_count=len(data["classes"]),
        method_count=methods, builtin_count=len(data["builtins"]))


def bootstrap():
    """Rebuild the JSON inventory from Java declarations and curated explanations."""
    inv = type_inventory()
    roles = {
        'App': 'Hosts the JavaFX WebView and attaches the shared bridge.',
        'JcefApp': 'Hosts Chromium and connects page messages to the bridge.',
        'JcefBridgeHost': 'Delivers bridge messages through Chromium and opens Swing file pickers.',
        'JcefLauncher': 'Starts the packaged application in Chromium mode.',
        'Launcher': 'Chooses JavaFX or Chromium and configures application logging.',
        'WebHost': 'Serves frontend files from a loopback HTTP server.',
        'Bridge': 'Routes JavaScript commands to workers and streams JSON replies and events.',
        'BridgeHost': 'Defines UI operations required by the bridge.',
        'FxBridgeHost': 'Connects the bridge to JavaFX WebView and native file pickers.',
        'AiCommands': 'Exposes AI operations through simple bridge-friendly commands.',
        'AiConfig': 'Loads and saves provider settings in the app configuration directory.',
        'AiParser': 'Parses and sanitizes AI replies, then checks verdict consistency.',
        'AiPrompt': 'Builds bounded prompts while isolating untrusted scanned content.',
        'AiProviders': 'Implements Groq, Gemini, and OpenAI-compatible HTTP provider APIs.',
        'AiService': 'Coordinates AI settings, caching, retries, failover, limits, and cooldowns.',
        'AiTransport': 'Abstracts HTTP calls and provides the JDK network implementation.',
        'AiTypes': 'Defines AI identifiers, transfer records, and typed errors.',
        'BatchRegistry': 'Tracks cancellation tokens for active batches.',
        'CancellationToken': 'Shares a thread-safe cooperative cancellation signal.',
        'Engine': 'Analyzes single items and runs bounded concurrent CSV batches.',
        'EventSink': 'Receives item, progress, and batch callbacks from the engine.',
        'VerdictCache': 'Caches validated verdicts with expiry and least-recently-used eviction.',
        'ThreatException': 'Represents typed failures that convert to NotVerified reasons.',
        'AnalysisRequest': 'Carries one input, optional identifier, and optional input type.',
        'InputType': 'Classifies input as URL or message and converts wire values.',
        'IpcAnalysisResult': 'Defines the camelCase analysis payload consumed by JavaScript.',
        'IpcError': 'Carries a NotVerified error kind and message to JavaScript.',
        'IpcRuleHit': 'Carries one triggered rule to JavaScript.',
        'ItemResult': 'Combines input, verdict, and duration, then builds the UI payload.',
        'NotVerifiedReason': 'Defines why analysis could not produce an assessed verdict.',
        'RiskLevel': 'Defines Low, Medium, and High assessed risk labels.',
        'RuleHit': 'Stores a triggered rule identifier, explanation, and point value.',
        'Verdict': 'Separates assessed risk from NotVerified outcomes.',
        'CsvParser': 'Reads bounded CSV input and preserves malformed rows as NotVerified items.',
        'MessageRules': 'Scores pressure phrases and embedded links in messages.',
        'Scorer': 'Turns rule points into Low, Medium, or High with a display score.',
        'UrlInspector': 'Parses and normalizes URLs offline for heuristic inspection.',
        'UrlRules': 'Adds points for suspicious URL structure and host patterns.',
        'Validator': 'Detects input types and enforces empty-input and UTF-8 size limits.',
    }
    nested_roles = {
        'AiConfig.ProviderConfig': 'Stores one provider key, model, and base URL.',
        'AiConfig.ProvidersConfig': 'Groups settings for Groq, Gemini, and custom providers.',
        'AiConfig.Config': 'Stores AI consent and all provider settings.',
        'AiParser.ParsedOverview': 'Holds sanitized AI output before conversion to the public result.',
        'AiService.Limits': 'Defines timeouts, spacing, daily caps, retries, and cooldown bounds.',
        'AiService.Clock': 'Supplies time and jitter for testable AI scheduling.',
        'AiTransport.HttpTransport': 'Defines the network operation used by AI provider adapters.',
        'AiTransport.JdkHttpTransport': 'Sends AI requests with the JDK HTTP client.',
        'AiTypes.AiErrorException': 'Carries a machine-readable AI error code and retry delay.',
        'Bridge.Sink': 'Converts engine callbacks into JavaScript analysis events.',
        'Engine.ItemAnalyzer': 'Allows tests to replace single-item analysis.',
        'MessageRules.PhraseRule': 'Matches a phrase group and supplies its rule metadata.',
        'UrlInspector.ParsedUrl': 'Stores normalized URL parts used by heuristic rules.',
        'CsvParser.CsvRowItem': 'Carries one CSV row, including any typed parse failure.',
        'VerdictCache.Entry': 'Stores a cached verdict and its expiration time.',
    }
    for name, label in [
        ('EmptyInput', 'empty input'), ('WhitespaceOnly', 'whitespace-only input'),
        ('MalformedUrl', 'a malformed URL'), ('OversizedInput', 'oversized input'),
        ('InvalidCsvRow', 'an invalid CSV row'), ('IoError', 'an I/O failure'),
        ('BatchCancelled', 'batch cancellation'), ('ExecutionPanicked', 'an unexpected item failure'),
        ('Other', 'another typed failure'),
    ]:
        nested_roles['NotVerifiedReason.' + name] = 'Explains NotVerified caused by ' + label + '.'

    def layer(name, info):
        package = info['package']
        if package.endswith('.model'):
            return 'model'
        if (package.endswith('.error') or 'Exception' in name or 'AttemptError' in name
                or 'TransportErrorKind' in name or name.endswith('AiErrorBody')):
            return 'errors'
        if package.endswith('.engine'):
            return 'engine'
        if package.startswith('com.dac.threatdetector.app'):
            return 'bridge'
        if name.startswith(('AiTypes.', 'AiConfig.')) and info['kind'] == 'record':
            return 'model'
        return 'services'

    def human(value):
        value = re.sub(r'([a-z0-9])([A-Z])', r'\1 \2', value).replace('_', ' ')
        replacements = {'ai': 'AI', 'url': 'URL', 'csv': 'CSV', 'ipc': 'IPC', 'json': 'JSON',
                        'utf': 'UTF', 'lru': 'LRU', 'http': 'HTTP', 'jdk': 'JDK', 'ui': 'UI'}
        return ' '.join(replacements.get(word.lower(), word.lower()) for word in value.split())

    def auto_what(name):
        if name in inv:
            return 'Creates ' + name.split('.')[-1] + '.'
        words = human(name)
        if name.startswith(('is', 'has', 'can')):
            return 'Checks ' + words + '.'
        if name.startswith(('get', 'list')):
            return 'Returns ' + words + '.'
        if name.startswith('on'):
            return 'Handles the ' + human(name[2:]) + ' callback.'
        if name.startswith('to'):
            return 'Converts ' + words + '.'
        return words[0].upper() + words[1:] + '.'

    def bodies(path):
        text = without_comments(path.read_text(encoding='utf-8'))
        masked = re.sub(r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'', '""', text)
        declarations = []
        for match in re.finditer(r'\b(class|interface|record|enum)\s+([A-Za-z_$][\w$]*)', masked):
            opening = masked.find('{', match.end())
            if opening < 0:
                continue
            semicolon = masked.find(';', match.end())
            if 0 <= semicolon < opening:
                continue
            depth, end = 0, opening
            for index in range(opening, len(masked)):
                if masked[index] == '{':
                    depth += 1
                elif masked[index] == '}':
                    depth -= 1
                    if depth == 0:
                        end = index + 1
                        break
            declarations.append((match.start(), end, match.group(2)))
        ranges = []
        for start, end, simple in declarations:
            candidates = [name for name in inv if name.split('.')[-1] == simple and inv[name]['path'] == path]
            if not candidates:
                continue
            name = next((n for n in candidates if not any(n == r[2] for r in ranges)), candidates[0])
            ranges.append((start, end, name, text[start:end]))
        return text, ranges

    method_re = re.compile(
        r'(?m)^[ \t]*(?:@\w+(?:\([^)]*\))?[ \t]*)*(?P<access>public|private|protected)\s+'
        r'(?:(?:static|final|abstract|synchronized|default|native|strictfp)\s+)*'
        r'(?P<ret>[\w$<>\[\],.?]*\s+)?(?P<name>[A-Za-z_$][\w$]*)\s*'
        r'\((?P<params>[^;{}]*?)\)\s*(?:throws\s+[^\{;]+)?(?P<end>[\{;])', re.S)
    classes = []
    for name, info in inv.items():
        text, ranges = bodies(info['path'])
        own = next((item for item in ranges if item[2] == name), None)
        methods = []
        if own:
            for match in method_re.finditer(text):
                containing = [item for item in ranges if item[0] <= match.start() < item[1]]
                if not containing or max(containing, key=lambda item: item[0])[2] != name:
                    continue
                method = match.group('name')
                if method in {'scriptCount', 'scriptNanos', 'droppedProgress', 'deliveredEvents',
                              'error', 'kind', 'code', 'retryAfterSeconds', 'hits', 'misses', 'evictions', 'size'}:
                    continue
                params = ' '.join(match.group('params').split())
                returns = (match.group('ret') or '').strip()
                methods.append({'sig': (returns + ' ' if returns else '') + method + '(' + params + ')',
                                'what': auto_what(method), 'calls': []})
        if info['kind'] == 'record':
            methods = [row for row in methods if not row['sig'].startswith(('String toString', 'boolean equals', 'int hashCode'))]
            methods.append({'sig': 'plus simple getters', 'what': 'Includes generated accessors for the record fields.', 'calls': []})
        simple = name.split('.')[-1]
        if own and re.search(r'\bpublic\s+' + re.escape(simple) + r'\s*\{', own[3]):
            methods.insert(0, {'sig': simple + '(record components)',
                               'what': 'Validates or normalizes the supplied record components.', 'calls': []})
        fields = []
        if info['kind'] == 'record' and own:
            declaration = re.search(r'\brecord\s+' + re.escape(simple) + r'\s*\((.*?)\)\s*(?:implements[^{]+)?\{', own[3], re.S)
            if declaration:
                raw, parts, start, depth = declaration.group(1), [], 0, 0
                for index, char in enumerate(raw):
                    if char in '<(':
                        depth += 1
                    elif char in '>)':
                        depth -= 1
                    elif char == ',' and depth == 0:
                        parts.append(raw[start:index])
                        start = index + 1
                parts.append(raw[start:])
                for part in parts:
                    tokens = ' '.join(part.split()).split()
                    if len(tokens) >= 2:
                        fields.append({'name': tokens[-1], 'type': ' '.join(tokens[:-1]),
                                       'what': 'Stores the ' + human(tokens[-1]) + ' value.'})
        role = roles.get(name) or nested_roles.get(name)
        if not role:
            outer = name.split('.')[0]
            role = {'record': 'Immutable data used by ' + outer + '.',
                    'enum': 'Choices used by ' + outer + '.',
                    'interface': 'Contract used by ' + outer + '.',
                    'class': 'Helper used by ' + outer + '.'}[info['kind']]
        uses = []
        if own:
            code_only = re.sub(r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'', '""', own[3])
            for other in inv:
                if other == name or other.startswith(name + '.') or name.startswith(other + '.'):
                    continue
                if re.search(r'(?<![\w$])' + re.escape(other.split('.')[-1]) + r'(?![\w$])', code_only):
                    uses.append(other)
        classes.append({'name': name, 'package': info['package'], 'layer': layer(name, info),
                        'kind': info['kind'], 'role': role, 'fields': fields,
                        'methods': methods, 'uses': sorted(set(uses))})
    by = {item['name']: item for item in classes}
    extra_fields = {
        'Engine': [('VERDICTS', 'VerdictCache', 'Caches assessed and NotVerified verdicts for ten minutes.'),
                   ('PROGRESS_FLUSH_MS', 'long', 'Limits progress callbacks to one every forty milliseconds.')],
        'Bridge': [('workers', 'ExecutorService', 'Runs commands and batches on virtual threads.'),
                   ('registry', 'BatchRegistry', 'Stores active batch cancellation tokens.'),
                   ('outbox', 'LinkedHashMap<Object,String>', 'Queues serialized replies and events for UI delivery.'),
                   ('subscribed', 'Set<String>', 'Tracks events with active JavaScript listeners.'),
                   ('chunkEvents', 'int', 'Adapts each UI delivery chunk to measured duration.')],
        'AiService': [('transport', 'HttpTransport', 'Sends provider requests through an injectable network boundary.'),
                      ('stateLock', 'ReentrantLock', 'Protects settings, counters, cooldowns, models, and cache.'),
                      ('callLock', 'ReentrantLock', 'Serializes provider calls and request spacing.'),
                      ('limits', 'Limits', 'Defines budgets, caps, spacing, and cooldown bounds.'),
                      ('inner', 'Inner', 'Holds mutable provider state and the overview cache.')],
        'VerdictCache': [('maxEntries', 'int', 'Caps stored verdicts at 1,024 in the engine.'),
                         ('ttlNanos', 'long', 'Expires entries after the configured lifetime.'),
                         ('entries', 'LinkedHashMap<String,Entry>', 'Stores entries in access order for LRU eviction.')],
        'UrlRules': [('SHORTENER_HOSTS', 'List<String>', 'Lists exact shortener domains and their subdomains.'),
                     ('SUSPICIOUS_KEYWORDS', 'List<String>', 'Lists host keywords that each add suspicion points.')],
        'WebHost': [('server', 'HttpServer', 'Serves loopback requests on virtual threads.'),
                    ('root', 'Path', 'Points to the extracted frontend directory.'),
                    ('port', 'int', 'Stores the preferred or fallback listening port.')],
        'CancellationToken': [('cancelled', 'AtomicBoolean', 'Publishes cancellation safely across worker threads.')],
    }
    for name, fields in extra_fields.items():
        by[name]['fields'] = [{'name': a, 'type': b, 'what': c} for a, b, c in fields]
    curated = {
        'Bridge.call': ('Parses one command envelope and dispatches it to the requested operation.', ['Bridge.analyzeItem', 'Bridge.analyzeCsv', 'Bridge.analyzeCsvContent', 'Bridge.cancelBatch', 'AiCommands.aiOverview']),
        'Bridge.submit': ('Runs a command on a virtual thread and converts failures into rejects.', []),
        'Bridge.analyzeItem': ('Builds a request, analyzes it, converts the result, and queues the reply.', ['Engine.analyzeItem', 'ItemResult.toIpcShape', 'Bridge.resolve']),
        'Bridge.analyzeCsv': ('Parses a CSV path and starts its batch asynchronously.', ['CsvParser.parseCsvFile', 'Bridge.startBatch']),
        'Bridge.analyzeCsvContent': ('Parses uploaded CSV text and starts its batch asynchronously.', ['CsvParser.parseCsvText', 'Bridge.startBatch']),
        'Bridge.startBatch': ('Registers cancellation, replies with the batch ID, then starts the engine.', ['BatchRegistry.insert', 'Bridge.resolve', 'Engine.runBatch', 'BatchRegistry.remove']),
        'Bridge.cancelBatch': ('Finds the active batch and requests cooperative cancellation.', ['BatchRegistry.cancel']),
        'Bridge.emit': ('Serializes subscribed events and queues them for page delivery.', ['Bridge.enqueue']),
        'Bridge.enqueue': ('Coalesces progress, bounds stale updates, and schedules UI delivery.', ['BridgeHost.runOnUiThread']),
        'Bridge.deliverChunk': ('Sends a measured message batch and schedules remaining messages.', ['BridgeHost.deliver', 'Bridge.adaptChunk']),
        'Bridge.adaptChunk': ('Changes chunk size to keep UI delivery near eight milliseconds.', []),
        'Bridge.resolve': ('Serializes a successful command reply into the outbox.', []),
        'Bridge.reject': ('Serializes a command failure into the outbox.', []),
        'Bridge.close': ('Stops bridge workers immediately during application shutdown.', ['ExecutorService.shutdownNow']),
        'Engine.analyzeItem': ('Validates input, reuses cached verdicts, applies rules, and returns one result.', ['Validator.detectInputType', 'Validator.validateInput', 'VerdictCache.get', 'UrlInspector.parse', 'UrlRules.evaluate', 'MessageRules.evaluate', 'Scorer.scoreHits', 'VerdictCache.put']),
        'Engine.runBatch': ('Runs rows concurrently and emits ordered lifecycle callbacks.', ['CancellationToken.isCancelled', 'EventSink.onItemStart', 'Engine.ItemAnalyzer.analyze', 'EventSink.onItemDone', 'EventSink.onProgress', 'EventSink.onBatchDone']),
        'Engine.cancelledResult': ('Creates a NotVerified result for a cancelled row.', []),
        'Engine.notVerified': ('Builds an item result without assigning a risk score.', []),
        'Engine.panicMessage': ('Extracts a safe failure message for an unexpected item error.', []),
        'ItemResult.toIpcShape': ('Maps assessed or NotVerified verdicts into the frozen JavaScript result shape.', ['RiskLevel.label', 'RiskLevel.wireValue', 'NotVerifiedReason.message', 'NotVerifiedReason.debugKind']),
        'CsvParser.parseCsvFile': ('Checks file size, reads UTF-8 text, and parses CSV rows.', ['CsvParser.parseRows']),
        'CsvParser.parseCsvText': ('Checks text size and parses uploaded CSV content.', ['CsvParser.parseRows']),
        'CsvParser.parseRows': ('Detects the dialect and converts each line into a row item.', ['CsvParser.headerDialect', 'CsvParser.sniffDialect', 'CsvParser.parseTypedRow', 'CsvParser.parsePlainRow']),
        'CsvParser.headerDialect': ('Recognizes typed and plain CSV headers.', []),
        'CsvParser.sniffDialect': ('Infers the dialect when the CSV has no header.', []),
        'CsvParser.parseTypedRow': ('Reads identifier, input type, and content columns.', ['CsvParser.readRecord']),
        'CsvParser.parsePlainRow': ('Reads the first column and detects its input type.', ['CsvParser.readRecord', 'Validator.detectInputType']),
        'CsvParser.readRecord': ('Uses Commons CSV to parse one flexible-width record.', []),
        'Validator.detectInputType': ('Classifies URL-like text as URL and all other text as message.', []),
        'Validator.validateInput': ('Removes BOMs and whitespace, then enforces byte limits.', []),
        'UrlInspector.parse': ('Extracts scheme, credentials, host, port, and normalized text without networking.', ['UrlInspector.parsePort', 'UrlInspector.normalizeHost', 'ThreatException.malformedUrl']),
        'UrlInspector.normalizeHost': ('Lowercases hosts and converts international names to ASCII.', ['ThreatException.malformedUrl']),
        'UrlInspector.parsePort': ('Rejects malformed ports and values above 65535.', []),
        'UrlRules.evaluate': ('Adds weighted rule hits for URL warning signs.', []),
        'MessageRules.evaluate': ('Scores phrase rules and runs URL rules on embedded links.', ['UrlInspector.parse', 'UrlRules.evaluate']),
        'Scorer.scoreHits': ('Sums points, chooses risk, and caps the display score at 99.', ['Verdict.Assessed']),
        'AiService.overview': ('Selects providers, calls models, validates replies, and caches successful overviews.', ['AiPrompt.buildUserPrompt', 'AiProviders.chat', 'AiParser.parseOverview', 'AiParser.enforceConsistency', 'AiService.recordFailure']),
        'AiService.saveSettings': ('Updates consent or provider settings and persists the configuration.', []),
        'AiService.clearKey': ('Removes a provider key and resets its runtime state.', []),
        'AiService.testConnection': ('Lists provider models and records whether the key works.', ['AiProviders.listModels', 'AiProviders.chatCapable', 'AiProviders.pickModel']),
        'AiService.listModelsFor': ('Returns chat-capable models or a typed provider error.', ['AiProviders.listModels', 'AiProviders.chatCapable']),
        'AiService.getStatus': ('Returns consent, availability, model, key hint, and provider state.', []),
        'AiService.discoverModel': ('Finds a usable model or falls back to the provider default.', []),
        'AiService.recordFailure': ('Marks invalid keys and applies rate-limit or overload cooldowns.', []),
        'AiService.cachePut': ('Adds an overview and evicts old entries above one hundred.', []),
        'AiService.payloadHash': ('Hashes scope and payload for in-memory overview caching.', []),
        'AiProviders.chat': ('Sends one chat request and extracts provider-specific response text.', ['AiTransport.HttpTransport.request', 'AiProviders.parseGeminiText', 'AiProviders.parseOpenAiText']),
        'AiProviders.listModels': ('Fetches and parses models from the selected provider.', ['AiTransport.HttpTransport.request', 'AiProviders.parseGeminiModels', 'AiProviders.parseOpenAiModels']),
        'AiProviders.chatBody': ('Builds Gemini or OpenAI-compatible JSON request bodies.', []),
        'AiProviders.pickModel': ('Chooses preferred chat models before compatible fallbacks.', []),
        'AiParser.parseOverview': ('Extracts bounded JSON fields and rejects incomplete or unusable replies.', []),
        'AiParser.enforceConsistency': ('Rejects safe language unless the scanner verdict is Low and Verified.', []),
        'AiPrompt.buildUserPrompt': ('Builds an item or batch prompt from sanitized, bounded content.', []),
        'AiTransport.JdkHttpTransport.request': ('Builds the HTTP request, sends it, and parses status and JSON.', ['AiTransport.JdkHttpTransport.parseBody']),
        'App.start': ('Starts the web host, WebView, bridge, window, and page load handlers.', ['WebHost.start', 'FxBridgeHost.setNavPrepare']),
        'App.onPageReady': ('Exposes the bridge to JavaScript and enables reply delivery.', ['FxBridgeHost.attach', 'Bridge.setSubscriptions', 'Bridge.attachPage', 'Bridge.setPageReady']),
        'App.stop': ('Closes bridge workers and the local web host.', ['Bridge.close', 'WebHost.close']),
        'JcefApp.start': ('Builds CEF off the UI thread and opens the Chromium window.', ['JcefApp.buildCefApp', 'JcefApp.showWindow']),
        'JcefApp.buildCefApp': ('Configures the installed CEF runtime, profile, logging, and rendering flags.', []),
        'JcefApp.showWindow': ('Creates the browser, message router, bridge, handlers, and Swing window.', ['WebHost.start', 'CefMessageRouter.create', 'Bridge.attachPage', 'Bridge.setPageReady']),
        'JcefApp.runVerification': ('Runs the opt-in release analysis inside the loaded page.', []),
        'JcefBridgeHost.deliver': ('Injects one JSON message array into the page shim.', ['CefBrowser.executeJavaScript']),
        'FxBridgeHost.deliver': ('Calls the page shim with one JSON message array.', ['JSObject.call']),
        'WebHost.start': ('Extracts frontend resources and starts the loopback server.', ['WebHost.extractWeb', 'WebHost.handle']),
        'WebHost.handle': ('Resolves safe local paths and serves frontend bytes.', ['WebHost.send', 'WebHost.mimeType']),
        'WebHost.extractWeb': ('Refreshes frontend files from resources or the application jar.', []),
    }
    for qualified, (description, calls) in curated.items():
        owner, method = qualified.rsplit('.', 1)
        if owner not in by:
            continue
        found = False
        for row in by[owner]['methods']:
            if row['sig'].split('(', 1)[0].split()[-1] == method:
                row['what'], row['calls'], found = description, calls, True
        if not found:
            by[owner]['methods'].append({'sig': method + '(…)', 'what': description, 'calls': calls})
    for owner, method, description in [
        ('AiCommands', 'aiGetStatus', 'Returns current AI consent and provider status.'),
        ('AiCommands', 'aiSaveSettings', 'Saves AI settings and returns updated status.'),
        ('AiCommands', 'aiClearKey', 'Clears one provider key.'),
        ('AiCommands', 'aiTestConnection', 'Tests a saved provider key and selects a model.'),
        ('AiCommands', 'aiListModels', 'Lists chat-capable provider models.'),
        ('AiCommands', 'aiOverview', 'Returns a plain-language overview for an item or batch.'),
        ('BatchRegistry', 'insert', 'Registers a token under its batch identifier.'),
        ('BatchRegistry', 'cancel', 'Cancels a known batch and returns whether it existed.'),
        ('BatchRegistry', 'remove', 'Removes a finished batch token.'),
        ('CancellationToken', 'cancel', 'Publishes cancellation to all readers.'),
        ('CancellationToken', 'isCancelled', 'Returns the current cancellation state.'),
        ('InputType', 'fromWire', 'Accepts only exact lowercase URL and message values.'),
        ('InputType', 'wireValue', 'Returns the lowercase JavaScript wire value.'),
        ('ThreatException', 'toNotVerifiedReason', 'Maps every typed failure to an explicit NotVerified reason.'),
    ]:
        for row in by[owner]['methods']:
            if row['sig'].split('(', 1)[0].split()[-1] == method:
                row['what'] = description
    extras = {
        'EventSink': [('onItemStart(String itemId,String content)', 'Signals that one row started.'),
                      ('onItemDone(IpcAnalysisResult result)', 'Delivers one completed row result.'),
                      ('onProgress(int done,int total)', 'Reports completed and total row counts.'),
                      ('onBatchDone(int count,List<IpcAnalysisResult> results)', 'Delivers the final result list.')],
        'BridgeHost': [('runOnUiThread(Runnable task)', 'Schedules work on the host UI thread.'),
                       ('deliver(String messagesJson)', 'Delivers one JSON array to the page.'),
                       ('pickCsv(Consumer<String> onPath,Consumer<Throwable> onError)', 'Opens a CSV picker and returns exactly one outcome.'),
                       ('navPrepare()', 'Prepares the host before internal page navigation.')],
        'AiService.Clock': [('now()', 'Returns the current instant.'), ('nowEpochMillis()', 'Returns current epoch milliseconds.'),
                            ('epochDay()', 'Returns the current local day counter.'), ('jitterNanos()', 'Returns randomness for retry delays.')],
        'AiTransport.HttpTransport': [('request(Method method,String url,List<Map.Entry<String,String>> headers,JsonNode body,Duration timeout)', 'Sends one provider request with a deadline.')],
        'Engine.ItemAnalyzer': [('analyze(AnalysisRequest request)', 'Analyzes one request or throws a test-injected failure.')],
        'VerdictCache': [('get(String key)', 'Returns a fresh cached verdict or null.'),
                         ('put(String key,Verdict verdict)', 'Stores a verdict and evicts expired or old entries.'),
                         ('clear()', 'Removes every cached verdict.')],
        'UrlInspector': [('isDefaultPort(String scheme,int port)', 'Checks whether a port matches the scheme default.')],
        'AiConfig': [('toPrettyBytes()', 'Serializes normalized settings as pretty JSON bytes.')],
    }
    for owner, rows in extras.items():
        existing = {row['sig'].split('(', 1)[0].split()[-1] for row in by[owner]['methods']}
        for signature, description in rows:
            if signature.split('(', 1)[0] not in existing:
                by[owner]['methods'].append({'sig': signature, 'what': description, 'calls': []})
    classes.sort(key=lambda item: (item['name'].split('.')[0], item['name'].count('.'), item['name']))
    builtin_rows = [
        ('java.util.concurrent', 'Executors.newVirtualThreadPerTaskExecutor', ['Bridge.Bridge', 'Engine.runBatch', 'WebHost.start'], 'Creates a lightweight virtual thread for each submitted task.'),
        ('java.util.concurrent', 'ExecutorCompletionService.submit/take', ['Engine.runBatch'], 'Submits row tasks and receives them in completion order.'),
        ('java.util.concurrent', 'Semaphore.acquire/release', ['Engine.runBatch'], 'Limits active rows to the requested concurrency.'),
        ('java.util.concurrent', 'Future.cancel(false)', ['Engine.runBatch'], 'Removes unfinished tasks without interrupting running rows.'),
        ('java.util.concurrent', 'ConcurrentHashMap.newKeySet', ['Bridge.Bridge'], 'Tracks JavaScript event subscriptions across threads.'),
        ('java.util.concurrent', 'AtomicBoolean.get/set', ['CancellationToken.cancel', 'CancellationToken.isCancelled'], 'Publishes cancellation and page readiness safely.'),
        ('java.util.concurrent', 'ReentrantLock.lock/unlock', ['AiService.overview', 'AiService.saveSettings'], 'Protects AI state and serializes provider calls.'),
        ('java.util.concurrent', 'ThreadLocalRandom.current', ['AiService.SystemClock.jitterNanos'], 'Supplies jitter for retry delays.'),
        ('java.net.http', 'HttpClient.newBuilder/send', ['AiTransport.JdkHttpTransport'], 'Configures redirects and sends blocking provider requests.'),
        ('java.net.http', 'HttpRequest.newBuilder/timeout', ['AiTransport.JdkHttpTransport.request'], 'Builds requests and enforces each attempt deadline.'),
        ('java.net.http', 'HttpRequest.BodyPublishers.ofString', ['AiTransport.JdkHttpTransport.request'], 'Encodes the provider JSON request body.'),
        ('java.net.http', 'HttpResponse.BodyHandlers.ofString', ['AiTransport.JdkHttpTransport.request'], 'Reads the provider response body as text.'),
        ('java.net', 'URI.create', ['AiTransport.JdkHttpTransport.request'], 'Parses the configured provider endpoint.'),
        ('java.net', 'IDN.toASCII', ['UrlInspector.normalizeHost'], 'Converts international domain names for host inspection.'),
        ('java.net', 'InetSocketAddress', ['WebHost.start'], 'Binds the frontend server to loopback only.'),
        ('java.net', 'URLDecoder.decode', ['WebHost.handle'], 'Decodes request paths before safe file resolution.'),
        ('java.net', 'JarURLConnection.getJarFile', ['WebHost.extractWeb'], 'Opens packaged frontend resources for extraction.'),
        ('java.nio.file', 'Files.readString', ['AiConfig.Config.load', 'CsvParser.parseCsvFile'], 'Reads settings and CSV files as UTF-8 text.'),
        ('java.nio.file', 'Files.write', ['AiConfig.Config.save'], 'Persists provider settings and keys locally.'),
        ('java.nio.file', 'Files.createDirectories', ['AiConfig.Config.save', 'WebHost.extractWeb'], 'Creates configuration and frontend parent directories.'),
        ('java.nio.file', 'Files.exists/size', ['CsvParser.parseCsvFile'], 'Checks CSV presence and enforces the one-megabyte limit.'),
        ('java.nio.file', 'Files.readAllBytes', ['WebHost.handle'], 'Reads a requested frontend file for its HTTP response.'),
        ('java.nio.file', 'Files.walk', ['WebHost.deleteTree', 'WebHost.copyTree'], 'Traverses extracted frontend directories safely.'),
        ('java.nio.file', 'Files.copy', ['WebHost.copyTree', 'WebHost.copyJarTree'], 'Copies frontend resources into the writable web directory.'),
        ('java.nio.file', 'Path.resolve/normalize', ['WebHost.handle'], 'Resolves request paths and blocks escapes from the web root.'),
        ('java.util.regex', 'String.split', ['CsvParser.headerDialect', 'UrlRules.evaluate'], 'Splits CSV headers and hostname labels with regular expressions.'),
        ('java.util.regex', 'String.replaceAll', ['App.screenshotPath'], 'Restricts generated screenshot names to safe characters.'),
        ('Jackson', 'ObjectMapper.readTree', ['Bridge.call', 'AiConfig.Config.load', 'AiParser.parseOverview'], 'Parses JSON commands, settings, and provider replies.'),
        ('Jackson', 'ObjectMapper.readValue', ['App.PerfCallback.report', 'App.SmokeCallback.done'], 'Parses harness JSON into Java maps.'),
        ('Jackson', 'ObjectMapper.convertValue', ['Bridge.aiSaveSettings', 'App.CompatCallback.done'], 'Converts JSON trees into typed settings or reports.'),
        ('Jackson', 'ObjectMapper.writeValueAsString', ['Bridge.emit', 'AiTransport.JdkHttpTransport.request'], 'Serializes events, replies, and provider request bodies.'),
        ('Jackson', 'ObjectMapper.writeValueAsBytes', ['AiConfig.Config.toPrettyBytes'], 'Serializes normalized AI settings for disk storage.'),
        ('Jackson', 'JsonNode.path/get/asText', ['Bridge.call', 'AiPrompt.buildItemPrompt'], 'Reads optional and required JSON fields defensively.'),
        ('Jackson', 'ObjectNode/ArrayNode', ['AiProviders.chatBody'], 'Builds provider-specific request JSON.'),
        ('Commons CSV', 'CSVParser.parse', ['CsvParser.readRecord'], 'Parses quoted CSV fields using the default format.'),
        ('Commons CSV', 'CSVParser.getRecords', ['CsvParser.readRecord'], 'Returns parsed records for one input line.'),
        ('Commons CSV', 'CSVRecord.get', ['CsvParser.readRecord'], 'Reads each parsed field by column index.'),
        ('JDK HTTP server', 'HttpServer.create/createContext/start', ['WebHost.start'], 'Starts the loopback frontend server and request handler.'),
        ('JDK HTTP server', 'HttpExchange.sendResponseHeaders', ['WebHost.send'], 'Writes response status and content length.'),
        ('JavaFX', 'Application.launch', ['Launcher.main'], 'Starts the JavaFX application path.'),
        ('JavaFX', 'Platform.runLater', ['FxBridgeHost.runOnUiThread'], 'Schedules delivery and file picking on the FX thread.'),
        ('JavaFX', 'JSObject.call/setMember', ['FxBridgeHost.deliver', 'App.onPageReady'], 'Connects Java objects and JSON messages to JavaScript.'),
        ('JavaFX', 'WebEngine.load/executeScript', ['App.start', 'App.onPageReady'], 'Loads frontend pages and runs harness scripts.'),
        ('JCEF / Swing', 'SwingUtilities.invokeLater', ['JcefBridgeHost.runOnUiThread', 'JcefApp.start'], 'Schedules Chromium UI work on the Swing event thread.'),
        ('JCEF / Swing', 'CefMessageRouter.create', ['JcefApp.showWindow'], 'Routes page queries into the shared bridge.'),
        ('JCEF / Swing', 'CefBrowser.executeJavaScript', ['JcefBridgeHost.deliver', 'JcefApp.showWindow'], 'Delivers messages and installs browser-side guards.'),
        ('JCEF / Swing', 'CefBrowser.setZoomLevel', ['JcefApp.showWindow'], 'Resets page zoom during navigation and keyboard handling.'),
    ]
    omitted_builtins = {'ThreadLocalRandom.current', 'JarURLConnection.getJarFile', 'String.replaceAll',
                        'ObjectMapper.readValue', 'ObjectMapper.convertValue',
                        'HttpExchange.sendResponseHeaders', 'CefBrowser.setZoomLevel'}
    builtin_rows = [row for row in builtin_rows if row[1] not in omitted_builtins]
    builtins = [{'lib': a, 'fn': b, 'where': c, 'what': d} for a, b, c, d in builtin_rows]
    data = {
        'layers': [{'id': 'model', 'name': 'Model', 'color': '#6EA8FE'},
                   {'id': 'services', 'name': 'Services', 'color': '#34D3A5'},
                   {'id': 'engine', 'name': 'Engine', 'color': '#F5B544'},
                   {'id': 'bridge', 'name': 'Bridge', 'color': '#B794F6'},
                   {'id': 'errors', 'name': 'Errors', 'color': '#FF6B7A'}],
        'classes': classes, 'builtins': builtins,
        'flows': {
            'single': [
                {'n': 1, 'who': 'Bridge.call', 'what': 'Parses analyze_item and routes it to the single-item handler.'},
                {'n': 2, 'who': 'Bridge.analyzeItem', 'what': 'Starts virtual-thread work and builds the analysis request.'},
                {'n': 3, 'who': 'Engine.analyzeItem', 'what': 'Detects the type and validates the trimmed UTF-8 input.'},
                {'n': 4, 'who': 'VerdictCache.get', 'what': 'Returns a fresh cached verdict when this input was scanned before.'},
                {'n': 5, 'who': 'UrlInspector.parse', 'what': 'Extracts normalized URL parts without making network requests.'},
                {'n': 6, 'who': 'UrlRules.evaluate', 'what': 'Creates weighted rule hits for suspicious URL features.'},
                {'n': 7, 'who': 'Scorer.scoreHits', 'what': 'Sums points and produces an assessed verdict and display score.'},
                {'n': 8, 'who': 'ItemResult.toIpcShape', 'what': 'Converts the verdict into the JavaScript result payload.'},
                {'n': 9, 'who': 'Bridge.resolve', 'what': 'Queues the reply and delivers it through the active host.'},
            ],
            'batch': [
                {'n': 1, 'who': 'Bridge.call', 'what': 'Routes analyze_csv or analyze_csv_content to its handler.'},
                {'n': 2, 'who': 'CsvParser.parseCsvText', 'what': 'Parses bounded CSV content and preserves typed bad-row results.'},
                {'n': 3, 'who': 'Bridge.startBatch', 'what': 'Registers cancellation and replies with the batch ID before events.'},
                {'n': 4, 'who': 'Engine.runBatch', 'what': 'Creates virtual-thread tasks and limits active rows with a semaphore.'},
                {'n': 5, 'who': 'EventSink.onItemStart', 'what': 'Signals each row after it acquires a worker permit.'},
                {'n': 6, 'who': 'Engine.analyzeItem', 'what': 'Validates and scores each row independently.'},
                {'n': 7, 'who': 'EventSink.onItemDone', 'what': 'Emits each result as workers complete.'},
                {'n': 8, 'who': 'EventSink.onProgress', 'what': 'Emits progress at most every forty milliseconds.'},
                {'n': 9, 'who': 'Bridge.cancelBatch', 'what': 'Sets the token; unstarted rows stop and active rows return NotVerified.'},
                {'n': 10, 'who': 'EventSink.onBatchDone', 'what': 'Emits final results, then the bridge removes the batch token.'},
            ],
        },
        'concurrency': [
            'Bridge defaults to eight active rows and caps the requested limit at 32.',
            'Each row has a virtual thread, but semaphore permits bound concurrent analysis.',
            'The engine caller aggregates results; workers do not update shared counters.',
            'One failed row becomes ExecutionPanicked NotVerified, while remaining rows continue.',
            'Cancellation is cooperative; unstarted rows are skipped and running rows return BatchCancelled.',
            'AI provider calls use callLock for spacing and stateLock for shared settings and counters.',
        ],
    }
    JSON_PATH.write_text(json.dumps(data, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')
    print(f'WROTE {JSON_PATH}: {len(classes)} types, {sum(len(c["methods"]) for c in classes)} method rows, {len(builtins)} built-ins')


def main():
    parser = argparse.ArgumentParser(description="Build the offline Java backend map.")
    parser.add_argument("--check", action="store_true", help="Validate JSON against scoped Java sources.")
    parser.add_argument("--bootstrap", action="store_true", help="Rebuild JSON from Java declarations.")
    args = parser.parse_args()
    if args.bootstrap:
        bootstrap()
    data = json.loads(JSON_PATH.read_text(encoding="utf-8"))
    result = check(data)
    if args.check or result:
        raise SystemExit(result)
    output = render(data)
    scripts = re.findall(r"<script>(.*?)</script>", output, re.S)
    if sum(len(script.splitlines()) for script in scripts) > 120:
        raise SystemExit("JavaScript exceeds 120 lines")
    if re.search(r"(?:src|href)=[\"']https?://", output):
        raise SystemExit("External asset found")
    HTML_PATH.write_text(output, encoding="utf-8")
    print(f"WROTE {HTML_PATH} ({len(output):,} characters)")


if __name__ == "__main__":
    main()
