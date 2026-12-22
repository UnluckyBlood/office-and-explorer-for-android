package com.wampi.office.ooxml

import android.content.Context
import com.wampi.common.ThemeManager
import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.IOException

/**
 * PPTX viewer/editor for text content of slides.  Slide backgrounds render as
 * white sheets while the surrounding reader uses the application palette.
 * Saving rewrites only the edited slide XML parts, keeping layouts, themes,
 * images and slide order untouched.
 */
object PptxEngine {

    private data class SlideInfo(val name: String, val path: String)

    private data class PptRun(
        val text: String,
        val bold: Boolean = false,
        val italic: Boolean = false,
        val underline: Boolean = false,
        val strike: Boolean = false,
        val color: String? = null
    )

    fun buildHtml(context: Context, bytes: ByteArray): String {
        val entries = ZipStore.readAll(bytes)
        val slides = readSlides(entries)
        if (slides.isEmpty()) throw IOException("В презентации не найдено слайдов")
        val slidesJson = JSONArray()
        for (slide in slides) {
            val xml = entries[slide.path] ?: continue
            slidesJson.put(readSlide(xml))
        }
        val data = JSONObject().put("slides", slidesJson).toString()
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
        return TEMPLATE
            .replace("__DATA__", data)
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
        val slides = readSlides(entries)
        val edits = JSONArray(editsJson)
        val replacements = LinkedHashMap<String, ByteArray>()
        for (i in 0 until edits.length()) {
            val slideEdit = edits.optJSONObject(i) ?: continue
            val slideIndex = slideEdit.optInt("slide", -1)
            if (slideIndex !in slides.indices) continue
            val path = slides[slideIndex].path
            val xmlBytes = entries[path] ?: continue
            val doc = Xml.parse(xmlBytes)
            val shapeEdits = slideEdit.optJSONArray("shapes") ?: continue
            val spTree = Xml.descendants(doc.documentElement, OoxmlNs.P, "spTree").firstOrNull() ?: continue
            val shapes = Xml.descendants(spTree, OoxmlNs.P, "sp")
            for (s in 0 until shapeEdits.length()) {
                val shapeEdit = shapeEdits.optJSONObject(s) ?: continue
                val shapeIndex = shapeEdit.optInt("si", -1)
                val shape = shapes.getOrNull(shapeIndex) ?: continue
                val txBody = Xml.firstChild(shape, OoxmlNs.P, "txBody") ?: continue
                val paragraphs = Xml.children(txBody, OoxmlNs.A, "p")
                val editsParas = shapeEdit.optJSONArray("paras") ?: continue
                for (p in 0 until minOf(paragraphs.size, editsParas.length())) {
                    val editsPara = editsParas.optJSONObject(p) ?: continue
                    applyParagraph(paragraphs[p], editsPara.optJSONArray("runs") ?: JSONArray(), doc)
                }
            }
            replacements[path] = Xml.serialize(doc)
        }
        if (replacements.isEmpty()) return original
        return ZipStore.rewrite(original, replacements)
    }

    // ------------------------------------------------------------------ reading

    private fun readSlides(entries: Map<String, ByteArray>): List<SlideInfo> {
        val presentationBytes = entries["ppt/presentation.xml"] ?: throw IOException("В файле нет ppt/presentation.xml")
        val relBytes = entries["ppt/_rels/presentation.xml.rels"] ?: throw IOException("В презентации повреждены связи")
        val rels = HashMap<String, String>()
        val relDoc = Xml.parse(relBytes)
        Xml.children(relDoc.documentElement).forEach { rel ->
            val id = rel.getAttribute("Id")
            val target = rel.getAttribute("Target")
            if (id.isNotBlank() && target.isNotBlank() && !rel.getAttribute("TargetMode").equals("External", true)) {
                rels[id] = Xml.resolvePath("ppt", target)
            }
        }
        val presentation = Xml.parse(presentationBytes)
        val sldIdList = Xml.firstChild(presentation.documentElement, OoxmlNs.P, "sldIdLst")
        val result = ArrayList<SlideInfo>()
        if (sldIdList == null) return result
        Xml.children(sldIdList, OoxmlNs.P, "sldId").forEach { sldId ->
            val rid = Xml.attribute(sldId, OoxmlNs.R, "id") ?: return@forEach
            val path = rels[rid] ?: return@forEach
            if (entries.containsKey(path)) result.add(SlideInfo(path.substringAfterLast('/'), path))
        }
        return result
    }

