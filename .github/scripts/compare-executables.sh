#!/usr/bin/env bash
# Compares two executables that have to be equal; when they are not, says how many bytes and (for ELF) which sections differ.
#   compare-executables.sh <first> <second> <what>
set -euo pipefail
a=$1; b=$2; what=$3
shasum -a 256 "$a" "$b"; ls -l "$a" "$b"
if cmp "$a" "$b"; then
  echo "### $what: the two executables are equal ($(wc -c < "$a" | tr -d ' ') bytes)" >> "${GITHUB_STEP_SUMMARY:-/dev/stdout}"
  exit 0
fi
echo "bytes that differ: $( (cmp -l "$a" "$b" || true) | wc -l)"
if command -v readelf >/dev/null && readelf -h "$a" >/dev/null 2>&1; then
  for s in $(readelf -SW "$a" | sed -n 's/^ *\[ *[0-9]*\] \(\.[^ ]*\).*/\1/p'); do
    objcopy --dump-section "$s=/tmp/a.bin" "$a" /dev/null 2>/dev/null || continue
    objcopy --dump-section "$s=/tmp/b.bin" "$b" /dev/null 2>/dev/null || { echo "$s only in the first"; continue; }
    cmp -s /tmp/a.bin /tmp/b.bin || echo "differs: $s"
  done
fi
echo "### $what: the two executables differ" >> "${GITHUB_STEP_SUMMARY:-/dev/stdout}"
exit 1
