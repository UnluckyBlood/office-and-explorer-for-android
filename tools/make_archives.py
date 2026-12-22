from pathlib import Path
import zipfile, py7zr, shutil

root = Path(r"C:\project\testdata")
out = root / "pack"
if out.exists():
    shutil.rmtree(out)
(out / "docs" / "inner").mkdir(parents=True)
(out / "docs" / "readme.txt").write_text("Привет из ZIP/7Z архива!\nВторой файл лежит во вложенной папке.\n", encoding="utf-8")
(out / "docs" / "inner" / "data.txt").write_text("inner data 12345\n", encoding="utf-8")
(out / "rootfile.txt").write_text("Файл в корне архива\n", encoding="utf-8")
shutil.copy(root / "picture.png", out / "docs" / "picture.png")

with zipfile.ZipFile(root / "archive_zip.zip", "w", zipfile.ZIP_DEFLATED) as z:
    for p in out.rglob("*"):
        if p.is_file():
            z.write(p, p.relative_to(out).as_posix())

with py7zr.SevenZipFile(root / "archive_7z.7z", "w") as z:
    for p in out.rglob("*"):
        z.write(p, p.relative_to(out).as_posix())
print("archives created:", (root / "archive_zip.zip").stat().st_size, (root / "archive_7z.7z").stat().st_size)
