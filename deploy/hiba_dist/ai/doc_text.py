#!/usr/bin/env python3
"""把 PDF、Word、Excel 轉成純文字。內容從 stdin 進，JSON 從 stdout 出；不寫檔、不執行巨集、不連網。"""
import datetime, io, json, os, re, subprocess, sys, tempfile, zipfile
import xml.etree.ElementTree as ET

MAX_XML, MAX_LINES, MAX_OUT = 60 * 1024 * 1024, 20000, 4_000_000


class Bad(Exception):
    pass


def tag(e):
    return e.tag.rsplit("}", 1)[-1] if isinstance(e.tag, str) else ""


def attr(e, name):
    for k, v in e.attrib.items():
        if k.rsplit("}", 1)[-1] == name:
            return v


def part(z, name):
    try:
        with z.open(name) as f:
            b = f.read(MAX_XML + 1)
    except KeyError:
        return None
    if len(b) > MAX_XML:
        raise Bad("檔案解開後太大，不能讀")
    if b"\0" in b or b"<!DOCTYPE" in b or b"<!ENTITY" in b:  # 有 \0 表示不是 UTF-8，Office 不會這樣存
        raise Bad("檔案格式不正常，不能讀")
    return ET.fromstring(b)


# 隱藏的內容一律不讀，只在 notes 說有略過（不說是什麼）
def on(e, name):  # <w:vanish/> 這類開關有沒有開
    x = next((x for x in e if tag(x) == name), None)
    return None if x is None else attr(x, "val") not in ("0", "false", "off")


# ---- Word ----
HIDDEN_STYLES, SKIPPED = set(), set()


def hidden_styles(z):
    root, own, base = part(z, "word/styles.xml"), {}, {}
    for e in root if root is not None else ():
        if tag(e) == "style":
            i = attr(e, "styleId")
            pr = next((x for x in e if tag(x) == "rPr"), ())
            own[i] = on(pr, "vanish")
            base[i] = next((attr(x, "val") for x in e if tag(x) == "basedOn"), None)
    for i in own:
        j, n = i, 0
        while j in own and own[j] is None and n < 20:
            j, n = base[j], n + 1
        if own.get(j):
            HIDDEN_STYLES.add(i)


def hidden_run(e, para):  # 文字本身的設定優先，再看字元樣式、段落樣式
    pr = next((x for x in e if tag(x) == "rPr"), ())
    v = on(pr, "vanish")
    if v is None:
        v = any(tag(x) == "rStyle" and attr(x, "val") in HIDDEN_STYLES for x in pr) or para
    return v


def ptext(e, para=False):
    if tag(e) == "p":
        pr = next((x for x in e if tag(x) == "pPr"), ())
        para = any(tag(x) == "pStyle" and attr(x, "val") in HIDDEN_STYLES for x in pr)
    out = []
    for c in e:
        t = tag(c)
        if t == "r" and hidden_run(c, para):
            SKIPPED.add("隱藏文字")
            continue
        if t == "t":
            out.append(c.text or "")
        elif t in ("tab", "ptab"):
            out.append("\t")
        elif t in ("br", "cr"):
            out.append("\n")
        elif t == "noBreakHyphen":
            out.append("-")
        elif t == "txbxContent":
            out.append("\n" + "\n".join(blocks(c)) + "\n")
        elif t not in ("Fallback", "moveFrom", "del", "pPr", "rPr", "instrText"):  # 刪除的修訂、重複的備援內容不算
            out.append(ptext(c, para))
    return "".join(out)


def blocks(e):
    out = []
    for c in e:
        t = tag(c)
        if t == "p":
            out += [l.rstrip() for l in ptext(c).split("\n") if l.strip()]
        elif t == "tbl":
            out += table(c)
        elif t in ("sdt", "sdtContent", "ins", "customXml", "footnote", "endnote", "comment", "moveTo"):
            out += blocks(c)
    return out


