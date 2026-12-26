package com.wampi.office.ooxml

import android.content.Context
import com.wampi.common.ThemeManager
import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.IOException

/**
 * XLSX viewer/editor.  Cells are displayed on a white sheet with dark chrome;
 * editing produces a list of changed cells which are patched into the sheet XML.
 * Formulas, number formats and all untouched cells remain in the workbook.
 */
object XlsxEngine {

    private data class SheetInfo(val name: String, val path: String)

    private data class CellEdit(val sheet: Int, val ref: String, val value: String)

    private const val MAX_DISPLAY_ROWS = 200
    private const val MAX_DISPLAY_COLS = 40

    fun buildHtml(context: Context, bytes: ByteArray): String {
        val entries = ZipStore.readAll(bytes)
        val sheets = readSheets(entries)
        if (sheets.isEmpty()) throw IOException("В книге Excel не найдено листов")
        val shared = readSharedStrings(entries)
        val sheetsJson = JSONArray()
        for (sheet in sheets) {
            val xmlBytes = entries[sheet.path] ?: continue
            val doc = Xml.parse(xmlBytes)
            val root = doc.documentElement
            val cells = LinkedHashMap<String, String>()
            var maxRow = 1
            var maxCol = 1
            Xml.descendants(root, OoxmlNs.S, "c").forEach { cell ->
                val ref = cell.getAttribute("r").uppercase()
                val parsed = parseRef(ref) ?: return@forEach
                val formula = Xml.firstChild(cell, OoxmlNs.S, "f")?.textContent
                val value = if (!formula.isNullOrBlank()) "=$formula" else readCellValue(cell, shared)
                if (value.isNotEmpty()) {
                    cells[ref] = value
                    if (parsed.first > maxRow) maxRow = parsed.first
                    if (parsed.second > maxCol) maxCol = parsed.second
                }
            }
            val rows = (maxRow + 8).coerceAtLeast(30).coerceAtMost(MAX_DISPLAY_ROWS)
            val cols = (maxCol + 4).coerceAtLeast(10).coerceAtMost(MAX_DISPLAY_COLS)
            val cellsObj = JSONObject()
            cells.forEach { (ref, value) ->
                val parsed = parseRef(ref) ?: return@forEach
                if (parsed.first <= rows && parsed.second <= cols) cellsObj.put(ref, value)
            }
            sheetsJson.put(JSONObject().apply {
                put("name", sheet.name)
                put("rows", rows)
                put("cols", cols)
                put("cells", cellsObj)
            })
        }
        val data = JSONObject().put("sheets", sheetsJson).toString()
            .replace("</", "<\\/")
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")
        val bg = ThemeManager.hex(ThemeManager.bg(context))
        val surface = ThemeManager.hex(ThemeManager.surface(context))
        val accent = ThemeManager.hex(ThemeManager.accent(context))
        val onAccent = ThemeManager.hex(ThemeManager.onAccent(context))
        val text = ThemeManager.hex(ThemeManager.text(context))
        val border = ThemeManager.hex(ThemeManager.border(context))
        return TEMPLATE
            .replace("__DATA__", data)
            .replace("__BG__", bg)
            .replace("__SURFACE__", surface)
            .replace("__ACCENT__", accent)
            .replace("__ON_ACCENT__", onAccent)
            .replace("__TEXT__", text)
            .replace("__BORDER__", border)
    }

