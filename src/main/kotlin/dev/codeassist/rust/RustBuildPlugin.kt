package dev.codeassist.rust

import dev.ide.build.AlwaysRun
import dev.ide.build.BuildConfiguration
import dev.ide.build.BuildDiagnostic
import dev.ide.build.BuildGoal
import dev.ide.build.BuildPlugin
import dev.ide.build.BuildSeverity
import dev.ide.build.DiagnosticLocation
import dev.ide.build.Lifecycle
import dev.ide.build.Task
import dev.ide.build.TaskContext
import dev.ide.build.TaskInputs
import dev.ide.build.TaskInputsImpl
import dev.ide.build.TaskName
import dev.ide.build.TaskOutputs
import dev.ide.build.TaskOutputsImpl
import dev.ide.build.TaskResult
import dev.ide.model.Module
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption

/** Builds the crate of each module with a `[rust]` table and hands the library to the APK's packaging. */
class RustBuildPlugin(private val sdk: RustSdk) : BuildPlugin {
    override val id = "rust"

    override fun appliesTo(config: BuildConfiguration): Boolean =
        config.request.goal != BuildGoal.CLEAN && config.project.modules.any { it.facets.get(RustFacet.KEY) != null }

    override fun apply(config: BuildConfiguration) {
        val variant = config.request.variant
        val projectRoot = Paths.get(config.project.rootDir.path)
        for (module in config.project.modules) {
            val facet = module.facets.get(RustFacet.KEY) ?: continue
            val name = TaskName(":${module.name}:compileRust")
            val libraries = config.env.buildDir(module).resolve("intermediates/rust/lib")
            config.addNativeLibraries(module, libraries, name)
            config.tasks.register(name) { CargoLibraryTask(name, module, facet, projectRoot, libraries, sdk) }
            // For a pipeline that packages no native code. One that is not registered is ignored.
            config.tasks.named(Lifecycle.assemble(module.name)).configure { dependsOn(name) }
            config.tasks.named(Lifecycle.assemble(module.name, variant.name)).configure { dependsOn(name) }
        }
    }
}

/** `cargo build --lib` for each ABI. It always runs: cargo knows best what changed, path dependencies included. */
internal class CargoLibraryTask(
    override val name: TaskName,
    private val module: Module,
    private val facet: RustFacet,
    private val projectRoot: Path,
    private val libraries: Path,
    private val sdk: RustSdk,
) : Task, AlwaysRun {
    override val inputs: TaskInputs get() = TaskInputsImpl()
    override val outputs: TaskOutputs get() = TaskOutputsImpl()

    override suspend fun execute(ctx: TaskContext): TaskResult {
        val crate = Paths.get(module.dir.path).resolve(facet.crate).normalize()
        if (CargoToml.read(crate)?.packageName == null) {
            return failed(ctx, "[rust] in ${module.name}/module.toml names the crate ${facet.crate}, which has no ${CargoToml.FILE} with a [package]", crate)
        }
        sdk.prepare()?.let { return failed(ctx, it, crate) }
        val wanted = facet.abis.ifEmpty { listOf(sdk.hostAbi.abiName) }.distinct()
        // Clearing build output in the IDE's storage settings deletes the module's build directory. What cargo made is
        // elsewhere, and has to go with it.
        if (!Files.isDirectory(libraries)) sdk.clean(CargoPackages.rootOf(crate, projectRoot) ?: crate, all = false)
        val root = CargoPackages.rootOf(crate, projectRoot) ?: crate
        val wrote = HashSet<Path>()
        for ((index, abiName) in wanted.withIndex()) {
            ctx.checkCanceled()
            val abi = RustAbi.byName(abiName)
            if (abi == null) {
                warn(ctx, "No Rust library was built for $abiName: this plugin builds for ${RustAbi.entries.joinToString { it.abiName }}", crate)
                continue
            }
            sdk.std.ensure(abi.triple, ctx.logger()::invoke)?.let { return failed(ctx, it, crate) }
            ctx.progress.report(index.toDouble() / wanted.size, "Building Rust for $abiName")
            val built = cargoBuild(ctx, sdk, crate, root, arguments(facet, abi), ctx.logger()::invoke)
            if (built.code != 0) return TaskResult.Failed("The Rust crate ${facet.crate} did not build for $abiName")
            if (built.libraries.isEmpty()) {
                return failed(ctx, "The crate makes no library for Android. Add this to its ${CargoToml.FILE}: [lib] crate-type = [\"cdylib\"]", crate.resolve(CargoToml.FILE))
            }
            for (library in built.libraries) {
                wrote.add(copy(library, libraries.resolve(abiName)))
                if (!needsCxxRuntime(Files.readAllBytes(library))) continue
                val runtime = sdk.cxxRuntime(abi) ?: return failed(ctx, "${library.fileName} needs ${NdkClang.CXX_RUNTIME}, which comes with the NDK plugin", crate)
                wrote.add(copy(runtime, libraries.resolve(abiName)))
            }
        }
        // An APK without the library installs, then fails when the app loads it.
        if (wrote.isEmpty()) return failed(ctx, "No Rust library was built: abis in ${module.name}/module.toml is $wanted", crate)
        removeOthers(wrote)
        return TaskResult.Success
    }

    /** Leaves an unchanged library alone, so nothing is packaged again for it. */
    private fun copy(library: Path, dir: Path): Path {
        val target = dir.resolve(library.fileName.toString())
        val same = Files.isRegularFile(target) && Files.size(target) == Files.size(library) &&
            Files.readAllBytes(target).contentEquals(Files.readAllBytes(library))
        if (!same) {
            Files.createDirectories(dir)
            Files.copy(library, target, StandardCopyOption.REPLACE_EXISTING)
        }
        return target
    }

    /** A renamed crate or a dropped ABI must not stay in the APK. The directory is this task's own output. */
    private fun removeOthers(keep: Set<Path>) {
        libraries.toFile().walkBottomUp().filter { it.isFile && it.toPath() !in keep }.forEach { it.delete() }
    }

    private fun warn(ctx: TaskContext, message: String, at: Path) =
        ctx.diagnostics.report(BuildDiagnostic(severity = BuildSeverity.WARNING, message = message, source = "rust", location = DiagnosticLocation("$at")))

    private fun failed(ctx: TaskContext, message: String, at: Path): TaskResult {
        ctx.diagnostics.report(BuildDiagnostic(severity = BuildSeverity.ERROR, message = message, source = "rust", location = DiagnosticLocation("$at")))
        return TaskResult.Failed(message)
    }

    companion object {
        private val CXX_RUNTIME = "\u0000${NdkClang.CXX_RUNTIME}\u0000".toByteArray()

        /** Whether [library] names the C++ runtime: in its string table, where each name ends in a zero. */
        internal fun needsCxxRuntime(library: ByteArray): Boolean =
            (0..library.size - CXX_RUNTIME.size).any { at -> library[at + 1] == CXX_RUNTIME[1] && CXX_RUNTIME.indices.all { library[at + it] == CXX_RUNTIME[it] } }

        /** `--target` even for this device: it keeps the project's own flags away from build scripts and proc macros. */
        internal fun arguments(facet: RustFacet, abi: RustAbi): List<String> = buildList {
            addAll(listOf("build", "--lib", "--target", abi.triple, "--profile", facet.profile, "--message-format=json"))
            if (facet.features.isNotEmpty()) addAll(listOf("--features", facet.features.joinToString(",")))
        }
    }
}

