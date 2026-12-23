package dev.codeassist.rust

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Paths

class RustBuildPluginTest {
    @Test fun namesFunctionsAsTheJvmLooksForThem() {
        assertEquals("Java_com_example_my_1app_MainActivity_greet", RustAppTemplate.jniName("com.example.my_app.MainActivity", "greet"))
        assertEquals("Java_a_B_00024C_d", RustAppTemplate.jniName("a.B\$C", "d"))
    }

    @Test fun theTableSurvivesBeingWrittenAndRead() {
        val facet = RustFacet("native", listOf("arm64-v8a", "x86_64"), "dev", listOf("fast"))
        assertEquals(facet, RustFacetCodec.decode(RustFacetCodec.encode(facet)))
        assertEquals(RustFacet(), RustFacetCodec.decode(mapOf("crate" to 3, "abis" to emptyList<String>())))
        assertEquals(listOf("a", "b"), RustFacetCodec.decode(mapOf("features" to "a, b")).features)
    }

    @Test fun buildsTheProfileAndFeaturesAsked() {
        assertEquals(
            "build --lib --target x86_64-linux-android --profile dev --message-format=json --features a,b".split(' '),
            CargoLibraryTask.arguments(RustFacet(profile = "dev", features = listOf("a", "b")), RustAbi.X86_64),
        )
    }

    @Test fun seesWhetherTheCxxRuntimeIsNeeded() {
        assertTrue(CargoLibraryTask.needsCxxRuntime("\u0000libc.so\u0000libc++_shared.so\u0000".toByteArray()))
        assertFalse(CargoLibraryTask.needsCxxRuntime("\u0000libc.so\u0000 links libc++_shared.so here\u0000".toByteArray()))
        assertFalse(CargoLibraryTask.needsCxxRuntime(ByteArray(3)))
    }

    @Test fun takesOnlyWhatRustNeedsOfTheNdk() {
        val names = listOf(
            "lib-clang/18/include/stddef.h", "sysroot/usr/include/c++/v1/vector", "sysroot/usr/lib/aarch64-linux-android/libc++_shared.so",
            "sysroot/usr/lib/aarch64-linux-android/libc.a", "sysroot/usr/lib/i686-linux-android/libc++_shared.so", "native_app_glue/x.c",
        )
        assertEquals(names.take(3), names.filter(NdkClang::wanted))
    }

    @Test fun readsCargosMessages() {
        val messages = CargoMessages(Paths.get("/p/app/rust/Cargo.toml"))
        fun artifact(manifest: String, type: String, file: String) =
            messages.read("""{"reason":"compiler-artifact","manifest_path":"$manifest","target":{"crate_types":["$type"]},"filenames":["$file"]}""")
        assertNull(artifact("/p/app/rust/Cargo.toml", "cdylib", "/t/libhello.so"))
        assertNull(artifact("/reg/macros/Cargo.toml", "proc-macro", "/t/libmacros.so"))
        assertNull(messages.read("   Compiling hello v0.1.0"))
        assertNull(messages.read("""{"reason":"compiler-message","message":{"level":"warning","code":null,"message":"2 warnings emitted","spans":[],"rendered":""}}"""))
        assertEquals(listOf(Paths.get("/t/libhello.so")), messages.libraries)
        val span = """{"is_primary":%s,"file_name":"src/%s.rs","line_start":%d,"column_start":5}"""
        val problem = messages.read(
            """{"reason":"compiler-message","message":{"level":"error","code":{"code":"E0425"},"message":"cannot find value `x`",""" +
                """"rendered":"error[E0425]","spans":[${span.format("false", "a", 1)},${span.format("true", "lib", 7)}]}}"""
        )
        assertEquals(CargoMessages.Problem(true, "cannot find value `x`", "error[E0425]", "src/lib.rs", 7, 5), problem)
    }
}
