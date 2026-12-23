#!/usr/bin/env bash
# Checks the packaged toolchain on a device or emulator, with no network and without CodeAssist: it installs the APK, or
# takes the installed one and what stage.sh left, and builds, runs, tests and lints a crate that uses a procedural macro and makes a library.
#
# Usage: smoke.sh <adb serial> <abi> [apk]. The device's system must be of that ABI.
set -euo pipefail
cd "$(dirname "$0")"
ADB=(adb -s "$1"); ABI=$2; APK="${3:-}"
DIR=/data/local/tmp/rust-smoke
mkdir -p build
"${ADB[@]}" shell "rm -rf $DIR; mkdir -p $DIR/sysroot"
[[ -z "$APK" ]] || "${ADB[@]}" install -r --no-incremental "$APK"
LIBS="$("${ADB[@]}" shell pm path dev.codeassist.rust | tr -d '\r' | sed -n 's/^package:\(.*\)\/base.apk$/\1/p')/lib/${ABI/arm64-v8a/arm64}"
SYSROOT="build/out/$ABI/assets/rust-sysroot.zip"
if [[ -n "$APK" ]]; then SYSROOT=build/smoke-sysroot.zip; unzip -p "$APK" assets/rust-sysroot.zip > "$SYSROOT"; fi
"${ADB[@]}" push -q "$SYSROOT" "$DIR/sysroot.zip"
{
  echo "set -e; cd $DIR; unzip -q sysroot.zip -d sysroot; rm sysroot.zip; P=$DIR/sysroot; N=$LIBS"
  # The links the plugin makes, from its own list.
  sed -n 's/^ *"\([a-z.+/-]*\)" to "\(lib[a-z_]*\.so\)",$/mkdir -p $P\/$(dirname \1); ln -s $N\/\2 $P\/\1/p' ../../src/main/kotlin/dev/codeassist/rust/RustSdk.kt
  cat <<'S'
mkdir -p home tmp app/src; mv sysroot/starter-crates cargo
export HOME=$PWD/home TMPDIR=$PWD/tmp CARGO_HOME=$PWD/cargo CARGO_TARGET_DIR=$PWD/target RUST_PLUGIN_SYSROOT=$P CARGO=$P/bin/cargo \
  RUSTC=$P/bin/rustc RUSTDOC=$P/bin/rustdoc CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$P/bin/ld.lld \
  CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER=$P/bin/ld.lld LD_LIBRARY_PATH=$N LD_PRELOAD=$N/librustexec.so PATH=$P/bin:$PATH \
  CARGO_NET_OFFLINE=true CARGO_TERM_COLOR=never
cd app
cat > Cargo.toml <<'F'
[package]
name = "smoke"
version = "0.1.0"
edition = "2024"
[lib]
crate-type = ["cdylib", "rlib"]
[dependencies]
jni = "0.22"
serde = { version = "1", features = ["derive"] }
serde_json = "1"
F
cat > src/lib.rs <<'F'
/// ```
/// assert_eq!(smoke::json(7), r#"{"n":7}"#);
/// ```
pub fn json(n: u32) -> String {
    #[derive(serde::Serialize)]
    struct Value {
        n: u32,
    }
    serde_json::to_string(&Value { n }).unwrap()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_a_B_c<'caller>(
    _env: jni::EnvUnowned<'caller>,
    _this: jni::objects::JObject<'caller>,
) -> i32 {
    1
}

#[test]
fn works() {
    let caught = std::panic::catch_unwind(|| panic!("on purpose"));
    assert!(caught.is_err());
    assert_eq!(json(1), r#"{"n":1}"#);
}
F
echo 'fn main() { println!("SMOKE {} {}", std::env::consts::ARCH, smoke::json(42)); }' > src/main.rs
$P/bin/rustc -vV
$P/bin/cargo run
$P/bin/cargo test
$P/bin/cargo clippy -- -D warnings
$P/bin/cargo build --release --lib
ls -l $CARGO_TARGET_DIR/release/libsmoke.so
$P/bin/rust-analyzer --version
$P/bin/rustfmt --check src/lib.rs
echo SMOKE PASSED
S
} > build/smoke-device.sh
"${ADB[@]}" push -q build/smoke-device.sh "$DIR/run.sh"
"${ADB[@]}" shell "sh $DIR/run.sh 2>&1; rm -rf $DIR" | tee build/smoke.log
grep -q "SMOKE ${ABI/arm64-v8a/aarch64} {\"n\":42}" build/smoke.log && grep -q "SMOKE PASSED" build/smoke.log
