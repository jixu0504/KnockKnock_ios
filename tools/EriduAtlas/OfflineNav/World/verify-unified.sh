#!/bin/sh
set -eu
cd "$(dirname "$0")/.."

cmp -s WorldNav.html Navigator.html || { echo "Navigator.html is out of date" >&2; exit 1; }
cmp -s Navigator.html ../Integration/Navigator.html || { echo "Integration/Navigator.html is out of date" >&2; exit 1; }
node --check engine.js
node --check nav.js
node World/check-net.cjs
swift World/check-net.swift
echo "Unified offline map and navigation checks passed."
