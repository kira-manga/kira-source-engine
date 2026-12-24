#!/usr/bin/env bash
# Prepare darwinkit's multi-target Kotlin/Native Linux->Apple overlay (ios_arm64 + ios_simulator_arm64)
# using Kotlin 2.4.21 on ubuntu-24.04. All files live under $RUNNER_TEMP (never $GITHUB_WORKSPACE).
set -euo pipefail
umask 077

WORK_DIR="${1:-${RUNNER_TEMP:?}/darwinkit-kmp}"
DARWINKIT_DIR="${DARWINKIT_DIR:-${RUNNER_TEMP:?}/darwinkit-repo}"
KOTLIN_VERSION="${KOTLIN_VERSION:-2.4.21}"
XTOOL_KONAN_TARGETS="${XTOOL_KONAN_TARGETS:-ios_arm64,ios_simulator_arm64}"
IOS_MIN="${IOS_MIN:-15.0}"
LLVM_HOME="${LLVM_HOME:-/usr/lib/llvm-18}"

[[ -n "${IPHONEOS_SDKROOT:-}" && -d "${IPHONEOS_SDKROOT}" ]] || {
  echo "::error::IPHONEOS_SDKROOT must be exported by setup-apple-sdk before prepare-kmp-linux.sh" >&2
  exit 1
}
[[ -n "${IPHONESIMULATOR_SDKROOT:-}" && -d "${IPHONESIMULATOR_SDKROOT}" ]] || {
  echo "::error::IPHONESIMULATOR_SDKROOT must be exported by setup-apple-sdk before prepare-kmp-linux.sh" >&2
  exit 1
}

KMP_ROOT="$DARWINKIT_DIR/integrations/kotlin-linux-apple"
[[ -d "$KMP_ROOT/scripts" ]] || {
  echo "::error::Missing darwinkit Kotlin/Native scripts at $KMP_ROOT/scripts" >&2
  exit 1
}

APPLE_USR=""
for cand in \
  "${DARWINKIT_XCODE_APP:-}/Contents/Developer/Toolchains/XcodeDefault.xctoolchain/usr" \
  "${XDG_CONFIG_HOME:-$HOME/.config}/swiftpm/swift-sdks/darwin.artifactbundle/Developer/Toolchains/XcodeDefault.xctoolchain/usr" \
  "$HOME/.swiftpm/swift-sdks/darwin.artifactbundle/Developer/Toolchains/XcodeDefault.xctoolchain/usr"; do
  if [[ -n "$cand" && -d "$cand/lib/clang" && -d "$cand/lib/swift" ]]; then
    APPLE_USR="$cand"
    break
  fi
done
[[ -n "$APPLE_USR" ]] || {
  echo "::error::Could not locate Apple XcodeDefault.xctoolchain/usr/lib/{clang,swift}" >&2
  exit 1
}

PATCH_DIR="${RUNNER_TEMP}/darwinkit-kmp-patch-${KOTLIN_VERSION}"
if [[ ! -f "$PATCH_DIR/patched-utils.jar" ]]; then
  mkdir -p "$PATCH_DIR"
  KOTLIN_VERSION="$KOTLIN_VERSION" XTOOL_WORK="$PATCH_DIR" \
    bash "$KMP_ROOT/scripts/build-fast.sh"
fi

rm -rf -- "$WORK_DIR"
mkdir -p "$WORK_DIR"
cp "$PATCH_DIR/patched-utils.jar" "$WORK_DIR/patched-utils.jar"

APPLE_TOOLCHAIN="$WORK_DIR/apple-toolchain"
bash "$KMP_ROOT/scripts/toolchain.sh" "$APPLE_TOOLCHAIN" "$LLVM_HOME" "$APPLE_USR"

unset XTOOL_KONAN_TARGET
export KOTLIN_VERSION
export XTOOL_KONAN_TARGETS
export XTOOL_WORK="$WORK_DIR"
export LLVM_HOME
export APPLE_TOOLCHAIN
export IOS_MIN
export IPHONEOS_SDKROOT
export IPHONESIMULATOR_SDKROOT

bash "$KMP_ROOT/scripts/prepare.sh"

{
  echo "XTOOL_WORK=$WORK_DIR"
  echo "APPLE_TOOLCHAIN=$APPLE_TOOLCHAIN"
  echo "DARWINKIT_KMP_INIT_SCRIPT=$KMP_ROOT/scripts/repos.init.gradle"
  echo "LLVM_HOME=$LLVM_HOME"
  echo "KOTLIN_VERSION=$KOTLIN_VERSION"
  echo "XTOOL_KONAN_TARGETS=$XTOOL_KONAN_TARGETS"
} >> "$GITHUB_ENV"
echo "$APPLE_TOOLCHAIN/bin" >> "$GITHUB_PATH"

echo "Prepared Kotlin/Native $KOTLIN_VERSION Linux->Apple overlay ($XTOOL_KONAN_TARGETS) in $WORK_DIR"
