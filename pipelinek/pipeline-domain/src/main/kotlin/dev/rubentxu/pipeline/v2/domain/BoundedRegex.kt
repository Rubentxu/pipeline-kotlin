package dev.rubentxu.pipeline.v2.domain

/**
 * The bounded regular-expression dialect a parameter constraint may use.
 *
 * ## Guarantee
 *
 * A pattern is accepted only when it belongs to a closed dialect, and a value is matched IN
 * FULL: the whole value is consumed, never a substring of it. The dialect is evaluated by a
 * product-owned NFA simulation, so the answer is deterministic across runtimes and the time is
 * linear in the value and in the compiled expression; there is no backtracking.
 *
 * ## The dialect
 *
 * - Literals, `.` (any Unicode code point except the four line terminators U+000A, U+000D,
 *   U+2028 and U+2029), alternation `|` and capturing groups `(...)`.
 * - Quantifiers `*`, `+`, `?`, `{m}`, `{m,}` and `{m,n}`, greedy only. Every bound is at
 *   most [MAX_REPETITION].
 * - Character classes `[...]` and `[^...]` with literal code points, ranges `a-z`, and the
 *   shorthand classes `\d \D \w \W \s \S`; the ASCII sets are `\d` = the ten digits and
 *   `\w` = ASCII letters, ASCII digits and the underscore, and `\s` is the ECMAScript
 *   white-space set (U+0009..U+000D, U+0020, U+00A0, U+1680, U+2000..U+200A, U+2028, U+2029,
 *   U+202F, U+205F, U+3000 and U+FEFF). Inside a class a negated shorthand is refused; write
 *   the negation on the class. A hyphen is a range separator unless it is the first or the
 *   last item or is escaped as `\-`; `]` and `[` are escaped.
 * - Escapes `\n`, `\r`, `\t`, the escaped metacharacters `\\ \/ \( \) \[ \] \{ \} \. \+ \*
 *   \? \| \^ \$`, and `\-` only inside a character class (outside a class a hyphen is a
 *   literal and the escape is refused).
 * - A leading `^` and a trailing `$` are accepted and redundant under full-match semantics;
 *   anchors anywhere else are refused.
 * - A pattern is at most [MAX_PATTERN_LENGTH] Unicode code points and its compiled expression
 *   is at most a bounded number of states.
 *
 * ## What is outside the dialect
 *
 * Backreferences, lookaround, non-capturing or named groups, inline flags, lazy or possessive
 * quantifiers, nested character classes, character-class intersection, Unicode property
 * escapes and any escape not listed above are refused rather than interpreted.
 *
 * ## Parity with other runtimes
 *
 * Every accepted pattern is also a valid ECMAScript regular expression when evaluated with the
 * Unicode flag (`u`), and matches the same values there as the code-point semantics stated
 * here: the fixture declares `unicodeFlag: true` and a client reproduces its rows with that
 * flag. The repository publishes the fixture file
 * `pipelinek/contract/parameter-constraint-fixtures.json`: each entry names a pattern, whether
 * it is inside the dialect and the values it accepts and refuses. A client that implements
 * the grammar stated here reproduces those answers.
 */
object BoundedRegex {

    /** The largest declared pattern the dialect admits, counted in Unicode code points. */
    const val MAX_PATTERN_LENGTH: Int = 256

    /** The largest bound a counted quantifier may name. */
    const val MAX_REPETITION: Int = 100

    /**
     * Why [pattern] is outside this dialect, or null when it belongs to it.
     *
     * The check parses and compiles the expression without evaluating it, so a pattern that
     * answers null is one [matches] and [anchored] accept.
     */
    fun refusalOf(pattern: String): String? = try {
        RegexDialect.parse(pattern)
        null
    } catch (refusal: RegexDialectRefusal) {
        refusal.why
    }

    /**
     * Whether [pattern] matches [value] in full.
     *
     * @throws IllegalArgumentException when [pattern] is outside the dialect; a caller that
     *   judges a declaration with [refusalOf] before it checks values never reaches that.
     */
    fun matches(pattern: String, value: String): Boolean = compileOrRefuse(pattern).matches(value)

