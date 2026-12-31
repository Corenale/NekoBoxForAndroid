#!/usr/bin/env bash
# Run inside the isolated sibling checkout directory. No mutable tags or npm install.
set -euo pipefail
resources=sing-box/common/adblock/adblockrust/resources
mkdir -p "$resources/files"
touch "$resources/files/placeholder.txt"
cp -R adblock-resources/dist "$resources/files/"
node "$resources/generate.mjs" uBlock "$resources/files"
