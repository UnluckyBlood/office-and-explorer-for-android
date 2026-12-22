"""Generates blank templates bundled into the app and sample documents for testing."""
from pathlib import Path
from PIL import Image, ImageDraw
from docx import Document
from docx.shared import Pt, Inches, RGBColor
from docx.enum.text import WD_ALIGN_PARAGRAPH
from openpyxl import Workbook
from openpyxl.styles import Font, PatternFill, Alignment
from pptx import Presentation
from pptx.util import Inches as PInches, Pt as PPt
from pptx.dml.color import RGBColor as PRGB

ROOT = Path(__file__).resolve().parent.parent
ASSETS = ROOT / "app" / "src" / "main" / "assets" / "templates"
TESTS = ROOT / "testdata"
ASSETS.mkdir(parents=True, exist_ok=True)
TESTS.mkdir(parents=True, exist_ok=True)


def make_docx(path: Path, sample: bool):
    doc = Document()
    style = doc.styles["Normal"]
    style.font.name = "Calibri"
    style.font.size = Pt(11)
    if sample:
        h = doc.add_heading("Универсальный офис", level=1)
        p = doc.add_paragraph("Это тестовый документ Word. Его можно читать и редактировать прямо на телефоне.")
        p.alignment = WD_ALIGN_PARAGRAPH.JUSTIFY
        p2 = doc.add_paragraph()
        r = p2.add_run("Жирный текст")
        r.bold = True
        p2.add_run(", обычный текст, ")
        r2 = p2.add_run("курсив")
        r2.italic = True
        p2.add_run(" и ")
        r3 = p2.add_run("подчёркивание")
        r3.underline = True
        p2.add_run(".")
        doc.add_heading("Список дел", level=2)
        doc.add_paragraph("Проверить почту", style="List Bullet")
        doc.add_paragraph("Подготовить отчёт", style="List Bullet")
        doc.add_paragraph("Позвонить коллеге", style="List Bullet")
        doc.add_heading("Таблица результатов", level=2)
        table = doc.add_table(rows=1, cols=3)
        table.style = "Table Grid"
        hdr = table.rows[0].cells
        hdr[0].text = "Задача"
        hdr[1].text = "Статус"
        hdr[2].text = "Срок"
        for row in (("Документ", "Готово", "17.12"), ("Таблица", "В работе", "18.12"), ("Презентация", "План", "20.12")):
            cells = table.add_row().cells
            for i, value in enumerate(row):
                cells[i].text = value
        p3 = doc.add_paragraph()
        run = p3.add_run("Цветной текст: ")
        run2 = p3.add_run("важно")
        run2.bold = True
        run2.font.color.rgb = RGBColor(0xC0, 0x1F, 0x3A)
        doc.add_paragraph("Последний абзац для проверки сохранения.")
    else:
        doc.add_heading("Новый документ", level=1)
        doc.add_paragraph("Начните вводить текст здесь…")
    doc.save(str(path))


def make_image() -> Path:
    img_path = TESTS / "picture.png"
    img = Image.new("RGB", (480, 220), (235, 241, 255))
    d = ImageDraw.Draw(img)
    d.rounded_rectangle((20, 20, 460, 200), radius=24, fill=(63, 91, 246))
    d.ellipse((60, 60, 160, 160), fill=(255, 255, 255))
    d.text((190, 95), "Office + PDF", fill=(255, 255, 255))
    img.save(img_path)
    return img_path


def make_xlsx(path: Path, sample: bool):
    wb = Workbook()
    ws = wb.active
    ws.title = "Доходы"
    if sample:
        ws["A1"] = "Отчёт по проекту"
        ws["A1"].font = Font(bold=True, size=14, color="1F3A8A")
        ws.merge_cells("A1:D1")
        ws["A3"], ws["B3"], ws["C3"], ws["D3"] = "Статья", "План", "Факт", "Итого"
        for c in "ABCD":
            ws[f"{c}3"].font = Font(bold=True, color="FFFFFF")
            ws[f"{c}3"].fill = PatternFill("solid", fgColor="3F5BF6")
            ws[f"{c}3"].alignment = Alignment(horizontal="center")
        rows = [("Реклама", 12000, 13500), ("Сервис", 8000, 7600), ("Обучение", 5000, 5200)]
        for i, (name, plan, fact) in enumerate(rows, start=4):
            ws.cell(i, 1, name)
            ws.cell(i, 2, plan)
            ws.cell(i, 3, fact)
            ws.cell(i, 4, f"=B{i}+C{i}")
        ws["A8"] = "Всего"
        ws["B8"] = "=SUM(B4:B6)"
        ws["C8"] = "=SUM(C4:C6)"
        ws["D8"] = "=SUM(D4:D6)"
        ws["A8"].font = Font(bold=True)
        ws["B8"].font = Font(bold=True)
        ws["C8"].font = Font(bold=True)
        ws["D8"].font = Font(bold=True)
        ws.column_dimensions["A"].width = 22
        ws.column_dimensions["B"].width = 14
        ws.column_dimensions["C"].width = 14
        ws.column_dimensions["D"].width = 14
        ws2 = wb.create_sheet("Заметки")
        ws2["A1"] = "Второй лист"
        ws2["A2"] = "Здесь можно хранить примечания."
        ws2["B2"] = 42
        ws2.column_dimensions["A"].width = 36
    else:
        ws.title = "Лист1"
        ws["A1"] = "Новая таблица"
        ws["A1"].font = Font(bold=True, size=14)
        ws["A3"] = "Текст"
        ws["B3"] = "Число"
        ws["A4"] = "Пример"
        ws["B4"] = 123
    wb.save(str(path))


