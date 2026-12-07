#!/usr/bin/env bash
set -euo pipefail

stage=${1:?Usage: package-proot-sphal-dev.sh STAGED_OPT_PROOT_SPHAL}
repo=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
destination="$repo/app/src/dev/assets/runtime/arm64-v8a/proot-sphal"
[[ -f "$stage/bin/proot-sphal-run" && -f "$stage/share/doc/proot-sphal/source-lock.json" ]] || {
  echo "Expected a complete proot-sphal stage at $stage" >&2
  exit 2
}
[[ ! -e "$destination" ]] || {
  echo "Refusing to replace existing assets: $destination" >&2
  exit 2
}

mkdir -p "$(dirname -- "$destination")"
temporary=$(mktemp -d "$(dirname -- "$destination")/.proot-sphal.XXXXXX")
trap 'rm -rf -- "$temporary"' EXIT
cp -RL "$stage/." "$temporary/"
revision=$(jq -r '.sources.mali_termux_wsi.revision' "$stage/share/doc/proot-sphal/source-lock.json")
[[ "$revision" =~ ^[0-9a-f]{40}$ ]] || {
  echo "Missing pinned Mali_Termux-WSI revision" >&2
  exit 2
}
entries=()
while IFS= read -r entry; do
  entries+=("$entry")
done < <(cd "$temporary" && find . -type f ! -name MANIFEST.properties | sed 's#^./##' | LC_ALL=C sort)
(( ${#entries[@]} > 0 )) || { echo "Empty proot-sphal stage" >&2; exit 2; }
{
  printf 'format=1\nruntime=%s\nabi=arm64-v8a\nmali_termux_wsi_commit=%s\n' "$revision" "$revision"
  printf 'entries=%s\n' "$(IFS=,; echo "${entries[*]}")"
  for entry in "${entries[@]}"; do
    digest=$(shasum -a 256 "$temporary/$entry" | cut -d ' ' -f 1)
    printf '%s.sha256=%s\n' "$entry" "$digest"
  done
} > "$temporary/MANIFEST.properties"
mv "$temporary" "$destination"
trap - EXIT
echo "Packaged ${#entries[@]} files from Mali_Termux-WSI $revision"
