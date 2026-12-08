"""用 Python 标准库生成评测演示用的 docx 原始文档与 xlsx 标准答案。
本机无 python-docx / openpyxl，直接手写 OOXML（zipfile + 字符串模板）。
"""
import os
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
DOCX = os.path.join(HERE, "演示RFQ_精密切割设备.docx")
XLSX = os.path.join(HERE, "演示答案_精密切割设备.xlsx")

CLAUSES = [
    "设备额定切割负载应不低于 5 kg，并能在连续 8 小时工况下稳定运行。",
    "主轴转速范围应覆盖 8000 rpm 至 24000 rpm，且支持无级调速。",
    "冷却液流量不得低于 2 L/min，设备应具备低流量报警与自动停机保护。",
    "设备应配置安全联锁防护门，防护门开启时立即停止危险运动。",
    "切割精度应满足 ±0.02 mm，重复定位精度 ±0.01 mm。",
    "控制系统应支持以太网接口与 Modbus TCP 协议，便于接入客户 MES 系统。",
]
ANSWERS = [
    "满足，额定负载 5 kg，连续 8 小时稳定运行。",
    "满足，主轴 8000–24000 rpm 无级调速。",
    "满足，冷却液流量 2 L/min，具备低流量报警与停机保护。",
    "满足，配置安全联锁防护门，开门即停机。",
    "满足，切割精度 ±0.02 mm，重复定位 ±0.01 mm。",
    "满足，支持以太网与 Modbus TCP，可接入 MES。",
]


def esc(text):
    return (text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"))


def make_docx():
    paras = ["".join([
        '<w:p><w:pPr><w:pStyle w:val="Title"/></w:pPr><w:r><w:t>精密切割设备采购 RFQ</w:t></w:r></w:p>',
        '<w:p><w:r><w:t>客户：演示客户 A；机型：切割机 X200。以下为需逐条应答的技术与商务要求。</w:t></w:r></w:p>',
    ])]
    for i, clause in enumerate(CLAUSES, 1):
        paras.append(f'<w:p><w:r><w:t>{i}. {esc(clause)}</w:t></w:r></w:p>')
    paras.append('<w:p><w:r><w:t>请按以上条款逐条提供满足情况说明。</w:t></w:r></w:p>')
    document = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
                '<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">'
                '<w:body>' + "".join(paras) + '<w:sectPr/></w:body></w:document>')
    content_types = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
        '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
        '<Default Extension="xml" ContentType="application/xml"/>'
        '<Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>'
        '</Types>')
    rels = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
        '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>'
        '</Relationships>')
    with zipfile.ZipFile(DOCX, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("[Content_Types].xml", content_types)
        z.writestr("_rels/.rels", rels)
        z.writestr("word/document.xml", document)


def make_xlsx():
    # inlineStr 单元格：条款/位置/应答 三列表头 + 6 行标注
    def row(cells, r):
        out = [f'<row r="{r}">']
        for col, text in enumerate(cells):
            ref = f"{chr(65 + col)}{r}"
            out.append(f'<c r="{ref}" t="inlineStr"><is><t xml:space="preserve">{esc(text)}</t></is></c>')
        out.append('</row>')
        return "".join(out)

    rows = [row(["条款", "位置", "应答"], 1)]
    for i, (clause, answer) in enumerate(zip(CLAUSES, ANSWERS), 2):
        rows.append(row([clause, f"第 {i - 1} 条", answer], i))
    sheet = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">'
        '<sheetData>' + "".join(rows) + '</sheetData></worksheet>')
    content_types = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
        '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
        '<Default Extension="xml" ContentType="application/xml"/>'
        '<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>'
        '<Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>'
        '</Types>')
    root_rels = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
        '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>'
        '</Relationships>')
    workbook = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" '
        'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">'
        '<sheets><sheet name="标注" sheetId="1" r:id="rId1"/></sheets></workbook>')
    wb_rels = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
        '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>'
        '</Relationships>')
    with zipfile.ZipFile(XLSX, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("[Content_Types].xml", content_types)
        z.writestr("_rels/.rels", root_rels)
        z.writestr("xl/workbook.xml", workbook)
        z.writestr("xl/_rels/workbook.xml.rels", wb_rels)
        z.writestr("xl/worksheets/sheet1.xml", sheet)


if __name__ == "__main__":
    make_docx()
    make_xlsx()
    print("generated:", DOCX, XLSX)
