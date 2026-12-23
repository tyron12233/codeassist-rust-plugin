package dev.codeassist.rust

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import dev.ide.platform.log.Logger
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * The clang of CodeAssist's NDK plugin, for crates that compile C or C++. Without that plugin such a crate fails with a
 * message that says what to install (see the cc launcher in tools/rust-toolchain/native/rustlaunch.c).
 *
 * Its compiler is run from its own installed package. Its headers are unpacked here again, for Rust's targets only: the
 * copy that plugin makes for itself appears when it is first used, which may be never.
 */
internal class NdkClang(private val dir: Path, private val log: Logger) {
    /** The compiler and its headers. */
    class Ready(val driver: Path, val files: Path) {
        fun cxxRuntime(abi: RustAbi): Path = files.resolve("sysroot/usr/lib/${abi.triple}/$CXX_RUNTIME")
    }

    private var last: Pair<String, Ready>? = null

    /** Null when the NDK plugin is not installed, or not for this device. */
    @Synchronized
    fun find(): Ready? {
        val app = installed() ?: return null
        val driver = Paths.get(app.nativeLibraryDir).resolve("libllvmtools.so")
        if (!Files.isRegularFile(driver)) return null
        // An update installs to a new directory.
        last?.let { (source, ready) -> if (source == app.sourceDir) return ready }
        return try {
            unpack(Paths.get(app.sourceDir))
            Ready(driver, dir).also { last = app.sourceDir to it }
        } catch (e: Exception) {
            log.warn("could not unpack the NDK plugin's headers", e)
            null
        }
    }

    private fun installed(): ApplicationInfo? = try {
        val context = Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as Context?
        context?.packageManager?.getApplicationInfo(PACKAGE, 0)
    } catch (_: PackageManager.NameNotFoundException) {
        null
    } catch (e: ReflectiveOperationException) {
        log.warn("could not look for the NDK plugin", e)
        null
    }

    private fun unpack(apk: Path) {
        val stamp = dir.resolve(".unpacked")
        if (runCatching { String(Files.readAllBytes(stamp)) }.getOrNull() == "$apk") return
        dir.toFile().deleteRecursively()
        Files.createDirectories(dir)
        ZipFile(apk.toFile()).use { plugin ->
            val archive = plugin.getEntry(ARCHIVE) ?: error("$ARCHIVE is not in the NDK plugin")
            ZipInputStream(plugin.getInputStream(archive).buffered(1 shl 16)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory || !wanted(entry.name)) continue
                    val target = dir.resolve(entry.name).normalize()
                    require(target.startsWith(dir)) { "entry escapes its directory: ${entry.name}" }
                    Files.createDirectories(target.parent)
                    Files.copy(zip, target, StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
        Files.write(stamp, "$apk".toByteArray())
    }

    companion object {
        const val CXX_RUNTIME = "libc++_shared.so"
        private const val PACKAGE = "dev.codeassist.ndk"
        private const val ARCHIVE = "assets/toolchain.zip"
        private val LIBRARIES = setOf(CXX_RUNTIME, "libc++_static.a", "libc++abi.a")

        /** The headers, and the C++ runtime for Rust's targets. What else is linked comes with this plugin. */
        internal fun wanted(name: String): Boolean = when {
            name.startsWith("lib-clang/") -> "/include/" in name
            name.startsWith("sysroot/usr/include/") -> true
            else -> RustAbi.entries.any { name.substringBeforeLast('/') == "sysroot/usr/lib/${it.triple}" } && name.substringAfterLast('/') in LIBRARIES
        }
    }
}
