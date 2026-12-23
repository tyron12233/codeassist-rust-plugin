package dev.codeassist.rust

import dev.ide.build.AlwaysRun
import dev.ide.build.BuildContext
import dev.ide.build.RunAction
import dev.ide.build.RunConsole
import dev.ide.build.Task
import dev.ide.build.TaskContext
import dev.ide.build.TaskInputs
import dev.ide.build.TaskInputsImpl
import dev.ide.build.TaskName
import dev.ide.build.TaskOutputs
import dev.ide.build.TaskOutputsImpl
import dev.ide.build.TaskResult
import dev.ide.build.TestDeclaration
import dev.ide.build.TestProvider
import dev.ide.build.TestReport
import dev.ide.lang.LanguageId
import dev.ide.model.Module
import dev.ide.model.Project
import java.io.IOException
import java.nio.file.Path
import java.nio.file.Paths

/**
 * `cargo test` in the gutter, the Run picker and the Tests tab.
 *
 * A suite is the source file cargo names when it starts a test program, without its extension, which the Tests tab would
 * take for a class name (`src/lib`, `tests/api`). See [arguments] for what a target can be.
 */
class RustTestProvider(private val sdk: RustSdk) : TestProvider {
    override val id = ID
    override val displayName = "Rust tests"
    override val languages = setOf(LanguageId(RustPlugin.LANGUAGE))

    override fun appliesTo(module: Module): Boolean = module.type.id == RustModuleType.ID

    override fun tests(module: Module, path: String, text: String): List<TestDeclaration> {
        if (module.type.id != RustModuleType.ID) return emptyList()
        val dir = Paths.get(module.dir.path)
        val file = Paths.get(path)
        if (!file.startsWith(dir)) return emptyList()
        return RustTestScan.scan(text, RustTestScan.modulePath(dir.relativize(file)))
    }

    override fun run(module: Module, targets: List<String>, project: Project, ctx: BuildContext): RunAction {
        val dir = Paths.get(module.dir.path)
        val root = CargoPackages.rootOf(dir, Paths.get(project.rootDir.path)) ?: dir
        val console = RunConsole("Rust tests · ${module.name}")
        val task = CargoTestTask(TaskName(":${module.name}:$ID"), targets, dir, root, sdk, console)
        return RunAction("> cargo test", SingleTask(task)).also { it.console = console }
    }

    companion object {
        const val ID = "cargoTest"
    }
}

/** Finds `#[test]` functions, and the modules around them, in a file's text. */
internal object RustTestScan {
    private val TOKEN = Regex(
        """//[^\n]*|/\*(?:[^*]|\*(?!/))*\*/|r(#+)"[\s\S]*?"\1|r"[^"]*"|"(?:[^"\\]|\\[\s\S])*"|'(?:[^'\\\n]|\\[^\n]{1,10}?)'|""" +
            """#\s*\[[^\]]*]|\bmod\s+(\w+)|\bfn\s+(\w+)|[{};]""",
    )
    private val TEST_ATTRIBUTE = Regex("""#\s*\[\s*(?:\w+\s*::\s*)*test\s*(?:\([\s\S]*)?]""")

    private class Scope(val name: String?, val declared: Int)

    fun scan(text: String, prefix: List<String>): List<TestDeclaration> {
        val found = ArrayList<TestDeclaration>()
        val scopes = ArrayList<Scope>()
        val modules = ArrayList<Pair<TestDeclaration, Int>>()
        var isTest = false
        var pending: Pair<String, Int>? = null
        for (m in TOKEN.findAll(text)) {
            val token = m.value
            when {
                token.startsWith("#") -> if (TEST_ATTRIBUTE.matches(token)) isTest = true
                m.groupValues[2].isNotEmpty() -> pending = m.groupValues[2] to m.range.first
                m.groupValues[3].isNotEmpty() -> {
                    val path = prefix + scopes.mapNotNull { it.name } + m.groupValues[3]
                    if (isTest) found += TestDeclaration(m.groupValues[3], m.range.first, path.joinToString("::"))
                    isTest = false
                }
                token == "{" -> {
                    val module = pending
                    scopes += Scope(module?.first, found.size)
                    if (module != null) {
                        val path = (prefix + scopes.mapNotNull { it.name }).joinToString("::")
                        modules += TestDeclaration(module.first, module.second, "$path::", group = true) to scopes.size
                    }
                    pending = null
                }
                token == "}" -> scopes.removeLastOrNull()?.let { scope ->
                    val module = modules.lastOrNull()
                    if (module != null && module.second == scopes.size + 1) {
                        modules.removeAt(modules.lastIndex)
                        if (found.size > scope.declared) found += module.first
                    }
                }
                token == ";" -> pending = null
            }
        }
        return found.sortedBy { it.offset }
    }

