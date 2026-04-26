package io.github.chasedreaminfinity.voiceagent.tools

import org.junit.Assert.*
import org.junit.Test

class ArithmeticParserTest {

    private fun eval(s: String): Double = ArithmeticParser(s).parse()

    @Test fun `single number`() = assertEquals(42.0, eval("42"), 0.0)
    @Test fun `addition`() = assertEquals(5.0, eval("2+3"), 0.0)
    @Test fun `subtraction`() = assertEquals(-1.0, eval("2-3"), 0.0)
    @Test fun `multiplication`() = assertEquals(6.0, eval("2*3"), 0.0)
    @Test fun `division`() = assertEquals(2.5, eval("5/2"), 0.0)

    @Test fun `precedence — mul binds tighter than add`() =
        assertEquals(7.0, eval("1 + 2*3"), 0.0)

    @Test fun `mixed plus minus left-associative`() =
        assertEquals(4.0, eval("3 - 1 + 2"), 0.0)  // (3-1)+2, NOT 3-(1+2). Old impl returned 0.

    @Test fun `mixed mul div left-associative`() =
        assertEquals(3.0, eval("12 / 2 / 2"), 0.0)  // (12/2)/2

    @Test fun `parentheses override precedence`() =
        assertEquals(9.0, eval("(1+2)*3"), 0.0)

    @Test fun `nested parentheses`() =
        assertEquals(14.0, eval("2 * (3 + (1 + 3))"), 0.0)

    @Test fun `unary minus`() = assertEquals(-5.0, eval("-5"), 0.0)
    @Test fun `unary minus in expression`() = assertEquals(1.0, eval("3 + -2"), 0.0)
    @Test fun `decimal numbers`() = assertEquals(3.14, eval("3.14"), 0.0)

    @Test(expected = IllegalArgumentException::class)
    fun `trailing garbage rejected`() { eval("2+3 abc") }

    @Test(expected = IllegalArgumentException::class)
    fun `unbalanced parens rejected`() { eval("(2+3") }

    @Test(expected = IllegalArgumentException::class)
    fun `empty rejected`() { eval("") }

    @Test fun `formatNumber drops trailing zeros for integer values`() {
        assertEquals("4", BuiltinTools.formatNumber(4.0))
        assertEquals("3.14", BuiltinTools.formatNumber(3.14))
        assertEquals("-7", BuiltinTools.formatNumber(-7.0))
    }
}

class BuiltinToolsTest {

    private val tools = BuiltinTools()

    @Test
    fun `getCurrentTime returns a non-empty time string`() {
        val result = tools.getCurrentTime()
        val time = result["time"]
        assertNotNull(time)
        assertTrue("expected formatted time, got '$time'", time!!.length > 5)
    }

    @Test
    fun `calculate returns the arithmetic result`() {
        assertEquals(mapOf("result" to "96"), tools.calculate("12 * (3 + 5)"))
        assertEquals(mapOf("result" to "7"), tools.calculate("1 + 2*3"))
    }

    @Test
    fun `calculate returns an error map for invalid input`() {
        val result = tools.calculate("2 + abc")
        assertTrue("expected error key, got $result", result.containsKey("error"))
    }
}
