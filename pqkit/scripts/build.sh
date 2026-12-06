#!/usr/bin/env bash
# Builds and tests pqkit and its bindings. Packages go to dist/ (git ignores it; the apps vendor from it).
#
#   scripts/build.sh              all of the steps below, in this order (test-kotlin only when kotlinc and JNA_JAR are
#                                 there)
#   scripts/build.sh test         cargo fmt --check, cargo test, cargo clippy (host and wasm32), -D warnings
#   scripts/build.sh apple        dist/apple: PqKitFFI.xcframework (iOS arm64; iOS simulator arm64 + x86_64; macOS
#                                 arm64 + x86_64; iOS 17, macOS 14) and swift/PqKit.swift (macOS only)
#   scripts/build.sh android      dist/android: jniLibs/<abi>/libpqkit_uniffi.so (arm64-v8a, armeabi-v7a, x86_64, x86;
#                                 API 26, 16 KB pages) and kotlin/ (the app adds net.java.dev.jna:jna, @aar)
#   scripts/build.sh wasm         dist/wasm/node: pqkit_wasm.js, pqkit_wasm_bg.wasm, pqkit_wasm.d.ts (Node, CommonJS)
#   scripts/build.sh test-swift   swift test on this Mac against dist/apple
#   scripts/build.sh test-kotlin  Kotlin on the JVM through JNA (needs kotlinc or KOTLINC, and JNA_JAR)
#   scripts/build.sh test-wasm    Node against dist/wasm/node
#   scripts/build.sh manifest     dist/MANIFEST.txt: toolchain, size and SHA-256 of every file in dist/
#
# Needs the Rust targets (it names any that are missing), Xcode, the Android NDK (ANDROID_NDK_HOME, else the newest
# under ~/Library/Android/sdk/ndk), wasm-bindgen-cli of the same version as bindings/wasm and Node. Honours
# CARGO_TARGET_DIR. Packages are release builds (LTO, one codegen unit).

set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"
TARGET_DIR=${CARGO_TARGET_DIR:-$ROOT/target}
DIST=$ROOT/dist
LIB=pqkit_uniffi
FFI=PqKitFFI
VERSION=$(sed -n 's/^version = "\(.*\)"$/\1/p' Cargo.toml | head -1)
WASM_BINDGEN_VERSION=0.2.130 # must equal the wasm-bindgen version in bindings/wasm/Cargo.toml
IOS_MIN=17.0
MACOS_MIN=14.0
ANDROID_API=26
VECTORS=$ROOT/tests/vectors/drive-interop.txt

die() {
  echo "build.sh: $*" >&2
  exit 1
}

