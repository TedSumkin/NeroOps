from __future__ import annotations

import argparse
import math
import tempfile
from datetime import date
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont
from docx import Document
from docx.enum.section import WD_SECTION_START
from docx.enum.style import WD_STYLE_TYPE
from docx.enum.table import WD_CELL_VERTICAL_ALIGNMENT, WD_ROW_HEIGHT_RULE
from docx.enum.text import WD_ALIGN_PARAGRAPH, WD_BREAK, WD_LINE_SPACING, WD_TAB_ALIGNMENT, WD_TAB_LEADER
from docx.oxml import OxmlElement
from docx.oxml.ns import nsdecls, qn
from docx.shared import Cm, Inches, Mm, Pt, RGBColor


DOCUMENT_TITLE = "NeroOps — описание программы"
DOCUMENT_VERSION = "0.1.0"
ANDROID_VERSION = "1.0.0"
SOURCE_COMMIT = "06fefa4"
SOURCE_BRANCH = "android_apk"
BUILD_DATE = date(2026, 12, 30)
# Cached TOC page numbers for this rendering. Word recalculates the TOC on open.
TOC_PAGES = (
    4, 4, 4, 5, 5,  # General information
    5, 5, 6, 6,  # Purpose
    7, 7, 8, 9, 10, 11, 11, 13, 13, 14,  # Logical structure
    15, 15, 15, 15,  # Equipment
    16, 16, 16, 17, 17,  # Startup
    18, 18, 18, 18, 19, 19,  # Input
    20, 20, 20, 20, 21,  # Output
    22, 23, 24, 25,  # References and appendices
)

BLACK = "000000"
GRAY = "666666"
LIGHT_GRAY = "E7E6E6"
VERY_LIGHT_GRAY = "F2F2F2"
WHITE = "FFFFFF"

# Named override to the compact_reference_guide preset for a Russian ESPD document.
# A4; 30/10/20/20 mm margins; Times New Roman 14 pt; 1.5 line spacing.
PAGE_WIDTH_MM = 210
PAGE_HEIGHT_MM = 297
MARGIN_LEFT_MM = 30
MARGIN_RIGHT_MM = 10
MARGIN_TOP_MM = 20
MARGIN_BOTTOM_MM = 20
CONTENT_WIDTH_MM = PAGE_WIDTH_MM - MARGIN_LEFT_MM - MARGIN_RIGHT_MM
CONTENT_WIDTH_DXA = round(CONTENT_WIDTH_MM / 25.4 * 1440)
TABLE_INDENT_DXA = 120
CELL_MARGIN_DXA = 100


def set_run_font(
    run,
    *,
    name: str = "Times New Roman",
    size: float | None = None,
    bold: bool | None = None,
    italic: bool | None = None,
    color: str = BLACK,
) -> None:
    run.font.name = name
    run._element.get_or_add_rPr().rFonts.set(qn("w:ascii"), name)
    run._element.get_or_add_rPr().rFonts.set(qn("w:hAnsi"), name)
    run._element.get_or_add_rPr().rFonts.set(qn("w:eastAsia"), name)
    run._element.get_or_add_rPr().rFonts.set(qn("w:cs"), name)
    if size is not None:
        run.font.size = Pt(size)
    if bold is not None:
        run.bold = bold
    if italic is not None:
        run.italic = italic
    run.font.color.rgb = RGBColor.from_string(color)


def set_cell_shading(cell, fill: str) -> None:
    tc_pr = cell._tc.get_or_add_tcPr()
    existing = tc_pr.find(qn("w:shd"))
    if existing is not None:
        tc_pr.remove(existing)
    shd = OxmlElement("w:shd")
    shd.set(qn("w:fill"), fill)
    shd.set(qn("w:val"), "clear")
    tc_pr.append(shd)


def set_cell_margins(cell, top=80, start=CELL_MARGIN_DXA, bottom=80, end=CELL_MARGIN_DXA) -> None:
    tc = cell._tc
    tc_pr = tc.get_or_add_tcPr()
    tc_mar = tc_pr.first_child_found_in("w:tcMar")
    if tc_mar is None:
        tc_mar = OxmlElement("w:tcMar")
        tc_pr.append(tc_mar)
    for margin_name, value in (("top", top), ("start", start), ("bottom", bottom), ("end", end)):
        tag = f"w:{margin_name}"
        node = tc_mar.find(qn(tag))
        if node is None:
            node = OxmlElement(tag)
            tc_mar.append(node)
        node.set(qn("w:w"), str(value))
        node.set(qn("w:type"), "dxa")


def set_table_geometry(table, widths_dxa: list[int]) -> None:
    if sum(widths_dxa) != CONTENT_WIDTH_DXA:
        raise ValueError(f"Table widths must sum to {CONTENT_WIDTH_DXA}: {widths_dxa}")
    table.autofit = False
    tbl = table._tbl
    tbl_pr = tbl.tblPr

    tbl_w = tbl_pr.find(qn("w:tblW"))
    if tbl_w is None:
        tbl_w = OxmlElement("w:tblW")
        tbl_pr.append(tbl_w)
    tbl_w.set(qn("w:w"), str(CONTENT_WIDTH_DXA))
    tbl_w.set(qn("w:type"), "dxa")

    tbl_ind = tbl_pr.find(qn("w:tblInd"))
    if tbl_ind is None:
        tbl_ind = OxmlElement("w:tblInd")
        tbl_pr.append(tbl_ind)
    tbl_ind.set(qn("w:w"), str(TABLE_INDENT_DXA))
    tbl_ind.set(qn("w:type"), "dxa")

    layout = tbl_pr.find(qn("w:tblLayout"))
    if layout is None:
        layout = OxmlElement("w:tblLayout")
        tbl_pr.append(layout)
    layout.set(qn("w:type"), "fixed")

    borders = tbl_pr.find(qn("w:tblBorders"))
    if borders is None:
        borders = OxmlElement("w:tblBorders")
        tbl_pr.append(borders)
    for edge in ("top", "left", "bottom", "right", "insideH", "insideV"):
        tag = qn(f"w:{edge}")
        border = borders.find(tag)
        if border is None:
            border = OxmlElement(f"w:{edge}")
            borders.append(border)
        border.set(qn("w:val"), "single")
        border.set(qn("w:sz"), "4")
        border.set(qn("w:space"), "0")
        border.set(qn("w:color"), "D9D9D9")

    grid = tbl.tblGrid
    for child in list(grid):
        grid.remove(child)
    for width in widths_dxa:
        grid_col = OxmlElement("w:gridCol")
        grid_col.set(qn("w:w"), str(width))
        grid.append(grid_col)

    for row in table.rows:
        row._tr.get_or_add_trPr().append(OxmlElement("w:cantSplit"))
        row.height_rule = WD_ROW_HEIGHT_RULE.AT_LEAST
        for index, cell in enumerate(row.cells):
            cell.width = Pt(widths_dxa[index] / 20)
            tc_pr = cell._tc.get_or_add_tcPr()
            tc_w = tc_pr.find(qn("w:tcW"))
            if tc_w is None:
                tc_w = OxmlElement("w:tcW")
                tc_pr.append(tc_w)
            tc_w.set(qn("w:w"), str(widths_dxa[index]))
            tc_w.set(qn("w:type"), "dxa")
            set_cell_margins(cell)
            cell.vertical_alignment = WD_CELL_VERTICAL_ALIGNMENT.CENTER


def mark_repeat_header(row) -> None:
    tr_pr = row._tr.get_or_add_trPr()
    header = tr_pr.find(qn("w:tblHeader"))
    if header is None:
        header = OxmlElement("w:tblHeader")
        tr_pr.append(header)
    header.set(qn("w:val"), "true")


def style_table_text(table, header=True, font_size=11.0) -> None:
    for r_idx, row in enumerate(table.rows):
        for cell in row.cells:
            for paragraph in cell.paragraphs:
                paragraph.paragraph_format.first_line_indent = Pt(0)
                paragraph.paragraph_format.left_indent = Pt(0)
                paragraph.paragraph_format.right_indent = Pt(0)
                paragraph.paragraph_format.space_before = Pt(0)
                paragraph.paragraph_format.space_after = Pt(0)
                paragraph.paragraph_format.line_spacing = 1.0
                paragraph.alignment = WD_ALIGN_PARAGRAPH.LEFT
                for run in paragraph.runs:
                    set_run_font(run, size=font_size, bold=(header and r_idx == 0))
            if header and r_idx == 0:
                set_cell_shading(cell, LIGHT_GRAY)
    if header:
        mark_repeat_header(table.rows[0])


def add_table(doc: Document, headers: list[str], rows: list[list[str]], widths: list[int], font_size=11.0):
    table = doc.add_table(rows=1, cols=len(headers))
    table.style = "Table Grid"
    for index, header in enumerate(headers):
        table.rows[0].cells[index].text = header
    for values in rows:
        cells = table.add_row().cells
        for index, value in enumerate(values):
            cells[index].text = value
    set_table_geometry(table, widths)
    style_table_text(table, header=True, font_size=font_size)
    after = doc.add_paragraph()
    after.paragraph_format.space_after = Pt(2)
    after.paragraph_format.line_spacing = 1.0
    return table


def add_field(run, instruction: str, placeholder: str = "") -> None:
    begin = OxmlElement("w:fldChar")
    begin.set(qn("w:fldCharType"), "begin")
    instr = OxmlElement("w:instrText")
    instr.set(qn("xml:space"), "preserve")
    instr.text = instruction
    separate = OxmlElement("w:fldChar")
    separate.set(qn("w:fldCharType"), "separate")
    text = OxmlElement("w:t")
    text.text = placeholder
    end = OxmlElement("w:fldChar")
    end.set(qn("w:fldCharType"), "end")
    run._r.extend([begin, instr, separate, text, end])


