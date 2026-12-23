package dev.codeassist.rust

import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path

/**
 * The parts of a `Cargo.toml` that say what a package holds: its name, its programs, its workspace's members. The Run
 * picker and the importer ask on every look, so this reads the file rather than starting `cargo metadata`.
 */
internal class CargoToml private constructor(private val tables: List<Pair<String, Map<String, Any>>>) {

    /** The package's name, or null for a workspace that is not itself a package. */
    val packageName: String? get() = table("package")?.get("name") as? String
    val isWorkspace: Boolean get() = tables.any { (name, _) -> name == "workspace" || name.startsWith("workspace.") }
    val members: List<String> get() = strings("workspace", "members")
    /** Whether the library is one that something other than Rust loads. */
    val isCdylib: Boolean get() = "cdylib" in strings("lib", "crate-type") + strings("lib", "crate_type")
    val exclude: List<String> get() = strings("workspace", "exclude")
    val defaultRun: String? get() = table("package")?.get("default-run") as? String

    /** The `[[bin]]` entries: name to path, the path null when Cargo is left to find it. */
    val declaredBins: List<Pair<String, String?>>
        get() = tables.filter { it.first == "bin" }.mapNotNull { (_, t) -> (t["name"] as? String)?.let { it to t["path"] as? String } }

    private fun table(name: String) = tables.firstOrNull { it.first == name }?.second
    private fun strings(table: String, key: String) = (table(table)?.get(key) as? List<*>).orEmpty().filterIsInstance<String>()

    companion object {
        const val FILE = "Cargo.toml"
        private val HEADER = Regex("""^\[\[?\s*([^\]]+?)\s*]]?$""")
        private val STRING = Regex(""""((?:[^"\\]|\\.)*)"|'([^']*)'""")

        fun read(dir: Path): CargoToml? =
            runCatching { parse(String(Files.readAllBytes(dir.resolve(FILE)))) }.getOrNull()

        fun parse(text: String): CargoToml {
            val tables = ArrayList<Pair<String, MutableMap<String, Any>>>()
            var current: MutableMap<String, Any>? = null
            val lines = text.lines().iterator()
            while (lines.hasNext()) {
                val line = withoutComment(lines.next()).trim()
                if (line.isEmpty()) continue
                val header = HEADER.find(line)
                if (header != null) {
                    current = LinkedHashMap()
                    tables += header.groupValues[1] to current
                    continue
                }
                val at = line.indexOf('=')
                if (at < 0) continue
                val key = line.substring(0, at).trim().trim('"', '\'')
                val value = StringBuilder(line.substring(at + 1).trim())
                if (value.startsWith("[")) {
                    while (bracketDepth(value) > 0 && lines.hasNext()) value.append(' ').append(withoutComment(lines.next()).trim())
                    current?.put(key, STRING.findAll(value).map(::unquote).toList())
                } else {
                    STRING.matchEntire(value)?.let { current?.put(key, unquote(it)) }
                }
            }
            return CargoToml(tables)
        }

        private fun unquote(m: MatchResult): String =
            if (m.value.startsWith("'")) m.groupValues[2] else m.groupValues[1].replace("\\\"", "\"").replace("\\\\", "\\")

        private fun bracketDepth(text: CharSequence): Int {
            val bare = STRING.replace(text, "")
            return bare.count { it == '[' } - bare.count { it == ']' }
        }

        /** [line] up to a `#` that is not inside a string. */
        private fun withoutComment(line: String): String {
            var quote: Char? = null
            var i = 0
            while (i < line.length) {
                val c = line[i]
                when {
                    quote == null && c == '#' -> return line.substring(0, i)
                    quote == null && (c == '"' || c == '\'') -> quote = c
                    quote == '"' && c == '\\' -> i++
                    c == quote -> quote = null
                }
                i++
            }
            return line
        }
    }
}

/** A program `cargo run` can start. */
internal data class CargoProgram(val kind: Kind, val name: String) {
    enum class Kind(val flag: String) { BIN("--bin"), EXAMPLE("--example") }
}

internal object CargoPackages {

