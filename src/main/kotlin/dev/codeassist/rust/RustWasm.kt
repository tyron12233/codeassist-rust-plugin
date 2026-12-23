package dev.codeassist.rust

import android.app.Application
import android.content.Intent
import android.net.Uri
import dev.ide.build.AlwaysRun
import dev.ide.build.RunConsole
import dev.ide.build.Task
import dev.ide.build.TaskContext
import dev.ide.build.TaskInputs
import dev.ide.build.TaskInputsImpl
import dev.ide.build.TaskName
import dev.ide.build.TaskOutputs
import dev.ide.build.TaskOutputsImpl
import dev.ide.build.TaskResult
import dev.ide.model.BuildSystemId
import dev.ide.model.template.ProjectScaffold
import dev.ide.model.template.ProjectTemplate
import dev.ide.model.template.TemplateArgs
import dev.ide.model.template.TemplateCategory
import dev.ide.model.template.TemplateId
import dev.ide.model.template.TemplateParameter
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors
import kotlinx.coroutines.awaitCancellation

/** Builds a crate for WebAssembly into its `web` directory, and with [serve] shows that directory in the browser. */
internal class WasmTask(
    override val name: TaskName,
    private val crate: Path,
    private val root: Path,
    private val sdk: RustSdk,
    private val console: RunConsole,
    private val serve: Boolean,
) : Task, AlwaysRun {
    override val inputs: TaskInputs get() = TaskInputsImpl()
    override val outputs: TaskOutputs get() = TaskOutputsImpl()

    override suspend fun execute(ctx: TaskContext): TaskResult {
        val io = console.io
        io?.started()
        val say: (String) -> Unit = { line -> io?.stdout(line + "\n") ?: ctx.logger()(line) }
        fun ended(problem: String?): TaskResult {
            problem?.let(say)
            io?.exited(if (problem == null) 0 else 1)
            return if (problem == null) TaskResult.Success else TaskResult.Failed(problem)
        }
        (sdk.prepare() ?: sdk.std.ensure(RustStd.WASM, say))?.let { return ended(it) }
        val built = cargoBuild(ctx, sdk, crate, root, listOf("build", "--lib", "--target", RustStd.WASM, "--release", "--message-format=json"), say)
        if (built.code != 0) return ended("The crate did not build for WebAssembly")
        val module = built.libraries.firstOrNull() ?: return ended("The crate makes no WebAssembly module. Its ${CargoToml.FILE} needs: [lib] crate-type = [\"cdylib\"]")
        val web = crate.resolve(WEB)
        Files.createDirectories(web)
        Files.copy(module, web.resolve(module.fileName.toString()), StandardCopyOption.REPLACE_EXISTING)
        say("Wrote $WEB/${module.fileName} (${Files.size(module) / 1024} KB)")
        if (!serve) return ended(null)
        WebServer(web).use { server ->
            say("Showing $WEB/ at ${server.url} until you stop this run")
            open(server.url)
            awaitCancellation()
        }
    }

    private fun open(url: String) {
        runCatching {
            val app = Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as Application
            app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    companion object {
        const val WEB = "web"
    }
}

/** Serves [dir] to this device only. A browser runs no WebAssembly from a `file:` page. */
internal class WebServer(dir: Path) : AutoCloseable {
    private val root = dir.toAbsolutePath().normalize()
    private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val workers = Executors.newCachedThreadPool { Thread(it, "rust-web").apply { isDaemon = true } }
    val url = "http://127.0.0.1:${socket.localPort}/"

    init {
        workers.execute {
            while (true) {
                val client = try { socket.accept() } catch (_: IOException) { break }
                workers.execute { runCatching { client.use(::answer) } }
            }
        }
    }

    private fun answer(client: Socket) {
        client.soTimeout = 10_000
        val reader = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val request = reader.readLine()?.split(' ') ?: return
        while (!reader.readLine().isNullOrEmpty()) Unit
        val file = find(request.getOrElse(1) { "/" })
        val (status, type, body) = when {
            request[0] != "GET" -> Triple("405 Method Not Allowed", "text/plain", ByteArray(0))
            file == null -> Triple("404 Not Found", "text/plain", "Not found".toByteArray())
            else -> Triple("200 OK", TYPES[file.fileName.toString().substringAfterLast('.')] ?: "application/octet-stream", Files.readAllBytes(file))
        }
        client.getOutputStream().apply {
            write("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
            write(body)
            flush()
        }
    }

    /** The file a request names, or null when there is none inside the directory. */
    internal fun find(path: String): Path? {
        val name = URLDecoder.decode(path.substringBefore('?').replace("+", "%2B"), "UTF-8").trimStart('/')
        val file = runCatching { root.resolve(name.ifEmpty { "index.html" }).normalize() }.getOrNull() ?: return null
        return file.takeIf { it.startsWith(root) && Files.isRegularFile(it) }
    }

    override fun close() {
        socket.close()
        workers.shutdownNow()
    }

    private companion object {
        val TYPES = mapOf(
            "html" to "text/html; charset=utf-8", "js" to "text/javascript; charset=utf-8", "mjs" to "text/javascript; charset=utf-8",
            "css" to "text/css; charset=utf-8", "json" to "application/json", "wasm" to "application/wasm", "svg" to "image/svg+xml",
            "png" to "image/png", "jpg" to "image/jpeg", "webp" to "image/webp", "ico" to "image/x-icon", "txt" to "text/plain; charset=utf-8",
        )
    }
}

/** A page whose work is done in Rust, with nothing to install: the page calls the module's functions directly. */
class RustWasmTemplate : ProjectTemplate {
    override val id = TemplateId("rust-wasm")
    override val displayName = "Rust WebAssembly Page"
    override val description = "A web page that runs Rust, built to WebAssembly and shown in the browser."
    override val category = TemplateCategory.OTHER
    override val iconId = RustFileIcons.RUST

    override fun parameters(): List<TemplateParameter> = emptyList()

    override fun generate(scaffold: ProjectScaffold, args: TemplateArgs) {
        val pkg = CargoPackages.packageName(args.name)
        scaffold.workspace.beginModification().apply {
            addProject(args.name, BuildSystemId.NATIVE, scaffold.rootDir)
            commit()
        }
        scaffold.workspace.projects.first { it.name == args.name }.beginModification().apply {
            addModule(pkg, scaffold.moduleType(RustModuleType.ID)).apply {
                dirRelPath = ""
                languageLevel = scaffold.languageLevel
                for ((set, dirs) in RustModuleType.ROOTS) for (dir in dirs) addContentRoot(set, dir, setOf(RustModuleType.RUST_SOURCE))
                addContentRoot("main", WasmTask.WEB, setOf(RustModuleType.RUST_SOURCE))
            }
            commit()
        }
        scaffold.writeText(CargoToml.FILE, manifest(pkg))
        scaffold.writeText("src/lib.rs", SOURCE)
        scaffold.writeText("${WasmTask.WEB}/index.html", page(args.name, pkg.replace('-', '_')))
        scaffold.writeText(".gitignore", "/target\n/${WasmTask.WEB}/*.wasm\n")
    }

    companion object {
        internal fun manifest(pkg: String) = """
            [package]
            name = "$pkg"
            version = "0.1.0"
            edition = "2024"

            [lib]
            # The kind of library a page loads.
            crate-type = ["cdylib"]

            [dependencies]
        """.trimIndent() + "\n"

        internal val SOURCE = """
            /// How many primes there are up to `limit`. The page calls this by its name.
            #[unsafe(no_mangle)]
            pub extern "C" fn count_primes(limit: u32) -> u32 {
                let limit = limit as usize;
                let mut composite = vec![false; limit + 1];
                let mut count = 0;
                for n in 2..=limit {
                    if composite[n] {
                        continue;
                    }
                    count += 1;
                    for multiple in (2 * n..=limit).step_by(n) {
                        composite[multiple] = true;
                    }
                }
                count
            }

            #[cfg(test)]
            mod tests {
                use super::*;

                #[test]
                fn counts_primes() {
                    assert_eq!(count_primes(0), 0);
                    assert_eq!(count_primes(100), 25);
                    assert_eq!(count_primes(1_000_000), 78_498);
                }
            }
        """.trimIndent() + "\n"

        internal fun page(title: String, library: String): String {
            val name = title.replace("&", "&amp;").replace("<", "&lt;")
            return """
                <!doctype html>
                <html lang="en">
                <head>
                  <meta charset="utf-8">
                  <meta name="viewport" content="width=device-width, initial-scale=1">
                  <title>$name</title>
                  <style>
                    :root { color-scheme: light dark; }
                    body { font: 1.1rem system-ui; max-width: 32rem; margin: 3rem auto; padding: 0 1rem; }
                    input, button { font: inherit; padding: .5rem; }
                  </style>
                </head>
                <body>
                  <h1>$name</h1>
                  <label>Primes up to <input id="limit" type="number" min="0" max="50000000" value="1000000"></label>
                  <button id="count" disabled>Count</button>
                  <p id="answer">Loading</p>
                  <script type="module">
                    const answer = document.getElementById("answer");
                    const button = document.getElementById("count");
                    try {
                      const { instance } = await WebAssembly.instantiateStreaming(fetch("$library.wasm"));
                      button.disabled = false;
                      button.onclick = () => {
                        const start = performance.now();
                        const count = instance.exports.count_primes(Number(document.getElementById("limit").value));
                        answer.textContent = `${'$'}{count} primes, counted by Rust in ${'$'}{Math.round(performance.now() - start)} ms`;
                      };
                      button.click();
                    } catch (error) {
                      answer.textContent = error;
                    }
                  </script>
                </body>
                </html>
            """.trimIndent() + "\n"
        }
    }
}
