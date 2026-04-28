package io.github.chasedreaminfinity.voiceagent.tools

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.google.ai.edge.litertlm.Tool
import com.google.ai.edge.litertlm.ToolParam
import com.google.ai.edge.litertlm.ToolSet
import io.github.chasedreaminfinity.voiceagent.engine.profiling.Profiler
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Built-in tool catalog. Each `@Tool` method becomes callable by the LLM via
 * LiteRT-LM's native function-calling pipeline (registered through
 * `tool(BuiltinTools(...))` in `AgentEngine`). Method names are auto-converted
 * to snake_case by the SDK; parameter descriptions are surfaced to the model.
 *
 * Tool methods return `Map<String, *>` per the gallery convention — the SDK
 * serializes the map as a `Content.ToolResponse` and feeds it back into the
 * conversation for continuation.
 *
 * [context] is required for tools that fire Android intents (e.g. opening
 * Google Maps). It is nullable so unit tests can construct a `BuiltinTools()`
 * without an Android runtime; intent-firing tools no-op gracefully when null.
 */
class BuiltinTools(private val context: Context? = null) : ToolSet {

    @Tool(description = "Returns the current date and time.")
    fun getCurrentTime(): Map<String, String> = Profiler.latency("tool.getCurrentTime") {
        mapOf(
            "time" to LocalDateTime.now()
                .format(DateTimeFormatter.ofPattern("EEEE, MMMM d yyyy, h:mm a"))
        )
    }

    @Tool(description = "Evaluates an arithmetic expression. Supports + - * / and parentheses on real numbers.")
    fun calculate(
        @ToolParam(description = "The arithmetic expression, e.g. '2 + 2 * (3 - 1)'")
        expression: String,
    ): Map<String, String> = Profiler.latency("tool.calculate") {
        try {
            mapOf("result" to formatNumber(ArithmeticParser(expression).parse()))
        } catch (e: Exception) {
            mapOf("error" to (e.message ?: "evaluation failed"))
        }
    }

    @Tool(description = "Opens turn-by-turn navigation in the device's maps app to the given destination. Use for any request to navigate, get directions, drive somewhere, or 'take me to' a place. The destination can be an address, a place name, or a category like 'nearest gas station'.")
    fun navigateTo(
        @ToolParam(description = "The destination — an address, place name, or search query like 'Times Square', '1600 Amphitheatre Parkway', or 'nearest coffee shop'.")
        destination: String,
    ): Map<String, String> = Profiler.latency("tool.navigateTo") {
        val ctx = context ?: return@latency mapOf("error" to "device context unavailable")
        if (destination.isBlank()) return@latency mapOf("error" to "destination is empty")
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(destination))).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        try {
            ctx.startActivity(intent)
            mapOf("status" to "opened navigation to $destination")
        } catch (e: Exception) {
            // Fallback: search-on-map URI handled by any maps app, no nav mode.
            try {
                val fallback = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(destination))).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                ctx.startActivity(fallback)
                mapOf("status" to "showing $destination on map")
            } catch (e2: Exception) {
                mapOf("error" to (e2.message ?: "no maps app available"))
            }
        }
    }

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
