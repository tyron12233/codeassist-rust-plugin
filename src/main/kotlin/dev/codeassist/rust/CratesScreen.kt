package dev.codeassist.rust

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import dev.ide.plugin.ui.ScreenUiContext
import kotlinx.coroutines.launch

/** The crates of a project's Cargo packages, and finding, adding, updating and removing them. */
@Composable
internal fun CratesScreen(ctx: ScreenUiContext) {
    val crates = ctx.service(RUST_CRATES)
    val packages = crates?.packages.orEmpty()
    var selected by rememberSaveable { mutableStateOf(0) }
    val current = packages.getOrNull(selected) ?: packages.firstOrNull()

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().systemBarsPadding().imePadding(), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = ctx::back) { Text("Back") }
                Text("Rust crates", style = MaterialTheme.typography.titleLarge)
            }
            if (packages.size > 1) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    packages.forEachIndexed { index, item ->
                        FilterChip(selected = item == current, onClick = { selected = index }, label = { Text(item.name) })
                    }
                }
            }
            if (crates == null || current == null) Text("This project has no Cargo package.", Modifier.padding(24.dp))
            else PackageCrates(crates, current, ctx)
        }
    }
}

@Composable
private fun PackageCrates(crates: RustCrates, of: RustCrates.Package, ctx: ScreenUiContext) {
    val scope = rememberCoroutineScope()
    var loaded by remember(of) { mutableStateOf<RustCrates.Loaded?>(null) }
    var found by remember(of) { mutableStateOf<List<RustCrates.Found>?>(null) }
    var problem by remember(of) { mutableStateOf<String?>(null) }
    var note by remember(of) { mutableStateOf<String?>(null) }
    var busy by remember(of) { mutableStateOf(false) }
    var input by rememberSaveable(of.dir.toString()) { mutableStateOf("") }

    LaunchedEffect(of) { loaded = crates.load(of) }

    fun perform(reload: Boolean = true, action: suspend () -> String?) {
        if (busy) return
        busy = true
        problem = null
        note = null
        scope.launch {
            try {
                problem = action()
                if (reload) loaded = crates.load(of)
            } finally {
                busy = false
            }
        }
    }

    fun add(spec: String) = perform {
        crates.add(of, spec).also {
            if (it == null) {
                found = null
                input = ""
            }
        }
    }

    fun search() {
        if (input.isBlank()) return
        perform(reload = false) {
            found = crates.search(of, input)
            if (found == null) "crates.io could not be reached. The crates below work without a connection." else null
        }
    }

    val shown = loaded
    val idle = !busy && shown != null
    val present = shown?.dependencies.orEmpty().map { it.key }.toSet()

    LazyColumn(Modifier.widthIn(max = 720.dp).fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!idle) item(key = "progress") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        item(key = "input") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it; found = null },
                    label = { Text("Crate, such as rand") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { search() }),
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(onClick = ::search, enabled = idle && input.isNotBlank()) { Text("Search") }
                Button(onClick = { add(input) }, enabled = idle && input.isNotBlank()) { Text("Add") }
            }
        }
        (problem ?: shown?.problem)?.let { text ->
            item(key = "problem") {
                Card(colors = CardDefaults.cardColors(MaterialTheme.colorScheme.errorContainer)) {
                    Text(text, Modifier.fillMaxWidth().padding(16.dp), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        note?.let { text -> item(key = "note") { Text(text, style = MaterialTheme.typography.bodyMedium) } }

        val results = found
        if (results != null) {
            if (results.isEmpty()) item(key = "none") { Text("No crate matches.") }
            items(results, key = { "found ${it.name}" }) { crate ->
                CrateRow(crate.name, listOf(crate.version, crate.about).filter { it.isNotEmpty() }.joinToString("  ·  ")) {
                    if (crate.name in present) Text("Added", Modifier.padding(end = 8.dp), style = MaterialTheme.typography.bodySmall)
                    else TextButton(onClick = { add(crate.name) }, enabled = idle) { Text("Add") }
                }
            }
        } else {
            item(key = "actions") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { ctx.openFile("${of.dir.resolve(CargoToml.FILE)}") }) { Text("Open ${CargoToml.FILE}") }
                    if (present.isNotEmpty()) TextButton(onClick = { perform { note = crates.update(of); null } }, enabled = idle) { Text("Update all") }
                }
            }
            if (shown != null && shown.problem == null && present.isEmpty()) item(key = "empty") { Text("No crates yet.") }
            items(shown?.dependencies.orEmpty(), key = { "own ${it.table} ${it.target} ${it.key}" }) { dependency ->
                val about = listOfNotNull(
                    dependency.version ?: "Not used on this device",
                    dependency.requirement.takeIf { it != dependency.version },
                    dependency.table?.let { if (it == "dev") "for tests" else "for the build script" },
                    dependency.target,
                )
                CrateRow(dependency.key, about.joinToString("  ·  ")) {
                    TextButton(onClick = { perform { crates.remove(of, dependency) } }, enabled = idle) { Text("Remove") }
                }
            }
            val starters = RustCrates.STARTERS.filter { it.substringBefore(' ') !in present }
            if (starters.isNotEmpty()) item(key = "starters") {
                Text("Work without a connection", Modifier.padding(top = 16.dp), style = MaterialTheme.typography.titleSmall)
            }
            items(starters, key = { "starter $it" }) { spec ->
                CrateRow(spec.substringBefore(' '), ABOUT[spec.substringBefore(' ')].orEmpty()) {
                    TextButton(onClick = { add(spec) }, enabled = idle) { Text("Add") }
                }
            }
        }
    }
}

@Composable
private fun CrateRow(name: String, about: String, button: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 12.dp)) {
                Text(name, style = MaterialTheme.typography.titleMedium)
                if (about.isNotEmpty()) Text(about, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            button()
        }
    }
}

private val ABOUT = mapOf(
    "serde" to "Turns your types into data formats and back",
    "serde_json" to "JSON, with or without serde types",
    "anyhow" to "One error type for programs",
    "thiserror" to "Your own error types with less code",
    "regex" to "Regular expressions",
    "rand" to "Random numbers",
    "clap" to "Command-line arguments",
    "chrono" to "Dates and times",
    "itertools" to "More to do with iterators",
    "log" to "Logging that any logger can print",
    "android_logger" to "Prints log messages to Logcat",
    "jni" to "Calls between Rust and Java or Kotlin",
)