    /**
     * [pattern] rewritten for a JSON Schema consumer whose `pattern` matches a substring.
     *
     * The dialect matches in full while JSON Schema's `pattern` is a search, so the answer
     * anchors the expression with `^(?:...)$` around [pattern] with its redundant outer anchors
     * removed. It is an ECMAScript regular expression meant to be evaluated with the Unicode flag
     * (`u`): with that flag its character classes, `.` and `\s` match the code-point semantics
     * stated here, and the anchors make it a full match there too.
     *
     * @throws IllegalArgumentException when [pattern] is outside the dialect.
     */
    fun anchored(pattern: String): String {
        refusalOf(pattern)?.let { reason ->
            throw IllegalArgumentException("the pattern is outside the bounded regex dialect: " + reason)
        }
        return "^(?:" + coreOf(pattern) + ")\$"
    }

    private fun compileOrRefuse(pattern: String): CompiledPattern =
        try {
            RegexDialect.parse(pattern)
        } catch (refusal: RegexDialectRefusal) {
            throw IllegalArgumentException(
                "the pattern is outside the bounded regex dialect: " + refusal.why,
            )
        }
}

/**
 * The declared pattern without its optional outer anchors.
 *
 * A leading `^` and a trailing unescaped `$` are redundant when a match consumes the whole
 * value, so both the parser and the JSON Schema projection read the same core.
 */
private fun coreOf(pattern: String): String {
    var start = 0
    var end = pattern.length
    if (start < end && pattern[start] == '^') start += 1
    if (end > start && pattern[end - 1] == '$' && !isEscapedAt(pattern, end - 1)) end -= 1
    return pattern.substring(start, end)
}

private fun isEscapedAt(pattern: String, index: Int): Boolean {
    var backslashes = 0
    var cursor = index - 1
    while (cursor >= 0 && pattern[cursor] == '\\') {
        backslashes += 1
        cursor -= 1
    }
    return backslashes % 2 == 1
}

private object RegexDialect {
    fun parse(pattern: String): CompiledPattern {
        if (pattern.codePointCount(0, pattern.length) > BoundedRegex.MAX_PATTERN_LENGTH) {
            throw RegexDialectRefusal(
                "the pattern is longer than " + BoundedRegex.MAX_PATTERN_LENGTH + " code points",
            )
        }
        val node = RegexParser(coreOf(pattern)).parse()
        return NfaCompiler().compile(node)
    }
}

private sealed interface RegexNode
private data class LiteralNode(val codePoint: Int) : RegexNode
private data class ClassNode(val set: CharSet) : RegexNode
private data class SequenceNode(val parts: List<RegexNode>) : RegexNode
private data class ChoiceNode(val alternatives: List<RegexNode>) : RegexNode
private data class RepeatNode(val node: RegexNode, val min: Int, val max: Int?) : RegexNode

private sealed interface ClassItem
private data class LiteralItem(val codePoint: Int) : ClassItem
private data class SetItem(val set: CharSet) : ClassItem

private class CharSet(val ranges: List<IntRange>, val negated: Boolean) {
    fun matches(codePoint: Int): Boolean {
        for (range in ranges) {
            if (codePoint in range) return !negated
        }
        return negated
    }

    fun complement(): CharSet = CharSet(ranges, !negated)
}

private val DIGIT_SET = CharSet(listOf(48..57), negated = false)
private val WORD_SET = CharSet(listOf(48..57, 65..90, 95..95, 97..122), negated = false)
private val SPACE_SET = CharSet(
    listOf(
        9..13,
        32..32,
        0xA0..0xA0,
        0x1680..0x1680,
        0x2000..0x200A,
        0x2028..0x2029,
        0x202F..0x202F,
        0x205F..0x205F,
        0x3000..0x3000,
        0xFEFF..0xFEFF,
    ),
    negated = false,
)
private val DOT_SET = CharSet(listOf(10..10, 13..13, 0x2028..0x2028, 0x2029..0x2029), negated = true)
private const val MAX_STATES = 2048
private const val ESCAPABLE = "\\/()[]{}.+*?|^$"

private class RegexParser(private val source: String) {
    private var pos: Int = 0

    fun parse(): RegexNode {
        val node = parseAlternation(inGroup = false)
        if (hasMore()) {
            fail("unexpected '" + String(Character.toChars(peekCodePoint())) + "' at position " + pos)
        }
        return node
    }

