# CodeAssist Rust plugin

Rust for [CodeAssist](https://github.com/tyron12233/CodeAssist), shipped as its own Android app. rustc, cargo and
rust-analyzer 1.100.1 run on the device; nothing is compiled anywhere else.

- **Cargo projects.** Create one, or import a crate or a workspace. Run its programs with input and output in the
  console, build, clean, and run its tests from the Tests tab or the editor's gutter, documentation tests included.
- **The editor.** Completion, parameter and type hints, documentation, navigation, rename, formatting with rustfmt, and
  errors with clippy's advice as you type.
- **Crates.** Search crates.io, and add, update and remove crates without editing `Cargo.toml`. serde, serde_json, anyhow,
  thiserror, regex, rand, clap, chrono, itertools, log, android_logger and jni come with the plugin and work with no
  connection.
- **Rust in Android apps.** The Rust Android App template calls Rust from Kotlin or Java, and builds into the APK.
- **WebAssembly.** The Rust WebAssembly Page template builds a page that runs Rust and shows it in the browser.

It needs CodeAssist 3.51 or later on an arm64-v8a or x86_64 device, and about 700 MB of space. There is no debugger yet.

## Rust in an Android module

A `[rust]` table in the module's `module.toml` builds a crate into the app:

```toml
[rust]
crate = "src/main/rust"             # the crate, from the module's directory
abis = ["arm64-v8a", "x86_64"]      # empty: this device's
profile = "release"                 # a Cargo profile
features = []                       # Cargo features to turn on
```

The crate needs `crate-type = ["cdylib"]` under `[lib]`. Load it with `System.loadLibrary` and the library's name.

The first build for the other ABI, or for WebAssembly, downloads Rust's standard library for it: 39 MB or 31 MB, once.

## Crates with C or C++ code

Those need a C compiler, which this plugin does not carry. Install CodeAssist's C/C++ (NDK) plugin and they build with its
clang.

## Building

```sh
tools/rust-toolchain/stage.sh       # downloads and stages the toolchain
./gradlew assembleArm64Debug        # or assembleX64Debug
```

See [tools/rust-toolchain](tools/rust-toolchain) for where the toolchain comes from.

## License

GPL-3.0, like CodeAssist; see [LICENSE](LICENSE). The Rust toolchain and the libraries it uses keep their own licenses,
which are in the APK.