def table(tbl):
    out = []
    for r in nested(tbl, "tr"):
        if any(on(x, "hidden") for x in r if tag(x) == "trPr"):
            SKIPPED.add("隱藏文字")
            continue
        cells = []
        for c in nested(r, "tc"):
            span, cont = 1, False
            pr = next((x for x in c if tag(x) == "tcPr"), ())
            for x in pr:
                if tag(x) == "gridSpan":
                    span = min(int(attr(x, "val") or 1), 60)
                elif tag(x) == "vMerge":
                    cont = attr(x, "val") in (None, "continue")
            cells += ["（同上）" if cont else " / ".join(blocks(c))] + [""] * (span - 1)
        if any(cells):
            out.append("| " + " | ".join(cells) + " |")
    return out


def nested(e, want):
    out = []
    for c in e:
        if tag(c) == want:
            out.append(c)
        elif tag(c) in ("sdt", "sdtContent", "ins", "customXml"):
            out += nested(c, want)
    return out


def docx(z):
    hidden_styles(z)
    root = part(z, "word/document.xml")
    body = next((x for x in root if tag(x) == "body"), None)
    lines = blocks(body) if body is not None else []
    for pat, title in ((r"word/header\d*\.xml", "頁首"), (r"word/footer\d*\.xml", "頁尾"), (r"word/footnotes\.xml", "註腳"),
                       (r"word/endnotes\.xml", "章節附註")):
        seen = []
        for n in sorted(z.namelist()):
            if re.fullmatch(pat, n):
                seen += [l for l in blocks(part(z, n)) if l not in seen]
        if seen:
            lines += [f"[{title}]"] + seen
    notes = []
    if any(n.startswith("word/media/") for n in z.namelist()):
        notes.append("文件裡有圖片，圖片內的文字讀不到")
    if "word/comments.xml" in z.namelist():
        SKIPPED.add("註解")
    if SKIPPED:
        notes.append(f"文件有{'、'.join(sorted(SKIPPED))}，依設定沒有讀取")
    return lines, notes


# ---- Excel ----
def col(ref):
    n = 0
    for ch in re.match(r"[A-Z]*", ref).group():
        n = n * 26 + ord(ch) - 64
    return n


def letters(n):
    s = ""
    while n:
        n, r = divmod(n - 1, 26)
        s = chr(65 + r) + s
    return s


def styles(z):
    root, custom, out = part(z, "xl/styles.xml"), {}, []
    if root is None:
        return out
    for e in root.iter():
        if tag(e) == "numFmt":
            custom[attr(e, "numFmtId")] = attr(e, "formatCode") or ""
    for x in root:
        if tag(x) == "cellXfs":
            for xf in x:
                i = attr(xf, "numFmtId") or "0"
                n = int(i)
                code = re.sub(r'"[^"]*"|\\.|\[[^\]]*\]', "", custom.get(i, "").split(";")[0]).lower()
                if re.fullmatch(r"\s*;\s*;\s*;\s*", custom.get(i, "")):
                    out.append("hide")  # ;;; 格式：畫面上看不到
                elif n in (9, 10) or "%" in code:
                    out.append("%")
                elif i in custom and re.search(r"[ymdhse]", code) and not re.search(r"0e|#e|general", code):
                    out.append("d")
                elif i not in custom and (14 <= n <= 22 or 27 <= n <= 36 or 45 <= n <= 47 or 50 <= n <= 58):
                    out.append("d")
                else:
                    out.append("")
    return out


def number(v, kind, base):
    try:
        f = float(v)
    except ValueError:
        return v
    if kind == "%":
        return f"{f * 100:.10g}%"
    if kind == "d" and 0 <= f < 2958466:
        t = round(f * 86400)
        d = base + datetime.timedelta(seconds=t)
        if f < 1:
            return d.strftime("%H:%M:%S").removesuffix(":00")
        return d.strftime("%Y-%m-%d") + (d.strftime(" %H:%M:%S").removesuffix(":00") if t % 86400 else "")
    return f"{f:.15g}" if abs(f) < 1e15 else v


