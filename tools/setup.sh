#!/bin/bash
# Install the pinned Android toolchain (JDK, command-line tools, SDK packages) in stable user paths.
# Idempotent: anything already installed at the pinned version is skipped.
#
#   tools/setup.sh            install what is missing
#   tools/setup.sh --dry-run  print what would be done, change nothing
#
# Paths: JDK in ~/Library/Java/JavaVirtualMachines/<release>, SDK in ~/Library/Android/sdk.
# Running it accepts the Android SDK licenses for this user (sdkmanager --licenses).
set -euo pipefail

DRY=0
case "${1:-}" in
  --dry-run) DRY=1 ;;
  "") ;;
  *) echo "usage: $0 [--dry-run]" >&2; exit 2 ;;
esac

HERE="$(cd "$(dirname "$0")" && pwd)"
. "$HERE/versions.conf"

JDK_ROOT="${T3_JDK_ROOT:-$HOME/Library/Java/JavaVirtualMachines}"
JDK_DIR="$JDK_ROOT/$JDK_RELEASE"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
CACHE="${T3_CACHE:-$HOME/Library/Caches/total3-apps}"
LOCK="$CACHE/setup.lock"

say() { echo "setup: $*"; }
die() { echo "setup: ERROR: $*" >&2; exit 1; }

[ -n "${JDK_URL:-}" ] && [ -n "${CMDLINE_TOOLS_ZIP:-}" ] || \
  die "no pinned downloads for host $T3_HOST; add a case to tools/versions.conf."

# shasum is a Perl script on macOS and absent from a plain Linux box; sha*sum is the reverse.
if command -v shasum >/dev/null 2>&1; then
  sum() { shasum -a "$1" "$2" | awk '{print $1}'; }
else
  sum() { "sha$1sum" "$2" | awk '{print $1}'; }
fi

if [ "$DRY" = 0 ]; then
  mkdir -p "$CACHE"
  if ! mkdir "$LOCK" 2>/dev/null; then
    die "another setup.sh is running (lock $LOCK). If none is, remove that directory and retry."
  fi
  trap 'rmdir "$LOCK" 2>/dev/null || true' EXIT
fi

fetch() { # url dest algo sum
  local url="$1" dest="$2" algo="$3" want="$4" got
  if [ ! -f "$dest" ]; then
    say "downloading $url"
    curl -fL --retry 3 --connect-timeout 20 --max-time 1800 -o "$dest.part" "$url" || \
      die "download failed: $url (check the network and re-run)."
    mv "$dest.part" "$dest"
  fi
  got="$(sum "$algo" "$dest")"
  if [ "$got" != "$want" ]; then
    rm -f "$dest"
    die "checksum mismatch for $(basename "$dest") (got $got). The file was removed; re-run, and if it repeats update tools/versions.conf."
  fi
}

# --- JDK -------------------------------------------------------------------------------------
if [ -x "$JDK_DIR$JDK_HOME_SUFFIX/bin/java" ]; then
  say "JDK $JDK_RELEASE already installed"
elif [ "$DRY" = 1 ]; then
  say "would install JDK $JDK_RELEASE into $JDK_DIR"
else
  fetch "$JDK_URL" "$CACHE/$JDK_RELEASE.tar.gz" 256 "$JDK_SHA256"
  mkdir -p "$JDK_ROOT"
  tmp="$(mktemp -d "$JDK_ROOT/.t3-jdk.XXXXXX")"
  tar -xzf "$CACHE/$JDK_RELEASE.tar.gz" -C "$tmp"
  [ -x "$tmp/$JDK_RELEASE$JDK_HOME_SUFFIX/bin/java" ] || { rm -rf "$tmp"; die "unexpected JDK archive layout."; }
  mv "$tmp/$JDK_RELEASE" "$JDK_DIR"
  rmdir "$tmp"
  say "installed JDK into $JDK_DIR"
fi
export JAVA_HOME="$JDK_DIR$JDK_HOME_SUFFIX"

# --- command-line tools ----------------------------------------------------------------------
SDKMANAGER="$SDK/cmdline-tools/latest/bin/sdkmanager"
STAMP="$SDK/cmdline-tools/latest/.t3-zip"
if [ -x "$SDKMANAGER" ] && [ "$(cat "$STAMP" 2>/dev/null)" = "$CMDLINE_TOOLS_ZIP" ]; then
  say "command-line tools ($CMDLINE_TOOLS_ZIP) already installed"
elif [ "$DRY" = 1 ]; then
  say "would install $CMDLINE_TOOLS_ZIP into $SDK/cmdline-tools/latest"
else
  fetch "https://dl.google.com/android/repository/$CMDLINE_TOOLS_ZIP" "$CACHE/$CMDLINE_TOOLS_ZIP" 1 "$CMDLINE_TOOLS_SHA1"
  mkdir -p "$SDK/cmdline-tools"
  tmp="$(mktemp -d "$SDK/cmdline-tools/.t3.XXXXXX")"
  unzip -q "$CACHE/$CMDLINE_TOOLS_ZIP" -d "$tmp"
  [ -x "$tmp/cmdline-tools/bin/sdkmanager" ] || { rm -rf "$tmp"; die "unexpected command-line tools archive layout."; }
  if [ -e "$SDK/cmdline-tools/latest" ]; then
    mv "$SDK/cmdline-tools/latest" "$SDK/cmdline-tools/latest.replaced.$(date +%Y%m%d%H%M%S)"
  fi
  mv "$tmp/cmdline-tools" "$SDK/cmdline-tools/latest"
  rmdir "$tmp"
  echo "$CMDLINE_TOOLS_ZIP" > "$STAMP"
  say "installed command-line tools into $SDK/cmdline-tools/latest"
fi

# --- SDK packages ----------------------------------------------------------------------------
missing=""
for pkg in $SDK_PACKAGES; do
  [ -d "$SDK/${pkg//;//}" ] || missing="$missing $pkg"
done
if [ -z "$missing" ]; then
  say "SDK packages already installed: $SDK_PACKAGES"
elif [ "$DRY" = 1 ]; then
  say "would install SDK packages:$missing"
else
  say "accepting SDK licenses and installing:$missing"
  set +o pipefail  # 'yes' ends with SIGPIPE when sdkmanager is done
  yes | "$SDKMANAGER" --sdk_root="$SDK" --licenses >/dev/null
  # shellcheck disable=SC2086
  yes | "$SDKMANAGER" --sdk_root="$SDK" $missing >/dev/null
  set -o pipefail
  for pkg in $missing; do
    [ -d "$SDK/${pkg//;//}" ] || die "sdkmanager did not install $pkg; run '$SDKMANAGER --sdk_root=$SDK \"$pkg\"' to see why."
  done
fi

[ "$DRY" = 1 ] && { say "dry run: nothing changed"; exit 0; }
say "java:  $("$JAVA_HOME/bin/java" -version 2>&1 | head -1)"
say "adb:   $("$SDK/platform-tools/adb" version | head -1)"
say "done. Use 'source tools/env.sh' or the tools/*.sh wrappers."