    fun applyEdits(original: ByteArray, editsJson: String): ByteArray {
        val entries = ZipStore.readAll(original)
        val sheets = readSheets(entries)
        val array = JSONArray(editsJson)
        val grouped = LinkedHashMap<Int, MutableList<CellEdit>>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val sheet = obj.optInt("sheet", -1)
            val ref = obj.optString("ref").uppercase()
            val value = obj.optString("v")
            if (sheet !in sheets.indices || parseRef(ref) == null) continue
            grouped.getOrPut(sheet) { ArrayList() }.add(CellEdit(sheet, ref, value))
        }
        if (grouped.isEmpty()) return original
        val replacements = LinkedHashMap<String, ByteArray>()
        for ((sheetIndex, edits) in grouped) {
            val path = sheets[sheetIndex].path
            val xmlBytes = entries[path] ?: continue
            val doc = Xml.parse(xmlBytes)
            val root = doc.documentElement
            val sheetData = Xml.firstChild(root, OoxmlNs.S, "sheetData")
                ?: doc.createElementNS(OoxmlNs.S, "sheetData").also { root.appendChild(it) }
            edits.forEach { edit -> setCellValue(doc, sheetData, edit.ref, edit.value) }
            updateDimension(doc, root, sheetData)
            replacements[path] = Xml.serialize(doc)
        }
        return ZipStore.rewrite(original, replacements)
    }

    /**
     * Reads the used range of the first worksheet into plain rows.  Used by the
     * Word editor's "insert table from Excel" command.
     */
    fun firstSheetRows(bytes: ByteArray, maxRows: Int = 80, maxCols: Int = 16): List<List<String>> {
        val entries = ZipStore.readAll(bytes)
        val sheets = readSheets(entries)
        val first = sheets.firstOrNull() ?: throw IOException("В книге Excel не найдено листов")
        val xmlBytes = entries[first.path] ?: throw IOException("Не удалось прочитать первый лист")
        val shared = readSharedStrings(entries)
        val doc = Xml.parse(xmlBytes)
        val cells = HashMap<Pair<Int, Int>, String>()
        var maxRow = 0
        var maxCol = 0
        Xml.descendants(doc.documentElement, OoxmlNs.S, "c").forEach { cell ->
            val parsed = parseRef(cell.getAttribute("r")) ?: return@forEach
            val value = readCellValue(cell, shared)
            if (value.isNotEmpty()) {
                cells[parsed.first to parsed.second] = value
                if (parsed.first > maxRow) maxRow = parsed.first
                if (parsed.second > maxCol) maxCol = parsed.second
            }
        }
        if (maxRow == 0 || maxCol == 0) return emptyList()
        val rows = maxRow.coerceAtMost(maxRows)
        val cols = maxCol.coerceAtMost(maxCols)
        val result = ArrayList<List<String>>(rows)
        for (r in 1..rows) {
            val row = ArrayList<String>(cols)
            for (c in 1..cols) row.add(cells[r to c] ?: "")
            result.add(row)
        }
        return result
    }

    // ------------------------------------------------------------------ reading

    private fun readSheets(entries: Map<String, ByteArray>): List<SheetInfo> {
        val workbookBytes = entries["xl/workbook.xml"] ?: throw IOException("В файле нет xl/workbook.xml")
        val relBytes = entries["xl/_rels/workbook.xml.rels"] ?: throw IOException("В книге повреждены связи")
        val rels = HashMap<String, String>()
        val relDoc = Xml.parse(relBytes)
        Xml.children(relDoc.documentElement).forEach { rel ->
            val id = rel.getAttribute("Id")
            val target = rel.getAttribute("Target")
            if (id.isNotBlank() && target.isNotBlank() && !rel.getAttribute("TargetMode").equals("External", true)) {
                rels[id] = Xml.resolvePath("xl", target)
            }
        }
        val workbook = Xml.parse(workbookBytes)
        val result = ArrayList<SheetInfo>()
        Xml.descendants(workbook.documentElement, OoxmlNs.S, "sheet").forEach { sheet ->
            val name = sheet.getAttribute("name").ifBlank { "Лист ${result.size + 1}" }
            val rid = Xml.attribute(sheet, OoxmlNs.R, "id")
            val path = rid?.let { rels[it] } ?: return@forEach
            if (entries.containsKey(path)) result.add(SheetInfo(name, path))
        }
        return result
    }

    private fun readSharedStrings(entries: Map<String, ByteArray>): List<String> {
        val bytes = entries["xl/sharedStrings.xml"] ?: return emptyList()
        return try {
            val doc = Xml.parse(bytes)
            val result = ArrayList<String>()
            Xml.children(doc.documentElement, OoxmlNs.S, "si").forEach { si ->
                val text = StringBuilder()
                Xml.descendants(si, OoxmlNs.S, "t").forEach { t -> text.append(t.textContent ?: "") }
                result.add(text.toString())
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun readCellValue(cell: Element, shared: List<String>): String {
        val type = cell.getAttribute("t")
        val v = Xml.firstChild(cell, OoxmlNs.S, "v")?.textContent?.takeIf { it.isNotEmpty() }
        if (type == "inlineStr") {
            val isEl = Xml.firstChild(cell, OoxmlNs.S, "is") ?: return ""
            val text = StringBuilder()
            Xml.descendants(isEl, OoxmlNs.S, "t").forEach { text.append(it.textContent ?: "") }
            return text.toString()
        }
        if (v == null) {
            val formula = Xml.firstChild(cell, OoxmlNs.S, "f")?.textContent
            return if (!formula.isNullOrBlank()) "=$formula" else ""
        }
        return when (type) {
            "s" -> v.toIntOrNull()?.let { shared.getOrNull(it) } ?: ""
            "b" -> if (v == "1") "TRUE" else "FALSE"
            else -> v
        }
    }

    // ------------------------------------------------------------------ writing

    private fun setCellValue(doc: Document, sheetData: Element, ref: String, value: String) {
        val (rowNumber, colNumber) = parseRef(ref) ?: return
        val row = findOrCreateRow(doc, sheetData, rowNumber)
        var cell = Xml.children(row, OoxmlNs.S, "c").firstOrNull { it.getAttribute("r").equals(ref, true) }
        if (cell == null) {
            cell = doc.createElementNS(OoxmlNs.S, "c")
            cell.setAttribute("r", ref)
            insertSorted(doc, row, cell, colNumber) { parseRef(it.getAttribute("r"))?.second ?: 0 }
        }
        val style = cell.getAttribute("s").takeIf { it.isNotEmpty() }
        Xml.children(cell).forEach { child ->
            if (child.namespaceURI == OoxmlNs.S && Xml.local(child) in setOf("v", "f", "is")) cell.removeChild(child)
        }
        if (value.isEmpty()) {
            cell.removeAttribute("t")
            if (style == null && cell.attributes.length <= 1) row.removeChild(cell)
            return
        }
        if (value.startsWith("=") && value.length > 1) {
            cell.removeAttribute("t")
            val formula = doc.createElementNS(OoxmlNs.S, "f")
            formula.appendChild(doc.createTextNode(value.substring(1)))
            cell.appendChild(formula)
            return
        }
        if (isNumeric(value)) {
            cell.removeAttribute("t")
            val v = doc.createElementNS(OoxmlNs.S, "v")
            v.appendChild(doc.createTextNode(value))
            cell.appendChild(v)
            return
        }
        cell.setAttribute("t", "inlineStr")
        val isEl = doc.createElementNS(OoxmlNs.S, "is")
        val t = doc.createElementNS(OoxmlNs.S, "t")
        Xml.setAttribute(t, OoxmlNs.XML, "xml:space", "preserve")
        t.appendChild(doc.createTextNode(value))
        isEl.appendChild(t)
        cell.appendChild(isEl)
    }

    private fun isNumeric(text: String): Boolean {
        if (!Regex("^[+-]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?$").matches(text)) return false
        if (text.length > 1 && text.startsWith("0") && !text.startsWith("0.") && !text.startsWith("0,")) return false
        return true
    }

    private fun findOrCreateRow(doc: Document, sheetData: Element, rowNumber: Int): Element {
        val rows = Xml.children(sheetData, OoxmlNs.S, "row")
        rows.firstOrNull { parseRowNumber(it) == rowNumber }?.let { return it }
        val row = doc.createElementNS(OoxmlNs.S, "row")
        row.setAttribute("r", rowNumber.toString())
        insertSorted(doc, sheetData, row, rowNumber) { parseRowNumber(it) }
        return row
    }

    private fun parseRowNumber(row: Element): Int =
        row.getAttribute("r").toIntOrNull() ?: -1

    private fun insertSorted(
        doc: Document,
        parent: Element,
        child: Element,
        order: Int,
        key: (Element) -> Int
    ) {
        val siblings = Xml.children(parent)
        val before = siblings.firstOrNull { key(it) > order }
        if (before != null) parent.insertBefore(child, before) else parent.appendChild(child)
    }

    private fun updateDimension(doc: Document, root: Element, sheetData: Element) {
        var maxRow = 1
        var maxCol = 1
        Xml.children(sheetData, OoxmlNs.S, "row").forEach { row ->
            Xml.children(row, OoxmlNs.S, "c").forEach { cell ->
                val parsed = parseRef(cell.getAttribute("r")) ?: return@forEach
                if (parsed.first > maxRow) maxRow = parsed.first
                if (parsed.second > maxCol) maxCol = parsed.second
            }
        }
        val ref = if (maxRow == 1 && maxCol == 1) "A1" else "A1:${colName(maxCol)}$maxRow"
        val dimension = Xml.firstChild(root, OoxmlNs.S, "dimension")
        if (dimension != null) {
            dimension.setAttribute("ref", ref)
        } else {
            val created = doc.createElementNS(OoxmlNs.S, "dimension")
            created.setAttribute("ref", ref)
            val first = root.firstChild
            if (first != null) root.insertBefore(created, first) else root.appendChild(created)
        }
    }

    private fun parseRef(ref: String): Pair<Int, Int>? {
        val match = Regex("^([A-Za-z]+)(\\d+)$").matchEntire(ref.trim()) ?: return null
        val letters = match.groupValues[1].uppercase()
        var col = 0
        for (ch in letters) {
            col = col * 26 + (ch - 'A' + 1)
            if (col > 16384) return null
        }
        val row = match.groupValues[2].toIntOrNull() ?: return null
        if (row !in 1..1048576) return null
        return row to col
    }

    private fun colName(col: Int): String {
        var n = col
        val sb = StringBuilder()
        while (n > 0) {
            val rem = (n - 1) % 26
            sb.append(('A' + rem))
            n = (n - 1) / 26
        }
        return sb.reverse().toString()
    }

    // ------------------------------------------------------------------ HTML/JS

    private val TEMPLATE = """<!doctype html>
<html lang="ru"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
<style>
  * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
  html, body { margin:0; padding:0; height:100%; overflow:hidden; background:__BG__; font-family: "Roboto", "Segoe UI", sans-serif; }
  #tabs { height: 48px; display:flex; align-items:stretch; gap:6px; padding: 8px 10px 0; background:__BG__; overflow-x:auto; white-space:nowrap; }
  #tabs::-webkit-scrollbar { display:none; }
  .tab { appearance:none; border:1px solid __BORDER__; background:__SURFACE__; color:__TEXT__; padding: 0 16px; height:34px; border-radius: 11px 11px 0 0; font-size: 13px; font-weight: 600; white-space:nowrap; }
  .tab.active { background:__ACCENT__; color:__ON_ACCENT__; border-color:__ACCENT__; }
  #sheets { height: calc(100vh - 48px); background:#ffffff; }
  body.editing #sheets { height: calc(100vh - 100px); }
  .sheet { height:100%; }
  .grid-wrap { height:100%; overflow:auto; background:#ffffff; -webkit-overflow-scrolling:touch; }
  table.grid { border-collapse: separate; border-spacing:0; table-layout:fixed; background:#ffffff; color:#111111; }
  table.grid th, table.grid td { border-right:1px solid #d5dae4; border-bottom:1px solid #d5dae4; height:34px; padding: 0 7px; font-size:13.5px; font-weight:400; vertical-align:middle; white-space:nowrap; overflow:hidden; text-overflow:ellipsis; }
  table.grid th { background:#f1f3f8; color:#4a5366; font-weight:700; text-align:center; font-size:12px; }
  table.grid th.colhead { position:sticky; top:0; z-index:3; min-width:96px; width:96px; }
  table.grid th.corner { position:sticky; top:0; left:0; z-index:5; width:42px; min-width:42px; }
  table.grid th.rowhead { position:sticky; left:0; z-index:2; width:42px; min-width:42px; }
  table.grid td { width:96px; min-width:96px; max-width:96px; background:#ffffff; color:#111111; }
  table.grid td:focus { outline:none; }
  body.editing table.grid td { cursor:text; }
  body.editing table.grid td:focus { box-shadow: inset 0 0 0 2px __ACCENT__; background:#f7f9ff; overflow:visible; text-overflow:clip; position:relative; z-index:1; }
  #hint { display:none; position:fixed; left:0; right:0; bottom:0; height:52px; background:__SURFACE__; color:#C9D2EA; border-top:1px solid __BORDER__; padding: 0 14px; align-items:center; font-size: 12px; line-height:1.3; z-index:10; }
  body.editing #hint { display:flex; }
  #hint b { color:__ACCENT__; margin-right:6px; }
</style></head>
<body>
<div id="tabs"></div>
<div id="sheets"></div>
<div id="hint"><b>Редактор ячеек</b><span>Нажмите на ячейку и введите текст, число или формулу, например =SUM(A1:A5).</span></div>
<script>
const DATA = __DATA__;
let editing = false;
let current = 0;
function colName(n) { let s = ''; while (n > 0) { const m = (n - 1) % 26; s = String.fromCharCode(65 + m) + s; n = Math.floor((n - 1) / 26); } return s; }
function render() {
  const tabs = document.getElementById('tabs');
  const host = document.getElementById('sheets');
  tabs.innerHTML = ''; host.innerHTML = '';
  DATA.sheets.forEach(function(sh, si) {
    const tab = document.createElement('button');
    tab.className = 'tab' + (si === current ? ' active' : '');
    tab.textContent = sh.name;
    tab.onclick = function() { showSheet(si); };
    tabs.appendChild(tab);
    const sheet = document.createElement('div');
    sheet.className = 'sheet';
    sheet.setAttribute('data-idx', si);
    sheet.style.display = si === current ? 'block' : 'none';
    const wrap = document.createElement('div');
    wrap.className = 'grid-wrap';
    const table = document.createElement('table');
    table.className = 'grid';
    const thead = document.createElement('thead');
    const htr = document.createElement('tr');
    const corner = document.createElement('th'); corner.className = 'corner'; htr.appendChild(corner);
    for (let c = 1; c <= sh.cols; c++) { const th = document.createElement('th'); th.className = 'colhead'; th.textContent = colName(c); htr.appendChild(th); }
    thead.appendChild(htr); table.appendChild(thead);
    const tbody = document.createElement('tbody');
    for (let r = 1; r <= sh.rows; r++) {
      const tr = document.createElement('tr');
      const rh = document.createElement('th'); rh.className = 'rowhead'; rh.textContent = String(r); tr.appendChild(rh);
      for (let c = 1; c <= sh.cols; c++) {
        const ref = colName(c) + r;
        const td = document.createElement('td');
        const val = sh.cells[ref] || '';
        td.textContent = val;
        td.setAttribute('data-ref', ref);
        td.setAttribute('data-init', val);
        if (editing) { td.contentEditable = 'true'; td.spellcheck = false; }
        tr.appendChild(td);
      }
      tbody.appendChild(tr);
    }
    table.appendChild(tbody); wrap.appendChild(table); sheet.appendChild(wrap); host.appendChild(sheet);
  });
}
function showSheet(index) {
  current = index;
  document.querySelectorAll('#tabs .tab').forEach(function(t, i) { t.className = 'tab' + (i === index ? ' active' : ''); });
  document.querySelectorAll('.sheet').forEach(function(s, i) { s.style.display = i === index ? 'block' : 'none'; });
}
function enterEdit() {
  editing = true;
  document.body.classList.add('editing');
  document.querySelectorAll('.sheet td').forEach(function(td) { td.contentEditable = 'true'; td.spellcheck = false; });
  if (window.AndroidDoc) window.AndroidDoc.onModeChanged(true);
}
function exitEdit() {
  editing = false;
  document.body.classList.remove('editing');
  document.querySelectorAll('.sheet td').forEach(function(td) { td.contentEditable = 'false'; });
  if (window.AndroidDoc) window.AndroidDoc.onModeChanged(false);
}
// Keep keyboard navigation inside the visible worksheet.
document.addEventListener('keydown', function(e) {
  if (!editing || e.isComposing || (e.key !== 'Enter' && e.key !== 'Tab')) return;
  const td = e.target.closest('.grid td');
  if (!td) return;
  e.preventDefault();
  const step = e.shiftKey ? -1 : 1;
  const row = td.parentElement;
  const nextRow = e.key === 'Enter' ? row.sectionRowIndex + step : row.sectionRowIndex;
  const nextCol = e.key === 'Tab' ? td.cellIndex + step : td.cellIndex;
  const targetRow = row.parentElement.rows[nextRow];
  const next = targetRow && targetRow.cells[nextCol];
  if (next && next.tagName === 'TD') {
    next.focus();
    window.getSelection().selectAllChildren(next);
    next.scrollIntoView({block:'nearest', inline:'nearest'});
  }
});
function collect() {
  const edits = [];
  document.querySelectorAll('.sheet').forEach(function(sheet) {
    const si = parseInt(sheet.getAttribute('data-idx'), 10);
    sheet.querySelectorAll('td').forEach(function(td) {
      const value = td.textContent;
      const init = td.getAttribute('data-init') || '';
      if (value !== init) edits.push({ sheet: si, ref: td.getAttribute('data-ref'), v: value });
    });
  });
  return JSON.stringify(edits);
}
render();
</script>
</body></html>"""
}