    /** The programs of the package at [dir], found where Cargo looks for them. The default one is first. */
    fun programs(dir: Path): List<CargoProgram> {
        val toml = CargoToml.read(dir) ?: return emptyList()
        val name = toml.packageName ?: return emptyList()
        val declaredPaths = toml.declaredBins.mapNotNull { (_, path) -> path?.let { dir.resolve(it).normalize() } }.toSet()
        val bins = LinkedHashSet<String>()
        val main = dir.resolve("src/main.rs")
        if (Files.isRegularFile(main) && main !in declaredPaths) bins += name
        for ((program, file) in targets(dir.resolve("src/bin"))) if (file.normalize() !in declaredPaths) bins += program
        toml.declaredBins.forEach { bins += it.first }
        val ordered = toml.defaultRun?.takeIf { it in bins }?.let { listOf(it) + (bins - it) } ?: bins.toList()
        return ordered.map { CargoProgram(CargoProgram.Kind.BIN, it) } +
            targets(dir.resolve("examples")).map { CargoProgram(CargoProgram.Kind.EXAMPLE, it.first) }
    }

    /** `name.rs` files and `name/main.rs` directories in [dir], sorted. */
    private fun targets(dir: Path): List<Pair<String, Path>> = children(dir).mapNotNull { path ->
        val name = path.fileName.toString()
        when {
            name.endsWith(".rs") && Files.isRegularFile(path) -> name.removeSuffix(".rs") to path
            Files.isRegularFile(path.resolve("main.rs")) -> name to path.resolve("main.rs")
            else -> null
        }
    }

    /** The packages of the project at [root]: itself when it is one, and its workspace's members. */
    fun packages(root: Path): List<Path> {
        val toml = CargoToml.read(root) ?: return emptyList()
        val found = LinkedHashSet<Path>()
        // Not `+=`: a Path is itself an Iterable of paths.
        if (toml.packageName != null) found.add(root)
        val excluded = toml.exclude.map { root.resolve(it).normalize() }
        for (member in toml.members) {
            expand(root, member).filterTo(found) { dir ->
                excluded.none { dir.startsWith(it) } && CargoToml.read(dir)?.packageName != null
            }
        }
        return found.toList()
    }

    /** The directories a `members` entry names; `*` and `?` match within one path segment. */
    private fun expand(root: Path, pattern: String): List<Path> {
        var dirs = listOf(root)
        for (segment in pattern.split('/').filter { it.isNotEmpty() && it != "." }) {
            dirs = if (segment.any { it in "*?[" }) {
                val matcher = FileSystems.getDefault().getPathMatcher("glob:$segment")
                dirs.flatMap { children(it) }.filter { Files.isDirectory(it) && matcher.matches(it.fileName) }
            } else {
                dirs.map { it.resolve(segment).normalize() }.filter { Files.isDirectory(it) && it.startsWith(root) }
            }
        }
        return dirs
    }

    private fun children(dir: Path): List<Path> {
        if (!Files.isDirectory(dir)) return emptyList()
        return Files.newDirectoryStream(dir).use { it.toList() }.sortedBy { it.fileName.toString() }
    }

    /**
     * Where Cargo works from for [file]: the outermost workspace at or below [limit] that holds it, or else the
     * nearest package.
     */
    fun rootOf(file: Path, limit: Path): Path? {
        var nearest: Path? = null
        var workspace: Path? = null
        var dir: Path? = if (Files.isDirectory(file)) file else file.parent
        while (dir != null && dir.startsWith(limit)) {
            val toml = CargoToml.read(dir)
            if (toml != null) {
                if (nearest == null) nearest = dir
                if (toml.isWorkspace) workspace = dir
            }
            dir = dir.parent
        }
        return workspace ?: nearest
    }

    /** A valid package name from a project name: `My App` becomes `my-app`, `HelloWorld` becomes `hello-world`. */
    fun packageName(raw: String): String {
        val words = Regex("[A-Za-z0-9]+").findAll(raw.replace(Regex("([a-z0-9])([A-Z])"), "$1 $2")).map { it.value.lowercase() }
        val name = words.joinToString("-").ifEmpty { "app" }
        // Cargo refuses names that are keywords or that clash with the standard library or its build directories.
        return if (name.first().isDigit() || name in RESERVED) "app-$name" else name
    }

    private val RESERVED = setOf(
        "abstract", "alloc", "as", "async", "await", "become", "box", "break", "build", "const", "continue", "core", "crate",
        "deps", "do", "dyn", "else", "enum", "examples", "extern", "false", "final", "fn", "for", "gen", "if", "impl", "in",
        "incremental", "let", "loop", "macro", "match", "mod", "move", "mut", "override", "priv", "proc-macro", "pub", "ref",
        "return", "self", "static", "std", "struct", "super", "test", "trait", "true", "try", "type", "typeof", "unsafe",
        "unsized", "use", "virtual", "where", "while", "yield",
    )
}
