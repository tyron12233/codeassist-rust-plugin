# Rust toolchain for Android

The compiler, cargo, rust-analyzer, lld and the libraries they need are Termux packages. Termux serves only the latest
version of each, so the exact ones used here are kept in the `rust-toolchain-1.100.1` prerelease of this repository,
with their checksums in `SHA256SUMS`.

`native/` holds two small programs of our own:

- `rustexec.c` is preloaded into cargo. Android 10 and later refuse to run files in app storage, where cargo puts the
  build scripts, tests and programs it compiles. It starts them through the system linker instead.
- `rustlaunch.c` starts rustc with the plugin's sysroot, and lld with the start files and libraries an Android program
  needs. rustc chooses its linker mode from the file name, so start it through a link named `ld.lld`.
