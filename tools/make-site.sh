#!/usr/bin/env bash
# Regenerate the driftlet-site download page for the current ScanLink release.
#
#   tools/make-site.sh [site-dir]        default site dir: ../driftlet-site
#
# It reads the version from tauri.conf.json, copies the release artifacts out of dist/ and the
# two decoder self-test images out of tools/selftest/,
# computes their SHA-256, cross-checks against GitHub's published digests when the API
# is reachable, and renders tools/site-template.html into <site>/scanlink.html.
#
# Run this once per release, then upload <site>/ to the virtual host.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(dirname "$here")"
site="${1:-$repo/../driftlet-site}"
site="$(cd "$site" && pwd)"

version="$(grep -o '"version": *"[^"]*"' "$repo/desktop/src-tauri/tauri.conf.json" | head -1 | sed 's/.*: *"//; s/"//')"
[ -n "$version" ] || { echo "read version from tauri.conf.json failed" >&2; exit 1; }

apk="ScanLink_${version}.apk"
exe="ScanLink_${version}_x64-setup.exe"
zip="ScanLink-portable.zip"

missing=0
for f in "$apk" "$exe" "$zip"; do
  [ -f "$repo/dist/$f" ] || { echo "missing dist/$f  (build and stage the release first)" >&2; missing=1; }
done
for f in model-selftest.png scan-control.png; do
  [ -f "$repo/tools/selftest/$f" ] || { echo "missing tools/selftest/$f" >&2; missing=1; }
done
[ "$missing" -eq 0 ] || exit 1

mkdir -p "$site/dl"
# Drop every older binary so the host never ends up serving a stale APK under a new name.
find "$site/dl" -maxdepth 1 -type f \( -name 'ScanLink*' \) -delete
cp "$repo/dist/$apk" "$repo/dist/$exe" "$repo/dist/$zip" "$site/dl/"
# The two decoder self-test images: the page shows them so a phone can long-press and save.
cp "$repo/tools/selftest/model-selftest.png" "$repo/tools/selftest/scan-control.png" "$site/dl/"

sum() { sha256sum "$site/dl/$1" | cut -d' ' -f1; }
size() { stat -c %s "$site/dl/$1"; }
# Decimal MB, the unit a browser download bar shows; the exact byte count is listed under
# 校验值 so nobody has to guess which "MB" this is.
mb() { node -e "console.log(($(stat -c %s "$site/dl/$1")/1e6).toFixed(1)+' MB')"; }
comma() { node -e "console.log(new Intl.NumberFormat('en-US').format($(stat -c %s "$site/dl/$1")))"; }

apk_sha="$(sum "$apk")"; exe_sha="$(sum "$exe")"; zip_sha="$(sum "$zip")"

# GitHub already computed a digest for every uploaded asset; use it as an independent check
# that what we are about to host is byte-for-byte what the release serves.
if command -v gh >/dev/null 2>&1; then
  if remote="$(gh api "repos/xiaochengzina/ScanLink/releases/tags/$version" \
      --jq '[.assets[]|"\(.name) \(.digest)"]|join("\n")' 2>/dev/null)" && [ -n "$remote" ]; then
    check() {
      want="$(printf '%s\n' "$remote" | awk -v n="$1" '$1==n{print $2}' | sed 's/^sha256://')"
      [ -z "$want" ] && { echo "  (no published asset named $1)"; return; }
      [ "$want" = "$2" ] && echo "  match  $1" || { echo "  MISMATCH $1 expected $want" >&2; exit 1; }
    }
    check "$apk" "$apk_sha"; check "$exe" "$exe_sha"; check "$zip" "$zip_sha"
  else
    echo "  (GitHub API unreachable - skipped the published-digest cross-check)"
  fi
else
  echo "  (gh not installed - skipped the published-digest cross-check)"
fi

sed -e "s|{{VERSION}}|$version|g" \
    -e "s|{{APK_NAME}}|$apk|g"   -e "s|{{APK_SHA}}|$apk_sha|g" \
    -e "s|{{APK_SIZE}}|$(comma "$apk")|g" -e "s|{{APK_MB}}|$(mb "$apk")|g" \
    -e "s|{{EXE_NAME}}|$exe|g"   -e "s|{{EXE_SHA}}|$exe_sha|g" \
    -e "s|{{EXE_SIZE}}|$(comma "$exe")|g" -e "s|{{EXE_MB}}|$(mb "$exe")|g" \
    -e "s|{{ZIP_NAME}}|$zip|g"   -e "s|{{ZIP_SHA}}|$zip_sha|g" \
    -e "s|{{ZIP_SIZE}}|$(comma "$zip")|g" \
    "$here/site-template.html" > "$site/scanlink.html"

grep -q 'scanlink.html' "$site/index.html" \
  || echo "WARNING: $site/index.html has no link to scanlink.html"

left="$(grep -o '{{[A-Z_]*}}' "$site/scanlink.html" | sort -u | tr '\n' ' ' || true)"
[ -z "$left" ] || { echo "unfilled placeholders: $left" >&2; exit 1; }

echo
echo "version $version rendered into $site"
ls -l "$site/dl" | tail -3
du -sh "$site" | awk '{print "total upload size: "$1}'
echo
echo "Upload everything in $site EXCEPT the orig/ folder (local archive only)."
echo "FTP must be in BINARY mode - a text-mode transfer corrupts the exe and the apk."
