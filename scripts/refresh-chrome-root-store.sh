#!/usr/bin/env bash
# Refreshes backend/src/main/resources/crypto/chrome-root-store.pem from the Chromium source tree.
# Used by the Chrome 15 March 2027 ECDSA P-256 CA rule (ChromeP256CaRule): only chains anchored in the
# Chrome Root Store are affected. Run by hand, review the diff, update CHROME_ROOT_STORE_VERSION and the
# retrieval date in the header and in ChromeRootStore.VERSION / RETRIEVED.
set -euo pipefail
base="https://chromium.googlesource.com/chromium/src/+/main/net/data/ssl/chrome_root_store"
out="$(cd "$(dirname "$0")/.." && pwd)/backend/src/main/resources/crypto/chrome-root-store.pem"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
curl -fsS --max-time 60 -o "$tmp/certs.b64" "$base/root_store.certs?format=TEXT"
curl -fsS --max-time 60 -o "$tmp/textproto.b64" "$base/root_store.textproto?format=TEXT"
base64 -d "$tmp/certs.b64" > "$tmp/root_store.certs"
base64 -d "$tmp/textproto.b64" > "$tmp/root_store.textproto"
version="$(grep -m1 '^version_major:' "$tmp/root_store.textproto" | awk '{print $2}')"
anchors="$(grep -c '^trust_anchors' "$tmp/root_store.textproto")"
{
  printf '# Chrome Root Store — TLS trust anchors (version_major %s).\n' "$version"
  printf '# Source: %s/root_store.certs\n' "$base"
  printf '# Retrieved %s. Used ONLY to tell whether a chain is anchored in the Chrome Root Store\n' "$(date -u +%Y-%m-%d)"
  printf '# (Chrome 15 March 2027 ECDSA P-256 CA rule applies only to those chains; private PKI is not affected).\n'
  printf '# Refresh: scripts/refresh-chrome-root-store.sh\n'
  awk '/BEGIN CERTIFICATE/,/END CERTIFICATE/' "$tmp/root_store.certs"
} > "$out"
echo "version_major=$version trust_anchors=$anchors pem=$(grep -c 'BEGIN CERTIFICATE' "$out") -> $out"
