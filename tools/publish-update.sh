#!/usr/bin/env bash
# Publishes a signed APK for the in-app update.
# Usage: tools/publish-update.sh AndROMeda.apk versionCode versionName notes-de.txt notes-en.txt
# The branch holds exactly one commit, so old APKs do not pile up in the repository.
set -euo pipefail
[ $# -eq 5 ] || { sed -n 2,4p "$0"; exit 2; }
repo=$(git rev-parse --show-toplevel); remote=$(git -C "$repo" remote get-url origin)
work=$(mktemp -d); trap 'rm -rf "$work"' EXIT
cp "$1" "$work/AndROMeda-$2.apk"
python3 - "$work" "$2" "$3" "$4" "$5" <<'PY'
import hashlib, json, os, sys
work, code, name, de, en = sys.argv[1:]
apk = f"AndROMeda-{code}.apk"
data = open(os.path.join(work, apk), "rb").read()
json.dump({"versionCode": int(code), "versionName": name, "minSdk": 25, "file": apk, "size": len(data),
           "sha256": hashlib.sha256(data).hexdigest(),
           "notes": {"de": open(de).read().strip(), "en": open(en).read().strip()}},
          open(os.path.join(work, "update.json"), "w"), ensure_ascii=False, indent=2)
PY
cat > "$work/README.md" <<'MD'
Newest AndROMeda package for the update inside the app. Source code: branch `andromeda`. License: GPLv3.
MD
cd "$work"; git init -q -b andromeda-apk; git add -A
git -c user.name="$(git -C "$repo" log -1 --format=%an)" -c user.email="$(git -C "$repo" log -1 --format=%ae)" commit -qm "AndROMeda $3"
[ "${DRY_RUN:-}" ] && { cat update.json; exit 0; }
git push -f "$remote" andromeda-apk
