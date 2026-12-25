#!/usr/bin/env bash
# Scrub temporary Apple SDK files, DarwinKit staging/overlay directories, and SwiftPM SDK bundles.
# Always run in `if: always()`.
set -euo pipefail

if [[ -n "${RUNNER_TEMP:-}" && "${RUNNER_TEMP}" != "/" ]]; then
  runner_temp_real="$(realpath -m -- "${RUNNER_TEMP}")"
  if [[ -n "$runner_temp_real" && "$runner_temp_real" != "/" ]]; then
    for path in "${RUNNER_TEMP}"/darwinkit-* "${RUNNER_TEMP}/ios-on-linux-sdks"; do
      if [[ -e "$path" || -L "$path" ]]; then
        rm -rf -- "$path" || true
      fi
    done

    for candidate in \
      "${DARWINKIT_XCODE_APP:-}" \
      "${IPHONEOS_SDKROOT:-}" \
      "${IPHONESIMULATOR_SDKROOT:-}" \
      "${XTOOL_WORK:-}"; do
      [[ -n "$candidate" ]] || continue
      if [[ -L "$candidate" ]]; then
        parent_real="$(realpath -m -- "$(dirname -- "$candidate")")"
        if [[ "$parent_real" == "$runner_temp_real" || "$parent_real" == "$runner_temp_real"/* ]]; then
          rm -f -- "$candidate" || true
        fi
      elif [[ -e "$candidate" ]]; then
        resolved="$(realpath -m -- "$candidate")"
        if [[ "$resolved" == "$runner_temp_real"/* && "$resolved" != "$runner_temp_real" ]]; then
          rm -rf -- "$resolved" || true
        fi
      fi
    done
  fi
fi

for path in \
  "${XDG_CONFIG_HOME:-$HOME/.config}/swiftpm/swift-sdks/darwin.artifactbundle" \
  "$HOME/.swiftpm/swift-sdks/darwin.artifactbundle"; do
  if [[ -n "$path" && "$path" != "/" && ( -e "$path" || -L "$path" ) ]]; then
    rm -rf -- "$path" || true
  fi
done
