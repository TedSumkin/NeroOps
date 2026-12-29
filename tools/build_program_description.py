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


DOCUMENT_TITLE = "NeroOps. Описание программы"
DOCUMENT_VERSION = "0.1.0"
SOURCE_COMMIT = "54d45da"
SOURCE_BRANCH = "main"
BUILD_DATE = date(2026, 12, 29)
# Cached TOC page numbers for this rendering. Word recalculates the TOC on open.
TOC_PAGES = (
    4, 4, 4, 5, 5,  # General information
    5, 5, 6, 7,  # Purpose
    7, 7, 8, 9, 9, 10, 11, 12, 13, 13,  # Logical structure
    14, 14, 14, 15,  # Equipment
    15, 15, 15, 16, 16,  # Startup
    17, 17, 17, 17, 18, 18,  # Input
    18, 18, 19, 19, 20,  # Output
    20, 21, 22, 23,  # References and appendices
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
        border.set(qn("w:color"), "808080")

    grid = tbl.tblGrid
    for child in list(grid):
        grid.remove(child)
    for width in widths_dxa:
        grid_col = OxmlElement("w:gridCol")
        grid_col.set(qn("w:w"), str(width))
        grid.append(grid_col)

    for row in table.rows:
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

    make_abstract(next_abs, "bullet", "•", 720, 360)
    make_abstract(next_abs + 1, "decimal", "%1.", 720, 360)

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
    paragraph.paragraph_format.first_line_indent = Pt(0)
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
    paragraph.paragraph_format.first_line_indent = Pt(0)
    paragraph.paragraph_format.space_after = Pt(0)
    paragraph.paragraph_format.line_spacing = 1.0
    paragraph.alignment = WD_ALIGN_PARAGRAPH.LEFT
    run = paragraph.add_run("NeroOps — описание программы")
    set_run_font(run, size=9, color=GRAY)
    paragraph.add_run("\t")
    right = paragraph.add_run("версия 0.1.0")
    set_run_font(right, size=9, color=GRAY)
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
    font = ImageFont.truetype(str(font_path), 28)
    bold = ImageFont.truetype(str(bold_path), 32)
    small = ImageFont.truetype(str(font_path), 24)

    boxes = [
        (55, 155, 410, 565, "Клиентское PWA", "React 19\nIndexedDB\nофлайн-очередь\nService Worker"),
        (540, 205, 870, 515, "Транспорт", "HTTP на localhost\nили HTTPS через\nTailscale Serve"),
        (1000, 125, 1370, 595, "Сервер NeroOps", "FastAPI\nPydantic\nSQLAlchemy\nотчёты и\nфайловые операции"),
        (1500, 125, 1845, 595, "Хранилища", "SQLite (WAL)\nattachments/\nbackups/\nZIP-экспорт"),
    ]
    for x0, y0, x1, y1, title, body in boxes:
        draw.rounded_rectangle((x0, y0, x1, y1), radius=18, outline=f"#{BLACK}", width=4, fill=f"#{VERY_LIGHT_GRAY}")
        draw.line((x0, y0 + 85, x1, y0 + 85), fill=f"#{BLACK}", width=3)
        draw_wrapped_text(draw, (x0 + 5, y0 + 6, x1 - 5, y0 + 80), title, bold, f"#{BLACK}")
        body_lines = body.split("\n")
        line_height = 44
        total = len(body_lines) * line_height
        y = y0 + 100 + (y1 - (y0 + 100) - total) / 2
        for line in body_lines:
            bbox = draw.textbbox((0, 0), line, font=font)
            x = x0 + (x1 - x0 - (bbox[2] - bbox[0])) / 2
            draw.text((x, y), line, font=font, fill=f"#{BLACK}")
            y += line_height

    arrow_pairs = [((410, 360), (540, 360)), ((870, 360), (1000, 360)), ((1370, 360), (1500, 360))]
    for start, end in arrow_pairs:
        draw.line((*start, *end), fill=f"#{BLACK}", width=5)
        ex, ey = end
        draw.polygon([(ex, ey), (ex - 24, ey - 14), (ex - 24, ey + 14)], fill=f"#{BLACK}")
    draw.text((514, 92), "запросы и синхронизация", font=small, fill=f"#{GRAY}")
    draw.text((1016, 635), "чтение / запись", font=small, fill=f"#{GRAY}")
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
    r = p.add_run("Версия 0.1.0")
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
        f"NeroOps версии {DOCUMENT_VERSION} — приватное устанавливаемое веб-приложение для ведения дневника здоровья и повседневной жизни домашнего животного. Основание описания — ветка «{SOURCE_BRANCH}» репозитория NeroOps, коммит {SOURCE_COMMIT} от {BUILD_DATE:%d.%m.%Y}.",
    )
    add_body(
        doc,
        "В документе приведены назначение программы, ограничения применения, логическая структура, алгоритмы основных операций, состав программных компонентов, используемые технические средства, способы запуска и загрузки, а также характеристики входных и выходных данных. Структура обязательных разделов соответствует ГОСТ 19.402-78. Информационная часть включает аннотацию и содержание.",
    )
    add_body(
        doc,
        "Описание охватывает ведение записей и вложений, просмотр истории, офлайн-очередь, экспорт и резервное копирование. Экран «Отчёты» показывает общую сводку, метрики здоровья за выбранные даты, сравнение с предыдущим периодом и частоту появления записей о симптомах после кормлений.",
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
    props.comments = f"Основание: ветка {SOURCE_BRANCH}, коммит {SOURCE_COMMIT}"

    add_title_page(doc)
    contents_end = add_front_matter(doc)

    add_heading(doc, "1 Общие сведения", 1, page_break_before=True)
    add_heading(doc, "1.1 Обозначение и наименование программы", 2)
    add_body(doc, "Наименование программы: NeroOps.")
    add_body(doc, "Полное наименование: «NeroOps — приватный дневник здоровья и повседневной жизни домашнего животного».")
    add_body(doc, "Версия программы: 0.1.0.")
    add_body(
        doc,
        "Условное обозначение настоящего документа: NEROOPS-OP-0.1.0. Формальное обозначение программного документа по системе обозначений организации-разработчика в репозитории не задано и перед официальным выпуском должно быть присвоено владельцем документа.",
    )
    add_body(
        doc,
        f"Исходный код для описания взят из ветки «{SOURCE_BRANCH}» репозитория NeroOps, коммит {SOURCE_COMMIT} от {BUILD_DATE:%d.%m.%Y}.",
    )

    add_heading(doc, "1.2 Программное обеспечение, необходимое для функционирования", 2)
    add_table(
        doc,
        ["Уровень", "Необходимое программное обеспечение", "Назначение"],
        [
            ["Сервер", "Python 3.12 или новее; пакет NeroOps и зависимости из pyproject.toml", "Запуск FastAPI, работа с БД, миграциями, отчётами и файлами"],
            ["Сервер", "FastAPI, Uvicorn, Pydantic Settings, SQLAlchemy, Alembic, python-multipart, tzdata", "HTTP API, валидация, хранение, миграции и обработка часовых поясов"],
            ["Аналитический модуль", "NumPy", "Расчёт описательных статистик в count_state_statistics; отчёт о здоровье рассчитывается средствами стандартной библиотеки Python"],
            ["Клиент", "Современный браузер с JavaScript, IndexedDB, Service Worker, Fetch API, Web Crypto и Canvas API", "Работа PWA, локальный кэш, офлайн-очередь и подготовка изображений"],
            ["Сборка", "Node.js 24 или новее и npm; TypeScript 5.9, Vite 8", "Сборка клиентской части React"],
            ["Контейнер", "Docker и Docker Compose — при контейнерном способе запуска", "Сборка и изолированный запуск приложения"],
            ["Удалённый доступ", "Tailscale и Tailscale Serve — при доступе с iPhone вне локального браузера", "Публикация localhost по HTTPS внутри приватной сети"],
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
            ["TypeScript / TSX", "Клиентское приложение React, формы, локальные отчёты, синхронизация и IndexedDB"],
            ["JavaScript", "Service Worker для кэширования оболочки PWA"],
            ["HTML и CSS", "Разметка и визуальное оформление клиентского приложения"],
            ["SQL / SQLite", "Постоянное хранение профиля, записей и метаданных вложений"],
            ["YAML, TOML, JSON, Web App Manifest, XML plist", "Конфигурация сборки, контейнера, пакета, PWA и служб macOS"],
        ],
        [2300, CONTENT_WIDTH_DXA - 2300],
    )

    add_heading(doc, "1.4 Состав поставки и размещение данных", 2)
    add_body(
        doc,
        "Исходная поставка включает серверный пакет backend/neroops, клиент frontend, миграции migrations, эксплуатационные скрипты scripts, Dockerfile, compose.yaml и документацию репозитория. Собранный клиент размещается в frontend/dist и обслуживается сервером FastAPI как статическое одностраничное приложение.",
    )
    add_body(
        doc,
        "Пользовательские данные по умолчанию размещаются в каталоге data: база data/neroops.sqlite3 и файлы data/attachments. Каталоги данных и вложений создаются автоматически при запуске. Место размещения данных может быть изменено переменной окружения NEROOPS_DATA_DIR.",
    )

    add_heading(doc, "2 Функциональное назначение", 1)
    add_heading(doc, "2.1 Назначение программы", 2)
    add_body(
        doc,
        "NeroOps предназначен для личного систематического ведения хронологии ухода, здоровья и повседневной активности домашнего животного. Программа обеспечивает ввод структурированных наблюдений с телефона или компьютера, локальное хранение на ноутбуке владельца, просмотр истории, формирование сводок и выгрузку данных.",
    )
    add_body(
        doc,
        "Основной сценарий использования — установленное на iPhone PWA, взаимодействующее с сервером на личном компьютере. При временном отсутствии связи новые записи сохраняются на устройстве и передаются серверу после восстановления соединения.",
    )

    add_heading(doc, "2.2 Классы решаемых задач", 2)
    tasks = [
        "ведение профиля животного: имя, вид, порода и дата рождения;",
        "регистрация кормлений, прогулок, симптомов, самочувствия, тренировок, лекарств, веса, визитов к ветеринару и произвольных заметок;",
        "присоединение к записи фотографий и документов PDF;",
        "просмотр хронологии, фильтрация по типу, изменение и удаление записей;",
        "отображение сводки текущего дня: количество событий, минуты прогулок, симптомы и последний вес;",
        "формирование агрегированного отчёта за заданный период по активности, типам записей, симптомам, средним оценкам и весу;",
        "расчёт метрик здоровья, сравнение с непосредственно предшествующим периодом и поиск временных ассоциаций между кормлениями и симптомами;",
        "локальное кэширование истории и постановка новых записей в офлайн-очередь;",
        "экспорт пользовательских данных в ZIP с JSON, CSV и вложениями;",
        "создание согласованной резервной копии SQLite и каталога вложений;",
        "локальный или приватный сетевой доступ без обязательного размещения данных во внешнем облаке.",
    ]
    for item in tasks:
        add_bullet(doc, item, bullet_num_id)

    add_heading(doc, "2.3 Функциональные ограничения", 2)
    limitations = [
        "программа ориентирована на одного основного питомца; API выбирает первую созданную запись Pet как профиль по умолчанию;",
        "в приложении отсутствует собственная система учётных записей и разграничения прав; приватность обеспечивается локальным связыванием сервера с 127.0.0.1 и, при необходимости, приватной сетью Tailscale;",
        "для редактирования и удаления уже синхронизированных записей, изменения профиля, серверных отчётов и экспорта требуется доступ к серверу; создание новой записи возможно офлайн;",
        "на одну запись допускается не более пяти вложений; размер одного вложения — не более 12 МиБ; разрешены JPEG, PNG, WebP, HEIC и PDF;",
        "проверка типа вложения основана на MIME-типе запроса; анализ фактической сигнатуры файла не реализован;",
        "разность дат to − from для серверных отчётов не превышает 3660 дней; обе даты входят в период;",
        "без связи с сервером экран «Отчёты» показывает общую сводку по сохранённым записям; метрики здоровья, сравнение и ассоциации рассчитываются на сервере;",
        "объём базы данных и архивов не ограничивается программой и зависит от числа записей и вложений;",
        "программа не является медицинским изделием и не должна использоваться как единственный источник для клинических решений.",
    ]
    for item in limitations:
        add_bullet(doc, item, bullet_num_id)

    add_heading(doc, "3 Описание логической структуры", 1)
    add_heading(doc, "3.1 Общая архитектура", 2)
    add_body(
        doc,
        "NeroOps построен как клиент-серверное веб-приложение. Клиентская часть представляет собой React PWA. Серверная часть реализована на FastAPI и предоставляет JSON API с префиксом /api/v1, обслуживает собранные статические файлы и выполняет операции с SQLite и файловой системой.",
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
            "Клиентское PWA через HTTP или HTTPS взаимодействует с сервером NeroOps, который читает и записывает SQLite, вложения, резервные копии и ZIP-экспорт.",
        )
        picture._inline.docPr.set("title", "Логическая схема NeroOps")
    doc.add_paragraph("Рисунок 1 — Логическая схема NeroOps", style="Caption")
    add_body(
        doc,
        "Клиент и сервер связаны HTTP-запросами. При работе через Tailscale Serve тот же локальный HTTP-сервис публикуется в приватной сети по HTTPS. Tailscale не является программной зависимостью серверного кода и используется как внешний транспортный слой.",
    )

    add_heading(doc, "3.2 Структура программы и функции составных частей", 2)
    add_table(
        doc,
        ["Компонент", "Файл / каталог", "Основная функция"],
        [
            ["Точка входа сервера", "backend/neroops/main.py", "Создание FastAPI, запуск миграций, создание профиля по умолчанию, подключение API и обслуживание PWA"],
            ["HTTP API", "backend/neroops/api.py", "CRUD профиля и записей, вложения, отчёты, экспорт, фильтрация по датам"],
            ["Настройки", "backend/neroops/config.py", "Чтение переменных окружения, пути данных, часовой пояс, CORS"],
            ["Доступ к БД", "backend/neroops/database.py", "SQLAlchemy engine и sessions; включение foreign_keys и WAL"],
            ["Модели", "backend/neroops/models.py", "Pet, Entry, Attachment, EntryType и хранение времени в UTC"],
            ["Схемы", "backend/neroops/schemas.py", "Pydantic-валидация входных payload и модели ответов"],
            ["Общая сводка", "backend/neroops/services/reports.py", "Агрегирование выбранных записей в SummaryResponse"],
            ["Аналитика здоровья", "backend/neroops/services/health_analytics.py", "Метрики периода, сравнение долей и частот, ассоциации кормлений и симптомов"],
            ["Файловое хранение", "backend/neroops/services/storage.py", "Проверка MIME/размера, потоковая запись, SHA-256 и очистка частичного файла"],
            ["Миграции", "migrations/", "Создание и развитие схемы SQLite через Alembic"],
            ["Корневой UI", "frontend/src/App.tsx", "Экраны, формы, локальные сводки и координация синхронизации"],
            ["HTTP-клиент", "frontend/src/api.ts", "Запросы к API, постраничная загрузка, загрузка вложений и синхронизация очереди"],
            ["Локальное хранилище", "frontend/src/db.ts", "IndexedDB: кэш записей, очередь и метаданные"],
            ["Конфигурация форм", "frontend/src/entryConfig.ts", "Поля, типы, подписи и порядок девяти видов записи"],
            ["Service Worker", "frontend/public/sw.js", "Кэширование оболочки PWA; API-запросы не перехватываются"],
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
        "Браузер загружает PWA; в production регистрируется Service Worker.",
        "Клиент сначала читает кэш IndexedDB, затем проверяет сервер, синхронизирует очередь и обновляет полный локальный кэш.",
    ]
    startup_num_id = new_numbering_instance(doc, decimal_num_id)
    for step in startup_steps:
        add_numbered(doc, step, startup_num_id)

    add_heading(doc, "3.4 Алгоритм создания и синхронизации записи", 2)
    sync_steps = [
        "Пользователь выбирает тип записи и заполняет поля. Клиент формирует UUID записи, UUID вложений и временную метку ISO 8601.",
        "Изображения, кроме HEIC, по возможности уменьшаются до максимальной стороны 1600 пикселей и преобразуются в JPEG с качеством 0,82. При ошибке используется исходный файл.",
        "Запись и подготовленные файлы сохраняются одной транзакцией IndexedDB в stores queue и entries со статусом pending.",
        "Если сеть доступна, клиент последовательно обрабатывает очередь и переводит текущий элемент в syncing.",
        "POST /api/v1/entries передаёт запись серверу. Pydantic запрещает неизвестные поля и проверяет ограничения payload. Повторный POST с тем же id возвращает существующую запись и не создаёт дубль.",
        "Каждое вложение загружается отдельно с заголовком X-Attachment-ID. Повторная загрузка с тем же идентификатором идемпотентна для той же записи.",
        "После успешной передачи элемент удаляется из queue, а серверная версия сохраняется в entries со статусом synced.",
        "При ошибке элемент остаётся в очереди со статусом failed и текстом ошибки; следующую синхронизацию можно инициировать после восстановления связи.",
    ]
    sync_num_id = new_numbering_instance(doc, decimal_num_id)
    for step in sync_steps:
        add_numbered(doc, step, sync_num_id)

    add_heading(doc, "3.5 Алгоритмы просмотра, изменения и удаления", 2)
    add_body(
        doc,
        "История читается из IndexedDB и сортируется по occurred_at в обратном порядке. Клиент группирует записи по локальным календарным датам и может фильтровать их по типу. При подключении сервер выдаёт записи страницами по 200 элементов до достижения total, после чего кэш заменяется актуальными серверными объектами.",
    )
    add_body(
        doc,
        "Изменение синхронизированной записи выполняется PATCH-запросом. Тип записи остаётся неизменным, а payload повторно валидируется по схеме этого типа. Изменение требует сети. Удаление несинхронизированной записи удаляет её из очереди и локального кэша. Удаление синхронизированной записи выполняется на сервере; каскадно удаляются метаданные вложений, затем соответствующие файлы удаляются из каталога attachments.",
    )

    add_heading(doc, "3.6 Алгоритмы формирования отчётов", 2)
    report_steps = [
        "Пользователь выбирает даты from и to. PWA запрашивает общую сводку через /api/v1/reports/summary. При отсутствии связи или ошибке запроса PWA строит сводку по сохранённым записям.",
        "Сервер преобразует начало каждой локальной даты в UTC согласно NEROOPS_TIMEZONE и выбирает записи полуинтервала [from 00:00; to+1 день 00:00).",
        "Сервис reports.py подсчитывает общее число записей и количества по типам.",
        "Для symptom суммируется payload.count по payload.category. Для числовых оценок собираются значения appetite, energy, mood, sleep, pain, quality и engagement; средние округляются до двух знаков.",
        "Для weight формируется упорядоченный временной ряд, а для всех записей — число событий по локальным дням.",
        "SummaryResponse возвращается клиенту и отображается как суммарное число, столбчатая активность, список типов, полосы средних оценок и последние измерения веса.",
    ]
    report_num_id = new_numbering_instance(doc, decimal_num_id)
    for step in report_steps:
        add_numbered(doc, step, report_num_id)

    add_body(doc, "Для отчёта о здоровье PWA запрашивает /api/v1/reports/health с теми же датами. Сервер выполняет следующие действия.")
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
        "При загрузке вложения сервер проверяет заявленный MIME-тип и размер. Файл читается чанками по 1 МиБ, одновременно вычисляется SHA-256. На диске используется уникальное имя UUID с исходным расширением; пользовательское имя очищается от путей и небезопасных символов. При любой ошибке частично созданный файл удаляется.",
    )
    add_body(
        doc,
        "Пользовательский экспорт формируется в памяти как ZIP. В него включаются pet.json, entries.json, entries.csv и существующие вложения в каталогах attachments/<entry-id>/. Экспорт является переносимым представлением данных, но не заменяет аварийную копию базы.",
    )
    add_body(
        doc,
        "Резервное копирование scripts/backup.py использует штатный SQLite backup API для получения согласованной копии работающей базы во временном каталоге. Затем в ZIP помещаются neroops.sqlite3, каталог attachments и manifest.json с моментом создания и версией формата. При launchd резервная копия запускается ежедневно в 03:15.",
    )

    add_heading(doc, "3.8 Используемые методы", 2)
    methods = [
        "строгая валидация payload через отдельную Pydantic-модель для каждого EntryType;",
        "генерация UUID на клиенте для устойчивой идемпотентности офлайн-синхронизации;",
        "нормализация времени к UTC в БД и перевод в заданный часовой пояс при календарной агрегации;",
        "реляционная целостность SQLite с внешними ключами и каскадным удалением;",
        "режим SQLite WAL для устойчивой работы чтения и записи;",
        "локальный кэш и очередь IndexedDB для offline-first поведения;",
        "network-first кэширование статической оболочки Service Worker без кэширования API;",
        "потоковая запись вложений с ограничением размера и контрольной суммой SHA-256;",
        "разделение HTTP, доменной аналитики и хранения на независимые модули;",
        "миграции Alembic для воспроизводимого создания схемы.",
    ]
    for item in methods:
        add_bullet(doc, item, bullet_num_id)

    add_heading(doc, "3.9 Связи с другими программами", 2)
    add_table(
        doc,
        ["Внешняя программа / подсистема", "Способ связи", "Передаваемые данные"],
        [
            ["Браузер / установленное PWA", "HTTP(S), Fetch API", "JSON, multipart/form-data, изображения, PDF, ZIP"],
            ["SQLite", "SQLAlchemy и sqlite3", "Профиль, записи, метаданные вложений, служебные временные поля"],
            ["Файловая система", "Операции Python pathlib и потоковая запись", "Вложения, архивы, журналы"],
            ["Alembic", "Вызов command.upgrade при старте", "Версии и DDL схемы БД"],
            ["Tailscale Serve", "Внешний HTTPS reverse proxy", "Трафик к локальному порту 8000"],
            ["launchd", "Пользовательские plist-службы macOS", "Параметры запуска сервера и расписание backup"],
            ["Docker", "Образ и bind mount ./data:/data", "Серверный процесс и постоянные данные"],
        ],
        [2500, 2800, CONTENT_WIDTH_DXA - 5300],
        font_size=10.2,
    )

    add_heading(doc, "4 Используемые технические средства", 1)
    add_heading(doc, "4.1 Серверное техническое средство", 2)
    add_body(
        doc,
        "Серверная часть рассчитана на персональный компьютер или ноутбук, способный выполнять Python 3.12 и хранить каталог данных на локальном диске. Основной описанный в репозитории вариант — компьютер macOS; альтернативно применяется Docker-совместимый хост. Архитектура процессора исходным кодом не ограничена и определяется совместимостью Python, Node.js или контейнерного runtime.",
    )
    add_body(
        doc,
        "Дисковое пространство должно включать программу, Python- и Node-зависимости, базу SQLite, вложения и резервные копии. Наибольшую переменную часть составляют пользовательские файлы. Для надёжного резервного копирования свободное место должно быть не меньше текущего объёма data с дополнительным запасом на несколько ZIP-архивов.",
    )

    add_heading(doc, "4.2 Клиентские технические средства", 2)
    add_body(
        doc,
        "Основное клиентское устройство — iPhone с Safari, поддерживающий установку веб-приложения на домашний экран. Допускается работа с настольного или мобильного устройства с современным браузером, если доступны IndexedDB, Service Worker, Fetch API, crypto.randomUUID, Canvas и createImageBitmap.",
    )
    add_body(
        doc,
        "Для прикрепления материалов используется файловое хранилище или камера клиентского устройства. Для отображения изображений и открытия PDF браузер должен поддерживать соответствующие MIME-типы.",
    )

    add_heading(doc, "4.3 Сетевые средства", 2)
    add_body(
        doc,
        "При работе на том же компьютере достаточно интерфейса loopback и адреса 127.0.0.1:8000. Для iPhone требуется локальная Wi-Fi-сеть либо Tailscale на сервере и клиенте. Рекомендуемый репозиторием вариант — Tailscale Serve, публикующий локальный порт 8000 по HTTPS внутри личной приватной сети без открытия портов маршрутизатора.",
    )
    add_body(
        doc,
        "Серверный компьютер должен быть включён для синхронизации. При его выключении или сне ранее загруженная оболочка и локальные записи могут оставаться доступными на клиенте, а новые записи сохраняются в офлайн-очереди до следующего подключения.",
    )

    add_heading(doc, "5 Вызов и загрузка", 1)
    add_heading(doc, "5.1 Подготовка к запуску", 2)
    add_body(doc, "Для локальной установки из исходного кода выполняют команды:")
    commands = add_table(
        doc,
        ["Команда", "Результат"],
        [
            ["make install", "Создание .venv, установка Python-пакета с dev-зависимостями и npm-пакетов"],
            ["make dev", "Одновременный запуск Uvicorn с reload на 127.0.0.1:8000 и Vite на 127.0.0.1:5173"],
            ["make run", "Сборка frontend и запуск одного Uvicorn-процесса на 127.0.0.1:8000"],
            ["make install-service", "Сборка frontend и установка служб launchd сервера и ежедневного backup"],
            ["docker-compose up --build", "Сборка контейнера, запуск порта 127.0.0.1:8000 и подключение ./data:/data"],
        ],
        [2900, CONTENT_WIDTH_DXA - 2900],
        font_size=10.5,
    )
    add_note(doc, "Примечание", "Команды Makefile и .command-скрипты используют POSIX-пути. Для неподдерживаемой напрямую ОС рекомендуется контейнерный запуск или эквивалентный ручной вызов Python и npm.")

    add_heading(doc, "5.2 Способы вызова", 2)
    modes = [
        "разработка: make dev, клиент http://127.0.0.1:5173, API http://127.0.0.1:8000/docs;",
        "собранное приложение: make run, единый адрес http://127.0.0.1:8000;",
        "macOS: двойной щелчок по start-neroops.command; остановка — stop-neroops.command;",
        "фоновая служба macOS: launchd с RunAtLoad и KeepAlive;",
        "Docker: compose.yaml или docker run с томом данных;",
        "iPhone: HTTPS-адрес, показанный командой tailscale serve status, после настройки tailscale serve --bg 8000.",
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
        "В Docker код размещается в /app, данные — в /data. В локальном варианте данные по умолчанию располагаются относительно рабочей директории в ./data. Фактический путь базы вычисляется как <NEROOPS_DATA_DIR>/neroops.sqlite3.",
    )

    add_heading(doc, "5.4 Использование оперативной памяти и объём программы", 2)
    add_body(
        doc,
        "Фиксированное распределение оперативной памяти в программе отсутствует. Память выделяется динамически процессами Uvicorn/Python и браузера и зависит от числа загруженных записей, размера формируемого ZIP, количества открытых изображений и кэша IndexedDB. Экспорт строится в объекте BytesIO, поэтому для крупного набора данных требуется оперативная память с запасом относительно итогового ZIP.",
    )
    add_body(
        doc,
        "Объём установленной программы складывается из серверного кода, сборки frontend/dist и зависимостей выбранного способа запуска. Пользовательские данные и резервные копии занимают дополнительное место. Их объём зависит от числа записей и размера вложений.",
    )

    add_heading(doc, "6 Входные данные", 1)
    add_heading(doc, "6.1 Общая характеристика", 2)
    add_body(
        doc,
        "Основные входные данные вводятся пользователем через формы PWA и передаются как JSON. Вложения передаются multipart/form-data. Параметры отчётов и фильтров передаются в строке запроса. Настройки сервера поступают из переменных окружения или файла .env.",
    )
    add_body(
        doc,
        "Каждая запись содержит id UUID, pet_id UUID, тип, момент события occurred_at, необязательную заметку длиной до 4000 символов и объект payload. Клиент формирует occurred_at в ISO 8601; при хранении время нормализуется к UTC. Поля payload зависят от типа записи.",
    )

    add_heading(doc, "6.2 Входные данные профиля", 2)
    add_table(
        doc,
        ["Поле", "Тип и ограничение", "Обязательность"],
        [
            ["name", "Строка 1–100 символов", "Да"],
            ["species", "Строка 1–50 символов; по умолчанию dog", "Да"],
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
            ["feeding", "food: строка 1–200", "amount > 0; unit: g/kg/ml/portion/piece; appetite 1–5; reaction до 500"],
            ["walk", "duration_minutes: 1–1440", "distance_km ≥ 0; energy 1–5; quality 1–5"],
            ["symptom", "category из справочника; severity 1–5", "count 1–100, по умолчанию 1; body_area до 100; description до 1000"],
            ["wellbeing", "appetite, energy, mood: 1–5", "sleep 1–5; pain 1–5"],
            ["training", "duration_minutes: 1–1440", "commands: до 30 строк; engagement 1–5; result до 500"],
            ["medication", "name 1–200; dose > 0; unit", "unit: mg/ml/tablet/capsule/drop/dose"],
            ["weight", "weight_kg: > 0 и ≤ 200", "Дополнительных полей нет"],
            ["vet_visit", "reason: 1–1000", "diagnosis до 2000; recommendations до 4000; follow_up_date"],
            ["note", "Нет", "title до 200; общий note до 4000"],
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
            ["Идентификатор", "Необязательный заголовок X-Attachment-ID; UUID клиента обеспечивает повторяемую загрузку"],
            ["Имя", "Исходное имя очищается до ASCII-букв, цифр, точки, подчёркивания и дефиса; максимум 200 символов"],
        ],
        [2600, CONTENT_WIDTH_DXA - 2600],
    )

    add_heading(doc, "6.5 Параметры запросов и конфигурации", 2)
    add_table(
        doc,
        ["Вход", "Формат / допустимые значения", "Назначение"],
        [
            ["GET /entries", "type; from_date; to_date; limit 1–200; offset ≥ 0", "Фильтрация и постраничная выдача"],
            ["GET /reports/summary и GET /reports/health", "from и to в YYYY-MM-DD; from ≤ to; разность to − from ≤ 3660 дней", "Даты общей сводки и отчёта о здоровье. Для отчёта о здоровье нужны представимые даты предыдущего периода и верхней границы запроса"],
            ["NEROOPS_DATA_DIR", "Путь, по умолчанию ./data", "Каталог БД и вложений"],
            ["NEROOPS_TIMEZONE", "IANA timezone, по умолчанию Europe/Moscow", "Календарные границы и локальная агрегация"],
            ["NEROOPS_CORS_\nORIGINS", "Список origin через запятую, по умолчанию http://localhost:5173", "Разрешённые источники в режиме разработки"],
            ["NEROOPS_APP_NAME", "Строка, по умолчанию NeroOps", "Наименование приложения в настройках"],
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
            ["Сегодня", "Состояние связи и очереди; быстрые действия; число событий; минуты прогулок; число симптомов; последний вес; последние записи дня"],
            ["История", "Хронология по локальным датам, фильтр по типу, карточки с данными, вложениями и статусом синхронизации"],
            ["Отчёты", "Активность по дням, распределение по типам, средние оценки и вес. При доступном сервере также отображаются дни без записанных симптомов, частота эпизодов, изменения к предыдущему периоду и симптомы после кормлений"],
            ["Настройки", "Профиль животного, статус сохранения, ссылка на экспорт, версия и предупреждение о немедицинском назначении"],
        ],
        [2300, CONTENT_WIDTH_DXA - 2300],
    )

    add_heading(doc, "7.2 Выходные данные HTTP API", 2)
    add_body(
        doc,
        "API возвращает JSON-модели PetRead, EntryRead, EntryPage, BootstrapResponse, SummaryResponse и HealthReportResponse. Последняя содержит comparison с метриками двух периодов и их изменениями, а также food_associations по выбранному периоду. Даты и время передаются в ISO 8601. Вложения возвращаются с очищенным исходным именем и MIME-типом. Операции удаления завершаются HTTP 204 без тела.",
    )
    add_body(
        doc,
        "Структурные ошибки Pydantic-валидации выдаются с кодом HTTP 422. Прикладные ошибки возвращаются с кодами: 400 для неверного диапазона, типа или размера файла; 404 для отсутствующих объектов или файла; 409 при повторном X-Attachment-ID, принадлежащем другой записи. Клиент отображает полученный detail или локализованное сообщение.",
    )

    add_heading(doc, "7.3 Пользовательский экспорт", 2)
    add_table(
        doc,
        ["Элемент архива", "Содержание"],
        [
            ["pet.json", "Профиль животного"],
            ["entries.json", "Все записи с payload и метаданными вложений"],
            ["entries.csv", "Строки id, type, occurred_at, note и JSON-представление payload"],
            ["attachments/<entry-id>/<filename>", "Существующие фотографии и PDF, сгруппированные по записи"],
        ],
        [3700, CONTENT_WIDTH_DXA - 3700],
    )
    add_body(doc, "Имя файла: neroops-export-YYYY-MM-DD.zip. MIME-тип ответа: application/zip.")

    add_heading(doc, "7.4 Постоянные и служебные выходные данные", 2)
    add_table(
        doc,
        ["Результат", "Расположение / формат", "Назначение"],
        [
            ["Основная база", "data/neroops.sqlite3", "Профиль, записи и метаданные вложений"],
            ["Вложения", "data/attachments/<uuid>.<ext>", "Фотографии и PDF"],
            ["Резервная копия", "backups/neroops-backup-<UTC>.zip", "SQLite, attachments и manifest.json для восстановления"],
            ["Журналы службы", "logs/server.log, server-error.log, backup.log, backup-error.log", "Диагностика launchd-запуска и backup"],
            ["Клиентский кэш", "IndexedDB neroops: entries, queue, meta", "Офлайн-история, очередь и метаданные"],
            ["Кэш PWA", "Cache Storage neroops-shell-v1", "Оболочка приложения и загруженные статические ресурсы"],
        ],
        [2300, 3500, CONTENT_WIDTH_DXA - 5800],
        font_size=10.2,
    )

    add_heading(doc, "Перечень ссылочных документов", 1)
    references = [
        "ГОСТ 19.402-78. Единая система программной документации. Описание программы.",
        "ГОСТ 19.105-78. Единая система программной документации. Общие требования к программным документам.",
        "ГОСТ 19.106-78. Единая система программной документации. Требования к программным документам, выполненным печатным способом.",
        "README.md репозитория NeroOps — назначение, запуск, доступ, данные, резервное копирование и структура.",
        "pyproject.toml — версия Python, серверные зависимости и параметры пакета.",
        "CONTRACTS.md — контракты аналитики здоровья HA-001–HA-005 и правила интеграции.",
        "backend/neroops/api.py, models.py, schemas.py, main.py, config.py, database.py — реализованное серверное поведение.",
        "backend/neroops/services/reports.py, health_analytics.py и storage.py — отчёты, аналитика здоровья и хранение файлов.",
        "frontend/src/App.tsx, api.ts, db.ts, entryConfig.ts, utils.ts — пользовательские сценарии, синхронизация и входные формы.",
        "scripts/backup.py и scripts/install_launch_agents.py — резервное копирование и службы macOS.",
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
            ["GET", "/api/v1/bootstrap", "Профиль, справочник типов, последние 100 записей, время сервера"],
            ["PATCH", "/api/v1/pet", "Изменение профиля"],
            ["POST", "/api/v1/entries", "Идемпотентное создание записи по клиентскому UUID"],
            ["GET", "/api/v1/entries", "Фильтрованный постраничный список"],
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
            ["Pet", "id, name, species, breed, birth_date, created_at", "Один профиль имеет множество Entry; удаление профиля каскадно удаляет записи"],
            ["Entry", "id, pet_id, type, occurred_at, note, payload, created_at, updated_at", "Принадлежит Pet; имеет множество Attachment; id поступает от клиента"],
            ["Attachment", "id, entry_id, filename, stored_name, mime_type, size_bytes, sha256, created_at", "Принадлежит Entry; stored_name уникально; метаданные отделены от файла"],
        ],
        [2100, 3900, CONTENT_WIDTH_DXA - 6000],
        font_size=10.5,
    )
    add_body(
        doc,
        "Поле Entry.payload хранится как JSON и имеет дискриминируемую структурой type семантику. Такое представление позволяет использовать одну хронологическую таблицу для различных типов событий при сохранении строгой проверки на границе API.",
    )

    add_heading(doc, "Приложение В. Состояние реализации", 1, page_break_before=True)
    add_body(doc, "Приложение справочное.")
    add_body(
        doc,
        "Клиентская сборка TypeScript/Vite выполняется успешно. Тесты Python проверяют API, модели данных, общую сводку и расчёт метрик здоровья. Тесты Playwright проверяют вывод отчёта, доступность базовой сводки при сбое и без связи, а также синхронизацию офлайн-записи. Интерпретация метрик на длительных наблюдениях требует отдельной проверки.",
    )
    add_note(
        doc,
        "Правило актуализации",
        "После подключения новых endpoint, изменения схем payload, способа хранения или процесса запуска настоящее описание следует обновить одновременно с пользовательской и эксплуатационной документацией.",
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
