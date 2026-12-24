package dev.rubentxu.pipeline.v2.runtime

import org.xml.sax.Attributes
import org.xml.sax.ext.DeclHandler
import org.xml.sax.ext.LexicalHandler
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayInputStream
import java.io.InputStream
import javax.xml.XMLConstants
import javax.xml.parsers.SAXParserFactory

/**
 * The declared scope whose LINE counter a coverage verdict reads.
 *
 * A JaCoCo report repeats counters at every level it aggregates: each method, class,
 * package and finally the report itself declare their own totals, nested inside one
 * another. Which of those declarations a verdict is ABOUT is the producer's word, stated
 * here, never inferred from position in the file: the last counter in the document
 * happens to be a leaf in another producer's output, and a reader that takes "the last
 * one" judges whichever scope chance placed there.
 *
 * The counter a scope declares is its DIRECT child `<counter type="LINE">`: a package
 * declares the sum of its classes as its own direct child, and the counters inside its
 * classes are those classes' declarations, not the package's. Only the direct child
 * counts, at every scope.
 */
sealed interface JaCoCoScope {

    /** The whole report: the LINE counter declared directly under the `<report>` root. */
    data object Report : JaCoCoScope

    /** One package: the LINE counter declared directly under the `<package>` named [name]. */
    data class Package(val name: String) : JaCoCoScope {
        init {
            require(name.isNotBlank()) { "a package scope requires the package name it declares" }
        }
    }

    /** One class: the LINE counter declared directly under the `<class>` named [name]. */
    data class Class(val name: String) : JaCoCoScope {
        init {
            require(name.isNotBlank()) { "a class scope requires the class name it declares" }
        }
    }

    /** The wire spelling of this scope's kind, paired with [scopeName] on the step input. */
    val kind: String
        get() = when (this) {
            Report -> KIND_REPORT
            is Package -> KIND_PACKAGE
            is Class -> KIND_CLASS
        }

    /** The declared element name, or null for the report-wide scope. */
    val scopeName: String?
        get() = when (this) {
            Report -> null
            is Package -> name
            is Class -> name
        }

    /** The scope as a reader says it in a verdict message. */
    fun describe(): String = when (this) {
        Report -> "the report"
        is Package -> "package '$name'"
        is Class -> "class '$name'"
    }

    companion object {
        const val KIND_REPORT: String = "report"
        const val KIND_PACKAGE: String = "package"
        const val KIND_CLASS: String = "class"

        /**
         * The scope the wire pair ([kind], [name]) declares.
         *
         * @throws IllegalArgumentException when [kind] is not a declared scope kind, when a
         *   package or class scope carries no name, or when the report scope carries one:
         *   a scope that cannot say what it scopes is refused, never guessed.
         */
        fun fromWire(kind: String, name: String?): JaCoCoScope = when (kind) {
            KIND_REPORT -> {
                require(name == null) { "the report scope declares no name; the name '$name' scopes nothing" }
                Report
            }
            KIND_PACKAGE -> Package(
                requireNotNull(name?.takeIf { it.isNotBlank() }) {
                    "a package scope requires the package name it declares"
                },
            )
            KIND_CLASS -> Class(
                requireNotNull(name?.takeIf { it.isNotBlank() }) {
                    "a class scope requires the class name it declares"
                },
            )
            else -> throw IllegalArgumentException(
                "unknown coverage scope kind '$kind': declared kinds are $KIND_REPORT, $KIND_PACKAGE, $KIND_CLASS",
            )
        }
    }
}

/**
 * What the declared scope's LINE counter says, once the document has been read as a tree.
 *
 * The four cases are deliberately not one another, because a caller acts differently on
 * each and a collapsed answer would let one masquerade as another:
 *  - [Present]: the scope declared a LINE counter over at least one line; [missed] and
 *    [covered] are the two halves of that declaration and [percent] is their judged
 *    proportion;
 *  - [Zero]: the scope declared the counter and it counts nothing — evidence of a run
 *    over no lines, which is not a pass at any threshold;
 *  - [Absent]: the document parsed and the declared scope element (or its LINE counter)
 *    is simply not there;
 *  - [Invalid]: the bytes do not hold a JaCoCo report the parser can judge — malformed
 *    XML, a root that is not a report, a counter whose numbers are missing, negative or
 *    not numbers, or a scope declaring its LINE counter twice. The [reason] names the
 *    refusal; an invalid report is never re-read as an absent one to soften it.
 */
sealed interface JaCoCoLineVerdict {

    /** The scope declared its LINE counter over at least one line. */
    data class Present(val missed: Long, val covered: Long) : JaCoCoLineVerdict {
        init {
            require(missed >= 0L && covered >= 0L) { "a LINE counter counts lines; negative counts declare nothing" }
            require(missed + covered > 0L) { "a counter over no lines is Zero, not Present" }
        }

