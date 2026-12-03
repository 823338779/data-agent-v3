"""通过标准输入接收正文，通过标准输出交付 Office 文件。"""
import json
import sys
from io import BytesIO

from docx import Document
from docx.oxml.ns import qn
from docx.shared import RGBColor
from pptx import Presentation
from pptx.util import Inches, Pt


def render_word(title, sections):
    document = Document()
    title_style = document.styles["Title"]
    title_style.font.color.rgb = RGBColor(0, 0, 0)
    for border in title_style.element.iter(qn("w:pBdr")):
        border.getparent().remove(border)
    document.add_heading(title, level=0)
    for section in sections:
        document.add_heading(section["heading"], level=1)
        for paragraph in section["paragraphs"]:
            document.add_paragraph(paragraph)
    return document


def render_slides(title, sections):
    deck = Presentation()
    deck.slide_width = Inches(13.333)
    # 使用原生标题和段落占位符，保留 PowerPoint 中的可编辑性。
    cover = deck.slides.add_slide(deck.slide_layouts[0])
    cover.shapes.title.left = Inches(0.65)
    cover.shapes.title.top = Inches(2.2)
    cover.shapes.title.width = Inches(12)
    cover.shapes.title.height = Inches(2.7)
    cover.shapes.title.text = title
    for section in sections:
        slide = deck.slides.add_slide(deck.slide_layouts[1])
        slide.shapes.title.left = Inches(0.65)
        slide.shapes.title.top = Inches(0.45)
        slide.shapes.title.width = Inches(12)
        slide.shapes.title.height = Inches(0.9)
        slide.shapes.title.text = section["heading"]
        slide.shapes.title.text_frame.paragraphs[0].font.size = Pt(28)
        body = slide.placeholders[1]
        body.left = Inches(0.65)
        body.top = Inches(1.65)
        body.width = Inches(12)
        body.height = Inches(5.35)
        for index, text in enumerate(section["paragraphs"]):
            paragraph = body.text_frame.add_paragraph() if index else body.text_frame.paragraphs[0]
            paragraph.text = text
            paragraph.font.size = Pt(22)
    return deck


if __name__ == "__main__":
    request = json.load(sys.stdin)
    renderer = {"docx": render_word, "pptx": render_slides}[request["format"]]
    output = BytesIO()
    renderer(request["title"], request["sections"]).save(output)
    sys.stdout.buffer.write(output.getvalue())
