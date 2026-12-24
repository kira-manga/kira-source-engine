#!/usr/bin/env bash
# Scrub temporary Apple SDK files, DarwinKit staging/overlay directories, and SwiftPM SDK bundles.
# Always run in `if: always()`.
set -euo pipefail

if [[ -n "${RUNNER_TEMP:-}" && "${RUNNER_TEMP}" != "/" ]]; then
  for path in "${RUNNER_TEMP}"/darwinkit-* "${RUNNER_TEMP}/ios-on-linux-sdks"; do
    if [[ -e "$path" || -L "$path" ]]; then
      rm -rf -- "$path" || true
    fi
  done
fi

for path in \
  "${XDG_CONFIG_HOME:-$HOME/.config}/swiftpm/swift-sdks/darwin.artifactbundle" \
  "$HOME/.swiftpm/swift-sdks/darwin.artifactbundle"; do
  if [[ -n "$path" && "$path" != "/" && ( -e "$path" || -L "$path" ) ]]; then
    rm -rf -- "$path" || true
  fi
done