    private fun readSlide(xmlBytes: ByteArray): JSONObject {
        val doc = Xml.parse(xmlBytes)
        val spTree = Xml.descendants(doc.documentElement, OoxmlNs.P, "spTree").firstOrNull()
        val shapes = if (spTree != null) Xml.descendants(spTree, OoxmlNs.P, "sp") else emptyList()
        val shapesJson = JSONArray()
        shapes.forEachIndexed { index, shape ->
            val txBody = Xml.firstChild(shape, OoxmlNs.P, "txBody") ?: return@forEachIndexed
            val placeholder = Xml.descendants(shape, OoxmlNs.P, "ph").firstOrNull()
            val phType = placeholder?.getAttribute("type").orEmpty()
            val role = when (phType) {
                "title", "ctrTitle" -> "title"
                "subTitle" -> "subtitle"
                else -> "body"
            }
            val paragraphElements = Xml.children(txBody, OoxmlNs.A, "p")
            val paras = JSONArray()
            paragraphElements.forEach { p ->
                val pPr = Xml.firstChild(p, OoxmlNs.A, "pPr")
                val align = when (pPr?.getAttribute("algn")) {
                    "ctr" -> "center"
                    "r" -> "right"
                    "just", "dist" -> "justify"
                    else -> "left"
                }
                val level = pPr?.getAttribute("lvl")?.toIntOrNull() ?: 0
                val explicitBullet = Xml.firstChild(pPr, OoxmlNs.A, "buChar") != null ||
                    Xml.firstChild(pPr, OoxmlNs.A, "buAutoNum") != null
                val noBullet = Xml.firstChild(pPr, OoxmlNs.A, "buNone") != null
                val bullet = !noBullet && (explicitBullet || (role == "body" && paragraphElements.size > 1 && level >= 0))
                val runs = ArrayList<PptRun>()
                collectParagraphRuns(p, runs)
                paras.put(JSONObject().apply {
                    put("runs", runsJson(runs))
                    put("align", align)
                    put("bullet", bullet)
                    put("lvl", level.coerceIn(0, 4))
                })
            }
            shapesJson.put(JSONObject().apply {
                put("si", index)
                put("role", role)
                put("paras", paras)
            })
        }
        return JSONObject().put("shapes", shapesJson)
    }

    private fun collectParagraphRuns(paragraph: Element, out: MutableList<PptRun>) {
        for (child in Xml.children(paragraph)) {
            if (child.namespaceURI != OoxmlNs.A) continue
            when (Xml.local(child)) {
                "r", "fld" -> parseRun(child)?.let { out.add(it) }
                "br" -> out.add(PptRun("\n"))
            }
        }
    }

    private fun parseRun(run: Element): PptRun? {
        val t = Xml.firstChild(run, OoxmlNs.A, "t")?.textContent ?: return null
        if (t.isEmpty()) return null
        val rPr = Xml.firstChild(run, OoxmlNs.A, "rPr")
        val color = rPr?.let { pr ->
            val solid = Xml.firstChild(pr, OoxmlNs.A, "solidFill")
            val srgb = Xml.firstChild(solid, OoxmlNs.A, "srgbClr")
            srgb?.getAttribute("val")?.takeIf { it.matches(Regex("[0-9A-Fa-f]{6}")) }?.uppercase()
        }
        return PptRun(
            text = t,
            bold = rPr?.getAttribute("b").let { it == "1" || it.equals("true", true) },
            italic = rPr?.getAttribute("i").let { it == "1" || it.equals("true", true) },
            underline = rPr?.getAttribute("u")?.let { it.isNotEmpty() && it != "none" } ?: false,
            strike = rPr?.getAttribute("strike")?.let { it.isNotEmpty() && it != "noStrike" } ?: false,
            color = color
        )
    }

    private fun runsJson(runs: List<PptRun>): JSONArray {
        val array = JSONArray()
        runs.forEach { run ->
            array.put(JSONObject().apply {
                put("t", run.text)
                if (run.bold) put("b", true)
                if (run.italic) put("i", true)
                if (run.underline) put("u", true)
                if (run.strike) put("s", true)
                if (run.color != null) put("c", run.color)
            })
        }
        return array
    }

