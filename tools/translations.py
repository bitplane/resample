#!/usr/bin/env python3
"""Resample's translations: English in app/src/main/res/values/strings.xml is the only thing edited
by hand; every other language is data in translations/<code>.json, each entry stamped with a hash
of the English it was translated from. The build generates Android resources from those, keeping
only entries whose English hasn't changed since, so a stale translation never ships: it shows in
English until it's done again. See translations/README.md.

    tools/translations.py status [--strict] [CODE...]   what's done, stale or missing
    tools/translations.py export CODE                   work file of what CODE needs: translations/work/CODE.todo.json
    tools/translations.py export --all                  every language's gaps in one file, for small updates: work/all.todo.json
    tools/translations.py import CODE [FILE]            validate and merge CODE.done.json into translations/CODE.json
    tools/translations.py import --all [FILE]           the same for work/all.done.json, every language at once
    tools/translations.py generate OUTDIR               Android res/values-*/strings.xml for the build
    tools/translations.py check                         validate every translation file (CI)

Standard library only.
"""
import hashlib
import json
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ENGLISH = ROOT / "app/src/main/res/values/strings.xml"
DIR = ROOT / "translations"
WORK = DIR / "work"

PLACEHOLDER = re.compile(r"%(?:\d+\$)?[-#+ 0,(]*\d*(?:\.\d+)?[sdfxXeEgGc%]")

# The plural categories each language uses (CLDR). "other" is always needed; the rest are checked
# as warnings, since which categories a phone knows depends on its Android version.
PLURALS = {
    "ar": ["zero", "one", "two", "few", "many", "other"],
    "be": ["one", "few", "many", "other"], "ru": ["one", "few", "many", "other"], "uk": ["one", "few", "many", "other"],
    "pl": ["one", "few", "many", "other"], "lt": ["one", "few", "many", "other"],
    "cs": ["one", "few", "many", "other"], "sk": ["one", "few", "many", "other"],
    "hr": ["one", "few", "other"], "sr": ["one", "few", "other"], "ro": ["one", "few", "other"],
    "sl": ["one", "two", "few", "other"], "iw": ["one", "two", "other"], "lv": ["zero", "one", "other"],
    "fr": ["one", "many", "other"], "es": ["one", "many", "other"], "pt": ["one", "many", "other"],
    "it": ["one", "many", "other"], "ca": ["one", "many", "other"],
    "ja": ["other"], "zh": ["other"], "ko": ["other"], "vi": ["other"], "th": ["other"], "in": ["other"],
    "ms": ["other"], "my": ["other"], "km": ["other"], "lo": ["other"],
}


def load_locales():
    return json.loads((DIR / "locales.json").read_text())["locales"]


def unescape(text):
    """An Android string resource's text, as plain text: \\n, \\', \\" and friends undone."""
    out = []
    i = 0
    while i < len(text):
        c = text[i]
        if c == "\\" and i + 1 < len(text):
            n = text[i + 1]
            out.append({"n": "\n", "t": "\t"}.get(n, n))
            i += 2
            continue
        out.append(c)
        i += 1
    return "".join(out).strip()


def escape(text):
    """Plain text as an Android string resource's content (XML escaping is ElementTree's job)."""
    s = text.replace("\\", "\\\\").replace("'", "\\'").replace('"', '\\"').replace("\n", "\\n").replace("\t", "\\t")
    if s[:1] in ("@", "?"):
        s = "\\" + s
    return s


def english():
    """Every translatable English entry: id -> {kind, value, note}. value is a string, a list (arrays)
    or a dict of quantities (plurals). Translator notes come from translations/notes.json."""
    notes = json.loads((ROOT / "translations" / "notes.json").read_text())
    root = ET.parse(ENGLISH).getroot()
    entries = {}
    for e in root:
        name = e.get("name")
        if e.get("translatable") == "false":
            continue
        if e.tag == "string":
            value = unescape("".join(e.itertext()))
        elif e.tag == "string-array":
            value = [unescape("".join(i.itertext())) for i in e]
        elif e.tag == "plurals":
            value = {i.get("quantity"): unescape("".join(i.itertext())) for i in e}
        else:
            continue
        entries[name] = {"kind": e.tag, "value": value, "note": note_for(name, e.tag, notes)}
    return entries


def note_for(name, kind, notes):
    if name in notes["strings"]:
        return notes["strings"][name]
    for rule in notes["patterns"]:
        if re.fullmatch(rule["match"], name):
            return rule["note"]
    return ""


def digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, ensure_ascii=False).encode()).hexdigest()[:16]


def load(code):
    f = DIR / f"{code}.json"
    return json.loads(f.read_text()) if f.exists() else {"code": code, "strings": {}}


def save(code, data):
    data["strings"] = dict(sorted(data["strings"].items()))
    (DIR / f"{code}.json").write_text(json.dumps(data, ensure_ascii=False, indent=1) + "\n")


