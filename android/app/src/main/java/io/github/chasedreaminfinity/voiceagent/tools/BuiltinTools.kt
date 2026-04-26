package io.github.chasedreaminfinity.voiceagent.tools

import io.github.chasedreaminfinity.voiceagent.engine.AgentEngine
import io.github.chasedreaminfinity.voiceagent.engine.Tool
import kotlinx.serialization.json.jsonPrimitive
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

class BuiltinTools(private val agent: AgentEngine) {

    fun register() {
        agent.registerTool(clockTool)
        agent.registerTool(calculatorTool)
    }

    private val clockTool = Tool(
        name = "get_current_time",
        description = "Returns the current date and time.",
        parametersSchema = "{}",
        handler = { _ ->
            val now = LocalDateTime.now()
            now.format(DateTimeFormatter.ofPattern("EEEE, MMMM d yyyy, h:mm a"))
        },
    )

    private val calculatorTool = Tool(
        name = "calculate",
        description = "Evaluates an arithmetic expression. Supports + - * / and parentheses on real numbers.",
        parametersSchema = """{"expression": {"type": "string", "description": "e.g. '2 + 2 * (3 - 1)'"}}""",
        handler = { args ->
            val expr = args["expression"]?.jsonPrimitive?.content ?: return@Tool "error: missing expression"
            try {
                formatNumber(ArithmeticParser(expr).parse())
            } catch (e: Exception) {
                "error: ${e.message}"
            }
        },
    )

    companion object {
        internal fun formatNumber(d: Double): String = when {
            d.isNaN() -> "NaN"
            d.isInfinite() -> if (d > 0) "Infinity" else "-Infinity"
            d == d.toLong().toDouble() -> d.toLong().toString()
            else -> d.toString()
        }
    }
}

/**
 * Minimal recursive-descent evaluator for + - * / and parentheses over Doubles.
 * Honors precedence (mul-div binds tighter than add-sub) and unary minus. Strict
 * — any trailing input or unrecognized character throws.
 */
internal class ArithmeticParser(input: String) {
    private val src = input.replace(" ", "")
    private var pos = 0

    fun parse(): Double {
        val v = parseAddSub()
        require(pos == src.length) { "unexpected character at position $pos" }
        return v
    }

    private fun parseAddSub(): Double {
        var left = parseMulDiv()
        while (pos < src.length && (src[pos] == '+' || src[pos] == '-')) {
            val op = src[pos++]
            val right = parseMulDiv()
            left = if (op == '+') left + right else left - right
        }
        return left
    }

    private fun parseMulDiv(): Double {
        var left = parseUnary()
        while (pos < src.length && (src[pos] == '*' || src[pos] == '/')) {
            val op = src[pos++]
            val right = parseUnary()
            left = if (op == '*') left * right else left / right
        }
        return left
    }

    private fun parseUnary(): Double {
        if (pos < src.length && src[pos] == '-') { pos++; return -parseUnary() }
        if (pos < src.length && src[pos] == '+') { pos++; return parseUnary() }
        return parseAtom()
    }

    private fun parseAtom(): Double {
        require(pos < src.length) { "unexpected end of expression" }
        if (src[pos] == '(') {
            pos++
            val v = parseAddSub()
            require(pos < src.length && src[pos] == ')') { "expected ')' at position $pos" }
            pos++
            return v
        }
        val start = pos
        while (pos < src.length && (src[pos].isDigit() || src[pos] == '.')) pos++
        require(pos > start) { "expected number at position $start" }
        return src.substring(start, pos).toDouble()
    }
}
