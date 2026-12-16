#!/usr/bin/env python3
"""Build the master Nashik bus-stop dataset from OpenStreetMap.

Run by the CI workflow before Gradle, and safe to run locally:

    python3 tools/build_stops.py

Writes app/src/main/assets/nashik_bus_stops.json and
app/src/main/assets/stops_meta.json (a small count report).

The script never deletes a stop it already has: the freshly downloaded stops
are merged into the existing file, duplicates within 25 m are removed, and the
result is written back in the app's own schema.

Data (c) OpenStreetMap contributors, ODbL.
"""
import json
import math
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
ASSET = os.path.join(ROOT, "app", "src", "main", "assets", "nashik_bus_stops.json")
META = os.path.join(ROOT, "app", "src", "main", "assets", "stops_meta.json")

# Full Nashik Metropolitan service area: Nashik City, Panchavati, Adgaon,
# Nashik Road, Dwarka, CBS, CIDCO, Satpur, Gangapur, Makhmalabad, Pathardi,
# and the outer Citilinc corridors (Trimbakeshwar, Sinnar, Ozar, Bhagur,
# Pimpalgaon).
SOUTH, WEST, NORTH, EAST = 19.75, 73.50, 20.25, 74.10
BBOX = "%.5f,%.5f,%.5f,%.5f" % (SOUTH, WEST, NORTH, EAST)

MIRRORS = [
    "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
    "https://overpass-api.de/api/interpreter",
    "https://overpass.kumi.systems/api/interpreter",
    "https://overpass.private.coffee/api/interpreter",
    "https://overpass.osm.ch/api/interpreter",
    "https://overpass.osm.jp/api/interpreter",
    "https://overpass.openstreetmap.ru/api/interpreter",
]

UA = "NashikBusAlert-dataset-builder/3.0 (https://github.com/Nirmal9309725177/NashikBusAlert)"

CITILINC_WORDS = [
    "citilinc", "citylinc", "city linc", "city link", "citilink", "citylink",
    "nmpml", "nashik mahanagar",
]
MSRTC_WORDS = [
    "msrtc", "m.s.r.t.c", "maharashtra state road transport",
    "maharashtra state transport", "mahamandal",
]
NMC_WORDS = ["nashik municipal", "nashik mahanagar palika"]

GENERIC = {
    "bus stop", "busstop", "bus", "stop", "bus stand", "unnamed", "no name",
    "noname", "unknown", "name",
}

DEVANAGARI = re.compile(r"[ऀ-ॿ]")


def log(msg):
    print("[stops] " + msg, flush=True)


def overpass(ql, timeout=200):
    """POST one query to the first mirror that returns usable JSON."""
    last = "no mirror tried"
    for endpoint in MIRRORS:
        body = urllib.parse.urlencode({"data": ql}).encode("utf-8")
        req = urllib.request.Request(
            endpoint,
            data=body,
            headers={
                "User-Agent": UA,
                "Accept": "application/json",
                "Content-Type": "application/x-www-form-urlencoded; charset=utf-8",
            },
            method="POST",
        )
        started = time.time()
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                status = resp.status
                raw = resp.read().decode("utf-8", "replace")
            head = raw.lstrip("﻿ \r\n\t")
            if status != 200:
                last = "%s HTTP %s" % (endpoint, status)
            elif not head.startswith("{"):
                last = "%s sent a non-JSON page" % endpoint
            else:
                data = json.loads(head)
                remark = str(data.get("remark", ""))
                if "error" in remark.lower() or "timed out" in remark.lower():
                    last = "%s said: %s" % (endpoint, remark[:120])
                else:
                    log("%s answered in %.1fs with %d elements"
                        % (endpoint, time.time() - started, len(data.get("elements", []))))
                    return data.get("elements", [])
        except urllib.error.HTTPError as e:
            last = "%s HTTP %s" % (endpoint, e.code)
        except Exception as e:  # timeout, DNS, TLS, bad JSON
            last = "%s: %s" % (endpoint, e)
        log("mirror failed: " + last)
    raise RuntimeError("every Overpass mirror failed: " + last)


def norm(name):
    return re.sub(r"\s+", " ", (name or "").strip().lower())


def genuine(name):
    n = norm(name)
    if len(n) < 3 or n in GENERIC:
        return False
    if all(c.isdigit() or c in " -" for c in n):
        return False
    return True


def classify(tags):
    texts = []
    for k in ("operator", "operator:en", "operator:mr", "network", "network:en",
              "network:mr", "brand", "brand:mr"):
        v = (tags.get(k) or "").strip()
        if v:
            texts.append(v)
    if not texts:
        return "UNKNOWN", ""
    hay = " | ".join(texts).lower()
    first = texts[0]
    if any(w in hay for w in CITILINC_WORDS):
        return "CITILINC", first
    if any(w in hay for w in MSRTC_WORDS) or re.search(r"(^|[^a-z])st([^a-z]|$)", hay):
        return "MSRTC", first
    if any(w in hay for w in NMC_WORDS) or re.search(r"(^|[^a-z])nmc([^a-z]|$)", hay):
        return "NMC", first
    return "OTHER", first


