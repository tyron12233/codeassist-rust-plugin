// The compiler and linker commands cargo is given. One program, packaged under two names:
//
//   librustc_launch.so   runs librustc.so with the plugin's sysroot. RUSTFLAGS cannot carry the sysroot: cargo leaves
//                        it out of build scripts and proc macros when a --target is set, and it hides the project's own.
//   liblinker_launch.so  runs lld. For Android it adds the start files and libraries a C compiler driver would add;
//                        for other flavors (wasm) it adds nothing.
//
// RUST_PLUGIN_SYSROOT is the unpacked sysroot. RUST_PLUGIN_API is the Android API level to link against.

#include <errno.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define DEFAULT_API "26"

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

int main(int argc, char **argv) {
    char self[PATH_MAX];
    ssize_t n = readlink("/proc/self/exe", self, sizeof(self) - 1);
    if (n < 0) { perror("rustlaunch"); return 127; }
    self[n] = 0;
    char *name = strrchr(self, '/');
    *name++ = 0;
    const char *root = getenv("RUST_PLUGIN_SYSROOT");
    if (!root) { fprintf(stderr, "%s: RUST_PLUGIN_SYSROOT is not set\n", name); return 127; }

    char **out = calloc(argc + 24, sizeof(char *));
    int k = 0;
    char *program;
    if (strstr(name, "rustc")) {
        program = join(self, "/", "librustc.so");
        out[k++] = "rustc";
        int has = 0;
        for (int i = 1; i < argc; i++) has |= !strncmp(argv[i], "--sysroot", 9);
        if (!has) { out[k++] = "--sysroot"; out[k++] = (char *)root; }
        for (int i = 1; i < argc; i++) out[k++] = argv[i];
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