    // ------------------------------------------------------------------ writing

    private fun applyParagraph(paragraph: Element, runs: JSONArray, doc: Document) {
        val pPr = Xml.firstChild(paragraph, OoxmlNs.A, "pPr")?.cloneNode(true) as? Element
        val endParaRPr = Xml.firstChild(paragraph, OoxmlNs.A, "endParaRPr")?.cloneNode(true) as? Element
        val firstRun = Xml.children(paragraph, OoxmlNs.A, "r").firstOrNull()
        val baseRPr = Xml.firstChild(firstRun, OoxmlNs.A, "rPr")?.cloneNode(true) as? Element
        while (paragraph.firstChild != null) paragraph.removeChild(paragraph.firstChild)
        if (pPr != null) paragraph.appendChild(pPr)
        var content = 0
        for (i in 0 until runs.length()) {
            val runObj = runs.optJSONObject(i) ?: continue
            val text = runObj.optString("t")
            if (text.isEmpty()) continue
            val parts = text.split('\n')
            for ((index, part) in parts.withIndex()) {
                if (index > 0) {
                    paragraph.appendChild(doc.createElementNS(OoxmlNs.A, "a:br"))
                    content++
                }
                if (part.isNotEmpty()) {
                    val run = doc.createElementNS(OoxmlNs.A, "a:r")
                    run.appendChild(buildRPr(runObj, baseRPr, doc))
                    val t = doc.createElementNS(OoxmlNs.A, "a:t")
                    t.appendChild(doc.createTextNode(part))
                    run.appendChild(t)
                    paragraph.appendChild(run)
                    content++
                }
            }
        }
        if (endParaRPr != null) paragraph.appendChild(endParaRPr)
        if (content == 0) {
            val end = doc.createElementNS(OoxmlNs.A, "a:endParaRPr")
            end.setAttribute("lang", "ru-RU")
            paragraph.appendChild(end)
        }
    }

    private fun buildRPr(runObj: JSONObject, base: Element?, doc: Document): Element {
        val rPr = (base?.cloneNode(true) as? Element) ?: doc.createElementNS(OoxmlNs.A, "a:rPr")
        rPr.removeAttribute("b")
        rPr.removeAttribute("i")
        rPr.removeAttribute("u")
        rPr.removeAttribute("strike")
        Xml.children(rPr).filter { it.namespaceURI == OoxmlNs.A && Xml.local(it) == "solidFill" }.forEach { rPr.removeChild(it) }
        if (runObj.optBoolean("b", false)) rPr.setAttribute("b", "1")
        if (runObj.optBoolean("i", false)) rPr.setAttribute("i", "1")
        if (runObj.optBoolean("u", false)) rPr.setAttribute("u", "sng")
        if (runObj.optBoolean("s", false)) rPr.setAttribute("strike", "sngStrike")
        if (rPr.getAttribute("lang").isBlank()) rPr.setAttribute("lang", "ru-RU")
        val color = runObj.optString("c")
        if (color.matches(Regex("[0-9A-Fa-f]{6}"))) {
            val solidFill = doc.createElementNS(OoxmlNs.A, "a:solidFill")
            val srgb = doc.createElementNS(OoxmlNs.A, "a:srgbClr")
            srgb.setAttribute("val", color.uppercase())
            solidFill.appendChild(srgb)
            rPr.appendChild(solidFill)
        }
        return rPr
    }

    // ------------------------------------------------------------------ HTML/JS