/** What a build ended with, and the libraries it made. */
internal class CargoBuilt(val code: Int, val libraries: List<Path>)

/** Runs cargo with [args], which ask for its messages as JSON, for the crate at [crate]. Its problems go to [ctx]. */
internal suspend fun cargoBuild(ctx: TaskContext, sdk: RustSdk, crate: Path, root: Path, args: List<String>, say: (String) -> Unit): CargoBuilt {
    val messages = CargoMessages(crate.resolve(CargoToml.FILE))
    val code = killableTool { cancellation ->
        val process = sdk.process(root, listOf("${sdk.cargo}") + args).directory(crate.toFile()).redirectErrorStream(true).start()
        cancellation.attach(process)
        process.outputStream.close()
        try {
            process.inputStream.bufferedReader().forEachLine { line ->
                val problem = messages.read(line)
                if (problem == null) {
                    if (!line.startsWith("{")) say(line)
                } else {
                    say(problem.rendered.trimEnd())
                    ctx.diagnostics.report(problem.toDiagnostic(root, crate))
                }
            }
        } catch (e: IOException) {
            if (!cancellation.isCancelled) throw e
        }
        process.waitFor()
    }
    return CargoBuilt(code, messages.libraries)
}

/** Reads `cargo build --message-format=json` for the crate whose `Cargo.toml` is [manifest]. */
internal class CargoMessages(private val manifest: Path) {
    /** The shared libraries that crate made. */
    val libraries = ArrayList<Path>()

    /** The compiler message on [line], or null when it holds none worth showing. */
    fun read(line: String): Problem? {
        if (!line.startsWith("{")) return null
        val json = runCatching { JSONObject(line) }.getOrNull() ?: return null
        return when (json.optString("reason")) {
            "compiler-artifact" -> null.also {
                if (Paths.get(json.optString("manifest_path")) == manifest && "cdylib" in json.getJSONObject("target").optJSONArray("crate_types").strings()) {
                    json.optJSONArray("filenames").strings().filter { it.endsWith(".so") || it.endsWith(".wasm") }.mapTo(libraries) { Paths.get(it) }
                }
            }
            "compiler-message" -> json.optJSONObject("message")?.let(::problem)
            else -> null
        }
    }

    private fun problem(message: JSONObject): Problem? {
        val level = message.optString("level")
        // "aborting due to 2 previous errors" and its like point at no code.
        val spans = message.optJSONArray("spans") ?: JSONArray()
        val span = (0 until spans.length()).map(spans::getJSONObject).firstOrNull { it.optBoolean("is_primary") }
        if (span == null && message.isNull("code") && level != "error") return null
        if (level != "error" && level != "warning") return null
        return Problem(
            error = level == "error",
            message = message.optString("message"),
            rendered = message.optString("rendered").ifEmpty { message.optString("message") },
            file = span?.optString("file_name"),
            line = span?.optInt("line_start", -1) ?: -1,
            column = span?.optInt("column_start", -1) ?: -1,
        )
    }

    private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { getString(it) }

    data class Problem(val error: Boolean, val message: String, val rendered: String, val file: String?, val line: Int, val column: Int) {
        /** rustc names files relative to the workspace's root. */
        fun toDiagnostic(root: Path, crate: Path) = BuildDiagnostic(
            severity = if (error) BuildSeverity.ERROR else BuildSeverity.WARNING,
            message = message,
            source = "rust",
            location = DiagnosticLocation("${file?.let(root::resolve) ?: crate}", line, column),
        )
    }
}
