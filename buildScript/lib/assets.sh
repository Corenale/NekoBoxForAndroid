#!/bin/bash
set -euo pipefail

DIR=app/src/main/assets/sing-box
mkdir -p "$DIR"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

# Resolve the release once so the database and checksum use the same tag.
for db in geoip geosite; do
  releases="https://github.com/SagerNet/sing-$db/releases"
  redirect=$(curl -fsS --retry 4 --retry-all-errors -o /dev/null -w '%{redirect_url}' "$releases/latest")
  tag=${redirect##*/}
  if [[ ! "$tag" =~ ^[0-9]+$ ]]; then
    echo "Could not resolve the latest sing-$db release" >&2
    exit 1
  fi
  echo "Downloading sing-$db $tag"
  for file in "$db.db" "$db.db.sha256sum"; do
    curl -fsSL --retry 4 --retry-all-errors "$releases/download/$tag/$file" -o "$tmp/$file"
  done
  (cd "$tmp" && sha256sum -c "$db.db.sha256sum" && xz -9 "$db.db")
  printf '%s' "$tag" > "$tmp/$db.version.txt"
done
mv "$tmp"/*.db.xz "$tmp"/*.version.txt "$DIR/"