    private fun parseAlternation(inGroup: Boolean): RegexNode {
        val alternatives = ArrayList<RegexNode>()
        alternatives.add(parseSequence(inGroup))
        while (hasMore() && peekCodePoint() == '|'.code) {
            takeCodePoint()
            alternatives.add(parseSequence(inGroup))
        }
        return if (alternatives.size == 1) alternatives[0] else ChoiceNode(alternatives)
    }

    private fun parseSequence(inGroup: Boolean): RegexNode {
        val parts = ArrayList<RegexNode>()
        while (hasMore()) {
            val cp = peekCodePoint()
            if (cp == '|'.code) break
            if (cp == ')'.code) {
                if (!inGroup) fail("an unmatched ')' closes nothing")
                break
            }
            parts.add(parseRepeat())
        }
        return if (parts.size == 1) parts[0] else SequenceNode(parts)
    }

    private fun parseRepeat(): RegexNode {
        val atom = parseAtom()
        val bounds = parseQuantifier() ?: return atom
        val next = peekCodePoint()
        if (next == '*'.code || next == '+'.code || next == '?'.code || next == '{'.code) {
            fail(
                "a quantifier cannot follow another quantifier; lazy and possessive forms are " +
                    "not part of the dialect",
            )
        }
        return RepeatNode(atom, bounds.first, bounds.second)
    }

    private fun parseQuantifier(): Pair<Int, Int?>? {
        val cp = peekCodePoint()
        return when (cp) {
            '*'.code -> {
                takeCodePoint()
                0 to null
            }
            '+'.code -> {
                takeCodePoint()
                1 to null
            }
            '?'.code -> {
                takeCodePoint()
                0 to 1
            }
            '{'.code -> parseCountedQuantifier()
            else -> null
        }
    }

    private fun parseCountedQuantifier(): Pair<Int, Int?> {
        takeCodePoint()
        val min = parseBound() ?: fail("'{' must start a repetition count; escape it as a literal brace")
        var max: Int? = min
        if (hasMore() && peekCodePoint() == ','.code) {
            takeCodePoint()
            max = if (hasMore() && peekCodePoint() == '}'.code) {
                null
            } else {
                parseBound() ?: fail("the upper bound of a repetition must be a number or be absent")
            }
        }
        if (!hasMore() || peekCodePoint() != '}'.code) fail("the repetition count is not closed with '}'")
        takeCodePoint()
        if (max != null && max < min) {
            fail("the repetition upper bound " + max + " is smaller than the lower bound " + min)
        }
        return min to max
    }

    private fun parseBound(): Int? {
        var value = 0
        var digits = 0
        while (hasMore()) {
            val cp = peekCodePoint()
            if (cp < '0'.code || cp > '9'.code) break
            takeCodePoint()
            value = value * 10 + (cp - '0'.code)
            digits += 1
            if (value > BoundedRegex.MAX_REPETITION) {
                fail("a repetition bound may not exceed " + BoundedRegex.MAX_REPETITION)
            }
        }
        return if (digits == 0) null else value
    }

    private fun parseAtom(): RegexNode {
        val cp = takeCodePoint()
        return when (cp) {
            '('.code -> parseGroup()
            '['.code -> parseClass()
            '.'.code -> ClassNode(DOT_SET)
            '\\'.code -> {
                val item = parseEscape(inClass = false)
                when (item) {
                    is LiteralItem -> LiteralNode(item.codePoint)
                    is SetItem -> ClassNode(item.set)
                }
            }
            '*'.code, '+'.code, '?'.code, '{'.code -> fail("a quantifier has nothing to repeat")
            '^'.code, '$'.code -> fail(
                "anchors are accepted only at the start and at the end of the pattern; " +
                    "the dialect already matches in full",
            )
            ']'.code, '}'.code -> fail("'" + cp.toChar() + "' must be escaped to be matched literally")
            else -> LiteralNode(cp)
        }
    }

    private fun parseGroup(): RegexNode {
        if (hasMore() && peekCodePoint() == '?'.code) {
            fail(
                "special groups (non-capturing, lookaround, flags and named groups) are not " +
                    "part of the dialect",
            )
        }
        val inner = parseAlternation(inGroup = true)
        if (!hasMore() || peekCodePoint() != ')'.code) fail("the group opened with '(' is not closed")
        takeCodePoint()
        return inner
    }

