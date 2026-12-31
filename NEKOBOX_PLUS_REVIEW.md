# NekoBox+ integration review

This is a source and build review of the supplied patch set. Device behavior,
root access and trust-store changes require testing separately.

## Source provenance

| Component | Repository | Base commit |
| --- | --- | --- |
| Android | starifly/NekoBoxForAndroid | `5bb4786de6864c039a889f71db54cc914ce46e15` |
| Core | SagerNet/sing-box | `7054cac5124465ffdb145870d7c01885566711b1` |
| VMess | starifly/sing-vmess | `887f058c04c5b86d88188acc32093d0d62f53b6c` |
| Logging | starifly/libneko | `6a85c185d62435a5293ef70ac3b638ae3ee1efa7` |
| DNS transport | masterking32/MasterDnsVPN | `7de2476f1c33e69eec35360c52810dab43c5c986` |

All five patches passed a clean application check against those commits.
The Android patch predates changes on the fork. The resulting tree uses the
Plus service implementation and TPROXY broker in place of the fork's HEV
submodule. Review existing profile migration and tunnel selection on a test
device before an upgrade. The minimum supported Android version rises from
API 21 to 23. Back up profiles before testing. A lower versionCode on an
older APK can prevent an in-place rollback.

## Build and signing

* The supplied wrapper JAR differed from the official Gradle 9.7.0 digest.
  The replacement matches the published SHA-256
  `7a9ce74cff467ca1bf60a4fcd9f05185acceda4d0f382434d393e17864262c5d`.
  The distribution has a separate checksum in gradle-wrapper.properties.
* The bundled MetaCubeXD v1.269.0 archive matches the upstream compressed-dist.tgz
  SHA-256 `22704e7bdea257bc69498e790760c6b8098885972273d3dcb3ea647451a1151e`.
  Its entries contain no absolute paths, parent traversal or symlinks.
* The native build checks ten Git trees before running dependency build tools.
  It uses a temporary copy of Go for the CPU feature patch, pinned gomobile
  tools and Cargo's locked mode. The Go checksums cover precompiled Cronet
  archives. Their machine code was not independently audited.
* CI uses read-only permissions and does not inject signing secrets. The
  Preview key remains confined to the signing step on main. The separate
  legacy OSS workflows still use their own release credentials. Keep them
  restricted to trusted code. Action tags and hosted runner images can move,
  so these pins do not guarantee byte-identical APKs.

## Device checks before release

* **Root and routing.** TPROXY starts a privileged process. Check that
  declining root leaves the device routes intact, and that normal shutdown,
  reboot and interrupted startup restore routing. Test VPN mode separately.
* **HTTPS filtering.** The optional ad blocker creates a local CA under
  noBackupFilesDir and writes its private key with mode 0600. An active TLS
  exclusion in sing-box's experimental/adblock/service_handler_forward_http.go
  skips upstream certificate verification. Leave HTTPS filtering and exceptions
  off unless the trust implications are understood. Never share the CA key.
* **Dashboard.** The hidden API uses a WebView JavaScript bridge. Destination
  host and port checks protect authorization headers. They do not authenticate
  the calling frame. Use trusted dashboard content only. Release builds suppress
  dashboard console output. Review logs before sharing them.
* **Privacy.** The manifest adds Wi-Fi, local network, foreground and background
  location permissions. Check behavior when denied. Existing Android backup
  rules include profile and configuration databases. Treat backups and exported
  profiles as sensitive, including when testing an upgrade.
