#!/usr/bin/env bash
# Stages the toolchain that runs on the device under build/out, from the pinned packages:
#
#   <abi>/jniLibs/<abi>/       what is run: rustc, cargo, rust-analyzer, lld, the launchers, and their libraries
#   <abi>/assets/rust-sysroot.zip   what is read: the standard library, its sources, Android start files, certificates
#   std/rust-std-<version>-<target>.zip   with STD=1: the standard libraries the plugin downloads from the toolchain
#                              prerelease when a project asks for that target (RustStd.kt has their checksums)
#
# Packages missing from build/debs are downloaded from this repository's toolchain prerelease and checked against
# SHA256SUMS here. Needs: curl, tar, zip, python3 and an Android NDK (ANDROID_NDK_HOME, or the newest installed).
# ABIS="arm64-v8a" stages one ABI only.
set -euo pipefail
cd "$(dirname "$0")"

RUST=1.100.1
MIN_SDK=26
ABIS="${ABIS:-arm64-v8a x86_64}"
RELEASE="https://github.com/tyron12233/codeassist-rust-plugin/releases/download/rust-toolchain-$RUST"
PACKAGES=(rust_ rust-analyzer_ rust-src_ lld_ libllvm_ openssl_ zlib_ zstd_ libxml2_ libffi_ libcxx_ libandroid-execinfo_
  libiconv_ ca-certificates_)
# Android packages only lib*.so files, so versioned names are renamed, in the files and in what refers to them.
RENAMES=(libssl.so.4=libssl4.so libcrypto.so.4=libcrypto4.so libz.so.1=libz1.so libzstd.so.1=libzstd1.so
  libxml2.so.16=libxml216.so)

sha256() { if command -v sha256sum >/dev/null; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1; }
if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
  ANDROID_NDK_HOME="$(ls -d "${ANDROID_HOME:-$HOME/Library/Android/sdk}"/ndk/* | sort -V | tail -1)"
