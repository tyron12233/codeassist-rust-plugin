package dev.codeassist.rust

import dev.ide.model.Module
import dev.ide.model.WORKSPACE_SERVICE
import dev.ide.platform.ServiceKey
import dev.ide.plugin.action.ActionContext
import dev.ide.plugin.action.ActionEffect
import dev.ide.plugin.action.ActionPlaces
import dev.ide.plugin.action.ActionResult
import dev.ide.plugin.action.IdeAction
import dev.ide.plugin.action.SimpleAction
import java.nio.file.Path
import java.nio.file.Paths
import org.json.JSONArray
import org.json.JSONObject

internal val RUST_CRATES = ServiceKey<RustCrates>("dev.codeassist.rust.crates")

/** What the crates screen shows and does. cargo reads and writes every `Cargo.toml`. */
internal class RustCrates(private val sdk: RustSdk) {
    /** A package of the project whose crates can be changed. */
    data class Package(val name: String, val dir: Path, val root: Path)

    /** One entry of a `Cargo.toml`: [key] is its name there. [table] is `dev` or `build` when it is not an ordinary one. */
    data class Dependency(val key: String, val requirement: String, val version: String?, val table: String?, val target: String?)

    data class Found(val name: String, val version: String, val about: String)

    /** The packages of the project the screen was last opened from. */
    @Volatile
    var packages: List<Package> = emptyList()

    class Loaded(val dependencies: List<Dependency>, val problem: String?)

    suspend fun load(of: Package): Loaded {
        val answer = cargo(of, listOf("metadata", "--format-version", "1", "--filter-platform", sdk.hostAbi.triple), Network.IF_NEEDED)
        if (answer.code != 0) return Loaded(emptyList(), answer.problem())
        return Loaded(dependencies(answer.output, of.dir.resolve(CargoToml.FILE)), null)
    }

    /** [spec] is what `cargo add` takes: `rand`, `rand@0.9`, `serde --features derive`. Returns a problem or null. */
    suspend fun add(to: Package, spec: String): String? = cargo(to, listOf("add") + spec.trim().split(Regex("\\s+"))).problem()

    suspend fun remove(from: Package, dependency: Dependency): String? = cargo(
        from,
        buildList {
            addAll(listOf("remove", dependency.key))
            dependency.table?.let { add("--$it") }
            dependency.target?.let { addAll(listOf("--target", it)) }
        },
        Network.IF_NEEDED,
    ).problem()

    /** Moves every crate to the newest version its requirement allows. Returns what cargo said. */
    suspend fun update(of: Package): String {
        val answer = cargo(of, listOf("update"))
        return answer.problem() ?: updated(answer.errors)
    }

    /** The crates matching [query], or null when crates.io could not be asked. */
    suspend fun search(of: Package, query: String): List<Found>? {
        val answer = cargo(of, listOf("search", "--limit", "15", "--", query.trim()), Network.ALWAYS)
        return if (answer.code == 0) found(answer.output) else null
    }

    private class Answer(val code: Int, val output: String, val errors: String) {
        fun problem(): String? {
            if (code == 0) return null
            val at = Regex("(?m)^error: ").find(errors)?.range?.last?.plus(1) ?: 0
            return errors.substring(at).trim().ifEmpty { "cargo ended with exit code $code" }.take(1000)
        }
    }

    /** PREFERRED falls back to what is on the device; IF_NEEDED starts with that. */
    private enum class Network { ALWAYS, PREFERRED, IF_NEEDED }

    private suspend fun cargo(of: Package, args: List<String>, network: Network = Network.PREFERRED): Answer {
        sdk.prepare()?.let { return Answer(1, "", it) }
        if (network == Network.IF_NEEDED) run(of, args + "--offline").let { if (it.code == 0) return it }
        val answer = run(of, args)
        if (answer.code == 0 || network != Network.PREFERRED || !isNetworkProblem(answer.errors)) return answer
        val second = run(of, args + "--offline")
        return if (second.code == 0) second else answer
    }

    private suspend fun run(of: Package, args: List<String>): Answer = killableTool { cancellation ->
        val process = sdk.process(of.root, listOf("${sdk.cargo}") + args).directory(of.dir.toFile())
            // Someone is waiting, and there is a second way.
            .apply { environment()["CARGO_NET_RETRY"] = "1" }.start()
        cancellation.attach(process)
        process.outputStream.close()
        var errors = ""
        val reader = Thread { errors = runCatching { process.errorStream.bufferedReader().readText() }.getOrDefault("") }
        reader.start()
        val output = runCatching { process.inputStream.bufferedReader().readText() }.getOrDefault("")
        reader.join()
        Answer(process.waitFor(), output, errors)
    }