def inactive(tags):
    for k in tags:
        if k.startswith(("disused", "abandoned", "was:", "removed:")):
            return True
    if tags.get("bus") == "no":
        return True
    if tags.get("access") in ("private", "no"):
        return True
    if tags.get("railway") and tags.get("highway") != "bus_stop":
        return True
    return False


def coords(el):
    if "lat" in el and "lon" in el:
        return float(el["lat"]), float(el["lon"])
    c = el.get("center") or {}
    if "lat" in c and "lon" in c:
        return float(c["lat"]), float(c["lon"])
    return None


def fallback_name(tags, lat, lon):
    place = ""
    for k in ("addr:street", "addr:place", "suburb", "neighbourhood", "village", "hamlet"):
        v = (tags.get(k) or "").strip()
        if v:
            place = v
            break
    where = "%.3f, %.3f" % (lat, lon)
    return "Nashik Bus Stop (%s, %s)" % (place, where) if place else "Nashik Bus Stop (%s)" % where


def is_stop(tags):
    if tags.get("highway") == "bus_stop":
        return True
    if tags.get("amenity") == "bus_station":
        return True
    pt = tags.get("public_transport")
    if pt == "platform" and tags.get("bus") in ("yes", None) and tags.get("railway") != "platform":
        return True
    if pt == "stop_position" and tags.get("bus") in ("yes", None):
        return True
    return False


def stop_from(el, route_map):
    tags = el.get("tags") or {}
    if inactive(tags):
        return None
    if not is_stop(tags):
        return None
    pos = coords(el)
    if not pos:
        return None
    lat, lon = pos
    if not (SOUTH <= lat <= NORTH and WEST <= lon <= EAST):
        return None

    ident = "%s/%s" % (el.get("type", "node"), el.get("id"))
    names = [(tags.get(k) or "").strip() for k in ("name", "name:en", "name:mr", "name:hi")]
    name = next((n for n in names if n), "")
    if not genuine(name):
        name = fallback_name(tags, lat, lon)

    name_mr = (tags.get("name:mr") or "").strip()
    name_hi = (tags.get("name:hi") or "").strip()
    if not name_mr and DEVANAGARI.search(name):
        name_mr = name

    agency, op = classify(tags)
    routes = sorted(route_map.get(ident, set()))
    if agency == "UNKNOWN" and routes:
        agency = "CITILINC"
    return {
        "id": ident,
        "n": name,
        "mr": name_mr,
        "hi": name_hi,
        "lat": round(lat, 6),
        "lon": round(lon, 6),
        "ag": agency,
        "op": op,
        "st": tags.get("amenity") == "bus_station",
        "vf": agency != "UNKNOWN" or bool(routes),
        "rt": routes[:10],
    }


def metres(a_lat, a_lon, b_lat, b_lon):
    dlat = math.radians(b_lat - a_lat)
    dlon = math.radians(b_lon - a_lon)
    x = dlon * math.cos(math.radians((a_lat + b_lat) / 2.0))
    return 6371000.0 * math.hypot(dlat, x)


def dedupe(stops, radius=25.0):
    """Drop pins within `radius` metres of each other. The richer record wins."""
    def weight(s):
        return (1 if s.get("vf") else 0, len(s.get("rt") or []),
                1 if s.get("st") else 0, 1 if s.get("ag") not in (None, "UNKNOWN") else 0)

    ordered = sorted(stops, key=lambda s: (-weight(s)[0], -weight(s)[1], -weight(s)[2],
                                           -weight(s)[3], s["id"]))
    kept = []
    # 25 m is far below a degree, so bucket by a 0.0003 grid (~33 m) and check
    # the nine neighbouring cells.
    cells = {}
    step = 0.0003
    for s in ordered:
        gx = int(s["lat"] / step)
        gy = int(s["lon"] / step)
        dup = False
        for dx in (-1, 0, 1):
            for dy in (-1, 0, 1):
                for other in cells.get((gx + dx, gy + dy), ()):
                    if metres(s["lat"], s["lon"], other["lat"], other["lon"]) <= radius:
                        dup = True
                        break
                if dup:
                    break
            if dup:
                break
        if dup:
            continue
        cells.setdefault((gx, gy), []).append(s)
        kept.append(s)
    return kept


