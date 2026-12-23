package dev.codeassist.rust

import dev.ide.build.BUILD_PLUGIN_EP
import dev.ide.build.RUN_TASK_PROVIDER_EP
import dev.ide.build.TEST_PROVIDER_EP
import dev.ide.lang.FILE_TYPE_EP
import dev.ide.lang.FileTypeMapping
import dev.ide.lang.LanguageId
import dev.ide.lsp.LANGUAGE_SERVER_EP
import dev.ide.model.FACET_CODEC_EP
import dev.ide.model.FileIconExtensionPoint
import dev.ide.model.ModuleTypeExtensionPoint
import dev.ide.model.sync.PROJECT_IMPORTER_EP
import dev.ide.model.template.ProjectTemplateExtensionPoint
import dev.ide.platform.ServiceScopeLevel
import dev.ide.platform.notify.USER_MESSAGES
import dev.ide.plugin.Plugin
import dev.ide.plugin.PluginRegistration
import dev.ide.plugin.action.UI_ACTION_EP
import dev.ide.plugin.ui.EditorLanguage
import dev.ide.plugin.ui.FileIcon
import dev.ide.plugin.ui.Screen
import dev.ide.plugin.ui.SyntaxStyle
import dev.ide.plugin.ui.UiPlugin
import dev.ide.plugin.ui.UiRegistration

/** Rust in the engine. The toolchain is unpacked by the first thing that needs it, not at startup. */
class RustPlugin : Plugin {
    override fun register(reg: PluginRegistration) {
        val sdk = RustSdk(reg, reg.logger("RustSdk"), reg.appServices.getServiceOrNull(USER_MESSAGES))
        reg.register(FILE_TYPE_EP, FileTypeMapping(RustFileIcons.SUFFIXES, LanguageId(LANGUAGE)))
        reg.register(LANGUAGE_SERVER_EP, RustLanguageServer(sdk, reg.logger("RustAnalyzer")))
        reg.register(ModuleTypeExtensionPoint, RustModuleType)
        reg.register(ProjectTemplateExtensionPoint, RustConsoleTemplate())
        reg.register(FACET_CODEC_EP, RustFacetCodec)
        reg.register(BUILD_PLUGIN_EP, RustBuildPlugin(sdk))
        reg.register(ProjectTemplateExtensionPoint, RustAppTemplate(sdk))
        reg.register(ProjectTemplateExtensionPoint, RustWasmTemplate())
        reg.register(PROJECT_IMPORTER_EP, CargoImporter)
        reg.register(FileIconExtensionPoint, RustFileIconProvider)
        reg.register(RUN_TASK_PROVIDER_EP, RustRunTaskProvider(sdk))
        reg.register(TEST_PROVIDER_EP, RustTestProvider(sdk))
        val crates = RustCrates(sdk)
        reg.service(RUST_CRATES, ServiceScopeLevel.APPLICATION) { crates }
        reg.register(UI_ACTION_EP, RustCratesAction(crates))
    }

    companion object {
        const val LANGUAGE = "rust"
    }
}

/** How a Rust file looks before rust-analyzer's colours arrive. */
class RustUiPlugin : UiPlugin {
    override val id = "dev.codeassist.rust"

    override fun contribute(ui: UiRegistration) {
        RustColors.attributes.forEach(ui::colorAttribute)
        ui.editorLanguage(
            EditorLanguage(
                id = RustPlugin.LANGUAGE,
                suffixes = RustFileIcons.SUFFIXES,
                syntax = SyntaxStyle.C_FAMILY,
                keywords = KEYWORDS,
                lineComment = "//",
                blockCommentOpen = "/" + "*",
                blockCommentClose = "*" + "/",
            )
        )
        ui.fileIcon(FileIcon(RustFileIcons.RUST, RustFileIcons.SUFFIXES, badge = "R", color = 0xFFDEA584))
        ui.screen(Screen(RustCratesAction.SCREEN, "Rust crates") { CratesScreen(it) })
    }

    private companion object {
        val KEYWORDS = setOf(
            "as", "async", "await", "bool", "break", "char", "const", "continue", "crate", "dyn", "else", "enum", "extern", "f32",
            "f64", "false", "fn", "for", "i128", "i16", "i32", "i64", "i8", "if", "impl", "in", "isize", "let", "loop", "match",
            "mod", "move", "mut", "pub", "ref", "return", "self", "Self", "static", "str", "struct", "super", "trait", "true",
            "type", "u128", "u16", "u32", "u64", "u8", "union", "unsafe", "use", "usize", "where", "while",
        )
    }
}
