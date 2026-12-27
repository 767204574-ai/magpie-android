#!/bin/sh
# Fetch the newest cloud-built bun kernel (kernel-prebuild-v* GitHub release).
# Usage: scripts/fetch-latest-bun-kernel.sh [destination]
set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
REPO="${MAGPIE_PREBUILD_REPO:-yqing004-boop/magpie-android}"
DEST="${1:-$ROOT/app/src/main/assets/bin/magpie-bun.bin}"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

command -v gh >/dev/null 2>&1 || { echo "需要 gh CLI（已登录）或用浏览器下载 release 资产" >&2; exit 2; }

if [ -n "${MAGPIE_PREBUILD_TAG:-}" ]; then
  TAG="$MAGPIE_PREBUILD_TAG"
else
  JSON=$(gh release list --repo "$REPO" --limit 100 --json tagName,isDraft)
  TAG=$(printf '%s' "$JSON" | python3 -c '
import json,sys,re
xs=json.load(sys.stdin)
vs=[]
for x in xs:
 t=x.get("tagName","")
 m=re.fullmatch(r"kernel-prebuild-v(\d+(?:\.\d+)+)",t)
 if not x.get("isDraft") and m: vs.append((tuple(map(int,m.group(1).split("."))),t))
print(max(vs)[1] if vs else "")
')
fi
[ -n "$TAG" ] || { echo "还没有 kernel-prebuild-v* 的自动云编译产物" >&2; exit 1; }

gh release download "$TAG" --repo "$REPO" --dir "$TMP" --pattern 'magpie-bun.bin' --pattern 'kernel-info.json'
python3 - "$TMP/kernel-info.json" "$TMP/magpie-bun.bin" <<'PY'
import hashlib, json, sys
info=json.load(open(sys.argv[1],encoding='utf-8'))
h=hashlib.sha256(open(sys.argv[2],'rb').read()).hexdigest()
if info.get('sha256') != h: raise SystemExit('sha256 mismatch: '+h+' != '+str(info.get('sha256')))
if info.get('kind') != 'bun-patched-android-arm64': raise SystemExit('unexpected kernel kind')
print('kernel',info.get('version'),'commit',info.get('source_commit'),'sha256',h)
PY
mkdir -p "$(dirname "$DEST")"
cp "$TMP/magpie-bun.bin" "$DEST.tmp"
chmod 755 "$DEST.tmp"
mv "$DEST.tmp" "$DEST"
cp "$TMP/kernel-info.json" "$DEST.info.json"
echo "已更新 $DEST <- $TAG"
