package com.wampi.office.ooxml

import android.content.Context
import android.util.Base64
import com.wampi.common.ThemeManager
import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Element
import java.io.IOException

/**
 * DOCX viewer/editor.  It understands paragraphs, runs (bold / italic /
 * underline / strike / colour), simple tables and embedded pictures.  Saving
 * patches only word/document.xml inside the original package, so styles,
 * numbering, headers and media remain byte-for-byte intact.
 */
object DocxEngine {

    private data class Run(
        val text: String,
        val bold: Boolean = false,
        val italic: Boolean = false,
        val underline: Boolean = false,
        val strike: Boolean = false,
        val color: String? = null,
        val sizePt: Float? = null,
        val font: String? = null
    )

    fun buildHtml(context: Context, bytes: ByteArray): String {
        val entries = ZipStore.readAll(bytes)
        val documentBytes = entries["word/document.xml"] ?: throw IOException("В файле нет word/document.xml")
        val document = Xml.parse(documentBytes)
        val body = Xml.firstChild(document.documentElement, OoxmlNs.W, "body")
            ?: throw IOException("Повреждённая структура документа Word")
        val rels = readImageRelationships(entries)
        val imageBudget = longArrayOf(24L * 1024 * 1024, 12)
        val styles = DocxStyles.parse(entries)
        val blocks = JSONArray()
        Xml.children(body).forEachIndexed { index, element ->
            when {
                Xml.isElement(element, OoxmlNs.W, "p") -> {
                    blocks.put(paragraphBlock(element, index, entries, rels, imageBudget, styles))
                }
                Xml.isElement(element, OoxmlNs.W, "tbl") -> {
                    blocks.put(tableBlock(element, index))
                }
            }
        }
        val data = JSONObject().apply {
            put("blocks", blocks)
            put("page", readPageLayout(body))
            put("def", styles.defaults())
        }.toString()
            .replace("</", "<\\/")
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")
        val bg = ThemeManager.hex(ThemeManager.bg(context))
        val surface = ThemeManager.hex(ThemeManager.surface(context))
        val surfaceHigh = ThemeManager.hex(ThemeManager.surfaceHigh(context))
        val accent = ThemeManager.hex(ThemeManager.accent(context))
        val onAccent = ThemeManager.hex(ThemeManager.onAccent(context))
        val text = ThemeManager.hex(ThemeManager.text(context))
        val border = ThemeManager.hex(ThemeManager.border(context))
        val skulpt = try {
            val js = context.assets.open("python/skulpt.min.js").bufferedReader(Charsets.UTF_8).use { it.readText() } +
                "\n;\n" +
                context.assets.open("python/skulpt-stdlib.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
            Regex("(?i)</script").replace(js, "<\\/script")
        } catch (_: Throwable) {
            ""
        }
        val fontCss = buildCarlitoCss(context)
        return TEMPLATE
            .replace("__DATA__", data)
            .replace("__SKULPT__", skulpt)
            .replace("__FONTCSS__", fontCss)
            .replace("__BG__", bg)
            .replace("__SURFACE__", surface)
            .replace("__SURFACE_HIGH__", surfaceHigh)
            .replace("__ACCENT__", accent)
            .replace("__ON_ACCENT__", onAccent)
            .replace("__TEXT__", text)
            .replace("__BORDER__", border)
    }

    fun applyEdits(original: ByteArray, editsJson: String): ByteArray {
        val entries = ZipStore.readAll(original)
        val documentBytes = entries["word/document.xml"] ?: throw IOException("В файле нет word/document.xml")
        val document = Xml.parse(documentBytes)
        val body = Xml.firstChild(document.documentElement, OoxmlNs.W, "body")
            ?: throw IOException("Повреждённая структура документа Word")
        val section = Xml.firstChild(body, OoxmlNs.W, "sectPr")
        val originalChildren = Xml.children(body).filterNot { Xml.isElement(it, OoxmlNs.W, "sectPr") }
        val edits = JSONArray(editsJson)
        val newBlocks = ArrayList<Element>()
        val additions = LinkedHashMap<String, ByteArray>()
        val replacements = LinkedHashMap<String, ByteArray>()

        var relsDoc: org.w3c.dom.Document? = null
        var contentTypesDoc: org.w3c.dom.Document? = null
        var nextRelId = 0
        var nextDocPrId = 0
        var nextMediaIndex = 0
        var mediaPrepared = false
        var docPrPrepared = false

        fun prepareMedia() {
            if (mediaPrepared) return
            mediaPrepared = true
            val relsBytes = entries["word/_rels/document.xml.rels"]
            val rdoc = if (relsBytes != null) Xml.parse(relsBytes) else Xml.parse("<Relationships xmlns=\"${OoxmlNs.REL}\"/>")
            relsDoc = rdoc
            var maxRel = 0
            Xml.children(rdoc.documentElement).forEach { rel ->
                val m = Regex("rId(\\d+)").matchEntire(rel.getAttribute("Id"))
                val n = m?.groupValues?.get(1)?.toIntOrNull() ?: 0
                if (n > maxRel) maxRel = n
            }
            nextRelId = maxRel + 1
            val ctBytes = entries["[Content_Types].xml"]
            val cdoc = if (ctBytes != null) Xml.parse(ctBytes) else Xml.parse("<Types xmlns=\"${OoxmlNs.CT}\"/>")
            contentTypesDoc = cdoc
            var maxMedia = 0
            val nameRegex = Regex("word/media/image(\\d+)\\.[A-Za-z0-9]+")
            entries.keys.forEach { key ->
                val n = nameRegex.matchEntire(key)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                if (n > maxMedia) maxMedia = n
            }
            nextMediaIndex = maxMedia + 1
        }

        fun ensureDocPrPrepared() {
            if (docPrPrepared) return
            docPrPrepared = true
            var maxId = 0
            Xml.descendants(document.documentElement, OoxmlNs.WP, "docPr").forEach { el ->
                val id = el.getAttribute("id").toIntOrNull() ?: 0
                if (id > maxId) maxId = id
            }
            nextDocPrId = maxId + 1
        }

        for (i in 0 until edits.length()) {
            val block = edits.optJSONObject(i) ?: continue
            when (block.optString("type")) {
                "p" -> {
                    val oi = if (block.isNull("oi")) -1 else block.optInt("oi", -1)
                    val runs = block.optJSONArray("runs") ?: JSONArray()
                    val existing = originalChildren.getOrNull(oi)
                    if (existing != null && Xml.isElement(existing, OoxmlNs.W, "p")) {
                        applyParagraph(existing, runs, block, document)
                    } else {
                        val paragraph = document.createElementNS(OoxmlNs.W, "w:p")
                        val pPr = document.createElementNS(OoxmlNs.W, "w:pPr")
                        paragraph.appendChild(pPr)
                        applyParagraphFormat(pPr, block, document)
                        appendRuns(paragraph, runs, null, document)
                        newBlocks.add(paragraph)
                    }
                }
                "table" -> {
                    val oi = block.optInt("oi", -1)
                    val rows = block.optJSONArray("rows") ?: JSONArray()
                    val existing = originalChildren.getOrNull(oi)
                    if (existing != null && Xml.isElement(existing, OoxmlNs.W, "tbl")) {
                        applyTable(existing, rows, document)
                    } else {
                        newBlocks.add(buildTable(rows, document))
                    }
                }
                "media" -> {
                    val oi = block.optInt("oi", -1)
                    val existing = originalChildren.getOrNull(oi)
                    val widthPx = block.optDouble("widthPx", 0.0).toFloat()
                    if (existing != null && Xml.isElement(existing, OoxmlNs.W, "p")) {
                        if (widthPx > 1f) resizeMediaParagraph(existing, widthPx)
                    } else {
                        val images = block.optJSONArray("images")
                        val dataUri = if (images != null && images.length() > 0) images.optString(0) else ""
                        if (dataUri.startsWith("data:image/")) {
                            val parsed = parseDataUri(dataUri)
                            if (parsed != null) {
                                prepareMedia()
                                ensureDocPrPrepared()
                                val mime = parsed.first
                                val ext = when (mime) {
                                    "image/jpeg", "image/jpg" -> "jpeg"
                                    "image/gif" -> "gif"
                                    "image/webp" -> "webp"
                                    else -> "png"
                                }
                                val contentType = when (ext) {
                                    "jpeg" -> "image/jpeg"
                                    "gif" -> "image/gif"
                                    "webp" -> "image/webp"
                                    else -> "image/png"
                                }
                                val mediaPath = "word/media/image${nextMediaIndex++}.$ext"
                                val relId = "rId${nextRelId++}"
                                val docPrId = nextDocPrId++
                                additions[mediaPath] = parsed.second
                                val rels = relsDoc!!
                                val rel = rels.createElementNS(OoxmlNs.REL, "Relationship")
                                rel.setAttribute("Id", relId)
                                rel.setAttribute("Type", "http://schemas.openxmlformats.org/officeDocument/2006/relationships/image")
                                rel.setAttribute("Target", "media/" + mediaPath.substringAfterLast('/'))
                                rels.documentElement.appendChild(rel)
                                val ct = contentTypesDoc!!
                                val hasType = Xml.children(ct.documentElement).any { it.getAttribute("Extension").equals(ext, true) }
                                if (!hasType) {
                                    val def = ct.createElementNS(OoxmlNs.CT, "Default")
                                    def.setAttribute("Extension", ext)
                                    def.setAttribute("ContentType", contentType)
                                    val first = ct.documentElement.firstChild
                                    if (first != null) ct.documentElement.insertBefore(def, first) else ct.documentElement.appendChild(def)
                                }
                                val aspect = block.optDouble("aspect", 0.0).toFloat().takeIf { it > 0.05f && it < 20f } ?: 0.6f
                                val widthEmu = ((if (widthPx > 1f) widthPx else 420f) * 9525f).toLong()
                                val heightEmu = (widthEmu * aspect).toLong()
                                newBlocks.add(buildImageParagraph(document, relId, docPrId, widthEmu, heightEmu, mediaPath.substringAfterLast('/')))
                            }
                        }
                    }
                }
            }
        }

        newBlocks.forEach { block -> if (section != null) body.insertBefore(block, section) else body.appendChild(block) }
        replacements["word/document.xml"] = Xml.serialize(document)
        relsDoc?.let { replacements["word/_rels/document.xml.rels"] = Xml.serialize(it) }
        contentTypesDoc?.let { replacements["[Content_Types].xml"] = Xml.serialize(it) }
        return ZipStore.rewrite(original, replacements, additions)
    }

    // ------------------------------------------------------------------ reading

    private fun paragraphBlock(
        paragraph: Element,
        index: Int,
        entries: Map<String, ByteArray>,
        rels: Map<String, String>,
        imageBudget: LongArray,
        styles: DocxStyles
    ): JSONObject {
        val visual = Xml.descendants(paragraph, OoxmlNs.W, "drawing").isNotEmpty() ||
            Xml.descendants(paragraph, OoxmlNs.W, "pict").isNotEmpty() ||
            Xml.descendants(paragraph, OoxmlNs.W, "object").isNotEmpty()
        if (visual) {
            val images = JSONArray()
            val blips = Xml.descendants(paragraph, OoxmlNs.A, "blip")
            for (blip in blips) {
                if (imageBudget[1] <= 0) break
                val rid = Xml.attribute(blip, OoxmlNs.R, "embed") ?: continue
                val path = rels[rid] ?: continue
                val data = entries[path] ?: continue
                if (data.size > imageBudget[0]) continue
                imageBudget[0] -= data.size.toLong()
                imageBudget[1] -= 1
                val mime = imageMime(path)
                val encoded = Base64.encodeToString(data, Base64.NO_WRAP)
                images.put("data:$mime;base64,$encoded")
            }
            val extent = Xml.descendants(paragraph, OoxmlNs.WP, "extent").firstOrNull()
            val extentCx = extent?.getAttribute("cx")?.toFloatOrNull() ?: 0f
            val extentCy = extent?.getAttribute("cy")?.toFloatOrNull() ?: 0f
            return JSONObject().apply {
                put("type", "media")
                put("oi", index)
                put("images", images)
                put("widthPx", if (extentCx > 1000f) extentCx / 9525f else 420f)
                put("aspect", if (extentCx > 0f && extentCy > 0f) extentCy / extentCx else 0.6f)
            }
        }

        val runs = ArrayList<Run>()
        collectRuns(paragraph, runs)
        val pPr = Xml.firstChild(paragraph, OoxmlNs.W, "pPr")
        val styleId = Xml.firstChild(pPr, OoxmlNs.W, "pStyle")?.let { Xml.attribute(it, OoxmlNs.W, "val") }
        val style = styleId.orEmpty().lowercase()
        val blockStyle = when {
            style.startsWith("heading") || style.startsWith("заголовок") -> {
                val digit = style.lastOrNull()?.digitToIntOrNull() ?: 1
                "h" + digit.coerceIn(1, 3)
            }
            style == "title" -> "h1"
            style == "subtitle" -> "h2"
            else -> "p"
        }
        val fmt = styles.paragraph(styleId, pPr)
        // If styles.xml is missing or has no heading definitions, still give
        // semantic headings a Word-like default look.
        var size = fmt.sizePt
        var bold = fmt.bold
        var color = fmt.color
        if (blockStyle != "p" && styleId.isNullOrBlank()) {
            when (blockStyle) {
                "h1" -> { size = 16f; bold = true; color = "2F5496" }
                "h2" -> { size = 13f; bold = true; color = "2F5496" }
                "h3" -> { size = 12f; bold = true; color = "1F3864" }
            }
        }
        val list = when {
            style.contains("listnumber") || style.contains("number") -> "num"
            style.contains("listbullet") || style.contains("list") -> "bullet"
            Xml.firstChild(pPr, OoxmlNs.W, "numPr") != null -> "bullet"
            else -> ""
        }
        val firstIndentPx = (fmt.indFirstTw - fmt.indHangingTw) / 15f
        return JSONObject().apply {
            put("type", "p")
            put("oi", index)
            put("style", blockStyle)
            put("align", fmt.align)
            if (list.isNotEmpty()) put("list", list)
            put("runs", runsJson(runs))
            put("dfont", fmt.font)
            put("dsize", size)
            put("dcolor", color)
            put("dbold", bold)
            put("ditalic", fmt.italic)
            put("before", fmt.beforePt)
            put("after", fmt.afterPt)
            if (fmt.lineMultiplier != null) put("line", fmt.lineMultiplier)
            if (fmt.lineExactPt != null) put("linePx", fmt.lineExactPt * 96f / 72f)
            put("indL", fmt.indLeftTw / 15f)
            put("indR", fmt.indRightTw / 15f)
            put("indF", firstIndentPx)
            if (fmt.pageBreakBefore) put("pageBreakBefore", true)
        }
    }

    private fun readPageLayout(body: Element): JSONObject {
        val sect = Xml.firstChild(body, OoxmlNs.W, "sectPr")
        val pgSz = Xml.firstChild(sect, OoxmlNs.W, "pgSz")
        val pgMar = Xml.firstChild(sect, OoxmlNs.W, "pgMar")
        val widthTw = Xml.attribute(pgSz, OoxmlNs.W, "w")?.toFloatOrNull()?.takeIf { it > 1000f } ?: 11906f
        val heightTw = Xml.attribute(pgSz, OoxmlNs.W, "h")?.toFloatOrNull()?.takeIf { it > 1000f } ?: 16838f
        val topTw = Xml.attribute(pgMar, OoxmlNs.W, "top")?.toFloatOrNull() ?: 1440f
        val rightTw = Xml.attribute(pgMar, OoxmlNs.W, "right")?.toFloatOrNull() ?: 1440f
        val bottomTw = Xml.attribute(pgMar, OoxmlNs.W, "bottom")?.toFloatOrNull() ?: 1440f
        val leftTw = Xml.attribute(pgMar, OoxmlNs.W, "left")?.toFloatOrNull() ?: 1440f
        return JSONObject().apply {
            put("w", widthTw / 15f)
            put("h", heightTw / 15f)
            put("mt", topTw.coerceAtLeast(0f) / 15f)
            put("mr", rightTw.coerceAtLeast(0f) / 15f)
            put("mb", bottomTw.coerceAtLeast(0f) / 15f)
            put("ml", leftTw.coerceAtLeast(0f) / 15f)
        }
    }

    private fun tableBlock(table: Element, index: Int): JSONObject {
        val rowsJson = JSONArray()
        for (tr in Xml.children(table, OoxmlNs.W, "tr")) {
            val rowJson = JSONArray()
            for (tc in Xml.children(tr, OoxmlNs.W, "tc")) {
                val paras = JSONArray()
                for (p in Xml.children(tc, OoxmlNs.W, "p")) {
                    val runs = ArrayList<Run>()
                    collectRuns(p, runs)
                    paras.put(runsJson(runs))
                }
                rowJson.put(JSONObject().put("paras", paras))
            }
            rowsJson.put(rowJson)
        }
        return JSONObject().apply {
            put("type", "table")
            put("oi", index)
            put("rows", rowsJson)
        }
    }

    private fun collectRuns(parent: Element, out: MutableList<Run>) {
        for (child in Xml.children(parent)) {
            if (child.namespaceURI != OoxmlNs.W) continue
            when (Xml.local(child)) {
                "r" -> parseRun(child)?.let { out.add(it) }
                "hyperlink", "ins", "smartTag", "sdt", "sdtContent", "fldSimple", "customXml", "moveTo" ->
                    collectRuns(child, out)
                else -> Unit
            }
        }
    }

    private fun parseRun(run: Element): Run? {
        val rPr = Xml.firstChild(run, OoxmlNs.W, "rPr")
        val text = StringBuilder()
        for (child in Xml.children(run)) {
            if (child.namespaceURI != OoxmlNs.W) continue
            when (Xml.local(child)) {
                "t" -> text.append(child.textContent ?: "")
                "tab" -> text.append('\t')
                "br", "cr" -> text.append('\n')
                "noBreakHyphen" -> text.append('-')
            }
        }
        if (text.isEmpty()) return null
        val color = Xml.firstChild(rPr, OoxmlNs.W, "color")
            ?.let { Xml.attribute(it, OoxmlNs.W, "val") }
            ?.takeIf { it.matches(Regex("[0-9A-Fa-f]{6}")) }
            ?.uppercase()
        val sizePt = Xml.firstChild(rPr, OoxmlNs.W, "sz")
            ?.let { Xml.attribute(it, OoxmlNs.W, "val")?.toFloatOrNull() }
            ?.let { it / 2f }
        val fonts = Xml.firstChild(rPr, OoxmlNs.W, "rFonts")
        val font = fonts?.let {
            sequenceOf("ascii", "hAnsi", "cs")
                .mapNotNull { name -> Xml.attribute(it, OoxmlNs.W, name) }
                .firstOrNull { name -> name.isNotBlank() && !name.contains("Theme", true) && !name.startsWith("minor") && !name.startsWith("major") }
        }
        return Run(
            text = text.toString(),
            bold = flagOn(rPr, "b"),
            italic = flagOn(rPr, "i"),
            underline = flagOn(rPr, "u"),
            strike = flagOn(rPr, "strike"),
            color = color,
            sizePt = sizePt,
            font = font
        )
    }

    private fun flagOn(rPr: Element?, local: String): Boolean {
        val element = Xml.firstChild(rPr, OoxmlNs.W, local) ?: return false
        val value = Xml.attribute(element, OoxmlNs.W, "val")
        return value == null || value != "0" && !value.equals("false", true) && !value.equals("off", true)
    }

    private fun runsJson(runs: List<Run>): JSONArray {
        val array = JSONArray()
        for (run in runs) {
            val obj = JSONObject().apply { put("t", run.text) }
            if (run.bold) obj.put("b", true)
            if (run.italic) obj.put("i", true)
            if (run.underline) obj.put("u", true)
            if (run.strike) obj.put("s", true)
            if (run.color != null) obj.put("c", run.color)
            if (run.sizePt != null) obj.put("sz", run.sizePt)
            if (run.font != null) obj.put("f", run.font)
            array.put(obj)
        }
        return array
    }

    private fun readImageRelationships(entries: Map<String, ByteArray>): Map<String, String> {
        val bytes = entries["word/_rels/document.xml.rels"] ?: return emptyMap()
        return try {
            val doc = Xml.parse(bytes)
            val result = HashMap<String, String>()
            Xml.children(doc.documentElement).forEach { rel ->
                if (rel.getAttribute("TargetMode").equals("External", true)) return@forEach
                val id = rel.getAttribute("Id")
                val target = rel.getAttribute("Target")
                if (id.isNotBlank() && target.isNotBlank()) {
                    result[id] = Xml.resolvePath("word", target)
                }
            }
            result
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun imageMime(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        "webp" -> "image/webp"
        "svg" -> "image/svg+xml"
        else -> "application/octet-stream"
    }

    // ------------------------------------------------------------------ writing

    private fun parseDataUri(uri: String): Pair<String, ByteArray>? {
        if (!uri.startsWith("data:image/")) return null
        val semi = uri.indexOf(';')
        val comma = uri.indexOf(',')
        if (semi < 0 || comma < 0 || comma <= semi) return null
        val mime = uri.substring(5, semi).lowercase()
        return try {
            mime to Base64.decode(uri.substring(comma + 1), Base64.DEFAULT)
        } catch (_: Throwable) {
            null
        }
    }

    private fun applyParagraph(paragraph: Element, runs: JSONArray, block: JSONObject, document: org.w3c.dom.Document) {
        val pPr = Xml.firstChild(paragraph, OoxmlNs.W, "pPr")?.cloneNode(true) as? Element
            ?: document.createElementNS(OoxmlNs.W, "w:pPr")
        val firstRun = Xml.children(paragraph, OoxmlNs.W, "r").firstOrNull()
        val baseRPr = Xml.firstChild(firstRun, OoxmlNs.W, "rPr")?.cloneNode(true) as? Element
        while (paragraph.firstChild != null) paragraph.removeChild(paragraph.firstChild)
        paragraph.appendChild(pPr)
        applyParagraphFormat(pPr, block, document)
        appendRuns(paragraph, runs, baseRPr, document)
    }

    private fun applyParagraphFormat(pPr: Element, block: JSONObject, document: org.w3c.dom.Document) {
        // Alignment
        if (block.has("align")) {
            removeChildren(pPr, "jc")
            val raw = block.optString("align", "")
            val valName = when (raw) {
                "center" -> "center"
                "right" -> "right"
                "justify" -> "both"
                "left" -> "left"
                else -> ""
            }
            if (valName.isNotEmpty()) {
                val jc = document.createElementNS(OoxmlNs.W, "w:jc")
                Xml.setAttribute(jc, OoxmlNs.W, "w:val", valName)
                pPr.appendChild(jc)
            }
        }
        // Indents
        if (block.has("indL") || block.has("indR") || block.has("indF")) {
            removeChildren(pPr, "ind")
            val left = Math.round(block.optDouble("indL", 0.0) * 15.0).toInt()
            val right = Math.round(block.optDouble("indR", 0.0) * 15.0).toInt()
            val firstPx = block.optDouble("indF", 0.0)
            val firstTw = Math.round(Math.abs(firstPx) * 15.0).toInt()
            if (left != 0 || right != 0 || firstTw != 0) {
                val ind = document.createElementNS(OoxmlNs.W, "w:ind")
                if (left != 0) Xml.setAttribute(ind, OoxmlNs.W, "w:left", left.toString())
                if (right != 0) Xml.setAttribute(ind, OoxmlNs.W, "w:right", right.toString())
                if (firstTw != 0) {
                    if (firstPx < 0) Xml.setAttribute(ind, OoxmlNs.W, "w:hanging", firstTw.toString())
                    else Xml.setAttribute(ind, OoxmlNs.W, "w:firstLine", firstTw.toString())
                }
                pPr.appendChild(ind)
            }
        }
        // Spacing
        if (block.has("before") || block.has("after") || block.has("line") || block.has("linePx")) {
            removeChildren(pPr, "spacing")
            val before = Math.round(block.optDouble("before", 0.0) * 20.0).toInt()
            val after = Math.round(block.optDouble("after", 0.0) * 20.0).toInt()
            val linePx = if (block.has("linePx") && !block.isNull("linePx")) block.optDouble("linePx", 0.0) else 0.0
            val lineMul = block.optDouble("line", 0.0)
            val spacing = document.createElementNS(OoxmlNs.W, "w:spacing")
            Xml.setAttribute(spacing, OoxmlNs.W, "w:before", before.toString())
            Xml.setAttribute(spacing, OoxmlNs.W, "w:after", after.toString())
            if (linePx > 0.1) {
                Xml.setAttribute(spacing, OoxmlNs.W, "w:line", Math.round(linePx * 15.0).toInt().toString())
                Xml.setAttribute(spacing, OoxmlNs.W, "w:lineRule", "exact")
            } else if (lineMul > 0.1) {
                Xml.setAttribute(spacing, OoxmlNs.W, "w:line", Math.round(lineMul * 240.0).toInt().toString())
                Xml.setAttribute(spacing, OoxmlNs.W, "w:lineRule", "auto")
            }
            pPr.appendChild(spacing)
        }
    }

    private fun removeChildren(parent: Element, local: String) {
        Xml.children(parent).filter { it.namespaceURI == OoxmlNs.W && Xml.local(it) == local }.forEach { parent.removeChild(it) }
    }

    private fun appendRuns(
        paragraph: Element,
        runs: JSONArray,
        baseRPr: Element?,
        document: org.w3c.dom.Document
    ) {
        for (i in 0 until runs.length()) {
            val runObj = runs.optJSONObject(i) ?: continue
            val text = runObj.optString("t")
            if (text.isEmpty()) continue
            val parts = text.split('\n')
            for ((index, part) in parts.withIndex()) {
                if (index > 0) {
                    val brRun = document.createElementNS(OoxmlNs.W, "w:r")
                    brRun.appendChild(document.createElementNS(OoxmlNs.W, "w:br"))
                    paragraph.appendChild(brRun)
                }
                if (part.isNotEmpty()) {
                    val run = document.createElementNS(OoxmlNs.W, "w:r")
                    run.appendChild(buildRPr(runObj, baseRPr, document))
                    val t = document.createElementNS(OoxmlNs.W, "w:t")
                    Xml.setAttribute(t, OoxmlNs.XML, "xml:space", "preserve")
                    t.appendChild(document.createTextNode(part))
                    run.appendChild(t)
                    paragraph.appendChild(run)
                }
            }
        }
    }

    private fun buildRPr(
        runObj: JSONObject,
        base: Element?,
        document: org.w3c.dom.Document
    ): Element {
        val rPr = (base?.cloneNode(true) as? Element)
            ?: document.createElementNS(OoxmlNs.W, "w:rPr")
        val removable = Xml.children(rPr).filter { child ->
            child.namespaceURI == OoxmlNs.W && Xml.local(child) in setOf("b", "i", "u", "strike", "dstrike", "color")
        }
        removable.forEach { rPr.removeChild(it) }
        val font = runObj.optString("f", "")
        if (font.isNotBlank()) {
            removeChildren(rPr, "rFonts")
            val rFonts = document.createElementNS(OoxmlNs.W, "w:rFonts")
            Xml.setAttribute(rFonts, OoxmlNs.W, "w:ascii", font)
            Xml.setAttribute(rFonts, OoxmlNs.W, "w:hAnsi", font)
            Xml.setAttribute(rFonts, OoxmlNs.W, "w:cs", font)
            rPr.appendChild(rFonts)
        }
        val sizePt = runObj.optDouble("sz", 0.0)
        if (sizePt > 0.5) {
            removeChildren(rPr, "sz")
            removeChildren(rPr, "szCs")
            val halfPoints = Math.round(sizePt * 2.0).toInt().toString()
            val sz = document.createElementNS(OoxmlNs.W, "w:sz")
            Xml.setAttribute(sz, OoxmlNs.W, "w:val", halfPoints)
            rPr.appendChild(sz)
            val szCs = document.createElementNS(OoxmlNs.W, "w:szCs")
            Xml.setAttribute(szCs, OoxmlNs.W, "w:val", halfPoints)
            rPr.appendChild(szCs)
        }
        if (runObj.optBoolean("b", false)) rPr.appendChild(document.createElementNS(OoxmlNs.W, "w:b"))
        if (runObj.optBoolean("i", false)) rPr.appendChild(document.createElementNS(OoxmlNs.W, "w:i"))
        if (runObj.optBoolean("u", false)) {
            val u = document.createElementNS(OoxmlNs.W, "w:u")
            Xml.setAttribute(u, OoxmlNs.W, "w:val", "single")
            rPr.appendChild(u)
        }
        if (runObj.optBoolean("s", false)) rPr.appendChild(document.createElementNS(OoxmlNs.W, "w:strike"))
        val color = runObj.optString("c")
        if (color.matches(Regex("[0-9A-Fa-f]{6}"))) {
            val c = document.createElementNS(OoxmlNs.W, "w:color")
            Xml.setAttribute(c, OoxmlNs.W, "w:val", color.uppercase())
            rPr.appendChild(c)
        }
        return rPr
    }

    private fun applyTable(table: Element, editRows: JSONArray, document: org.w3c.dom.Document) {
        val rows = Xml.children(table, OoxmlNs.W, "tr")
        for (r in 0 until minOf(rows.size, editRows.length())) {
            val cells = Xml.children(rows[r], OoxmlNs.W, "tc")
            val editCells = editRows.optJSONArray(r) ?: continue
            for (c in 0 until minOf(cells.size, editCells.length())) {
                val cellObj = editCells.optJSONObject(c) ?: continue
                applyCell(cells[c], cellObj.optJSONArray("paras") ?: JSONArray(), document)
            }
        }
    }

    private fun applyCell(cell: Element, paras: JSONArray, document: org.w3c.dom.Document) {
        val tcPr = Xml.firstChild(cell, OoxmlNs.W, "tcPr")?.cloneNode(true) as? Element
        while (cell.firstChild != null) cell.removeChild(cell.firstChild)
        if (tcPr != null) cell.appendChild(tcPr)
        val count = maxOf(paras.length(), 1)
        for (i in 0 until count) {
            val paragraph = document.createElementNS(OoxmlNs.W, "w:p")
            val runs = paras.optJSONArray(i) ?: JSONArray()
            appendRuns(paragraph, runs, null, document)
            cell.appendChild(paragraph)
        }
    }

    private fun buildTable(rows: JSONArray, document: org.w3c.dom.Document): Element {
        val tbl = document.createElementNS(OoxmlNs.W, "w:tbl")
        val tblPr = document.createElementNS(OoxmlNs.W, "w:tblPr")
        val tblW = document.createElementNS(OoxmlNs.W, "w:tblW")
        Xml.setAttribute(tblW, OoxmlNs.W, "w:w", "0")
        Xml.setAttribute(tblW, OoxmlNs.W, "w:type", "auto")
        tblPr.appendChild(tblW)
        val borders = document.createElementNS(OoxmlNs.W, "w:tblBorders")
        listOf("top", "left", "bottom", "right", "insideH", "insideV").forEach { side ->
            val b = document.createElementNS(OoxmlNs.W, "w:$side")
            Xml.setAttribute(b, OoxmlNs.W, "w:val", "single")
            Xml.setAttribute(b, OoxmlNs.W, "w:sz", "4")
            Xml.setAttribute(b, OoxmlNs.W, "w:space", "0")
            Xml.setAttribute(b, OoxmlNs.W, "w:color", "8F98A8")
            borders.appendChild(b)
        }
        tblPr.appendChild(borders)
        tbl.appendChild(tblPr)
        val rowCount = maxOf(rows.length(), 1)
        var colCount = 1
        for (r in 0 until rows.length()) {
            val row = rows.optJSONArray(r) ?: continue
            if (row.length() > colCount) colCount = row.length()
        }
        val grid = document.createElementNS(OoxmlNs.W, "w:tblGrid")
        val colWidth = (9360 / maxOf(colCount, 1)).coerceAtLeast(400)
        for (c in 0 until colCount) {
            val gc = document.createElementNS(OoxmlNs.W, "w:gridCol")
            Xml.setAttribute(gc, OoxmlNs.W, "w:w", colWidth.toString())
            grid.appendChild(gc)
        }
        tbl.appendChild(grid)
        for (r in 0 until rowCount) {
            val tr = document.createElementNS(OoxmlNs.W, "w:tr")
            val row = rows.optJSONArray(r) ?: JSONArray()
            val cells = maxOf(row.length(), 1)
            for (c in 0 until cells) {
                val tc = document.createElementNS(OoxmlNs.W, "w:tc")
                val tcPr = document.createElementNS(OoxmlNs.W, "w:tcPr")
                val tcW = document.createElementNS(OoxmlNs.W, "w:tcW")
                Xml.setAttribute(tcW, OoxmlNs.W, "w:w", colWidth.toString())
                Xml.setAttribute(tcW, OoxmlNs.W, "w:type", "dxa")
                tcPr.appendChild(tcW)
                tc.appendChild(tcPr)
                val cellObj = row.optJSONObject(c)
                val paras = cellObj?.optJSONArray("paras") ?: JSONArray()
                val pCount = maxOf(paras.length(), 1)
                for (pi in 0 until pCount) {
                    val p = document.createElementNS(OoxmlNs.W, "w:p")
                    val runs = paras.optJSONArray(pi) ?: JSONArray()
                    appendRuns(p, runs, null, document)
                    tc.appendChild(p)
                }
                tr.appendChild(tc)
            }
            tbl.appendChild(tr)
        }
        return tbl
    }

    private fun resizeMediaParagraph(paragraph: Element, widthPx: Float) {
        val extents = Xml.descendants(paragraph, OoxmlNs.WP, "extent").filter { it.hasAttribute("cx") }
        if (extents.isEmpty()) return
        val origCx = extents[0].getAttribute("cx").toDoubleOrNull() ?: return
        if (origCx <= 0.0) return
        val targetCx = widthPx.toDouble() * 9525.0
        val scale = targetCx / origCx
        if (scale <= 0.001) return
        extents.forEach { e ->
            val cx = e.getAttribute("cx").toDoubleOrNull() ?: return@forEach
            val cy = e.getAttribute("cy").toDoubleOrNull() ?: return@forEach
            e.setAttribute("cx", Math.round(cx * scale).toString())
            e.setAttribute("cy", Math.round(cy * scale).toString())
        }
        Xml.descendants(paragraph, OoxmlNs.A, "ext")
            .filter { it.hasAttribute("cx") && it.hasAttribute("cy") && it.getAttribute("cx").toDoubleOrNull() != null }
            .forEach { e ->
                val cx = e.getAttribute("cx").toDoubleOrNull() ?: return@forEach
                val cy = e.getAttribute("cy").toDoubleOrNull() ?: return@forEach
                if (cx > 0.0) {
                    e.setAttribute("cx", Math.round(cx * scale).toString())
                    e.setAttribute("cy", Math.round(cy * scale).toString())
                }
            }
    }

    private fun buildImageParagraph(
        document: org.w3c.dom.Document,
        relId: String,
        docPrId: Int,
        widthEmu: Long,
        heightEmu: Long,
        fileName: String
    ): Element {
        fun el(ns: String, name: String, attrs: List<Pair<String, String>>? = null): Element {
            val e = document.createElementNS(ns, name)
            if (attrs != null) attrs.forEach { (k, v) -> e.setAttribute(k, v) }
            return e
        }
        val p = document.createElementNS(OoxmlNs.W, "w:p")
        val pPr = document.createElementNS(OoxmlNs.W, "w:pPr")
        val jc = document.createElementNS(OoxmlNs.W, "w:jc")
        Xml.setAttribute(jc, OoxmlNs.W, "w:val", "center")
        pPr.appendChild(jc)
        p.appendChild(pPr)
        val r = document.createElementNS(OoxmlNs.W, "w:r")
        val drawing = document.createElementNS(OoxmlNs.W, "w:drawing")
        val inline = el(OoxmlNs.WP, "wp:inline", listOf("distT" to "0", "distB" to "0", "distL" to "0", "distR" to "0"))
        inline.appendChild(el(OoxmlNs.WP, "wp:extent", listOf("cx" to widthEmu.toString(), "cy" to heightEmu.toString())))
        inline.appendChild(el(OoxmlNs.WP, "wp:effectExtent", listOf("l" to "0", "t" to "0", "r" to "0", "b" to "0")))
        inline.appendChild(el(OoxmlNs.WP, "wp:docPr", listOf("id" to docPrId.toString(), "name" to "Picture $docPrId")))
        val framePr = el(OoxmlNs.WP, "wp:cNvGraphicFramePr")
        framePr.appendChild(el(OoxmlNs.A, "a:graphicFrameLocks", listOf("noChangeAspect" to "1")))
        inline.appendChild(framePr)
        val graphic = el(OoxmlNs.A, "a:graphic")
        val graphicData = el(OoxmlNs.A, "a:graphicData", listOf("uri" to OoxmlNs.PIC))
        val pic = el(OoxmlNs.PIC, "pic:pic")
        val nv = el(OoxmlNs.PIC, "pic:nvPicPr")
        nv.appendChild(el(OoxmlNs.PIC, "pic:cNvPr", listOf("id" to docPrId.toString(), "name" to fileName)))
        nv.appendChild(el(OoxmlNs.PIC, "pic:cNvPicPr"))
        pic.appendChild(nv)
        val blipFill = el(OoxmlNs.PIC, "pic:blipFill")
        val blip = el(OoxmlNs.A, "a:blip")
        Xml.setAttribute(blip, OoxmlNs.R, "r:embed", relId)
        blipFill.appendChild(blip)
        val stretch = el(OoxmlNs.A, "a:stretch")
        stretch.appendChild(el(OoxmlNs.A, "a:fillRect"))
        blipFill.appendChild(stretch)
        pic.appendChild(blipFill)
        val spPr = el(OoxmlNs.PIC, "pic:spPr")
        val xfrm = el(OoxmlNs.A, "a:xfrm")
        xfrm.appendChild(el(OoxmlNs.A, "a:off", listOf("x" to "0", "y" to "0")))
        xfrm.appendChild(el(OoxmlNs.A, "a:ext", listOf("cx" to widthEmu.toString(), "cy" to heightEmu.toString())))
        spPr.appendChild(xfrm)
        val geom = el(OoxmlNs.A, "a:prstGeom", listOf("prst" to "rect"))
        geom.appendChild(el(OoxmlNs.A, "a:avLst"))
        spPr.appendChild(geom)
        pic.appendChild(spPr)
        graphicData.appendChild(pic)
        graphic.appendChild(graphicData)
        inline.appendChild(graphic)
        drawing.appendChild(inline)
        r.appendChild(drawing)
        p.appendChild(r)
        return p
    }

    private fun buildCarlitoCss(context: Context): String {
        val ranges = mapOf(
            "cyrillic" to "U+0301, U+0400-045F, U+0490-0491, U+04B0-04B1, U+2116",
            "latin" to "U+0000-00FF, U+0131, U+0152-0153, U+02BB-02BC, U+02C6, U+02DA, U+02DC, U+2000-206F, U+20AC, U+2122, U+2191, U+2193, U+2212, U+2215, U+FEFF, U+FFFD"
        )
        val sb = StringBuilder()
        val variants = listOf("400" to "normal", "700" to "normal", "400" to "italic", "700" to "italic")
        for ((weight, style) in variants) {
            for (subset in listOf("cyrillic", "latin")) {
                try {
                    val bytes = context.assets.open("fonts/carlito-$subset-$weight-$style.woff2").use { it.readBytes() }
                    val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                    sb.append("@font-face{font-family:'Carlito';font-style:").append(style)
                        .append(";font-weight:").append(weight)
                        .append(";font-display:swap;src:url(data:font/woff2;base64,").append(b64)
                        .append(") format('woff2');unicode-range:").append(ranges[subset]).append(";}\n")
                } catch (_: Throwable) {
                    // Font is optional; system fallback will be used.
                }
            }
        }
        return sb.toString()
    }

    // ------------------------------------------------------------------ HTML/JS

    private val TEMPLATE = """<!doctype html>
<html lang="ru"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
<style>
__FONTCSS__
  * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
  html, body { margin:0; padding:0; background:__BG__; }
  body { overflow-x:auto; -webkit-text-size-adjust:100%; }
  #stage { width: fit-content; margin: 0 auto; padding: 10px 0 30px; }
  #pages { display:flex; flex-direction:column; align-items:center; gap:14px; width:max-content; margin:0 auto; }
  .sheet {
    background:#ffffff; color:#000000; position:relative; flex:0 0 auto;
    box-shadow: 0 8px 26px rgba(0,0,0,.36); overflow:hidden;
    font-family: var(--dfont, "Calibri", "Roboto", sans-serif);
    font-size: var(--dfs, 14.66px); line-height: var(--dlh, 1.0);
  }
  .page-content { width:100%; }
  .p {
    margin: var(--mt, 0px) 0 var(--mb, 10.66px) 0;
    font-family: var(--ff, "Calibri", "Roboto", sans-serif);
    font-size: var(--fs, 14.66px);
    font-weight: var(--fw, 400);
    font-style: var(--fst, normal);
    color: var(--c, #000000);
    line-height: var(--lh, 1.0);
    padding-left: var(--pl, 0px);
    padding-right: var(--pr, 0px);
    text-indent: var(--ti, 0px);
    white-space: pre-wrap; overflow-wrap: break-word; min-height: 1em;
  }
  .p[data-list="bullet"], .p[data-list="num"] {
    padding-left: max(var(--pl, 0px), 28px);
    text-indent: 0;
    position: relative;
  }
  .p[data-list="bullet"]::before { content: "•"; position: absolute; left: max(calc(var(--pl, 0px) - 20px), 5px); top: 0; font-weight: 700; }
  .p[data-list="num"]::before { content: "–"; position: absolute; left: max(calc(var(--pl, 0px) - 20px), 5px); top: 0; font-weight: 700; }
  .tbl { border-collapse: collapse; width: 100%; margin: 2px 0 10px; table-layout: auto; font-family: inherit; font-size: inherit; line-height: 1.15; }
  .tbl td { border: 1px solid #8f98a8; padding: 2px 6px; vertical-align: top; color:#000000; white-space: pre-wrap; overflow-wrap: break-word; min-width: 22px; }
  .media { margin: 4px 0 10px; text-align: center; }
  .media img { max-width: 100%; height: auto; display: block; margin: 0 auto 5px; }
  .media .placeholder { border: 1px dashed #b8bfcc; border-radius: 8px; padding: 16px 12px; color:#555e6e; font-family: sans-serif; font-size: 12px; }

  /* --- Collapsible top sheet (arrow) --- */
  #sheetTab {
    display: none; position: fixed; top: 0; left: 0; right: 0; z-index: 72; height: 34px;
    align-items: center; gap: 8px; padding: 0 12px; background: __SURFACE__;
    border-bottom: 1px solid __BORDER__; color: __TEXT__; font-family: "Roboto", sans-serif;
    font-size: 12.5px; font-weight: 700; box-shadow: 0 2px 10px rgba(0,0,0,.22);
  }
  body.editing #sheetTab { display: flex; }
  #sheetTab .chev { color: __ACCENT__; font-size: 16px; line-height: 1; display: inline-block; transition: transform .15s; }
  body.sheet-open #sheetTab .chev { transform: rotate(180deg); }
  #sheet {
    display: none; position: fixed; top: 34px; left: 0; right: 0; z-index: 71;
    background: __SURFACE__; border-bottom: 1px solid __BORDER__; border-radius: 0 0 16px 16px;
    padding: 10px 10px 12px; box-shadow: 0 14px 34px rgba(0,0,0,.42);
    max-height: 58vh; overflow-y: auto;
  }
  body.editing.sheet-open #sheet { display: block; }
  body.editing.ruler-on #sheet { top: 66px; }
  #sheet::-webkit-scrollbar { display: none; }
  .rrow { display: flex; align-items: center; gap: 6px; overflow-x: auto; white-space: nowrap; margin-bottom: 7px; }
  .rrow:last-child { margin-bottom: 0; }
  .rrow::-webkit-scrollbar { display: none; }
  .rselect { background: __SURFACE_HIGH__; color: __TEXT__; border: 1px solid __BORDER__; border-radius: 10px; padding: 0 8px; font-size: 12.5px; height: 36px; flex: 0 0 auto; }
  .rbtn { appearance:none; background: __SURFACE_HIGH__; color: __TEXT__; border: 1px solid __BORDER__; border-radius: 10px; height: 36px; min-width: 36px; padding: 0 10px; font-size: 12.5px; font-weight: 700; white-space: nowrap; flex: 0 0 auto; }
  .rbtn.accent, .rbtn.active { background: __ACCENT__; color: __ON_ACCENT__; border-color: __ACCENT__; }
  .rsep { width: 1px; height: 24px; background: __BORDER__; flex: 0 0 auto; margin: 0 2px; }

  /* --- Fixed thin Word-like ruler at the top (always visible when enabled) --- */
  #rulerBar {
    display: none; position: fixed; top: 34px; left: 0; right: 0; z-index: 70; height: 32px;
    padding: 3px 0; background: #eef1f6; border-bottom: 1px solid #c8d0de;
    box-shadow: 0 2px 8px rgba(0,0,0,.2);
  }
  body.editing.ruler-on #rulerBar { display: block; }
  #rulerBar .ruler-inner { width: calc(100% - 16px); max-width: 860px; margin: 0 auto; }
  .ruler {
    position: relative; width: 100%; height: 26px; background: #e4e8f0; overflow: hidden;
    font-family: "Arial", "Roboto", sans-serif; touch-action: none; user-select: none;
  }
  .ruler .ruler-margin { position: absolute; top: 0; bottom: 0; background: #cdd4e1; }
  .ruler .ruler-margin.left { left: 0; }
  .ruler .ruler-margin.right { right: 0; }
  .ruler .ruler-zone {
    position: absolute; top: 0; bottom: 0; background: #f9fafc;
    border-left: 1px solid #aeb8ca; border-right: 1px solid #b9c2d2; overflow: visible;
  }
  .ruler .tick { position: absolute; bottom: 0; width: 1px; background: #9aa5b8; pointer-events: none; }
  .ruler .tick.minor { height: 4px; }
  .ruler .tick.mid { height: 6px; }
  .ruler .tick.major { height: 9px; background: #6f7b91; }
  .ruler .tick.magnet { height: 13px; width: 2px; background: #e08a00; }
  .ruler .tick-label { position: absolute; top: 2px; font-size: 8.5px; color: #5d6678; pointer-events: none; transform: translateX(-50%); }
  .ruler .tick-label.magnet { color: #b36a00; font-weight: 700; font-size: 8px; top: 1px; }
  .ruler .rmarker { position: absolute; width: 26px; height: 26px; margin-left: -13px; top: 0; touch-action: none; z-index: 3; cursor: ew-resize; }
  .ruler .rmarker::after { content:""; position: absolute; left: 7px; width: 12px; background: #2b579a; box-shadow: 0 0 0 1px rgba(255,255,255,.85); }
  .ruler .rmarker.rfirst { top: 0; height: 10px; }
  .ruler .rmarker.rfirst::after { top: 1px; height: 8px; clip-path: polygon(0 0, 100% 0, 50% 100%); }
  .ruler .rmarker.rleft { top: 9px; height: 17px; }
  .ruler .rmarker.rleft::after { top: 0; height: 14px; clip-path: polygon(50% 0, 100% 32%, 82% 32%, 82% 100%, 18% 100%, 18% 32%, 0 32%); }
  .ruler .rmarker.rright { top: 0; height: 10px; }
  .ruler .rmarker.rright::after { top: 1px; height: 8px; clip-path: polygon(0 0, 100% 0, 50% 100%); }
  .ruler .rmarker.dragging::after { background: #1f4278; box-shadow: 0 0 0 2px #ffd27a; }

  /* --- Edit mode: reflowed, readable single sheet --- */
  body.editing { padding-bottom: 0; }
  body.editing #stage { zoom: 1 !important; width: 100% !important; margin: 0; padding: var(--stageTop, 40px) 0 24px; }
  body.editing #pages { display: block; width: 100%; }
  .sheet.edit-sheet {
    width: calc(100% - 16px) !important; max-width: 860px; height: auto !important;
    min-height: 70vh; margin: 0 auto; padding: 0 14px 36px;
    overflow: visible; display: block; box-shadow: 0 8px 26px rgba(0,0,0,.36);
    font-size: 15.5px; line-height: 1.5; color:#111111 !important;
  }
  .edit-spacer { height: 12px; }
  body.editing .p {
    margin: var(--emt, 0px) 0 var(--emb, 9px) 0 !important;
    padding-left: var(--epl, 0px) !important; padding-right: var(--epr, 0px) !important;
    text-indent: var(--eti, 0px) !important; line-height: var(--elh, 1.5) !important;
    font-size: 15.5px !important; font-family: inherit !important;
    font-weight: 400 !important; font-style: normal !important;
    color: #111111 !important; outline: 1px dashed rgba(70,95,220,.25); outline-offset: 2px; border-radius: 3px;
  }
  body.editing .p[data-style="h1"] { font-size: 24px !important; font-weight: 800 !important; line-height: 1.25 !important; }
  body.editing .p[data-style="h2"] { font-size: 20px !important; font-weight: 700 !important; line-height: 1.28 !important; }
  body.editing .p[data-style="h3"] { font-size: 17px !important; font-weight: 700 !important; line-height: 1.3 !important; }
  body.editing .p[data-list="bullet"]::before { content: "•"; position: absolute; left: 4px; top: 0; font-weight: 700; }
  body.editing .p[data-list="num"]::before { content: "–"; position: absolute; left: 4px; top: 0; font-weight: 700; }
  body.editing .p:focus, body.editing .tbl td:focus { outline: 2px solid __ACCENT__; outline-offset: 2px; background: #f7f9ff; }
  body.editing .tbl { font-size: 14.5px; }
  body.editing .tbl td { outline: 1px dashed rgba(70,95,220,.25); outline-offset: 2px; }
  .media-tools { display: none; align-items: center; gap: 8px; margin: 2px 0 8px; padding: 6px 8px; background: #f3f5fa; border: 1px solid #d7dce8; border-radius: 8px; font-family: "Roboto", sans-serif; }
  body.editing .media-tools { display: flex; }
  .media-tools input[type=range] { flex: 1; accent-color: __ACCENT__; min-width: 80px; }
  .media-tools .img-size-label { font-size: 11px; color: #4b5563; white-space: nowrap; }
  body.editing .media img { max-height: 360px; width: auto; max-width: 100%; }

  /* --- Paragraph settings modal --- */
  .modal-mask {
    display: none; position: fixed; inset: 0; z-index: 90; background: rgba(0,0,0,.55);
    align-items: center; justify-content: center; padding: 18px;
  }
  .modal-mask.show { display: flex; }
  .modal-box {
    width: 100%; max-width: 430px; max-height: 88vh; overflow: auto;
    background: __SURFACE__; border: 1px solid __BORDER__; border-radius: 18px; padding: 16px;
    color: __TEXT__; font-family: "Roboto", sans-serif; box-shadow: 0 16px 40px rgba(0,0,0,.45);
  }
  .modal-title { font-size: 16px; font-weight: 700; margin-bottom: 10px; }
  .field-row { display: flex; align-items: center; gap: 10px; margin-bottom: 8px; }
  .field-row label { flex: 1; font-size: 12.5px; color: #C4CCE0; }
  .field-row input {
    width: 96px; background: __SURFACE_HIGH__; color: __TEXT__; border: 1px solid __BORDER__;
    border-radius: 10px; padding: 8px 10px; font-size: 14px; text-align: right;
  }
  .modal-actions { display: flex; gap: 8px; margin-top: 12px; }
  .modal-actions button {
    flex: 1; appearance: none; border: 1px solid __BORDER__; background: __SURFACE_HIGH__; color: __TEXT__;
    border-radius: 12px; padding: 11px 8px; font-size: 13px; font-weight: 700;
  }
  .modal-actions button.accent { background: __ACCENT__; color: __ON_ACCENT__; border-color: __ACCENT__; }
</style></head>
<body>
<div id="root"></div>
<script>__SKULPT__</script>
<script>
const DOC = __DATA__;
const DATA = DOC.blocks || [];
const PAGE = DOC.page || { w: 793.7, h: 1122.5, mt: 96, mr: 96, mb: 96, ml: 96 };
const DEF = DOC.def || { font: 'Calibri', size: 11, color: '000000', line: 1.0, after: 0 };
const CM_PX = 37.7952755906;
const FONTS = ['Calibri', 'Arial', 'Times New Roman', 'Georgia', 'Cambria', 'Verdana', 'Tahoma', 'Courier New', 'Roboto', 'PT Serif', 'Comic Sans MS'];
const SIZES = [8, 9, 10, 11, 12, 14, 16, 18, 20, 22, 24, 28, 32, 36, 48, 72];
let editing = false;
let zoomMode = 'width';
let zoomScale = 1;
let nextOi = 100000;
DATA.forEach(function(b) { if (typeof b.oi === 'number' && b.oi >= nextOi) nextOi = b.oi + 1; });
let imagesSettled = !DATA.some(function(b) { return b.type === 'media' && b.images && b.images.length; });
let activeP = null;
let savedRange = null;
let currentAlign = 'left';
let rulerVisible = false;

function esc(s) { return String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;'); }
function fontStack(name) {
  const n = String(name || DEF.font || 'Calibri').replace(/['";]/g, '');
  const lower = n.toLowerCase();
  if (lower === 'calibri') return "'Carlito', 'Calibri', 'Segoe UI', 'Roboto', sans-serif";
  if (lower === 'cambria') return "'Caladea', 'Cambria', 'Noto Serif', 'Georgia', serif";
  if (lower.indexOf('cambria') >= 0 || lower.indexOf('times') >= 0 || lower.indexOf('georgia') >= 0 || lower.indexOf('garamond') >= 0 || lower.indexOf('serif') >= 0) {
    return "'" + n + "', 'Noto Serif', 'Georgia', 'Times New Roman', serif";
  }
  return "'" + n + "', 'Carlito', 'Calibri', 'Segoe UI', 'Roboto', sans-serif";
}
function contentWidthPx() { return PAGE.w - PAGE.ml - PAGE.mr; }
function notifyChanged() { if (window.AndroidCode) { /* not used in Office */ } }

function renderRuns(runs, b, forEdit) {
  if (!runs) return '';
  return runs.map(function(r) {
    let inner = esc(r.t || '').replace(/\n/g, '<br>');
    if (r.u) inner = '<u>' + inner + '</u>';
    if (r.i) inner = '<i>' + inner + '</i>';
    if (r.b) inner = '<b>' + inner + '</b>';
    if (r.s) inner = '<s>' + inner + '</s>';
    let style = '';
    if (r.c) style += 'color:#' + esc(r.c) + ';';
    if (r.sz) style += 'font-size:' + (Number(r.sz) * 96 / 72) + 'px;';
    if (r.f) style += 'font-family:' + fontStack(r.f) + ';';
    if (style) inner = '<span style="' + style + '">' + inner + '</span>';
    return inner;
  }).join('');
}

function applyBlockDataset(el, b) {
  el.dataset.indl = String(b.indL || 0);
  el.dataset.indr = String(b.indR || 0);
  el.dataset.indf = String(b.indF || 0);
  el.dataset.before = String((b.before !== undefined && b.before !== null) ? b.before : 0);
  el.dataset.after = String((b.after !== undefined && b.after !== null) ? b.after : (DEF.after !== undefined ? DEF.after : 0));
  el.dataset.line = String(b.line || DEF.line || 1);
  el.dataset.linepx = String(b.linePx || 0);
}

function buildBlockElement(b, forEdit) {
  if (b.type === 'p') {
    const d = document.createElement('div');
    d.className = 'p';
    d.setAttribute('data-style', b.style || 'p');
    d.setAttribute('data-oi', (b.oi === null || b.oi === undefined) ? 'new' : String(b.oi));
    applyBlockDataset(d, b);
    if (forEdit) {
      d.style.textAlign = b.align || 'left';
    } else {
      d.style.setProperty('--fs', ((b.dsize || DEF.size || 11) * 96 / 72) + 'px');
      d.style.setProperty('--ff', fontStack(b.dfont));
      d.style.setProperty('--c', '#' + (b.dcolor || DEF.color || '000000'));
      d.style.setProperty('--fw', b.dbold ? '700' : '400');
      d.style.setProperty('--fst', b.ditalic ? 'italic' : 'normal');
      d.style.setProperty('--mt', ((b.before || 0) * 96 / 72) + 'px');
      d.style.setProperty('--mb', (((b.after !== undefined && b.after !== null) ? b.after : (DEF.after !== undefined ? DEF.after : 0)) * 96 / 72) + 'px');
      d.style.setProperty('--lh', b.linePx ? (b.linePx + 'px') : String(b.line || DEF.line || 1));
      d.style.setProperty('--pl', (b.indL || 0) + 'px');
      d.style.setProperty('--pr', (b.indR || 0) + 'px');
      d.style.setProperty('--ti', (b.indF || 0) + 'px');
      d.style.textAlign = b.align || 'left';
    }
    if (b.list) d.setAttribute('data-list', b.list);
    const html = renderRuns(b.runs, b, forEdit);
    d.innerHTML = html || '<br>';
    return d;
  }
  if (b.type === 'media') {
    const fig = document.createElement('div');
    fig.className = 'media';
    fig.setAttribute('data-oi', (b.oi === null || b.oi === undefined) ? 'new' : String(b.oi));
    const cw = contentWidthPx();
    const hasImgs = b.images && b.images.length;
    let width = b.widthPx ? Math.min(b.widthPx, cw) : Math.min(cw * 0.8, 460);
    if (width < 40) width = 40;
    fig.dataset.widthpx = String(width);
    fig.dataset.aspect = String(b.aspect || 0.6);
    if (hasImgs) {
      const imgs = [];
      b.images.forEach(function(src) {
        const im = document.createElement('img');
        im.src = src;
        im.style.width = width + 'px';
        im.style.maxWidth = '100%';
        im.style.height = 'auto';
        fig.appendChild(im);
        imgs.push(im);
      });
      if (forEdit) {
        const tools = document.createElement('div');
        tools.className = 'media-tools';
        const range = document.createElement('input');
        range.type = 'range'; range.min = '15'; range.max = '100'; range.step = '1';
        range.value = String(Math.max(15, Math.min(100, Math.round(width / cw * 100))));
        const lbl = document.createElement('span');
        lbl.className = 'img-size-label';
        lbl.textContent = 'Ширина: ' + (width / CM_PX).toFixed(1) + ' см';
        range.addEventListener('input', function() {
          const nw = cw * parseFloat(range.value) / 100;
          imgs.forEach(function(im) { im.style.width = nw + 'px'; });
          fig.dataset.widthpx = String(nw);
          lbl.textContent = 'Ширина: ' + (nw / CM_PX).toFixed(1) + ' см';
        });
        tools.appendChild(range);
        tools.appendChild(lbl);
        fig.appendChild(tools);
      }
    } else {
      fig.innerHTML = '<div class="placeholder">Рисунок или объект — сохраняется без изменений</div>';
    }
    return fig;
  }
  if (b.type === 'table') {
    const t = document.createElement('table');
    t.className = 'tbl';
    t.setAttribute('data-oi', (b.oi === null || b.oi === undefined) ? 'new' : String(b.oi));
    (b.rows || []).forEach(function(row) {
      const tr = document.createElement('tr');
      row.forEach(function(cell) {
        const td = document.createElement('td');
        td.innerHTML = (cell.paras || []).map(function(rs) { return renderRuns(rs, b, forEdit); }).join('<br>') || '<br>';
        tr.appendChild(td);
      });
      t.appendChild(tr);
    });
    return t;
  }
  return document.createElement('div');
}

function newSheet() {
  const host = document.getElementById('pages');
  const s = document.createElement('div');
  s.className = 'sheet';
  s.style.width = PAGE.w + 'px';
  s.style.height = PAGE.h + 'px';
  s.style.padding = PAGE.mt + 'px ' + PAGE.mr + 'px ' + PAGE.mb + 'px ' + PAGE.ml + 'px';
  s.style.setProperty('--dfs', ((DEF.size || 11) * 96 / 72) + 'px');
  s.style.setProperty('--dlh', String(DEF.line || 1));
  s.style.setProperty('--dfont', fontStack(DEF.font));
  const content = document.createElement('div');
  content.className = 'page-content';
  content.style.width = (PAGE.w - PAGE.ml - PAGE.mr) + 'px';
  s.appendChild(content);
  host.appendChild(s);
  return { sheet: s, content: content };
}
function outerHeight(el) {
  const cs = getComputedStyle(el);
  return el.getBoundingClientRect().height + parseFloat(cs.marginTop || '0') + parseFloat(cs.marginBottom || '0');
}
function renderView() {
  const stage = document.getElementById('stage');
  stage.style.zoom = '1';
  const host = document.getElementById('pages');
  host.innerHTML = '';
  const contentHeight = PAGE.h - PAGE.mt - PAGE.mb;
  let cur = newSheet();
  let used = 0;
  DATA.forEach(function(b) {
    if (b.pageBreakBefore && cur.content.children.length > 0) {
      cur = newSheet();
      used = 0;
    }
    const el = buildBlockElement(b, false);
    cur.content.appendChild(el);
    let h = outerHeight(el);
    if (used + h > contentHeight + 0.5 && cur.content.children.length > 1) {
      cur.content.removeChild(el);
      cur = newSheet();
      used = 0;
      cur.content.appendChild(el);
      h = outerHeight(el);
    }
    used += h;
  });
  applyZoom();
  if (!imagesSettled) {
    imagesSettled = true;
    setTimeout(function() { if (!editing) renderView(); }, 320);
  }
}

/* ---------- edit mode ---------- */
function updateStageTop() {
  if (!editing) { document.documentElement.style.removeProperty('--stageTop'); return; }
  let top = 34 + (rulerVisible ? 32 : 0) + 6;
  if (document.body.classList.contains('sheet-open')) {
    const sh = document.getElementById('sheet');
    if (sh) {
      const bottom = sh.getBoundingClientRect().bottom;
      if (bottom > 0) top = Math.max(top, bottom + 6);
    }
  }
  document.documentElement.style.setProperty('--stageTop', Math.round(top) + 'px');
}
function ensureActiveVisible() {
  if (!editing) return;
  const p = (activeP && document.contains(activeP)) ? activeP : document.querySelector('#pages .edit-sheet .p');
  if (!p) return;
  const sh = document.getElementById('sheet');
  const sheetOpen = document.body.classList.contains('sheet-open');
  const bottomBar = sheetOpen && sh ? sh.getBoundingClientRect().bottom : (rulerVisible ? 66 : 34);
  const minTop = bottomBar + 10;
  const maxBottom = window.innerHeight - 24;
  const rect = p.getBoundingClientRect();
  if (rect.top < minTop) {
    window.scrollBy(0, rect.top - minTop);
  } else if (rect.bottom > maxBottom && rect.height < (maxBottom - minTop)) {
    window.scrollBy(0, rect.bottom - maxBottom);
  }
}
function toggleSheet(open) {
  if (typeof open !== 'boolean') open = !document.body.classList.contains('sheet-open');
  const willOpen = open && editing;
  document.body.classList.toggle('sheet-open', willOpen);
  updateStageTop();
  if (willOpen) {
    requestAnimationFrame(function() { updateStageTop(); ensureActiveVisible(); });
  }
}
function rulerGeometry() {
  const contentCm = contentWidthPx() / CM_PX;
  const zone = document.querySelector('#rulerEl .ruler-zone');
  const zoneW = zone ? zone.clientWidth : 300;
  return { contentCm: contentCm, zoneW: zoneW, scale: (zoneW > 0 ? zoneW : 300) / contentCm };
}
function fmtCmValue(px) {
  const v = Math.round((px / CM_PX) * 100) / 100;
  return String(v);
}
function renderEdit() {
  const host = document.getElementById('pages');
  host.innerHTML = '';
  const sheet = document.createElement('div');
  sheet.className = 'sheet edit-sheet';
  sheet.style.fontFamily = fontStack(DEF.font);
  sheet.style.setProperty('--dfont', fontStack(DEF.font));
  const spacer = document.createElement('div');
  spacer.className = 'edit-spacer';
  sheet.appendChild(spacer);
  DATA.forEach(function(b) { sheet.appendChild(buildBlockElement(b, true)); });
  host.appendChild(sheet);
  sheet.querySelectorAll('.p, .tbl td').forEach(function(el) {
    el.contentEditable = 'true';
    el.spellcheck = false;
  });
  sheet.querySelectorAll('.p').forEach(function(p) { applyParaVisual(p); });
  if (!activeP || !document.contains(activeP)) activeP = sheet.querySelector('.p');
  document.body.classList.toggle('ruler-on', rulerVisible);
  if (rulerVisible) { buildRulerTicks(); syncRuler(); }
  if (!sheet.dataset.bound) {
    sheet.dataset.bound = '1';
    sheet.addEventListener('focusin', function(e) {
      const p = e.target && e.target.closest ? e.target.closest('.p') : null;
      if (p) { activeP = p; if (rulerVisible) syncRuler(); updateAlignButtons(p.style.textAlign || 'left'); }
    });
  }
  updateRulerToggleButton();
  updateStageTop();
}
function applyParaVisual(p) {
  const indL = parseFloat(p.dataset.indl || '0');
  const indR = parseFloat(p.dataset.indr || '0');
  const indF = parseFloat(p.dataset.indf || '0');
  const before = parseFloat(p.dataset.before || '0');
  const after = parseFloat(p.dataset.after !== undefined ? p.dataset.after : String(DEF.after !== undefined ? DEF.after : 0));
  const line = parseFloat(p.dataset.line || DEF.line || '1');
  const linePx = parseFloat(p.dataset.linepx || '0');
  const listOffset = p.dataset.list ? 18 : 0;
  p.style.setProperty('--epl', Math.max(0, indL + listOffset) + 'px');
  p.style.setProperty('--epr', Math.max(0, indR) + 'px');
  p.style.setProperty('--eti', indF + 'px');
  p.style.setProperty('--emt', (before * 96 / 72) + 'px');
  p.style.setProperty('--emb', (after * 96 / 72) + 'px');
  p.style.setProperty('--elh', linePx > 0 ? (linePx + 'px') : String(line || 1));
}
function buildRulerTicks() {
  const zone = document.querySelector('#rulerEl .ruler-zone');
  if (!zone) return;
  zone.querySelectorAll('.tick, .tick-label, .rmarker').forEach(function(el) { el.remove(); });
  const geo = rulerGeometry();
  const scale = geo.scale;
  const contentCm = geo.contentCm;
  const maxI = Math.floor(contentCm * 4 + 0.0001);
  for (let i = 0; i <= maxI; i++) {
    const cm = i / 4;
    const x = cm * scale;
    const tick = document.createElement('div');
    tick.className = 'tick ' + ((i % 4 === 0) ? 'major' : ((i % 2 === 0) ? 'mid' : 'minor'));
    tick.style.left = x.toFixed(1) + 'px';
    zone.appendChild(tick);
    if (i % 4 === 0) {
      const lab = document.createElement('div');
      lab.className = 'tick-label';
      lab.style.left = x.toFixed(1) + 'px';
      lab.textContent = String(i / 4);
      zone.appendChild(lab);
    }
    if (i === 5) {
      const mag = document.createElement('div');
      mag.className = 'tick magnet';
      mag.style.left = x.toFixed(1) + 'px';
      zone.appendChild(mag);
      const mlab = document.createElement('div');
      mlab.className = 'tick-label magnet';
      mlab.style.left = x.toFixed(1) + 'px';
      mlab.textContent = '1.25';
      zone.appendChild(mlab);
    }
  }
  ['rfirst', 'rleft', 'rright'].forEach(function(cls) {
    const m = document.createElement('div');
    m.className = 'rmarker ' + cls;
    m.setAttribute('data-m', cls);
    zone.appendChild(m);
  });
  let drag = null;
  function snapCm(v) {
    const maxCm = contentCm;
    v = Math.max(0, Math.min(maxCm, v));
    let snapped = Math.abs(v - 1.25) <= 0.18 ? 1.25 : Math.round(v * 4) / 4;
    if (Math.abs(snapped - 1.25) < 0.001) snapped = 1.25;
    return Math.max(0, Math.min(maxCm, snapped));
  }
  zone.querySelectorAll('.rmarker').forEach(function(m) {
    m.addEventListener('pointerdown', function(ev) {
      if (!activeP) return;
      ev.preventDefault(); ev.stopPropagation();
      drag = m.getAttribute('data-m');
      m.classList.add('dragging');
      try { m.setPointerCapture(ev.pointerId); } catch (e) {}
    });
    m.addEventListener('pointermove', function(ev) {
      if (!drag || !activeP) return;
      ev.preventDefault();
      const rect = zone.getBoundingClientRect();
      if (!rect.width) return;
      const vCm = (ev.clientX - rect.left) / scale;
      let indL = parseFloat(activeP.dataset.indl || '0');
      let indR = parseFloat(activeP.dataset.indr || '0');
      let indF = parseFloat(activeP.dataset.indf || '0');
      if (drag === 'rleft') {
        const maxL = Math.max(0, contentCm - indR / CM_PX - 0.25);
        const cmL = Math.min(snapCm(vCm), maxL);
        indL = cmL * CM_PX;
      } else if (drag === 'rfirst') {
        const cmFirst = snapCm(vCm);
        indF = cmFirst * CM_PX - indL;
      } else if (drag === 'rright') {
        const rawR = contentCm - vCm;
        const maxR = Math.max(0, contentCm - indL / CM_PX - 0.25);
        const cmR = Math.min(snapCm(rawR), maxR);
        indR = cmR * CM_PX;
      }
      activeP.dataset.indl = indL.toFixed(2);
      activeP.dataset.indr = indR.toFixed(2);
      activeP.dataset.indf = indF.toFixed(2);
      applyParaVisual(activeP);
      syncRuler();
    });
    function endDrag(ev) {
      if (drag) {
        drag = null;
        m.classList.remove('dragging');
        try { m.releasePointerCapture(ev.pointerId); } catch (e) {}
      }
    }
    m.addEventListener('pointerup', endDrag);
    m.addEventListener('pointercancel', endDrag);
  });
  syncRuler();
}
function syncRuler() {
  if (!rulerVisible) return;
  const zone = document.querySelector('#rulerEl .ruler-zone');
  if (!zone) return;
  const geo = rulerGeometry();
  const scale = geo.scale;
  const contentCm = geo.contentCm;
  const p = (activeP && document.contains(activeP)) ? activeP : document.querySelector('#pages .edit-sheet .p');
  const indL = p ? parseFloat(p.dataset.indl || '0') : 0;
  const indR = p ? parseFloat(p.dataset.indr || '0') : 0;
  const indF = p ? parseFloat(p.dataset.indf || '0') : 0;
  const cmL = Math.max(0, Math.min(contentCm, indL / CM_PX));
  const cmFirst = Math.max(0, Math.min(contentCm, (indL + indF) / CM_PX));
  const cmR = Math.max(0, Math.min(contentCm, contentCm - indR / CM_PX));
  const mf = zone.querySelector('.rmarker.rfirst');
  const ml = zone.querySelector('.rmarker.rleft');
  const mr = zone.querySelector('.rmarker.rright');
  if (mf) mf.style.left = (cmFirst * scale) + 'px';
  if (ml) ml.style.left = (cmL * scale) + 'px';
  if (mr) mr.style.left = (cmR * scale) + 'px';
}
function toggleRuler() {
  rulerVisible = !rulerVisible;
  document.body.classList.toggle('ruler-on', rulerVisible && editing);
  if (rulerVisible) { buildRulerTicks(); syncRuler(); }
  updateRulerToggleButton();
  if (editing) {
    updateStageTop();
    requestAnimationFrame(updateStageTop);
  }
  if (rulerVisible && activeP) {
    try { activeP.scrollIntoView({ block: 'nearest' }); } catch (e) {}
  }
}
function updateRulerToggleButton() {
  const btn = document.getElementById('rulerToggle');
  if (btn) {
    btn.classList.toggle('active', rulerVisible);
    btn.textContent = rulerVisible ? 'Линейка ✓' : 'Линейка';
  }
}

function selectBlockForRange(range) {
  const node = range.startContainer;
  const el = node.nodeType === 3 ? node.parentElement : node;
  if (!el || !el.closest) return null;
  return el.closest('#pages .edit-sheet .p, #pages .edit-sheet .tbl td');
}
function findActiveParagraph() {
  const sel = window.getSelection();
  if (sel && sel.rangeCount) {
    const node = sel.getRangeAt(0).startContainer;
    const el = node.nodeType === 3 ? node.parentElement : node;
    const p = el && el.closest ? el.closest('#pages .edit-sheet .p') : null;
    if (p) return p;
  }
  if (savedRange) {
    const p = selectBlockForRange(savedRange);
    if (p && p.classList.contains('p')) return p;
    const parent = p && p.closest ? p.closest('.p') : null;
    if (parent) return parent;
  }
  return activeP && document.contains(activeP) ? activeP : null;
}
function updateAlignButtons(align) {
  currentAlign = align || 'left';
  document.querySelectorAll('#ribbon .align-btn').forEach(function(b) {
    b.classList.toggle('active', b.getAttribute('data-align') === currentAlign);
  });
}
function setAlign(align) {
  const p = findActiveParagraph();
  if (!p) return;
  p.style.textAlign = align;
  activeP = p;
  updateAlignButtons(align);
}
function applyInlineStyle(prop, value) {
  if (!editing) return;
  const sel = window.getSelection();
  if (savedRange) { sel.removeAllRanges(); sel.addRange(savedRange); }
  if (!sel.rangeCount) return;
  let range = sel.getRangeAt(0);
  const block = selectBlockForRange(range);
  if (!block) return;
  if (range.collapsed) {
    range = document.createRange();
    range.selectNodeContents(block);
  }
  if (block.classList.contains('p') && !block.textContent.trim()) return;
  const span = document.createElement('span');
  span.style[prop] = value;
  try {
    range.surroundContents(span);
  } catch (e) {
    const frag = range.extractContents();
    span.appendChild(frag);
    range.insertNode(span);
  }
  const r2 = document.createRange();
  r2.selectNodeContents(span);
  sel.removeAllRanges();
  sel.addRange(r2);
  savedRange = r2.cloneRange();
  if (block.classList.contains('p')) activeP = block;
}
function applyFont(name) { applyInlineStyle('fontFamily', "'" + name + "'"); }
function applySize(pt) { applyInlineStyle('fontSize', pt + 'pt'); }

document.addEventListener('selectionchange', function() {
  if (!editing) return;
  const sel = window.getSelection();
  if (!sel || !sel.rangeCount) return;
  const range = sel.getRangeAt(0);
  const block = selectBlockForRange(range);
  if (!block) return;
  savedRange = range.cloneRange();
  if (block.classList.contains('p')) {
    activeP = block;
    syncRuler();
    updateAlignButtons(block.style.textAlign || 'left');
  }
});

/* ---------- paragraph settings modal ---------- */
function openParaModal() {
  if (!editing) return;
  const p = findActiveParagraph();
  if (!p) return;
  activeP = p;
  const get = function(k, d) { const v = parseFloat(p.dataset[k]); return isNaN(v) ? d : v; };
  document.getElementById('fIndL').value = (get('indl', 0) / CM_PX).toFixed(2);
  document.getElementById('fIndR').value = (get('indr', 0) / CM_PX).toFixed(2);
  document.getElementById('fIndF').value = (get('indf', 0) / CM_PX).toFixed(2);
  document.getElementById('fBefore').value = String(get('before', 0));
  document.getElementById('fAfter').value = String(get('after', DEF.after !== undefined ? DEF.after : 0));
  const lp = get('linepx', 0);
  document.getElementById('fLine').value = lp > 0 ? (lp * 72 / 96).toFixed(1) : String(get('line', DEF.line || 1));
  document.getElementById('paraModal').classList.add('show');
}
function closeParaModal() { document.getElementById('paraModal').classList.remove('show'); }
function numVal(id, fallback) {
  const v = parseFloat(String(document.getElementById(id).value || '').replace(',', '.'));
  return isNaN(v) ? fallback : v;
}
function applyParaModal(reset) {
  const p = findActiveParagraph() || activeP;
  if (p) {
    activeP = p;
    if (reset) {
      p.dataset.indl = '0'; p.dataset.indr = '0'; p.dataset.indf = '0';
      p.dataset.before = '0'; p.dataset.after = String(DEF.after !== undefined ? DEF.after : 0); p.dataset.line = String(DEF.line || 1); p.dataset.linepx = '0';
    } else {
      p.dataset.indl = (Math.max(-5, Math.min(10, numVal('fIndL', 0))) * CM_PX).toFixed(2);
      p.dataset.indr = (Math.max(0, Math.min(10, numVal('fIndR', 0))) * CM_PX).toFixed(2);
      p.dataset.indf = (Math.max(-5, Math.min(10, numVal('fIndF', 0))) * CM_PX).toFixed(2);
      p.dataset.before = String(Math.max(0, Math.min(200, numVal('fBefore', 0))));
      p.dataset.after = String(Math.max(0, Math.min(200, numVal('fAfter', DEF.after !== undefined ? DEF.after : 0))));
      p.dataset.line = String(Math.max(0.7, Math.min(4, numVal('fLine', DEF.line || 1))));
      p.dataset.linepx = '0';
    }
    applyParaVisual(p);
    syncRuler();
  }
  closeParaModal();
}
function openInsertMenu() {
  if (window.AndroidDoc && AndroidDoc.openInsertMenu) AndroidDoc.openInsertMenu();
}

/* ---------- edit lifecycle ---------- */
function enterEdit() {
  editing = true;
  document.body.classList.add('editing');
  document.body.classList.remove('sheet-open');
  try { document.execCommand('styleWithCSS', false, false); } catch (e) {}
  activeP = null; savedRange = null;
  renderEdit();
  if (window.AndroidDoc) window.AndroidDoc.onModeChanged(true);
}
function exitEdit() {
  if (!editing) return;
  closeParaModal();
  document.body.classList.remove('sheet-open');
  document.body.classList.remove('ruler-on');
  document.documentElement.style.removeProperty('--stageTop');
  const blocks = JSON.parse(collect());
  mergeBlocksIntoData(blocks);
  editing = false;
  activeP = null;
  document.body.classList.remove('editing');
  renderView();
  applyZoom();
  if (window.AndroidDoc) window.AndroidDoc.onModeChanged(false);
}
function fmt(command) {
  if (savedRange) { const sel = window.getSelection(); sel.removeAllRanges(); sel.addRange(savedRange); }
  document.execCommand(command, false, null);
}
function addParagraph() {
  const host = document.querySelector('.edit-sheet');
  if (!host) return;
  const d = document.createElement('div');
  d.className = 'p';
  d.setAttribute('data-oi', 'new');
  d.setAttribute('data-style', 'p');
  applyBlockDataset(d, { before: 0, after: (DEF.after !== undefined ? DEF.after : 0), line: (DEF.line || 1) });
  d.style.textAlign = 'left';
  d.innerHTML = '<br>';
  d.contentEditable = 'true';
  d.spellcheck = false;
  host.appendChild(d);
  d.focus();
  const range = document.createRange();
  range.selectNodeContents(d);
  range.collapse(false);
  const sel = window.getSelection();
  sel.removeAllRanges();
  sel.addRange(range);
  activeP = d;
  applyParaVisual(d);
  syncRuler();
  d.scrollIntoView({ block: 'center', behavior: 'smooth' });
}

/* ---------- collecting runs and blocks ---------- */
function collectRuns(node) {
  const runs = [];
  let current = null;
  function push(text, flags) {
    if (!text) return;
    const key = (flags.b ? 'b' : '') + (flags.i ? 'i' : '') + (flags.u ? 'u' : '') + (flags.s ? 's' : '') + '|' + (flags.c || '') + '|' + (flags.f || '') + '|' + (flags.sz || '');
    if (current && current.key === key) { current.r.t += text; return; }
    current = { key: key, r: { t: text } };
    if (flags.b) current.r.b = true;
    if (flags.i) current.r.i = true;
    if (flags.u) current.r.u = true;
    if (flags.s) current.r.s = true;
    if (flags.c) current.r.c = flags.c;
    if (flags.f) current.r.f = flags.f;
    if (flags.sz) current.r.sz = flags.sz;
    runs.push(current.r);
  }
  function walk(n, flags) {
    if (n.nodeType === 3) { push((n.nodeValue || '').replace(/\u00a0/g, ' '), flags); return; }
    if (n.nodeType !== 1) return;
    const tag = n.tagName.toLowerCase();
    if (tag === 'br') { push('\n', flags); return; }
    const f = { b: flags.b, i: flags.i, u: flags.u, s: flags.s, c: flags.c, f: flags.f, sz: flags.sz };
    if (tag === 'b' || tag === 'strong') f.b = true;
    if (tag === 'i' || tag === 'em') f.i = true;
    if (tag === 'u') f.u = true;
    if (tag === 's' || tag === 'strike' || tag === 'del') f.s = true;
    const style = (n.getAttribute('style') || '').toLowerCase();
    const cm = style.match(/color\s*:\s*#([0-9a-f]{6})/);
    if (cm) f.c = cm[1].toUpperCase();
    let inlineFont = '';
    if (n.style && n.style.fontFamily) inlineFont = n.style.fontFamily.split(',')[0];
    if (!inlineFont && tag === 'font' && n.getAttribute('face')) inlineFont = n.getAttribute('face');
    inlineFont = String(inlineFont || '').replace(/['";]/g, '').trim();
    if (inlineFont) f.f = inlineFont;
    let fs = n.style && n.style.fontSize ? String(n.style.fontSize) : '';
    if (fs) {
      let pt = 0;
      if (fs.indexOf('pt') >= 0) pt = parseFloat(fs);
      else if (fs.indexOf('px') >= 0) pt = parseFloat(fs) * 0.75;
      if (!isNaN(pt) && pt > 0) f.sz = Math.round(pt * 2) / 2;
    }
    if (tag === 'div' || tag === 'p') {
      if (runs.length) push('\n', flags);
      n.childNodes.forEach(function(c) { walk(c, f); });
      return;
    }
    n.childNodes.forEach(function(c) { walk(c, f); });
  }
  node.childNodes.forEach(function(c) { walk(c, { b:false, i:false, u:false, s:false, c:null, f:null, sz:null }); });
  return runs;
}
function cleanRuns(runs) {
  while (runs.length && runs[runs.length - 1].t.replace(/\n/g, '') === '') runs.pop();
  while (runs.length && runs[0].t.replace(/\n/g, '') === '') runs.shift();
  return runs;
}
function runsToParas(runs) {
  const paras = [[]];
  runs.forEach(function(r) {
    const parts = String(r.t || '').split('\n');
    parts.forEach(function(part, idx) {
      if (idx > 0) paras.push([]);
      if (part.length) {
        const copy = Object.assign({}, r);
        copy.t = part;
        paras[paras.length - 1].push(copy);
      }
    });
  });
  return paras;
}
function numData(el, key, def) {
  const v = parseFloat(el.dataset[key]);
  return isNaN(v) ? def : v;
}
function collect() {
  const blocks = [];
  document.querySelectorAll('#pages .p, #pages .tbl, #pages .media').forEach(function(el) {
    if (el.classList.contains('p')) {
      const rawOi = el.getAttribute('data-oi');
      const oi = (rawOi === null || rawOi === 'new' || isNaN(parseInt(rawOi, 10))) ? null : parseInt(rawOi, 10);
      blocks.push({
        type: 'p', oi: oi, style: el.getAttribute('data-style') || 'p',
        align: el.style.textAlign || '',
        runs: cleanRuns(collectRuns(el)),
        indL: numData(el, 'indl', 0), indR: numData(el, 'indr', 0), indF: numData(el, 'indf', 0),
        before: numData(el, 'before', 0), after: numData(el, 'after', (DEF.after !== undefined ? DEF.after : 0)), line: numData(el, 'line', (DEF.line || 1)),
        linePx: numData(el, 'linepx', 0)
      });
    } else if (el.classList.contains('media')) {
      const rawOi = el.getAttribute('data-oi');
      const oi = (rawOi === null || rawOi === 'new' || isNaN(parseInt(rawOi, 10))) ? null : parseInt(rawOi, 10);
      const imgs = [];
      el.querySelectorAll('img').forEach(function(im) { imgs.push(im.src); });
      let wpx = parseFloat(el.dataset.widthpx || '0');
      const firstImg = el.querySelector('img');
      if ((!wpx || wpx <= 0) && firstImg) wpx = firstImg.getBoundingClientRect().width / zoomScale;
      blocks.push({
        type: 'media', oi: oi, widthPx: wpx > 0 ? wpx : 420,
        aspect: parseFloat(el.dataset.aspect || '0.6') || 0.6, images: imgs
      });
    } else if (el.classList.contains('tbl')) {
      const rows = [];
      el.querySelectorAll('tr').forEach(function(tr) {
        const cells = [];
        Array.prototype.forEach.call(tr.children, function(td) {
          if (td.tagName.toLowerCase() !== 'td') return;
          cells.push({ paras: runsToParas(collectRuns(td)) });
        });
        rows.push(cells);
      });
      const rawOi = el.getAttribute('data-oi');
      const oi = (rawOi === null || rawOi === 'new' || isNaN(parseInt(rawOi, 10))) ? null : parseInt(rawOi, 10);
      blocks.push({ type: 'table', oi: oi, rows: rows });
    }
  });
  return JSON.stringify(blocks);
}
function defaultBlock(runs, align, bl) {
  const src = bl || {};
  return {
    type: 'p', oi: nextOi++, style: 'p', align: align || 'left', runs: runs,
    dfont: DEF.font || 'Calibri', dsize: DEF.size || 11, dcolor: DEF.color || '000000',
    dbold: false, ditalic: false,
    before: (src.before !== undefined ? src.before : 0),
    after: (src.after !== undefined ? src.after : (DEF.after !== undefined ? DEF.after : 0)),
    line: (src.line || DEF.line || 1),
    linePx: (src.linePx || 0),
    indL: (src.indL || 0), indR: (src.indR || 0), indF: (src.indF || 0)
  };
}
function mergeBlocksIntoData(blocks) {
  const byOi = {};
  DATA.forEach(function(b) { if (typeof b.oi === 'number') byOi[b.oi] = b; });
  const fresh = [];
  blocks.forEach(function(bl) {
    if (bl.type === 'p') {
      const orig = (typeof bl.oi === 'number') ? byOi[bl.oi] : null;
      if (orig && orig.type === 'p') {
        orig.runs = bl.runs;
        orig.align = bl.align || orig.align || 'left';
        orig.indL = bl.indL || 0; orig.indR = bl.indR || 0; orig.indF = bl.indF || 0;
        orig.before = (bl.before !== undefined ? bl.before : 0);
        orig.after = (bl.after !== undefined ? bl.after : (DEF.after !== undefined ? DEF.after : 0));
        orig.line = (bl.line || DEF.line || 1);
        if (bl.linePx && bl.linePx > 0) orig.linePx = bl.linePx; else delete orig.linePx;
      } else {
        fresh.push(defaultBlock(bl.runs, bl.align, bl));
      }
    } else if (bl.type === 'table') {
      const orig = byOi[bl.oi];
      if (orig && orig.type === 'table') orig.rows = bl.rows;
    } else if (bl.type === 'media') {
      const orig = byOi[bl.oi];
      if (orig && orig.type === 'media') {
        orig.widthPx = bl.widthPx;
        if (bl.aspect) orig.aspect = bl.aspect;
        if (bl.images && bl.images.length) orig.images = bl.images;
      }
    }
  });
  fresh.forEach(function(b) { DATA.push(b); byOi[b.oi] = b; });
}

/* ---------- inserting blocks (native + Python) ---------- */
function insertBlocksToData(blocks) {
  if (editing) mergeBlocksIntoData(JSON.parse(collect()));
  blocks.forEach(function(b) {
    b.oi = nextOi++;
    DATA.push(b);
  });
  if (editing) {
    renderEdit();
    setTimeout(function() { window.scrollTo(0, document.body.scrollHeight); }, 40);
  } else {
    renderView();
  }
}
function insertTextBlocks(lines) {
  const blocks = [];
  lines.forEach(function(line) {
    blocks.push(defaultBlock([{ t: String(line) }], 'left', null));
  });
  blocks.forEach(function(b) { b.oi = null; });
  insertBlocksToData(blocks.map(function(b) { delete b.oi; return b; }));
}
window.insertImageBlock = function(dataUri, widthPx, aspect) {
  const cw = contentWidthPx();
  let w = (widthPx && widthPx > 0) ? widthPx : Math.min(cw * 0.84, 600);
  w = Math.max(60, Math.min(w, cw));
  insertBlocksToData([{ type: 'media', images: [dataUri], widthPx: w, aspect: (aspect || 0.56), oi: null }]);
  return 'ok';
};
window.insertTableBlock = function(rowsJsonString) {
  let rows;
  try { rows = JSON.parse(rowsJsonString); } catch (e) { return 'error'; }
  if (!Array.isArray(rows) || !rows.length) return 'error';
  const tableRows = rows.map(function(row) {
    return row.map(function(cell) {
      return { paras: [[{ t: String(cell === null || cell === undefined ? '' : cell) }]] };
    });
  });
  insertBlocksToData([{ type: 'table', rows: tableRows, oi: null }]);
  return 'ok';
};

/* ---------- Python (Skulpt) inside the Word editor ---------- */
function runSkulptForInsert(code, onText) {
  return new Promise(function(resolve) {
    try {
      if (typeof Sk === 'undefined') { resolve({ ok: false, error: 'интерпретатор Python не загружен' }); return; }
      Sk.configure({
        output: function(text) { try { onText(String(text)); } catch (e) {} },
        read: function(x) {
          if (Sk.builtinFiles === undefined || Sk.builtinFiles['files'][x] === undefined) throw "File not found: '" + x + "'";
          return Sk.builtinFiles['files'][x];
        },
        __future__: Sk.python3,
        inputfun: function(prompt) { throw 'input() не поддерживается'; },
        inputfunTakesPrompt: true
      });
      Sk.misceval.asyncToPromise(function() {
        return Sk.importMainWithBody('<stdin>', false, code, true);
      }).then(function() { resolve({ ok: true }); }, function(err) {
        resolve({ ok: false, error: (err && err.toString) ? err.toString() : String(err) });
      });
    } catch (e) { resolve({ ok: false, error: String(e) }); }
  });
}
function parseDelimited(text) {
  const lines = String(text || '').replace(/\r/g, '').split('\n').filter(function(l) { return l.trim() !== ''; });
  if (lines.length < 2) return null;
  let best = null;
  const delims = ['\t', ';', ','];
  for (let d = 0; d < delims.length; d++) {
    const delim = delims[d];
    const rows = lines.map(function(line) {
      return line.split(delim).map(function(c) { return c.trim().replace(/"/g, ''); });
    });
    const cols = rows[0].length;
    if (cols >= 2 && rows.every(function(r) { return r.length === cols; })) {
      best = rows;
      if (delim === '\t') break;
    }
  }
  return best;
}
function parseChartPairs(text) {
  const pairs = [];
  String(text || '').replace(/\r/g, '').split('\n').forEach(function(line) {
    if (!line.trim()) return;
    const parts = line.split(',');
    if (parts.length < 2) return;
    const v = parseFloat(parts[parts.length - 1].replace(',', '.').trim());
    if (isNaN(v)) return;
    let label = parts.slice(0, -1).join(',').trim() || String(pairs.length + 1);
    if (label.length > 14) label = label.substring(0, 13) + '…';
    pairs.push([label, v]);
  });
  return pairs;
}
function makeChartDataUri(pairs) {
  const w = 1000, h = 560;
  const cv = document.createElement('canvas'); cv.width = w; cv.height = h;
  const ctx = cv.getContext('2d');
  ctx.fillStyle = '#ffffff'; ctx.fillRect(0, 0, w, h);
  ctx.fillStyle = '#1f2937'; ctx.font = 'bold 34px sans-serif'; ctx.textAlign = 'left';
  ctx.fillText('График из Python', 48, 58);
  const palette = ['#3F5BF6', '#22B8CF', '#F59F00', '#E64980', '#7048E8', '#2F9E44', '#F76707', '#1098AD'];
  const left = 92, right = w - 46, top = 105, bottom = h - 86;
  const cw = right - left, ch = bottom - top;
  const maxVal = Math.max.apply(null, pairs.map(function(p) { return p[1]; }).concat([0]));
  const maxScale = maxVal <= 0 ? 1 : maxVal * 1.15;
  ctx.strokeStyle = '#E5E7EB'; ctx.lineWidth = 2;
  ctx.font = '19px sans-serif'; ctx.fillStyle = '#6B7280'; ctx.textAlign = 'right';
  for (let i = 0; i <= 4; i++) {
    const y = bottom - ch * i / 4;
    ctx.beginPath(); ctx.moveTo(left, y); ctx.lineTo(right, y); ctx.stroke();
    const v = maxScale * i / 4;
    ctx.fillText(String(Math.round(v * 100) / 100), left - 10, y + 7);
  }
  ctx.strokeStyle = '#9CA3AF'; ctx.lineWidth = 3;
  ctx.beginPath(); ctx.moveTo(left, bottom); ctx.lineTo(right, bottom); ctx.stroke();
  ctx.beginPath(); ctx.moveTo(left, top); ctx.lineTo(left, bottom); ctx.stroke();
  const n = Math.max(1, pairs.length);
  const slot = cw / n;
  const barW = Math.min(slot * 0.58, 86);
  pairs.forEach(function(p, i) {
    const cx = left + slot * (i + 0.5);
    const ratio = Math.max(0, Math.min(1, p[1] / maxScale));
    const y = bottom - ch * ratio;
    ctx.fillStyle = palette[i % palette.length];
    ctx.beginPath();
    const bx = cx - barW / 2, by = y, bw = barW, bh = bottom - y, r = 8;
    ctx.moveTo(bx + r, by); ctx.lineTo(bx + bw - r, by); ctx.quadraticCurveTo(bx + bw, by, bx + bw, by + r);
    ctx.lineTo(bx + bw, bottom); ctx.lineTo(bx, bottom); ctx.lineTo(bx, by + r); ctx.quadraticCurveTo(bx, by, bx + r, by); ctx.closePath(); ctx.fill();
    ctx.fillStyle = '#111827'; ctx.font = 'bold 22px sans-serif'; ctx.textAlign = 'center';
    ctx.fillText(String(p[1]), cx, y - 12);
    ctx.fillStyle = '#374151'; ctx.font = '22px sans-serif';
    ctx.fillText(p[0], cx, bottom + 34);
  });
  return cv.toDataURL('image/png');
}
window.pythonInsert = async function(code, mode) {
  try {
    let out = '';
    const res = await runSkulptForInsert(code, function(t) { out += t; });
    if (!res.ok) {
      const lines = String(res.error).split('\n').filter(function(l) { return l.trim() !== ''; });
      const msg = lines.length ? lines[lines.length - 1] : String(res.error);
      if (window.AndroidDoc) AndroidDoc.onPythonDone(false, 'Python: ' + msg);
      return;
    }
    if (mode === 'chart') {
      const pairs = parseChartPairs(out);
      if (!pairs.length) throw new Error('Python не вывел строки «подпись,значение»');
      const dataUri = makeChartDataUri(pairs);
      window.insertImageBlock(dataUri, Math.min(contentWidthPx() * 0.86, 620), 0.56);
      if (window.AndroidDoc) AndroidDoc.onPythonDone(true, 'График из Python вставлен');
    } else {
      const trimmed = out.trimEnd();
      if (!trimmed) throw new Error('программа ничего не напечатала (используйте print)');
      const table = parseDelimited(trimmed);
      if (table) {
        window.insertTableBlock(JSON.stringify(table));
        if (window.AndroidDoc) AndroidDoc.onPythonDone(true, 'Таблица из Python вставлена (' + table.length + '×' + table[0].length + ')');
      } else {
        insertTextBlocks(trimmed.split(/\r?\n/).map(function(l) { return l.trimEnd(); }));
        if (window.AndroidDoc) AndroidDoc.onPythonDone(true, 'Текст из Python вставлен');
      }
    }
  } catch (e) {
    if (window.AndroidDoc) AndroidDoc.onPythonDone(false, 'Python: ' + (e && e.message ? e.message : String(e)));
  }
};

/* ---------- zoom ---------- */
function viewportWidth() {
  const a = window.innerWidth || 0;
  const b = document.documentElement.clientWidth || 0;
  if (a > 0 && b > 0) return Math.min(a, b);
  return a || b || 360;
}
function viewportHeight() {
  const a = window.innerHeight || 0;
  const b = document.documentElement.clientHeight || 0;
  if (a > 0 && b > 0) return Math.min(a, b);
  return a || b || 640;
}
function computeScale() {
  if (zoomMode === 'width') return Math.max(0.2, (viewportWidth() - 16) / PAGE.w);
  if (zoomMode === 'page') return Math.max(0.2, Math.min((viewportWidth() - 16) / PAGE.w, (viewportHeight() - 24) / PAGE.h));
  if (zoomMode === 'actual') return 1;
  return zoomScale;
}
function applyZoom() {
  const stage = document.getElementById('stage');
  if (editing) return;
  const target = Math.max(0.2, Math.min(3.0, computeScale()));
  const before = stage.getBoundingClientRect();
  zoomScale = target;
  stage.style.zoom = String(zoomScale);
  const after = stage.getBoundingClientRect();
  const dx = after.left - before.left;
  const dy = after.top - before.top;
  if (Math.abs(dx) > 0.5) window.scrollBy(dx, 0);
  if (Math.abs(dy) > 0.5) window.scrollBy(0, dy);
}
function zoomState() {
  return JSON.stringify({ scale: zoomScale, mode: zoomMode, percent: Math.round(zoomScale * 100), pages: document.querySelectorAll('#pages .sheet').length });
}
window.docZoom = {
  mode: function(m) { zoomMode = m; applyZoom(); return zoomState(); },
  zoomBy: function(f) {
    const base = (zoomMode === 'custom') ? zoomScale : computeScale();
    zoomScale = Math.max(0.2, Math.min(3.0, base * f));
    zoomMode = 'custom';
    applyZoom();
    return zoomState();
  },
  state: function() { if (!editing) zoomScale = Math.max(0.2, Math.min(3.0, computeScale())); return zoomState(); }
};
window.addEventListener('resize', function() {
  if (!editing && (zoomMode === 'width' || zoomMode === 'page')) applyZoom();
  if (editing) {
    const p = findActiveParagraph();
    if (p) { activeP = p; }
    if (rulerVisible) { buildRulerTicks(); syncRuler(); }
    updateStageTop();
  }
});

/* ---------- static UI ---------- */
function buildStaticUi() {
  let fontOpts = '';
  FONTS.forEach(function(f) { fontOpts += '<option value="' + f + '">' + f + '</option>'; });
  let sizeOpts = '';
  SIZES.forEach(function(s) { sizeOpts += '<option value="' + s + '">' + s + ' pt</option>'; });
  document.getElementById('root').innerHTML =
    '<div id="sheetTab" onclick="toggleSheet()">' +
      '<span class="chev">⌄</span><span>Инструменты Word</span>' +
    '</div>' +
    '<div id="sheet">' +
      '<div class="rrow">' +
        '<select class="rselect" id="fontSel" title="Шрифт">' + fontOpts + '</select>' +
        '<select class="rselect" id="sizeSel" title="Размер текста">' + sizeOpts + '</select>' +
        '<span class="rsep"></span>' +
        '<button class="rbtn" onmousedown="event.preventDefault()" onclick="fmt(\'bold\')"><b>Ж</b></button>' +
        '<button class="rbtn" onmousedown="event.preventDefault()" onclick="fmt(\'italic\')"><i>К</i></button>' +
        '<button class="rbtn" onmousedown="event.preventDefault()" onclick="fmt(\'underline\')"><u>Ч</u></button>' +
      '</div>' +
      '<div class="rrow">' +
        '<button class="rbtn align-btn active" data-align="left" onclick="setAlign(\'left\')">Слева</button>' +
        '<button class="rbtn align-btn" data-align="center" onclick="setAlign(\'center\')">Центр</button>' +
        '<button class="rbtn align-btn" data-align="right" onclick="setAlign(\'right\')">Справа</button>' +
        '<button class="rbtn align-btn" data-align="justify" onclick="setAlign(\'justify\')">Ширина</button>' +
        '<span class="rsep"></span>' +
        '<button class="rbtn" onclick="openParaModal()">Отступы…</button>' +
      '</div>' +
      '<div class="rrow">' +
        '<button class="rbtn" id="rulerToggle" onclick="toggleRuler()">Линейка</button>' +
        '<button class="rbtn" onclick="addParagraph()">＋ Абзац</button>' +
        '<button class="rbtn accent" onclick="openInsertMenu()">＋ Вставить</button>' +
      '</div>' +
    '</div>' +
    '<div id="rulerBar"><div class="ruler-inner"><div class="ruler" id="rulerEl"></div></div></div>' +
    '<div id="stage"><div id="pages"></div></div>' +
    '<div class="modal-mask" id="paraModal">' +
      '<div class="modal-box">' +
        '<div class="modal-title">Отступы и интервалы абзаца</div>' +
        '<div class="field-row"><label>Слева, см</label><input id="fIndL" type="number" inputmode="decimal" step="0.1"></div>' +
        '<div class="field-row"><label>Справа, см</label><input id="fIndR" type="number" inputmode="decimal" step="0.1"></div>' +
        '<div class="field-row"><label>Первая строка, см (минус — выступ)</label><input id="fIndF" type="number" inputmode="decimal" step="0.1"></div>' +
        '<div class="field-row"><label>Интервал перед, пт</label><input id="fBefore" type="number" inputmode="decimal" step="1"></div>' +
        '<div class="field-row"><label>Интервал после, пт</label><input id="fAfter" type="number" inputmode="decimal" step="1"></div>' +
        '<div class="field-row"><label>Межстрочный (множитель)</label><input id="fLine" type="number" inputmode="decimal" step="0.05"></div>' +
        '<div class="modal-actions">' +
          '<button onclick="applyParaModal(true)">Сбросить</button>' +
          '<button onclick="closeParaModal()">Отмена</button>' +
          '<button class="accent" onclick="applyParaModal(false)">Применить</button>' +
        '</div>' +
      '</div>' +
    '</div>';
  const leftPct = (PAGE.ml / PAGE.w * 100).toFixed(3);
  const rightPct = (PAGE.mr / PAGE.w * 100).toFixed(3);
  document.getElementById('rulerEl').innerHTML =
    '<div class="ruler-margin left" style="width:' + leftPct + '%"></div>' +
    '<div class="ruler-zone" style="left:' + leftPct + '%;right:' + rightPct + '%"></div>' +
    '<div class="ruler-margin right" style="width:' + rightPct + '%"></div>';
  document.getElementById('fontSel').addEventListener('change', function() { applyFont(this.value); });
  document.getElementById('sizeSel').addEventListener('change', function() { applySize(parseFloat(this.value)); });
  document.getElementById('sizeSel').value = '11';
  document.getElementById('fontSel').value = 'Calibri';
}
buildStaticUi();
renderView();
applyZoom();
</script>
</body></html>"""
}