    companion object {
        /** Crates that come with the plugin (tools/rust-toolchain/starter-crates.sh), as `cargo add` takes them. */
        val STARTERS = listOf(
            "serde --features derive", "serde_json", "anyhow", "thiserror", "regex", "rand", "clap --features derive", "chrono", "itertools",
            "log", "android_logger", "jni",
        )

        internal fun isNetworkProblem(errors: String) =
            listOf("network", "resolve host", "failed to download", "connect", "timed out").any { it in errors.lowercase() }

        internal fun dependencies(metadata: String, manifest: Path): List<Dependency> {
            val json = JSONObject(metadata)
            val packages = json.getJSONArray("packages").objects()
            val own = packages.firstOrNull { Paths.get(it.getString("manifest_path")) == manifest } ?: return emptyList()
            val versions = packages.associate { it.getString("id") to it.getString("version") }
            // Which version each was resolved to, by the name the code uses.
            val resolved = json.optJSONObject("resolve")?.optJSONArray("nodes").objects()
                .firstOrNull { it.getString("id") == own.getString("id") }?.optJSONArray("deps").objects()
                .associate { it.getString("name") to versions[it.getString("pkg")] }
            return own.getJSONArray("dependencies").objects().map { dependency ->
                val key = dependency.text("rename") ?: dependency.getString("name")
                val requirement = when {
                    dependency.text("path") != null -> "from ${dependency.text("path")}"
                    dependency.text("source")?.startsWith("git+") == true -> "from Git"
                    else -> dependency.getString("req").removePrefix("^")
                }
                Dependency(key, requirement, resolved[key.replace('-', '_')], dependency.text("kind"), dependency.text("target"))
            }.sortedWith(compareBy({ it.table ?: "" }, { it.key }))
        }

        internal fun found(output: String): List<Found> = output.lines().mapNotNull { line ->
            FOUND.find(line)?.destructured?.let { (name, version, about) -> Found(name, version, about.trim()) }
        }

        /** cargo's lines such as `Updating rand v0.9.0 -> v0.9.2`. */
        internal fun updated(errors: String): String = errors.lines().map { it.trim() }.filter { " -> v" in it }
            .joinToString("\n").ifEmpty { "Every crate is at the newest version its requirement allows." }

        private val FOUND = Regex("""^([A-Za-z0-9_-]+) = "([^"]+)"\s*(?:# (.*))?$""")

        private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).map(::getJSONObject)
        private fun JSONObject.text(key: String): String? = if (isNull(key)) null else optString(key).ifEmpty { null }

        /** The Cargo packages of [modules]: Rust ones, and the crates built into Android ones. */
        fun packagesOf(modules: List<Module>, projectRoot: Path): List<Package> = modules.mapNotNull { module ->
            val facet = module.facets.get(RustFacet.KEY)
            val dir = when {
                module.type.id == RustModuleType.ID -> Paths.get(module.dir.path)
                facet != null -> Paths.get(module.dir.path).resolve(facet.crate).normalize()
                else -> return@mapNotNull null
            }
            val name = CargoToml.read(dir)?.packageName ?: return@mapNotNull null
            Package(name, dir, CargoPackages.rootOf(dir, projectRoot) ?: dir)
        }
    }
}

/** Opens the crates screen, in projects that have a Cargo package. */
internal class RustCratesAction(private val crates: RustCrates) : IdeAction by SimpleAction(
    id = "rust.crates",
    text = "Rust crates",
    places = setOf(ActionPlaces.COMMAND_PALETTE, ActionPlaces.FILE_CONTEXT, ActionPlaces.MAIN_TOOLBAR),
    iconId = "layers",
    visible = { ctx ->
        val path = when (ctx.place) {
            ActionPlaces.MAIN_TOOLBAR -> ctx.activeFilePath
            ActionPlaces.FILE_CONTEXT -> ctx.contextPath
            else -> null
        }
        val here = ctx.place != ActionPlaces.MAIN_TOOLBAR && ctx.place != ActionPlaces.FILE_CONTEXT
        (here || path?.substringAfterLast('/') == CargoToml.FILE) && packages(ctx).isNotEmpty()
    },
    onPerform = { ctx ->
        crates.packages = packages(ctx)
        ActionResult.effect(ActionEffect.Navigate(SCREEN))
    },
) {
    companion object {
        const val SCREEN = "dev.codeassist.rust.crates"

        private fun packages(ctx: ActionContext): List<RustCrates.Package> =
            ctx.workspaceServices.getServiceOrNull(WORKSPACE_SERVICE)?.projects.orEmpty()
                .flatMap { RustCrates.packagesOf(it.modules.toList(), Paths.get(it.rootDir.path)) }
    }
}
