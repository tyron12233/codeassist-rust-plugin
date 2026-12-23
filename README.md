# CodeAssist Rust plugin

Rust for [CodeAssist](https://github.com/tyron12233/CodeAssist), shipped as its own Android app. In development: there is
no release yet.

Version 1.0 is planned to cover Cargo projects with Run and tests, rust-analyzer, clippy and rustfmt, and Rust libraries
inside Android apps, on arm64-v8a and x86_64 devices.

The toolchain comes from pinned Termux packages; see [tools/rust-toolchain](tools/rust-toolchain).

## License

GPL-3.0, like CodeAssist; see [LICENSE](LICENSE). The Rust toolchain and the libraries it uses keep their own licenses.
