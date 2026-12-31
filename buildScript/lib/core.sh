#!/usr/bin/env bash
set -eo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
cd "$root"
source buildScript/init/env_ndk.sh
set -u
grep -Eq '^Pkg.Revision *= *30\.0\.16248370$' "$ANDROID_NDK_HOME/source.properties"
export GOTOOLCHAIN=local
test "$(go env GOVERSION)" = go1.27.3
export RUSTUP_TOOLCHAIN=1.97.0
rustc --version
mkdir -p build
work=$(mktemp -d "$root/build/native.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
bash buildScript/lib/core/get_source.sh "$work" | tee "$work/trees"
diff -u patches/plus/trees.lock "$work/trees"

# Never modify the host toolchain or sibling repositories.
cp -a "$(go env GOROOT)" "$work/go"
export GOROOT="$work/go" GOBIN="$work/bin"
export PATH="$GOBIN:$GOROOT/bin:$PATH"
for patch in buildScript/lib/core/go-runtime-patches/*.patch; do
  patch -d "$GOROOT" --batch --fuzz=0 -p1 < "$patch"
done
mkdir -p "$work/project/buildScript/lib" "$GOBIN"
cp -R buildScript/init "$work/project/buildScript/"
cp buildScript/lib/tproxy.sh "$work/project/buildScript/lib/"
cp -R libcore "$work/project/"
cd "$work"
bash "$root/buildScript/lib/core/resources.sh"
cd project/libcore
bash init.sh
go test -count=1 -tags=with_adblock github.com/sagernet/sing-box/common/adblock/adblockrust/resources \
  github.com/sagernet/sing-vmess github.com/matsuridayo/libneko/speedtest masterdnsvpn-go/internal/domainmatcher
CGO_ENABLED=1 GO386=softfloat bash build.sh
bash "$root/buildScript/lib/core/verify.sh"
unzip -tq libcore.aar
mkdir -p "$root/app/libs" "$root/app/src/main/jniLibs"
cp libcore.aar "$root/app/libs/"
cp -R ../app/src/main/jniLibs/. "$root/app/src/main/jniLibs/"
