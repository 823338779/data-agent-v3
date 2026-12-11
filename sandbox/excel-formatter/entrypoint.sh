#!/bin/sh
set -u

SCRIPT_PATH="${EXPORT_SCRIPT_PATH:-/work/script/format.py}"
OUTPUT_DIR="${EXPORT_OUTPUT_DIR:-/work/output}"
PYTHON_BIN="${PYTHON_BIN:-python3}"

write_status() {
  exit_code=$?
  mkdir -p "$OUTPUT_DIR"
  if [ "$exit_code" -eq 0 ]; then
    printf 'OK\n' > "${OUTPUT_DIR}/_STATUS.tmp"
  else
    printf 'FAILED:%s\n' "$exit_code" > "${OUTPUT_DIR}/_STATUS.tmp"
  fi
  mv "${OUTPUT_DIR}/_STATUS.tmp" "${OUTPUT_DIR}/_STATUS"
  exit "$exit_code"
}

trap write_status EXIT

"$PYTHON_BIN" "$SCRIPT_PATH"
