package li.gkd.app.learning.provider

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Explicit caller budgets; string length counts decoded UTF-16 code units (keys included).
 * Members counts object pairs plus array elements across the entire document.
 * Depth counts nested containers, including the root object. No production defaults.
 */
data class StrictProposalPolicy(
    val maxBytes: Int,
    val maxDepth: Int,
    val maxStringLength: Int,
    val maxMembers: Int,
) {
    init {
        require(maxBytes > 0 && maxDepth > 0 && maxStringLength > 0 && maxMembers > 0)
    }
}

/** Contains no input, key, endpoint or credential text. Offset is a UTF-16 index, not a byte index. */
class StrictProposalException(val code: String, val offset: Int) :
    Exception("$code at character $offset")

/** Strict RFC8259 object decoder, not JSON5 or a model transport.
 * Tokenizes and builds containers iteratively; duplicate decoded keys fail before map insertion
 * or reading the associated value. Number spelling is preserved without floating-point coercion.
 */
class StrictProposalDecoder(private val policy: StrictProposalPolicy) {
    fun decode(bytes: ByteArray): JsonObject {
        if (bytes.size > policy.maxBytes) throw StrictProposalException("JSON_LIMIT_EXCEEDED", 0)
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            throw StrictProposalException("INVALID_UTF8", 0)
        }
        return Parser(text, policy).parse()
    }
}

private class Parser(private val source: String, private val policy: StrictProposalPolicy) {
    private class Frame(val objectMode: Boolean) {
        val fields = linkedMapOf<String, JsonElement>()
        val keys = mutableSetOf<String>()
        val items = mutableListOf<JsonElement>()
        var key: String? = null
        // 0 initial key/value-or-end; 1 required key/value; 2 colon; 3 object value; 4 comma-or-end
        var state = 0
    }

    private var position = 0
    private var members = 0
    private val frames = mutableListOf<Frame>()
    private var root: JsonElement? = null

    fun parse(): JsonObject {
        whitespace()
        value()
        while (frames.isNotEmpty()) {
            whitespace()
            val frame = frames.last()
            when (frame.state) {
                0, 1 -> {
                    val closing = if (frame.objectMode) '}' else ']'
                    if (peek() == closing && frame.state == 0) {
                        close()
                    } else {
                        if (++members > policy.maxMembers) fail("JSON_LIMIT_EXCEEDED")
                        if (frame.objectMode) {
                            if (peek() != '"') fail()
                            val key = string()
                            if (!frame.keys.add(key)) fail("DUPLICATE_JSON_KEY")
                            frame.key = key
                            frame.state = 2
                        } else {
                            frame.state = 4
                            value()
                        }
                    }
                }
                2 -> { expect(':'); frame.state = 3 }
                3 -> { frame.state = 4; value() }
                4 -> {
                    if (peek() == (if (frame.objectMode) '}' else ']')) close()
                    else { expect(','); frame.state = 1 }
                }
            }
        }
        whitespace()
        if (position != source.length) fail()
        return root as? JsonObject ?: fail("JSON_OBJECT_REQUIRED")
    }

    private fun value() {
        whitespace()
        when (peek()) {
            '{', '[' -> {
                if (frames.size >= policy.maxDepth) fail("JSON_LIMIT_EXCEEDED")
                frames.add(Frame(source[position++] == '{'))
            }
            '"' -> accept(JsonPrimitive(string()))
            't' -> { literal("true"); accept(JsonPrimitive(true)) }
            'f' -> { literal("false"); accept(JsonPrimitive(false)) }
            'n' -> { literal("null"); accept(JsonNull) }
            '-', in '0'..'9' -> accept(number())
            else -> fail()
        }
    }

    private fun close() {
        position++
        val frame = frames.removeAt(frames.lastIndex)
        accept(if (frame.objectMode) JsonObject(frame.fields) else JsonArray(frame.items))
    }

    private fun accept(value: JsonElement) {
        if (frames.isEmpty()) root = value
        else {
            val parent = frames.last()
            if (parent.objectMode) {
                parent.fields[checkNotNull(parent.key)] = value
                parent.key = null
            } else parent.items.add(value)
        }
    }

    private fun string(): String {
        expect('"')
        val result = StringBuilder()
        while (true) {
            if (position >= source.length) fail()
            val char = source[position++]
            if (char == '"') return result.toString()
            val decoded = if (char == '\\') {
                if (position >= source.length) fail()
                when (val escaped = source[position++]) {
                    '"', '\\', '/' -> escaped
                    'b' -> '\b'
                    'f' -> '\u000c'
                    'n' -> '\n'
                    'r' -> '\r'
                    't' -> '\t'
                    'u' -> {
                        var code = 0
                        repeat(4) {
                            val hex = if (position < source.length) source[position++] else fail()
                            val digit = when (hex) {
                                in '0'..'9' -> hex - '0'
                                in 'a'..'f' -> hex - 'a' + 10
                                in 'A'..'F' -> hex - 'A' + 10
                                else -> fail()
                            }
                            code = code * 16 + digit
                        }
                        code.toChar()
                    }
                    else -> fail()
                }
            } else {
                if (char < ' ') fail()
                char
            }
            if (result.length >= policy.maxStringLength) fail("JSON_LIMIT_EXCEEDED")
            result.append(decoded)
        }
    }

    private fun number(): JsonElement {
        val start = position
        if (peek() == '-') position++
        if (peek() == '0') position++
        else {
            if (peek() !in '1'..'9') fail()
            while (peek() in '0'..'9') position++
        }
        if (peek() == '.') {
            position++
            digits()
        }
        if (peek() == 'e' || peek() == 'E') {
            position++
            if (peek() == '+' || peek() == '-') position++
            digits()
        }
        // Only this already grammar-checked scalar goes through the existing JSON library.
        // It preserves arbitrary JSON numeric spelling, not Double/NaN/Infinity conversion.
        return Json.parseToJsonElement(source.substring(start, position))
    }

    private fun digits() {
        if (peek() !in '0'..'9') fail()
        while (peek() in '0'..'9') position++
    }

    private fun literal(value: String) {
        if (!source.startsWith(value, position)) fail()
        position += value.length
    }

    private fun whitespace() {
        while (peek() == ' ' || peek() == '\t' || peek() == '\r' || peek() == '\n') position++
    }

    private fun expect(char: Char) {
        if (peek() != char) fail()
        position++
    }

    private fun peek(): Char = source.getOrNull(position) ?: '\u0000'
    private fun fail(code: String = "INVALID_JSON"): Nothing = throw StrictProposalException(code, position)
}
