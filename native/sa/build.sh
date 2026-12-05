#!/bin/sh
# Build classic GTA: SA 2.11's mod loader and PerfOverlay (arm64-v8a) into the patches' resources
# (patches/src/main/resources/sa/). Their sources are their own repos:
#   MODLOADER   github.com/RAZORRZR0/modloader-android   (default: ../../../../../sa211/git/modloader-android)
#   PERFOVERLAY PerfOverlay-Android                      (default: ../../../../../sa211/git/PerfOverlay-Android)
set -e
HERE="$(cd "$(dirname "$0")" && pwd)"
OUT="$HERE/../../patches/src/main/resources/sa"
ROOT="$HERE/../../../../.."
MODLOADER="${MODLOADER:-$ROOT/sa211/git/modloader-android}"
PERFOVERLAY="${PERFOVERLAY:-$ROOT/sa211/git/PerfOverlay-Android}"
mkdir -p "$OUT/modloader"

echo "== modloader ($MODLOADER)"
"$MODLOADER/build.sh"
rm -f "$OUT"/modloader/*.so
cp "$MODLOADER"/build/libmodloader.so "$MODLOADER"/build/libstd.*.so "$MODLOADER"/build/libshadowhook_nothing.so "$OUT/modloader/"

echo "== PerfOverlay ($PERFOVERLAY)"
(cd "$PERFOVERLAY" && ML="$MODLOADER" ./build.sh)
cp "$PERFOVERLAY/build/libPerfOverlay.so" "$OUT/"
# Its default settings, as the plugin writes them when there is no ini (kDefaultIni in src/main.cpp)
python3 - "$PERFOVERLAY/src/main.cpp" "$OUT/PerfOverlay.ini" <<'PY'
import re, sys
src = open(sys.argv[1]).read()
body = re.search(r'kDefaultIni\s*=\s*(.*?);\n', src, re.S).group(1)
text = "".join(bytes(m, "utf-8").decode("unicode_escape") for m in re.findall(r'"((?:[^"\\]|\\.)*)"', body))
open(sys.argv[2], "w").write(text)
PY
# RelWithDebInfo builds: keep the symbols tombstones need, drop the debug info (libstd.data.so is 300 MB with it)
STRIP="${ANDROID_NDK:-$HOME/Library/Android/sdk/ndk/27.3.13750724}/toolchains/llvm/prebuilt/darwin-x86_64/bin/llvm-strip"
"$STRIP" --strip-debug "$OUT"/*.so "$OUT"/modloader/*.so
(cd "$OUT/modloader" && ls *.so > libs.list)   # the patch adds these to lib/arm64-v8a/
ls -l "$OUT" "$OUT/modloader"
