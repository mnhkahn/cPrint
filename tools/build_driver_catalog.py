#!/usr/bin/env python3
"""Builds app/src/main/assets/driver/driver_catalog.json from upstream driver data.

Sources (all redistributable driver metadata):
  * hplip + splix PPD archives (the data.txz inside the NokoPrint-format packs)
  * gutenprint's src/xml/printers.xml (printer name -> DeviceModel + IEEE-1284 id)
  * escpr's compiled model-name table (strings of libdrvescprJNI.so)

Usage: build_driver_catalog.py --out <assets/driver/dir> \
          [--hplip-ppd-dir DIR] [--splix-ppd-dir DIR] \
          [--gutenprint-xml FILE] [--escpr-so FILE]
Sections whose source is missing are skipped.
"""
import argparse
import json
import os
import re
import sys


def norm(s: str) -> str:
    return re.sub(r"[^a-z0-9]+", " ", (s or "").lower()).strip()


def parse_ppd(path: str) -> dict:
    text = open(path, encoding="latin-1", errors="replace").read()
    def attr(name):
        m = re.search(r"^\*" + re.escape(name) + r":\s*\"?([^\"\n]*)\",?\s*$", text, re.M)
        return m.group(1).strip() if m else None
    products = [p.strip() for p in re.findall(r"^\*Product:\s*\"\((.*?)\)\"", text, re.M)]
    dev = attr("1284DeviceID") or ""
    mfg = mdl = cmd = None
    for field in dev.split(";"):
        if ":" in field:
            k, v = field.split(":", 1)
            k = k.strip().upper()
            if k == "MFG": mfg = v.strip()
            elif k == "MDL": mdl = v.strip()
            elif k == "CMD": cmd = v.strip()
    return {
        "ppd": os.path.basename(path),
        "name": attr("ModelName") or attr("NickName") or os.path.basename(path)[:-4],
        "manufacturer": attr("Manufacturer") or mfg,
        "mdl": mdl,
        "cmd": cmd,
        "products": products,
        "color": (attr("ColorDevice") or "").lower() == "true",
    }


def parse_ppd_dir(d: str):
    out = []
    for name in sorted(os.listdir(d)):
        if name.lower().endswith(".ppd"):
            out.append(parse_ppd(os.path.join(d, name)))
    return out


def parse_gutenprint_xml(path: str, known_ids=None):
    """path may be printers.xml (5.2) or a directory of per-driver XML files (5.3+)."""
    import xml.etree.ElementTree as ET
    files = []
    if os.path.isdir(path):
        for name in sorted(os.listdir(path)):
            if name.endswith(".xml"):
                files.append(os.path.join(path, name))
    else:
        files.append(path)
    out = []
    for f in files:
        for _, p in ET.iterparse(f, events=("end",)):
            if not p.tag.endswith("}printer") and p.tag != "printer":
                continue
            pid = p.get("driver") or p.get("id") or ""
            name = p.get("name") or ""
            manufacturer = p.get("manufacturer") or name.split(" ")[0]
            deviceid = p.get("deviceid") or ""
            p.clear()
            if not name or not pid:
                continue
            if known_ids is not None and pid not in known_ids:
                continue
            mfg = mdl = cmd = None
            for field in deviceid.split(";"):
                if ":" in field:
                    k, v = field.split(":", 1)
                    k = k.strip().upper()
                    if k == "MFG": mfg = v.strip()
                    elif k == "MDL": mdl = v.strip()
                    elif k == "CMD": cmd = v.strip()
            out.append({
                "name": name,
                "id": pid,
                "manufacturer": manufacturer,
                "mdl": mdl,
                "cmd": cmd,
            })
    return out


def parse_brlaser_readme(path: str):
    """brlaser's README lists one tested model per ' * <maker> <model>' line."""
    out = []
    for line in open(path, encoding="utf-8", errors="replace"):
        line = line.strip()
        if line.startswith("* "):
            name = line[2:].strip()
            if not name:
                continue
            maker = name.split(" ")[0]
            out.append({
                "name": name,
                "id": name.lower().replace(" ", "-"),
                "manufacturer": maker,
                "mdl": name,
                "cmd": "PJL,PCL",
                "ppd": "generic-brother-mono.ppd",
            })
    return out


def parse_escpr_so(path: str):
    """Model names are the ones libescpr accepts verbatim as the filter's model argument."""
    data = open(path, "rb").read()
    found = set()
    pattern = re.compile(
        r"^(?:Artisan \d{3,4}|Stylus (?:Photo |Color |C[0-9]+ )?[A-Z]{1,3}[0-9]{2,4}[A-Z]{0,3}|"
        r"PictureMate PM \d{3}|PX-[A-Z0-9]{3,5}|(?:WF|WP)-\d{4} Series)$"
    )
    for m in re.finditer(rb"[\x20-\x7e]{4,48}", data):
        s = m.group(0).decode("ascii", "ignore").strip()
        if pattern.match(s):
            found.add(s)
    return sorted(found)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    ap.add_argument("--hplip-ppd-dir")
    ap.add_argument("--splix-ppd-dir")
    ap.add_argument("--gutenprint-xml")
    ap.add_argument("--gutenprint-so")
    ap.add_argument("--escpr-so")
    ap.add_argument("--brlaser-readme")
    a = ap.parse_args()

    catalog = {"version": 1, "families": {}}
    if a.hplip_ppd_dir:
        catalog["families"]["hplip"] = parse_ppd_dir(a.hplip_ppd_dir)
    if a.splix_ppd_dir:
        catalog["families"]["splix"] = parse_ppd_dir(a.splix_ppd_dir)
    if a.gutenprint_xml:
        known = None
        if a.gutenprint_so:
            data = open(a.gutenprint_so, "rb").read()
            known = set()
            for run in re.findall(rb"[\x20-\x7e]{4,}", data):
                for token in re.findall(rb"[a-z0-9]+(?:-[a-z0-9]+)+", run):
                    known.add(token.decode())
        catalog["families"]["gutenprint"] = parse_gutenprint_xml(a.gutenprint_xml, known)
    if a.escpr_so:
        catalog["families"]["escpr"] = [{"name": n, "id": n} for n in parse_escpr_so(a.escpr_so)]
    if a.brlaser_readme:
        catalog["families"]["brlaser"] = parse_brlaser_readme(a.brlaser_readme)

    os.makedirs(a.out, exist_ok=True)
    target = os.path.join(a.out, "driver_catalog.json")
    with open(target, "w", encoding="utf-8") as f:
        json.dump(catalog, f, ensure_ascii=False, separators=(",", ":"))
    counts = {k: len(v) for k, v in catalog["families"].items()}
    print("wrote", target, counts, os.path.getsize(target), "bytes")


if __name__ == "__main__":
    sys.exit(main())
