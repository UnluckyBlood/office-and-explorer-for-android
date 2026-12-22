package com.wampi.office.ooxml

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.io.StringWriter
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

object OoxmlNs {
    const val W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    const val A = "http://schemas.openxmlformats.org/drawingml/2006/main"
    const val P = "http://schemas.openxmlformats.org/presentationml/2006/main"
    const val S = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    const val R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    const val REL = "http://schemas.openxmlformats.org/package/2006/relationships"
    const val WP = "http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing"
    const val PIC = "http://schemas.openxmlformats.org/drawingml/2006/picture"
    const val CT = "http://schemas.openxmlformats.org/package/2006/content-types"
    const val XML = "http://www.w3.org/XML/1998/namespace"
}

object ZipStore {
    fun readAll(bytes: ByteArray): LinkedHashMap<String, ByteArray> {
        val result = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                if (!entry.isDirectory) {
                    result[normalizeEntryName(entry.name)] = input.readBytes()
                }
                input.closeEntry()
            }
        }
        return result
    }

    private fun normalizeEntryName(name: String): String = name.replace('\\', '/').removePrefix("/")

    /**
     * Copies the original zip, replacing/adding only the supplied entries. All other
     * parts of the OOXML package (styles, media, themes, relationships) stay intact.
     */
    fun rewrite(
        original: ByteArray,
        replacements: Map<String, ByteArray>,
        additions: Map<String, ByteArray> = emptyMap()
    ): ByteArray {
        val overrides = LinkedHashMap<String, ByteArray>()
        overrides.putAll(replacements)
        overrides.putAll(additions)
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zipOut ->
            val written = HashSet<String>()
            ZipInputStream(ByteArrayInputStream(original)).use { zipIn ->
                while (true) {
                    val entry = zipIn.nextEntry ?: break
                    val name = normalizeEntryName(entry.name)
                    if (name in additions) {
                        zipIn.closeEntry()
                        continue
                    }
                    val data = overrides[name] ?: zipIn.readBytes()
                    val outEntry = ZipEntry(entry.name).apply { time = entry.time }
                    zipOut.putNextEntry(outEntry)
                    zipOut.write(data)
                    zipOut.closeEntry()
                    written.add(name)
                    zipIn.closeEntry()
                }
            }
            additions.forEach { (rawName, data) ->
                val name = normalizeEntryName(rawName)
                if (name !in written) {
                    val outEntry = ZipEntry(name)
                    zipOut.putNextEntry(outEntry)
                    zipOut.write(data)
                    zipOut.closeEntry()
                    written.add(name)
                }
            }
        }
        return output.toByteArray()
    }
}

object Xml {
    private fun newBuilder(): DocumentBuilderFactory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        runCatching { isExpandEntityReferences = false }
    }

    fun parse(bytes: ByteArray): Document =
        newBuilder().newDocumentBuilder().parse(InputSource(ByteArrayInputStream(bytes)))

    fun parse(text: String): Document =
        newBuilder().newDocumentBuilder().parse(InputSource(StringReader(text)))

    fun serialize(document: Document): ByteArray {
        val transformer = TransformerFactory.newInstance().newTransformer().apply {
            setOutputProperty(OutputKeys.ENCODING, "UTF-8")
            setOutputProperty(OutputKeys.INDENT, "no")
            setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "no")
        }
        val writer = StringWriter()
        transformer.transform(DOMSource(document), StreamResult(writer))
        return writer.toString().toByteArray(Charsets.UTF_8)
    }

    fun local(node: Node): String = node.localName ?: node.nodeName.substringAfter(':')

    fun isElement(node: Node, ns: String?, local: String? = null): Boolean {
        if (node.nodeType != Node.ELEMENT_NODE) return false
        val element = node as Element
        if (ns != null && element.namespaceURI != ns) return false
        return local == null || local(element) == local
    }

    fun children(parent: Node): List<Element> {
        val result = ArrayList<Element>()
        var node = parent.firstChild
        while (node != null) {
            if (node.nodeType == Node.ELEMENT_NODE) result.add(node as Element)
            node = node.nextSibling
        }
        return result
    }

    fun children(parent: Node, ns: String?, local: String? = null): List<Element> =
        children(parent).filter { isElement(it, ns, local) }

    fun firstChild(parent: Node?, ns: String?, local: String? = null): Element? {
        if (parent == null) return null
        var node = parent.firstChild
        while (node != null) {
            if (isElement(node, ns, local)) return node as Element
            node = node.nextSibling
        }
        return null
    }

    fun descendants(parent: Node, ns: String?, local: String? = null): List<Element> {
        val result = ArrayList<Element>()
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node.nodeType != Node.ELEMENT_NODE) continue
            if (isElement(node, ns, local)) result.add(node as Element)
            result.addAll(descendants(node, ns, local))
        }
        return result
    }

    fun attribute(element: Element?, ns: String, local: String): String? {
        if (element == null) return null
        val value = element.getAttributeNS(ns, local)
        return if (value.isNullOrEmpty()) null else value
    }

    fun setAttribute(element: Element, ns: String, qualifiedName: String, value: String) {
        element.setAttributeNS(ns, qualifiedName, value)
    }

    fun resolvePath(baseDir: String, target: String): String {
        val raw = if (target.startsWith("/")) target.removePrefix("/") else "$baseDir/$target"
        val parts = ArrayList<String>()
        raw.replace('\\', '/').split('/').forEach { part ->
            when (part) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                else -> parts.add(part)
            }
        }
        return parts.joinToString("/")
    }
}
