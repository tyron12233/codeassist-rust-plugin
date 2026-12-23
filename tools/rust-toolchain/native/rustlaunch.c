// The compiler and linker commands cargo is given. One program, packaged under several names:
//
//   librustc_launch.so   runs librustc.so with the plugin's sysroot. RUSTFLAGS cannot carry the sysroot: cargo leaves
//                        it out of build scripts and proc macros when a --target is set, and it hides the project's own.
//   librustdoc_launch.so does the same for librustdoc.so, which cargo test runs for documentation tests.
//   liblinker_launch.so  runs lld. For Android it adds the start files and libraries a C compiler driver would add;
//                        for other flavors (wasm) it adds nothing.
//   libcargo_clippy_launch.so  is `cargo clippy`. The stock one looks for clippy-driver beside its own file, where Android
//                        allows only lib*.so names.
//   libcc_launch.so, libcxx_launch.so, libar_launch.so  are the C compiler, the C++ one and ar, for crates that build C.
//                        They run the NDK plugin's: RUST_PLUGIN_CLANG is its program and RUST_PLUGIN_NDK its headers.
//
// RUST_PLUGIN_SYSROOT is the unpacked sysroot. RUST_PLUGIN_API is the Android API level to link against.

#include <errno.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define DEFAULT_API "26"
#define BOOTSTRAP_MARK "RUST_PLUGIN_BOOTSTRAP"

static char *join(const char *a, const char *b, const char *c) {
    size_t n = strlen(a) + strlen(b) + strlen(c) + 1;
    char *s = malloc(n);
    snprintf(s, n, "%s%s%s", a, b, c);
    return s;
}

static int is(const char *a, const char *b) { return !strcmp(a, b); }

static const char *triple_of(int argc, char **argv) {
    for (int i = 1; i < argc; i++) {
        if (strstr(argv[i], "/rustlib/x86_64-linux-android/")) return "x86_64-linux-android";
        if (strstr(argv[i], "/rustlib/aarch64-linux-android/")) return "aarch64-linux-android";
    }
#if defined(__x86_64__)
    return "x86_64-linux-android";
#else
    return "aarch64-linux-android";
#endif
}

// Whether rustdoc is compiling its own program around a group of tests, which does use unstable features.
static int builds_test_runner(int argc, char **argv) {
    for (int i = 1; i < argc; i++) if (!strncmp(argv[i], "--extern=doctest_bundle_", 24)) return 1;
    return 0;
}

// Adds the arguments in the file at `path`, one a line, without the unstable switch rustdoc hands on to the compiler.
// Returns `out`, moved to where they fit with `spare` more.
static char **append_file(char **out, int *k, int spare, const char *path) {
    FILE *file = fopen(path, "r");
    if (!file) { out[(*k)++] = join("@", path, ""); return out; }
    char *line = NULL;
    size_t size = 0;
    ssize_t n;
    int room = 0;
    while ((n = getline(&line, &size, file)) >= 0) {
        if (n > 0 && line[n - 1] == '\n') line[n - 1] = 0;
        if (is(line, "-Zunstable-options")) continue;
        if (room == 0) {
            room = 64;
            out = realloc(out, (*k + room + spare + 24) * sizeof(char *));
        }
        out[(*k)++] = strdup(line);
        room--;
    }
    free(line);
    fclose(file);
    return out;
}

static int c_tool(int argc, char **argv, const char *name) {
    const char *driver = getenv("RUST_PLUGIN_CLANG"), *ndk = getenv("RUST_PLUGIN_NDK");
    if (!driver || !ndk) {
        fprintf(stderr, "error: this crate compiles C or C++, which needs the NDK plugin. Install it from Get plugins, then build again.\n");
        return 1;
    }
    // Its LLVM is not the one Rust uses.
    char *dir = strdup(driver);
    *strrchr(dir, '/') = 0;
    setenv("LD_LIBRARY_PATH", dir, 1);
    char **out = calloc(argc + 12, sizeof(char *));
    int k = 0;
    out[k++] = (char *)driver;
    if (strstr(name, "libar_")) {
        out[k++] = "ar";
        for (int i = 1; i < argc; i++) out[k++] = argv[i];
    } else {
        const char *triple = triple_of(0, argv);
        out[k++] = "clang";
        if (strstr(name, "cxx")) out[k++] = "--driver-mode=g++";
        int at = k++;
        out[k++] = "-resource-dir"; out[k++] = join(ndk, "/lib-clang/18", "");
        out[k++] = "--sysroot"; out[k++] = join(ndk, "/sysroot", "");
        for (int i = 1; i < argc; i++) {
            // Named without an API level, which clang would take for the oldest there is.
            if (!strncmp(argv[i], "--target=", 9)) triple = strstr(argv[i], "x86_64") ? "x86_64-linux-android" : "aarch64-linux-android";
            else out[k++] = argv[i];
        }
        out[at] = join("--target=", triple, DEFAULT_API);
    }
    execv(driver, out);
    fprintf(stderr, "%s: %s: %s\n", name, driver, strerror(errno));
    return 127;
}