        /** Every line the scope declares. */
        val total: Long get() = missed + covered

        /**
         * The covered proportion in whole percent, integer division: the same arithmetic
         * the threshold law has always used, so a verdict taken from the parsed counter
         * judges exactly what the number on the page says.
         */
        val percent: Long get() = linePercent(missed, covered)
    }

    /** The scope declared its LINE counter, and it counts no line at all. */
    data object Zero : JaCoCoLineVerdict

    /** The document holds no declaration for the declared scope. */
    data object Absent : JaCoCoLineVerdict

    /** The bytes do not hold a report this parser can judge; [reason] names the refusal. */
    data class Invalid(val reason: String) : JaCoCoLineVerdict
}

/**
 * The covered proportion of a LINE counter in whole percent, by integer division.
 *
 * [covered] is capped by the declaration the parser accepts (a counter whose covered
 * count would overflow the multiplication is Invalid before it reaches here), so the
 * product cannot overflow a Long for any counter the parser judged.
 */
fun linePercent(missed: Long, covered: Long): Long {
    val total = missed + covered
    require(total > 0L) { "a percent over no lines is not a number" }
    return (covered * 100L) / total
}

/**
 * The bounds a JaCoCo report may not cross while it is read.
 *
 * A report is data from outside the process, and the reader keeps the bytes it judges:
 * without a budget the document decides what reading it costs. The byte budget is the
 * one the caller states; the element budget follows it at the rate of the cheapest
 * element the schema declares, so a document flooding empty tags crosses the element
 * budget before it spends the byte budget. The nesting bound is what a stack can
 * summarise, independent of any size.
 *
 * @property maxBytes the bytes the parser reads.
 * @property maxDepth the nesting of elements the parser reads.
 * @property maxElements the elements the parser reads.
 */
data class JaCoCoParseLimits(
    val maxBytes: Long = DEFAULT_MAX_BYTES,
    val maxDepth: Int = DEFAULT_MAX_DEPTH,
    val maxElements: Int = elementsWithin(maxBytes),
) {
    init {
        require(maxBytes > 0L) { "maxBytes must be positive" }
        require(maxDepth > 0) { "maxDepth must be positive" }
        require(maxElements > 0) { "maxElements must be positive" }
    }

    companion object {
        /** The bytes a report may carry before the parser refuses it (10 MiB). */
        const val DEFAULT_MAX_BYTES: Long = 10L * 1024L * 1024L

        /** The nesting a report may have before the parser refuses it. */
        const val DEFAULT_MAX_DEPTH: Int = 64
    }
}

private const val BYTES_PER_ELEMENT: Long = 4L

private fun elementsWithin(maxBytes: Long): Int =
    (maxBytes / BYTES_PER_ELEMENT).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()

/**
 * Structural reader of the LINE counter one declared [JaCoCoScope] declares in a JaCoCo
 * XML report.
 *
 * The document is parsed as a tree of elements, never scanned as text: attribute order,
 * quoting and whitespace are the parser's business, and the scope's counter is the
 * `<counter type="LINE">` that is a DIRECT CHILD of the scope element — the report root
 * for [JaCoCoScope.Report], the named package, or the named class. Counters nested
 * deeper belong to the scopes inside, and a reader that flattened the document could
 * not tell whose declaration it had taken.
 *
 * The parse is hardened the way every report parse in this runtime is, with one
 * tolerance a real report forces: the DOCTYPE declaration itself is accepted and
 * ignored, because every JaCoCo producer writes one naming its DTD, and refusing it
 * would refuse every authentic report. Nothing the declaration names is ever
 * fetched — external DTD and entity access is denied by the factory features, by
 * the access properties, and by a rejecting entity resolver, so the bytes cannot
 * make the reader fetch a schema or a file. A DOCTYPE that carries an internal
 * subset is refused outright: a declaration there could expand an entity into a
 * count, default an omitted count, or otherwise let the DTD declare what only the
 * report's own elements may declare. The input is read under a byte budget before
 * parsing starts, and the nesting and element counts are bounded while it is read.
 * Every content failure — malformed XML, a root that is not a report,
 * a counter that does not count — is an [JaCoCoLineVerdict.Invalid] verdict, never an
 * exception escaping to a caller that asked a question about a report.
 */
object JaCoCoReportParser {

