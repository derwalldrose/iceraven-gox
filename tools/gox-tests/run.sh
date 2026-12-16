#!/usr/bin/env bash
# Runs the built-in proxy's unit tests (app/src/test/.../goxray) on a plain JVM in about a minute,
# without the Gradle test build. The code under test is pure Kotlin plus org.json.
# Downloads pinned tools into $GOX_TEST_CACHE (default /tmp/gox-tests) unless KOTLINC is set.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
CACHE=${GOX_TEST_CACHE:-/tmp/gox-tests}
mkdir -p "$CACHE"

fetch() { # sha256 file url [mirror-url...]
  local sum=$1 file=$2 url
  shift 2
  if [ -f "$CACHE/$file" ] && echo "$sum  $CACHE/$file" | sha256sum -c --status; then return; fi
  for url in "$@"; do
    if curl -fsSL --connect-timeout 20 --retry 4 --retry-all-errors --retry-delay 5 -o "$CACHE/$file.part" "$url" &&
      echo "$sum  $CACHE/$file.part" | sha256sum -c --status; then
      mv "$CACHE/$file.part" "$CACHE/$file"
      return
    fi
    echo "download failed or checksum mismatch: $url" >&2
  done
  # Shows up as an annotation on the GitHub Actions run.
  echo "::error::gox-tests could not download $file (tried: $*)"
  exit 1
}

KOTLIN_VERSION=2.4.21
if [ -z "${KOTLINC:-}" ]; then
  fetch 7cc140e76daf416a0424a5557f99afd7ca89ebd463ea1101261e3e01c33e75cd kotlinc.zip \
    "https://github.com/JetBrains/kotlin/releases/download/v$KOTLIN_VERSION/kotlin-compiler-$KOTLIN_VERSION.zip"
  [ -x "$CACHE/kotlinc/bin/kotlinc" ] || (cd "$CACHE" && unzip -q -o kotlinc.zip)
  KOTLINC=$CACHE/kotlinc/bin/kotlinc
fi
# Maven Central, then Google's mirror of it (same files; the checksum decides).
maven() { # sha256 file path
  fetch "$1" "$2" "https://repo1.maven.org/maven2/$3" "https://maven-central.storage-download.googleapis.com/maven2/$3"
}
maven 8e495b634469d64fb8acfa3495a065cbacc8a0fff55ce1e31007be4c16dc57d3 junit.jar junit/junit/4.13.2/junit-4.13.2.jar
maven 66fdef91e9739348df7a096aa384a5685f4e875584cce89386a7a47251c4d8e9 hamcrest.jar org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3.jar
maven 7dd2de1533e766e2b6c07d8194da85145ad313a167a4760050f5c9b6839604fe json.jar org/json/json/20260814/json-20260814.jar

SRC=$ROOT/app/src/main/java/org/mozilla/fenix/goxray
TEST=$ROOT/app/src/test/java/org/mozilla/fenix/goxray
# The Android-free part of the proxy. Add a file here when a test needs it.
PURE="SocksBridge TsubasaNode EasyTierOptions ExitInfo NodeLink ProxyServiceOptions XrayConfig XrayCoreOptions XrayProfiles XrayRouting"
FILES=()
for f in $PURE; do FILES+=("$SRC/$f.kt"); done
CP=$CACHE/junit.jar:$CACHE/hamcrest.jar:$CACHE/json.jar
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT
"$KOTLINC" -nowarn -jvm-target 17 -cp "$CP" "${FILES[@]}" "$ROOT/tools/gox-tests/AndroidJUnit4.kt" "$TEST"/*.kt -d "$OUT" 2>&1 \
  | grep -v '^warning: unable to find kotlin-stdlib' || true
[ -n "$(ls "$OUT"/org/mozilla/fenix/goxray/*Test.class 2>/dev/null)" ] || { echo "compile failed"; exit 1; }
CLASSES=$(cd "$OUT" && ls org/mozilla/fenix/goxray/*Test.class | sed 's/\.class$//; s#/#.#g')
STDLIB=$(dirname "$KOTLINC")/../lib/kotlin-stdlib.jar
java -cp "$OUT:$CP:$STDLIB:$ROOT/app/src/test/resources" org.junit.runner.JUnitCore $CLASSES
