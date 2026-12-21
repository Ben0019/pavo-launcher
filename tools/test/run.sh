#!/usr/bin/env bash
# Unit tests for the pure logic (fan controller, fan curve, temperature guard).
# No Gradle and no device: compiles the sources it needs against android.jar
# and runs a plain main(). Usage: tools/test/run.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
SDK="${ANDROID_SDK_ROOT:-$HOME/Work/.local-toolchain/sdk}"
PLATFORM="$SDK/platforms/android-35/android.jar"
JAVA_HOME="${JAVA_HOME:-$HOME/Work/.local-toolchain/jdk}"
PATH="$JAVA_HOME/bin:$PATH"
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT

# The sources the tests reach also reference the generated R class; build.sh
# produces it, so run ./build.sh once before the first test run.
if [[ ! -f "$ROOT/build/gen/com/ben/pavo/R.java" ]]; then
  echo "build/gen/com/ben/pavo/R.java not found: run ./build.sh first" >&2
  exit 1
fi

javac -Xlint:-options -source 17 -target 17 \
  -classpath "$PLATFORM" -sourcepath "$ROOT/src:$ROOT/build/gen" \
  -d "$OUT" "$ROOT"/tools/test/com/ben/pavo/*.java
java -classpath "$OUT:$PLATFORM" com.ben.pavo.UnitTests
