#!/bin/bash

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/../.." && pwd)"
DIR="$ROOT_DIR/app/src/main/assets/sing-box"
PARENT_DIR="$(dirname "$DIR")"
STAGING_DIR="$(mktemp -d "$PARENT_DIR/.sing-box-assets.XXXXXX")"
BACKUP_DIR="$PARENT_DIR/.sing-box-assets.backup"

cleanup() {
  rm -rf "$STAGING_DIR"
  if [ ! -d "$DIR" ] && [ -d "$BACKUP_DIR" ]; then
    mv "$BACKUP_DIR" "$DIR"
  fi
}
trap cleanup EXIT

if [ -d "$BACKUP_DIR" ]; then
  if [ -d "$DIR" ]; then
    rm -rf "$BACKUP_DIR"
  else
    mv "$BACKUP_DIR" "$DIR"
  fi
fi

cd "$STAGING_DIR"

fetch() {
  curl --fail --location --silent --show-error --retry 4 --retry-all-errors "$1" -o "$2"
  echo "$3  $2" | sha256sum -c -
}

geo() {
  local db=$1 version=$2
  fetch "https://github.com/soffchen/sing-$db/releases/download/$version/$db.db" "$db.db" "$3"
  printf '%s' "$version" > "$db.version.txt"
  xz -9 --lzma2=dict=4MiB "$db.db"
}
geo geoip 202612300508 76367822a72c0a977b9ef302f44db41a435ee78214f6d051126cd052c9dd1a4e
geo geosite 202612290344 d747e13103dcdff8232161d110bd42555eb55693e5a9004d4f654a7a7b85bd30
rev=49ecce88b0ae2669467f831a2ab3f683d2301a33
fetch "https://raw.githubusercontent.com/throneproj/routeprofiles/$rev/srslist.h" \
  throne-ruleset-srslist.h 7d2846653b32447d3e1269b301a685fe745e3a3816f17e62d8739edfe91ef4d1
printf '%s' "${rev:0:7}" > throne-ruleset.version.txt
cp "$ROOT_DIR/buildScript/assets/itdog-ruleset.json" .
printf '%s' 2026-12-28_19-20 > itdog-ruleset.version.txt

jq -e 'type == "object" and length > 0' itdog-ruleset.json >/dev/null
for required_asset in \
  geoip.db.xz geoip.version.txt \
  geosite.db.xz geosite.version.txt \
  throne-ruleset-srslist.h throne-ruleset.version.txt \
  itdog-ruleset.json itdog-ruleset.version.txt
do
  test -s "$required_asset"
done

rm -rf "$BACKUP_DIR"
if [ -d "$DIR" ]; then
  mv "$DIR" "$BACKUP_DIR"
fi
if mv "$STAGING_DIR" "$DIR"; then
  rm -rf "$BACKUP_DIR"
  trap - EXIT
else
  if [ -d "$BACKUP_DIR" ]; then
    mv "$BACKUP_DIR" "$DIR"
  fi
  exit 1
fi
