package li.gkd.app.learning.provider

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import li.gkd.app.learning.CandidateException
import li.gkd.app.learning.learningProposal
import li.gkd.app.learning.learningTarget
import li.gkd.app.learning.learningValidation

/** All limits and payloads are synthetic fixtures, not production/provider defaults. No AI stub. */
class StrictProposalDecoderTest {
    private val policy = StrictProposalPolicy(20_000, 32, 2_000, 200)
    private fun decode(text: String, limits: StrictProposalPolicy = policy) =
        StrictProposalDecoder(limits).decode(text.toByteArray(Charsets.UTF_8))

    private fun rejects(text: String, code: String = "INVALID_JSON", limits: StrictProposalPolicy = policy) {
        assertEquals(code, assertFailsWith<StrictProposalException> { decode(text, limits) }.code, text)
    }

    @Test fun normalProposalUsesExistingRealCandidateCompilation() {
        val decoded = decode(learningProposal().toString())
        assertEquals(learningProposal(), decoded)
        assertEquals(64, learningValidation().validate(decoded, learningTarget()).length)
        val unknown = JsonObject(decoded + ("approved" to JsonPrimitive(true)))
        val received = decode(unknown.toString())
        assertEquals("UNKNOWN_FIELD", assertFailsWith<CandidateException> {
            learningValidation().validate(received, learningTarget())
        }.code)
    }

    @Test fun decodedDuplicateKeysFailAtEveryObjectBeforeTheirValuesAreRead() {
        for (text in listOf(
            """{"id":1,"id":2}""",
            """{"id":1,"\u0069d":2}""",
            """{"outer":{"key":1,"k\u0065y":2}}""",
            """{"items":[{"x":1,"x":false}]}""",
            """{"a":1,"\u0061":not_even_a_value}""",
            """{"😀":1,"\uD83D\uDE00":2}""",
        )) rejects(text, "DUPLICATE_JSON_KEY")
        assertEquals(2, decode("""{"a":{"x":1},"b":{"x":2}}""").size)
    }

    @Test fun fullConsumptionAndJson5FencesCommentsAreRejected() {
        for (text in listOf(
            "", " ", "{}{}", "{} trailing", "```json\n{}\n```", "{a:1}", "{'a':1}",
            "{\"a\":1,}", "{\"a\":[1,]}", "{/*comment*/}", "{} // comment", "\uFEFF{}",
            "{\"a\":True}", "{\"a\":undefined}", "{}\u000b", "{\"a\":1\u0000}",
        )) rejects(text)
        for (text in listOf("[]", "null", "true", "42", "\"object\""))
            rejects(text, "JSON_OBJECT_REQUIRED")
        assertTrue(decode(" \n\r\t{} \n\r\t").isEmpty())
    }

    @Test fun stringEscapesBracketsAndUnicodeAreData() {
        val value = decode("""{"text":"{}[],:\"\\\/\b\f\n\r\t\u0061","nested":[true,false,null,{"a":1}]}""")
        assertEquals("{}[],:\"\\/\b\u000c\n\r\ta", value.getValue("text").jsonPrimitive.content)
        assertEquals(4, value.getValue("nested").jsonArray.size)
        for (text in listOf("{\"a\":\"raw\nline\"}", """{"a":"\x41"}""",
            """{"a":"\u00xz"}""", """{"a":"\u００４１"}""", "{\"a\":\"unfinished")) rejects(text)
        // RFC8259 grammar allows escaped isolated UTF-16 surrogate code units; preserve them,
        // never replace/normalize keys (raw invalid UTF8 surrogates are rejected separately).
        assertEquals(0xd800, decode("""{"a":"\uD800"}""").getValue("a").jsonPrimitive.content.single().code)
    }

    @Test fun numericGrammarPreservesLargeNumbersWithoutDoubleCoercion() {
        for (token in listOf("0", "-0", "12", "-123", "1.5", "1e+2", "-0.03E-7",
            "123456789012345678901234567890", "1e9999")) {
            assertEquals(token, decode("{\"n\":$token}").getValue("n").jsonPrimitive.content)
        }
        for (token in listOf("NaN", "Infinity", "-Infinity", "+1", "01", "-01", ".1", "1.",
            "1e", "1e+", "--1", "0x10", "１", "1_000")) rejects("{\"n\":$token}")
    }

    @Test fun malformedUtf8IsNeverReplacementDecoded() {
        for (bytes in listOf(
            byteArrayOf(0xc0.toByte(), 0xaf.toByte()),
            byteArrayOf(0x80.toByte()),
            byteArrayOf(0xe2.toByte(), 0x82.toByte()),
            byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte()),
            byteArrayOf(0xf4.toByte(), 0x90.toByte(), 0x80.toByte(), 0x80.toByte()),
        )) {
            val input = "{\"a\":\"".toByteArray() + bytes + "\"}".toByteArray()
            assertEquals("INVALID_UTF8", assertFailsWith<StrictProposalException> {
                StrictProposalDecoder(policy).decode(input)
            }.code)
        }
    }

    @Test fun byteDepthStringAndTotalMemberLimitsHaveExactBoundaries() {
        val text = """{"a":"中"}"""
        val size = text.toByteArray(Charsets.UTF_8).size
        assertEquals("中", decode(text, policy.copy(maxBytes = size))["a"]?.jsonPrimitive?.content)
        rejects(text, "JSON_LIMIT_EXCEEDED", policy.copy(maxBytes = size - 1))
        decode("""{"a":[{}]}""", policy.copy(maxDepth = 3))
        rejects("""{"a":[{}]}""", "JSON_LIMIT_EXCEEDED", policy.copy(maxDepth = 2))
        decode("""{"abc":"xyz"}""", policy.copy(maxStringLength = 3))
        rejects("""{"abcd":0}""", "JSON_LIMIT_EXCEEDED", policy.copy(maxStringLength = 3))
        rejects("""{"a":"\u0061\u0062\u0063\u0064"}""", "JSON_LIMIT_EXCEEDED", policy.copy(maxStringLength = 3))
        decode("""{"a":[0,1]}""", policy.copy(maxMembers = 3))
        rejects("""{"a":[0,1]}""", "JSON_LIMIT_EXCEEDED", policy.copy(maxMembers = 2))
        rejects("{\"a\":\"" + "x".repeat(2_001) + "\"}", "JSON_LIMIT_EXCEEDED")
    }

    @Test fun deepInputUsesBoundedIterativeFramesAndErrorsDoNotEchoKeys() {
        val nested = "[".repeat(500) + "0" + "]".repeat(500)
        rejects("{\"a\":$nested}", "JSON_LIMIT_EXCEEDED", policy.copy(maxDepth = 20))
        // No recursion even if the caller explicitly selects a high synthetic depth budget.
        decode("{\"a\":$nested}", policy.copy(maxDepth = 501, maxMembers = 501))
        val error = assertFailsWith<StrictProposalException> {
            decode("""{"private-token":1,"private-token":2}""")
        }
        assertTrue(!error.message.orEmpty().contains("private-token"))
    }
}
