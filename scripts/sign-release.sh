#!/bin/sh
# Signs the release program with the key in RELEASE_SIGNING_KEY and checks the result against the built-in public key.
set -eu

VERSION="$1"
OUT="${2:-dist}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PROGRAM="jtak-server-$VERSION.jar"
[ -n "${RELEASE_SIGNING_KEY:-}" ] || { echo "RELEASE_SIGNING_KEY is not set, so the release cannot be signed" >&2; exit 1; }

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT INT TERM
umask 077
printf '%s\n' "$RELEASE_SIGNING_KEY" > "$WORK/key.pem"
(cd "$OUT" && sha256sum "$PROGRAM") > "$WORK/line"
openssl pkeyutl -sign -rawin -inkey "$WORK/key.pem" -in "$WORK/line" -out "$WORK/signature"

sed -n 's/.*RELEASE_KEY = "\([^"]*\)".*/\1/p' "$ROOT/src/main/java/org/jtak/agent/ReleaseSignature.java" | base64 -d > "$WORK/public.der"
openssl pkeyutl -verify -rawin -pubin -keyform DER -inkey "$WORK/public.der" -in "$WORK/line" -sigfile "$WORK/signature"

umask 022
base64 < "$WORK/signature" | tr -d '\n' > "$OUT/$PROGRAM.sig"
printf 'signed %s\n' "$PROGRAM"
