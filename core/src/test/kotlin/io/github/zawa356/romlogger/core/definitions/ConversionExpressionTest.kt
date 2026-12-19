package io.github.zawa356.romlogger.core.definitions

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ConversionExpressionTest {
    private fun eval(e: String, x: Double) = ConversionExpression.parse(e).evaluate(x)

    @Test fun precedenceAndAssociativity() {
        assertEquals(7.0, eval("1+2*3", 0.0))
        assertEquals(9.0, eval("(1+2)*3", 0.0))
        assertEquals(1.0, eval("8/4/2", 0.0))
        assertEquals(4.0, eval("10-4-2", 0.0))
        assertEquals(-4.0, eval("-x^2", 2.0))
        assertEquals(512.0, eval("2^3^2", 0.0))
        assertEquals(0.5, eval("2^-1", 0.0))
        assertEquals(6.0, eval("--x*3", 2.0))
    }

    @Test fun typicalConversions() {
        assertEquals(1000.0, eval("x/4", 4000.0))
        assertEquals(50.0, eval("x-40", 90.0))
        assertEquals(212.0, eval("32+9*(x-40)/5", 140.0))
        assertEquals(12.5, eval("x*.1 + .5", 120.0))
        assertEquals(14.7, eval("(x*0.0078125)*14.7", 128.0), 1e-9)
    }

    @Test fun divisionByZeroAndOverflowAreErrors() {
        assertFailsWith<ConversionExpressionException> { eval("1/x", 0.0) }
        assertFailsWith<ConversionExpressionException> { eval("x/(x-x)", 3.0) }
        assertFailsWith<ConversionExpressionException> { eval("x^1000", 1e10) }
        assertFailsWith<ConversionExpressionException> { eval("x", Double.NaN) }
    }

    @Test fun invalidInputRejected() {
        for (bad in listOf("", "  ", "x+", "*x", "(x", "x)", "1.2.3", ".", "y", "X", "sin(x)",
                "[P8:rpm]*2", "1e3", "x;x", "java.lang.System.exit(0)", "x % 2", "x,1", "()")) {
            assertFailsWith<ConversionExpressionException>(bad) { ConversionExpression.parse(bad) }
            assertNull(ConversionExpression.parseOrNull(bad))
        }
    }

    @Test fun lengthAndDepthLimits() {
        assertFailsWith<ConversionExpressionException> { ConversionExpression.parse("x+".repeat(200) + "x") }
        assertFailsWith<ConversionExpressionException> { ConversionExpression.parse("(".repeat(40) + "x" + ")".repeat(40)) }
        assertFailsWith<ConversionExpressionException> { ConversionExpression.parse("-".repeat(60) + "x") }
        assertEquals(1.0, eval("(".repeat(20) + "x" + ")".repeat(20), 1.0))
    }
}
