#!/usr/bin/env bash
set -euo pipefail

# Builds production artifacts into dist-release/ (frontend, Go arm64/amd64, optional APK).

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${ROOT}/dist-release"
GO_BIN="${GO_BIN:-$(command -v go || echo "$HOME/.local/go/bin/go")}"

STAGE="$(mktemp -d "${ROOT}/.dist-release.staging.XXXXXX")"
OLD_OUT=""
cleanup() {
  rm -rf "$STAGE"
  if [[ -n "$OLD_OUT" && -d "$OLD_OUT" && ! -e "$OUT" ]]; then
    mv "$OLD_OUT" "$OUT"
  elif [[ -n "$OLD_OUT" ]]; then
    rm -rf "$OLD_OUT"
  fi
}
trap cleanup EXIT

echo "=== 1. Web console ==="
rm -rf "${ROOT}/frontend/dist"
npm --prefix "${ROOT}/frontend" run build -- --emptyOutDir

echo "=== 2. Go agent (linux/arm64 + linux/amd64) ==="
(
  cd "${ROOT}/agent"
  "$GO_BIN" vet ./...
  CGO_ENABLED=0 GOOS=linux GOARCH=arm64 "$GO_BIN" build -trimpath -o "${STAGE}/nightshift-agent-linux-arm64" .
  CGO_ENABLED=0 GOOS=linux GOARCH=amd64 "$GO_BIN" build -trimpath -o "${STAGE}/nightshift-agent-linux-amd64" .
)

echo "=== 3. Orchestrator syntax check ==="
node --check "${ROOT}/orchestrator/worker.mjs"

ANDROID_SDK_DIR=""
if [[ -n "${ANDROID_HOME:-}" && -d "${ANDROID_HOME}" ]]; then
  ANDROID_SDK_DIR="${ANDROID_HOME}"
elif [[ -n "${ANDROID_SDK_ROOT:-}" && -d "${ANDROID_SDK_ROOT}" ]]; then
  ANDROID_SDK_DIR="${ANDROID_SDK_ROOT}"
elif [[ -f "${ROOT}/android/local.properties" ]]; then
  ANDROID_SDK_CANDIDATE="$(sed -n 's/^[[:space:]]*sdk\.dir[[:space:]]*=[[:space:]]*//p' "${ROOT}/android/local.properties" | tail -n 1 | tr -d '\r' | sed 's/[[:space:]]*$//')"
  if [[ -n "$ANDROID_SDK_CANDIDATE" && -d "$ANDROID_SDK_CANDIDATE" ]]; then
    ANDROID_SDK_DIR="$ANDROID_SDK_CANDIDATE"
  fi
fi

if [[ "${SKIP_ANDROID:-0}" == "1" ]]; then
  echo "=== 4. Android skipped (SKIP_ANDROID=1) ==="
elif [[ ! -d "${ROOT}/android" || ! -x "${ROOT}/android/gradlew" ]]; then
  echo "Warning: skipping Android build (android/ or android/gradlew not found)." >&2
elif [[ -z "$ANDROID_SDK_DIR" ]]; then
  echo "Warning: skipping Android build (Android SDK not found; set ANDROID_HOME/ANDROID_SDK_ROOT or android/local.properties sdk.dir)." >&2
else
  KEYSTORE_PATH="${NIGHTSHIFT_KEYSTORE_PATH:-${NIGHTSHIFT_KEYSTORE:-}}"
  KEYSTORE_PASS="${NIGHTSHIFT_KEYSTORE_PASSWORD:-}"
  KEYSTORE_ALIAS="${NIGHTSHIFT_KEYSTORE_ALIAS:-}"
  KEYSTORE_KEY_PASS="${NIGHTSHIFT_KEYSTORE_KEY_PASSWORD:-}"

  if [[ -n "$KEYSTORE_PATH" || -n "$KEYSTORE_PASS" || -n "$KEYSTORE_ALIAS" || -n "$KEYSTORE_KEY_PASS" ]]; then
    if [[ -z "$KEYSTORE_PATH" || -z "$KEYSTORE_PASS" || -z "$KEYSTORE_ALIAS" ]]; then
      echo "Release signing requires NIGHTSHIFT_KEYSTORE_PATH (or NIGHTSHIFT_KEYSTORE), NIGHTSHIFT_KEYSTORE_PASSWORD, and NIGHTSHIFT_KEYSTORE_ALIAS." >&2
      exit 2
    fi
    echo "=== 4. Android signed release APK ==="
    GRADLE_ARGS=(assembleRelease --no-daemon)
    APK_SRC="${ROOT}/android/app/build/outputs/apk/release/app-release.apk"
    APK_DST="${STAGE}/nightshift-release.apk"
    VERIFY_RELEASE=1
  else
    echo "=== 4. Android debug APK (set NIGHTSHIFT_KEYSTORE* env vars for release) ==="
    GRADLE_ARGS=(assembleDebug --no-daemon)
    APK_SRC="${ROOT}/android/app/build/outputs/apk/debug/app-debug.apk"
    APK_DST="${STAGE}/nightshift-debug.apk"
    VERIFY_RELEASE=0
  fi

  if [[ -n "${ANDROID_AAPT2_OVERRIDE:-}" ]]; then
    if [[ ! -x "$ANDROID_AAPT2_OVERRIDE" ]]; then
      echo "ANDROID_AAPT2_OVERRIDE is not executable: $ANDROID_AAPT2_OVERRIDE" >&2
      exit 1
    fi
    GRADLE_ARGS+=("-Pandroid.aapt2FromMavenOverride=${ANDROID_AAPT2_OVERRIDE}")
  fi

  (cd "${ROOT}/android" && ./gradlew "${GRADLE_ARGS[@]}")
  cp "$APK_SRC" "$APK_DST"

  if [[ "$VERIFY_RELEASE" -eq 1 ]]; then
    APKSIGNER="$(command -v apksigner || true)"
    if [[ -z "$APKSIGNER" ]]; then
      SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
      if [[ -n "$SDK_DIR" && -d "${SDK_DIR}/build-tools" ]]; then
        APKSIGNER="$(find "${SDK_DIR}/build-tools" -maxdepth 2 -type f -name apksigner -executable 2>/dev/null | sort -V | tail -n 1 || true)"
      fi
    fi
    if [[ -n "$APKSIGNER" ]]; then
      "$APKSIGNER" verify "$APK_DST"
    else
      echo "apksigner not found; skipping APK signature verification" >&2
    fi
  fi
fi

echo "=== Checksums ==="
(cd "$STAGE" && sha256sum * > SHA256SUMS && cat SHA256SUMS)

if [[ -e "$OUT" ]]; then
  OLD_OUT="$(mktemp -d "${ROOT}/.dist-release.old.XXXXXX")"
  rmdir "$OLD_OUT"
  mv "$OUT" "$OLD_OUT"
fi
mv "$STAGE" "$OUT"
if [[ -n "$OLD_OUT" ]]; then
  rm -rf "$OLD_OUT"
  OLD_OUT=""
fi
trap - EXIT
