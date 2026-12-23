package dev.codeassist.rust

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream

class PushedDiagnosticsTest {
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
            val out = PushedDiagnostics.toServer(sink)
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
            val capabilities = first(String(PushedDiagnostics.fromServer(slow).readBytes())).getJSONObject("result").getJSONObject("capabilities")
            assertFalse(capabilities.has("diagnosticProvider")); assertTrue(capabilities.getBoolean("hoverProvider"))
        }
    }

    @Test fun aMessageItDoesNotKnowIsLeftAlone() {
        val sink = ByteArrayOutputStream()
        PushedDiagnostics.toServer(sink).write(frame("[1]").toByteArray())
        assertEquals(frame("[1]"), sink.toString("UTF-8"))
    }
}