// `cargo clippy [options] [-- lint options]`: cargo check, or cargo fix, with clippy-driver around the compiler.
static int clippy(int argc, char **argv, const char *root) {
    const char *cargo = getenv("CARGO");
    char **out = calloc(argc + 3, sizeof(char *));
    char *lints = "";
    int k = 0, fix = 0, no_deps = 0, i = argc > 1 && is(argv[1], "clippy") ? 2 : 1;
    out[k++] = "cargo";
    out[k++] = "check";
    for (; i < argc && !is(argv[i], "--"); i++) {
        if (is(argv[i], "--fix")) fix = 1;
        else if (is(argv[i], "--no-deps")) no_deps = 1;
        else out[k++] = argv[i];
    }
    for (i++; i < argc; i++) {
        no_deps |= is(argv[i], "--no-deps");
        if (!is(argv[i], "--no-deps")) lints = join(lints, argv[i], "__CLIPPY_HACKERY__");
    }
    if (fix) out[1] = "fix";
    if (fix || no_deps) lints = join(lints, "--no-deps", "__CLIPPY_HACKERY__");
    setenv("RUSTC_WORKSPACE_WRAPPER", join(root, "/bin/clippy-driver", ""), 1);
    setenv("CLIPPY_ARGS", lints, 1);
    setenv("SYSROOT", root, 1);
    execv(cargo ? cargo : join(root, "/bin/cargo", ""), out);
    fprintf(stderr, "cargo-clippy: cargo: %s\n", strerror(errno));
    return 127;
}

int main(int argc, char **argv) {
    char self[PATH_MAX];
    ssize_t n = readlink("/proc/self/exe", self, sizeof(self) - 1);
    if (n < 0) { perror("rustlaunch"); return 127; }
    self[n] = 0;
    char *name = strrchr(self, '/');
    *name++ = 0;
    if (strstr(name, "libcc_") || strstr(name, "libcxx_") || strstr(name, "libar_")) return c_tool(argc, argv, name);
    const char *root = getenv("RUST_PLUGIN_SYSROOT");
    if (!root) { fprintf(stderr, "%s: RUST_PLUGIN_SYSROOT is not set\n", name); return 127; }

    if (strstr(name, "clippy")) return clippy(argc, argv, root);

    char **out = calloc(argc + 24, sizeof(char *));
    int k = 0;
    char *program;
    if (strstr(name, "rustc") || strstr(name, "rustdoc")) {
        int doc = strstr(name, "rustdoc") != NULL;
        program = join(self, "/", doc ? "librustdoc.so" : "librustc.so");
        out[k++] = doc ? "rustdoc" : "rustc";
        int has = 0, test = 0, from_rustdoc = 0;
        for (int i = 1; i < argc; i++) {
            has |= !strncmp(argv[i], "--sysroot", 9);
            test |= is(argv[i], "--test");
        }
        if (doc && test) {
            // rustdoc looks for rustc beside its own library, whatever the sysroot, and stops when it is not there.
            // Naming it takes an unstable option, which the compiler it starts must not see as allowed.
            out[k++] = "-Zunstable-options";
            out[k++] = "--test-builder";
            out[k++] = join(root, "/bin/rustc", "");
            if (!getenv("RUSTC_BOOTSTRAP")) {
                setenv("RUSTC_BOOTSTRAP", "1", 1);
                setenv(BOOTSTRAP_MARK, "1", 1);
            }
        } else if (!doc && getenv(BOOTSTRAP_MARK) && !builds_test_runner(argc, argv)) {
            from_rustdoc = 1;
            unsetenv("RUSTC_BOOTSTRAP");
            unsetenv(BOOTSTRAP_MARK);
        }
        if (!has) { out[k++] = "--sysroot"; out[k++] = (char *)root; }
        for (int i = 1; i < argc; i++) {
            if (from_rustdoc && argv[i][0] == '@') { out = append_file(out, &k, argc, argv[i] + 1); continue; }
            out[k++] = argv[i];
        }
    } else {
        program = join(self, "/", "liblld.so");
        out[k++] = "lld";
        int first = 1;
        const char *flavor = "gnu";
        if (argc > 2 && is(argv[1], "-flavor")) { flavor = argv[2]; first = 3; }
        out[k++] = "-flavor";
        out[k++] = (char *)flavor;
        if (is(flavor, "gnu") || is(flavor, "ld.lld")) {
            int shared = 0, is_static = 0, relocatable = 0;
            for (int i = first; i < argc; i++) {
                shared |= is(argv[i], "-shared");
                is_static |= is(argv[i], "-static");
                relocatable |= is(argv[i], "-r");
            }
            const char *api = getenv("RUST_PLUGIN_API");
            char *base = join(root, "/android/", triple_of(argc, argv));
            char *stubs = join(base, "/", api && *api ? api : DEFAULT_API);
            if (!relocatable) {
                if (!shared && !is_static) { out[k++] = "-dynamic-linker"; out[k++] = "/system/bin/linker64"; }
                out[k++] = "-z"; out[k++] = "max-page-size=16384";
                out[k++] = join(stubs, shared ? "/crtbegin_so.o" : is_static ? "/crtbegin_static.o" : "/crtbegin_dynamic.o", "");
                out[k++] = join("-L", stubs, "");
                out[k++] = join("-L", base, "");
                const char *ndk = getenv("RUST_PLUGIN_NDK");
                if (ndk) out[k++] = join(join("-L", ndk, "/sysroot/usr/lib/"), triple_of(argc, argv), "");
            }
            for (int i = first; i < argc; i++) out[k++] = argv[i];
            if (!relocatable) {
                out[k++] = "-lc"; out[k++] = "-ldl"; out[k++] = "-lm";
                out[k++] = join(base, "/libunwind.a", "");
                out[k++] = join(base, "/libclang_rt.builtins.a", "");
                out[k++] = join(stubs, shared ? "/crtend_so.o" : "/crtend_android.o", "");
            }
        } else {
            for (int i = first; i < argc; i++) out[k++] = argv[i];
        }
    }
    out[k] = NULL;
    execv(program, out);
    fprintf(stderr, "%s: %s: %s\n", name, program, strerror(errno));
    return 127;
}
