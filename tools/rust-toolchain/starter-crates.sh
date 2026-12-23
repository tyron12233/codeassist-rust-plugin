#!/usr/bin/env bash
# Makes build/starter-crates-<version>.zip: the crates that work with no network, as cargo keeps them. The index cache's
# format is cargo's own, so the plugin's cargo fills it, in the app of a connected device that has the plugin prepared.
# Upload the archive to the toolchain prerelease and put its checksum in SHA256SUMS. Also prints the Cargo.lock of the
# Android template (src/main/resources/android-cargo.lock).
#
# Usage: starter-crates.sh <adb serial> [app package]
set -euo pipefail
cd "$(dirname "$0")"
RUST=1.100.1
APP="${2:-com.tyron.code}"
ADB=(adb -s "$1")
mkdir -p build
cat > build/starter-crates-device.sh <<'S'
H=/data/user/0/$APP/files/plugin-private/dev.codeassist.rust; P=$H/sysroot; W=/data/user/0/$APP/cache/starter-crates
[ -x $P/bin/cargo ] || { echo "the plugin is not prepared" >&2; exit 1; }
N=$(dirname $(readlink $P/bin/cargo))
rm -rf $W; mkdir -p $W/all/src $W/android/src $W/home; cd $W || exit 1
export HOME=$W TMPDIR=$W CARGO_HOME=$W/home RUST_PLUGIN_SYSROOT=$P CARGO=$P/bin/cargo RUSTC=$P/bin/rustc LD_LIBRARY_PATH=$N \
  LD_PRELOAD=$N/librustexec.so SSL_CERT_FILE=$P/cert.pem CARGO_HTTP_CAINFO=$P/cert.pem
T="--target aarch64-linux-android --target x86_64-linux-android --target wasm32-unknown-unknown"
printf '[package]\nname = "app-crate-name"\nversion = "0.1.0"\nedition = "2024"\n[dependencies]\njni = "0.22"\n' > android/Cargo.toml
printf '[package]\nname = "all"\nversion = "0.1.0"\nedition = "2024"\n[dependencies]\n' > all/Cargo.toml
touch android/src/lib.rs all/src/lib.rs
{ (cd android && $P/bin/cargo fetch $T) && cd all && $P/bin/cargo add jni serde --features serde/derive && \
  $P/bin/cargo add serde_json anyhow thiserror regex rand clap chrono log android_logger itertools && \
  $P/bin/cargo add clap --features derive && $P/bin/cargo fetch $T; } >&2 || exit 1
cd $W; tar -cf - home/registry/index/*/config.json home/registry/index/*/.cache home/registry/cache android/Cargo.lock all/Cargo.lock
rm -r $W
S
"${ADB[@]}" push -q build/starter-crates-device.sh /data/local/tmp/starter-crates.sh
"${ADB[@]}" exec-out "run-as $APP env APP=$APP sh /data/local/tmp/starter-crates.sh 2>/data/local/tmp/starter-crates.log" > build/starter-crates.tar || true
"${ADB[@]}" shell "cat /data/local/tmp/starter-crates.log; rm /data/local/tmp/starter-crates.log /data/local/tmp/starter-crates.sh" >&2
rm -rf build/starter-crates; mkdir -p build/starter-crates
tar -xf build/starter-crates.tar -C build/starter-crates
find build/starter-crates/home -exec env TZ=UTC touch -t 202601010000 {} +
rm -f "build/starter-crates-$RUST.zip"
(cd build/starter-crates/home && find . -type f | LC_ALL=C sort | TZ=UTC zip -q -X -9 "../../starter-crates-$RUST.zip" -@)
shasum -a 256 "build/starter-crates-$RUST.zip"
cat build/starter-crates/android/Cargo.lock