    /** The module path of a file in its crate: none for a crate's root file, `a::b` for `src/a/b.rs`. */
    fun modulePath(file: Path): List<String> {
        val parts = file.map { it.toString() }
        if (parts.firstOrNull() != "src" || parts.getOrNull(1) == "bin") return emptyList()
        val name = parts.last().removeSuffix(".rs")
        val dirs = parts.drop(1).dropLast(1)
        return if (name == "mod" || dirs.isEmpty() && (name == "lib" || name == "main")) dirs else dirs + name
    }
}

/** Turns what `cargo test` prints into Tests tab records. The text itself is passed through to the console. */
internal class CargoTestOutput(private val out: (String) -> Unit) {
    private var suite = ""
    private var inFailures = false
    private var failing: String? = null
    private val message = StringBuilder()
    private val failed = LinkedHashSet<String>()
    private val build = StringBuilder()
    var ran = 0
        private set

    /** What the compiler printed from its first error on. */
    fun buildErrors(): String {
        val text = build.toString()
        val at = ERROR.find(text)?.range?.first ?: 0
        return text.substring(at).trim().ifEmpty { "The tests did not build." }.take(MAX_ERRORS)
    }

    fun line(text: String) {
        out(text + "\n")
        if (suite.isEmpty()) build.appendLine(text)
        SUITE.find(text)?.let { m ->
            flush()
            suite = m.groupValues[1].removeSuffix(".rs").ifEmpty { DOC_TESTS }
            return
        }
        when {
            text == "failures:" -> { reportFailure(); inFailures = true; return }
            text.startsWith("test result:") -> { flush(); return }
        }
        if (inFailures) {
            val header = FAILURE.matchEntire(text)
            if (header != null) {
                reportFailure()
                failing = header.groupValues[1]
            } else if (failing != null) {
                message.appendLine(text)
            }
            return
        }
        val result = RESULT.matchEntire(text) ?: return
        val (name, outcome) = result.destructured
        ran++
        when {
            outcome.startsWith("ok") -> out(TestReport.passed(suite, name, 0))
            outcome.startsWith("ignored") -> out(TestReport.skipped(suite, name, outcome.substringAfter(", ", "")))
            // Why it failed is printed after all the tests have run.
            else -> failed += name
        }
    }

    private fun reportFailure() {
        val name = failing ?: return
        if (failed.remove(name)) out(TestReport.failed(suite, name, 0, message.toString().trim()))
        failing = null
        message.setLength(0)
    }

    /** Reports what is left of the current test program, including failures that printed nothing. */
    fun flush() {
        reportFailure()
        failed.forEach { out(TestReport.failed(suite, it, 0, "The test failed without a message.")) }
        failed.clear()
        inFailures = false
    }

    private companion object {
        const val MAX_ERRORS = 4000
        val ERROR = Regex("(?m)^error")
        val SUITE = Regex("""^\s+Running (?:unittests )?(\S+\.rs) \(|^\s+Doc-tests \S+""")
        val RESULT = Regex("""^test (.+?)(?: - (?:should panic|compile fail|compile))? \.\.\. (ok|FAILED|ignored.*)$""")
        val FAILURE = Regex("""^---- (.+) stdout ----$""")
    }
}

