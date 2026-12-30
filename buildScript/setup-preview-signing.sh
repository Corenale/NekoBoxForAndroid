#!/usr/bin/env bash
# Run once on a trusted machine with JDK 21 and an authenticated GitHub CLI.
set -euo pipefail
umask 077
repo=Corenale/NekoBoxForAndroid
key="$HOME/.config/nekobox-corenale/preview.p12"
mkdir -p "$(dirname "$key")"
names=$(gh secret list --repo "$repo" --json name --jq '.[].name')
if grep -qx CORENALE_PREVIEW_KEYSTORE_B64 <<<"$names"; then
  echo "Preview key already configured. Refusing to replace it." >&2
  exit 1
fi
if [[ ! -e "$key" ]]; then
  keytool -genkeypair -storetype PKCS12 -keystore "$key" -alias preview \
    -keyalg RSA -keysize 3072 -validity 10000 -dname "CN=Corenale NekoBox Preview"
fi
echo "Keep a secure backup of $key and its password for updates."
read -rsp "Re-enter the keystore password: " password
[[ -n "$password" ]] || exit 1
echo
printf '%s\n' "$password" | keytool -list -storetype PKCS12 -keystore "$key" -alias preview
printf '%s' "$password" | gh secret set CORENALE_PREVIEW_PASSWORD --repo "$repo"
base64 < "$key" | tr -d '\r\n' | gh secret set CORENALE_PREVIEW_KEYSTORE_B64 --repo "$repo"
