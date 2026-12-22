package com.wampi.office.ooxml

import org.json.JSONObject
import org.w3c.dom.Element

/**
 * Resolves WordprocessingML paragraph/run styles (docDefaults + style chain +
 * direct formatting) so the on-screen A4 preview uses real font sizes, colours
 * and paragraph spacing from the document instead of hard-coded CSS.
 */
class DocxStyles private constructor(
    private val docRun: RawRun,
    private val docPara: RawPara,
    private val styles: Map<String, StyleDef>,
    private val defaultStyleId: String,
    private val themeMajor: String?,
    private val themeMinor: String?
) {
    fun paragraph(pStyleId: String?, pPr: Element?): ParaFmt {
        var run = RawRun()
        var para = RawPara()
        run = mergeRun(run, docRun)
        para = mergePara(para, docPara)

        val startId = pStyleId?.takeIf { styles.containsKey(it) } ?: defaultStyleId
        val chain = ArrayList<StyleDef>()
        val seen = HashSet<String>()
        var current: String? = startId
        while (current != null && seen.add(current)) {
            val def = styles[current] ?: break
            chain.add(def)
            current = def.basedOn
        }
        for (def in chain.asReversed()) {
            run = mergeRun(run, def.run)
            para = mergePara(para, def.para)
        }
        // Direct paragraph formatting.
        para = mergePara(para, parseParagraphProps(pPr))
        val markRun = Xml.firstChild(pPr, OoxmlNs.W, "rPr")
        run = mergeRun(run, parseRunProps(markRun))

        val lineRule = para.lineRule ?: "auto"
        val lineRaw = para.lineRaw
        val lineMultiplier = if (lineRule == "auto") {
            ((lineRaw ?: 240f) / 240f).coerceIn(0.8f, 4f)
        } else null
        val lineExactPt = if (lineRule != "auto") (lineRaw ?: 240f) / 20f else null
        val rawFont = run.font ?: docRun.font ?: themeMinor ?: "Calibri"
        val resolvedFont = when {
            rawFont.equals("majorTheme", true) -> themeMajor ?: run.font ?: docRun.font ?: "Calibri"
            rawFont.equals("minorTheme", true) -> themeMinor ?: run.font ?: docRun.font ?: "Calibri"
            else -> rawFont
        }
        return ParaFmt(
            font = resolvedFont,
            sizePt = run.size ?: docRun.size ?: 11f,
            bold = run.bold ?: docRun.bold ?: false,
            italic = run.italic ?: docRun.italic ?: false,
            color = run.color ?: docRun.color ?: "000000",
            beforePt = para.before ?: docPara.before ?: 0f,
            afterPt = para.after ?: docPara.after ?: 0f,
            lineMultiplier = lineMultiplier,
            lineExactPt = lineExactPt,
            align = para.align ?: "",
            indLeftTw = para.indLeft ?: 0,
            indRightTw = para.indRight ?: 0,
            indFirstTw = para.indFirst ?: 0,
            indHangingTw = para.indHanging ?: 0,
            pageBreakBefore = para.pageBreakBefore ?: false,
            keepNext = para.keepNext ?: false
        )
    }

    fun defaults(): JSONObject = JSONObject().apply {
        put("font", if (docRun.font == "minorTheme" || docRun.font == null) (themeMinor ?: docRun.font ?: "Calibri") else docRun.font)
        put("size", docRun.size ?: 11f)
        put("color", docRun.color ?: "000000")
        put("line", ((docPara.lineRaw ?: 240f) / 240f).coerceIn(0.8f, 4f))
        put("after", docPara.after ?: 0f)
    }

    data class ParaFmt(
        val font: String,
        val sizePt: Float,
        val bold: Boolean,
        val italic: Boolean,
        val color: String,
        val beforePt: Float,
        val afterPt: Float,
        val lineMultiplier: Float?,
        val lineExactPt: Float?,
        val align: String,
        val indLeftTw: Int,
        val indRightTw: Int,
        val indFirstTw: Int,
        val indHangingTw: Int,
        val pageBreakBefore: Boolean,
        val keepNext: Boolean
    )

    private data class RawRun(
        val font: String? = null,
        val size: Float? = null,
        val bold: Boolean? = null,
        val italic: Boolean? = null,
        val color: String? = null
    )

    private data class RawPara(
        val before: Float? = null,
        val after: Float? = null,
        val lineRaw: Float? = null,
        val lineRule: String? = null,
        val align: String? = null,
        val indLeft: Int? = null,
        val indRight: Int? = null,
        val indFirst: Int? = null,
        val indHanging: Int? = null,
        val pageBreakBefore: Boolean? = null,
        val keepNext: Boolean? = null
    )

    private data class StyleDef(
        val id: String,
        val basedOn: String?,
        val run: RawRun,
        val para: RawPara,
        val isDefault: Boolean
    )

    companion object {
        fun parse(entries: Map<String, ByteArray>): DocxStyles {
            var docRun = RawRun()
            var docPara = RawPara()
            val styles = LinkedHashMap<String, StyleDef>()
            var defaultId = "Normal"
            val stylesBytes = entries["word/styles.xml"]
            if (stylesBytes != null) {
                try {
                    val doc = Xml.parse(stylesBytes)
                    val root = doc.documentElement
                    val docDefaults = Xml.firstChild(root, OoxmlNs.W, "docDefaults")
                    if (docDefaults != null) {
                        val rPrDefault = Xml.firstChild(docDefaults, OoxmlNs.W, "rPrDefault")
                        val pPrDefault = Xml.firstChild(docDefaults, OoxmlNs.W, "pPrDefault")
                        docRun = parseRunProps(Xml.firstChild(rPrDefault, OoxmlNs.W, "rPr"))
                        docPara = parseParagraphProps(Xml.firstChild(pPrDefault, OoxmlNs.W, "pPr"))
                    }
                    for (styleEl in Xml.children(root, OoxmlNs.W, "style")) {
                        if (styleEl.getAttributeNS(OoxmlNs.W, "type") != "paragraph") continue
                        val id = styleEl.getAttributeNS(OoxmlNs.W, "styleId")
                        if (id.isNullOrBlank()) continue
                        val nameEl = Xml.firstChild(styleEl, OoxmlNs.W, "name")
                        val basedEl = Xml.firstChild(styleEl, OoxmlNs.W, "basedOn")
                        val run = parseRunProps(Xml.firstChild(styleEl, OoxmlNs.W, "rPr"))
                        val para = parseParagraphProps(Xml.firstChild(styleEl, OoxmlNs.W, "pPr"))
                        val isDefault = styleEl.getAttributeNS(OoxmlNs.W, "default") == "1" ||
                            styleEl.getAttributeNS(OoxmlNs.W, "default").equals("true", true)
                        val def = StyleDef(
                            id = id,
                            basedOn = basedEl?.let { Xml.attribute(it, OoxmlNs.W, "val") },
                            run = run,
                            para = para,
                            isDefault = isDefault
                        )
                        styles[id] = def
                        if (isDefault) defaultId = id
                    }
                } catch (_: Exception) {
                    // Fall back to defaults below.
                }
            }
            if (!styles.containsKey(defaultId) && styles.containsKey("Normal")) defaultId = "Normal"
            var themeMajor: String? = null
            var themeMinor: String? = null
            val themeBytes = entries["word/theme/theme1.xml"]
            if (themeBytes != null) {
                try {
                    val themeDoc = Xml.parse(themeBytes)
                    val major = Xml.firstChild(themeDoc.documentElement, OoxmlNs.A, "majorFont")
                    val minor = Xml.firstChild(themeDoc.documentElement, OoxmlNs.A, "minorFont")
                    themeMajor = Xml.firstChild(major, OoxmlNs.A, "latin")?.getAttribute("typeface")?.takeIf { it.isNotBlank() }
                    themeMinor = Xml.firstChild(minor, OoxmlNs.A, "latin")?.getAttribute("typeface")?.takeIf { it.isNotBlank() }
                } catch (_: Exception) {
                    // ignore broken theme
                }
            }
            return DocxStyles(docRun, docPara, styles, defaultId, themeMajor, themeMinor)
        }

        private fun parseRunProps(rPr: Element?): RawRun {
            if (rPr == null) return RawRun()
            val fonts = Xml.firstChild(rPr, OoxmlNs.W, "rFonts")
            val font = fonts?.let { f ->
                sequenceOf("ascii", "hAnsi", "cs", "eastAsia")
                    .mapNotNull { name -> Xml.attribute(f, OoxmlNs.W, name) }
                    .firstOrNull { name -> name.isNotBlank() && !name.contains("Theme", true) && !name.startsWith("minor") && !name.startsWith("major") }
                    ?: sequenceOf("asciiTheme", "hAnsiTheme", "cstheme", "eastAsiaTheme")
                        .mapNotNull { name -> Xml.attribute(f, OoxmlNs.W, name) }
                        .firstOrNull()
                        ?.let { theme ->
                            when {
                                theme.contains("major", true) -> "majorTheme"
                                theme.contains("minor", true) -> "minorTheme"
                                else -> null
                            }
                        }
            }
            val size = Xml.firstChild(rPr, OoxmlNs.W, "sz")
                ?.let { Xml.attribute(it, OoxmlNs.W, "val")?.toFloatOrNull() }
                ?.let { it / 2f }
            val color = Xml.firstChild(rPr, OoxmlNs.W, "color")
                ?.let { Xml.attribute(it, OoxmlNs.W, "val") }
                ?.takeIf { it.matches(Regex("[0-9A-Fa-f]{6}")) }
                ?.uppercase()
            return RawRun(
                font = font,
                size = size,
                bold = flagTri(rPr, "b"),
                italic = flagTri(rPr, "i"),
                color = color
            )
        }

        private fun flagTri(parent: Element?, local: String): Boolean? {
            val element = Xml.firstChild(parent, OoxmlNs.W, local) ?: return null
            val value = Xml.attribute(element, OoxmlNs.W, "val")
            return value == null || value != "0" && !value.equals("false", true) && !value.equals("off", true)
        }

        private fun parseParagraphProps(pPr: Element?): RawPara {
            if (pPr == null) return RawPara()
            val spacing = Xml.firstChild(pPr, OoxmlNs.W, "spacing")
            val before = Xml.attribute(spacing, OoxmlNs.W, "before")?.toFloatOrNull()?.div(20f)
            val after = Xml.attribute(spacing, OoxmlNs.W, "after")?.toFloatOrNull()?.div(20f)
            val lineRaw = Xml.attribute(spacing, OoxmlNs.W, "line")?.toFloatOrNull()
            val lineRule = Xml.attribute(spacing, OoxmlNs.W, "lineRule")
            val jc = Xml.firstChild(pPr, OoxmlNs.W, "jc")?.let { Xml.attribute(it, OoxmlNs.W, "val") }
            val align = when (jc) {
                "center" -> "center"
                "right", "end" -> "right"
                "both", "distribute" -> "justify"
                "left", "start" -> "left"
                else -> null
            }
            val ind = Xml.firstChild(pPr, OoxmlNs.W, "ind")
            val indLeft = (Xml.attribute(ind, OoxmlNs.W, "left") ?: Xml.attribute(ind, OoxmlNs.W, "start"))?.toIntOrNull()
            val indRight = (Xml.attribute(ind, OoxmlNs.W, "right") ?: Xml.attribute(ind, OoxmlNs.W, "end"))?.toIntOrNull()
            val indFirst = Xml.attribute(ind, OoxmlNs.W, "firstLine")?.toIntOrNull()
            val indHanging = Xml.attribute(ind, OoxmlNs.W, "hanging")?.toIntOrNull()
            return RawPara(
                before = before,
                after = after,
                lineRaw = lineRaw,
                lineRule = lineRule,
                align = align,
                indLeft = indLeft,
                indRight = indRight,
                indFirst = indFirst,
                indHanging = indHanging,
                pageBreakBefore = flagTri(pPr, "pageBreakBefore"),
                keepNext = flagTri(pPr, "keepNext")
            )
        }

        private fun mergeRun(base: RawRun, over: RawRun): RawRun = RawRun(
            font = over.font ?: base.font,
            size = over.size ?: base.size,
            bold = over.bold ?: base.bold,
            italic = over.italic ?: base.italic,
            color = over.color ?: base.color
        )

        private fun mergePara(base: RawPara, over: RawPara): RawPara = RawPara(
            before = over.before ?: base.before,
            after = over.after ?: base.after,
            lineRaw = over.lineRaw ?: base.lineRaw,
            lineRule = over.lineRule ?: base.lineRule,
            align = over.align ?: base.align,
            indLeft = over.indLeft ?: base.indLeft,
            indRight = over.indRight ?: base.indRight,
            indFirst = over.indFirst ?: base.indFirst,
            indHanging = over.indHanging ?: base.indHanging,
            pageBreakBefore = over.pageBreakBefore ?: base.pageBreakBefore,
            keepNext = over.keepNext ?: base.keepNext
        )
    }
}