def state(eng, data):
    """(current, stale, missing) ids for one language."""
    current, stale, missing = [], [], []
    for name, e in eng.items():
        t = data["strings"].get(name)
        if t is None:
            missing.append(name)
        elif t["en"] != digest(e["value"]):
            stale.append(name)
        else:
            current.append(name)
    return current, stale, missing


def placeholders(text):
    return sorted(PLACEHOLDER.findall(text))


def problems(code, name, e, value):
    """What's wrong with a translation [value] of English entry [e]: (errors, warnings)."""
    errors, warnings = [], []
    kind = e["kind"]
    lang = code.split("-")[0]
    lang = {"he": "iw", "id": "in"}.get(lang, lang)
    if kind == "string":
        if not isinstance(value, str) or not value.strip():
            return [f"{name}: should be a non-empty string"], []
        if placeholders(value) != placeholders(e["value"]):
            errors.append(f"{name}: placeholders {placeholders(value)} should be {placeholders(e['value'])}")
        if len(e["value"]) <= 20 and len(value) > max(3 * len(e["value"]), 24):
            warnings.append(f"{name}: much longer than the English ({len(value)} vs {len(e['value'])} characters); it may not fit")
    elif kind == "string-array":
        if not isinstance(value, list) or not value or not all(isinstance(v, str) and v.strip() for v in value):
            errors.append(f"{name}: should be a non-empty list of non-empty strings")
    elif kind == "plurals":
        if not isinstance(value, dict) or "other" not in value:
            return [f"{name}: plurals need at least \"other\""], []
        want = placeholders(e["value"]["other"])
        for q, v in value.items():
            if q not in ("zero", "one", "two", "few", "many", "other"):
                errors.append(f"{name}: unknown quantity {q}")
            elif placeholders(v) != want:
                errors.append(f"{name}[{q}]: placeholders {placeholders(v)} should be {want}")
        for q in PLURALS.get(lang, ["one", "other"]):
            if q not in value:
                warnings.append(f"{name}: {lang} usually needs a \"{q}\" form")
    return errors, warnings


def cmd_status(args):
    strict = "--strict" in args
    codes = [a for a in args if not a.startswith("--")]
    eng = english()
    bad = []
    total = len(eng)
    for loc in load_locales():
        if codes and loc["code"] not in codes:
            continue
        current, stale, missing = state(eng, load(loc["code"]))
        mark = "ok" if not stale and not missing else "  "
        print(f"{mark} {loc['code']:7} {loc['name']:28} {len(current):4}/{total}  stale {len(stale):3}  missing {len(missing):3}")
        if stale or missing:
            bad.append(loc["code"])
    if bad:
        print(f"\n{len(bad)} languages incomplete. Incomplete strings show in English.", file=sys.stderr)
        if strict:
            sys.exit(1)


def relevant(glossary, entry):
    """The glossary terms that appear in [entry]'s English: all a small update needs to see."""
    text = json.dumps(entry["value"], ensure_ascii=False).lower()
    out = {}
    for term, meaning in glossary.items():
        words = [w.strip() for part in term.lower().split("/") for w in [part] if w.strip()]
        if any(re.search(r"\b" + re.escape(w.split(" (")[0]) + r"\b", text) for w in words):
            out[term] = meaning
    return out


def cmd_export_all():
    """Every language's missing and stale entries in one file. For updates after the first run,
    when each language needs only a few strings: one pass over everything, not one per language."""
    eng = english()
    terms = json.loads((DIR / "glossary.json").read_text())["terms"]
    todo = {"brief": "Small update: see \"Small updates\" in translations/README.md.", "languages": []}
    count = 0
    for loc in load_locales():
        code = loc["code"]
        data = load(code)
        _, stale, missing = state(eng, data)
        if not stale and not missing:
            continue
        gfile = DIR / "glossary" / f"{code}.json"
        translated = json.loads(gfile.read_text()) if gfile.exists() else {}
        entries = []
        for name in missing + stale:
            e = eng[name]
            used = relevant(terms, e)
            item = {"id": name, "kind": e["kind"], "english": e["value"], "note": e["note"],
                    "glossary": {t: translated.get(t, "(not settled yet: " + used[t] + ")") for t in used}}
            if name in stale:
                item["previous_translation"] = data["strings"][name]["value"]
            item["translation"] = None
            entries.append(item)
        count += len(entries)
        todo["languages"].append({"code": code, "language": loc["name"],
                                  "plural_forms": PLURALS.get(code.split("-")[0], ["one", "other"]), "entries": entries})
    WORK.mkdir(parents=True, exist_ok=True)
    out = WORK / "all.todo.json"
    out.write_text(json.dumps(todo, ensure_ascii=False, indent=1) + "\n")
    print(f"{out}: {count} entries across {len(todo['languages'])} languages")


