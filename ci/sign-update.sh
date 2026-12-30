#!/usr/bin/env bash
# Update für Windows unterschreiben: ci/sign-update.sh <Version> <Datei> legt <Datei>.sig daneben (RSA 4096, SHA-256, Base64).
# Die App prüft die Unterschrift mit dem Zertifikat, das sie selbst mitbringt (desktop/src/main/resources/update.crt), und startet sonst
# nichts: Wer nur an die Downloads kommt, kann ihr nichts unterschieben. Unterschrieben sind Version, Name und Prüfsumme, damit sich auch
# keine alte Fassung mit bekannter Lücke als neue ausgeben lässt. Schlüssel und Passwort wie in ci/sign-release.sh.
set -euo pipefail
version=$1 file=$2
enc=signing/release.p12.enc
if [ ! -f "$enc" ] || [ -z "${RELEASE_KEY_PASSWORD:-}" ]; then
  echo "::warning::Secret RELEASE_KEY_PASSWORD fehlt – das Update bleibt ohne Unterschrift, und die App nimmt es nicht an"
  exit 3
fi
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
umask 077
openssl enc -d -aes-256-cbc -pbkdf2 -iter 600000 -in "$enc" -out "$tmp/release.p12" -pass env:RELEASE_KEY_PASSWORD
openssl pkcs12 -in "$tmp/release.p12" -nocerts -nodes -passin env:RELEASE_KEY_PASSWORD -out "$tmp/key.pem"
printf 'DnA-TV-Update\n%s\n%s\n%s\n' "$version" "$(basename "$file")" "$(sha256sum "$file" | cut -d' ' -f1)" > "$tmp/text"
openssl dgst -sha256 -sign "$tmp/key.pem" -out "$tmp/sig" "$tmp/text"
openssl x509 -in desktop/src/main/resources/update.crt -noout -pubkey > "$tmp/public.pem"
openssl dgst -sha256 -verify "$tmp/public.pem" -signature "$tmp/sig" "$tmp/text"
base64 -w0 "$tmp/sig" > "$file.sig"
echo "Unterschrieben: $file.sig (Version $version)"