need_targets() {
  local installed missing=()
  installed=$(rustup target list --installed)
  for target in "$@"; do
    grep -qx "$target" <<<"$installed" || missing+=("$target")
  done
  [ ${#missing[@]} -eq 0 ] || die "missing Rust targets: rustup target add ${missing[*]}"
}

# Swift or Kotlin sources from the metadata in a built library (UniFFI's library mode; bindings/uniffi/uniffi.toml
# names the module and package).
generate() {
  local library=$1 language=$2 dir=$3
  rm -rf "$dir"
  mkdir -p "$dir"
  cargo run --locked --quiet -p uniffi-bindgen -- generate --library "$library" --language "$language" \
    --no-format --out-dir "$dir"
}

test_rust() {
  need_targets wasm32-unknown-unknown
  cargo fmt --all --check
  cargo test --workspace --locked
  cargo clippy --workspace --all-targets --locked -- -D warnings
  cargo clippy -p pqkit-wasm --target wasm32-unknown-unknown --locked -- -D warnings
}

plist() {
  local min_key=$1 min=$2
  cat <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>CFBundleExecutable</key>
	<string>$FFI</string>
	<key>CFBundleIdentifier</key>
	<string>com.syconx.pqkit.ffi</string>
	<key>CFBundleName</key>
	<string>$FFI</string>
	<key>CFBundlePackageType</key>
	<string>FMWK</string>
	<key>CFBundleShortVersionString</key>
	<string>$VERSION</string>
	<key>CFBundleVersion</key>
	<string>1</string>
	<key>$min_key</key>
	<string>$min</string>
</dict>
</plist>
EOF
}

# A static framework around one archive. A framework module keeps its module map apart from other XCFrameworks'
# Headers/module.modulemap (libsignal's, Drive core's) in the same app. macOS frameworks use the versioned layout.
framework() {
  local dir=$1 archive=$2 platform=$3 gen=$4
  local fw=$dir/$FFI.framework
  local inner=$fw
  [ "$platform" = macos ] && inner=$fw/Versions/A
  mkdir -p "$inner/Headers" "$inner/Modules"
  cp "$archive" "$inner/$FFI"
  cp "$gen/$FFI.h" "$inner/Headers/"
  sed 's/^module /framework module /' "$gen/$FFI.modulemap" >"$inner/Modules/module.modulemap"
  if [ "$platform" = macos ]; then
    mkdir -p "$inner/Resources"
    plist LSMinimumSystemVersion "$MACOS_MIN" >"$inner/Resources/Info.plist"
    ln -s A "$fw/Versions/Current"
    for item in "$FFI" Headers Modules Resources; do
      ln -s "Versions/Current/$item" "$fw/$item"
    done
  else
    plist MinimumOSVersion "$IOS_MIN" >"$inner/Info.plist"
  fi
}

apple() {
  [ "$(uname -s)" = Darwin ] || die "apple is built on macOS"
  local ios=aarch64-apple-ios sims=(aarch64-apple-ios-sim x86_64-apple-ios) macs=(aarch64-apple-darwin x86_64-apple-darwin)
  need_targets "$ios" "${sims[@]}" "${macs[@]}"
  # Only the static library: Apple apps link it, and no dylib is built that nobody ships.
  for target in "$ios" "${sims[@]}"; do
    IPHONEOS_DEPLOYMENT_TARGET=$IOS_MIN cargo rustc --locked -p pqkit-uniffi --lib --release --target "$target" \
      --crate-type staticlib
  done
  for target in "${macs[@]}"; do
    MACOSX_DEPLOYMENT_TARGET=$MACOS_MIN cargo rustc --locked -p pqkit-uniffi --lib --release --target "$target" \
      --crate-type staticlib
  done
  local work=$TARGET_DIR/pqkit-apple
  rm -rf "$work"
  mkdir -p "$work/ios" "$work/ios-sim" "$work/macos"
  local release=release/lib$LIB.a
  generate "$TARGET_DIR/$ios/$release" swift "$work/gen"
  cp "$TARGET_DIR/$ios/$release" "$work/ios/lib.a"
  lipo -create "$TARGET_DIR/${sims[0]}/$release" "$TARGET_DIR/${sims[1]}/$release" -output "$work/ios-sim/lib.a"
  lipo -create "$TARGET_DIR/${macs[0]}/$release" "$TARGET_DIR/${macs[1]}/$release" -output "$work/macos/lib.a"
  for slice in ios ios-sim macos; do
    # Debug symbols only: the archive's global symbols stay for the app's linker.
    xcrun strip -S "$work/$slice/lib.a"
  done
  framework "$work/ios" "$work/ios/lib.a" ios "$work/gen"
  framework "$work/ios-sim" "$work/ios-sim/lib.a" ios "$work/gen"
  framework "$work/macos" "$work/macos/lib.a" macos "$work/gen"
  rm -rf "$DIST/apple"
  mkdir -p "$DIST/apple/swift"
  xcodebuild -create-xcframework -framework "$work/ios/$FFI.framework" -framework "$work/ios-sim/$FFI.framework" \
    -framework "$work/macos/$FFI.framework" -output "$DIST/apple/$FFI.xcframework" >/dev/null
  cp "$work/gen/PqKit.swift" "$DIST/apple/swift/"
  echo "apple: $DIST/apple"
}

find_ndk() {
  local ndk=${ANDROID_NDK_HOME:-}
  if [ -z "$ndk" ]; then
    ndk=$(find "$HOME/Library/Android/sdk/ndk" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | sort -V | tail -1)
  fi
  [ -n "$ndk" ] && [ -d "$ndk/toolchains/llvm/prebuilt" ] || die "Android NDK not found: set ANDROID_NDK_HOME"
  echo "$ndk"
}

android() {
  local ndk host
  ndk=$(find_ndk)
  case "$(uname -s)" in
    Darwin) host=darwin-x86_64 ;;
    Linux) host=linux-x86_64 ;;
    *) die "unsupported host $(uname -s)" ;;
  esac
  local bin=$ndk/toolchains/llvm/prebuilt/$host/bin
  # Rust target, the ABI directory Android loads from, the NDK compiler prefix.
  local abis=("aarch64-linux-android arm64-v8a aarch64-linux-android" \
    "armv7-linux-androideabi armeabi-v7a armv7a-linux-androideabi" \
    "x86_64-linux-android x86_64 x86_64-linux-android" \
    "i686-linux-android x86 i686-linux-android")
  local entry target abi clang
  for entry in "${abis[@]}"; do
    read -r target _ _ <<<"$entry"
    need_targets "$target"
  done
  rm -rf "$DIST/android"
  for entry in "${abis[@]}"; do
    read -r target abi clang <<<"$entry"
    local upper=${target//-/_}
    upper=$(tr '[:lower:]' '[:upper:]' <<<"$upper")
    local cc=$bin/$clang$ANDROID_API-clang
    [ -x "$cc" ] || die "NDK compiler not found: $cc"
    # 16 KB pages: Android 15+ devices may use them; Google Play requires it of new apps.
    env "CARGO_TARGET_${upper}_LINKER=$cc" "CC_${target//-/_}=$cc" "AR_${target//-/_}=$bin/llvm-ar" \
      "CARGO_TARGET_${upper}_RUSTFLAGS=-C link-arg=-Wl,-z,max-page-size=16384" \
      cargo rustc --locked -p pqkit-uniffi --lib --release --target "$target" --crate-type cdylib
    mkdir -p "$DIST/android/jniLibs/$abi"
    cp "$TARGET_DIR/$target/release/lib$LIB.so" "$DIST/android/jniLibs/$abi/"
  done
  generate "$DIST/android/jniLibs/arm64-v8a/lib$LIB.so" kotlin "$DIST/android/kotlin"
  echo "android: $DIST/android (NDK $(basename "$ndk"), API $ANDROID_API)"
}

