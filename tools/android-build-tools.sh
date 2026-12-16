#!/bin/bash
# Resolve Android SDK build-tools for apksigner, aapt, and other SDK tools.
#
# Precedence:
#   1. ANDROID_BUILD_TOOLS, when set to a stable X.Y.Z version that is installed
#   2. buildToolsVersion declared by AndroidReceiver Gradle files, when that
#      exact version is installed and provides every requested tool
#   3. the highest installed stable X.Y.Z directory that provides every tool
#
# SDK root: ANDROID_SDK_ROOT, then ANDROID_HOME, then "$HOME/Library/Android/sdk".
# Pre-release directories (names that are not stable X.Y.Z) are ignored.
# ANDROID_BUILD_TOOLS accepts only a stable X.Y.Z version.
#
# Usage:
#   ./tools/android-build-tools.sh apksigner
#   ./tools/android-build-tools.sh apksigner aapt
# Prints the chosen build-tools directory on stdout.

android_sdk_root() {
  if [[ -n "${ANDROID_SDK_ROOT:-}" ]]; then
    printf '%s\n' "$ANDROID_SDK_ROOT"
    return 0
  fi
  if [[ -n "${ANDROID_HOME:-}" ]]; then
    printf '%s\n' "$ANDROID_HOME"
    return 0
  fi
  printf '%s\n' "${HOME:-}/Library/Android/sdk"
}

android_build_tools_trim() {
  local value="$1"
  value="${value#"${value%%[![:space:]]*}"}"
  value="${value%"${value##*[![:space:]]}"}"
  printf '%s\n' "$value"
}

android_build_tools_extract_version() {
  local line="$1"
  printf '%s\n' "$line" | sed -n -E \
    's/^(android\.)?buildToolsVersion[[:space:]]*[=([:space:]]*["'\'']?([0-9]+\.[0-9]+\.[0-9]+)([^0-9.-].*)?$/\2/p'
}

android_project_build_tools_version() {
  local repo_root="$1"
  local android_dir="$repo_root/AndroidReceiver"
  local file line stripped trimmed extracted matches unique count joined
  matches=""
  if [[ ! -d "$android_dir" ]]; then
    return 0
  fi
  while IFS= read -r file; do
    [[ -n "$file" ]] || continue
    while IFS= read -r line || [[ -n "$line" ]]; do
      stripped="${line%%//*}"
      trimmed="$(android_build_tools_trim "$stripped")"
      case "$trimmed" in
        "" | "#"*) continue ;;
      esac
      extracted="$(android_build_tools_extract_version "$trimmed")"
      if [[ -n "$extracted" ]]; then
        matches="${matches}${extracted}"$'\n'
      fi
    done < "$file"
  done < <(find "$android_dir" \
    \( -path '*/build/*' -o -path '*/.gradle/*' \) -prune -o \
    -type f \( -name '*.gradle' -o -name '*.gradle.kts' -o -name 'gradle.properties' \) -print)

  if [[ -z "$matches" ]]; then
    return 0
  fi
  unique="$(printf '%s' "$matches" | awk 'NF && !seen[$0]++ { print }')"
  count="$(printf '%s\n' "$unique" | awk 'NF { c++ } END { print c+0 }')"
  if [[ "$count" -gt 1 ]]; then
    joined="$(printf '%s\n' "$unique" | sort | paste -sd ' ' -)"
    printf 'android-build-tools: Android project configures more than one buildToolsVersion: %s\n' "$joined" >&2
    return 1
  fi
  printf '%s\n' "$unique"
}

android_build_tools_print_installed() {
  local build_tools_dir="$1"
  local path name listing sorted found
  listing=""
  found=0
  for path in "$build_tools_dir"/*; do
    [[ -e "$path" ]] || continue
    name="${path##*/}"
    listing="${listing}${name}"$'\n'
    found=1
  done
  if [[ "$found" -eq 0 ]]; then
    printf 'android-build-tools: Installed build-tools: (none)\n' >&2
    return 0
  fi
  sorted="$(printf '%s' "$listing" | awk 'NF' | sort | paste -sd ' ' -)"
  printf 'android-build-tools: Installed build-tools: %s\n' "$sorted" >&2
}

