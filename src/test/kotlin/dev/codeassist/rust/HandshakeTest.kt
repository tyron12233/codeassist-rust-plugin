package dev.codeassist.rust

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream

class HandshakeTest {
    private val request = """{"id":1,"params":{"rootPath":"/sd/é","capabilities":{"textDocument":{"diagnostic":{},"hover":{}}}}}"""
    private val answer = """{"id":1,"result":{"capabilities":{"diagnosticProvider":{"x":"é"},"hoverProvider":true}}}"""
    private val next = """{"params":{"capabilities":{"textDocument":{"diagnostic":{}}}},"result":{"capabilities":{"diagnosticProvider":{}}}}"""
    private fun frame(body: String) = "Content-Length: ${body.toByteArray().size}\r\n\r\n$body"

    /** The first message of [text], checked to be framed right and followed by [next] untouched. */
    private fun first(text: String): JSONObject {
        assertTrue(text.endsWith(frame(next)))
        val message = text.removeSuffix(frame(next))
        val body = message.substringAfter("\r\n\r\n")
        assertEquals(frame(body), message)
        return JSONObject(body)
    }

    @Test fun theRequestNoLongerOffersToPull() {
        for (chunk in listOf(1, 7, 10_000)) {
            val sink = ByteArrayOutputStream()
            val out = Handshake.toServer(sink)
            (frame(request) + frame(next)).toByteArray().toList().chunked(chunk).forEach { out.write(it.toByteArray()) }
            val params = first(sink.toString("UTF-8")).getJSONObject("params")
            assertEquals("/sd/é", params.getString("rootPath"))
            val documents = params.getJSONObject("capabilities").getJSONObject("textDocument")
            assertFalse(documents.has("diagnostic")); assertTrue(documents.has("hover"))
        }
    }

    @Test fun theAnswerNoLongerOffersToBeAsked() {
        for (chunk in listOf(1, 7, 10_000)) {
            val slow = object : FilterInputStream(ByteArrayInputStream((frame(answer) + frame(next)).toByteArray())) {
                override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, chunk))
            }
            val capabilities = first(String(Handshake.fromServer(slow).readBytes())).getJSONObject("result").getJSONObject("capabilities")
            assertFalse(capabilities.has("diagnosticProvider")); assertTrue(capabilities.getBoolean("hoverProvider"))
        }
    }

    @Test fun aMessageItDoesNotKnowIsLeftAlone() {
        val sink = ByteArrayOutputStream()
        Handshake.toServer(sink).write(frame("[1]").toByteArray())
        assertEquals(frame("[1]"), sink.toString("UTF-8"))
    }

    @Test fun rustAnalyzerIsAskedForEveryToken() {
        val asked = JSONObject(request).apply {
            getJSONObject("params").getJSONObject("capabilities").getJSONObject("textDocument")
                .put("semanticTokens", JSONObject().put("augmentsSyntaxTokens", true).put("formats", listOf("relative")))
        }
        val sink = ByteArrayOutputStream()
        Handshake.toServer(sink).write((frame("$asked") + frame(next)).toByteArray())
        val tokens = first(sink.toString("UTF-8")).getJSONObject("params").getJSONObject("capabilities")
            .getJSONObject("textDocument").getJSONObject("semanticTokens")
        assertFalse(tokens.getBoolean("augmentsSyntaxTokens")); assertTrue(tokens.has("formats"))
    }

    @Test fun everyTokenTypeHasAColor() {
        // rust-analyzer 1.100.1's legend. A token's type is its place in it, so the order has to stay.
        val legend = ("comment decorator enumMember enum function interface keyword macro method namespace number operator parameter " +
            "property string struct typeParameter variable type label angle arithmetic attributeBracket attribute bitwise boolean brace " +
            "bracket builtinAttribute builtinType character colon comma comparison constParameter const deriveHelper derive dot " +
            "escapeSequence formatSpecifier generic invalidEscapeSequence lifetime logical macroBang negation parenthesis procMacro " +
            "punctuation selfKeyword selfTypeKeyword semicolon static toolModule typeAlias union unresolvedReference").split(' ')
        val capabilities = JSONObject().put("semanticTokensProvider", JSONObject().put("legend", JSONObject().put("tokenTypes", legend)))
        val told = "${JSONObject().put("result", JSONObject().put("capabilities", capabilities))}"
        val types = first(String(Handshake.fromServer((frame(told) + frame(next)).byteInputStream()).readBytes())).getJSONObject("result")
            .getJSONObject("capabilities").getJSONObject("semanticTokensProvider").getJSONObject("legend").getJSONArray("tokenTypes")
        assertEquals(legend.map(RustColors::kindOf), (0 until types.length()).map(types::getString))
        val known = setOf(
            "namespace", "type", "struct", "enum", "interface", "typeParameter", "parameter", "variable", "property", "enumMember",
            "function", "method", "macro", "keyword", "decorator", "constant", "label", "stringEscape", "stringTemplateEntry", "punctuation",
        ) + RustColors.attributes.map { it.key }
        assertEquals(setOf("generic", "unresolvedReference"), legend.filter { RustColors.kindOf(it) !in known }.toSet())
    }
}