private class CargoTestTask(
    override val name: TaskName,
    private val targets: List<String>,
    private val dir: Path,
    private val root: Path,
    private val sdk: RustSdk,
    private val console: RunConsole,
) : Task, AlwaysRun {
    override val inputs: TaskInputs get() = TaskInputsImpl()
    override val outputs: TaskOutputs get() = TaskOutputsImpl()

    override suspend fun execute(ctx: TaskContext): TaskResult {
        val io = console.io
        val out: (String) -> Unit = io?.let { it::stdout } ?: { text -> ctx.logger()(text.trimEnd()) }
        io?.started()
        out(TestReport.run(RustTestProvider.ID))
        val problem = sdk.prepare()
        val code = if (problem != null) {
            out(TestReport.failed(BUILD, "Rust toolchain", 0, problem))
            1
        } else {
            runTests(out)
        }
        io?.exited(code)
        return if (code == 0) TaskResult.Success else TaskResult.Failed("Rust tests failed")
    }

    private suspend fun runTests(out: (String) -> Unit): Int {
        val output = CargoTestOutput(out)
        val exit = killableTool { cancellation ->
            val process = sdk.process(root, listOf("${sdk.cargo}") + arguments(targets))
                .directory(dir.toFile()).redirectErrorStream(true).start()
            cancellation.attach(process)
            runCatching { process.outputStream.close() }
            try {
                process.inputStream.bufferedReader(Charsets.UTF_8).forEachLine(output::line)
            } catch (e: IOException) {
                if (!cancellation.isCancelled) throw e
            }
            process.waitFor()
        }
        output.flush()
        if (exit != 0 && output.ran == 0) out(TestReport.failed(BUILD, "cargo test", 0, output.buildErrors()))
        out(TestReport.finished(noTests = exit == 0 && output.ran == 0))
        return exit
    }
}

/**
 * The arguments that run [targets], or everything. A target is a suite, a `suite#test`, or a test or module path from the
 * gutter. A suite selects the one test program to build. A test is matched exactly; a module, ending in `::`, by prefix.
 */
internal fun arguments(targets: List<String>): List<String> = buildList {
    add("test"); add("--no-fail-fast")
    // What failed was the build: nothing says which tests were wanted, so all of them.
    if (targets.any { it.substringBefore('#') == BUILD }) return@buildList
    val suites = targets.map { if ('#' in it || isSuite(it)) it.substringBefore('#') else "" }.distinct()
    // rustdoc splits the names it is given at spaces, and every one of its tests has some: run them all.
    val filters = targets.filterNot { isSuite(it) || it.startsWith("$DOC_TESTS#") }.map { it.substringAfter('#') }.filter { it.isNotEmpty() }
    val selection = suites.map(::selection)
    // Cargo runs documentation tests only by themselves.
    if (selection.none { it.isEmpty() } && (suites == listOf(DOC_TESTS) || DOC_TESTS !in suites)) addAll(selection.flatten())
    // A whole suite beside single tests: everything selected has to run.
    if (filters.isEmpty() || targets.any { isSuite(it) || it.startsWith("$DOC_TESTS#") }) return@buildList
    add("--"); addAll(filters)
    if (filters.none { it.endsWith("::") }) add("--exact")
}

internal const val DOC_TESTS = "Documentation"

/** The suite a failed build is listed under, as a test: the Tests tab lists no suite that has none. */
internal const val BUILD = "Build"

private fun isSuite(target: String) = '#' !in target && ('/' in target || target == DOC_TESTS)

/** Cargo's flags for a suite, none when it cannot be told. */
private fun selection(suite: String): List<String> {
    val name = suite.removeSuffix("/main").substringAfterLast('/')
    return when {
        suite == DOC_TESTS -> listOf("--doc")
        suite == "src/lib" -> listOf("--lib")
        suite == "src/main" -> listOf("--bins")
        suite.startsWith("src/bin/") -> listOf("--bin", name)
        suite.startsWith("tests/") -> listOf("--test", name)
        suite.startsWith("examples/") -> listOf("--example", name)
        else -> emptyList()
    }
}
