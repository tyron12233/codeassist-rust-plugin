package dev.codeassist.rust

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class CargoPackagesTest {
    @TempDir lateinit var root: Path

    private fun write(path: String, text: String = "") {
        val file = root.resolve(path)
        Files.createDirectories(file.parent)
        Files.write(file, text.toByteArray())
    }

    @Test fun readsNamesAndMultiLineArrays() {
        val toml = CargoToml.parse(
            """
            [workspace] # the root
            members = [
              "crates/*", # a comment with "quotes" and ]
              'tool',
            ]
            exclude = ["crates/old"]
            [workspace.package]
            name = "not-this"
            [package]
            description = "has a # in it"
            name = "app"
            """.trimIndent(),
        )
        assertEquals("app", toml.packageName)
        assertEquals(listOf("crates/*", "tool"), toml.members)
        assertEquals(listOf("crates/old"), toml.exclude)
    }

    @Test fun findsProgramsWhereCargoDoes() {
        write("Cargo.toml", "[package]\nname = \"app\"\ndefault-run = \"tool\"\n[[bin]]\nname = \"custom\"\npath = \"src/bin/renamed.rs\"\n")
        write("src/main.rs"); write("src/bin/tool.rs"); write("src/bin/big/main.rs"); write("src/bin/renamed.rs"); write("examples/demo.rs")
        val programs = CargoPackages.programs(root)
        assertEquals(listOf("tool", "app", "big", "custom", "demo"), programs.map { it.name })
        assertEquals(CargoProgram.Kind.EXAMPLE, programs.last().kind)
    }

    @Test fun aLibraryHasNoPrograms() {
        write("Cargo.toml", "[package]\nname = \"lib\"\n"); write("src/lib.rs")
        assertEquals(emptyList<CargoProgram>(), CargoPackages.programs(root))
    }

    @Test fun expandsWorkspaceMembers() {
        write("Cargo.toml", "[workspace]\nmembers = [\"crates/*\", \"tool\", \"../outside\"]\nexclude = [\"crates/old\"]\n")
        for (dir in listOf("crates/a", "crates/b", "crates/old", "tool")) write("$dir/Cargo.toml", "[package]\nname = \"x\"\n")
        write("crates/notes/readme.md")
        assertEquals(listOf("crates/a", "crates/b", "tool"), CargoPackages.packages(root).map { "${root.relativize(it)}" })
    }

    @Test fun aRootPackageIsListedAsItself() {
        write("Cargo.toml", "[package]\nname = \"app\"\n")
        assertEquals(listOf(root), CargoPackages.packages(root))
    }

    @Test fun cargoWorksFromTheWorkspace() {
        write("Cargo.toml", "[workspace]\nmembers = [\"a\"]\n"); write("a/Cargo.toml", "[package]\nname = \"a\"\n"); write("a/src/lib.rs")
        assertEquals(root, CargoPackages.rootOf(root.resolve("a/src/lib.rs"), root))
        write("Cargo.toml", "[package]\nname = \"top\"\n")
        assertEquals(root.resolve("a"), CargoPackages.rootOf(root.resolve("a/src/lib.rs"), root))
        assertNull(CargoPackages.rootOf(root.resolve("a/src"), root.resolve("a/src")))
    }

    @Test fun makesValidPackageNames() {
        assertEquals("my-app", CargoPackages.packageName("My App"))
        assertEquals("hello-world", CargoPackages.packageName("HelloWorld"))
        assertEquals("app-2048", CargoPackages.packageName("2048"))
        assertEquals("app-test", CargoPackages.packageName("test"))
        assertEquals("app", CargoPackages.packageName("日本"))
    }
}
