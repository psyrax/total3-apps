# Source this file (bash or zsh) to get the pinned toolchain in the current shell:
#   source tools/env.sh
# It only exports variables; it installs nothing. Run tools/setup.sh first.
_t3_dir="$(cd "$(dirname "${BASH_SOURCE[0]:-$0}")" && pwd)"
. "$_t3_dir/versions.conf"
export JAVA_HOME="${T3_JDK_ROOT:-$HOME/Library/Java/JavaVirtualMachines}/$JDK_RELEASE${JDK_HOME_SUFFIX:-}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
if [ ! -x "$JAVA_HOME/bin/java" ]; then
  echo "env.sh: no JDK at $JAVA_HOME. Run tools/setup.sh." >&2
  return 1 2>/dev/null || exit 1
fi
if [ ! -x "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" ]; then
  echo "env.sh: no Android SDK at $ANDROID_HOME. Run tools/setup.sh." >&2
  return 1 2>/dev/null || exit 1
fi
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
unset _t3_dir
