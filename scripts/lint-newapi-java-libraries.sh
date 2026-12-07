#!/usr/bin/env bash
# NewApi for java-library modules that Gradle checkDependencies cannot see.
# Those modules have no Android minSdk, so this uses the SDK lint CLI with a
# temporary minSdk 24 manifest, matching the app.
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$root"

sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
lint=""
if [[ -n "$sdk" ]]; then
  for candidate in \
    "$sdk/cmdline-tools/latest/bin/lint" \
    "$sdk"/cmdline-tools/*/bin/lint \
    "$sdk/tools/bin/lint"; do
    if [[ -x "$candidate" ]]; then
      lint="$candidate"
      break
    fi
  done
fi
if [[ -z "$lint" ]] && command -v lint >/dev/null 2>&1; then
  lint="$(command -v lint)"
fi
if [[ -z "$lint" ]]; then
  echo "error: Android lint CLI not found. Install cmdline-tools and set ANDROID_HOME or ANDROID_SDK_ROOT." >&2
  exit 2
fi
if [[ -z "$sdk" || ! -d "$sdk" ]]; then
  echo "error: ANDROID_HOME or ANDROID_SDK_ROOT must point at an Android SDK." >&2
  exit 2
fi

modules=(
  bitcoinj
  extlibj
  boltzmann-java
  xmanager-protocol
)

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
cat > "$tmp/AndroidManifest.xml" << 'MANIFEST'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.samourai.sentinel.lintstub">
    <uses-sdk android:minSdkVersion="24" android:targetSdkVersion="33"/>
</manifest>
MANIFEST

status=0
for mod in "${modules[@]}"; do
  src="$root/$mod/src/main/java"
  if [[ ! -d "$src" ]]; then
    echo "error: missing sources for $mod at $src" >&2
    status=1
    continue
  fi
  args=(
    --check NewApi
    --fatal NewApi
    --exitcode
    --nowarn
    --sdk-home "$sdk"
    --compile-sdk-version 35
    --sources "$src"
  )
  if [[ -n "${JAVA_HOME:-}" && -d "$JAVA_HOME" ]]; then
    args+=(--jdk-home "$JAVA_HOME")
  fi
  for cp in "$root/$mod/build/classes/java/main" "$root/$mod/build/classes/kotlin/main"; do
    if [[ -d "$cp" ]]; then
      args+=(--classpath "$cp")
    fi
  done
  echo "NewApi lint (java-library): $mod"
  if ! "$lint" "${args[@]}" "$tmp"; then
    status=1
  fi
done
exit "$status"
