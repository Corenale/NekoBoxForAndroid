#!/usr/bin/env bash
# Run from the isolated project/libcore directory.
set -euo pipefail
root=$(cd "$(dirname "$0")/../../.." && pwd)
master=$(go list -m -f '{{.Replace.Dir}}' masterdnsvpn-go)
test "$master" = "$(realpath ../../MasterDnsVPN-plus)"
expected=$(awk '$1 == "MasterDnsVPN-plus" { print $2 }' "$root/patches/plus/trees.lock")
test "$(git -C "$master" write-tree)" = "$expected"
git -C "$master" diff --exit-code --quiet
test -z "$(git -C "$master" ls-files --others --exclude-standard)"

# Go 1.27.3 looks for a cache ziphash for this dotless local module even
# though no archive exists. Only the cache audit uses this temporary modfile.
audit=$(mktemp -d)
trap 'rm -rf "$audit"' EXIT
cp go.mod "$audit/verify.mod"
cp go.sum "$audit/verify.sum"
go mod edit -modfile="$audit/verify.mod" -droprequire=masterdnsvpn-go
go mod verify -modfile="$audit/verify.mod"