def add_toc(doc: Document, anchor) -> None:
    headings = [p for p in doc.paragraphs if p.style.name in {"Heading 1", "Heading 2"}]
    entries = [anchor.insert_paragraph_before() for heading in headings]
    begin = OxmlElement("w:fldChar")
    begin.set(qn("w:fldCharType"), "begin")
    begin.set(qn("w:dirty"), "true")
    instr = OxmlElement("w:instrText")
    instr.set(qn("xml:space"), "preserve")
    instr.text = ' TOC \\o "1-2" \\h \\z \\u '
    separate = OxmlElement("w:fldChar")
    separate.set(qn("w:fldCharType"), "separate")
    entries[0].add_run()._r.extend([begin, instr, separate])

    for index, (heading, entry) in enumerate(zip(headings, entries, strict=True)):
        bookmark = f"section_{index + 1}"
        add_bookmark(heading, bookmark, index + 3)
        fmt = entry.paragraph_format
        top_level = heading.style.name == "Heading 1"
        fmt.left_indent = Mm(0 if top_level else 5)
        fmt.first_line_indent = Pt(0)
        fmt.space_before = Pt(0)
        fmt.space_after = Pt(0)
        fmt.line_spacing = Pt(14)
        fmt.tab_stops.add_tab_stop(Mm(CONTENT_WIDTH_MM), WD_TAB_ALIGNMENT.RIGHT, WD_TAB_LEADER.DOTS)

        link = OxmlElement("w:hyperlink")
        link.set(qn("w:anchor"), bookmark)
        run = entry.add_run(heading.text)
        set_run_font(run, size=12, bold=top_level)
        link.append(run._r)
        entry._p.append(link)
        page = str(TOC_PAGES[index]) if index < len(TOC_PAGES) else ""
        run = entry.add_run("\t")
        set_run_font(run, size=12)
        add_field(run, f" PAGEREF {bookmark} \\h ", page)

    end = OxmlElement("w:fldChar")
    end.set(qn("w:fldCharType"), "end")
    entries[-1].add_run()._r.append(end)


def set_update_fields_on_open(doc: Document) -> None:
    settings = doc.settings._element
    update = settings.find(qn("w:updateFields"))
    if update is None:
        update = OxmlElement("w:updateFields")
        settings.append(update)
    update.set(qn("w:val"), "true")


def add_bookmark(paragraph, name: str, bookmark_id: int) -> None:
    start = OxmlElement("w:bookmarkStart")
    start.set(qn("w:id"), str(bookmark_id))
    start.set(qn("w:name"), name)
    end = OxmlElement("w:bookmarkEnd")
    end.set(qn("w:id"), str(bookmark_id))
    paragraph._p.insert(0, start)
    paragraph._p.append(end)


def configure_styles(doc: Document) -> None:
    styles = doc.styles
    normal = styles["Normal"]
    normal.font.name = "Times New Roman"
    normal._element.rPr.rFonts.set(qn("w:ascii"), "Times New Roman")
    normal._element.rPr.rFonts.set(qn("w:hAnsi"), "Times New Roman")
    normal._element.rPr.rFonts.set(qn("w:eastAsia"), "Times New Roman")
    normal.font.size = Pt(14)
    normal.font.color.rgb = RGBColor(0, 0, 0)
    normal.paragraph_format.alignment = WD_ALIGN_PARAGRAPH.JUSTIFY
    normal.paragraph_format.first_line_indent = Cm(1.25)
    normal.paragraph_format.space_before = Pt(0)
    normal.paragraph_format.space_after = Pt(0)
    normal.paragraph_format.line_spacing_rule = WD_LINE_SPACING.ONE_POINT_FIVE
    normal.paragraph_format.widow_control = True

    title = styles["Title"]
    title.font.name = "Times New Roman"
    title._element.rPr.rFonts.set(qn("w:ascii"), "Times New Roman")
    title._element.rPr.rFonts.set(qn("w:hAnsi"), "Times New Roman")
    title.font.size = Pt(18)
    title.font.bold = True
    title.font.italic = False
    title.font.color.rgb = RGBColor(0, 0, 0)
    title.paragraph_format.alignment = WD_ALIGN_PARAGRAPH.CENTER
    title.paragraph_format.space_before = Pt(0)
    title.paragraph_format.space_after = Pt(12)
    title.paragraph_format.first_line_indent = Pt(0)
    title.paragraph_format.line_spacing = 1.0
    title_p_pr = title._element.get_or_add_pPr()
    title_border = title_p_pr.find(qn("w:pBdr"))
    if title_border is not None:
        title_p_pr.remove(title_border)

    subtitle = styles["Subtitle"]
    subtitle.font.name = "Times New Roman"
    subtitle._element.rPr.rFonts.set(qn("w:ascii"), "Times New Roman")
    subtitle._element.rPr.rFonts.set(qn("w:hAnsi"), "Times New Roman")
    subtitle.font.size = Pt(14)
    subtitle.font.bold = False
    subtitle.font.italic = False
    subtitle.font.color.rgb = RGBColor(0, 0, 0)
    subtitle.paragraph_format.alignment = WD_ALIGN_PARAGRAPH.CENTER
    subtitle.paragraph_format.first_line_indent = Pt(0)
    subtitle.paragraph_format.space_after = Pt(6)
    subtitle.paragraph_format.line_spacing = 1.0

    for style_name, size, before, after, uppercase in (
        ("Heading 1", 16, 18, 10, True),
        ("Heading 2", 14, 14, 6, False),
        ("Heading 3", 14, 10, 4, False),
    ):
        style = styles[style_name]
        style.font.name = "Times New Roman"
        style._element.rPr.rFonts.set(qn("w:ascii"), "Times New Roman")
        style._element.rPr.rFonts.set(qn("w:hAnsi"), "Times New Roman")
        style._element.rPr.rFonts.set(qn("w:eastAsia"), "Times New Roman")
        style.font.size = Pt(size)
        style.font.bold = True
        style.font.color.rgb = RGBColor(0, 0, 0)
        style.paragraph_format.alignment = WD_ALIGN_PARAGRAPH.LEFT
        style.paragraph_format.first_line_indent = Pt(0)
        style.paragraph_format.space_before = Pt(before)
        style.paragraph_format.space_after = Pt(after)
        style.paragraph_format.line_spacing = 1.0
        style.paragraph_format.keep_with_next = True
        style.paragraph_format.keep_together = True

    if "Front Heading" not in styles:
        front = styles.add_style("Front Heading", WD_STYLE_TYPE.PARAGRAPH)
    else:
        front = styles["Front Heading"]
    front.font.name = "Times New Roman"
    front._element.rPr.rFonts.set(qn("w:ascii"), "Times New Roman")
    front._element.rPr.rFonts.set(qn("w:hAnsi"), "Times New Roman")
    front.font.size = Pt(16)
    front.font.bold = True
    front.font.color.rgb = RGBColor(0, 0, 0)
    front.paragraph_format.alignment = WD_ALIGN_PARAGRAPH.CENTER
    front.paragraph_format.first_line_indent = Pt(0)
    front.paragraph_format.space_after = Pt(18)
    front.paragraph_format.line_spacing = 1.0
    front.paragraph_format.keep_with_next = True

    caption = styles["Caption"]
    caption.font.name = "Times New Roman"
    caption._element.rPr.rFonts.set(qn("w:ascii"), "Times New Roman")
    caption._element.rPr.rFonts.set(qn("w:hAnsi"), "Times New Roman")
    caption.font.size = Pt(12)
    caption.font.italic = False
    caption.font.color.rgb = RGBColor(0, 0, 0)
    caption.paragraph_format.alignment = WD_ALIGN_PARAGRAPH.CENTER
    caption.paragraph_format.first_line_indent = Pt(0)
    caption.paragraph_format.space_before = Pt(4)
    caption.paragraph_format.space_after = Pt(10)
    caption.paragraph_format.line_spacing = 1.0
    caption.paragraph_format.keep_with_next = False

    for style_name in ("TOC 1", "TOC 2", "TOC 3"):
        if style_name in styles:
            style = styles[style_name]
            style.font.name = "Times New Roman"
            style._element.rPr.rFonts.set(qn("w:ascii"), "Times New Roman")
            style._element.rPr.rFonts.set(qn("w:hAnsi"), "Times New Roman")
            style.font.size = Pt(12)
            style.font.color.rgb = RGBColor(0, 0, 0)
            style.paragraph_format.space_before = Pt(0)
            style.paragraph_format.space_after = Pt(2)
            style.paragraph_format.line_spacing = 1.0


def add_custom_numbering(doc: Document) -> tuple[int, int]:
    numbering = doc.part.numbering_part.element
    abstract_ids = [int(el.get(qn("w:abstractNumId"))) for el in numbering.findall(qn("w:abstractNum"))]
    num_ids = [int(el.get(qn("w:numId"))) for el in numbering.findall(qn("w:num"))]
    next_abs = max(abstract_ids, default=0) + 1
    next_num = max(num_ids, default=0) + 1

    def make_abstract(abstract_id: int, fmt: str, text: str, left: int, hanging: int) -> None:
        abstract = OxmlElement("w:abstractNum")
        abstract.set(qn("w:abstractNumId"), str(abstract_id))
        multi = OxmlElement("w:multiLevelType")
        multi.set(qn("w:val"), "singleLevel")
        abstract.append(multi)
        level = OxmlElement("w:lvl")
        level.set(qn("w:ilvl"), "0")
        start = OxmlElement("w:start")
        start.set(qn("w:val"), "1")
        num_fmt = OxmlElement("w:numFmt")
        num_fmt.set(qn("w:val"), fmt)
        lvl_text = OxmlElement("w:lvlText")
        lvl_text.set(qn("w:val"), text)
        suff = OxmlElement("w:suff")
        suff.set(qn("w:val"), "tab")
        p_pr = OxmlElement("w:pPr")
        tabs = OxmlElement("w:tabs")
        tab = OxmlElement("w:tab")
        tab.set(qn("w:val"), "num")
        tab.set(qn("w:pos"), str(left))
        tabs.append(tab)
        ind = OxmlElement("w:ind")
        ind.set(qn("w:left"), str(left))
        ind.set(qn("w:hanging"), str(hanging))
        spacing = OxmlElement("w:spacing")
        spacing.set(qn("w:before"), "0")
        spacing.set(qn("w:after"), "80")
        spacing.set(qn("w:line"), "360")
        spacing.set(qn("w:lineRule"), "auto")
        p_pr.extend([tabs, ind, spacing])
        level.extend([start, num_fmt, lvl_text, suff, p_pr])
        abstract.append(level)
        numbering.append(abstract)

    make_abstract(next_abs, "bullet", "•", 720, 540)
    make_abstract(next_abs + 1, "decimal", "%1.", 720, 540)

    def make_num(num_id: int, abstract_id: int) -> None:
        num = OxmlElement("w:num")
        num.set(qn("w:numId"), str(num_id))
        abstract_ref = OxmlElement("w:abstractNumId")
        abstract_ref.set(qn("w:val"), str(abstract_id))
        num.append(abstract_ref)
        numbering.append(num)

    make_num(next_num, next_abs)
    make_num(next_num + 1, next_abs + 1)
    return next_num, next_num + 1


