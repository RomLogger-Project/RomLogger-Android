package io.github.zawa356.romlogger.core.definitions

import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.EntityResolver
import org.xml.sax.ErrorHandler
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.security.MessageDigest
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException

/** Raised when a definition is rejected (unsafe, oversized or malformed). */
class DefinitionParseException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class DefinitionLimits(
    val maxBytes: Int = 8 * 1024 * 1024,
    val maxParameters: Int = 20000,
    val maxConversionsPerParameter: Int = 16,
    val maxAddressesPerParameter: Int = 16,
    val maxEcuIdsPerParameter: Int = 10000,
    val maxTextLength: Int = 512,
    /** `<ecu id="...">` lists of real RomRaider definitions are long (many ROM IDs per entry). */
    val maxEcuIdListLength: Int = 256 * 1024,
    /** `expr` of conversions; `desc` and other free text are truncated, not rejected. */
    val maxExpressionLength: Int = 4096,
)

/**
 * Reads RomRaider logger-definition style XML:
 * ```
 * <logger version="..."><protocols><protocol id="SSM">
 *   <parameters><parameter id=".." name=".." desc="..">
 *       <address length="2">0x000010</address>
 *       <depends><ref parameter=".."/></depends>
 *       <conversions><conversion units=".." expr="x*2" format="0.0" storagetype="uint16" endian="big"/></conversions>
 *   </parameter></parameters>
 *   <ecuparams><ecuparam id=".." name=".."><ecu id="ID1,ID2"><address>0x..</address></ecu>
 *       <conversions>..</conversions></ecuparam></ecuparams>
   <switches><switch id=".." name=".." byte="0x.." bit="0..7"/></switches>
 *   <dtcodes><dtcode id=".." name="P0335 .." tmpaddr="0x.." memaddr="0x.." bit="0..7"/></dtcodes>
 * </protocol></protocols></logger>
 * ```
 * Other elements (transports, ...) are ignored.
 *
 * Hardening: the input is read with a byte limit, documents with an ENTITY declaration or a
 * DOCTYPE other than RomRaider's own forms (see [precheck]) are rejected before parsing
 * (independent of parser support, e.g. on Android),
 * and the DocumentBuilderFactory is configured with disallow-doctype-decl, no external
 * entities/DTDs, no XInclude, no entity expansion and FEATURE_SECURE_PROCESSING.
 */
class LoggerDefinitionParser(private val limits: DefinitionLimits = DefinitionLimits()) {

    fun parse(input: InputStream): LoggerDefinition {
        val bytes = readLimited(input)
        val fingerprint = sha256Hex(bytes)
        val sanitized = precheck(bytes)
        val doc = try {
            val builder = newFactory().newDocumentBuilder()
            builder.setEntityResolver(EntityResolver { _, _ -> throw SAXException("external entities are not allowed") })
            builder.setErrorHandler(StrictErrorHandler)
            builder.parse(InputSource(ByteArrayInputStream(sanitized)))
        } catch (e: SAXException) {
            throw DefinitionParseException("malformed or unsafe XML: ${e.message}", e)
        } catch (e: ParserConfigurationException) {
            throw DefinitionParseException("XML parser configuration failed", e)
        } catch (e: java.io.IOException) {
            throw DefinitionParseException("XML read failed", e)
        }
        if (doc.doctype != null) throw DefinitionParseException("DOCTYPE is not allowed")
        val root = doc.documentElement ?: throw DefinitionParseException("empty document")
        if (root.tagName != "logger") throw DefinitionParseException("root element must be <logger>")
        return build(root, fingerprint)
    }

    // --- input checks ---------------------------------------------------------------------

