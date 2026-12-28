#!/usr/bin/env bash
# Builds what runs the game, from the project's folder native and from the source of Ruffle in the folder ruffle, which is a submodule
# (git submodule update --init):
#   android  app/src/main/jniLibs, the player of the app
#   web      app/src/main/assets/ruffle, for the app's compatibility mode and for other pages
#   windows  desktop/src/main/window, the window of a game for the program for Windows. This one can only be built on Windows
#
# usage: native/build.sh [android] [web] [windows]   (from Git Bash or any other bash, all that can be built here by default)
#
# Needs Rust. The one for Android also needs the targets aarch64-linux-android and x86_64-linux-android, and ANDROID_NDK_HOME. The one for
# Windows needs Microsoft's C++ build tools. The web one needs the target wasm32-unknown-unknown, a JDK, Node.js, wasm-bindgen-cli 0.2.127
# and binaryen, see "Building from source" in ruffle/web/README.md. CARGO_BUILD_JOBS limits the CPU use.
set -euo pipefail

project=$(cd "$(dirname "$0")/.." && pwd)
[ -f "$project/ruffle/Cargo.toml" ] || { echo "The source of Ruffle is missing: git submodule update --init"; exit 1; }

# Where cargo puts what it builds. Paths of Windows are of no use to bash.
target=${CARGO_TARGET_DIR:-$project/native/target}
if command -v cygpath > /dev/null; then target=$(cygpath "$target"); fi

build_android() {
  local tools exe='' script='' abi triple name
  tools=$(cd "${ANDROID_NDK_HOME:?}"/toolchains/llvm/prebuilt/*/bin && pwd)
  if [ -f "$tools/llvm-ar.exe" ]; then
    tools=$(cygpath -m "$tools") exe=.exe script=.cmd
  fi
  cd "$project/native"
  for abi in arm64-v8a x86_64; do
    [ $abi = x86_64 ] && triple=x86_64-linux-android || triple=aarch64-linux-android
    name=${triple//-/_}
    # The number is minSdk in app/build.gradle.kts.
    export "CC_$name=$tools/${triple}26-clang$script" "CXX_$name=$tools/${triple}26-clang++$script"
    export "AR_$name=$tools/llvm-ar$exe" "CARGO_TARGET_${name^^}_LINKER=$tools/${triple}26-clang$script"
    cargo build --locked --profile dist --target "$triple" -p player-android
    mkdir -p "$project/app/src/main/jniLibs/$abi"
    "$tools/llvm-strip$exe" --strip-unneeded -o "$project/app/src/main/jniLibs/$abi/libplayer.so" "$target/$triple/dist/libplayer.so"
  done
}

build_windows() {
  local triple=x86_64-pc-windows-msvc
  cd "$project/native"
  cargo build --locked --profile dist --target "$triple" -p game-window
  mkdir -p "$project/desktop/src/main/window"
  cp "$target/$triple/dist/game-window.exe" "$project/desktop/src/main/window/游戏窗口.exe"
}

build_web() {
  local assets=$project/app/src/main/assets/ruffle
  cd "$project/ruffle/web"
  [ -d node_modules ] || npm ci --ignore-scripts

  # Ruffle's scripts only look for the result in the default place.
  unset CARGO_TARGET_DIR

  # Optimises across all crates. This takes much longer than Ruffle's default, but the game runs faster.
  export CARGO_PROFILE_WEB_WASM_EXTENSIONS_LTO=fat CARGO_PROFILE_WEB_WASM_EXTENSIONS_CODEGEN_UNITS=1

  # In a process with 32 bits, browsers only reserve room for the memory to grow if they know its maximum. Without that,
  # they have to copy all of it each time, and soon don't find enough room in one piece.
  export RUSTFLAGS="-C link-arg=--max-memory=4294967296"
  rm -rf packages/core/dist packages/selfhosted/dist
  npm run build --workspace=ruffle-core
  npm run build --workspace=ruffle-selfhosted

  rm -rf "$assets"
  mkdir -p "$assets"
  cd packages/selfhosted/dist
  cp ruffle.js ./*.wasm package.json LICENSE_* "$assets"
}

if [ $# -eq 0 ]; then
  set -- android web
  [ "${OS:-}" != Windows_NT ] || set -- "$@" windows
fi
for part in "$@"; do
  # In a shell of its own, since the settings of one would get in the way of the others.
  ("build_$part")
done
