# Rust toolchain for Android

The compiler, cargo, rust-analyzer, lld and the libraries they need are Termux packages. Termux serves only the latest
version of each, so the exact ones used here are kept in the `rust-toolchain-1.100.1` prerelease of this repository,
with their checksums in `SHA256SUMS`.

- `stage.sh` puts what the plugin packages under `build/out`. It downloads what is missing, compiles the programs below
  with an Android NDK, and refuses to finish when a license text is missing. With `STD=1` it also makes the standard
  libraries for other targets that the plugin downloads when a project needs one; those are in the prerelease too.
- `starter-crates.sh` makes the archive of crates that work with no connection.
- `smoke.sh` builds, runs, tests and lints a crate with the packaged toolchain on a device or emulator.

`native/` holds two small programs of our own:

- `rustexec.c` is preloaded into cargo. Android 10 and later refuse to run files in app storage, where cargo puts the
  build scripts, tests and programs it compiles. It starts them through the system linker instead.
- `rustlaunch.c` is packaged under several names and acts by the one it is started with: rustc and rustdoc get the
  plugin's sysroot, lld gets the start files and libraries an Android program needs, `cargo clippy` its driver, and `cc`,
  `c++` and `ar` go to the clang of CodeAssist's C/C++ (NDK) plugin when that is installed. rustc chooses its linker mode
  from the file name, so lld is started through a link named `ld.lld`, or `rust-lld` for WebAssembly.
