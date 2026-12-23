package dev.codeassist.rust

import dev.ide.build.TestReport
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.nio.file.Paths

class RustTestsTest {
    @Test fun findsTestsAndTheirModules() {
        val text = """
            // #[test] fn commented() {}
            fn helper() -> char { '{' }
            const S: &str = "#[test] fn quoted() { }";
            const R: &str = r#"} mod no { "#;
            fn life<'a>(x: &'a str) -> &'a str { x }
            mod empty { fn f() {} }
            mod other;
            #[cfg(test)]
            mod tests {
                #[test]
                #[should_panic(expected = "x")]
                fn one() { if true { } }
                #[tokio::test(flavor = "current_thread")]
                async fn two() {}
                fn not_a_test() {}
                mod inner { #[test] fn three() {} }
            }
        """.trimIndent()
        val found = RustTestScan.scan(text, listOf("parser"))
        assertEquals(
            listOf("parser::tests::", "parser::tests::one", "parser::tests::two", "parser::tests::inner::", "parser::tests::inner::three"),
            found.map { it.target },
        )
        assertEquals("fn one", text.substring(found[1].offset, found[1].offset + 6))
    }

    @Test fun knowsAFilesModule() {
        fun of(path: String) = RustTestScan.modulePath(Paths.get(path)).joinToString("::")
        assertEquals("", of("src/lib.rs")); assertEquals("", of("src/main.rs")); assertEquals("", of("src/bin/tool.rs"))
        assertEquals("", of("tests/api.rs")); assertEquals("a", of("src/a.rs")); assertEquals("a", of("src/a/mod.rs"))
        assertEquals("a::b", of("src/a/b.rs"))
    }

    @Test fun choosesFilters() {
        assertEquals(listOf("test", "--no-fail-fast"), arguments(emptyList()))
        assertEquals(listOf("test", "--no-fail-fast", "--lib", "--", "a::b", "--exact"), arguments(listOf("src/lib#a::b")))
        assertEquals(listOf("test", "--no-fail-fast", "--", "tests::"), arguments(listOf("tests::")))
        assertEquals(listOf("test", "--no-fail-fast", "--test", "api"), arguments(listOf("tests/api")))
        assertEquals(listOf("test", "--no-fail-fast", "--bin", "tool", "--test", "big"), arguments(listOf("src/bin/tool", "tests/big/main")))
        assertEquals(listOf("test", "--no-fail-fast", "--doc"), arguments(listOf("$DOC_TESTS#src/lib.rs - add (line 1)")))
        assertEquals(listOf("test", "--no-fail-fast"), arguments(listOf("tests/api", DOC_TESTS)))
        assertEquals(listOf("test", "--no-fail-fast"), arguments(listOf("$BUILD#cargo test")))
    }

    @Test fun keepsTheCompilersErrors() {
        val output = CargoTestOutput { }
        listOf("   Compiling fx v0.1.0 (/fx)", "error[E0425]: cannot find value `zz`", " --> src/main.rs:11:5", "error: could not compile `fx`").forEach(output::line)
        assertEquals("error[E0425]: cannot find value `zz`\n --> src/main.rs:11:5\nerror: could not compile `fx`", output.buildErrors())
        assertEquals(0, output.ran)
    }

    /** `fixtures/cargo-test.txt` is what cargo 1.100.1 printed on a device. */
    @Test fun readsWhatCargoPrints() {
        val out = StringBuilder()
        val output = CargoTestOutput { out.append(it) }
        javaClass.getResource("/fixtures/cargo-test.txt")!!.readText().trimEnd().lines().forEach(output::line)
        output.flush()
        val records = Regex("${TestReport.MARK}(\\w+) \\d+:(\\S*) \\d+:(.+?) \\d+ \\d+:").findAll(out)
            .map { (it.groupValues.drop(1)).joinToString(" ") }.toSet()
        assertEquals(
            setOf(
                "PASSED src/lib tests::passes", "PASSED src/lib tests::panics", "SKIPPED src/lib tests::later",
                "FAILED src/lib tests::fails", "FAILED src/lib tests::quiet", "PASSED tests/api works", "PASSED Documentation src/lib.rs - add (line 1)",
                "PASSED Documentation src/lib.rs - add (line 4)", "PASSED Documentation src/lib.rs - add (line 7)",
            ),
            records,
        )
        assert("left: 1" in out.toString().substringAfter("FAILED 7:src/lib 12:tests::fails").substringBefore(TestReport.MARK))
        assertEquals(9, output.ran)
    }
}
