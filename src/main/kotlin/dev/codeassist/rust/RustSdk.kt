package dev.codeassist.rust

import dev.ide.platform.log.Logger
import dev.ide.platform.notify.UserMessages
import dev.ide.plugin.PluginRegistration
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * The Rust toolchain this plugin carries (tools/rust-toolchain).
 *
 * What is run is in the plugin's native library directory, the one place Android lets an app run a file from. What is
 * read, the standard library and its sources, is unpacked on first use into the plugin's internal storage. Links in
 * `<sysroot>/bin` give the programs their real names: rustc picks its linker mode, and clippy its wrapper mode, from
 * the name they are started by.
 *
 * The IDE's process and `:build`'s both prepare it; a file lock makes one wait for the other.
 */
class RustSdk(private val reg: PluginRegistration, private val log: Logger, private val messages: UserMessages?) {

    private val home: Path by lazy { reg.privateDataDir }
    val sysroot: Path get() = home.resolve("sysroot")
    val cargo: Path get() = tool("cargo")
    val rustAnalyzer: Path get() = tool("rust-analyzer")
    private fun tool(name: String): Path = sysroot.resolve("bin").resolve(name)

    /** The ABI this build of the plugin runs on. */
    val hostAbi: RustAbi by lazy {
        val dir = reg.nativeLibrary("rustc_launch")?.parent?.fileName?.toString()
        if (dir == "x86_64") RustAbi.X86_64 else RustAbi.ARM64
    }

    internal val std by lazy { RustStd(home.resolve("std"), sysroot, hostAbi, messages) }

    private val ndk by lazy { NdkClang(home.resolve("ndk"), log) }

    /** The C++ runtime a library linked against it needs beside it. Null without the NDK plugin. */
    fun cxxRuntime(abi: RustAbi): Path? = ndk.find()?.cxxRuntime(abi)?.takeIf { Files.isRegularFile(it) }

    @Volatile
    private var preparedFor: Path? = null

    /** Makes the toolchain usable. Returns what is wrong, or null when it is ready. Cheap after the first call. */
    @Synchronized
    fun prepare(): String? {
        val native = reg.nativeLibrary("rustc_launch")?.takeIf { Files.isRegularFile(it) }?.parent ?: return NO_SDK
        // The native library directory moves with every update of the plugin.
        if (preparedFor == native) return null
        return try {
            Files.createDirectories(home)
            RandomAccessFile(home.resolve(".lock").toFile(), "rw").use { file ->
                file.channel.lock().use {
                    unpackIfNeeded()
                    for ((name, library) in LINKS) link(sysroot.resolve(name), native.resolve(library))
                }
            }
            for (dir in listOf("home", "tmp", "cargo", "target")) Files.createDirectories(home.resolve(dir))
            addStarterCrates()
            std.link()
            sweep()
            preparedFor = native
            null
        } catch (e: Exception) {
            log.warn("could not prepare the Rust toolchain", e)
            "The Rust toolchain could not be prepared: ${e.message}"
        }
    }

    /**
     * The environment cargo, rust-analyzer and the programs they start need, for the Cargo project at [root]. Build
     * output goes to internal storage: a proc macro is a library rustc loads, which shared storage does not allow.
     */
    fun environment(root: Path): Map<String, String> {
        val native = checkNotNull(preparedFor) { "prepare() has not succeeded" }
        val bin = sysroot.resolve("bin")
        return buildMap {
            put("HOME", "${home.resolve("home")}")
            put("TMPDIR", "${home.resolve("tmp")}")
            put("CARGO_HOME", "${home.resolve("cargo")}")
            put("CARGO_TARGET_DIR", "${targetDir(root).also { own(it, root) }}")
            put("RUST_PLUGIN_SYSROOT", "$sysroot")
            put("CARGO", "$cargo")
            put("RUSTC", "${bin.resolve("rustc")}")
            put("RUSTDOC", "${bin.resolve("rustdoc")}")
            put("RUSTFMT", "${bin.resolve("rustfmt")}")
            for (target in listOf("AARCH64", "X86_64")) put("CARGO_TARGET_${target}_LINUX_ANDROID_LINKER", "${bin.resolve("ld.lld")}")
            put("CARGO_TARGET_WASM32_UNKNOWN_UNKNOWN_LINKER", "${bin.resolve("rust-lld")}")
            // What the cc crate starts, by target. The launchers explain what is missing without the NDK plugin.
            for (abi in RustAbi.entries) {
                val target = abi.triple.replace('-', '_')
                put("CC_$target", "${bin.resolve("clang")}")
                put("CXX_$target", "${bin.resolve("clang++")}")
                put("AR_$target", "${bin.resolve("ar")}")
            }
            ndk.find()?.let {
                put("RUST_PLUGIN_CLANG", "${it.driver}")
                put("RUST_PLUGIN_NDK", "${it.files}")
            }
            put("LD_LIBRARY_PATH", "$native")
            put("LD_PRELOAD", "${native.resolve("librustexec.so")}")
            put("PATH", "$bin:${System.getenv("PATH") ?: "/system/bin"}")
            put("SSL_CERT_FILE", "${sysroot.resolve("cert.pem")}")
            put("CARGO_HTTP_CAINFO", "${sysroot.resolve("cert.pem")}")
            // The console shows text; it does not draw escape codes.
            put("TERM", "dumb")
            put("CARGO_TERM_COLOR", "never")
        }
    }

