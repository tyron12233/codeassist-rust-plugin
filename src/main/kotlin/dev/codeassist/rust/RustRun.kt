package dev.codeassist.rust

import dev.ide.build.AlwaysRun
import dev.ide.build.BuildContext
import dev.ide.build.RunAction
import dev.ide.build.RunConsole
import dev.ide.build.RunTaskProvider
import dev.ide.build.RunTaskSpec
import dev.ide.build.Task
import dev.ide.build.TaskContext
import dev.ide.build.TaskGraph
import dev.ide.build.TaskInputs
import dev.ide.build.TaskInputsImpl
import dev.ide.build.TaskName
import dev.ide.build.TaskOutputs
import dev.ide.build.TaskOutputsImpl
import dev.ide.build.TaskResult
import dev.ide.model.Module
import dev.ide.model.Project
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** The Run picker's rows: each program and example of a package, and `cargo build`. */
class RustRunTaskProvider(private val sdk: RustSdk) : RunTaskProvider {

    override fun tasksFor(module: Module): List<RunTaskSpec> {
        if (module.type.id != RustModuleType.ID) return emptyList()
        val dir = Paths.get(module.dir.path)
        val web = if (CargoToml.read(dir)?.isCdylib != true) emptyList() else listOfNotNull(
            RunTaskSpec("$SHOW${module.name}", "Show ${module.name} in the browser", "run")
                .takeIf { Files.isRegularFile(dir.resolve(WasmTask.WEB).resolve("index.html")) },
            RunTaskSpec("$WASM${module.name}", "Build for WebAssembly · ${module.name}", "build"),
        )
        return web + CargoPackages.programs(dir).map { program ->
            val label = if (program.kind == CargoProgram.Kind.EXAMPLE) "Run example ${program.name}" else "Run ${program.name}"
            RunTaskSpec("$RUN${module.name}:${program.kind.name.lowercase()}:${program.name}", label, "run")
        } + RunTaskSpec("$BUILD${module.name}", "cargo build · ${module.name}", "build") +
            RunTaskSpec("$CLEAN${module.name}", "cargo clean · ${module.name}", "build")
    }

    override fun actionFor(spec: RunTaskSpec, project: Project, module: Module, ctx: BuildContext): RunAction? {
        if (module.type.id != RustModuleType.ID) return null
        val dir = Paths.get(module.dir.path)
        val root = CargoPackages.rootOf(dir, Paths.get(project.rootDir.path)) ?: dir
        if (spec.id == "$BUILD${module.name}") {
            val console = RunConsole("cargo build · ${module.name}")
            return action("> cargo build", console, CargoTask(TaskName(":${module.name}:cargoBuild"), listOf("build"), dir, root, sdk, console))
        }
        if (spec.id == "$SHOW${module.name}" || spec.id == "$WASM${module.name}") {
            val console = RunConsole("${module.name} · WebAssembly")
            val task = WasmTask(TaskName(":${module.name}:wasm"), dir, root, sdk, console, serve = spec.id.startsWith(SHOW))
            return action("> cargo build --target ${RustStd.WASM}", console, task)
        }
        if (spec.id == "$CLEAN${module.name}") {
            val console = RunConsole("cargo clean · ${module.name}")
            return action("> cargo clean", console, CargoCleanTask(TaskName(":${module.name}:cargoClean"), root, sdk, console))
        }
        val program = CargoPackages.programs(dir).firstOrNull {
            spec.id == "$RUN${module.name}:${it.kind.name.lowercase()}:${it.name}"
        } ?: return null
        val console = RunConsole(program.name)
        // cargo builds, then replaces itself with the program, so what is typed reaches it and Stop ends it.
        val args = listOf("run", program.kind.flag, program.name)
        return action("> cargo ${args.joinToString(" ")}", console, CargoTask(TaskName(":${module.name}:cargoRun"), args, dir, root, sdk, console))
    }

    private fun action(header: String, console: RunConsole, task: Task) =
        RunAction(header, SingleTask(task)).also { it.console = console }

    private companion object {
        const val RUN = "cargoRun:"
        const val BUILD = "cargoBuild:"
        const val CLEAN = "cargoClean:"
        const val SHOW = "wasmShow:"
        const val WASM = "wasmBuild:"
    }
}

internal class SingleTask(task: Task) : TaskGraph {
    override val tasks: List<Task> = listOf(task)
    override fun dependencies(t: Task): List<Task> = emptyList()
    override fun topologicalLevels(): List<List<Task>> = listOf(tasks)
}

/** Deletes everything built for a project, what the editor's checks keep included. */
internal class CargoCleanTask(
    override val name: TaskName,
    private val root: Path,
    private val sdk: RustSdk,
    private val console: RunConsole,
) : Task, AlwaysRun {
    override val inputs: TaskInputs get() = TaskInputsImpl()
    override val outputs: TaskOutputs get() = TaskOutputsImpl()

    override suspend fun execute(ctx: TaskContext): TaskResult {
        console.io?.started()
        sdk.clean(root, all = true)
        console.io?.stdout("Deleted what was built for ${root.fileName}. The next build starts from scratch.\n")
        console.io?.exited(0)
        return TaskResult.Success
    }
}

/** Runs cargo with the console as its terminal. */
internal class CargoTask(
    override val name: TaskName,
    private val args: List<String>,
    private val dir: Path,
    private val root: Path,
    private val sdk: RustSdk,
    private val console: RunConsole,
) : Task, AlwaysRun {
    override val inputs: TaskInputs get() = TaskInputsImpl()
    override val outputs: TaskOutputs get() = TaskOutputsImpl()

    override suspend fun execute(ctx: TaskContext): TaskResult {
        sdk.prepare()?.let { return TaskResult.Failed(it) }
        val io = console.io
        val code = killableTool { cancellation ->
            val process = sdk.process(root, listOf("${sdk.cargo}") + args).directory(dir.toFile()).redirectErrorStream(true).start()
            cancellation.attach(process)
            io?.started()
            val stdin = io?.stdin
            if (stdin == null) runCatching { process.outputStream.close() } else pump(stdin, process.outputStream)
            val write: (String) -> Unit = io?.let { it::stdout } ?: { text -> ctx.logger()(text.trimEnd()) }
            try {
                val reader = process.inputStream.reader(Charsets.UTF_8)
                val buffer = CharArray(8192)
                while (true) {
                    val n = reader.read(buffer)
                    if (n < 0) break
                    write(String(buffer, 0, n))
                }
            } catch (e: IOException) {
                // Stop closes the stream under the read.
                if (!cancellation.isCancelled) throw e
            }
            process.waitFor()
        }
        io?.exited(code)
        return if (code == 0) TaskResult.Success else TaskResult.Failed("cargo ${args.first()} ended with exit code $code")
    }

    private fun pump(from: InputStream, to: OutputStream) {
        Thread({
            try {
                val buffer = ByteArray(4096)
                while (true) {
                    val n = from.read(buffer)
                    if (n < 0) break
                    to.write(buffer, 0, n)
                    to.flush()
                }
            } catch (_: IOException) {
                // The program ended and closed its input.
            } finally {
                runCatching { to.close() }
            }
        }, "rust-run-stdin").apply { isDaemon = true }.start()
    }
}
