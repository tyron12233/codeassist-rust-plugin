package dev.codeassist.rust

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path

class RustWasmTest {
    @Test fun servesItsDirectoryAndNothingElse(@TempDir dir: Path) {
        val web = Files.createDirectories(dir.resolve("web"))
        Files.write(web.resolve("index.html"), "<p>é</p>".toByteArray())
        Files.write(web.resolve("a b.wasm"), byteArrayOf(0, 97, 115, 109))
        Files.write(dir.resolve("secret.txt"), byteArrayOf(1))
        WebServer(web).use { server ->
            fun get(path: String) = URL(server.url + path).openConnection() as HttpURLConnection
            assertEquals("<p>é</p>", String(get("").inputStream.readBytes()))
            val wasm = get("a%20b.wasm?v=1")
            assertEquals("application/wasm", wasm.contentType)
            assertEquals(4, wasm.inputStream.readBytes().size)
            assertEquals(404, get("missing").responseCode)
            assertNull(server.find("/../secret.txt"))
            assertNull(server.find("/%2e%2e/secret.txt"))
        }
    }

    @Test fun everyOtherTargetHasAnArchive() {
        assertNull(RustStd.archive("aarch64-linux-android", RustAbi.ARM64))
        for (host in RustAbi.entries) for (target in RustAbi.entries.map { it.triple } + RustStd.WASM) {
            if (target != host.triple) assertEquals(64, RustStd.archive(target, host)!!.sha256.length)
        }
        assertNull(RustStd.archive("riscv64gc-unknown-linux-gnu", RustAbi.ARM64))
    }

    @Test fun knowsALibraryAPageCanLoad() {
        assertTrue(CargoToml.parse(RustWasmTemplate.manifest("x")).isCdylib)
        assertFalse(CargoToml.parse(RustConsoleTemplate.manifest("x")).isCdylib)
    }
}