    fun process(root: Path, command: List<String>): ProcessBuilder =
        ProcessBuilder(command).directory(root.toFile()).apply { environment().putAll(environment(root)) }

    /** Deletes what was built for the project at [root], and unless [all], not what the editor's checks keep. */
    fun clean(root: Path, all: Boolean) {
        val kept = if (all) emptySet() else setOf(OWNER, "rust-analyzer")
        targetDir(root).toFile().listFiles().orEmpty().filter { it.name !in kept }.forEach { it.deleteRecursively() }
    }

    /** Notes whose build output [dir] is, for [sweep]. */
    internal fun own(dir: Path, root: Path) {
        val note = dir.resolve(OWNER)
        if (Files.exists(note)) return
        Files.createDirectories(dir)
        Files.write(note, "${root.toAbsolutePath().normalize()}".toByteArray())
    }

    /** Deletes the build output of projects that are gone. It is out of the user's reach, so nobody else would. */
    internal fun sweep() {
        for (dir in home.resolve("target").toFile().listFiles().orEmpty()) {
            val root = runCatching { String(Files.readAllBytes(dir.toPath().resolve(OWNER))) }.getOrNull() ?: continue
            if (!Files.isDirectory(Paths.get(root))) dir.deleteRecursively()
        }
    }

    internal fun targetDir(root: Path): Path {
        val key = root.toAbsolutePath().normalize().toString()
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).take(6).joinToString("") { "%02x".format(it) }
        return home.resolve("target").resolve("${root.fileName}-$digest")
    }

    /** Moves the crates that came with the plugin to where cargo looks. What cargo has there already is newer. */
    private fun addStarterCrates() {
        val source = sysroot.resolve("starter-crates").toFile()
        for (file in source.walkTopDown().filter { it.isFile }) {
            val target = home.resolve("cargo").resolve(source.toPath().relativize(file.toPath()))
            if (Files.exists(target)) continue
            Files.createDirectories(target.parent)
            Files.move(file.toPath(), target)
        }
        source.deleteRecursively()
    }

    private fun unpackIfNeeded() {
        val stamp = sysroot.resolve(".unpacked")
        if (runCatching { String(Files.readAllBytes(stamp)) }.getOrNull() == STAMP) return
        val stream = javaClass.classLoader?.getResourceAsStream(ASSET) ?: error("$ASSET is not in this build of the plugin")
        val progress = messages?.startProgress("Preparing Rust")
        val started = System.nanoTime()
        try {
            sysroot.toFile().deleteRecursively()
            Files.createDirectories(sysroot)
            var files = 0
            ZipInputStream(stream.buffered(1 shl 16)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val target = sysroot.resolve(entry.name).normalize()
                    require(target.startsWith(sysroot)) { "entry escapes the sysroot: ${entry.name}" }
                    if (entry.isDirectory) continue
                    Files.createDirectories(target.parent)
                    Files.copy(zip, target, StandardCopyOption.REPLACE_EXISTING)
                    if (++files % 200 == 0) progress?.detail = entry.name.substringAfterLast('/')
                }
            }
            // Last, so an interrupted unpack does not read as a complete one.
            Files.write(stamp, STAMP.toByteArray())
            log.info("unpacked $files files in ${(System.nanoTime() - started) / 1_000_000} ms")
        } finally {
            progress?.finish()
        }
    }

    companion object {
        /** The toolchain version staged by tools/rust-toolchain. */
        const val VERSION = "1.100.1"

        /** Changes whenever the packaged sysroot does, so a new one is unpacked afresh. */
        private const val STAMP = "$VERSION-3"
        private const val OWNER = ".project"
        private const val ASSET = "assets/rust-sysroot.zip"
        const val NO_SDK = "This plugin has no Rust for this device. Install the build made for it (arm64-v8a or x86_64)."

        private val LINKS = mapOf(
            "bin/rustc" to "librustc_launch.so",
            "bin/rustdoc" to "librustdoc_launch.so",
            "bin/ld.lld" to "liblinker_launch.so",
            // By this name rustc says which kind of linker it wants, which is how it links WebAssembly.
            "bin/rust-lld" to "liblinker_launch.so",
            "bin/clang" to "libcc_launch.so",
            "bin/clang++" to "libcxx_launch.so",
            "bin/ar" to "libar_launch.so",
            "bin/cargo" to "libcargo.so",
            "bin/rustfmt" to "librustfmt.so",
            "bin/cargo-fmt" to "libcargo_fmt.so",
            "bin/cargo-clippy" to "libcargo_clippy_launch.so",
            "bin/clippy-driver" to "libclippy_driver.so",
            "bin/rust-analyzer" to "librust_analyzer.so",
            "libexec/rust-analyzer-proc-macro-srv" to "libproc_macro_srv.so",
        )
    }
}
