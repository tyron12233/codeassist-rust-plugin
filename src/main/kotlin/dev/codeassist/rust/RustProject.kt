package dev.codeassist.rust

import dev.ide.model.BuildSystemId
import dev.ide.model.ContentRole
import dev.ide.model.DependencyScope
import dev.ide.model.FacetTemplate
import dev.ide.model.FileIconProvider
import dev.ide.model.IconTarget
import dev.ide.model.ModuleType
import dev.ide.model.PlatformKind
import dev.ide.model.SourceSetTemplate
import dev.ide.model.sync.Detection
import dev.ide.model.sync.ExternalModule
import dev.ide.model.sync.ExternalProjectModel
import dev.ide.model.sync.ExternalSourceSet
import dev.ide.model.sync.ModelOwnership
import dev.ide.model.sync.ProjectImporter
import dev.ide.model.sync.SyncOutcome
import dev.ide.model.sync.SyncRequest
import dev.ide.model.template.ProjectScaffold
import dev.ide.model.template.ProjectTemplate
import dev.ide.model.template.TemplateArgs
import dev.ide.model.template.TemplateCategory
import dev.ide.model.template.TemplateId
import dev.ide.model.template.TemplateParameter
import java.nio.file.Files
import java.nio.file.Path

/** A Cargo package as a module. Its directory is the one with the `Cargo.toml`. */
object RustModuleType : ModuleType {
    const val ID = "rust-package"
    val RUST_SOURCE = ContentRole("rust-source")
    val CARGO = BuildSystemId("cargo")

    override val id = ID
    override val displayName = "Rust package"
    override val platform: PlatformKind = PlatformKind("RUST")
    override fun defaultSourceSets(): List<SourceSetTemplate> =
        ROOTS.map { (set, dirs) -> SourceSetTemplate(set, scopeOf(set), dirs.associateWith { setOf(RUST_SOURCE) }) }
    override fun defaultFacets(): List<FacetTemplate> = emptyList()
    override fun supportedBuildSystems(): Set<BuildSystemId> = setOf(BuildSystemId.NATIVE, CARGO)

    /** The directories Cargo gives a meaning to, by source set. */
    val ROOTS = linkedMapOf("main" to listOf("src", "examples"), "test" to listOf("tests", "benches"))

    fun scopeOf(set: String) = if (set == "test") DependencyScope.TEST_IMPLEMENTATION else DependencyScope.IMPLEMENTATION
}

/** Opens a folder with a `Cargo.toml`: one module for the package, or one for each member of a workspace. */
object CargoImporter : ProjectImporter {
    override val id: BuildSystemId = RustModuleType.CARGO
    override val displayName = "Rust (Cargo)"
    override val ownership: ModelOwnership get() = ModelOwnership.IDE

    override fun detect(root: Path): Detection? {
        val file = root.resolve(CargoToml.FILE)
        return if (Files.isRegularFile(file)) Detection(nameOf(root), listOf(file), confidence = 10) else null
    }

    override fun syncFiles(): List<String> = listOf(CargoToml.FILE)

    override suspend fun resolve(request: SyncRequest): SyncOutcome {
        val root = request.root
        val packages = CargoPackages.packages(root)
        if (packages.isEmpty()) return SyncOutcome.failed("${CargoToml.FILE} in $root names no package")
        val modules = packages.map { dir ->
            ExternalModule(
                name = CargoToml.read(dir)?.packageName ?: dir.fileName.toString(),
                // "." and not "": the host reads a blank path as a directory named after the module.
                dirRelPath = root.relativize(dir).toString().ifEmpty { "." },
                typeId = RustModuleType.ID,
                sourceSets = RustModuleType.ROOTS.map { (set, dirs) ->
                    ExternalSourceSet(set, RustModuleType.scopeOf(set), roots = dirs.associateWith { setOf(RustModuleType.RUST_SOURCE) })
                },
            )
        }
        return SyncOutcome(ExternalProjectModel(nameOf(root), RustModuleType.CARGO, modules = modules), emptyList())
    }

    private fun nameOf(root: Path): String = CargoToml.read(root)?.packageName ?: root.fileName?.toString() ?: "rust"
}

/** What `cargo new` makes, with a program that asks a question so the first run shows the console taking input. */
class RustConsoleTemplate : ProjectTemplate {
    override val id = TemplateId("rust-console")
    override val displayName = "Rust Console App"
    override val description = "A Rust command-line program, built with Cargo and run on the device."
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
            }
            commit()
        }
        scaffold.writeText(CargoToml.FILE, manifest(pkg))
        scaffold.writeText("src/main.rs", PROGRAM)
        scaffold.writeText(".gitignore", "/target\n")
    }

    companion object {
        internal fun manifest(pkg: String) = """
            [package]
            name = "$pkg"
            version = "0.1.0"
            edition = "2024"

            [dependencies]
        """.trimIndent() + "\n"

        internal val PROGRAM = """
            use std::io::{self, Write};

            fn greet(name: &str) -> String {
                format!("Hello, {name}! This program ran on your device.")
            }

            fn main() -> io::Result<()> {
                print!("What is your name? ");
                io::stdout().flush()?;
                let mut name = String::new();
                io::stdin().read_line(&mut name)?;
                println!("{}", greet(name.trim()));
                Ok(())
            }

            #[cfg(test)]
            mod tests {
                use super::*;

                #[test]
                fn greets_by_name() {
                    assert!(greet("Ferris").starts_with("Hello, Ferris!"));
                }
            }
        """.trimIndent() + "\n"
    }
}

object RustFileIcons {
    const val RUST = "rust.file"
    val SUFFIXES = listOf(".rs")
}

object RustFileIconProvider : FileIconProvider {
    override val priority: Int get() = 50
    override fun iconFor(target: IconTarget): String? =
        RustFileIcons.RUST.takeIf { target is IconTarget.File && target.fileName.endsWith(".rs", ignoreCase = true) }
}
