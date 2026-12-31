#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/../../.." && pwd)
source "$root/buildScript/lib/core/get_source_env.sh"
dest=${1:?Supply an empty build directory}
mkdir -p "$dest"
cd "$dest"
for entry in "${sources[@]}"; do
  read -r dir repo rev <<< "$entry"
  mkdir "$dir"
  git init -q "$dir"
  git -C "$dir" fetch -q --depth=1 --no-tags "https://github.com/$repo.git" "$rev"
  git -C "$dir" checkout -q --detach "$rev"
  test "$(git -C "$dir" rev-parse HEAD)" = "$rev"
  # The archive embeds source files below the three upstream client gitlinks.
  if [[ $dir == sing-box ]]; then
    git -C "$dir" update-index --force-remove clients/{android,apple,desktop}
  fi
  case "$dir" in
    sing-box|libneko|sing-vmess|MasterDnsVPN-plus)
      gzip -dc "$root/patches/plus/${dir%-plus}.patch.gz" | git -C "$dir" apply --index --whitespace=nowarn - ;;
    amneziawg-go|utls)
      git -C "$dir" apply --index "$PWD"/sing-box/patches/"$dir"/*.patch ;;
    byedpi)
      git -C "$dir" apply --index "$root"/patches/byedpi/*.patch ;;
  esac
  echo "$dir $(git -C "$dir" write-tree)"
done