def new_numbering_instance(doc: Document, source_num_id: int) -> int:
    numbering = doc.part.numbering_part.element
    source = next(
        element
        for element in numbering.findall(qn("w:num"))
        if int(element.get(qn("w:numId"))) == source_num_id
    )
    abstract_ref = source.find(qn("w:abstractNumId"))
    if abstract_ref is None:
        raise ValueError(f"Numbering instance {source_num_id} has no abstractNumId")
    abstract_id = abstract_ref.get(qn("w:val"))
    num_ids = [int(element.get(qn("w:numId"))) for element in numbering.findall(qn("w:num"))]
    next_num_id = max(num_ids, default=0) + 1
    num = OxmlElement("w:num")
    num.set(qn("w:numId"), str(next_num_id))
    new_ref = OxmlElement("w:abstractNumId")
    new_ref.set(qn("w:val"), str(abstract_id))
    num.append(new_ref)
    level_override = OxmlElement("w:lvlOverride")
    level_override.set(qn("w:ilvl"), "0")
    start_override = OxmlElement("w:startOverride")
    start_override.set(qn("w:val"), "1")
    level_override.append(start_override)
    num.append(level_override)
    numbering.append(num)
    return next_num_id


def apply_numbering(paragraph, num_id: int) -> None:
    p_pr = paragraph._p.get_or_add_pPr()
    num_pr = p_pr.find(qn("w:numPr"))
    if num_pr is None:
        num_pr = OxmlElement("w:numPr")
        p_pr.append(num_pr)
    ilvl = OxmlElement("w:ilvl")
    ilvl.set(qn("w:val"), "0")
    num = OxmlElement("w:numId")
    num.set(qn("w:val"), str(num_id))
    num_pr.extend([ilvl, num])
    paragraph.paragraph_format.left_indent = Pt(36)
    paragraph.paragraph_format.first_line_indent = Pt(-27)
    paragraph.paragraph_format.space_after = Pt(4)
    paragraph.alignment = WD_ALIGN_PARAGRAPH.LEFT


def add_bullet(doc: Document, text: str, bullet_num_id: int, *, bold_lead: str | None = None):
    paragraph = doc.add_paragraph()
    apply_numbering(paragraph, bullet_num_id)
    if bold_lead and text.startswith(bold_lead):
        lead = paragraph.add_run(bold_lead)
        set_run_font(lead, size=14, bold=True)
        body = paragraph.add_run(text[len(bold_lead) :])
        set_run_font(body, size=14)
    else:
        run = paragraph.add_run(text)
        set_run_font(run, size=14)
    return paragraph


def add_numbered(doc: Document, text: str, decimal_num_id: int):
    paragraph = doc.add_paragraph()
    apply_numbering(paragraph, decimal_num_id)
    run = paragraph.add_run(text)
    set_run_font(run, size=14)
    return paragraph


def add_body(doc: Document, text: str, *, keep_with_next: bool = False, bold_lead: str | None = None):
    paragraph = doc.add_paragraph()
    paragraph.paragraph_format.keep_with_next = keep_with_next
    if bold_lead and text.startswith(bold_lead):
        lead = paragraph.add_run(bold_lead)
        set_run_font(lead, size=14, bold=True)
        rest = paragraph.add_run(text[len(bold_lead) :])
        set_run_font(rest, size=14)
    else:
        run = paragraph.add_run(text)
        set_run_font(run, size=14)
    return paragraph


def add_note(doc: Document, label: str, text: str):
    paragraph = doc.add_paragraph()
    paragraph.paragraph_format.left_indent = Cm(0.75)
    paragraph.paragraph_format.right_indent = Cm(0.5)
    paragraph.paragraph_format.first_line_indent = Pt(0)
    paragraph.paragraph_format.space_before = Pt(6)
    paragraph.paragraph_format.space_after = Pt(6)
    paragraph.paragraph_format.line_spacing = 1.15
    label_run = paragraph.add_run(f"{label}. ")
    set_run_font(label_run, size=12, bold=True)
    text_run = paragraph.add_run(text)
    set_run_font(text_run, size=12)
    p_pr = paragraph._p.get_or_add_pPr()
    shd = OxmlElement("w:shd")
    shd.set(qn("w:fill"), VERY_LIGHT_GRAY)
    p_pr.append(shd)
    return paragraph


def add_heading(doc: Document, text: str, level: int, *, page_break_before: bool = False):
    paragraph = doc.add_paragraph(text, style=f"Heading {level}")
    paragraph.paragraph_format.page_break_before = page_break_before
    for run in paragraph.runs:
        set_run_font(run, size=16 if level == 1 else 14, bold=True)
    return paragraph


def configure_section(section, *, title_page: bool = False) -> None:
    section.page_width = Mm(PAGE_WIDTH_MM)
    section.page_height = Mm(PAGE_HEIGHT_MM)
    section.top_margin = Mm(MARGIN_TOP_MM)
    section.bottom_margin = Mm(MARGIN_BOTTOM_MM)
    section.left_margin = Mm(MARGIN_LEFT_MM)
    section.right_margin = Mm(MARGIN_RIGHT_MM)
    section.header_distance = Mm(10)
    section.footer_distance = Mm(10)
    section.different_first_page_header_footer = title_page


def set_header_footer(section) -> None:
    header = section.header
    paragraph = header.paragraphs[0]
    paragraph.style = "Normal"
    paragraph.paragraph_format.first_line_indent = Pt(0)
    paragraph.paragraph_format.space_after = Pt(0)
    paragraph.paragraph_format.line_spacing = 1.0
    paragraph.alignment = WD_ALIGN_PARAGRAPH.LEFT
    run = paragraph.add_run("NeroOps — описание программы")
    set_run_font(run, size=9, color=BLACK)
    paragraph.add_run("\t")
    right = paragraph.add_run(f"API {DOCUMENT_VERSION}   Android {ANDROID_VERSION}")
    set_run_font(right, size=9, color=BLACK)
    tabs = paragraph.paragraph_format.tab_stops
    tabs.add_tab_stop(Mm(CONTENT_WIDTH_MM), alignment=2)

    footer = section.footer
    paragraph = footer.paragraphs[0]
    paragraph.paragraph_format.first_line_indent = Pt(0)
    paragraph.paragraph_format.space_before = Pt(0)
    paragraph.paragraph_format.space_after = Pt(0)
    paragraph.paragraph_format.line_spacing = 1.0
    paragraph.alignment = WD_ALIGN_PARAGRAPH.CENTER
    run = paragraph.add_run()
    set_run_font(run, size=10, color=GRAY)
    add_field(run, " PAGE ", "1")


def draw_wrapped_text(draw, box, text, font, fill, align="center", line_gap=8):
    x0, y0, x1, y1 = box
    max_width = x1 - x0 - 38
    words = text.split()
    lines: list[str] = []
    current = ""
    for word in words:
        candidate = f"{current} {word}".strip()
        if draw.textbbox((0, 0), candidate, font=font)[2] <= max_width:
            current = candidate
        else:
            if current:
                lines.append(current)
            current = word
    if current:
        lines.append(current)
    line_height = draw.textbbox((0, 0), "АЯ", font=font)[3] + line_gap
    total = line_height * len(lines) - line_gap
    y = y0 + (y1 - y0 - total) / 2
    for line in lines:
        bbox = draw.textbbox((0, 0), line, font=font)
        if align == "center":
            x = x0 + (x1 - x0 - (bbox[2] - bbox[0])) / 2
        else:
            x = x0 + 20
        draw.text((x, y), line, font=font, fill=fill)
        y += line_height


def create_architecture_diagram(path: Path) -> None:
    width, height = 1900, 720
    image = Image.new("RGB", (width, height), f"#{WHITE}")
    draw = ImageDraw.Draw(image)
    font_pairs = [
        (Path("C:/Windows/Fonts/arial.ttf"), Path("C:/Windows/Fonts/arialbd.ttf")),
        (
            Path("/System/Library/Fonts/Supplemental/Arial.ttf"),
            Path("/System/Library/Fonts/Supplemental/Arial Bold.ttf"),
        ),
        (
            Path("/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"),
            Path("/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"),
        ),
    ]
    font_path, bold_path = next(
        (regular, bold) for regular, bold in font_pairs if regular.is_file() and bold.is_file()
    )
    font = ImageFont.truetype(str(font_path), 32)
    bold = ImageFont.truetype(str(bold_path), 37)


    boxes = [
        (16, 28, 432, 324, "PWA", "React и IndexedDB\nОчередь записей\nService Worker"),
        (16, 396, 432, 692, "Android", "Kotlin и Compose\nRoom и файлы\nWorkManager"),
        (585, 78, 938, 642, "Nginx", "HTTPS\nПорт 8443\n\nПроверка\nлогина\nи пароля"),
        (1050, 78, 1440, 642, "FastAPI", "API /api/v1\n\nПроверка версий\nОтчёты\nВложения\nЭкспорт ZIP"),
        (1550, 78, 1884, 642, "Данные", "SQLite\nЗаписи\nЖурнал\nопераций\n\nВложения"),
    ]
    for x0, y0, x1, y1, title, body in boxes:
        draw.rounded_rectangle((x0, y0, x1, y1), radius=18, outline=f"#{BLACK}", width=4, fill=f"#{VERY_LIGHT_GRAY}")
        draw.line((x0, y0 + 85, x1, y0 + 85), fill=f"#{BLACK}", width=3)
        draw_wrapped_text(draw, (x0 + 5, y0 + 6, x1 - 5, y0 + 80), title, bold, f"#{BLACK}")
        body_lines = body.split("\n")
        line_height = 50
        total = len(body_lines) * line_height
        y = y0 + 100 + (y1 - (y0 + 100) - total) / 2
        for line in body_lines:
            bbox = draw.textbbox((0, 0), line, font=font)
            x = x0 + (x1 - x0 - (bbox[2] - bbox[0])) / 2
            draw.text((x, y), line, font=font, fill=f"#{BLACK}")
            y += line_height

    arrow_pairs = [
        ((432, 176), (585, 176)), ((432, 544), (585, 544)),
        ((938, 360), (1050, 360)), ((1440, 360), (1550, 360)),
    ]
    for start, end in arrow_pairs:
        draw.line((*start, *end), fill=f"#{BLACK}", width=5)
        ex, ey = end
        draw.polygon([(ex, ey), (ex - 24, ey - 14), (ex - 24, ey + 14)], fill=f"#{BLACK}")
        sx, sy = start
        draw.polygon([(sx, sy), (sx + 24, sy - 14), (sx + 24, sy + 14)], fill=f"#{BLACK}")

    image.save(path, format="PNG", optimize=True)


