#!/usr/bin/env bash
# Runs the built-in proxy's unit tests (app/src/test/.../goxray) on a plain JVM in about a minute,
# without the Gradle test build. The code under test is pure Kotlin plus org.json.
# Downloads pinned tools into $GOX_TEST_CACHE (default /tmp/gox-tests) unless KOTLINC is set.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
CACHE=${GOX_TEST_CACHE:-/tmp/gox-tests}
mkdir -p "$CACHE"

fetch() { # url sha256 file
  if [ ! -f "$CACHE/$3" ] || ! echo "$2  $CACHE/$3" | sha256sum -c --status; then
    curl -fsSL --retry 5 --retry-all-errors --retry-delay 3 -o "$CACHE/$3.part" "$1"
    echo "$2  $CACHE/$3.part" | sha256sum -c --quiet
    mv "$CACHE/$3.part" "$CACHE/$3"
  fi
}

KOTLIN_VERSION=2.4.21
if [ -z "${KOTLINC:-}" ]; then
  fetch "https://github.com/JetBrains/kotlin/releases/download/v$KOTLIN_VERSION/kotlin-compiler-$KOTLIN_VERSION.zip" \
    7cc140e76daf416a0424a5557f99afd7ca89ebd463ea1101261e3e01c33e75cd kotlinc.zip
  [ -x "$CACHE/kotlinc/bin/kotlinc" ] || (cd "$CACHE" && unzip -q -o kotlinc.zip)
  KOTLINC=$CACHE/kotlinc/bin/kotlinc
fi
M=https://repo1.maven.org/maven2
fetch $M/junit/junit/4.13.2/junit-4.13.2.jar 8e495b634469d64fb8acfa3495a065cbacc8a0fff55ce1e31007be4c16dc57d3 junit.jar
fetch $M/org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3.jar 66fdef91e9739348df7a096aa384a5685f4e875584cce89386a7a47251c4d8e9 hamcrest.jar
fetch $M/org/json/json/20260814/json-20260814.jar 7dd2de1533e766e2b6c07d8194da85145ad313a167a4760050f5c9b6839604fe json.jar

SRC=$ROOT/app/src/main/java/org/mozilla/fenix/goxray
TEST=$ROOT/app/src/test/java/org/mozilla/fenix/goxray
# The Android-free part of the proxy. Add a file here when a test needs it.
PURE="SocksBridge EasyTierOptions ExitInfo NodeLink ProxyServiceOptions XrayConfig XrayCoreOptions XrayProfiles XrayRouting"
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
