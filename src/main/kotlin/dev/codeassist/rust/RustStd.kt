package dev.codeassist.rust

import dev.ide.platform.notify.UserMessages
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * The standard libraries for targets other than this device's own, downloaded when a project first builds for one. They
 * are kept out of the sysroot, which an update of the plugin unpacks afresh, and linked into it.
 */
internal class RustStd(private val dir: Path, private val sysroot: Path, private val host: RustAbi, private val messages: UserMessages?) {

    fun has(target: String): Boolean = target == host.triple || Files.isDirectory(home(target))

    /** Links what was downloaded before into the sysroot, and drops what is for another version of the compiler. */
    fun link() {
        dir.toFile().listFiles().orEmpty().filter { it.name != RustSdk.VERSION }.forEach { it.deleteRecursively() }
        dir.resolve(RustSdk.VERSION).toFile().listFiles().orEmpty().filter { !it.name.endsWith(PART) }.forEach { link(it.name) }
    }

    /** Makes programs for [target] buildable. Returns what went wrong, or null. */
    suspend fun ensure(target: String, say: (String) -> Unit): String? = withContext(Dispatchers.IO) {
        if (has(target)) return@withContext null
        val archive = archive(target, host) ?: return@withContext "This plugin has no Rust standard library for $target"
        val part = dir.resolve(RustSdk.VERSION).resolve(target + PART)
        val progress = messages?.startProgress("Downloading Rust for $target")
        say("Downloading Rust's standard library for $target (${archive.megabytes} MB), once")
        try {
            part.toFile().deleteRecursively()
            Files.createDirectories(part)
            val zip = part.resolve("std.zip")
            val digest = MessageDigest.getInstance("SHA-256")
            val connection = URL(RELEASE + archive.name).openConnection() as HttpURLConnection
            connection.connectTimeout = 20_000
            connection.readTimeout = 30_000
            try {
                if (connection.responseCode != 200) return@withContext "Rust for $target could not be downloaded: the server answered ${connection.responseCode}"
                val total = connection.contentLengthLong
                connection.inputStream.use { input ->
                    Files.newOutputStream(zip).use { output ->
                        val buffer = ByteArray(1 shl 16)
                        var done = 0L
                        while (true) {
                            ensureActive()
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                            digest.update(buffer, 0, n)
                            done += n
                            if (total > 0) progress?.detail = "${done * 100 / total}%"
                        }
                    }
                }
            } finally {
                connection.disconnect()
            }
            if (digest.digest().joinToString("") { "%02x".format(it) } != archive.sha256) {
                return@withContext "Rust for $target did not arrive intact. Try again."
            }
            val files = part.resolve("files")
            ZipInputStream(Files.newInputStream(zip).buffered(1 shl 16)).use { entries ->
                while (true) {
                    val entry = entries.nextEntry ?: break
                    ensureActive()
                    val file = files.resolve(entry.name).normalize()
                    require(file.startsWith(files)) { "entry escapes its directory: ${entry.name}" }
                    if (entry.isDirectory) continue
                    Files.createDirectories(file.parent)
                    Files.copy(entries, file)
                }
            }
            // Last, so an interrupted download never reads as a complete one. The archive holds one directory, <target>.
            Files.move(files.resolve(target), home(target))
            link(target)
            null
        } catch (e: IOException) {
            "Rust for $target could not be downloaded: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            part.toFile().deleteRecursively()
            progress?.finish()
        }
    }

    private fun home(target: String) = dir.resolve(RustSdk.VERSION).resolve(target)

    private fun link(target: String) = link(sysroot.resolve("lib/rustlib").resolve(target), home(target))

    data class Archive(val name: String, val megabytes: Int, val sha256: String)

    companion object {
        const val WASM = "wasm32-unknown-unknown"
        private const val PART = ".part"
        private const val RELEASE =
            "https://github.com/tyron12233/codeassist-rust-plugin/releases/download/rust-toolchain-${RustSdk.VERSION}/"

        /** What `STD=1 tools/rust-toolchain/stage.sh` makes. */
        internal fun archive(target: String, host: RustAbi): Archive? = when {
            target == WASM ->
                Archive("rust-std-${RustSdk.VERSION}-$WASM.zip", 31, "aaaf462ecb96155856b001c3ef1f0ce1abace941349d593b619df72d584f9278")
            target == RustAbi.X86_64.triple && host == RustAbi.ARM64 ->
                Archive("rust-std-${RustSdk.VERSION}-$target-on-arm64-v8a.zip", 39, "ccc5dc7e6d7d9ff3f05f7f134d57ab05b2590aceb449be6e641bf8d75cac571a")
            target == RustAbi.ARM64.triple && host == RustAbi.X86_64 ->
                Archive("rust-std-${RustSdk.VERSION}-$target-on-x86_64.zip", 39, "2d07ebd4c789606fc511a66da7f530bc461e6091954ffb61860fe80fe630b06f")
            else -> null
        }
    }
}

/** Makes [at] a link to [target]. */
internal fun link(at: Path, target: Path) {
    if (runCatching { Files.readSymbolicLink(at) }.getOrNull() == target) return
    Files.createDirectories(at.parent)
    Files.deleteIfExists(at)
    Files.createSymbolicLink(at, target)
}