fi
LLVM="$(ls -d "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/* | head -1)"

# What an Android program or library for architecture $1 is linked with, into $2.
link_files() {
  mkdir -p "$2/$MIN_SDK"
  # Every library Android offers an app. libc++.so is left out: it only points at a runtime that is not here.
  cp "$LLVM/sysroot/usr/lib/$1-linux-android/$MIN_SDK"/{crt*.o,lib*.so} "$2/$MIN_SDK/"
  rm "$2/$MIN_SDK/libc++.so"
  cp "$(find "$LLVM/lib/clang" -path "*linux/$1/libunwind.a" | head -1)" "$2/"
  cp "$(find "$LLVM/lib/clang" -name "libclang_rt.builtins-$1-android.a" | head -1)" "$2/libclang_rt.builtins.a"
}

# Downloads $1 to build/debs unless it is there, and checks that its checksum is $2.
fetch() {
  [[ -f "build/debs/$1" ]] || { curl -fsSL -o "build/debs/$1.$$.part" "$RELEASE/$1" && mv "build/debs/$1.$$.part" "build/debs/$1"; }
  [[ "$(sha256 "build/debs/$1")" == "$2" ]] || { echo "checksum mismatch: $1" >&2; return 1; }
}

# The files under $1 as the zip $2, the same bytes every time. $3 is the compression.
pack() {
  rm -f "$2"
  (cd "$1" && find . -exec env TZ=UTC touch -t 202601010000 {} + && find . -type f | LC_ALL=C sort | TZ=UTC zip -q -X "$3" "$2" -@)
}

stage() {
  local abi=$1 arch triple stds
  case "$abi" in
    arm64-v8a) arch=aarch64 triple=aarch64-linux-android ;;
    x86_64) arch=x86_64 triple=x86_64-linux-android ;;
    *) echo "no Rust for $abi" >&2; return 1 ;;
  esac
  # Its own standard library, or everyone's.
  stds=("rust-std-${triple//_/-}_")
  [[ -z "${STD:-}" ]] || stds=(rust-std-aarch64-linux-android_ rust-std-x86-64-linux-android_ rust-std-wasm32-unknown-unknown_)
  local debs=build/debs src=build/src/$abi out=build/out/$abi
  mkdir -p "$debs"; rm -rf "build/src/$abi" "build/out/$abi" "build/root/$abi"
  local prefix="$src/data/data/com.termux/files/usr" package name sum file
  mkdir -p "$src"
  for package in "${PACKAGES[@]}" "${stds[@]}"; do
    # A package is for this architecture or for all of them.
    read -r sum name < <(awk -v p="$package" -v a="_$arch.deb" 'index($2, p) == 1 && (index($2, a) || index($2, "_all.deb"))' SHA256SUMS)
    [[ -n "$name" ]] || { echo "$package is not in SHA256SUMS" >&2; return 1; }
    file="$debs/$name"
    fetch "$name" "$sum"
    # A .deb is an ar archive; bsdtar reads one, GNU tar does not.
    if tar --version | grep -q bsdtar; then tar -xOf "$file" 'data.tar.*'; else ar p "$file" data.tar.xz; fi | tar -xJ -C "$src"
  done

  local libs=$out/jniLibs/$abi
  mkdir -p "$libs" "$out/assets"
  for name in rustc rustdoc cargo rustfmt cargo-fmt clippy-driver rust-analyzer lld; do cp "$prefix/bin/$name" "$libs/lib${name//-/_}.so"; done
  cp "$prefix/libexec/rust-analyzer-proc-macro-srv" "$libs/libproc_macro_srv.so"
  cp "$prefix/lib/rustlib/$triple/lib"/librustc_driver-*.so "$libs/"
  for name in libLLVM libc++_shared libandroid-execinfo libffi libiconv; do cp -L "$prefix/lib/$name.so" "$libs/"; done
  for name in "${RENAMES[@]}"; do cp -L "$prefix/lib/${name%%.so*}.so" "$libs/${name#*=}"; done
  chmod 755 "$libs"/*
  for file in "$libs"/*.so; do python3 -I rename_needed.py "$file" "${RENAMES[@]}" >/dev/null; done

  local cc=("$LLVM/bin/$triple$MIN_SDK-clang" -O2 -Wall -Wextra -Wl,-z,max-page-size=16384 -s)
  "${cc[@]}" -shared -fPIC -o "$libs/librustexec.so" native/rustexec.c
  "${cc[@]}" -o "$libs/librustc_launch.so" native/rustlaunch.c
  for name in rustdoc linker cargo_clippy cc cxx ar; do cp "$libs/librustc_launch.so" "$libs/lib${name}_launch.so"; done

  local root=build/root/$abi
  mkdir -p "$root/lib/rustlib/src/rust"
  local target std
  mkdir -p build/out/std
  for target in "$triple" ${STD:+aarch64-linux-android x86_64-linux-android wasm32-unknown-unknown}; do
    # An .rlib has only a stub of the metadata; the compiler reads the rest from the .rmeta beside it.
    if [[ $target == "$triple" ]]; then std="$root/lib/rustlib/$target"; else std="build/root/std-$abi/$target"; fi
    rm -rf "build/root/std-$abi"
    mkdir -p "$std/lib"
    cp "$prefix/lib/rustlib/$target/lib"/*.{rlib,rmeta} "$std/lib/"
    # Android's are built once for each machine the compiler runs on, WebAssembly's once for all.
    name="rust-std-$RUST-$target"
    [[ $target == wasm32-* ]] || name="$name-on-$abi"
    [[ $target == "$triple" || -z "${STD:-}" ]] || pack "build/root/std-$abi" "$PWD/build/out/std/$name.zip" -9
  done
  rm -rf "build/root/std-$abi"
  cp -R "$prefix/lib/rustlib/src/rust/library" "$root/lib/rustlib/src/rust/"
  # What rust-analyzer never reads: tests, benchmarks, documentation and the tables SIMD code is generated from.
  find "$root/lib/rustlib/src" -type d \( -name tests -o -name benches -o -name intrinsics_data -o -name crates -path '*/stdarch/*' \) -prune -print0 |
    while IFS= read -r -d '' dir; do
      if [[ "$dir" == */stdarch/crates ]]; then find "$dir" -mindepth 1 -maxdepth 1 ! -name core_arch -exec rm -r {} +; else rm -r "$dir"; fi
    done
  for target in aarch64 x86_64; do link_files "$target" "$root/android/$target-linux-android"; done
  cp "$prefix/etc/tls/cert.pem" "$root/"
  name="starter-crates-$RUST.zip"
  fetch "$name" "$(awk -v n="$name" '$2 == n { print $1 }' SHA256SUMS)"
  unzip -q "build/debs/$name" -d "$root/starter-crates"
  # A package has its licence in share/doc, or only a link to a text that is in none of them; those are in licenses/.
  mkdir -p "$root/licenses"
  for package in rust rust-analyzer libllvm zlib libxml2 libffi libandroid-execinfo; do
    cp -R "$prefix/share/doc/$package" "$root/licenses/"
    [[ -z "$(find "$root/licenses/$package" -type l ! -exec test -e {} \; -print)" ]] || { echo "$package: a licence is missing" >&2; return 1; }
  done
  for name in libiconv=LGPL-2.1 openssl=Apache-2.0 ca-certificates=MPL-2.0 zstd=zstd libc++=llvm lld=llvm; do
    mkdir -p "$root/licenses/${name%%=*}"
    cp "licenses/${name#*=}.txt" "$root/licenses/${name%%=*}/LICENSE.txt"
  done
  mkdir -p "$root/licenses/android-ndk"
  cp "$LLVM/NOTICE" "$root/licenses/android-ndk/NOTICE"
  cp "$LLVM/sysroot/NOTICE" "$root/licenses/android-ndk/NOTICE-sysroot"
  pack "$root" "$PWD/$out/assets/rust-sysroot.zip" -0
  rm -r "build/src/$abi" "build/root/$abi"
  echo "$abi: $(du -sh "$out/jniLibs" | cut -f1) of programs, $(du -h "$out/assets/rust-sysroot.zip" | cut -f1) sysroot"
}

for abi in $ABIS; do stage "$abi"; done