def add_title_page(doc: Document) -> None:
    p = doc.add_paragraph()
    p.alignment = WD_ALIGN_PARAGRAPH.CENTER
    p.paragraph_format.first_line_indent = Pt(0)
    p.paragraph_format.space_after = Pt(0)
    p.paragraph_format.line_spacing = 1.0
    r = p.add_run("ЕДИНАЯ СИСТЕМА ПРОГРАММНОЙ ДОКУМЕНТАЦИИ")
    set_run_font(r, size=12, bold=True)

    for _ in range(5):
        doc.add_paragraph().paragraph_format.space_after = Pt(0)

    p = doc.add_paragraph(style="Title")
    r = p.add_run("NeroOps")
    set_run_font(r, size=22, bold=True)

    p = doc.add_paragraph(style="Subtitle")
    r = p.add_run("ПРИВАТНЫЙ ДНЕВНИК ЗДОРОВЬЯ И ПОВСЕДНЕВНОЙ ЖИЗНИ\nДОМАШНЕГО ЖИВОТНОГО")
    set_run_font(r, size=14, bold=True)

    doc.add_paragraph().paragraph_format.space_after = Pt(8)
    p = doc.add_paragraph(style="Title")
    r = p.add_run("ОПИСАНИЕ ПРОГРАММЫ")
    set_run_font(r, size=18, bold=True)

    p = doc.add_paragraph(style="Subtitle")
    r = p.add_run(f"Сервер и PWA {DOCUMENT_VERSION}     Android {ANDROID_VERSION}")
    set_run_font(r, size=14)
    p = doc.add_paragraph(style="Subtitle")
    r = p.add_run("Состав разделов — по ГОСТ 19.402-78")
    set_run_font(r, size=12)

    for _ in range(6):
        doc.add_paragraph().paragraph_format.space_after = Pt(0)

    p = doc.add_paragraph()
    p.alignment = WD_ALIGN_PARAGRAPH.CENTER
    p.paragraph_format.first_line_indent = Pt(0)
    p.paragraph_format.line_spacing = 1.0
    r = p.add_run(str(BUILD_DATE.year))
    set_run_font(r, size=14)
    p.add_run().add_break(WD_BREAK.PAGE)


def add_front_matter(doc: Document):
    h = doc.add_paragraph("АННОТАЦИЯ", style="Front Heading")
    add_bookmark(h, "annotation", 1)
    add_body(
        doc,
        f"NeroOps объединяет браузерное приложение (PWA) и приложение для Android в одном дневнике питомца. Оба клиента работают с общим сервером и хранят на устройстве ещё не отправленные записи. В документе описаны сервер и PWA версии {DOCUMENT_VERSION} и клиент Android версии {ANDROID_VERSION}.",
    )
    add_body(
        doc,
        "Описание охватывает назначение программы, её состав, алгоритмы, технические средства, запуск, входные и выходные данные по ГОСТ 19.402-78. Приведены условия совместной работы с двух устройств и порядок обновления без потери очереди.",
    )
    add_body(
        doc,
        "Сервер можно запустить на персональном компьютере или на виртуальном сервере (VPS). В варианте с VPS телефон подключается по HTTPS с логином и паролем. После первого подключения записи можно создавать без сети. Программа сообщает, какие изменения подтверждены сервером и какие требуют проверки владельца.",
    )
    add_note(
        doc,
        "Граница применения",
        "NeroOps предназначен для регистрации наблюдений и подготовки сводок. Программа не ставит диагнозы, не определяет причинно-следственные связи и не заменяет консультацию ветеринарного специалиста.",
    )
    doc.add_page_break()

    h = doc.add_paragraph("СОДЕРЖАНИЕ", style="Front Heading")
    add_bookmark(h, "contents", 2)
    return doc.add_page_break()