    private fun parseEscape(inClass: Boolean): ClassItem {
        if (!hasMore()) fail("a backslash at the end of the pattern is not an escape")
        val cp = takeCodePoint()
        return when (cp) {
            'd'.code -> SetItem(DIGIT_SET)
            'D'.code -> SetItem(DIGIT_SET.complement())
            'w'.code -> SetItem(WORD_SET)
            'W'.code -> SetItem(WORD_SET.complement())
            's'.code -> SetItem(SPACE_SET)
            'S'.code -> SetItem(SPACE_SET.complement())
            'n'.code -> LiteralItem(10)
            'r'.code -> LiteralItem(13)
            't'.code -> LiteralItem(9)
            '-'.code -> {
                if (!inClass) {
                    fail("the escape '\\-' is accepted only inside a character class; a hyphen outside a class is matched literally")
                }
                LiteralItem(45)
            }
            else -> {
                if (cp > 127 || ESCAPABLE.indexOf(cp.toChar()) < 0) {
                    fail("the escape '\\" + String(Character.toChars(cp)) + "' is outside the dialect")
                }
                LiteralItem(cp)
            }
        }
    }

    private fun parseClass(): RegexNode {
        var negated = false
        if (hasMore() && peekCodePoint() == '^'.code) {
            negated = true
            takeCodePoint()
        }
        val ranges = ArrayList<IntRange>()
        var first = true
        var items = 0
        while (true) {
            if (!hasMore()) fail("the character class opened with '[' is not closed")
            val cp = peekCodePoint()
            if (cp == ']'.code) break
            if (cp == '-'.code) {
                if (first || peekCodePointAfterCurrent() == ']'.code) {
                    takeCodePoint()
                    ranges.add(45..45)
                    items += 1
                    first = false
                    continue
                }
                fail("an unescaped hyphen separates a range; put it first or last in the class or escape it as '\\-'")
            }
            val item = parseClassItem()
            first = false
            when (item) {
                is SetItem -> {
                    if (item.set.negated) {
                        fail(
                            "a negated shorthand class is not allowed inside a character class; " +
                                "negate the class instead",
                        )
                    }
                    ranges.addAll(item.set.ranges)
                    items += 1
                }
                is LiteralItem -> {
                    val low = item.codePoint
                    if (hasMore() && peekCodePoint() == '-'.code) {
                        val afterHyphen = peekCodePointAfterCurrent()
                        if (afterHyphen < 0) fail("the character class opened with '[' is not closed")
                        if (afterHyphen != ']'.code) {
                            takeCodePoint()
                            val high = parseRangeEnd()
                            if (low > high) fail("the character range is reversed")
                            ranges.add(low..high)
                            items += 1
                            continue
                        }
                    }
                    ranges.add(low..low)
                    items += 1
                }
            }
        }
        takeCodePoint()
        if (items == 0) fail("a character class cannot be empty")
        return ClassNode(CharSet(ranges, negated))
    }

    private fun parseClassItem(): ClassItem {
        val cp = takeCodePoint()
        return when (cp) {
            '\\'.code -> parseEscape(inClass = true)
            '['.code -> fail("a character class cannot contain another class; escape '[' to match it literally")
            '-'.code -> fail("an unescaped hyphen separates a range; put it first or last in the class or escape it as '\\-'")
            ']'.code -> fail("a character class ended where an item was expected")
            else -> LiteralItem(cp)
        }
    }

    private fun parseRangeEnd(): Int {
        val item = parseClassItem()
        return when (item) {
            is LiteralItem -> item.codePoint
            is SetItem -> fail("a range endpoint must be a single character")
        }
    }

    private fun peekCodePointAfterCurrent(): Int {
        val cp = peekCodePoint()
        if (cp < 0) return -1
        val next = pos + Character.charCount(cp)
        return if (next < source.length) source.codePointAt(next) else -1
    }

    private fun hasMore(): Boolean = pos < source.length
    private fun peekCodePoint(): Int = if (pos < source.length) source.codePointAt(pos) else -1
    private fun takeCodePoint(): Int {
        val cp = source.codePointAt(pos)
        pos += Character.charCount(cp)
        return cp
    }