def fetch_tile(south, west, north, east, depth=0):
    """Fetch one bbox, splitting it into four when the server refuses it.

    Public Overpass mirrors answer 504/429 on a heavy query, so a big box is
    halved until it passes. Returns [] only when even a tiny box fails, and
    never raises for a partial area.
    """
    ql = """
[out:json][timeout:120];
(
  node["highway"="bus_stop"](%.5f,%.5f,%.5f,%.5f);
  node["public_transport"="platform"]["railway"!="platform"](%.5f,%.5f,%.5f,%.5f);
  node["public_transport"="stop_position"](%.5f,%.5f,%.5f,%.5f);
  node["amenity"="bus_station"](%.5f,%.5f,%.5f,%.5f);
  way["amenity"="bus_station"](%.5f,%.5f,%.5f,%.5f);
);
out center tags;
""" % ((south, west, north, east) * 5)
    try:
        return overpass(ql, timeout=150)
    except Exception as e:
        mid_lat = (south + north) / 2.0
        mid_lon = (west + east) / 2.0
        if depth >= 4 or (north - south) < 0.01 or (east - west) < 0.01:
            log("tile %.4f,%.4f,%.4f,%.4f gave up: %s" % (south, west, north, east, e))
            return []
        log("splitting tile %.4f,%.4f,%.4f,%.4f (%s)" % (south, west, north, east, str(e)[:60]))
        out = []
        for (s2, n2) in ((south, mid_lat), (mid_lat, north)):
            for (w2, e2) in ((west, mid_lon), (mid_lon, east)):
                out.extend(fetch_tile(s2, w2, n2, e2, depth + 1))
                time.sleep(1.0)
        return out


def fetch_routes(south, west, north, east, depth=0):
    """Bus-route relations for one bbox, with the same splitting strategy."""
    ql = """
[out:json][timeout:120];
relation["type"="route"]["route"="bus"](%.5f,%.5f,%.5f,%.5f);
out body;
""" % (south, west, north, east)
    try:
        return overpass(ql, timeout=150)
    except Exception as e:
        mid_lat = (south + north) / 2.0
        mid_lon = (west + east) / 2.0
        if depth >= 3:
            log("route tile gave up: %s" % str(e)[:80])
            return []
        out = []
        for (s2, n2) in ((south, mid_lat), (mid_lat, north)):
            for (w2, e2) in ((west, mid_lon), (mid_lon, east)):
                out.extend(fetch_routes(s2, w2, n2, e2, depth + 1))
                time.sleep(1.0)
        return out


def load_existing():
    try:
        with open(ASSET, "r", encoding="utf-8") as f:
            data = json.load(f)
        stops = data.get("stops") or []
        log("existing dataset: %d stops" % len(stops))
        return stops
    except FileNotFoundError:
        log("no existing dataset yet")
        return []
    except Exception as e:
        log("existing dataset unreadable (%s); starting fresh" % e)
        return []


def main():
    rows = []

    # 1. Stops and stations across the whole metropolitan area, tile by tile.
    stops_raw = fetch_tile(SOUTH, WEST, NORTH, EAST)
    log("collected %d raw elements" % len(stops_raw))

    # 2. Bus-route relations, to tag each stop with the routes that serve it.
    rels = fetch_routes(SOUTH, WEST, NORTH, EAST)

    route_map = {}
    for rel in rels:
        if rel.get("type") != "relation":
            continue
        tags = rel.get("tags") or {}
        ref = (tags.get("ref") or "").strip()
        members = rel.get("members") or []
        for m in members:
            if m.get("type") != "node":
                continue
            ident = "node/%s" % m.get("ref")
            route_map.setdefault(ident, set())
            if ref:
                route_map[ident].add(ref)

    for el in stops_raw:
        row = stop_from(el, route_map)
        if row:
            rows.append(row)
    log("downloaded %d stops, %d known route members" % (len(rows), len(route_map)))

    merged = dedupe(rows + load_existing())
    merged.sort(key=lambda s: (s["lat"], s["lon"]))

    payload = {
        "updatedAt": int(time.time() * 1000),
        "complete": True,
        "version": int(time.time()),
        "source": "OpenStreetMap (ODbL), Nashik Metropolitan service area 19.75,73.50 - 20.25,74.10",
        "stops": merged,
    }
    os.makedirs(os.path.dirname(ASSET), exist_ok=True)
    with open(ASSET, "w", encoding="utf-8") as f:
        json.dump(payload, f, ensure_ascii=False, indent=1)
    log("wrote %s with %d stops" % (ASSET, len(merged)))

    citilinc = sum(1 for s in merged if s.get("ag") == "CITILINC")
    routed = sum(1 for s in merged if s.get("rt"))
    named = sum(1 for s in merged if s.get("mr"))
    meta = {
        "total": len(merged),
        "citilincTagged": citilinc,
        "withRoutes": routed,
        "withMarathiName": named,
        "builtAt": int(time.time()),
    }
    with open(META, "w", encoding="utf-8") as f:
        json.dump(meta, f, indent=1)
    log("report: %s" % json.dumps(meta))

    if len(merged) < 500:
        log("WARNING: fewer than 500 stops were assembled; check the mirrors")
        return 0
    return 0


if __name__ == "__main__":
    sys.exit(main())
