#!/usr/bin/env bash
# Movitop — package the offline data into zips for distribution to installed
# devices via the in-app "Import updated transit data" screen
# (DataImportActivity). No server, no download — copy a zip onto the device
# over USB/SD card, then pick it in the app.
#
# Two packages:
#   full  (output.zip)       — compiled MOTIS graph + lite_router.bin +
#                              line_schedules.sqlite + israel.map (+ tzdata).
#                              For strong 64-bit devices using the full engine.
#   lite  (lite-output.zip)  — only lite_router.bin + a slimmed
#                              line_schedules.sqlite + israel.map. For small
#                              devices (32-bit, low RAM, little storage) using
#                              the lite engine.
#
# Run after build_line_schedules.py and build_lite_router.py (and, for the
# full package, compile_motis_graph.sh) have written movitop_data/data/.
#
# Usage:
#   ./package_motis_data.sh [output.zip] [lite-output.zip]
#   ./package_motis_data.sh --lite-only [lite-output.zip]

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DATA_DIR="${SCRIPT_DIR}/movitop_data"
GRAPH_DIR="${DATA_DIR}/data"
TZDATA_DIR="${DATA_DIR}/tzdata"
MAP_FILE="${DATA_DIR}/israel.map"

LITE_ONLY=0
if [[ "${1:-}" == "--lite-only" ]]; then
  LITE_ONLY=1
  shift
  OUTPUT=""
  LITE_OUTPUT="${1:-${SCRIPT_DIR}/movitop-data-lite-$(date +%Y%m%d).zip}"
else
  OUTPUT="${1:-${SCRIPT_DIR}/movitop-data-$(date +%Y%m%d).zip}"
  LITE_OUTPUT="${2:-${OUTPUT%.zip}-lite.zip}"
fi

# Resolve to absolute paths up front: the zip steps below `cd` into
# GRAPH_DIR first, so a relative path would otherwise land in there.
abs() { case "$1" in /*) echo "$1" ;; *) echo "$(pwd)/$1" ;; esac; }
[[ -n "${OUTPUT}" ]] && OUTPUT="$(abs "${OUTPUT}")"
LITE_OUTPUT="$(abs "${LITE_OUTPUT}")"

log() { echo "[package_motis_data] $*"; }

for f in lite_router.bin line_schedules.sqlite; do
  if [[ ! -f "${GRAPH_DIR}/${f}" ]]; then
    echo "ERROR: ${GRAPH_DIR}/${f} not found (build_lite_router.py / build_line_schedules.py)." >&2
    exit 1
  fi
done

if [[ "${LITE_ONLY}" -eq 0 ]]; then
  if [[ ! -f "${GRAPH_DIR}/config.yml" ]]; then
    echo "ERROR: ${GRAPH_DIR}/config.yml not found. Run compile_motis_graph.sh first (or use --lite-only)." >&2
    exit 1
  fi
  rm -f "${OUTPUT}"
  log "Full package: ${GRAPH_DIR} (+ israel.map if present) -> ${OUTPUT}"
  ( cd "${GRAPH_DIR}" && zip -r -q "${OUTPUT}" . )
  if [[ -d "${TZDATA_DIR}" ]]; then
    ( cd "${DATA_DIR}" && zip -r -q "${OUTPUT}" tzdata )
  fi
  if [[ -f "${MAP_FILE}" ]]; then
    ( cd "${DATA_DIR}" && zip -q "${OUTPUT}" israel.map )
  fi
  log "Done: ${OUTPUT} ($(du -sh "${OUTPUT}" | cut -f1))"
fi

rm -f "${LITE_OUTPUT}"
log "Lite package -> ${LITE_OUTPUT}"
# The lite package's line_schedules.sqlite leaves out the stop_times table
# (~80% of the file): the app reads a trip's stop list from lite_router.bin
# instead when it's missing (LineScheduleRepository.findTripStops).
SLIM_DIR="$(mktemp -d)"
trap 'rm -rf "${SLIM_DIR}"' EXIT
cp "${GRAPH_DIR}/line_schedules.sqlite" "${SLIM_DIR}/line_schedules.sqlite"
python3 - "${SLIM_DIR}/line_schedules.sqlite" <<'PY'
import sqlite3, sys
conn = sqlite3.connect(sys.argv[1])
conn.execute("DROP TABLE IF EXISTS stop_times")
conn.commit()
conn.execute("VACUUM")
conn.close()
PY
cp "${GRAPH_DIR}/lite_router.bin" "${SLIM_DIR}/lite_router.bin"
( cd "${SLIM_DIR}" && zip -q -9 "${LITE_OUTPUT}" lite_router.bin line_schedules.sqlite )
if [[ -f "${MAP_FILE}" ]]; then
  ( cd "${DATA_DIR}" && zip -q "${LITE_OUTPUT}" israel.map )
fi
log "Done: ${LITE_OUTPUT} ($(du -sh "${LITE_OUTPUT}" | cut -f1))"
log "Copy a package to the device (USB/SD card) and import it via the app's data-import screen."