android_build_tools_candidates() {
  local build_tools_dir="$1"
  shift
  local path name tool missing
  for path in "$build_tools_dir"/*; do
    [[ -d "$path" ]] || continue
    name="${path##*/}"
    [[ "$name" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || continue
    missing=0
    for tool in "$@"; do
      if [[ ! -x "$path/$tool" ]]; then
        missing=1
        break
      fi
    done
    if [[ "$missing" -eq 0 ]]; then
      printf '%s\n' "$name"
    fi
  done
}

android_build_tools_highest() {
  awk '
    NF {
      split($0, parts, ".")
      major = parts[1] + 0
      minor = parts[2] + 0
      patch = parts[3] + 0
      if (!seen || major > best_major || (major == best_major && minor > best_minor) || (major == best_major && minor == best_minor && patch > best_patch)) {
        seen = 1
        best = $0
        best_major = major
        best_minor = minor
        best_patch = patch
      }
    }
    END {
      if (seen) print best
    }
  '
}

android_build_tools_join() {
  local joined="" tool
  for tool in "$@"; do
    if [[ -z "$joined" ]]; then
      joined="$tool"
    else
      joined="$joined and $tool"
    fi
  done
  printf '%s\n' "$joined"
}

resolve_android_build_tools_dir() {
  local repo_root="$1"
  shift
  local tool sdk_root sdk_build_tools pinned missing_tool project_version chosen joined
  if [[ -z "$repo_root" || $# -lt 1 ]]; then
    printf 'android-build-tools: usage: resolve_android_build_tools_dir REPO_ROOT TOOL [TOOL...]\n' >&2
    return 64
  fi
  for tool in "$@"; do
    if [[ ! "$tool" =~ ^[A-Za-z0-9._+-]+$ ]]; then
      printf 'android-build-tools: invalid build tool name: %s\n' "$tool" >&2
      return 1
    fi
  done

  sdk_root="$(android_sdk_root)"
  sdk_build_tools="$sdk_root/build-tools"
  if [[ ! -d "$sdk_build_tools" ]]; then
    printf 'android-build-tools: Android SDK build-tools directory not found: %s\n' "$sdk_build_tools" >&2
    printf 'android-build-tools: Set ANDROID_SDK_ROOT or ANDROID_HOME to an SDK with build-tools installed.\n' >&2
    return 1
  fi

  if [[ -n "${ANDROID_BUILD_TOOLS:-}" ]]; then
    if [[ ! "$ANDROID_BUILD_TOOLS" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
      printf 'android-build-tools: ANDROID_BUILD_TOOLS must be a stable X.Y.Z version, got: %s\n' "$ANDROID_BUILD_TOOLS" >&2
      return 1
    fi
    pinned="$sdk_build_tools/$ANDROID_BUILD_TOOLS"
    for tool in "$@"; do
      if [[ ! -x "$pinned/$tool" ]]; then
        printf 'android-build-tools: ANDROID_BUILD_TOOLS=%s does not provide an executable %s at %s\n' \
          "$ANDROID_BUILD_TOOLS" "$tool" "$pinned/$tool" >&2
        android_build_tools_print_installed "$sdk_build_tools"
        return 1
      fi
    done
    printf '%s\n' "$pinned"
    return 0
  fi

  project_version="$(android_project_build_tools_version "$repo_root")" || return $?
  if [[ -n "$project_version" ]]; then
    pinned="$sdk_build_tools/$project_version"
    missing_tool=""
    for tool in "$@"; do
      if [[ ! -x "$pinned/$tool" ]]; then
        missing_tool="$tool"
        break
      fi
    done
    if [[ -n "$missing_tool" ]]; then
      printf 'android-build-tools: Android project configures build-tools %s, but %s is not executable at %s\n' \
        "$project_version" "$missing_tool" "$pinned/$missing_tool" >&2
      printf 'android-build-tools: Set ANDROID_BUILD_TOOLS to an installed version to override the project pin.\n' >&2
      android_build_tools_print_installed "$sdk_build_tools"
      return 1
    fi
    printf '%s\n' "$pinned"
    return 0
  fi

  chosen="$(android_build_tools_candidates "$sdk_build_tools" "$@" | android_build_tools_highest)"
  if [[ -z "$chosen" ]]; then
    joined="$(android_build_tools_join "$@")"
    printf 'android-build-tools: No installed Android build-tools version provides executable %s.\n' "$joined" >&2
    printf 'android-build-tools: Looked in: %s\n' "$sdk_build_tools" >&2
    android_build_tools_print_installed "$sdk_build_tools"
    return 1
  fi
  printf '%s\n' "$sdk_build_tools/$chosen"
}

if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
  set -euo pipefail
  if [[ $# -lt 1 ]]; then
    printf 'usage: %s TOOL [TOOL...]\n' "$0" >&2
    exit 64
  fi
  repo_root="$(cd "$(dirname "$0")/.." && pwd)"
  resolve_android_build_tools_dir "$repo_root" "$@"
fi