def si(e):
    return "".join(si(c) if tag(c) == "r" else (c.text or "") for c in e if tag(c) in ("t", "r")).replace("\n", " / ")


def xlsx(z):
    wb = part(z, "xl/workbook.xml")
    rels = {attr(r, "Id"): attr(r, "Target") for r in part(z, "xl/_rels/workbook.xml.rels")}
    ss = part(z, "xl/sharedStrings.xml")
    shared = [si(e) for e in ss if tag(e) == "si"] if ss is not None else []
    st, lines, notes, nocalc = styles(z), [], [], 0
    skip = {"工作表": 0, "列": 0, "欄": 0, "儲存格": 0}
    pr = next((e for e in wb if tag(e) == "workbookPr"), None)
    d1904 = pr is not None and attr(pr, "date1904") in ("1", "true")
    base = datetime.datetime(1904, 1, 1) if d1904 else datetime.datetime(1899, 12, 30)
    for s in (e for e in wb.iter() if tag(e) == "sheet"):
        if attr(s, "state") in ("hidden", "veryHidden"):
            skip["工作表"] += 1
            continue
        rid = next((v for k, v in s.attrib.items() if k.endswith("}id")), None)
        target = rels.get(rid) or ""
        root = part(z, target.lstrip("/") if target.startswith("/") else "xl/" + target)
        lines.append(f"[工作表：{attr(s, 'name')}]")
        if root is None or tag(root) != "worksheet":
            lines.append("（這張不是表格，讀不到內容）")
            continue
        off = set()  # 隱藏的欄
        for c in (e for e in root.iter() if tag(e) == "col"):
            if attr(c, "hidden") in ("1", "true") or float(attr(c, "width") or 1) == 0:
                off.update(range(int(attr(c, "min")), min(int(attr(c, "max")), 16384) + 1))
        offused, merged = set(), {}
        for m in (e for e in root.iter() if tag(e) == "mergeCell"):
            a, _, b = (attr(m, "ref") or "").partition(":")
            if b and len(merged) < 20000:
                c1, r1, r2 = col(a), int(re.sub(r"\D", "", a) or 0), int(re.sub(r"\D", "", b) or 0)
                for r in range(r1 + 1, min(r2, r1 + 2000) + 1):
                    merged[(r, c1)] = 1
        rows, width, rn = [], 0, 0
        data = next((e for e in root if tag(e) == "sheetData"), ())
        for r in data:
            rn = int(attr(r, "r") or rn + 1)
            if attr(r, "hidden") in ("1", "true") or float(attr(r, "ht") or 1) == 0:
                skip["列"] += any(tag(x) in ("v", "is") for c in r for x in c)
                continue
            vals, cn = {}, 0
            for c in r:
                if tag(c) != "c":
                    continue
                cn = col(attr(c, "r") or "") or cn + 1
                t, sx = attr(c, "t"), int(attr(c, "s") or 0)
                if cn in off or (sx < len(st) and st[sx] == "hide"):
                    if any(tag(x) in ("v", "is") for x in c):
                        if cn in off:
                            offused.add(cn)
                        else:
                            skip["儲存格"] += 1
                    continue
                v = next((x.text for x in c if tag(x) == "v"), None)
                f = next((x for x in c if tag(x) == "f"), None)
                if t == "inlineStr":
                    v = "".join(si(x) for x in c if tag(x) == "is")
                elif v is None:
                    if f is not None:
                        nocalc += 1
                        v = f"（公式沒有存結果：={f.text or ''}）"
                elif t == "s":
                    v = shared[int(v)] if int(v) < len(shared) else "（讀不到）"
                elif t == "b":
                    v = "TRUE" if v == "1" else "FALSE"
                elif t in (None, "n"):
                    v = number(v, st[sx] if sx < len(st) else "", base)
                if v and cn <= 16384:
                    vals[cn] = v.replace("\n", " / ")
            for cn in [c for (q, c) in merged if q == rn] if len(merged) < 500 else range(1, 60):
                if (rn, cn) in merged and vals and cn not in off:
                    vals.setdefault(cn, "（同上）")
            if vals:
                last = min(max(vals), 200)
                if max(vals) > 200 and "超過 200 欄的部分沒有列出" not in notes:
                    notes.append("超過 200 欄的部分沒有列出")
                width = max(width, last)
                rows.append(f"第{rn}列 | " + " | ".join(vals.get(i, "") for i in range(1, last + 1) if i not in off))
            if len(lines) + len(rows) > MAX_LINES:
                break
        lines += ["欄 | " + " | ".join(letters(i) for i in range(1, width + 1) if i not in off)] + rows if rows else ["（空白）"]
        skip["欄"] += len(offused)
        if len(lines) > MAX_LINES:
            break
    if any(skip.values()):
        what = "、".join(f"{v} 個隱藏的{k}" for k, v in skip.items() if v)
        notes.append(f"有 {what}，依設定沒有讀取；表格裡的合計可能包含隱藏的數字")
    if nocalc:
        notes.append(f"有 {nocalc} 格公式沒有存計算結果，要用 Excel 開啟並存檔後才讀得到數字")
    return lines, notes