    private fun fail(message: String): Nothing = throw RegexDialectRefusal(message)
}

private data class Fragment(val start: Int, val end: Int)
private class Transition(val set: CharSet, val to: Int)

private class NfaCompiler {
    private val epsilon = ArrayList<MutableList<Int>>()
    private val transitions = ArrayList<MutableList<Transition>>()

    fun compile(node: RegexNode): CompiledPattern {
        val fragment = compileNode(node)
        return CompiledPattern(epsilon, transitions, fragment.start, fragment.end)
    }

    private fun compileNode(node: RegexNode): Fragment = when (node) {
        is LiteralNode -> symbolFragment(CharSet(listOf(node.codePoint..node.codePoint), negated = false))
        is ClassNode -> symbolFragment(node.set)
        is SequenceNode -> sequenceFragment(node.parts)
        is ChoiceNode -> choiceFragment(node.alternatives)
        is RepeatNode -> repeatFragment(node)
    }

    private fun epsilonFragment(): Fragment {
        val start = newState()
        val end = newState()
        connect(start, end)
        return Fragment(start, end)
    }

    private fun symbolFragment(set: CharSet): Fragment {
        val start = newState()
        val end = newState()
        transitions[start].add(Transition(set, end))
        return Fragment(start, end)
    }

    private fun sequenceFragment(parts: List<RegexNode>): Fragment {
        if (parts.isEmpty()) return epsilonFragment()
        val first = compileNode(parts[0])
        var end = first.end
        for (index in 1 until parts.size) {
            val next = compileNode(parts[index])
            connect(end, next.start)
            end = next.end
        }
        return Fragment(first.start, end)
    }

    private fun choiceFragment(alternatives: List<RegexNode>): Fragment {
        val start = newState()
        val end = newState()
        for (alternative in alternatives) {
            val branch = compileNode(alternative)
            connect(start, branch.start)
            connect(branch.end, end)
        }
        return Fragment(start, end)
    }

    private fun repeatFragment(node: RepeatNode): Fragment {
        val start = newState()
        var cursor = start
        repeat(node.min) {
            val copy = compileNode(node.node)
            connect(cursor, copy.start)
            cursor = copy.end
        }
        if (node.max == null) {
            val end = newState()
            val loop = compileNode(node.node)
            connect(cursor, end)
            connect(cursor, loop.start)
            connect(loop.end, cursor)
            return Fragment(start, end)
        }
        val optionalCopies = node.max - node.min
        repeat(optionalCopies) {
            val copy = compileNode(node.node)
            val after = newState()
            connect(cursor, copy.start)
            connect(cursor, after)
            connect(copy.end, after)
            cursor = after
        }
        return Fragment(start, cursor)
    }

    private fun newState(): Int {
        if (epsilon.size >= MAX_STATES) {
            throw RegexDialectRefusal("the expression expands beyond the " + MAX_STATES + " states the dialect admits")
        }
        epsilon.add(ArrayList())
        transitions.add(ArrayList())
        return epsilon.size - 1
    }

    private fun connect(from: Int, to: Int) {
        epsilon[from].add(to)
    }
}

private class CompiledPattern(
    private val epsilon: List<List<Int>>,
    private val transitions: List<List<Transition>>,
    private val start: Int,
    private val end: Int,
) {
    fun matches(value: String): Boolean {
        var current = closure(setOf(start))
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            index += Character.charCount(codePoint)
            val next = HashSet<Int>()
            for (state in current) {
                for (transition in transitions[state]) {
                    if (transition.set.matches(codePoint)) next.add(transition.to)
                }
            }
            if (next.isEmpty()) return false
            current = closure(next)
        }
        return end in current
    }

    private fun closure(seeds: Set<Int>): Set<Int> {
        val result = HashSet<Int>()
        val pending = ArrayDeque<Int>()
        for (state in seeds) {
            if (result.add(state)) pending.addLast(state)
        }
        while (pending.isNotEmpty()) {
            val state = pending.removeLast()
            for (next in epsilon[state]) {
                if (result.add(next)) pending.addLast(next)
            }
        }
        return result
    }
}

private class RegexDialectRefusal(val why: String) : Exception(why)