    private val TEMPLATE = """<!doctype html>
<html lang="ru"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=5.0">
<style>
  * { box-sizing:border-box; -webkit-tap-highlight-color: transparent; }
  html, body { margin:0; padding:0; background:__BG__; }
  body { font-family: "Calibri", "Roboto", "Segoe UI", sans-serif; padding-bottom: 12px; }
  body.editing { padding-bottom: 86px; }
  .slide-wrap { width: calc(100% - 20px); max-width: 900px; margin: 12px auto 0; }
  .slide {
    background:#ffffff; color:#111111; width:100%; aspect-ratio: 16 / 9;
    border-radius: 4px; box-shadow: 0 10px 30px rgba(0,0,0,.35);
    padding: 6.2% 6.8%; display:flex; flex-direction:column; justify-content:center;
    overflow:hidden; position:relative;
  }
  .shape { width:100%; }
  .shape + .shape { margin-top: 2.4%; }
  .shape.title .para { font-size: 27px; font-weight: 800; line-height: 1.18; color:#111111; margin: 0 0 6px; }
  .shape.subtitle .para { font-size: 16px; line-height: 1.35; color:#3b4354; margin: 0 0 4px; }
  .shape.body .para { font-size: 15px; line-height: 1.38; color:#1a1d24; margin: 0 0 5px; }
  @media (min-width: 700px) {
    .shape.title .para { font-size: 42px; }
    .shape.subtitle .para { font-size: 23px; }
    .shape.body .para { font-size: 21px; }
  }
  .para { white-space: pre-wrap; overflow-wrap: anywhere; min-height: 1em; }
  .para[data-bullet="1"] { padding-left: 1.15em; position:relative; }
  .para[data-bullet="1"]::before { content:"•"; position:absolute; left:0.15em; top:0; font-weight:800; color:#2a3550; }
  .para[data-lvl="1"] { margin-left: 1.2em; }
  .para[data-lvl="2"] { margin-left: 2.4em; }
  .para[data-lvl="3"] { margin-left: 3.6em; }
  .para[data-lvl="4"] { margin-left: 4.8em; }
  .slide-num { color:#93A0C4; font-family:"Roboto", sans-serif; font-size: 11.5px; text-align:center; margin: 7px 0 2px; letter-spacing:.04em; }
  body.editing .para { outline: 1px dashed rgba(70,95,220,.3); outline-offset: 2px; border-radius: 3px; }
  body.editing .para:focus { outline: 2px solid __ACCENT__; outline-offset: 2px; background:#f7f9ff; }
  body.editing .slide { aspect-ratio:auto; min-height: 54vw; }
  #tools {
    display:none; position:fixed; left:0; right:0; bottom:0; z-index:50;
    background:__SURFACE__; border-top:1px solid __BORDER__;
    padding: 10px 12px calc(10px + env(safe-area-inset-bottom, 0px));
    gap:8px; align-items:center; font-family:"Roboto", sans-serif; box-shadow:0 -8px 24px rgba(0,0,0,.28);
  }
  body.editing #tools { display:flex; }
  #tools button {
    appearance:none; border:1px solid __BORDER__; background:__SURFACE_HIGH__; color:__TEXT__;
    min-width:44px; height:42px; border-radius:12px; font-size:16px; font-weight:700; padding:0 12px;
  }
  #tools .tip { flex:1; color:#A8B2CE; font-size:11.5px; line-height:1.25; }
</style></head>
<body>
<div id="deck"></div>
<div id="tools">
  <button onmousedown="event.preventDefault()" onclick="fmt('bold')">Ж</button>
  <button onmousedown="event.preventDefault()" onclick="fmt('italic')"><i>К</i></button>
  <button onmousedown="event.preventDefault()" onclick="fmt('underline')"><u>Ч</u></button>
  <span class="tip">Нажмите на текст слайда, чтобы изменить его. Форматирование применяется к выделенному фрагменту.</span>
</div>
<script>
const DATA = __DATA__;
let editing = false;
function esc(s) { return String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;'); }
function renderRuns(runs) {
  if (!runs) return '';
  return runs.map(function(r) {
    let inner = esc(r.t || '').replace(/\n/g, '<br>');
    if (r.u) inner = '<u>' + inner + '</u>';
    if (r.i) inner = '<i>' + inner + '</i>';
    if (r.b) inner = '<b>' + inner + '</b>';
    if (r.s) inner = '<s>' + inner + '</s>';
    if (r.c) inner = '<span style="color:#' + esc(r.c) + '">' + inner + '</span>';
    return inner;
  }).join('');
}
function render() {
  const deck = document.getElementById('deck');
  deck.innerHTML = '';
  DATA.slides.forEach(function(slide, si) {
    const wrap = document.createElement('div'); wrap.className = 'slide-wrap';
    const card = document.createElement('div'); card.className = 'slide'; card.setAttribute('data-slide', si);
    slide.shapes.forEach(function(shape) {
      const sf = document.createElement('div'); sf.className = 'shape ' + shape.role; sf.setAttribute('data-si', shape.si);
      shape.paras.forEach(function(para, pi) {
        const d = document.createElement('div'); d.className = 'para';
        d.setAttribute('data-pi', pi);
        d.setAttribute('data-align', para.align || 'left');
        d.setAttribute('data-bullet', para.bullet ? '1' : '0');
        d.setAttribute('data-lvl', String(para.lvl || 0));
        d.style.textAlign = para.align || 'left';
        const html = renderRuns(para.runs);
        d.innerHTML = html || '<br>';
        sf.appendChild(d);
      });
      card.appendChild(sf);
    });
    wrap.appendChild(card);
    const num = document.createElement('div'); num.className = 'slide-num'; num.textContent = 'Слайд ' + (si + 1) + ' из ' + DATA.slides.length;
    wrap.appendChild(num);
    deck.appendChild(wrap);
  });
}
function enterEdit() {
  editing = true;
  document.body.classList.add('editing');
  document.querySelectorAll('.para').forEach(function(el) { el.contentEditable = 'true'; el.spellcheck = false; });
  if (window.AndroidDoc) window.AndroidDoc.onModeChanged(true);
}
function exitEdit() {
  editing = false;
  document.body.classList.remove('editing');
  document.querySelectorAll('.para').forEach(function(el) { el.contentEditable = 'false'; });
  if (window.AndroidDoc) window.AndroidDoc.onModeChanged(false);
}
function fmt(command) { document.execCommand(command, false, null); }
function collectRuns(node) {
  const runs = []; let current = null;
  function push(text, flags) {
    if (!text) return;
    const key = (flags.b ? 'b' : '') + (flags.i ? 'i' : '') + (flags.u ? 'u' : '') + (flags.s ? 's' : '') + '|' + (flags.c || '');
    if (current && current.key === key) { current.r.t += text; return; }
    current = { key: key, r: { t: text } };
    if (flags.b) current.r.b = true; if (flags.i) current.r.i = true; if (flags.u) current.r.u = true; if (flags.s) current.r.s = true; if (flags.c) current.r.c = flags.c;
    runs.push(current.r);
  }
  function walk(n, flags) {
    if (n.nodeType === 3) { push((n.nodeValue || '').replace(/\u00a0/g, ' '), flags); return; }
    if (n.nodeType !== 1) return;
    const tag = n.tagName.toLowerCase();
    if (tag === 'br') { push('\n', flags); return; }
    const f = { b:flags.b, i:flags.i, u:flags.u, s:flags.s, c:flags.c };
    if (tag === 'b' || tag === 'strong') f.b = true;
    if (tag === 'i' || tag === 'em') f.i = true;
    if (tag === 'u') f.u = true;
    if (tag === 's' || tag === 'strike' || tag === 'del') f.s = true;
    const style = (n.getAttribute('style') || '').toLowerCase();
    const m = style.match(/color\s*:\s*#([0-9a-f]{6})/); if (m) f.c = m[1].toUpperCase();
    if (tag === 'div' || tag === 'p') { if (runs.length) push('\n', flags); n.childNodes.forEach(function(c) { walk(c, f); }); return; }
    n.childNodes.forEach(function(c) { walk(c, f); });
  }
  node.childNodes.forEach(function(c) { walk(c, { b:false, i:false, u:false, s:false, c:null }); });
  return runs;
}
function cleanRuns(runs) {
  while (runs.length && /^\n*$/.test(runs[runs.length - 1].t)) runs.pop();
  while (runs.length && /^\n*$/.test(runs[0].t)) runs.shift();
  return runs;
}
function collect() {
  const slides = [];
  document.querySelectorAll('.slide').forEach(function(card) {
    const si = parseInt(card.getAttribute('data-slide'), 10);
    const shapes = [];
    card.querySelectorAll('.shape').forEach(function(sf) {
      const paras = [];
      sf.querySelectorAll('.para').forEach(function(el) {
        paras.push({ runs: cleanRuns(collectRuns(el)) });
      });
      shapes.push({ si: parseInt(sf.getAttribute('data-si'), 10), paras: paras });
    });
    slides.push({ slide: si, shapes: shapes });
  });
  return JSON.stringify(slides);
}
render();
</script>
</body></html>"""
}