def make_pptx(path: Path, sample: bool):
    prs = Presentation()
    prs.slide_width = PInches(13.333)
    prs.slide_height = PInches(7.5)
    if sample:
        slide = prs.slides.add_slide(prs.slide_layouts[0])
        slide.shapes.title.text = "Универсальный офис"
        slide.placeholders[1].text = "Презентации • Документы • Таблицы • PDF"
        for p in slide.placeholders[1].text_frame.paragraphs:
            for r in p.runs:
                r.font.size = PPt(24)
                r.font.color.rgb = PRGB(0x33, 0x3A, 0x5A)
        slide2 = prs.slides.add_slide(prs.slide_layouts[1])
        slide2.shapes.title.text = "Возможности"
        tf = slide2.placeholders[1].text_frame
        tf.text = "Чтение и редактирование текста слайдов"
        for text in ("Тёмный интерфейс, белые слайды", "Сохранение в PPTX", "Экспорт через печать в PDF"):
            tf.add_paragraph().text = text
    else:
        slide = prs.slides.add_slide(prs.slide_layouts[0])
        slide.shapes.title.text = "Новая презентация"
        slide.placeholders[1].text = "Подзаголовок слайда"
    prs.save(str(path))


def make_pdf():
    pages = []
    for i, (title, body) in enumerate([
        ("Тестовый PDF", "Первая страница документа. Белый лист и чёрный текст на тёмном фоне."),
        ("Вторая страница", "Так выглядит многостраничный PDF в читалке."),
    ], start=1):
        img = Image.new("RGB", (1240, 1754), "white")
        d = ImageDraw.Draw(img)
        d.text((90, 90), title, fill=(20, 20, 20))
        y = 150
        for line in body.split(". "):
            d.text((90, y), line + ".", fill=(30, 30, 30))
            y += 40
        d.text((90, 1680), f"Страница {i}", fill=(100, 100, 100))
        img.save(TESTS / f"_pdf_page_{i}.png")
        pages.append(img)
    pages[0].save(TESTS / "sample.pdf", save_all=True, append_images=pages[1:], resolution=150.0)
    for p in TESTS.glob("_pdf_page_*.png"):
        p.unlink()


make_docx(ASSETS / "new.docx", False)
make_xlsx(ASSETS / "new.xlsx", False)
make_pptx(ASSETS / "new.pptx", False)
make_image()
make_docx(TESTS / "sample.docx", True)
make_xlsx(TESTS / "sample.xlsx", True)
make_pptx(TESTS / "sample.pptx", True)
make_pdf()
(TESTS / "index.html").write_text("""<!doctype html>
<html lang="ru"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Проверка HTML</title>
<style>body{font-family:sans-serif;margin:24px;line-height:1.5}h1{color:#2b4bd8}.card{border:1px solid #d5dcf5;border-radius:14px;padding:16px;margin-top:16px;background:#f7f9ff}</style></head>
<body><h1>HTML открывается</h1><p>Это локальная страница, открытая из проводника.</p>
<div class="card"><b>Проводник</b><br>Папки, файлы, архивы и быстрый подъём содержимого.</div>
<script>document.body.insertAdjacentHTML('beforeend','<p id="js">JavaScript работает.</p>');</script>
</body></html>""", encoding="utf-8")
(TESTS / "notes.txt").write_text("Заметка для проверки текстового просмотрщика.\nВторая строка файла.\n", encoding="utf-8")
print("Generated templates in", ASSETS)
print("Generated samples in", TESTS)