# ---- PDF ----
def pdf(b):
    args, tmp, win, env = ["pdftotext"], None, os.name == "nt", None
    if win:  # Xpdf 不能從 stdin 讀，要先存成暫存檔，讀完就刪
        d = os.path.join(os.path.dirname(os.path.dirname(os.path.realpath(__file__))), "pdf")
        if not os.path.isfile(os.path.join(d, "pdftotext.exe")):
            raise Bad("這台沒有安裝 PDF 工具，不能讀 PDF")
        fd, tmp = tempfile.mkstemp(".pdf", "hiba_pdf_")
        with os.fdopen(fd, "wb") as f:
            f.write(b)
        args = [os.path.join(d, "pdftotext.exe"), "-cfg", os.path.join(d, "xpdfrc")]
        env = {"SystemRoot": os.environ.get("SystemRoot", "C:\\Windows")}  # Xpdf 4.06 看到改過的 USERPROFILE 會偶爾當掉，只給必要的
    try:
        r = subprocess.run([*args, "-layout", "-enc", "UTF-8", tmp or "-", "-"], input=None if tmp else b, stdin=subprocess.DEVNULL if tmp else None, capture_output=True, timeout=25, env=env)
    except FileNotFoundError:
        raise Bad("這台沒有 pdftotext，不能讀 PDF")
    except subprocess.TimeoutExpired:
        raise Bad("PDF 太複雜，讀取逾時")
    finally:
        if tmp:
            os.unlink(tmp)
    if r.returncode:
        if b"password" in r.stderr.lower():
            raise Bad("PDF 有密碼，不能讀")
        raise Bad("PDF 禁止複製文字，不能讀" if r.returncode == 3 else "PDF 壞掉或格式不正常，不能讀")
    pages = r.stdout.decode("utf-8", "replace").split("\f")
    if len(pages) > 1 and not pages[-1].strip():
        pages.pop()
    lines, empty = [], []
    for i, p in enumerate(pages, 1):
        body = [l.rstrip() for l in p.splitlines() if l.strip()]
        lines.append(f"[第 {i} 頁]")
        if body:
            lines += body
        else:
            empty.append(i)
            lines.append("（這頁沒有文字，可能是掃描圖片）")
    fonts = re.search(rb"No font in show|Unknown font|Couldn't find|Unknown CMap|Unknown character collection", r.stderr)
    if fonts and (win or len(empty) == len(pages)):  # Xpdf 遇到不認得的字型會輸出亂碼，不能當成內容
        raise Bad("這份 PDF 的字型讀不到，沒有辦法取出文字")
    if len(empty) == len(pages):
        raise Bad("這份 PDF 沒有文字，可能是掃描圖片，目前還不能讀")
    notes = [f"第 {'、'.join(map(str, empty[:20]))} 頁沒有文字，可能是掃描圖片"] if empty else []
    if fonts:
        notes.append("有些字型讀不到，部分文字可能缺漏")
    return lines, notes


