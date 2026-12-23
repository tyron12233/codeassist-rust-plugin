// librustexec.so, preloaded into cargo and what it starts.
//
// Android 10+ refuses to exec a file in app storage, which is where cargo puts the build scripts, tests and programs
// it compiles. This replaces the exec and spawn calls: a position-independent ELF in app storage is started as
// `/system/bin/linker64 <file> <args>`, a `#!` script through its interpreter, and everything else is left alone.

#define _GNU_SOURCE
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <spawn.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define LINKER "/system/bin/linker64"
#define EXTRA 4

extern char **environ;

typedef int (*execve_fn)(const char *, char *const[], char *const[]);
typedef int (*spawn_fn)(pid_t *, const char *, const posix_spawn_file_actions_t *, const posix_spawnattr_t *,
                        char *const[], char *const[]);

static execve_fn real_execve;
static spawn_fn real_spawn;

// Looked up at load: exec runs in a forked child, where dlsym is not safe to call.
__attribute__((constructor)) static void init(void) {
    real_execve = (execve_fn)dlsym(RTLD_NEXT, "execve");
    real_spawn = (spawn_fn)dlsym(RTLD_NEXT, "posix_spawn");
}

static int in_app_storage(const char *path) {
    return !strncmp(path, "/data/data/", 11) || !strncmp(path, "/data/user/", 11) || !strncmp(path, "/data/user_de/", 14);
}

struct plan {
    char target[PATH_MAX];
    char head[256];
    const char *file;
    char **argv;
};

static size_t count(char *const argv[]) {
    size_t n = 0;
    while (argv && argv[n]) n++;
    return n;
}

// Fills `p` with what to run in place of `path`. `slots` has room for the arguments plus EXTRA and a NULL.
static void make_plan(struct plan *p, const char *path, char *const argv[], char **slots) {
    p->file = path;
    p->argv = (char **)argv;
    if (!realpath(path, p->target) || !in_app_storage(p->target)) return;
    int fd = open(p->target, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return;
    ssize_t got = read(fd, p->head, sizeof(p->head) - 1);
    close(fd);
    if (got < 4) return;
    p->head[got] = 0;

    size_t k = 0;
    if (!memcmp(p->head, ELFMAG, SELFMAG)) {
        if (got < (ssize_t)sizeof(Elf64_Ehdr) || ((Elf64_Ehdr *)p->head)->e_type != ET_DYN) return;
        slots[k++] = LINKER;
    } else if (p->head[0] == '#' && p->head[1] == '!') {
        char *s = p->head + 2;
        s[strcspn(s, "\n")] = 0;
        s += strspn(s, " \t");
        char *arg = s + strcspn(s, " \t");
        if (*arg) *arg++ = 0;
        arg += strspn(arg, " \t");
        const char *base = strrchr(s, '/');
        base = base ? base + 1 : s;
        if (!strcmp(base, "env")) { base = arg; arg = ""; }
        slots[k++] = !strcmp(base, "sh") || !strcmp(base, "bash") ? "/system/bin/sh" : s;
        if (*arg) slots[k++] = arg;
    } else {
        return;
    }
    p->file = slots[0];
    slots[k++] = p->target;
    for (size_t i = 1; argv && argv[0] && argv[i]; i++) slots[k++] = argv[i];
    slots[k] = NULL;
    p->argv = slots;
}

int execve(const char *path, char *const argv[], char *const envp[]) {
    struct plan p;
    char *slots[count(argv) + EXTRA + 1];
    make_plan(&p, path, argv, slots);
    return real_execve(p.file, p.argv, envp);
}

// Finds `file` on PATH. Returns 0 and leaves errno set when there is none.
static int search(const char *file, char *const envp[], char *out) {
    if (strchr(file, '/')) return strlcpy(out, file, PATH_MAX) < PATH_MAX;
    const char *path = NULL;
    for (char *const *e = envp; e && *e; e++) if (!strncmp(*e, "PATH=", 5)) path = *e + 5;
    if (!path) path = "/system/bin";
    int denied = 0;
    while (1) {
        size_t n = strcspn(path, ":");
        if (n + strlen(file) + 2 < PATH_MAX) {
            memcpy(out, path, n);
            strcpy(out + n, n ? "/" : "./");
            strcat(out, file);
            if (!access(out, X_OK)) return 1;
            denied |= errno == EACCES;
        }
        if (!path[n]) break;
        path += n + 1;
    }
    errno = denied ? EACCES : ENOENT;
    return 0;
}

int execvpe(const char *file, char *const argv[], char *const envp[]) {
    char found[PATH_MAX];
    return search(file, envp, found) ? execve(found, argv, envp) : -1;
}

int execv(const char *path, char *const argv[]) { return execve(path, argv, environ); }
int execvp(const char *file, char *const argv[]) { return execvpe(file, argv, environ); }

int posix_spawn(pid_t *pid, const char *path, const posix_spawn_file_actions_t *actions, const posix_spawnattr_t *attr,
                char *const argv[], char *const envp[]) {
    struct plan p;
    char *slots[count(argv) + EXTRA + 1];
    make_plan(&p, path, argv, slots);
    return real_spawn(pid, p.file, actions, attr, p.argv, envp);
}

int posix_spawnp(pid_t *pid, const char *file, const posix_spawn_file_actions_t *actions, const posix_spawnattr_t *attr,
                 char *const argv[], char *const envp[]) {
    char found[PATH_MAX];
    return search(file, environ, found) ? posix_spawn(pid, found, actions, attr, argv, envp) : errno;
}
