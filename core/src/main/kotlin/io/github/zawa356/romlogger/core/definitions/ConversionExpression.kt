package io.github.zawa356.romlogger.core.definitions

/** Raised for malformed, oversized or non-finite conversion expressions. */
class ConversionExpressionException(message: String) : IllegalArgumentException(message)

/**
 * Safe evaluator for RomRaider-style conversion expressions over a single variable `x`.
 *
 * Grammar (recursive descent, no scripting engine, no reflection):
 * ```
 * expr    := term (('+' | '-') term)*
 * term    := unary (('*' | '/') unary)*
 * unary   := ('-' | '+') unary | power
 * power   := primary ('^' unary)?          // right associative, binds tighter than unary minus on the left
 * primary := number | 'x' | '(' expr ')'
 * number  := digits ['.' digits] | '.' digits
 * ```
 * Anything else (functions, other identifiers, parameter references such as `[P8:x]`,
 * exponent notation) is rejected. Evaluation fails when any intermediate or final result
 * is not finite (division by zero, overflow).
 */
class ConversionExpression private constructor(
    val source: String,
    private val root: Node,
    /** Other parameters the value is calculated from; only [parseCalculated] accepts any. */
    val references: List<Ref> = emptyList(),
) {
    /** `[P8:rpm]`, or `P8` with [unit] null: the value of parameter [id] in its first unit. */
    data class Ref(val id: String, val unit: String?)

    /** Evaluates a calculated parameter from the values of its [references] (same order). */
    fun evaluateCalculated(values: List<Double>): Double {
        require(values.size == references.size) { "one value per reference" }
        if (values.any { !it.isFinite() }) throw ConversionExpressionException("input is not finite")
        return root.eval(0.0, values)
    }

    /** Evaluates with the given raw value. Throws [ConversionExpressionException] if not finite. */
    fun evaluate(x: Double): Double {
        if (!x.isFinite()) throw ConversionExpressionException("input x is not finite")
        return root.eval(x, emptyList())
    }

    override fun toString(): String = "ConversionExpression($source)"
    override fun equals(other: Any?): Boolean = other is ConversionExpression && other.source == source
    override fun hashCode(): Int = source.hashCode()

    companion object {
        const val MAX_LENGTH = 256
        const val MAX_DEPTH = 32

        /** Parses [text]; throws [ConversionExpressionException] on any error. */
        fun parse(text: String): ConversionExpression {
            if (text.length > MAX_LENGTH) throw ConversionExpressionException("expression longer than $MAX_LENGTH")
            val trimmed = text.trim()
            if (trimmed.isEmpty()) throw ConversionExpressionException("empty expression")
            return ConversionExpression(trimmed, treeOf(tokenize(trimmed)))
        }

        /** Like [parse] for a `<depends>` parameter: references to [ids] instead of `x`. */
        fun parseCalculated(text: String, ids: Collection<String>): ConversionExpression {
            if (text.length > MAX_LENGTH) throw ConversionExpressionException("expression longer than $MAX_LENGTH")
            val refs = ArrayList<Ref>()
            val tokens = tokenize(text.trim(), ids, refs)
            if (refs.isEmpty() || Tok.X in tokens) throw ConversionExpressionException("not a calculated expression")
            return ConversionExpression(text.trim(), treeOf(tokens), refs)
        }

        private fun treeOf(tokens: List<Tok>): Node {
            val p = Parser(tokens)
            return p.parseExpr(0).also { p.expectEnd() }
        }

        private fun refAt(s: String, start: Int, ids: Collection<String>): Pair<Ref, Int>? {
            if (s[start] == '[') {
                val end = s.indexOf(']', start)
                val colon = s.indexOf(':', start)
                if (end < 0 || colon !in start until end) return null
                return Ref(s.substring(start + 1, colon).takeIf { it in ids } ?: return null, s.substring(colon + 1, end)) to end + 1
            }
            var end = start
            while (end < s.length && (s[end].isLetterOrDigit() || s[end] == '_')) end++
            return s.substring(start, end).takeIf { it in ids }?.let { Ref(it, null) to end }
        }

        private fun tokenize(s: String, ids: Collection<String> = emptyList(), refs: MutableList<Ref> = ArrayList()): List<Tok> {
            val out = ArrayList<Tok>()
            var i = 0
            while (i < s.length) {
                val c = s[i]
                when {
                    c == ' ' || c == '\t' -> i++
                    ids.isNotEmpty() && (c == '[' || c.isLetter()) -> {
                        val (ref, end) = refAt(s, i, ids) ?: throw ConversionExpressionException("unknown reference at $i")
                        if (ref !in refs) refs += ref
                        out += Tok.R(refs.indexOf(ref))
                        i = end
                    }
                    c == 'x' -> { out += Tok.X; i++ }
                    c in "+-*/^()" -> { out += Tok.Op(c); i++ }
                    c.isAsciiDigit() || c == '.' -> {
                        val start = i
                        while (i < s.length && s[i].isAsciiDigit()) i++
                        if (i < s.length && s[i] == '.') {
                            i++
                            val fracStart = i
                            while (i < s.length && s[i].isAsciiDigit()) i++
                            if (i == fracStart && i - 1 == start) {
                                throw ConversionExpressionException("lone '.' at $start")
                            }
                        }
                        val v = s.substring(start, i).toDoubleOrNull()
                            ?: throw ConversionExpressionException("bad number at $start")
                        if (!v.isFinite()) throw ConversionExpressionException("number out of range at $start")
                        out += Tok.N(v)
                    }
                    else -> throw ConversionExpressionException("invalid character at $i")
                }
            }
            return out
        }

        private fun Char.isAsciiDigit() = this in '0'..'9'

        /** Returns null instead of throwing. */
        fun parseOrNull(text: String): ConversionExpression? =
            try { parse(text) } catch (_: ConversionExpressionException) { null }
    }

    // --- AST ---------------------------------------------------------------------------

    private sealed class Node {
        abstract fun eval(x: Double, refs: List<Double>): Double
    }
    private class Num(val v: Double) : Node() { override fun eval(x: Double, refs: List<Double>) = v }
    private object Var : Node() { override fun eval(x: Double, refs: List<Double>) = x }
    private class RefValue(val index: Int) : Node() { override fun eval(x: Double, refs: List<Double>) = refs[index] }
    private class Neg(val a: Node) : Node() { override fun eval(x: Double, refs: List<Double>) = -a.eval(x, refs) }
    private class Bin(val op: Char, val a: Node, val b: Node) : Node() {
        override fun eval(x: Double, refs: List<Double>): Double {
            val l = a.eval(x, refs)
            val r = b.eval(x, refs)
            val v = when (op) {
                '+' -> l + r
                '-' -> l - r
                '*' -> l * r
                '/' -> {
                    if (r == 0.0) throw ConversionExpressionException("division by zero")
                    l / r
                }
                '^' -> Math.pow(l, r)
                else -> throw ConversionExpressionException("unknown operator $op")
            }
            if (!v.isFinite()) throw ConversionExpressionException("result is not finite")
            return v
        }
    }

    // --- Lexer / parser ----------------------------------------------------------------

    private sealed class Tok {
        data class N(val v: Double) : Tok()
        object X : Tok()
        data class R(val index: Int) : Tok()
        data class Op(val c: Char) : Tok()
    }

    private class Parser(val toks: List<Tok>) {
        var i = 0
        fun peek(): Tok? = toks.getOrNull(i)

        fun parseExpr(depth: Int): Node {
            checkDepth(depth)
            var left = parseTerm(depth)
            while (true) {
                val t = peek()
                if (t is Tok.Op && (t.c == '+' || t.c == '-')) { i++; left = Bin(t.c, left, parseTerm(depth)) } else break
            }
            return left
        }

        fun parseTerm(depth: Int): Node {
            var left = parseUnary(depth)
            while (true) {
                val t = peek()
                if (t is Tok.Op && (t.c == '*' || t.c == '/')) { i++; left = Bin(t.c, left, parseUnary(depth)) } else break
            }
            return left
        }

        fun parseUnary(depth: Int): Node {
            checkDepth(depth)
            val t = peek()
            if (t is Tok.Op && t.c == '-') { i++; return Neg(parseUnary(depth + 1)) }
            if (t is Tok.Op && t.c == '+') { i++; return parseUnary(depth + 1) }
            return parsePower(depth)
        }

        fun parsePower(depth: Int): Node {
            val base = parsePrimary(depth)
            val t = peek()
            if (t is Tok.Op && t.c == '^') { i++; return Bin('^', base, parseUnary(depth + 1)) }
            return base
        }

        fun parsePrimary(depth: Int): Node {
            return when (val t = peek() ?: throw ConversionExpressionException("unexpected end of expression")) {
                is Tok.N -> { i++; Num(t.v) }
                Tok.X -> { i++; Var }
                is Tok.R -> { i++; RefValue(t.index) }
                is Tok.Op -> {
                    if (t.c != '(') throw ConversionExpressionException("unexpected '${t.c}'")
                    i++
                    val inner = parseExpr(depth + 1)
                    val close = peek()
                    if (close !is Tok.Op || close.c != ')') throw ConversionExpressionException("missing ')'")
                    i++
                    inner
                }
            }
        }

        fun expectEnd() {
            if (i != toks.size) throw ConversionExpressionException("unexpected trailing input")
        }

        fun checkDepth(depth: Int) {
            if (depth > MAX_DEPTH) throw ConversionExpressionException("expression nested deeper than $MAX_DEPTH")
        }
    }

}