def convert(b):
    if b[:1024].lstrip().startswith(b"%PDF"):
        return pdf(b)
    if b[:4] == b"\xd0\xcf\x11\xe0":
        if "EncryptedPackage".encode("utf-16le") in b:
            raise Bad("檔案有密碼，不能讀")
        raise Bad("這是舊版 Office 格式（.doc／.xls），請另存成 .docx 或 .xlsx")
    if b[:2] == b"PK":
        z = zipfile.ZipFile(io.BytesIO(b))
        names = set(z.namelist())
        if "word/document.xml" in names:
            return docx(z)
        if "xl/workbook.xml" in names:
            return xlsx(z)
        if "xl/workbook.bin" in names:
            raise Bad("這是 .xlsb 格式，請另存成 .xlsx")
    raise Bad("不支援這種檔案，只能讀文字檔、PDF、Word（.docx）、Excel（.xlsx）")


def radicals(s):  # 有些 PDF 會把「日」存成長得一樣的部首字，換回一般字才搜尋得到
    import unicodedata
    return re.sub(r"[\u2e80-\u2fd5]", lambda m: unicodedata.normalize("NFKC", m.group()), s)


def limit(memory=700 * 1024 * 1024, cpu=25):
    """限制這個程序的記憶體和 CPU 秒數，壞檔不會拖垮電腦；設定失敗就不處理檔案"""
    if os.name != "nt":
        import resource
        resource.setrlimit(resource.RLIMIT_AS, (memory,) * 2)
        resource.setrlimit(resource.RLIMIT_CPU, (cpu, cpu))
        resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
        return
    import ctypes, struct
    k = ctypes.WinDLL("kernel32", use_last_error=True)
    k.CreateJobObjectW.restype = k.GetCurrentProcess.restype = ctypes.c_void_p
    # JOBOBJECT_EXTENDED_LIMIT_INFORMATION（64 位元，144 bytes）：PROCESS_TIME 0x2、PROCESS_MEMORY 0x100
    info = struct.pack("<qqI4xQQI4xQII6QQQQQ", cpu * 10_000_000, 0, 0x102, 0, 0, 0, 0, 0, 0, *[0] * 6, memory, 0, 0, 0)
    job = k.CreateJobObjectW(None, None)
    if not (job and k.SetInformationJobObject(ctypes.c_void_p(job), 9, info, len(info))
            and k.AssignProcessToJobObject(ctypes.c_void_p(job), ctypes.c_void_p(k.GetCurrentProcess()))):
        raise ctypes.WinError(ctypes.get_last_error())


if __name__ == "__main__":
    limit()
    try:
        lines, notes = convert(sys.stdin.buffer.read())
        out, size = [], 0
        for l in lines:
            size += len(l)
            if len(out) >= MAX_LINES or size > MAX_OUT:
                notes.append("檔案太長，後面的內容沒有讀到")
                break
            out.append(radicals(l))
        res = {"lines": out, "notes": notes}
    except Bad as e:
        res = {"error": str(e)}
    except MemoryError:
        res = {"error": "檔案解開後太大，不能讀"}
    except Exception as e:
        res = {"error": f"檔案壞掉或格式不正常，不能讀（{type(e).__name__}）"}
    sys.stdout.buffer.write(json.dumps(res, ensure_ascii=False).encode("utf-8", "replace"))
