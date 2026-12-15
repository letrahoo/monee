#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
if [[ -z "${JAVA_HOME:-}" ]] && command -v brew >/dev/null; then
  jdk="$(brew --prefix openjdk@17 2>/dev/null || true)/libexec/openjdk.jdk/Contents/Home"
  if [[ -x "$jdk/bin/java" ]]; then export JAVA_HOME="$jdk"; fi
fi
./gradlew :webApp:wasmJsBrowserDistribution
export MONEE_AUTH_UI_WEB_DIR="$PWD/webApp/build/dist/wasmJs/productionExecutable"
export MONEE_FAMILY_PREVIEW=1
exec go -C server test -count=1 -timeout=0 -v -run '^TestFamilyPreviewServer$' ./internal/httpapi
