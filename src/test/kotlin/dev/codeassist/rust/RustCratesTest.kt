package dev.codeassist.rust

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Paths

class RustCratesTest {
    @Test fun readsWhatAPackageDependsOn() {
        fun dep(name: String, req: String, more: String = "") = """{"name":"$name","req":"$req","source":"registry+x","kind":null,"rename":null,"target":null$more}"""
        val metadata = """{"packages":[
            {"id":"me","version":"0.1.0","manifest_path":"/p/Cargo.toml","dependencies":[
              ${dep("serde-json", "^1.0")},
              ${dep("rand", "^0.9").replace("\"rename\":null", "\"rename\":\"dice\"")},
              ${dep("tempfile", "^3").replace("\"kind\":null", "\"kind\":\"dev\"")},
              {"name":"local","req":"*","source":null,"kind":null,"rename":null,"target":"cfg(windows)","path":"/p/local"}]},
            {"id":"sj","version":"1.0.9","manifest_path":"/r/sj/Cargo.toml","dependencies":[]},
            {"id":"r","version":"0.9.2","manifest_path":"/r/r/Cargo.toml","dependencies":[]},
            {"id":"t","version":"3.1.0","manifest_path":"/r/t/Cargo.toml","dependencies":[]}],
          "resolve":{"nodes":[{"id":"me","deps":[{"name":"serde_json","pkg":"sj"},{"name":"dice","pkg":"r"},{"name":"tempfile","pkg":"t"}]}]}}"""
        assertEquals(
            listOf(
                RustCrates.Dependency("dice", "0.9", "0.9.2", null, null),
                RustCrates.Dependency("local", "from /p/local", null, null, "cfg(windows)"),
                RustCrates.Dependency("serde-json", "1.0", "1.0.9", null, null),
                RustCrates.Dependency("tempfile", "3", "3.1.0", "dev", null),
            ),
            RustCrates.dependencies(metadata, Paths.get("/p/Cargo.toml")),
        )
    }

    @Test fun readsSearchResultsAndUpdates() {
        val output = "rand = \"0.10.5\"          # Random number generators\nrand-x = \"1.0.0+b\"\n... and 900 crates more (use --limit N to see more)\nnote: x\n"
        assertEquals(listOf(RustCrates.Found("rand", "0.10.5", "Random number generators"), RustCrates.Found("rand-x", "1.0.0+b", "")), RustCrates.found(output))
        assertEquals("Updating rand v0.9.0 -> v0.9.2", RustCrates.updated("    Updating crates.io index\n    Updating rand v0.9.0 -> v0.9.2\n"))
        assertTrue(RustCrates.updated("     Locking 0 packages").startsWith("Every crate"))
    }

    @Test fun triesWithoutTheNetworkOnlyWhenThatIsWhatFailed() {
        assertTrue(RustCrates.isNetworkProblem("warning: spurious network error (3 tries remaining): [6] Could not resolve hostname"))
        assertFalse(RustCrates.isNetworkProblem("error: the crate `nope` could not be found in registry index."))
    }

    @Test fun theAndroidTemplateComesWithItsVersionsSettled() {
        val lock = RustAppTemplate.lock("my-app")!!
        assertTrue("name = \"my-app\"" in lock)
        assertFalse("app-crate-name" in lock)
        assertTrue("name = \"jni\"" in lock)
    }
}
