package dev.codeassist.rust

import dev.ide.model.Facet
import dev.ide.model.FacetCodec
import dev.ide.model.FacetKey

/** The Rust crate built into a module's app or library, as the `[rust]` table of its `module.toml`. */
data class RustFacet(
    /** The crate's directory, relative to the module. Its `Cargo.toml` has to ask for a `cdylib`. */
    val crate: String = "src/main/rust",
    /** What to build for. Empty means this device's own ABI. */
    val abis: List<String> = emptyList(),
    /** The Cargo profile. `release` is the default because `dev` leaves megabytes of debug information in the APK. */
    val profile: String = "release",
    val features: List<String> = emptyList(),
) : Facet {
    override val key get() = KEY

    companion object {
        val KEY = FacetKey<RustFacet>("rust")
    }
}

/** Reads what a person may have typed: a missing or mistyped value is the default, so the project still opens. */
object RustFacetCodec : FacetCodec<RustFacet> {
    override val key = RustFacet.KEY
    override val tomlTable = "rust"

    override fun encode(facet: RustFacet): Map<String, Any?> =
        mapOf("crate" to facet.crate, "abis" to facet.abis, "profile" to facet.profile, "features" to facet.features)

    override fun decode(values: Map<String, Any?>): RustFacet {
        val defaults = RustFacet()
        return RustFacet(
            crate = values.string("crate", defaults.crate),
            abis = values.strings("abis"),
            profile = values.string("profile", defaults.profile),
            features = values.strings("features"),
        )
    }

    private fun Map<String, Any?>.string(key: String, default: String) = (this[key] as? String)?.trim()?.ifEmpty { null } ?: default

    private fun Map<String, Any?>.strings(key: String): List<String> = when (val value = this[key]) {
        is List<*> -> value.filterIsInstance<String>()
        is String -> value.split(',')
        else -> emptyList()
    }.map(String::trim).filter(String::isNotEmpty)
}

/** An ABI this plugin has a Rust target for. */
enum class RustAbi(val abiName: String, val triple: String) {
    ARM64("arm64-v8a", "aarch64-linux-android"),
    X86_64("x86_64", "x86_64-linux-android");

    companion object {
        fun byName(name: String): RustAbi? = entries.firstOrNull { it.abiName == name }
    }
}
