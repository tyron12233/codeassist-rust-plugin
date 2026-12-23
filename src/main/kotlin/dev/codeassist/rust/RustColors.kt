package dev.codeassist.rust

import dev.ide.plugin.ui.ColorAttribute
import dev.ide.plugin.ui.ColorAttributeKeys

/** How what rust-analyzer calls a token becomes a color. */
internal object RustColors {
    private const val LIFETIME = "rust.lifetime"
    private const val STRING = "rust.string"
    private const val NUMBER = "rust.number"
    private const val COMMENT = "rust.comment"

    /** The IDE colors a token whose type it does not know by the attribute of that name. */
    val attributes = listOf(
        ColorAttribute(LIFETIME, "Lifetime", "Rust", ColorAttributeKeys.LABEL),
        ColorAttribute(STRING, "String and character", "Rust", ColorAttributeKeys.STRING),
        ColorAttribute(NUMBER, "Number", "Rust", ColorAttributeKeys.NUMBER),
        ColorAttribute(COMMENT, "Comment", "Rust", ColorAttributeKeys.COMMENT),
    )

    /** The type the IDE is told for rust-analyzer's [type]: one it has a color for. */
    fun kindOf(type: String): String = when (type) {
        "lifetime" -> LIFETIME
        "string", "character" -> STRING
        "number" -> NUMBER
        "comment" -> COMMENT
        "escapeSequence", "invalidEscapeSequence" -> "stringEscape"
        "formatSpecifier" -> "stringTemplateEntry"
        "boolean", "builtinType", "selfKeyword", "selfTypeKeyword" -> "keyword"
        "const", "static" -> "constant"
        "constParameter" -> "typeParameter"
        "typeAlias", "union" -> "struct"
        "macroBang", "procMacro" -> "macro"
        "attribute", "attributeBracket", "builtinAttribute", "derive", "deriveHelper", "toolModule" -> "decorator"
        "operator", "punctuation", "angle", "arithmetic", "bitwise", "brace", "bracket", "colon", "comma", "comparison", "dot",
        "logical", "negation", "parenthesis", "semicolon" -> ColorAttributeKeys.PUNCTUATION
        else -> type
    }
}