    private fun readLimited(input: InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > limits.maxBytes) throw DefinitionParseException("definition larger than ${limits.maxBytes} bytes")
            out.write(buf, 0, n)
        }
        if (total == 0L) throw DefinitionParseException("empty definition")
        return out.toByteArray()
    }

    /**
     * Returns the bytes to parse. RomRaider logger definitions start with either
     * `<!DOCTYPE logger SYSTEM "logger.dtd">` or `<!DOCTYPE logger [ ... ]>` holding the DTD
     * itself. Exactly one such DOCTYPE is blanked out (same length, the fingerprint stays over
     * the original); the internal form only when it consists of plain ELEMENT/ATTLIST
     * declarations (see [internalSubsetDoctypeEnd]). Any other DOCTYPE and every ENTITY
     * declaration is still rejected. The DTD is never read or applied.
     */
    private fun precheck(bytes: ByteArray): ByteArray {
        var start = 0
        if (bytes.size >= 2 && ((bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) ||
                (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()))) {
            throw DefinitionParseException("only UTF-8 definitions are supported")
        }
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) start = 3
        while (start < bytes.size && bytes[start].toInt().toChar() in " \t\r\n") start++
        if (start >= bytes.size || bytes[start] != '<'.code.toByte()) {
            throw DefinitionParseException("definition must start with '<' (UTF-8)")
        }
        // A NUL byte means UTF-16/32 without BOM (or binary): the ASCII scan below could not see
        // DOCTYPE/ENTITY there, so such input is refused outright.
        if (bytes.any { it == 0.toByte() }) throw DefinitionParseException("only UTF-8 definitions are supported")
        // ASCII-compatible scan: a DOCTYPE/ENTITY declaration has the same bytes in UTF-8.
        val text = String(bytes, Charsets.ISO_8859_1)
        if (ENTITY_RE.containsMatchIn(text)) throw DefinitionParseException("ENTITY declarations are not allowed")
        val xmlDecl = XML_DECL_RE.find(text)
        if (xmlDecl != null) {
            val enc = ENCODING_RE.find(xmlDecl.value)?.groupValues?.get(1)?.uppercase()
            if (enc != null && enc !in ALLOWED_ENCODINGS) throw DefinitionParseException("unsupported encoding $enc")
        }
        val decls = DOCTYPE_RE.findAll(text).take(2).toList()
        if (decls.isEmpty()) return bytes
        val from = decls[0].range.first
        val simple = SIMPLE_DOCTYPE_RE.find(text, from)?.takeIf { it.range.first == from }
        val end = simple?.let { it.range.last + 1 } ?: internalSubsetDoctypeEnd(text, from)
        if (decls.size != 1 || end == null) {
            throw DefinitionParseException("DOCTYPE is not allowed (only <!DOCTYPE logger SYSTEM \"...\"> or plain ELEMENT/ATTLIST declarations)")
        }
        // The DOCTYPE must come before the root element.
        val root = text.indexOf("<logger")
        if (root in 0 until from) throw DefinitionParseException("DOCTYPE after the root element")
        val out = bytes.copyOf()
        for (i in from until end) out[i] = ' '.code.toByte()
        return out
    }

    /**
     * End (exclusive) of a `<!DOCTYPE logger [ ... ]>` at [from], or null when it is anything but
     * whitespace and ELEMENT/ATTLIST declarations without quotes, `%`, `&` or brackets. No quotes
     * means no default or fixed attribute value, so dropping the subset loses no attribute. One forward
     * pass by hand: a repeated regex group could overflow the stack on a long subset.
     */
    private fun internalSubsetDoctypeEnd(text: String, from: Int): Int? {
        val open = INTERNAL_DOCTYPE_START_RE.find(text, from)?.takeIf { it.range.first == from } ?: return null
        var i = skipSpace(text, open.range.last + 1)
        while (text.startsWith("<!", i)) {
            val keyword = SUBSET_KEYWORDS.firstOrNull { text.startsWith(it, i) } ?: return null
            val bodyStart = i + keyword.length
            val close = text.indexOf('>', bodyStart)
            if (close < 0) return null
            val body = text.substring(bodyStart, close)
            if (body.isEmpty() || body[0] !in XML_SPACE || body.any { it in SUBSET_FORBIDDEN }) return null
            if (SUBSET_FORBIDDEN_TYPE_RE.containsMatchIn(body)) return null
            i = skipSpace(text, close + 1)
        }
        if (i >= text.length || text[i] != ']') return null
        i = skipSpace(text, i + 1)
        return if (i < text.length && text[i] == '>') i + 1 else null
    }

    private fun skipSpace(text: String, from: Int): Int {
        var i = from
        while (i < text.length && text[i] in XML_SPACE) i++
        return i
    }

    private fun newFactory(): DocumentBuilderFactory {
        val f = DocumentBuilderFactory.newInstance()
        // Each feature is applied when supported. Android's parser rejects unknown features;
        // there the byte-level DOCTYPE/ENTITY precheck above is the guarantee.
        trySet { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        trySet { f.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        trySet { f.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        trySet { f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        trySet { f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        trySet { f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "") }
        trySet { f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "") }
        trySet { f.isXIncludeAware = false }
        f.isExpandEntityReferences = false
        f.isNamespaceAware = false
        f.isValidating = false
        f.isIgnoringComments = true
        return f
    }

    private inline fun trySet(block: () -> Unit) {
        try { block() } catch (_: ParserConfigurationException) {
        } catch (_: IllegalArgumentException) {
        } catch (_: UnsupportedOperationException) {
        }
    }

    private object StrictErrorHandler : ErrorHandler {
        override fun warning(e: SAXParseException) {}
        override fun error(e: SAXParseException) { throw e }
        override fun fatalError(e: SAXParseException) { throw e }
    }

    // --- model building -------------------------------------------------------------------

    private fun build(root: Element, fingerprint: String): LoggerDefinition {
        val protocols = ArrayList<DefinedProtocol>()
        val params = ArrayList<DefinedParameter>()
        val faultCodes = ArrayList<DefinedFaultCode>()
        var skipped = 0
        for (protocolsEl in children(root, "protocols")) {
            for (p in children(protocolsEl, "protocol")) {
                val pid = requiredAttr(p, "id")
                if (protocols.any { it.id == pid }) throw DefinitionParseException("duplicate protocol $pid")
                val parsed = ArrayList<DefinedParameter>()
                val skippedBefore = skipped
                var entries = 0
                // One unusable entry (unknown attribute shape, limits) must not make the owner's
                // whole definition unusable: it is skipped and counted; structure errors stay fatal.
                for (container in children(p, "parameters")) for (el in children(container, "parameter")) {
                    try { parsed += parameter(el, pid, DefinedParameterKind.STANDARD) } catch (e: DefinitionParseException) { skipped++ }
                    entries++
                    checkCount(params.size + entries)
                }
                for (container in children(p, "ecuparams")) for (el in children(container, "ecuparam")) {
                    try { parsed += parameter(el, pid, DefinedParameterKind.ECU_SPECIFIC) } catch (e: DefinitionParseException) { skipped++ }
                    entries++
                    checkCount(params.size + entries)
                }
                for (container in children(p, "switches")) for (el in children(container, "switch")) {
                    try { parsed += switch(el, pid) } catch (e: DefinitionParseException) { skipped++ }
                    entries++
                    checkCount(params.size + entries)
                }
                // Unusable entries are left out without counting: they are no measurement items.
                for (container in children(p, "dtcodes")) for (el in children(container, "dtcode")) {
                    faultCode(el, pid)?.let { faultCodes += it }
                    checkCount(faultCodes.size)
                }
                // An ID defined twice in one protocol is ambiguous: neither entry is used (never
                // silently pick one), each is counted as skipped.
                val dup = parsed.groupingBy { it.id }.eachCount().filterValues { it > 1 }.keys
                val usable = parsed.filter { it.id !in dup }
                skipped += parsed.size - usable.size
                params += usable
                protocols += DefinedProtocol(pid, usable.size, skipped - skippedBefore)
            }
        }
        if (protocols.isEmpty()) throw DefinitionParseException("no <protocol> found")
        return LoggerDefinition(fingerprint, optAttr(root, "version"), protocols, params, skipped, faultCodes)
    }

    private fun checkCount(n: Int) {
        if (n > limits.maxParameters) throw DefinitionParseException("more than ${limits.maxParameters} parameters")
    }

    private fun parameter(el: Element, protocolId: String, kind: DefinedParameterKind): DefinedParameter {
        val id = requiredAttr(el, "id")
        if (!ID_RE.matches(id)) throw DefinitionParseException("invalid parameter id")
        val name = requiredAttr(el, "name")
        val desc = textAttr(el, "desc")

        val addresses = ArrayList<DefinedAddress>()
        val ecuAddresses = LinkedHashMap<String, List<DefinedAddress>>()
        if (kind == DefinedParameterKind.STANDARD) {
            for (a in children(el, "address")) addresses += address(a, id)
        } else {
            for (ecu in children(el, "ecu")) {
                val ids = (optAttr(ecu, "id", limits.maxEcuIdListLength) ?: "").split(',').map { it.trim() }.filter { it.isNotEmpty() }
                if (ids.isEmpty()) throw DefinitionParseException("empty ecu id list in $id")
                val addrs = children(ecu, "address").map { address(it, id) }
                if (addrs.isEmpty()) throw DefinitionParseException("ecu entry without address in $id")
                checkAddrCount(addrs.size, id)
                for (ecuId in ids) {
                    if (!ECU_ID_RE.matches(ecuId)) throw DefinitionParseException("invalid ecu id in $id")
                    ecuAddresses[ecuId] = addrs
                }
                if (ecuAddresses.size > limits.maxEcuIdsPerParameter) {
                    throw DefinitionParseException("too many ecu ids in $id")
                }
            }
            if (ecuAddresses.isEmpty()) throw DefinitionParseException("ecuparam $id has no <ecu>")
        }
        checkAddrCount(addresses.size, id)

        val depends = children(el, "depends").flatMap { d -> children(d, "ref").map { requiredAttr(it, "parameter") } }
        if (kind == DefinedParameterKind.STANDARD && addresses.isEmpty() && depends.isEmpty()) {
            throw DefinitionParseException("parameter $id has neither address nor depends")
        }

        val conversions = children(el, "conversions").flatMap { c -> children(c, "conversion") }.map { conversion(it, id) }
        if (conversions.isEmpty()) throw DefinitionParseException("parameter $id has no conversion")
        if (conversions.size > limits.maxConversionsPerParameter) throw DefinitionParseException("too many conversions in $id")

        // Capability bits are auxiliary: a malformed or unpaired ecubyteindex/ecubit must not make
        // the whole user-provided definition unusable. Treat it as "capability unknown"
        // (both null -> POSSIBLY_SUPPORTED), never as verified or unsupported.
        val rawByteIndex = optAttr(el, "ecubyteindex")?.trim()?.toIntOrNull()?.takeIf { n -> n in 0..MAX_ECU_BYTE_INDEX }
        val rawBit = optAttr(el, "ecubit")?.trim()?.toIntOrNull()?.takeIf { n -> n in 0..7 }
        val capabilityKnown = rawByteIndex != null && rawBit != null
        val byteIndex = if (capabilityKnown) rawByteIndex else null
        val bit = if (capabilityKnown) rawBit else null

        return DefinedParameter(id, protocolId, kind, name, desc, addresses, ecuAddresses, depends, conversions, byteIndex, bit,
            inEngineEcu = inEngineEcu(el))
    }

    /** `target`: 1 = engine ECU, 2 = transmission control unit, 3 = both; absent = engine ECU. */
    private fun inEngineEcu(el: Element): Boolean = optAttr(el, "target")?.trim() != "2"

    private fun switch(el: Element, protocolId: String): DefinedParameter {
        val id = requiredAttr(el, "id")
        if (!ID_RE.matches(id)) throw DefinitionParseException("invalid switch id")
        val address = hexAddress(requiredAttr(el, "byte")) ?: throw DefinitionParseException("invalid address in $id")
        val bit = requiredAttr(el, "bit").trim().toIntOrNull()?.takeIf { it in 0..7 } ?: throw DefinitionParseException("invalid bit in $id")
        val byteIndex = optAttr(el, "ecubyteindex")?.trim()?.toIntOrNull()?.takeIf { n -> n in 0..MAX_ECU_BYTE_INDEX }
        return DefinedParameter(id, protocolId, DefinedParameterKind.SWITCH, requiredAttr(el, "name"), textAttr(el, "desc"),
            listOf(DefinedAddress(address)), emptyMap(), emptyList(),
            listOf(DefinedConversion(SWITCH_UNIT, "x", ConversionExpression.parse("x"), "0", null, null, 0.0, 1.0)),
            byteIndex, bit.takeIf { byteIndex != null }, switchBit = bit, inEngineEcu = inEngineEcu(el))
    }

    /** Null for an unusable entry and for "P0000", which means that there is no trouble code. */
    private fun faultCode(el: Element, protocolId: String): DefinedFaultCode? = try {
        val name = requiredAttr(el, "name").trim()
        val current = hexAddress(requiredAttr(el, "tmpaddr"))
        val stored = hexAddress(requiredAttr(el, "memaddr"))
        val bit = requiredAttr(el, "bit").trim().toIntOrNull()?.takeIf { it in 0..7 }
        if (current == null || stored == null || bit == null || name.startsWith(NO_FAULT_CODE)) null
        else DefinedFaultCode(protocolId, name, current, stored, bit)
    } catch (e: DefinitionParseException) {
        null
    }

    private fun hexAddress(text: String): Long? = text.trim().takeIf { it.startsWith("0x") || it.startsWith("0X") }
        ?.substring(2)?.toLongOrNull(16)?.takeIf { it in 0..0xFFFFFFFFL }

    private fun checkAddrCount(n: Int, id: String) {
        if (n > limits.maxAddressesPerParameter) throw DefinitionParseException("too many addresses in $id")
    }

    private fun address(el: Element, id: String): DefinedAddress {
        val value = hexAddress(el.textContent) ?: throw DefinitionParseException("invalid address in $id")
        val length = optAttr(el, "length")?.let {
            it.toIntOrNull()?.takeIf { n -> n in 1..8 } ?: throw DefinitionParseException("invalid address length in $id")
        } ?: 1
        return DefinedAddress(value, length)
    }

    private fun conversion(el: Element, id: String): DefinedConversion {
        val units = optAttr(el, "units") ?: ""
        val expr = optAttr(el, "expr", limits.maxExpressionLength)?.takeIf { it.isNotBlank() }
            ?: throw DefinitionParseException("<conversion> missing attribute expr")
        return DefinedConversion(
            units = units,
            expressionText = expr,
            expression = ConversionExpression.parseOrNull(expr),
            format = textAttr(el, "format"),
            storageType = optAttr(el, "storagetype"),
            endian = optAttr(el, "endian"),
            gaugeMin = optAttr(el, "gauge_min")?.toDoubleOrNull()?.takeIf { it.isFinite() },
            gaugeMax = optAttr(el, "gauge_max")?.toDoubleOrNull()?.takeIf { it.isFinite() },
        )
    }

    private fun children(parent: Element, tag: String): List<Element> {
        val out = ArrayList<Element>()
        var n: Node? = parent.firstChild
        while (n != null) {
            if (n.nodeType == Node.ELEMENT_NODE && (n as Element).tagName == tag) out += n
            n = n.nextSibling
        }
        return out
    }

    private fun optAttr(el: Element, name: String, max: Int = limits.maxTextLength): String? {
        if (!el.hasAttribute(name)) return null
        val v = el.getAttribute(name)
        if (v.length > max) throw DefinitionParseException("attribute $name too long")
        return v
    }

    /** Free text (description, display format): truncated instead of rejected. */
    private fun textAttr(el: Element, name: String): String? =
        if (!el.hasAttribute(name)) null else el.getAttribute(name).take(limits.maxTextLength)

    private fun requiredAttr(el: Element, name: String): String =
        optAttr(el, name)?.takeIf { it.isNotBlank() }
            ?: throw DefinitionParseException("<${el.tagName}> missing attribute $name")

    companion object {
        private val ENTITY_RE = Regex("<!\\s*ENTITY", RegexOption.IGNORE_CASE)
        private val DOCTYPE_RE = Regex("<!\\s*DOCTYPE", RegexOption.IGNORE_CASE)
        private val SIMPLE_DOCTYPE_RE = Regex("<!DOCTYPE\\s+logger(\\s+SYSTEM\\s+\"[^\"<>\\[\\]]{0,256}\"|\\s+PUBLIC\\s+\"[^\"<>\\[\\]]{0,256}\"\\s+\"[^\"<>\\[\\]]{0,256}\")?\\s*>")
        private val INTERNAL_DOCTYPE_START_RE = Regex("<!DOCTYPE\\s+logger\\s*\\[")
        private val SUBSET_KEYWORDS = listOf("<!ELEMENT", "<!ATTLIST")
        private const val SUBSET_FORBIDDEN = "<\"'%&[]"
        private val SUBSET_FORBIDDEN_TYPE_RE = Regex("\\b(?:ENTITY|ENTITIES|NOTATION)\\b")
        private const val XML_SPACE = " \t\r\n"
        private val XML_DECL_RE = Regex("^(?:\u00EF\u00BB\u00BF)?\\s*<\\?xml[^>]*\\?>")
        private val ENCODING_RE = Regex("encoding\\s*=\\s*[\"']([A-Za-z0-9._-]+)[\"']")
        private val ALLOWED_ENCODINGS = setOf("UTF-8", "UTF8", "US-ASCII", "ASCII")
        private val ID_RE = Regex("^[A-Za-z0-9_.:-]{1,120}$")
        private const val NO_FAULT_CODE = "P0000"
        private const val MAX_ECU_BYTE_INDEX = 255

        /** Unit of a switch: its value is 1 or 0. */
        const val SWITCH_UNIT = "On/Off"
        private val ECU_ID_RE = Regex("^[A-Za-z0-9_-]{1,64}$")

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
