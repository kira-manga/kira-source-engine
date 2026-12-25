#!/usr/bin/env bash
# Stage the private Apple SDK archive from GHCR into $RUNNER_TEMP on ubuntu-24.04.
# All staged Apple files live under $RUNNER_TEMP (never $GITHUB_WORKSPACE) and are scrubbed
# by scripts/darwinkit/cleanup-apple-inputs.sh in `if: always()`.
set -euo pipefail
umask 077

# Default GHCR OCI artifact; override DARWINKIT_SDK_REF (e.g.
# ghcr.io/apdelrahman1911/apple-sdk-staging-private/xcode-sdk-slim:latest) if needed.
SDK_REF="${DARWINKIT_SDK_REF:-ghcr.io/kira-bots/darwinkit-apple-sdk:xcode-26}"

if [[ -z "${DARWINKIT_GHCR_TOKEN:-}" ]]; then
  echo "::error::DARWINKIT_GHCR_TOKEN is required to pull the private Apple SDK artifact" >&2
  exit 1
fi

if ! command -v zstd >/dev/null 2>&1; then
  sudo apt-get -o Acquire::Retries=3 update -qq
  sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends zstd
fi

work=$(mktemp -d "${RUNNER_TEMP:?}/darwinkit-stage.XXXXXX")
trap 'rm -rf -- "$work"' EXIT

install_pinned_oras() {
  local dir=$1
  local version="1.4.0"
  local archive="oras_${version}_linux_amd64.tar.gz"
  local ORAS_SHA256="d8e1dce2fd8ce996f1d901845b688eb0cf505a6082897606f053825bb47935d1"
  mkdir -p "$dir"
  (
    cd "$dir"
    trap 'rm -f "$archive"' EXIT
    curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
      --retry 3 --max-time 60 -o "$archive" \
      "https://github.com/oras-project/oras/releases/download/v${version}/${archive}"
    printf '%s  %s\n' "$ORAS_SHA256" "$archive" | sha256sum --check -
    tar --no-same-owner --no-same-permissions -xzf "$archive" oras
  )
  export PATH="$dir:$PATH"
}

install_pinned_oras "$work/oras-tools"
ORAS_BIN="$work/oras-tools/oras"

printf '%s' "$DARWINKIT_GHCR_TOKEN" | "$ORAS_BIN" login --registry-config "$work/registry.json" \
  --username "${GITHUB_ACTOR:-x-access-token}" --password-stdin ghcr.io >/dev/null
unset DARWINKIT_GHCR_TOKEN

mkdir -p "$work/pulled"
"$ORAS_BIN" pull --registry-config "$work/registry.json" --output "$work/pulled" "$SDK_REF" >/dev/null
rm -f -- "$work/registry.json"

archive=$(find "$work/pulled" -type f \( -name '*.tar.zst' -o -name '*.tar.gz' -o -name '*.tar.xz' -o -name '*.tar' \) | head -n 1 || true)
if [[ -z "$archive" ]]; then
  echo "::error::Pulled GHCR artifact did not contain an Apple SDK tarball" >&2
  exit 1
fi

out_dir="${RUNNER_TEMP}/darwinkit-xcode-extract"
rm -rf -- "$out_dir"
mkdir -p "$out_dir"
if zstd -t "$archive" >/dev/null 2>&1; then
  tar --zstd --no-same-owner --no-same-permissions -xf "$archive" -C "$out_dir"
else
  tar --no-same-owner --no-same-permissions -xf "$archive" -C "$out_dir"
fi

xcode_app=""
if [[ -d "$out_dir/Contents/Developer" ]]; then
  xcode_app="$out_dir"
else
  found_dev=$(find "$out_dir" -maxdepth 4 -type d -path '*/Contents/Developer' | head -n 1 || true)
  if [[ -n "$found_dev" ]]; then
    xcode_app="$(dirname "$(dirname "$found_dev")")"
  fi
fi

if [[ -z "$xcode_app" || ! -d "$xcode_app/Contents/Developer" ]]; then
  echo "::error::Extracted SDK archive did not contain Contents/Developer" >&2
  exit 1
fi

printf 'DARWINKIT_XCODE_APP=%s\n' "$xcode_app" >> "$GITHUB_ENV"
echo "Staged Apple Xcode SDK at $xcode_app"