check_wasm_bindgen() {
  command -v wasm-bindgen >/dev/null ||
    die "wasm-bindgen not found: cargo install wasm-bindgen-cli --version $WASM_BINDGEN_VERSION --locked"
  local have
  have=$(wasm-bindgen --version | awk '{print $2}')
  [ "$have" = "$WASM_BINDGEN_VERSION" ] || die "wasm-bindgen $have, need $WASM_BINDGEN_VERSION"
}

wasm() {
  need_targets wasm32-unknown-unknown
  check_wasm_bindgen
  cargo build --locked -p pqkit-wasm --release --target wasm32-unknown-unknown
  rm -rf "$DIST/wasm"
  wasm-bindgen --target nodejs --out-dir "$DIST/wasm/node" "$TARGET_DIR/wasm32-unknown-unknown/release/pqkit_wasm.wasm"
  # wasm-bindgen's Node output is CommonJS; say so for this folder, whatever the app's package type.
  printf '{ "type": "commonjs" }\n' >"$DIST/wasm/node/package.json"
  echo "wasm: $DIST/wasm/node"
}

test_swift() {
  [ -d "$DIST/apple/$FFI.xcframework" ] || apple
  local pkg=$TARGET_DIR/pqkit-swift-test
  rm -rf "$pkg"
  mkdir -p "$pkg/Sources/PqKit" "$pkg/Tests/PqKitTests"
  cp bindings/uniffi/tests/swift/Package.swift "$pkg/"
  cp -R "$DIST/apple/$FFI.xcframework" "$pkg/"
  cp "$DIST/apple/swift/PqKit.swift" "$pkg/Sources/PqKit/"
  cp bindings/uniffi/tests/swift/PqKitTests.swift "$VECTORS" "$pkg/Tests/PqKitTests/"
  swift test --package-path "$pkg"
}

test_kotlin() {
  local kotlinc=${KOTLINC:-kotlinc}
  command -v "$kotlinc" >/dev/null || die "kotlinc not found (or set KOTLINC)"
  [ -f "${JNA_JAR:-}" ] || die "set JNA_JAR to a JNA 5.12 or newer jar"
  cargo build --locked -p pqkit-uniffi
  local dir=$TARGET_DIR/pqkit-kotlin-test library
  case "$(uname -s)" in
    Darwin) library=$TARGET_DIR/debug/lib$LIB.dylib ;;
    *) library=$TARGET_DIR/debug/lib$LIB.so ;;
  esac
  generate "$library" kotlin "$dir/src"
  "$kotlinc" -nowarn -cp "$JNA_JAR" -d "$dir/smoke.jar" -include-runtime \
    "$dir/src/com/syconx/pqkit/pqkit.kt" bindings/uniffi/tests/kotlin/Smoke.kt
  java -Djna.library.path="$TARGET_DIR/debug" -cp "$dir/smoke.jar:$JNA_JAR" SmokeKt "$VECTORS"
}

test_wasm() {
  [ -f "$DIST/wasm/node/pqkit_wasm.js" ] || wasm
  node bindings/wasm/tests/smoke.mjs "$DIST/wasm/node" "$VECTORS"
}

manifest() {
  local out=$DIST/MANIFEST.txt
  {
    echo "pqkit $VERSION"
    echo "source: $(git rev-parse --short HEAD 2>/dev/null || echo unknown)$(git status --porcelain -- . 2>/dev/null | grep -q . && echo ' (uncommitted changes in pqkit/)')"
    echo "rustc: $(rustc --version)"
    echo "wasm-bindgen: $WASM_BINDGEN_VERSION"
    echo "built: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo
    echo "bytes sha256 path"
    (cd "$DIST" && find . -type f ! -name MANIFEST.txt | sort | while read -r file; do
      echo "$(wc -c <"$file" | tr -d ' ') $(shasum -a 256 "$file" | awk '{print $1}') ${file#./}"
    done)
  } >"$out"
  echo "manifest: $out"
}

all() {
  test_rust
  apple
  android
  wasm
  test_swift
  if command -v "${KOTLINC:-kotlinc}" >/dev/null && [ -f "${JNA_JAR:-}" ]; then
    test_kotlin
  else
    echo "test-kotlin skipped: needs kotlinc (or KOTLINC) and JNA_JAR"
  fi
  test_wasm
  manifest
}

case "${1:-all}" in
  all) all ;;
  test) test_rust ;;
  apple) apple ;;
  android) android ;;
  wasm) wasm ;;
  test-swift) test_swift ;;
  test-kotlin) test_kotlin ;;
  test-wasm) test_wasm ;;
  manifest) manifest ;;
  *)
    sed -n '2,19p' "$0" >&2
    exit 2
    ;;
esac