def build_document(output: Path) -> None:
    doc = Document()
    doc.settings.odd_and_even_pages_header_footer = False
    configure_styles(doc)
    configure_section(doc.sections[0], title_page=True)
    set_update_fields_on_open(doc)
    bullet_num_id, decimal_num_id = add_custom_numbering(doc)

    props = doc.core_properties
    props.title = DOCUMENT_TITLE
    props.subject = "Описание программы по ГОСТ 19.402-78"
    props.author = "NeroOps project documentation"
    props.keywords = "NeroOps, ГОСТ 19.402-78, ЕСПД, описание программы"
    props.comments = f"Ветка {SOURCE_BRANCH}, исходная версия {SOURCE_COMMIT}"

    add_title_page(doc)
    contents_end = add_front_matter(doc)

    add_heading(doc, "1 Общие сведения", 1, page_break_before=True)
    add_heading(doc, "1.1 Обозначение и наименование программы", 2)
    add_body(doc, "Программа называется NeroOps.")
    add_body(doc, "Полное наименование — «NeroOps — приватный дневник здоровья и повседневной жизни домашнего животного».")
    add_body(doc, f"Версия сервера и PWA — {DOCUMENT_VERSION}. Версия Android — {ANDROID_VERSION}, код сборки 3. Идентификатор приложения — ru.neroops.")
    add_body(
        doc,
        "В репозитории используется условное обозначение документа NEROOPS-OP-0.1.0. Обозначение по системе организации-разработчика не присвоено.",
    )
    add_body(
        doc,
        f"Описание составлено {BUILD_DATE:%d.%m.%Y} по исходному коду ветки «{SOURCE_BRANCH}» репозитория NeroOps, коммит {SOURCE_COMMIT}.",
    )

    add_heading(doc, "1.2 Программное обеспечение, необходимое для функционирования", 2)
    add_table(
        doc,
        ["Уровень", "Необходимое программное обеспечение", "Назначение"],
        [
            ["Сервер", "Python 3.12 или новее, пакет NeroOps и зависимости из pyproject.toml", "Выполнение запросов, расчёт отчётов и работа с файлами"],
            ["Сервер", "FastAPI, Uvicorn, Pydantic Settings, SQLAlchemy, Alembic, python-multipart, tzdata", "HTTP API, валидация, хранение, миграции и обработка часовых поясов"],
            ["Аналитика", "NumPy и стандартная библиотека Python", "Описательная статистика и сравнение периодов"],
            ["PWA", "Браузер с JavaScript, IndexedDB, Service Worker, Fetch API, Web Crypto и Canvas", "Формы, кэш, очередь и обработка изображений"],
            ["Android", "Android 8.0 (API 26) или новее, подписанный APK", "Ввод, локальная история, очередь, отчёты и экспорт"],
            ["Сборка PWA", "Node.js 24 или новее, npm, TypeScript, Vite", "Сборка клиента React"],
            ["Сборка APK", "JDK 17, Gradle 9.3.1, Android Gradle Plugin 9.1.1, Kotlin 2.2.21, Android SDK 37", "Компиляция, тестирование и подпись APK"],
            ["Контейнер", "Docker и Docker Compose — при контейнерном способе запуска", "Сборка и изолированный запуск приложения"],
            ["VPS", "Nginx, действующий сертификат для адреса сервера, файл паролей", "Доступ к приложению по HTTPS с проверкой логина и пароля"],
        ],
        [1500, 4100, CONTENT_WIDTH_DXA - 5600],
        font_size=10.5,
    )
    add_body(
        doc,
        "На macOS для фонового запуска могут использоваться пользовательские службы launchd. Их установка автоматизирована скриптом scripts/install_launch_agents.py.",
    )

    add_heading(doc, "1.3 Языки программирования и представления данных", 2)
    add_table(
        doc,
        ["Язык / формат", "Область применения"],
        [
            ["Python 3.12", "Сервер, модели данных, схемы валидации, API, отчёты, хранение вложений, резервное копирование"],
            ["TypeScript / TSX", "PWA на React, формы, локальные отчёты и синхронизация IndexedDB"],
            ["Kotlin и XML", "Экраны Android на Jetpack Compose, локальное хранение Room, HTTP-клиент, фоновые задачи и ресурсы APK"],
            ["JavaScript", "Service Worker для кэширования оболочки PWA"],
            ["HTML и CSS", "Разметка и визуальное оформление клиентского приложения"],
            ["SQL / SQLite", "Профиль, записи, файлы и журнал изменений на сервере. Отдельная база Room на каждом устройстве Android"],
            ["YAML, TOML, JSON, Web App Manifest, XML plist", "Конфигурация сборки, контейнера, пакета, PWA и служб macOS"],
        ],
        [2300, CONTENT_WIDTH_DXA - 2300],
    )

    add_heading(doc, "1.4 Состав поставки и размещение данных", 2)
    add_body(
        doc,
        "Сервер находится в backend/neroops, миграции — в migrations, PWA — во frontend, Android — в android/app. Сборка веб-клиента попадает во frontend/dist. Сценарии запуска и резервирования находятся в scripts и deploy. APK собирается отдельно. Закрытый ключ подписи в репозиторий не входит.",
    )
    add_body(
        doc,
        "По умолчанию сервер хранит базу neroops.sqlite3 и каталог attachments в data. На VPS постоянный каталог подключён к /data контейнера. Браузер хранит кэш и очередь в IndexedDB. Android хранит данные Room и ожидающие отправки вложения в закрытой области приложения.",
    )

    add_heading(doc, "2 Функциональное назначение", 1)
    add_heading(doc, "2.1 Назначение программы", 2)
    add_body(
        doc,
        "NeroOps предназначен для ведения дневника здоровья и повседневной активности домашнего животного. Владелец вводит наблюдения с телефона или компьютера, просматривает историю, формирует сводки и выгружает данные. Основную копию дневника хранят на Mac или на VPS.",
    )
    add_body(
        doc,
        "Владелец может создать запись на телефоне, а затем просмотреть или исправить её в браузере. В варианте с VPS компьютер владельца может быть выключен. Пока нет связи, каждое устройство отвечает за сохранность своих неподтверждённых изменений.",
    )

    add_heading(doc, "2.2 Классы решаемых задач", 2)
    tasks = [
        "Ведение профиля питомца с именем, видом, породой и датой рождения.",
        "Регистрация кормлений, прогулок, симптомов, самочувствия, тренировок, лекарств, веса, визитов к ветеринару и произвольных заметок.",
        "Присоединение к записи фотографий и документов PDF.",
        "Просмотр хронологии, фильтрация по типу, изменение и удаление записей.",
        "Просмотр событий дня. В Android отдельно указано время последнего кормления, прогулки и приёма лекарства.",
        "Формирование агрегированного отчёта за заданный период по активности, типам записей, симптомам, средним оценкам и весу.",
        "Расчёт метрик здоровья, сравнение с непосредственно предшествующим периодом и поиск временных ассоциаций между кормлениями и симптомами.",
        "Локальное хранение истории, отправка очереди и сопоставление вариантов при одновременном редактировании.",
        "Экспорт пользовательских данных в ZIP с JSON, CSV и вложениями.",
        "Создание согласованной резервной копии SQLite и каталога вложений.",
        "Доступ с Android и из браузера к общему серверу по HTTPS.",
    ]
    for item in tasks:
        add_bullet(doc, item, bullet_num_id)

    add_heading(doc, "2.3 Функциональные ограничения", 2)
    limitations = [
        "В каждом дневнике один основной питомец. Сервер выбирает первый созданный профиль.",
        "На VPS доступ проверяет Nginx. Все допущенные пользователи работают с одним дневником. Встроенного разграничения прав нет.",
        "Для первого входа и загрузки файлов нужна сеть. В Android после подключения к совместимому серверу можно создавать, править и удалять записи без связи. В PWA без связи доступно создание. На старом API Android открывает дневник для чтения.",
        "Допускаются JPEG, PNG, WebP, HEIC и PDF. К записи можно добавить до пяти файлов размером до 12 МиБ каждый.",
        "Программа проверяет указанный MIME-тип и число полученных байтов. Сигнатуру формата файла она не анализирует.",
        "В один отчёт входит не более 3661 календарного дня с учётом обеих границ.",
        "Без сети клиент рассчитывает сводку по доступным записям. Сравнение периодов и связь с кормлениями рассчитывает сервер. В Android доступен последний загруженный отчёт за выбранный период.",
        "Объём базы данных и архивов не ограничивается программой и зависит от числа записей и вложений.",
        "Программа не является медицинским изделием и не должна использоваться как единственный источник для клинических решений.",
    ]
    for item in limitations:
        add_bullet(doc, item, bullet_num_id)

    add_heading(doc, "3 Описание логической структуры", 1)
    add_heading(doc, "3.1 Общая архитектура", 2)
    add_body(
        doc,
        "Браузерное приложение React и нативный клиент Android используют общий HTTP API с префиксом /api/v1. Сервер FastAPI раздаёт файлы PWA, проверяет запросы, формирует отчёты и работает с SQLite. Содержимое вложений хранится в отдельных файлах.",
    )
    with tempfile.TemporaryDirectory(prefix="neroops-program-description-") as temporary:
        diagram_path = Path(temporary) / "architecture.png"
        create_architecture_diagram(diagram_path)
        paragraph = doc.add_paragraph()
        paragraph.alignment = WD_ALIGN_PARAGRAPH.CENTER
        paragraph.paragraph_format.first_line_indent = Pt(0)
        paragraph.paragraph_format.keep_with_next = True
        run = paragraph.add_run()
        picture = run.add_picture(str(diagram_path), width=Mm(166))
        picture._inline.docPr.set(
            "descr",
            "PWA и Android обращаются через Nginx по HTTPS к FastAPI. Сервер хранит записи и метаданные в SQLite, а вложения — в файловом каталоге.",
        )
        picture._inline.docPr.set("title", "Логическая схема NeroOps")
        doc.add_paragraph("Рисунок 1 — Обмен данными при размещении NeroOps на VPS", style="Caption")
    add_body(
        doc,
        "На VPS Nginx принимает HTTPS-запросы на порту 8443 и передаёт их приложению через 127.0.0.1:18000. Дополнительная VPN для этого варианта не требуется. При локальном запуске на Mac браузер обращается к 127.0.0.1:8000. Для доступа из частной сети можно использовать Tailscale Serve.",
    )

    add_heading(doc, "3.2 Структура программы и функции составных частей", 2)
    add_table(
        doc,
        ["Компонент", "Файл / каталог", "Основная функция"],
        [
            ["Точка входа сервера", "backend/neroops/main.py", "Создание FastAPI, запуск миграций, создание профиля по умолчанию, подключение API и обслуживание PWA"],
            ["HTTP API", "backend/neroops/api.py", "Правка профиля, работа с записями и вложениями, фильтры, отчёты и экспорт"],
            ["Настройки", "backend/neroops/config.py", "Чтение переменных окружения, пути данных, часовой пояс, CORS"],
            ["Доступ к БД", "backend/neroops/database.py", "Подключения SQLAlchemy, контроль внешних ключей и журналирование WAL"],
            ["Модели", "backend/neroops/models.py", "Профиль, записи, вложения, журнал создания и время в UTC"],
            ["Синхронизация", "backend/neroops/services/sync.py", "Проверка версий, повторов и отметок об удалении"],
            ["Схемы", "backend/neroops/schemas.py", "Pydantic-валидация входных payload и модели ответов"],
            ["Общая сводка", "backend/neroops/services/reports.py", "Агрегирование выбранных записей в SummaryResponse"],
            ["Аналитика здоровья", "backend/neroops/services/health_analytics.py", "Метрики периода, сравнение долей и частот, ассоциации кормлений и симптомов"],
            ["Файловое хранение", "backend/neroops/services/storage.py", "Проверка MIME/размера, потоковая запись, SHA-256 и очистка частичного файла"],
            ["Миграции", "migrations/", "Создание и развитие схемы SQLite через Alembic"],
            ["Корневой UI", "frontend/src/App.tsx", "Экраны, формы, локальные сводки и координация синхронизации"],
            ["HTTP-клиент", "frontend/src/api.ts", "Запросы к API, постраничная загрузка, загрузка вложений и синхронизация очереди"],
            ["Хранилище PWA", "frontend/src/db.ts", "Кэш, операции отправки и метаданные IndexedDB"],
            ["Конфигурация форм", "frontend/src/entryConfig.ts", "Поля, типы, подписи и порядок девяти видов записи"],
            ["Service Worker", "frontend/public/sw.js", "Кэш оболочки PWA. Запросы API идут на сервер"],
            ["Android", "android/app/src/main", "Экраны Compose, состояние ViewModel и доступ к хранилищу ключей"],
            ["Данные Android", "data/local, data/remote, data/sync в пакете ru.neroops", "Room, сетевые запросы Retrofit и OkHttp, сверка истории и задания WorkManager"],
            ["Доступ с VPS", "compose.vps.yaml, deploy/nginx/", "Контейнер, HTTPS и проверка доступа"],
            ["Резервное копирование", "scripts/backup.py", "Согласованная копия SQLite и ZIP-архив данных"],
        ],
        [2250, 3100, CONTENT_WIDTH_DXA - 5350],
        font_size=9.8,
    )

    add_heading(doc, "3.3 Алгоритм запуска", 2)
    startup_steps = [
        "Операционная система вызывает Uvicorn. В параметрах запуска указывается объект neroops.main:app.",
        "Конфигурация считывает переменные окружения с префиксом NEROOPS_ и создаёт каталоги данных и вложений.",
        "Alembic применяет все миграции до актуального состояния схемы.",
        "Сервер открывает сессию SQLite. Для соединений включаются внешние ключи и режим журнала WAL.",
        "Если таблица pets пуста, создаётся профиль «Неро», вид dog, порода «Лабрадор».",
        "FastAPI активирует маршруты /api/v1, CORS и раздачу статических ресурсов frontend/dist.",
        "Браузер загружает PWA. Установленная версия регистрирует Service Worker и читает кэш IndexedDB.",
        "При запуске Android открывает Room и применяет миграции с сохранением очереди. При первом запуске пользователь вводит адрес HTTPS, логин и пароль дневника.",
        "Клиент Android проверяет /health и /bootstrap. Адрес с портом, логин и UUID питомца определяют профиль. Android Keystore защищает ключ шифрования пароля.",
        "Для активного профиля клиент возобновляет отправку очереди и загружает историю. До завершения первой полной сверки он помечает историю как частичную.",
    ]
    startup_num_id = new_numbering_instance(doc, decimal_num_id)
    for step in startup_steps:
        add_numbered(doc, step, startup_num_id)

    add_heading(doc, "3.4 Алгоритм создания и синхронизации записи", 2)
    sync_steps = [
        "Владелец выбирает тип и заполняет поля. Клиент назначает UUID записи и файлов. Для времени события передаётся явное смещение от UTC.",
        "PWA при возможности уменьшает изображения, кроме HEIC. Android получает файлы через системное окно, проверяет размер потока, вычисляет SHA-256 и сохраняет приватную копию.",
        "PWA сохраняет новую запись и очередь в IndexedDB. Android в одной транзакции Room сохраняет запись, ссылки на файлы и операции отправки. Каждый файл зависит от подтверждения предыдущей операции.",
        "Оба клиента сверяют профиль и поддержку безопасных повторов. Для спорной операции старой очереди PWA предлагает сверку. В Android задачу при наличии сети запускает WorkManager.",
        "Сервер проверяет поля POST /entries. В одной транзакции SQLite он создаёт запись, сохраняет отпечаток исходного запроса и увеличивает ревизию дневника.",
        "Каждый файл отправляется отдельно с X-Attachment-ID и версией родительской записи. Приём файла изменяет эту версию. Перед удалением приватной копии Android сверяет UUID, размер и SHA-256 с данными сервера.",
        "При потере ответа клиент Android перечитывает объект по UUID. Совпадающий результат подтверждает операцию. Повтор с другим содержимым даёт код 409. Для удалённого UUID сервер возвращает 410. Фоновый повтор не восстанавливает удалённую запись.",
        "Подтверждение и снятие операции с очереди происходят в одной транзакции. При временном отказе интервал растёт от 30 секунд. После пяти попыток доступен ручной повтор. Код 429 учитывает срок Retry-After. При утрате ключа или коде 401 приложение запрашивает вход и сохраняет очередь.",
    ]
    sync_num_id = new_numbering_instance(doc, decimal_num_id)
    for step in sync_steps:
        add_numbered(doc, step, sync_num_id)

    add_heading(doc, "3.5 Алгоритмы просмотра, изменения и удаления", 2)
    add_body(
        doc,
        "Android загружает историю во временную таблицу страницами до 200 записей. Он сверяет ревизию, общее число и множество UUID с /entries/ids. При расхождении загрузка повторяется один раз. При новом сбое остаётся прежняя история. Полный снимок обновляет только подтверждённые записи этого профиля. Фильтры меняют видимый список.",
    )
    add_body(
        doc,
        "При изменении записи, профиля или вложения клиенты передают версию в заголовке If-Match. Сервер проверяет её и изменяет объект в одной транзакции. Код 412 означает устаревшую версию, 428 — отсутствие обязательного условия. Android показывает оба варианта. Владелец может принять серверный вариант либо создать отдельную запись с новым UUID. Для профиля поля сверяют вручную.",
    )
    add_body(
        doc,
        "Перед удалением приложение запрашивает подтверждение. При удалении сервер оставляет в журнале отметки об UUID записи и её файлов. Пустой ответ 204 завершает операцию. Если ответ потерян, клиент проверяет результат чтением объекта.",
    )

    add_heading(doc, "3.6 Алгоритмы формирования отчётов", 2)
    report_steps = [
        "Владелец выбирает даты начала и окончания. Клиент запрашивает /api/v1/reports/summary. Без сети он формирует базовую сводку по записям на устройстве.",
        "Сервер переводит границы периода из часового пояса NEROOPS_TIMEZONE в UTC. В выборку входят события с полуночи первого дня до полуночи следующего за периодом дня, исключая правую границу.",
        "Сервис reports.py подсчитывает общее число записей и количества по типам.",
        "Для symptom суммируется payload.count по payload.category. Для оценок appetite, energy, mood, sleep, pain, quality и engagement средние округляются до двух знаков.",
        "Для weight формируется упорядоченный временной ряд, а для всех записей — число событий по локальным дням.",
        "Android показывает часовой пояс дневника, момент последней сверки и число ожидающих отправки событий. Отчёт хранится отдельно для каждого профиля, периода и часового пояса. Ответ для прежних дат не заменяет текущий отчёт.",
    ]
    report_num_id = new_numbering_instance(doc, decimal_num_id)
    for step in report_steps:
        add_numbered(doc, step, report_num_id)

    add_body(doc, "Клиент запрашивает /api/v1/reports/health за те же даты. Если аналитика недоступна, базовая сводка остаётся на экране. Для расчёта сервер выполняет следующие действия.")
    health_report_steps = [
        "Выбирает записи за указанный период и непосредственно предшествующий период равной длины. Границы обоих периодов включительны и определяются по NEROOPS_TIMEZONE.",
        "Считает день симптомным при наличии хотя бы одной записи симптома. Долю дней без записанных симптомов рассчитывает от всех календарных дней периода. Частоту рассчитывает как число записанных эпизодов, делённое на число дней периода и умноженное на семь.",
        "Рассчитывает средние оценки, раздельно учитывая общую бодрость и бодрость на прогулке. Сравнивает долю дней без симптомов, частоту эпизодов и оценки, имеющиеся в обоих периодах. Абсолютное изменение равно текущему значению минус предыдущее. Относительное изменение равно абсолютному, делённому на модуль предыдущего значения. При нулевом знаменателе относительное изменение отсутствует.",
        "Для записей выбранного периода относит каждый симптом максимум к одному ближайшему строго предшествующему кормлению в пределах 24 часов. Если такие кормления совпадают по времени, выбирает последнее по идентификатору. Группирует кормления по названию еды после удаления краевых пробелов и приведения регистра. Показывает группы с тремя и более кормлениями.",
        "Для каждого вида еды возвращает число кормлений, долю кормлений с последующей записью симптома, число эпизодов по категориям и медианное время до записи симптома. Доля описывает временную ассоциацию. Причинную связь по ней установить нельзя.",
    ]
    health_report_num_id = new_numbering_instance(doc, decimal_num_id)
    for step in health_report_steps:
        add_numbered(doc, step, health_report_num_id)

    add_heading(doc, "3.7 Алгоритмы работы с файлами, экспортом и резервными копиями", 2)
    add_body(
        doc,
        "Сервер проверяет заявленный MIME-тип и размер вложения. Он читает файл блоками по 1 МиБ и вычисляет SHA-256. На диске используется уникальное имя UUID с исходным расширением. Для отображения сохраняется очищенное имя. При ошибке записи сервер удаляет неполный файл.",
    )
    add_body(
        doc,
        "Сервер создаёт ZIP во временном файле и передаёт его потоком. В архив входят pet.json, entries.json, entries.csv и вложения. Для совпадающих имён используется дополнительный подкаталог. Android проверяет полноту ZIP, сверяет JSON с CSV и контрольные суммы файлов. Только после проверки он предлагает выбрать место сохранения. Неотправленные данные в архив не входят.",
    )
    add_body(
        doc,
        "Сценарий scripts/backup.py использует механизм резервного копирования SQLite. Архив содержит neroops.sqlite3, каталог attachments и manifest.json. Чтобы база и файлы соответствовали друг другу, при переносе приостанавливают запись. До работы с исходными данными проверяют восстановление в отдельном каталоге.",
    )

    add_heading(doc, "3.8 Используемые методы", 2)
    methods = [
        "Строгая валидация payload через отдельную Pydantic-модель для каждого EntryType.",
        "Генерация UUID на клиенте для устойчивой идемпотентности офлайн-синхронизации.",
        "Нормализация времени к UTC в БД и перевод в заданный часовой пояс при календарной агрегации.",
        "Реляционная целостность SQLite с внешними ключами и каскадным удалением.",
        "Режим SQLite WAL для устойчивой работы чтения и записи.",
        "Кэш и очередь в IndexedDB для браузера и в Room для Android.",
        "Загрузка оболочки PWA из сети с переходом на кэш при сбое. Запросы API не кэшируются.",
        "Потоковая запись вложений с ограничением размера и контрольной суммой SHA-256.",
        "Разделение HTTP, доменной аналитики и хранения на независимые модули.",
        "Миграции Alembic для серверной базы и миграции Room для локальной базы Android.",
    ]
    for item in methods:
        add_bullet(doc, item, bullet_num_id)

    add_heading(doc, "3.9 Связи с другими программами", 2)
    add_table(
        doc,
        ["Внешняя программа / подсистема", "Способ связи", "Передаваемые данные"],
        [
            ["Браузер / установленное PWA", "HTTP(S), Fetch API", "JSON, multipart/form-data, изображения, PDF, ZIP"],
            ["Android", "Retrofit и OkHttp по HTTPS", "JSON, вложения и архив. Пароль передаётся только выбранному серверу"],
            ["SQLite", "SQLAlchemy на сервере, Room на Android", "Профиль, записи, сведения о файлах, версиях, удалениях и очереди"],
            ["Файловая система", "Операции Python pathlib и потоковая запись", "Вложения, архивы, журналы"],
            ["Alembic", "Вызов command.upgrade при старте", "Версии и DDL схемы БД"],
            ["Nginx", "HTTPS и HTTP Basic", "Запросы на порт 8443 VPS и ответы локальной службы"],
            ["Tailscale Serve", "Дополнительный вариант для Mac", "Запросы к локальному порту 8000 по частной сети"],
            ["launchd", "Пользовательские plist-службы macOS", "Параметры запуска сервера и расписание backup"],
            ["Docker", "Образ и постоянный том", "Приложение и каталог данных /data"],
        ],
        [2500, 2800, CONTENT_WIDTH_DXA - 5300],
        font_size=10.2,
    )

    add_heading(doc, "4 Используемые технические средства", 1)
    add_heading(doc, "4.1 Серверное техническое средство", 2)
    add_body(
        doc,
        "Сервером может служить персональный компьютер или VPS. Для VPS подготовлен образ с Python 3.12. Файл compose.vps.yaml ограничивает контейнер 384 МиБ оперативной памяти и половиной вычислительной мощности одного ядра. Потребности операционной системы и других служб оценивают отдельно.",
    )
    add_body(
        doc,
        "На диске нужно место для приложения, базы SQLite, вложений, резервных копий и временного ZIP. На VPS каталог /srv/neroops/data хранит постоянные данные, /srv/neroops/scratch — временные файлы.",
    )

    add_heading(doc, "4.2 Клиентские технические средства", 2)
    add_body(
        doc,
        "Пользователь работает в браузере компьютера, в PWA на iPhone или в приложении на устройстве с Android 8.0 и новее. Универсальный APK включает библиотеки для arm64-v8a, armeabi-v7a, x86 и x86_64. Для установки нужны свободное место и разрешение Android на установку из выбранного источника.",
    )
    add_body(
        doc,
        "Android выбирает файлы и место сохранения ZIP через системные окна. Приватные копии вложений занимают место до подтверждения отправки. Для просмотра отдельных форматов на устройстве требуется совместимое приложение.",
    )

    add_heading(doc, "4.3 Сетевые средства", 2)
    add_body(
        doc,
        "На компьютере с локальным сервером браузер использует 127.0.0.1:8000. Для соединения с VPS нужны Wi-Fi или мобильная передача данных, доступ к порту 8443 и действующий сертификат для указанного адреса. Android не следует перенаправлениям и проверяет сертификат средствами системы.",
    )
    add_body(
        doc,
        "При недоступности сервера остаётся локальная копия. Для продолжения синхронизации нужен вход в тот же профиль. При выходе Android удаляет пароль и ключ этого профиля. Облачное копирование данных приложения и их системный перенос на новое устройство отключены.",
    )

    add_heading(doc, "5 Вызов и загрузка", 1)
    add_heading(doc, "5.1 Подготовка к запуску", 2)
    add_body(doc, "Команды выполняют в корне репозитория. Для сборки APK параметры подписи хранят вне репозитория.")
    commands = add_table(
        doc,
        ["Команда", "Результат"],
        [
            ["make install", "Создание .venv, установка Python-пакета с dev-зависимостями и npm-пакетов"],
            ["make dev", "Одновременный запуск Uvicorn с reload на 127.0.0.1:8000 и Vite на 127.0.0.1:5173"],
            ["make run", "Сборка frontend и запуск одного Uvicorn-процесса на 127.0.0.1:8000"],
            ["make install-service", "Сборка frontend и установка служб launchd сервера и ежедневного backup"],
            ["make docker", "Сборка и запуск локального контейнера с постоянным каталогом данных"],
            ["make android-check", "Модульные тесты, анализ и отладочная сборка APK"],
            ["make android-integration", "Проверка на выделенном эмуляторе с локальным тестовым сервером и Chrome"],
            ["make apk", "Тесты, анализ, сборка, проверка подписи и создание контрольной суммы APK"],
        ],
        [2900, CONTENT_WIDTH_DXA - 2900],
        font_size=10.5,
    )
    add_note(doc, "Подготовка сервера", "До миграции сохраняют согласованную копию базы и вложений и проверяют восстановление. Сначала обновляют сервер и PWA, проверяют очереди на всех устройствах и только затем включают обязательную проверку версий. Порядок приведён в docs/ANDROID.md.")

    add_heading(doc, "5.2 Способы вызова", 2)
    modes = [
        "Для разработки используют make dev. Клиент доступен на http://127.0.0.1:5173, API — на http://127.0.0.1:8000/docs.",
        "Для локального запуска выполняют make run и открывают http://127.0.0.1:8000.",
        "На Mac приложение запускают файлом start-neroops.command и останавливают файлом stop-neroops.command.",
        "Фоновый запуск на macOS выполняет служба launchd.",
        "На VPS запускают заранее собранный образ с compose.vps.yaml. Nginx обслуживает браузер и приложение по HTTPS.",
        "На iPhone открывают адрес дневника в Safari и добавляют приложение на домашний экран.",
        "На Android проверяют SHA-256 файла и отпечаток сертификата подписи. Открывают APK и выбирают установку или обновление. Для сохранения очереди при обновлении оставляют прежнее приложение установленным.",
    ]
    for item in modes:
        add_bullet(doc, item, bullet_num_id)

    add_heading(doc, "5.3 Адрес загрузки и загрузочные данные", 2)
    add_body(
        doc,
        "Точка входа серверного процесса — объект app модуля neroops.main. Uvicorn импортирует его с app-dir backend. Собранные файлы клиента загружаются браузером с корня /. Статические ресурсы обслуживаются из frontend/dist/assets, а произвольный маршрут SPA возвращает frontend/dist/index.html.",
    )
    add_body(
        doc,
        "В Docker код находится в /app, постоянные данные — в /data. На Android точка входа — MainActivity. Для подключения указывают адрес вида https://<IPv4>:8443 без пути API, логин и пароль дневника. Пароль администратора VPS приложению не нужен.",
    )

    add_heading(doc, "5.4 Использование оперативной памяти и объём программы", 2)
    add_body(
        doc,
        "Расход оперативной памяти зависит от числа загруженных записей, объёма отчётов и количества открытых изображений. При экспорте сервер хранит в памяти записи, их представления в JSON и CSV и сведения о вложениях. Архив ZIP он формирует во временном файле на диске и передаёт клиенту блоками по 256 КиБ.",
    )
    add_body(
        doc,
        "Размер подписанного APK версии 1.0.0 составляет 8 806 064 байта. После установки дисковое пространство дополнительно занимают база Room, временные документы и вложения. Для экспорта проверяется свободное место с резервом 8 МиБ.",
    )

    add_heading(doc, "6 Входные данные", 1)
    add_heading(doc, "6.1 Общая характеристика", 2)
    add_body(
        doc,
        "Владелец вводит данные в формах Android или PWA. Сервер принимает JSON и файлы multipart/form-data. На VPS Nginx проверяет логин и пароль дневника. Приложение не запрашивает системные учётные данные сервера.",
    )
    add_body(
        doc,
        "Запись содержит идентификаторы id и pet_id в формате UUID, тип, время occurred_at в ISO 8601, необязательную заметку до 4000 символов и объект payload. Время хранится в UTC. Дата рождения и дата следующего визита к врачу остаются календарными датами.",
    )

    add_heading(doc, "6.2 Входные данные профиля", 2)
    add_table(
        doc,
        ["Поле", "Тип и ограничение", "Обязательность"],
        [
            ["name", "Строка 1–100 символов", "Да"],
            ["species", "Строка 1–50 символов", "Нет, по умолчанию dog"],
            ["breed", "Строка до 100 символов", "Нет"],
            ["birth_date", "Календарная дата YYYY-MM-DD", "Нет"],
        ],
        [2300, 4300, CONTENT_WIDTH_DXA - 6600],
    )

    add_heading(doc, "6.3 Входные данные записей", 2)
    add_table(
        doc,
        ["Тип", "Обязательные поля payload", "Необязательные поля и ограничения"],
        [
            ["feeding", "food длиной 1–200", "amount > 0, unit из g, kg, ml, portion, piece. Оценка appetite 1–5, reaction до 500"],
            ["walk", "duration_minutes от 1 до 1440", "distance_km ≥ 0, energy и quality от 1 до 5"],
            ["symptom", "category из справочника, severity 1–5", "Доступна категория ears. Число эпизодов count от 1 до 100, по умолчанию 1. Поле body_area до 100, description до 1000"],
            ["wellbeing", "appetite, energy, mood от 1 до 5", "sleep и pain от 1 до 5"],
            ["training", "duration_minutes от 1 до 1440", "commands до 30 строк, engagement от 1 до 5, result до 500"],
            ["medication", "name длиной 1–200, dose > 0, unit", "Для unit допустимы mg, ml, tablet, capsule, drop, dose"],
            ["weight", "0 < weight_kg ≤ 200", "В форме Android допустима десятичная запятая"],
            ["vet_visit", "reason длиной 1–1000", "diagnosis до 2000, recommendations до 4000, follow_up_date в формате даты"],
            ["note", "Нет", "title до 200, общий текст note до 4000"],
        ],
        [1750, 3300, CONTENT_WIDTH_DXA - 5050],
        font_size=9.8,
    )
    add_body(
        doc,
        "Неизвестные поля payload запрещены. Для тренировочных команд пробелы по краям удаляются, пустые элементы исключаются. Числовые оценки используют шкалу от 1 до 5.",
    )

    add_heading(doc, "6.4 Вложения", 2)
    add_table(
        doc,
        ["Параметр", "Требование"],
        [
            ["Количество", "Не более 5 файлов на одну запись"],
            ["Размер", "Не более 12 МиБ на файл"],
            ["MIME-типы", "image/jpeg, image/png, image/webp, image/heic, application/pdf"],
            ["Идентификатор", "Заголовок X-Attachment-ID содержит UUID. Для повтора сохраняют исходный UUID, имя, MIME-тип и содержимое файла"],
            ["Имя", "Допустимы латинские буквы, цифры, точка, подчёркивание и дефис. После очистки остаётся до 200 символов"],
        ],
        [2600, CONTENT_WIDTH_DXA - 2600],
    )

    add_heading(doc, "6.5 Параметры запросов и конфигурации", 2)
    add_table(
        doc,
        ["Вход", "Формат / допустимые значения", "Назначение"],
        [
            ["GET /entries", "type, from_date, to_date, limit от 1 до 200, offset ≥ 0", "Фильтры и загрузка страниц"],
            ["GET /reports/summary и GET /reports/health", "from и to в формате YYYY-MM-DD. От 1 до 3661 дней", "Границы периода"],
            ["NEROOPS_DATA_DIR", "Путь, по умолчанию ./data", "Каталог БД и вложений"],
            ["NEROOPS_TIMEZONE", "IANA timezone, по умолчанию Europe/Moscow", "Календарные границы и локальная агрегация"],
            ["NEROOPS_CORS_\nORIGINS", "Список origin через запятую, по умолчанию http://localhost:5173", "Разрешённые источники в режиме разработки"],
            ["NEROOPS_APP_NAME", "Строка, по умолчанию NeroOps", "Имя программы"],
            ["NEROOPS_REQUIRE_\nIF_MATCH", "По умолчанию false. После обновления клиентов — true", "Обязательная проверка версий для правок и удалений"],
            ["If-Match", 'Версия в двойных кавычках, например "3"', "Контроль версии при изменении данных"],
        ],
        [2550, 3900, CONTENT_WIDTH_DXA - 6450],
        font_size=10.2,
    )

    add_heading(doc, "7 Выходные данные", 1)
    add_heading(doc, "7.1 Экранные формы", 2)
    add_table(
        doc,
        ["Экран", "Выходная информация"],
        [
            ["Сегодня", "Состояние связи, очередь, события дня и быстрый ввод. В Android показано время последнего кормления, прогулки и приёма лекарства"],
            ["История", "Хронология событий, карточки, вложения и статус отправки. В Android доступны поиск, выбор типа и интервала дат"],
            ["Отчёты", "Активность по дням, распределение по типам, средние оценки и вес. При доступном сервере также отображаются дни без записанных симптомов, частота эпизодов, изменения к предыдущему периоду и симптомы после кормлений"],
            ["Профиль Android и настройки PWA", "Сведения о питомце, состояние синхронизации и экспорт. В Android также доступны вход, смена профиля, выход и разбор конфликтов"],
        ],
        [2300, CONTENT_WIDTH_DXA - 2300],
    )

    add_heading(doc, "7.2 Выходные данные HTTP API", 2)
    add_body(
        doc,
        "Сервер передаёт профиль, записи, метаданные файлов, сводки и сравнение периодов в JSON. В bootstrap входят часовой пояс, ревизия и признаки safe_retries и require_if_match. Для записи и профиля используется поле version. Страницы истории содержат revision, а список UUID сопровождается заголовком X-Diary-Revision.",
    )
    add_body(
        doc,
        "Успешное удаление возвращает 204. Ошибки ввода дают 400 или 422, превышение лимита прокси — 413, отказ в доступе — 401 или 403. Отсутствующему объекту соответствует 404, конфликту UUID — 409, повтору после удаления — 410. Проверка версии возвращает 412 или 428. При ограничении частоты запросов сервер отвечает 429.",
    )

    add_heading(doc, "7.3 Пользовательский экспорт", 2)
    add_table(
        doc,
        ["Элемент архива", "Содержание"],
        [
            ["pet.json", "Профиль животного"],
            ["entries.json", "Все записи с payload и метаданными вложений"],
            ["entries.csv", "Строки id, type, occurred_at, note и JSON-представление payload"],
            ["attachments/<entry-id>/", "Фотографии и PDF. Для повторяющихся имён создаётся дополнительный подкаталог с уникальным идентификатором"],
        ],
        [3700, CONTENT_WIDTH_DXA - 3700],
    )
    add_body(doc, "Сервер возвращает application/zip с именем neroops-export-YYYY-MM-DD.zip. Android предлагает имя NeroOps-YYYY-MM-DD.zip. Владелец выбирает папку. Архив содержит открытые данные.")

    add_heading(doc, "7.4 Постоянные и служебные выходные данные", 2)
    add_table(
        doc,
        ["Результат", "Расположение / формат", "Назначение"],
        [
            ["Основная база", "data/neroops.sqlite3", "Профиль, записи, метаданные вложений, версии и журнал повторов"],
            ["Вложения", "data/attachments/<uuid>.<ext>", "Фотографии и PDF"],
            ["Резервная копия", "backups/neroops-backup-<UTC>.zip", "SQLite, attachments и manifest.json для восстановления"],
            ["Журналы службы", "logs/server.log, server-error.log, backup.log, backup-error.log", "Диагностика launchd-запуска и backup"],
            ["Кэш браузера", "IndexedDB neroops", "Хранилища entries, queue и meta"],
            ["Кэш PWA", "Cache Storage, neroops-shell-v3", "Оболочка и статические ресурсы PWA"],
            ["Клиент Android", "Room, файл neroops.db и закрытый каталог pending", "Локальная история, очередь, отчёты и ожидающие отправки файлы"],
        ],
        [2300, 3500, CONTENT_WIDTH_DXA - 5800],
        font_size=10.2,
    )

    add_heading(doc, "Перечень ссылочных документов", 1, page_break_before=True)
    references = [
        "ГОСТ 19.402-78. Единая система программной документации. Описание программы.",
        "ГОСТ 19.105-78. Единая система программной документации. Общие требования к программным документам.",
        "ГОСТ 19.106-78. Единая система программной документации. Требования к программным документам, выполненным печатным способом.",
        "README.md репозитория NeroOps — назначение, запуск, доступ, данные, резервное копирование и структура.",
        "pyproject.toml — версия Python, серверные зависимости и параметры пакета.",
        "CONTRACTS.md — контракты аналитики здоровья HA-001–HA-005 и правила интеграции.",
        "backend/neroops/api.py, models.py, schemas.py, main.py, config.py, database.py — реализованное серверное поведение.",
        "Модули reports.py, health_analytics.py, sync.py и storage.py в backend/neroops/services — отчёты, сверка версий и хранение файлов.",
        "frontend/src/App.tsx, api.ts, db.ts, entryConfig.ts, utils.ts — пользовательские сценарии, синхронизация и входные формы.",
        "scripts/backup.py и scripts/install_launch_agents.py — резервное копирование и службы macOS.",
        "docs/ANDROID.md и android/app — установка, сборка, тесты, экраны и схема Room.",
        "deploy/README.md и compose.vps.yaml — конфигурация VPS, HTTPS и постоянные каталоги.",
    ]
    reference_num_id = new_numbering_instance(doc, decimal_num_id)
    for ref in references:
        paragraph = add_numbered(doc, ref, reference_num_id)
        paragraph.paragraph_format.line_spacing = 1.15
        paragraph.paragraph_format.space_after = Pt(0)

    add_heading(doc, "Приложение А. Состав HTTP API", 1, page_break_before=True)
    add_body(doc, "Приложение справочное.")
    add_table(
        doc,
        ["Метод", "Маршрут", "Назначение"],
        [
            ["GET", "/api/v1/health", "Проверка доступности и серверное время UTC"],
            ["GET", "/api/v1/bootstrap", "Профиль, типы, 100 последних записей, время и зона, ревизия, возможности сервера"],
            ["PATCH", "/api/v1/pet", "Изменение профиля"],
            ["POST", "/api/v1/entries", "Идемпотентное создание записи по клиентскому UUID"],
            ["GET", "/api/v1/entries", "Страница записей с общей ревизией снимка"],
            ["GET", "/api/v1/entries/ids", "Все UUID записей и ревизия в заголовке"],
            ["GET", "/api/v1/entries/{entry_id}", "Чтение записи"],
            ["PATCH", "/api/v1/entries/{entry_id}", "Изменение времени, заметки и payload"],
            ["DELETE", "/api/v1/entries/{entry_id}", "Удаление записи и её файлов"],
            ["POST", "/api/v1/entries/{entry_id}/attachments", "Загрузка вложения"],
            ["GET", "/api/v1/attachments/{attachment_id}", "Скачивание вложения"],
            ["DELETE", "/api/v1/attachments/{attachment_id}", "Удаление вложения"],
            ["GET", "/api/v1/dashboard/today", "Сводка текущего локального дня"],
            ["GET", "/api/v1/reports/summary", "Агрегированный отчёт за период"],
            ["GET", "/api/v1/reports/health", "Метрики здоровья, сравнение с предыдущим периодом и ассоциации кормлений с симптомами"],
            ["GET", "/api/v1/export", "ZIP-экспорт всех пользовательских данных"],
        ],
        [1250, 4100, CONTENT_WIDTH_DXA - 5350],
        font_size=10.2,
    )

    add_heading(doc, "Приложение Б. Логическая модель данных", 1, page_break_before=True)
    add_body(doc, "Приложение справочное.")
    add_table(
        doc,
        ["Сущность", "Ключевые поля", "Связи и правила"],
        [
            ["Pet", "id, name, species, breed, birth_date, created_at, version, revision", "Один профиль на дневник. Отдельно хранятся версия профиля и ревизия дневника"],
            ["Entry", "id, pet_id, type, occurred_at, note, payload, created_at, updated_at, version", "Ссылка на Pet. Версия изменяется при правке события и его файлов"],
            ["Attachment", "id, entry_id, filename, stored_name, mime_type, size_bytes, sha256, created_at", "Ссылка на Entry. Метаданные отделены от файла с уникальным именем"],
            ["Creation", "pet_id, kind, object_id, fingerprint, deleted", "Составной ключ отличает запись от файла. При удалении остаётся отметка без исходного отпечатка"],
        ],
        [2100, 3900, CONTENT_WIDTH_DXA - 6000],
        font_size=10.5,
    )
    add_body(
        doc,
        "Состав JSON в Entry.payload зависит от типа события. На Android отдельные таблицы Room хранят профили, подтверждённые и локальные записи, файлы, операции отправки, промежуточные страницы и отчёты. У операции есть собственный UUID, ссылка на предшествующую операцию и срок следующей попытки.",
    )

    add_heading(doc, "Приложение В. Состояние реализации", 1, page_break_before=True)
    add_body(doc, "Приложение справочное.")
    add_body(
        doc,
        "Выпуск Android 1.0.0 проверен на эмуляторах Android 8.0 (API 26) и Android 17 (API 37). На каждом выполнено 22 проверки. Отдельно пройдены 17 модульных тестов Android, 132 теста Python, 10 тестов веб-клиента и 8 сценариев в браузере.",
    )
    add_body(
        doc,
        "Android и браузер обменялись всеми девятью типами записей через тестовый сервер FastAPI и Nginx с HTTPS. При попытке сохранить устаревшую версию оба клиента сохранили ввод. При одновременной отправке шести запросов с одним UUID сохранился один файл. Ожидание освобождения базы не блокировало проверку доступности сервера.",
    )
    add_body(
        doc,
        "При обновлении подписанного APK без связи с сервером сохранены заметка, PDF, идентификаторы очереди и зашифрованный пароль. После подключения запись и файл переданы один раз. Проверены переходы со схем Room 1 и 2 на схему 3 и установка аварийной сборки с тем же ключом. Три сборки итогового APK на одной машине совпали побайтно.",
    )
    add_body(
        doc,
        "Испытания проводились на отдельном дневнике. Для эксплуатации требуется проверить телефон владельца, доступ по мобильной сети и Wi-Fi, обновить целевой сервер и подтвердить строгую проверку версий. Неподтверждённые изменения каждого устройства следует передать до очистки данных или удаления приложения.",
    )
    add_note(
        doc,
        "Правило актуализации",
        "При изменении API, схемы данных, порядка установки или способа резервирования одновременно обновляют описание программы и инструкции по эксплуатации.",
    )

    add_toc(doc, contents_end)

    # Keep final section geometry consistent.
    for section_index, section in enumerate(doc.sections):
        configure_section(section, title_page=(section_index == 0))
        set_header_footer(section)

    output.parent.mkdir(parents=True, exist_ok=True)
    doc.save(output)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    build_document(args.output.resolve())


if __name__ == "__main__":
    main()