    /**
     * Reads [xml] under [limits] and returns what the declared [scope] declares in it.
     *
     * @param xml the JaCoCo report bytes.
     * @param scope the scope whose direct-child LINE counter the verdict reads.
     * @param limits the bounds the document may not cross.
     * @return the verdict for [scope]; [JaCoCoLineVerdict.Invalid] when the bytes cross a
     *   bound or do not hold a judgeable report.
     */
    fun parse(xml: InputStream, scope: JaCoCoScope, limits: JaCoCoParseLimits = JaCoCoParseLimits()): JaCoCoLineVerdict {
        val bytes = try {
            readBounded(xml, limits.maxBytes)
        } catch (e: Exception) {
            return JaCoCoLineVerdict.Invalid("the report cannot be read: ${e.message ?: "unknown"}")
        } ?: return JaCoCoLineVerdict.Invalid(
            "the report exceeds the ${limits.maxBytes}-byte budget the reader declared; refusing to read it",
        )
        return parseBytes(bytes, scope, limits)
    }

    /**
     * Reads [bytes] as a JaCoCo report and returns what [scope] declares in them.
     *
     * The step reads the report file under its own declared cap and hands the bytes here,
     * so the cap is enforced by the caller that owns the file; [limits] still bounds the
     * nesting and the element count while the document is read.
     */
    fun parseBytes(bytes: ByteArray, scope: JaCoCoScope, limits: JaCoCoParseLimits = JaCoCoParseLimits()): JaCoCoLineVerdict {
        val factory = SAXParserFactory.newInstance().apply {
            // The DOCTYPE declaration is tolerated and ignored; what it names is not:
            // the external DTD is never loaded and external entities never resolve.
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", false)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            isNamespaceAware = false
            isXIncludeAware = false
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        }
        val handler = ScopeHandler(scope, limits)
        val parser = try {
            factory.newSAXParser()
        } catch (e: Exception) {
            return JaCoCoLineVerdict.Invalid("a hardened parser cannot be constructed: ${e.message ?: "unknown"}")
        }
        parser.xmlReader.entityResolver = REJECTING_ENTITY_RESOLVER
        try {
            // Deny every external access protocol outright, and let the handler hear
            // each declaration an internal subset makes, so one is refused instead of
            // applied. A parser that cannot be hardened this way judges nothing.
            parser.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            parser.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
            parser.setProperty("http://xml.org/sax/properties/lexical-handler", handler)
            parser.setProperty("http://xml.org/sax/properties/declaration-handler", handler)
        } catch (e: Exception) {
            return JaCoCoLineVerdict.Invalid("a hardened parser cannot be constructed: ${e.message ?: "unknown"}")
        }
        try {
            parser.parse(ByteArrayInputStream(bytes), handler)
        } catch (e: StackOverflowError) {
            return JaCoCoLineVerdict.Invalid("the report nests too deep to be read: ${e.message ?: "the nesting is too deep"}")
        } catch (e: Exception) {
            handler.invalidReason?.let { return JaCoCoLineVerdict.Invalid(it) }
            return JaCoCoLineVerdict.Invalid("malformed XML: ${e.message ?: "unknown"}")
        }
        handler.invalidReason?.let { return JaCoCoLineVerdict.Invalid(it) }
        if (!handler.sawRoot) {
            return JaCoCoLineVerdict.Invalid("empty input: no <report> root")
        }
        if (!handler.rootIsReport) {
            return JaCoCoLineVerdict.Invalid(
                "the document root is <${handler.rootName}>: a JaCoCo report's root is <report>",
            )
        }
        val counter = handler.counter ?: return JaCoCoLineVerdict.Absent
        val total = counter.missed + counter.covered
        if (total == 0L) return JaCoCoLineVerdict.Zero
        return JaCoCoLineVerdict.Present(missed = counter.missed, covered = counter.covered)
    }

    private val REJECTING_ENTITY_RESOLVER =
        org.xml.sax.EntityResolver { publicId, systemId ->
            throw IllegalStateException(
                "external entity resolution is refused (publicId=$publicId systemId=$systemId)",
            )
        }

    /** The bytes of [xml] under [maxBytes], or null when the stream crosses the budget. */
    private fun readBounded(xml: InputStream, maxBytes: Long): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0L
        while (true) {
            val read = xml.read(buffer)
            if (read < 0) break
            total += read.toLong()
            if (total > maxBytes) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }
}

/** One `<counter>` the scope declared, as read from its attributes. */
private data class DeclaredCounter(val missed: Long, val covered: Long)

/**
 * The SAX handler that finds the one counter the declared scope declares.
 *
 * The stack is what makes the reading structural: a counter is captured only when its
 * parent element IS the scope element, so the declaration of a class nested in the
 * scoped package — or of a method inside that class — can never be taken for the
 * package's own. The first refusal the document earns is kept and reported whole; the
 * parse then has nothing more to decide.
 *
 * The handler also sits on the parser's lexical and declaration channels: the DOCTYPE
 * declaration itself is ignored, but every declaration an internal subset carries —
 * an entity, an element, an attribute default — is a refusal, because any of them
 * could make the document judge a declaration instead of a count.
 */
