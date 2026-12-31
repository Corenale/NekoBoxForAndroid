# Corenale NekoBox+ builds

Use Linux x86-64, JDK 21, Android SDK 37, Build Tools 36.0.0, NDK 30.0.16248370,
Go 1.27.3, Node 24.22.3 and Rust 1.97.0 via rustup. The Gradle wrapper uses
Gradle 9.7.0 with AGP 9.3.0. The minimum Android API is 23.

```bash
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/30.0.16248370"
export PLUS_ARM64_ONLY=1
rustup toolchain install 1.97.0 --profile minimal --target aarch64-linux-android
./run lib core
./run init action gradle
./gradlew --max-workers=3 -PpreviewVersionCode=100006 app:assemblePreviewRelease
./gradlew --max-workers=3 app:testOssDebugUnitTest
```

The local version above is an example for unsigned tests. The Preview workflow
uses 100000 + its run number and signs only on main, in a separate job.
Keep the existing signing secrets. CI on branches and PRs uses no signing key.
For all ABIs unset PLUS_ARM64_ONLY and add the other three Rust targets listed
in .github/actions/plus/action.yml. Keep build outputs from different ABIs separate.

## Sources

The Android patch was applied to starifly/NekoBoxForAndroid at
`5bb4786de6864c039a889f71db54cc914ce46e15` before restoring the fork's
identity, shortcuts, workflows and build safeguards. Its original patch SHA-256
is `4d6317b5236bb47d95286c2227fef3ec763d0ed275901474671f0b5800d160e5`.
The other four supplied patches are stored losslessly in patches/plus.
Inspect one with `gzip -dc patches/plus/sing-box.patch.gz | less`.

buildScript/lib/core/get_source_env.sh lists all ten Git origins and exact revisions.
The build prepares disposable sibling directories under build/, applies patches
in order, and checks every resulting tree against patches/plus/trees.lock.
To verify just this step from a clean checkout, run:

```bash
set -o pipefail
bash buildScript/lib/core/get_source.sh "$(mktemp -d)" | diff -u patches/plus/trees.lock -
```

The supplied sing-box patch contains ordinary files under upstream client gitlinks.
Those links are removed in the temporary index only. The build consumes the
nested AmneziaWG and uTLS patches, the ByeDPI patch, Go checksums, Cargo.lock
and pinned Brave and uBlock resources. It patches an isolated Go installation.
The bundled rule assets use fixed releases and hashes, with the itdog catalog
captured from itdoginfo/allow-domains release 2026-12-28_19-20.
The TPROXY broker is packaged alongside the AAR. TPROXY is optional and needs
root and kernel support. Use an isolated device for testing this mode.
