#!/usr/bin/env python3
"""
Movitop — build `lite_router.bin`, the compact timetable file read by the
pure-Kotlin "lite" routing engine (app/.../lite/LiteEngine.kt).

Why: the full MOTIS engine (libmotis.so + a ~1.7GB graph) only runs on 64-bit
devices with plenty of RAM and storage. Small/old devices (32-bit Android,
1-2GB RAM, 8GB storage — e.g. 2.5" keypad phones) instead route with a small
RAPTOR implementation in Kotlin over this file, which is memory-mapped on the
device (so it does not count against the Java heap) and is only a few tens of
MB.

Contents (all little-endian, see the FORMAT block below — LiteData.kt reads
exactly this layout, bump VERSION on any change):
  - stops (coordinates, names, sign codes, city), and walking footpaths
    between stops closer than FOOTPATH_MAX_M;
  - "patterns" (a route's exact stop sequence, RAPTOR-style), each with its
    trips sorted by departure and a trip x stop matrix of minute-of-day times
    (no overtaking inside one pattern — overtaking trips get their own pattern);
  - service calendars as one 64-bit "active on day N" mask per service;
  - a tiny geocoding index: cities and streets (centroids of the stops on
    them), parsed from the Israeli feed's stop_desc ("רחוב: X עיר: Y ...").

Usage:
  python3 build_lite_router.py --gtfs movitop_data/israel-optimized.zip \
                               --output movitop_data/data/lite_router.bin
"""

from __future__ import annotations

import argparse
import datetime as dt
import math
import re
import struct
import zipfile
from collections import defaultdict
from pathlib import Path

import numpy as np
import pandas as pd

MAGIC = b"MVLR"
VERSION = 1
MAX_DAYS = 64
FOOTPATH_MAX_M = 400.0
# Straight-line distance → walking seconds: ~1.25 detour factor at ~1.25 m/s,
# i.e. one second per straight-line meter. Kept in sync with LiteEngine.kt.
WALK_SECONDS_PER_METER = 1.0

FLAG_NO_PICKUP = 1
FLAG_NO_DROPOFF = 2

# FORMAT (section order is fixed; the header stores each section's byte offset)
SECTIONS = [
    "strings_offsets", "strings_blob",
    "stop_lat", "stop_lon", "stop_name", "stop_code", "stop_gtfs_id", "stop_city",
    "stop_pat_start", "stop_pat_pattern", "stop_pat_pos",
    "fp_start", "fp_to", "fp_sec",
    "route_short", "route_long", "route_agency", "route_color", "route_type",
    "pat_route", "pat_headsign", "pat_nstops", "pat_stops_off", "pat_ntrips", "pat_first_trip", "pat_times_off",
    "pat_stops", "pat_flags",
    "trip_service", "times",
    "service_mask",
    "city_name", "city_lat", "city_lon", "city_nstops",
    "street_name", "street_city", "street_lat", "street_lon",
    "stop_name_en", "city_name_en",
    "trip_id_sorted", "trip_id_sorted_trip",
]


class Strings:
    def __init__(self) -> None:
        self.index: dict[str, int] = {}
        self.items: list[str] = []

    def id(self, s: str | None) -> int:
        if s is None:
            return -1
        s = str(s).strip()
        if not s or s == "nan":
            return -1
        i = self.index.get(s)
        if i is None:
            i = len(self.items)
            self.index[s] = i
            self.items.append(s)
        return i


def haversine_m(lat1, lon1, lat2, lon2):
    lat1, lon1, lat2, lon2 = map(np.radians, (lat1, lon1, lat2, lon2))
    a = np.sin((lat2 - lat1) / 2) ** 2 + np.cos(lat1) * np.cos(lat2) * np.sin((lon2 - lon1) / 2) ** 2
    return 2 * 6371000.0 * np.arcsin(np.sqrt(a))


def gtfs_seconds(series: pd.Series) -> np.ndarray:
    parts = series.str.split(":", n=2, expand=True)
    return (parts[0].astype(np.int64) * 3600 + parts[1].astype(np.int64) * 60 + parts[2].astype(np.int64)).to_numpy()


DESC_RE = re.compile(r"רחוב:\s*(.*?)\s*עיר:\s*(.*?)\s*רציף:")


def parse_desc(desc: str) -> tuple[str | None, str | None]:
    m = DESC_RE.search(desc or "")
    if not m:
        return None, None
    street, city = m.group(1).strip(), m.group(2).strip()
    # "בן יהודה 74" -> "בן יהודה"; a bare road number ("553") is not a street name.
    street = re.sub(r"\s+\d+[א-ת]?$", "", street).strip()
    if not street or street.isdigit():
        street = None
    return street or None, city or None