def cmd_export(args):
    if args and args[0] == "--all":
        return cmd_export_all()
    code = args[0]
    loc = next(l for l in load_locales() if l["code"] == code)
    eng = english()
    data = load(code)
    _, stale, missing = state(eng, data)
    glossary_file = DIR / "glossary" / f"{code}.json"
    todo = {
        "code": code,
        "language": loc["name"],
        "brief": "See translations/README.md. Fill in \"translation\" for every entry; keep placeholders exactly.",
        "glossary": json.loads((DIR / "glossary.json").read_text()),
        "glossary_translated": json.loads(glossary_file.read_text()) if glossary_file.exists() else {},
        "plural_forms": PLURALS.get(code.split("-")[0], ["one", "other"]),
        "entries": [],
    }
    for name in missing + stale:
        e = eng[name]
        item = {"id": name, "kind": e["kind"], "english": e["value"], "note": e["note"]}
        if name in stale:
            item["previous_translation"] = data["strings"][name]["value"]
        item["translation"] = None
        todo["entries"].append(item)
    WORK.mkdir(parents=True, exist_ok=True)
    out = WORK / f"{code}.todo.json"
    out.write_text(json.dumps(todo, ensure_ascii=False, indent=1) + "\n")
    print(f"{out}: {len(todo['entries'])} entries ({len(missing)} missing, {len(stale)} stale)")


def cmd_import(args):
    if args and args[0] == "--all":
        src = Path(args[1]) if len(args) > 1 else WORK / "all.done.json"
        failed = False
        for lang in json.loads(src.read_text())["languages"]:
            try:
                import_entries(lang["code"], lang["entries"])
            except SystemExit:
                failed = True
        if failed:
            sys.exit(1)
        return
    code = args[0]
    src = Path(args[1]) if len(args) > 1 else WORK / f"{code}.done.json"
    import_entries(code, json.loads(src.read_text())["entries"])


def import_entries(code, items):
    eng = english()
    data = load(code)
    errors, warnings, merged = [], [], 0
    for item in items:
        name = item["id"]
        value = item.get("translation")
        if name not in eng:
            warnings.append(f"{name}: no longer in the English; skipped")
            continue
        if value is None:
            continue
        e, w = problems(code, name, eng[name], value)
        errors += e
        warnings += w
        if not e:
            data["strings"][name] = {"en": digest(eng[name]["value"]), "value": value}
            merged += 1
    for w in warnings:
        print("warning:", w)
    for e in errors:
        print("error:", e)
    save(code, data)
    print(f"{code}: merged {merged}, {len(errors)} rejected, {len(warnings)} warnings")
    if errors:
        sys.exit(1)


def cmd_check(args):
    eng = english()
    failed = False
    for loc in load_locales():
        data = load(loc["code"])
        for name, t in data["strings"].items():
            if name not in eng:
                continue
            e, _ = problems(loc["code"], name, eng[name], t["value"])
            for msg in e:
                print(f"error: {loc['code']}: {msg}")
                failed = True
    sys.exit(1 if failed else 0)


def cmd_generate(args):
    out = Path(args[0])
    eng = english()
    order = list(eng)
    written = 0
    # Start clean, so a language that's gone leaves nothing behind.
    if out.exists():
        for f in out.glob("values-*/strings.xml"):
            f.unlink()
    for loc in load_locales():
        data = load(loc["code"])
        current, _, _ = state(eng, data)
        if not current:
            continue
        keep = set(current)
        root = ET.Element("resources")
        for name in order:
            if name not in keep:
                continue
            kind = eng[name]["kind"]
            value = data["strings"][name]["value"]
            el = ET.SubElement(root, kind, name=name)
            if kind == "string":
                el.text = escape(value)
            elif kind == "string-array":
                for v in value:
                    ET.SubElement(el, "item").text = escape(v)
            else:
                for q, v in value.items():
                    ET.SubElement(el, "item", quantity=q).text = escape(v)
        ET.indent(root, "    ")
        xml = '<?xml version="1.0" encoding="utf-8"?>\n<!-- Generated by tools/translations.py from translations/' + loc["code"] + '.json. Don\'t edit. -->\n' + ET.tostring(root, encoding="unicode") + "\n"
        for qualifier in loc["android"]:
            d = out / f"values-{qualifier}"
            d.mkdir(parents=True, exist_ok=True)
            (d / "strings.xml").write_text(xml)
            written += 1
    done = sum(1 for loc in load_locales() if not any(state(eng, load(loc["code"]))[1:]))
    print(f"translations: {written} resource folders; {done} of {len(load_locales())} languages complete (the rest show some English)")


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        sys.exit(2)
    {"status": cmd_status, "export": cmd_export, "import": cmd_import, "generate": cmd_generate, "check": cmd_check}[sys.argv[1]](sys.argv[2:])


if __name__ == "__main__":
    main()
