package dev.codeassist.rust

import dev.ide.lang.LanguageId
import dev.ide.lsp.LanguageServerConnection
import dev.ide.lsp.LanguageServerContext
import dev.ide.lsp.LanguageServerDefinition
import dev.ide.platform.log.Logger
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path

/** rust-analyzer, one for each Cargo workspace. */
class RustLanguageServer(private val sdk: RustSdk, private val log: Logger) : LanguageServerDefinition {
    override val id = "rust-analyzer"
    override val displayName = "rust-analyzer"
    override val languages = setOf(LanguageId(RustPlugin.LANGUAGE))

    override fun start(context: LanguageServerContext): LanguageServerConnection? {
        sdk.prepare()?.let { problem ->
            log.warn(problem)
            return null
        }
        val process = sdk.process(context.root, listOf("${sdk.rustAnalyzer}")).start()
        return LanguageServerConnection(
            Handshake.fromServer(process.inputStream),
            Handshake.toServer(process.outputStream),
            process.errorStream,
        ) { ProcessTree.kill(process) }
    }

    override fun initializationOptions(context: LanguageServerContext): String = SETTINGS

    override fun configuration(section: String?, context: LanguageServerContext): String? = when (section) {
        "rust-analyzer" -> SETTINGS
        null -> """{"rust-analyzer":$SETTINGS}"""
        else -> null
    }

    override fun rootFor(file: Path, context: LanguageServerContext): Path? = CargoPackages.rootOf(file, context.projectRoot)

    private companion object {
        /**
         * Chosen for a phone: no indexing of everything ahead of time, two threads, and a smaller syntax tree cache.
         * It watches the files itself: the IDE does not see every change cargo makes to `Cargo.toml`.
         * The editor's checks get a build directory of their own, or they would hold the lock a Run waits for.
         */
        const val SETTINGS =
            """{"cachePriming":{"enable":false},"numThreads":2,"lru":{"capacity":64},"cargo":{"targetDir":true},"files":{"watcher":"server"},"check":{"command":"clippy"},"semanticHighlighting":{"operator":{"enable":true},"punctuation":{"enable":true}}}"""
    }
}

/**
 * Settles two things between the IDE and rust-analyzer by editing the `initialize` request and its answer.
 *
 * Diagnostics are pushed, never pulled. What `cargo check` finds only ever comes pushed, and the IDE, up to at least
 * 3.59.0, ignores what a server pushes once the server says it can be asked.
 *
 * Every token gets its color from rust-analyzer. The editor's own scanner takes the quote of a lifetime for the start of
 * a character literal and colors the rest of the line as one, but the IDE says its scanner knows the language, for which
 * rust-analyzer leaves out strings, keywords and punctuation. The IDE also ignores the types it takes for the scanner's
 * work, so those go by other names.
 */
internal object Handshake {
    /** The client's side: the first message is the `initialize` request. */
    fun toServer(out: OutputStream): OutputStream = object : FilterOutputStream(out) {
        private val first = FirstMessage {
            val document = it.getJSONObject("params").getJSONObject("capabilities").getJSONObject("textDocument")
            document.remove("diagnostic")
            document.optJSONObject("semanticTokens")?.put("augmentsSyntaxTokens", false)
        }
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) = out.write(first.feed(b.copyOfRange(off, off + len)))
    }

    /** The server's side: the first message is the answer to it. */
    fun fromServer(input: InputStream): InputStream = object : InputStream() {
        private val first = FirstMessage {
            val capabilities = it.getJSONObject("result").getJSONObject("capabilities")
            capabilities.remove("diagnosticProvider")
            capabilities.optJSONObject("semanticTokensProvider")?.optJSONObject("legend")?.let { legend ->
                val types = legend.getJSONArray("tokenTypes")
                legend.put("tokenTypes", JSONArray((0 until types.length()).map { i -> RustColors.kindOf(types.getString(i)) }))
            }
        }
        private var ready = ByteArray(0)
        private var at = 0

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (at == ready.size) {
                if (first.done) return input.read(b, off, len)
                val chunk = ByteArray(8192)
                val n = input.read(chunk)
                if (n < 0) return -1
                ready = first.feed(chunk.copyOf(n))
                at = 0
            }
            val n = minOf(len, ready.size - at)
            System.arraycopy(ready, at, b, off, n)
            at += n
            return n
        }

        override fun available(): Int = if (at < ready.size) ready.size - at else if (first.done) input.available() else 0
        override fun close() = input.close()
    }
}

/** Rewrites the first message of an LSP stream with [edit] and passes the rest through. */
internal class FirstMessage(private val edit: (JSONObject) -> Unit) {
    private val held = ByteArrayOutputStream()
    var done = false
        private set

    /** What to pass on for [bytes]: nothing while the first message is incomplete. */
    fun feed(bytes: ByteArray): ByteArray {
        if (done) return bytes
        held.write(bytes)
        val all = held.toByteArray()
        val headerEnd = String(all, Charsets.ISO_8859_1).indexOf(HEADER_END)
        if (headerEnd < 0) return ByteArray(0)
        val bodyAt = headerEnd + HEADER_END.length
        val length = LENGTH.find(String(all, 0, headerEnd, Charsets.ISO_8859_1))?.groupValues?.get(1)?.toInt()
        if (length != null && all.size < bodyAt + length) return ByteArray(0)
        done = true
        if (length == null) return all
        val text = String(all, bodyAt, length, Charsets.UTF_8)
        val body = runCatching { JSONObject(text).also(edit).toString() }.getOrDefault(text).toByteArray()
        return "Content-Length: ${body.size}$HEADER_END".toByteArray() + body + all.copyOfRange(bodyAt + length, all.size)
    }

    private companion object {
        const val HEADER_END = "\r\n\r\n"
        val LENGTH = Regex("(?i)Content-Length:\\s*(\\d+)")
    }
}