private class ScopeHandler(
    private val scope: JaCoCoScope,
    private val limits: JaCoCoParseLimits,
) : DefaultHandler(), DeclHandler, LexicalHandler {

    private data class Frame(val name: String, val isScope: Boolean)

    private val stack = mutableListOf<Frame>()

    var sawRoot: Boolean = false
        private set
    var rootIsReport: Boolean = false
        private set
    var rootName: String? = null
        private set
    var counter: DeclaredCounter? = null
        private set
    var invalidReason: String? = null
        private set

    private var elements: Int = 0
    private var scopeSeen: Boolean = false
    private var scopeClosed: Boolean = false

    override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
        if (invalidReason != null) return
        elements += 1
        if (elements > limits.maxElements) {
            invalidReason = "the report holds more than ${limits.maxElements} elements; refusing to read it whole"
            return
        }
        if (stack.size >= limits.maxDepth) {
            invalidReason = "the report nests deeper than ${limits.maxDepth} elements; refusing to read it"
            return
        }
        val name = qName.ifBlank { localName }
        if (stack.isEmpty()) {
            sawRoot = true
            rootName = name
            rootIsReport = name == "report"
            if (!rootIsReport) {
                invalidReason = "the document root is <$name>: a JaCoCo report's root is <report>"
                return
            }
        }
        val parent = stack.lastOrNull()
        val isScope = !scopeSeen && opensScope(name, attributes)
        if (isScope) scopeSeen = true
        stack.add(Frame(name, isScope))
        if (name == "counter" && parent != null && parent.isScope && !scopeClosed) {
            capture(attributes)
        }
    }

    override fun endElement(uri: String, localName: String, qName: String) {
        val frame = stack.removeLastOrNull() ?: return
        if (frame.isScope) scopeClosed = true
    }

    // Lexical channel: the DOCTYPE declaration, entity boundaries and CDATA carry no
    // verdict, so they are heard and let pass. What they enclose is judged below.
    override fun startDTD(name: String?, publicId: String?, systemId: String?) = Unit

    override fun endDTD() = Unit

    override fun startEntity(name: String?) = Unit

    override fun endEntity(name: String?) = Unit

    override fun startCDATA() = Unit

    override fun endCDATA() = Unit

    override fun comment(text: CharArray?, start: Int, length: Int) = Unit

    // Declaration channel: a bare DOCTYPE reaches no declaration, because the external
    // DTD it names is never loaded. Any declaration the parser does report therefore
    // came from an internal subset, and an internal subset is refused whole.
    override fun internalEntityDecl(name: String?, value: String?) = refuseDeclaration("an entity")

    override fun externalEntityDecl(name: String?, publicId: String?, systemId: String?) =
        refuseDeclaration("an entity")

    override fun elementDecl(name: String?, model: String?) = refuseDeclaration("an element")

    override fun attributeDecl(
        elementName: String?,
        attributeName: String?,
        type: String?,
        valueDefault: String?,
        value: String?,
    ) = refuseDeclaration("an attribute")

    private fun refuseDeclaration(what: String) {
        if (invalidReason == null) {
            invalidReason = "the report's DOCTYPE declares $what in an internal subset; " +
                "a reader that judges counts refuses a DTD that could declare them"
        }
    }

    /** Whether this element opens the declared scope: kind and declared name both match. */
    private fun opensScope(name: String, attributes: Attributes): Boolean = when (scope) {
        JaCoCoScope.Report -> stack.isEmpty() && name == "report"
        is JaCoCoScope.Package -> name == "package" && attributes.getValue("name") == scope.name
        is JaCoCoScope.Class -> name == "class" && attributes.getValue("name") == scope.name
    }

    /**
     * Reads one counter the scope declares. Counters of other types are other axes and
     * are passed over; a LINE counter must carry both counts as non-negative numbers a
     * Long can hold, and the scope may declare it only once.
     */
    private fun capture(attributes: Attributes) {
        if (attributes.getValue("type") != "LINE") return
        if (counter != null) {
            invalidReason = "the declared scope declares its LINE counter more than once; " +
                "a scope with two totals has no verdict"
            return
        }
        val missed = count(attributes, "missed") ?: return
        val covered = count(attributes, "covered") ?: return
        if (missed > Long.MAX_VALUE / 100L || covered > Long.MAX_VALUE / 100L) {
            invalidReason = "the LINE counter's counts cannot be judged as a percent"
            return
        }
        counter = DeclaredCounter(missed = missed, covered = covered)
    }

    private fun count(attributes: Attributes, name: String): Long? {
        val raw = attributes.getValue(name)
        if (raw == null) {
            invalidReason = "the LINE counter declares no '$name' count"
            return null
        }
        val value = raw.toLongOrNull()
        if (value == null || value < 0L) {
            invalidReason = "the LINE counter's '$name' count '$raw' is not a non-negative number"
            return null
        }
        return value
    }
}
