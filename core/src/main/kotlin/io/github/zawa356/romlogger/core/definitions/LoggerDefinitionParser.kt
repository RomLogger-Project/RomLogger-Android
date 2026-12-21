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
    val maxParameters: Int = 5000,
    val maxConversionsPerParameter: Int = 16,
    val maxAddressesPerParameter: Int = 16,
    val maxEcuIdsPerParameter: Int = 2000,
    val maxTextLength: Int = 512,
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
 * </protocol></protocols></logger>
 * ```
 * Other elements (switches, transports, ...) are ignored.
 *
 * Hardening: the input is read with a byte limit, documents with a DOCTYPE or ENTITY
 * declaration are rejected before parsing (independent of parser support, e.g. on Android),
 * and the DocumentBuilderFactory is configured with disallow-doctype-decl, no external
 * entities/DTDs, no XInclude, no entity expansion and FEATURE_SECURE_PROCESSING.
 */
class LoggerDefinitionParser(private val limits: DefinitionLimits = DefinitionLimits()) {

    fun parse(input: InputStream): LoggerDefinition {
        val bytes = readLimited(input)
        val fingerprint = sha256Hex(bytes)
        precheck(bytes)
        val doc = try {
            val builder = newFactory().newDocumentBuilder()
            builder.setEntityResolver(EntityResolver { _, _ -> throw SAXException("external entities are not allowed") })
            builder.setErrorHandler(StrictErrorHandler)
            builder.parse(InputSource(ByteArrayInputStream(bytes)))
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

    private fun precheck(bytes: ByteArray) {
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
        // ASCII-compatible scan: a DOCTYPE/ENTITY declaration has the same bytes in UTF-8.
        val text = String(bytes, Charsets.ISO_8859_1)
        if (DECL_RE.containsMatchIn(text)) throw DefinitionParseException("DOCTYPE/ENTITY declarations are not allowed")
        val xmlDecl = XML_DECL_RE.find(text)
        if (xmlDecl != null) {
            val enc = ENCODING_RE.find(xmlDecl.value)?.groupValues?.get(1)?.uppercase()
            if (enc != null && enc !in ALLOWED_ENCODINGS) throw DefinitionParseException("unsupported encoding $enc")
        }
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
        for (protocolsEl in children(root, "protocols")) {
            for (p in children(protocolsEl, "protocol")) {
                val pid = requiredAttr(p, "id")
                if (protocols.any { it.id == pid }) throw DefinitionParseException("duplicate protocol $pid")
                val seen = HashSet<String>()
                var count = 0
                for (container in children(p, "parameters")) for (el in children(container, "parameter")) {
                    params += parameter(el, pid, DefinedParameterKind.STANDARD, seen); count++
                    checkCount(params.size)
                }
                for (container in children(p, "ecuparams")) for (el in children(container, "ecuparam")) {
                    params += parameter(el, pid, DefinedParameterKind.ECU_SPECIFIC, seen); count++
                    checkCount(params.size)
                }
                protocols += DefinedProtocol(pid, count)
            }
        }
        if (protocols.isEmpty()) throw DefinitionParseException("no <protocol> found")
        return LoggerDefinition(fingerprint, optAttr(root, "version"), protocols, params)
    }

    private fun checkCount(n: Int) {
        if (n > limits.maxParameters) throw DefinitionParseException("more than ${limits.maxParameters} parameters")
    }

    private fun parameter(el: Element, protocolId: String, kind: DefinedParameterKind, seen: MutableSet<String>): DefinedParameter {
        val id = requiredAttr(el, "id")
        if (!ID_RE.matches(id)) throw DefinitionParseException("invalid parameter id")
        if (!seen.add(id)) throw DefinitionParseException("duplicate parameter id $id in $protocolId")
        val name = requiredAttr(el, "name")
        val desc = optAttr(el, "desc")

        val addresses = ArrayList<DefinedAddress>()
        val ecuAddresses = LinkedHashMap<String, List<DefinedAddress>>()
        if (kind == DefinedParameterKind.STANDARD) {
            for (a in children(el, "address")) addresses += address(a, id)
        } else {
            for (ecu in children(el, "ecu")) {
                val ids = requiredAttr(ecu, "id").split(',').map { it.trim() }.filter { it.isNotEmpty() }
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

        return DefinedParameter(id, protocolId, kind, name, desc, addresses, ecuAddresses, depends, conversions, byteIndex, bit)
    }

    private fun checkAddrCount(n: Int, id: String) {
        if (n > limits.maxAddressesPerParameter) throw DefinitionParseException("too many addresses in $id")
    }

    private fun address(el: Element, id: String): DefinedAddress {
        val text = el.textContent.trim()
        val value = (if (text.startsWith("0x") || text.startsWith("0X")) text.substring(2).toLongOrNull(16) else null)
            ?: throw DefinitionParseException("invalid address in $id")
        if (value < 0 || value > 0xFFFFFFFFL) throw DefinitionParseException("address out of range in $id")
        val length = optAttr(el, "length")?.let {
            it.toIntOrNull()?.takeIf { n -> n in 1..8 } ?: throw DefinitionParseException("invalid address length in $id")
        } ?: 1
        return DefinedAddress(value, length)
    }

    private fun conversion(el: Element, id: String): DefinedConversion {
        val units = optAttr(el, "units") ?: ""
        val expr = requiredAttr(el, "expr")
        return DefinedConversion(
            units = units,
            expressionText = expr,
            expression = ConversionExpression.parseOrNull(expr),
            format = optAttr(el, "format"),
            storageType = optAttr(el, "storagetype"),
            endian = optAttr(el, "endian"),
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

    private fun optAttr(el: Element, name: String): String? {
        if (!el.hasAttribute(name)) return null
        val v = el.getAttribute(name)
        if (v.length > limits.maxTextLength) throw DefinitionParseException("attribute $name too long")
        return v
    }

    private fun requiredAttr(el: Element, name: String): String =
        optAttr(el, name)?.takeIf { it.isNotBlank() }
            ?: throw DefinitionParseException("<${el.tagName}> missing attribute $name")

    companion object {
        private val DECL_RE = Regex("<!\\s*(DOCTYPE|ENTITY)", RegexOption.IGNORE_CASE)
        private val XML_DECL_RE = Regex("^(?:\u00EF\u00BB\u00BF)?\\s*<\\?xml[^>]*\\?>")
        private val ENCODING_RE = Regex("encoding\\s*=\\s*[\"']([A-Za-z0-9._-]+)[\"']")
        private val ALLOWED_ENCODINGS = setOf("UTF-8", "UTF8", "US-ASCII", "ASCII")
        private val ID_RE = Regex("^[A-Za-z0-9_.:-]{1,120}$")
        private const val MAX_ECU_BYTE_INDEX = 255
        private val ECU_ID_RE = Regex("^[A-Za-z0-9_-]{1,64}$")

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
