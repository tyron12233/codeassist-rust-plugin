package dev.codeassist.rust

import dev.ide.platform.log.Log
import dev.ide.plugin.PluginRegistration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path

class RustSdkTest {
    @TempDir lateinit var dir: Path

    private val sdk by lazy {
        val registration = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(PluginRegistration::class.java)) { _, method, _ ->
            dir.takeIf { method.name == "getPrivateDataDir" }
        }
        RustSdk(registration as PluginRegistration, Log.logger("test"), null)
    }

    private fun built(name: String): Path {
        val project = Files.createDirectories(dir.resolve("projects/$name"))
        val target = sdk.targetDir(project)
        sdk.own(target, project)
        for (kept in listOf("release", "aarch64-linux-android", "rust-analyzer")) Files.createDirectories(target.resolve(kept))
        return project
    }

    private fun left(project: Path) = sdk.targetDir(project).toFile().list().orEmpty().sorted()

    @Test fun cleaningKeepsTheOtherProjectsAndWhatTheEditorUses() {
        val (a, b) = built("a") to built("b")
        sdk.clean(a, all = false)
        assertEquals(listOf(".project", "rust-analyzer"), left(a))
        assertEquals(4, left(b).size)
        sdk.clean(a, all = true)
        assertEquals(emptyList<String>(), left(a))
        assertEquals(4, left(b).size)
    }

    @Test fun onlyProjectsThatAreGoneLoseTheirOutput() {
        val (a, b) = built("a") to built("b")
        val unknown = Files.createDirectories(dir.resolve("target/unknown"))
        Files.delete(a)
        sdk.sweep()
        assertEquals(emptyList<String>(), left(a))
        assertEquals(4, left(b).size)
        assertEquals(true, Files.isDirectory(unknown))
    }
}