def build(gtfs_zip: Path, output: Path) -> None:
    z = zipfile.ZipFile(gtfs_zip)

    def read(name, **kw):
        return pd.read_csv(z.open(name), encoding="utf-8-sig", **kw)

    strings = Strings()

    print("stops ...")
    stops = read("stops.txt", dtype=str)
    stops = stops[stops.get("location_type", "0").fillna("0").isin(["0", ""])].reset_index(drop=True)
    stops["lat"] = stops.stop_lat.astype(float)
    stops["lon"] = stops.stop_lon.astype(float)
    gtfs_to_idx = {sid: i for i, sid in enumerate(stops.stop_id)}
    n_stops = len(stops)

    print("routes / agencies ...")
    agency = read("agency.txt", dtype=str).set_index("agency_id")["agency_name"].to_dict()
    routes = read("routes.txt", dtype=str).reset_index(drop=True)
    route_idx = {rid: i for i, rid in enumerate(routes.route_id)}

    print("calendar ...")
    cal = read("calendar.txt", dtype=str)
    start_dates = pd.to_datetime(cal.start_date, format="%Y%m%d")
    end_dates = pd.to_datetime(cal.end_date, format="%Y%m%d")
    base = start_dates.min().date()
    span = (end_dates.max().date() - base).days + 1
    n_days = min(MAX_DAYS, span)
    if span > MAX_DAYS:
        print(f"  feed spans {span} days, keeping the first {MAX_DAYS}")
    weekday_cols = ["monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday"]
    service_idx: dict[str, int] = {}
    masks: list[int] = []
    for row, sd, ed in zip(cal.itertuples(index=False), start_dates, end_dates):
        mask = 0
        for d in range(n_days):
            day = base + dt.timedelta(days=d)
            if sd.date() <= day <= ed.date() and getattr(row, weekday_cols[day.weekday()]) == "1":
                mask |= 1 << d
        service_idx[row.service_id] = len(masks)
        masks.append(mask)
    if "calendar_dates.txt" in z.namelist():
        cd = read("calendar_dates.txt", dtype=str)
        for row in cd.itertuples(index=False):
            d = (dt.datetime.strptime(row.date, "%Y%m%d").date() - base).days
            if not 0 <= d < n_days:
                continue
            if row.service_id not in service_idx:
                service_idx[row.service_id] = len(masks)
                masks.append(0)
            i = service_idx[row.service_id]
            if row.exception_type == "1":
                masks[i] |= 1 << d
            else:
                masks[i] &= ~(1 << d)

    print("trips ...")
    trips = read("trips.txt", dtype=str, usecols=["route_id", "service_id", "trip_id", "trip_headsign"])
    trip_meta = {
        r.trip_id: (route_idx.get(r.route_id, -1), service_idx.get(r.service_id, -1), r.trip_headsign)
        for r in trips.itertuples(index=False)
    }

    print("stop_times (this is the big one) ...")
    st = read(
        "stop_times.txt",
        usecols=["trip_id", "departure_time", "stop_id", "stop_sequence", "pickup_type", "drop_off_type"],
        dtype={"trip_id": str, "departure_time": str, "stop_id": str, "stop_sequence": np.int32,
               "pickup_type": "Int8", "drop_off_type": "Int8"},
    )
    st["stop"] = st.stop_id.map(gtfs_to_idx)
    st = st[st.stop.notna()]
    st["stop"] = st.stop.astype(np.int32)
    st["minute"] = ((gtfs_seconds(st.departure_time) + 30) // 60).astype(np.int32)
    st["pflags"] = (
        (st.pickup_type.fillna(0).astype(np.int8) == 1).astype(np.int8) * FLAG_NO_PICKUP
        + (st.drop_off_type.fillna(0).astype(np.int8) == 1).astype(np.int8) * FLAG_NO_DROPOFF
    )
    st = st.sort_values(["trip_id", "stop_sequence"], kind="stable")
    trip_ids = st.trip_id.to_numpy()
    stop_arr = st.stop.to_numpy()
    min_arr = st.minute.to_numpy()
    flag_arr = st["pflags"].to_numpy().astype(np.int8)
    boundaries = np.flatnonzero(trip_ids[1:] != trip_ids[:-1]) + 1
    starts = np.concatenate(([0], boundaries))
    ends = np.concatenate((boundaries, [len(trip_ids)]))
    del st

    print(f"grouping {len(starts)} trips into patterns ...")
    groups: dict[tuple, list[tuple[int, np.ndarray]]] = defaultdict(list)
    for s, e in zip(starts, ends):
        tid = trip_ids[s]
        meta = trip_meta.get(tid)
        if meta is None or meta[0] < 0 or meta[1] < 0 or e - s < 2:
            continue
        if masks[meta[1]] == 0:
            continue
        key = (meta[0], meta[2] if isinstance(meta[2], str) else "", stop_arr[s:e].tobytes(), flag_arr[s:e].tobytes())
        groups[key].append((meta[1], min_arr[s:e].astype(np.int32), tid))

    print(f"  {len(groups)} stop-sequence groups, splitting overtaking trips ...")
    patterns = []  # (route, headsign, stops ndarray, flags ndarray, [(service, times)])
    for (route, headsign, stops_b, flags_b), trip_list in groups.items():
        trip_list.sort(key=lambda t: (t[1][0], t[1][-1]))
        chains: list[list[tuple[int, np.ndarray]]] = []
        for trip in trip_list:
            for chain in chains:
                if np.all(chain[-1][1] <= trip[1]):
                    chain.append(trip)
                    break
            else:
                chains.append([trip])
        stops_np = np.frombuffer(stops_b, dtype=stop_arr.dtype).astype(np.int32)
        flags_np = np.frombuffer(flags_b, dtype=np.int8).astype(np.uint8)
        for chain in chains:
            patterns.append((route, headsign, stops_np, flags_np, chain))
    print(f"  {len(patterns)} patterns")

    # --- flatten patterns / trips / times ---------------------------------
    pat_route, pat_headsign, pat_nstops, pat_stops_off, pat_ntrips, pat_first_trip, pat_times_off = ([] for _ in range(7))
    pat_stops_parts, pat_flags_parts, trip_service, times_parts, trip_gtfs_ids = [], [], [], [], []
    stops_off = trips_off = times_off = 0
    for route, headsign, stops_np, flags_np, chain in patterns:
        pat_route.append(route)
        pat_headsign.append(strings.id(headsign))
        pat_nstops.append(len(stops_np))
        pat_stops_off.append(stops_off)
        pat_ntrips.append(len(chain))
        pat_first_trip.append(trips_off)
        pat_times_off.append(times_off)
        pat_stops_parts.append(stops_np)
        pat_flags_parts.append(flags_np)
        mat = np.stack([t[1] for t in chain]).astype(np.int64)
        if mat.max() > 65535:
            raise ValueError("time out of uint16 range")
        times_parts.append(mat.astype(np.uint16).ravel())
        trip_service.extend(t[0] for t in chain)
        trip_gtfs_ids.extend(t[2] for t in chain)
        stops_off += len(stops_np)
        trips_off += len(chain)
        times_off += mat.size
    pat_stops = np.concatenate(pat_stops_parts).astype(np.int32)
    pat_flags = np.concatenate(pat_flags_parts).astype(np.uint8)
    times = np.concatenate(times_parts).astype(np.uint16)

    print("stop -> patterns index ...")
    pat_of_entry = np.repeat(np.arange(len(patterns), dtype=np.int32), pat_nstops)
    pos_of_entry = np.concatenate([np.arange(n, dtype=np.int32) for n in pat_nstops])
    order = np.lexsort((pos_of_entry, pat_of_entry, pat_stops))
    sp_pattern = pat_of_entry[order]
    sp_pos = pos_of_entry[order]
    counts = np.bincount(pat_stops, minlength=n_stops)
    sp_start = np.concatenate(([0], np.cumsum(counts))).astype(np.int32)

    print("footpaths ...")
    lat = stops.lat.to_numpy()
    lon = stops.lon.to_numpy()
    cell = 0.005
    cx = np.floor(lon / cell).astype(np.int64)
    cy = np.floor(lat / cell).astype(np.int64)
    grid: dict[tuple[int, int], list[int]] = defaultdict(list)
    for i, key in enumerate(zip(cx, cy)):
        grid[key].append(i)
    grid_np = {k: np.array(v, dtype=np.int64) for k, v in grid.items()}
    fp_lists_to: list[np.ndarray] = []
    fp_lists_sec: list[np.ndarray] = []
    for i in range(n_stops):
        cand = [grid_np.get((cx[i] + dx, cy[i] + dy)) for dx in (-1, 0, 1) for dy in (-1, 0, 1)]
        cand = np.concatenate([c for c in cand if c is not None])
        cand = cand[cand != i]
        d = haversine_m(lat[i], lon[i], lat[cand], lon[cand])
        keep = d <= FOOTPATH_MAX_M
        c, d = cand[keep], d[keep]
        o = np.argsort(d)
        fp_lists_to.append(c[o].astype(np.int32))
        fp_lists_sec.append(np.maximum(30, np.round(d[o] * WALK_SECONDS_PER_METER)).astype(np.uint16))
    fp_counts = np.array([len(a) for a in fp_lists_to])
    fp_start = np.concatenate(([0], np.cumsum(fp_counts))).astype(np.int32)
    fp_to = np.concatenate(fp_lists_to).astype(np.int32)
    fp_sec = np.concatenate(fp_lists_sec).astype(np.uint16)
    print(f"  {len(fp_to)} footpaths")

    english: dict[str, str] = {}
    if "translations.txt" in z.namelist():
        tr = read("translations.txt", dtype=str)
        if {"trans_id", "lang", "translation"} <= set(tr.columns):
            tr = tr[tr.lang.str.upper() == "EN"]
            english = dict(zip(tr.trans_id.str.strip(), tr.translation.str.strip()))

    print("geocoding index (cities / streets) ...")
    parsed = [parse_desc(d) for d in stops.stop_desc.fillna("")]
    city_stops: dict[str, list[int]] = defaultdict(list)
    street_stops: dict[tuple[str, str], list[int]] = defaultdict(list)
    for i, (street, city) in enumerate(parsed):
        if city:
            city_stops[city].append(i)
            if street:
                street_stops[(street, city)].append(i)
    city_names = sorted(city_stops)
    city_index = {c: i for i, c in enumerate(city_names)}
    city_lat = [float(np.median(lat[city_stops[c]])) for c in city_names]
    city_lon = [float(np.median(lon[city_stops[c]])) for c in city_names]
    # Snap to the actual stop nearest the median, so a city "center" is always
    # somewhere buses actually go rather than an empty field between suburbs.
    for k, c in enumerate(city_names):
        idx = np.array(city_stops[c])
        d = haversine_m(city_lat[k], city_lon[k], lat[idx], lon[idx])
        j = idx[int(np.argmin(d))]
        city_lat[k], city_lon[k] = float(lat[j]), float(lon[j])
    street_keys = sorted(street_stops)
    street_lat, street_lon = [], []
    for key in street_keys:
        idx = np.array(street_stops[key])
        mlat, mlon = float(np.mean(lat[idx])), float(np.mean(lon[idx]))
        d = haversine_m(mlat, mlon, lat[idx], lon[idx])
        j = idx[int(np.argmin(d))]
        street_lat.append(float(lat[j]))
        street_lon.append(float(lon[j]))
    stop_city = np.array([city_index[c] if c else -1 for _, c in parsed], dtype=np.int32)
    print(f"  {len(city_names)} cities, {len(street_keys)} streets")

    def code_int(v) -> int:
        try:
            return int(v)
        except (TypeError, ValueError):
            return 0

    def gtfs_int(v) -> int:
        try:
            return int(v)
        except (TypeError, ValueError):
            return -1

    def color_int(v) -> int:
        if isinstance(v, str) and re.fullmatch(r"[0-9A-Fa-f]{6}", v.strip()):
            return int(v.strip(), 16)
        return -1

    sections = {
        "stop_lat": np.round(lat * 1e6).astype(np.int32),
        "stop_lon": np.round(lon * 1e6).astype(np.int32),
        "stop_name": np.array([strings.id(n) for n in stops.stop_name], dtype=np.int32),
        "stop_code": np.array([code_int(c) for c in stops.stop_code], dtype=np.int32),
        "stop_gtfs_id": np.array([gtfs_int(s) for s in stops.stop_id], dtype=np.int32),
        "stop_city": stop_city,
        "stop_pat_start": sp_start,
        "stop_pat_pattern": sp_pattern.astype(np.int32),
        "stop_pat_pos": sp_pos.astype(np.int32),
        "fp_start": fp_start,
        "fp_to": fp_to,
        "fp_sec": fp_sec,
        "route_short": np.array([strings.id(v) for v in routes.route_short_name], dtype=np.int32),
        "route_long": np.array([strings.id(v) for v in routes.route_long_name], dtype=np.int32),
        "route_agency": np.array([strings.id(agency.get(a)) for a in routes.agency_id], dtype=np.int32),
        "route_color": np.array([color_int(c) for c in routes.get("route_color", pd.Series([None] * len(routes)))], dtype=np.int32),
        "route_type": routes.route_type.astype(np.int32).to_numpy(),
        "pat_route": np.array(pat_route, dtype=np.int32),
        "pat_headsign": np.array(pat_headsign, dtype=np.int32),
        "pat_nstops": np.array(pat_nstops, dtype=np.int32),
        "pat_stops_off": np.array(pat_stops_off, dtype=np.int32),
        "pat_ntrips": np.array(pat_ntrips, dtype=np.int32),
        "pat_first_trip": np.array(pat_first_trip, dtype=np.int32),
        "pat_times_off": np.array(pat_times_off, dtype=np.int32),
        "pat_stops": pat_stops,
        "pat_flags": pat_flags,
        "trip_service": np.array(trip_service, dtype=np.uint16),
        "times": times,
        "service_mask": np.array(masks, dtype=np.uint64),
        "city_name": np.array([strings.id(c) for c in city_names], dtype=np.int32),
        "city_lat": np.round(np.array(city_lat) * 1e6).astype(np.int32),
        "city_lon": np.round(np.array(city_lon) * 1e6).astype(np.int32),
        "city_nstops": np.array([len(city_stops[c]) for c in city_names], dtype=np.int32),
        "street_name": np.array([strings.id(s) for s, _ in street_keys], dtype=np.int32),
        "street_city": np.array([city_index[c] for _, c in street_keys], dtype=np.int32),
        "street_lat": np.round(np.array(street_lat) * 1e6).astype(np.int32),
        "street_lon": np.round(np.array(street_lon) * 1e6).astype(np.int32),
        "stop_name_en": np.array([strings.id(english.get(str(n).strip())) for n in stops.stop_name], dtype=np.int32),
        "city_name_en": np.array([strings.id(english.get(c)) for c in city_names], dtype=np.int32),
    }
    # GTFS trip_id -> trip index, sorted by trip_id for binary search on the
    # device (the line-times screen looks trips up by id; see LiteData.tripIndex).
    trip_order = sorted(range(len(trip_gtfs_ids)), key=lambda i: trip_gtfs_ids[i])
    sections["trip_id_sorted"] = np.array([strings.id(trip_gtfs_ids[i]) for i in trip_order], dtype=np.int32)
    sections["trip_id_sorted_trip"] = np.array(trip_order, dtype=np.int32)
    if len(masks) > 65535:
        raise ValueError(f"{len(masks)} services do not fit trip_service's uint16")

    blob = bytearray()
    offs = [0]
    for s in strings.items:
        blob += s.encode("utf-8")
        offs.append(len(blob))
    sections["strings_offsets"] = np.array(offs, dtype=np.int32)
    sections["strings_blob"] = np.frombuffer(bytes(blob), dtype=np.uint8)

    counts_hdr = [n_stops, len(routes), len(patterns), len(trip_service), len(masks),
                  len(strings.items), len(city_names), len(street_keys), len(fp_to), len(pat_stops)]
    base_epoch_day = (base - dt.date(1970, 1, 1)).days
    header_fmt = "<4si" + "i" * 2 + "i" * len(counts_hdr) + "q" * len(SECTIONS)
    header_size = struct.calcsize(header_fmt)
    offsets = []
    pos = header_size
    payload = []
    for name in SECTIONS:
        arr = np.ascontiguousarray(sections[name])
        data = arr.astype(arr.dtype.newbyteorder("<"), copy=False).tobytes()
        pad = (-pos) % 8
        payload.append(b"\0" * pad)
        pos += pad
        offsets.append(pos)
        payload.append(data)
        pos += len(data)
    header = struct.pack(header_fmt, MAGIC, VERSION, base_epoch_day, n_days, *counts_hdr, *offsets)
    output.parent.mkdir(parents=True, exist_ok=True)
    with open(output, "wb") as f:
        f.write(header)
        for p in payload:
            f.write(p)
    print(f"wrote {output} ({output.stat().st_size / 1e6:.1f} MB): "
          f"base={base} days={n_days} stops={n_stops} patterns={len(patterns)} trips={len(trip_service)}")


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--gtfs", type=Path, default=Path("movitop_data/israel-optimized.zip"))
    ap.add_argument("--output", type=Path, default=Path("movitop_data/data/lite_router.bin"))
    args = ap.parse_args()
    build(args.gtfs, args.output)


if __name__ == "__main__":
    main()
