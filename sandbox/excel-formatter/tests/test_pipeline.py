import json
import sys
import zipfile
from pathlib import Path
from xml.etree import ElementTree as ET

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from agent_excel_sdk import ChartSpec, ColumnStyle, ConditionalRule, ExportPipeline, TitleBlock


def test_single_xlsx_with_theme_title_cjk_widths_and_conditional_format(tmp_path: Path):
    input_dir = tmp_path / "input"
    output_dir = tmp_path / "output"
    input_dir.mkdir()
    output_dir.mkdir()

    (input_dir / "part-0001.csv").write_text(
        "order_id,region,gmv\n"
        "12345678901234567890,华东大区核心渠道,-120.50\n"
        "12345678901234567891,华南大区,9850.00\n",
        encoding="utf-8",
    )
    (input_dir / "schema.json").write_text(
        json.dumps(
            {
                "columns": [
                    {"name": "order_id", "type": "VARCHAR"},
                    {"name": "region", "type": "VARCHAR"},
                    {"name": "gmv", "type": "DECIMAL"},
                ]
            }
        ),
        encoding="utf-8",
    )

    pipeline = ExportPipeline(
        input_dir=str(input_dir),
        output_dir=str(output_dir),
        output_name="2026Q4_销售明细.xlsx",
        theme="business_blue",
        max_rows_per_file=1_000_000,
    )
    pipeline.configure(
        title_block=TitleBlock(
            title="2026 Q4 销售明细报表",
            subtitle="按订单粒度导出",
            meta_lines=["导出口径：已部署 StarRocks 指标构建"],
        ),
        freeze_panes=(1, 0),
        auto_filter=True,
        columns={
            "order_id": ColumnStyle(title="订单编号", num_format="@"),
            "region": ColumnStyle(title="销售区域"),
            "gmv": ColumnStyle(title="成交额", num_format="#,##0.00"),
        },
        conditional_rules=[
            ConditionalRule(column="gmv", rule_type="negative_red"),
            ConditionalRule(column="gmv", rule_type="data_bar"),
        ],
    )
    manifest = pipeline.run()

    assert manifest["artifactFileName"] == "2026Q4_销售明细.xlsx"
    assert manifest["isZip"] is False
    assert manifest["partCount"] == 1
    assert manifest["rowCount"] == 2
    assert manifest["fileSizeBytes"] > 0

    manifest_file = output_dir / "manifest.json"
    assert manifest_file.exists()
    assert json.loads(manifest_file.read_text(encoding="utf-8"))["rowCount"] == 2

    xlsx_path = output_dir / "2026Q4_销售明细.xlsx"
    assert xlsx_path.exists()
    with zipfile.ZipFile(xlsx_path, "r") as archive:
        sheet_xml = archive.read("xl/worksheets/sheet1.xml").decode("utf-8")
        assert "12345678901234567890" in sheet_xml
        assert "conditionalFormatting" in sheet_xml
        root = ET.fromstring(sheet_xml)
        ns = {"s": "http://schemas.openxmlformats.org/spreadsheetml/2006/main"}
        col_widths = [float(col.attrib["width"]) for col in root.findall(".//s:cols/s:col", ns)]
        assert len(col_widths) >= 3
        assert col_widths[0] >= 20.0
        assert col_widths[1] >= 16.0


def test_auto_splits_into_zip_above_max_rows_per_file(tmp_path: Path):
    input_dir = tmp_path / "input"
    output_dir = tmp_path / "output"
    input_dir.mkdir()
    output_dir.mkdir()

    part1_lines = ["id,amount"] + [f"{i},{i * 10}" for i in range(1, 71)]
    part2_lines = ["id,amount"] + [f"{i},{i * 10}" for i in range(71, 126)]
    (input_dir / "part-0001.csv").write_text("\n".join(part1_lines) + "\n", encoding="utf-8")
    (input_dir / "part-0002.csv").write_text("\n".join(part2_lines) + "\n", encoding="utf-8")

    pipeline = ExportPipeline(
        input_dir=str(input_dir),
        output_dir=str(output_dir),
        output_name="orders.xlsx",
        theme="finance",
        max_rows_per_file=50,
    )
    pipeline.configure(
        columns={
            "id": ColumnStyle(title="ID", num_format="@"),
            "amount": ColumnStyle(title="金额", num_format="#,##0.00"),
        }
    )
    manifest = pipeline.run()

    assert manifest["isZip"] is True
    assert manifest["partCount"] == 3
    assert manifest["rowCount"] == 125
    assert manifest["artifactFileName"] == "orders.zip"

    zip_path = output_dir / "orders.zip"
    assert zip_path.exists()
    with zipfile.ZipFile(zip_path, "r") as archive:
        names = sorted(archive.namelist())
        assert len(names) == 3
        assert all(name.endswith(".xlsx") for name in names)


def test_preserves_18_digit_bigint_and_handles_nan_infinity(tmp_path: Path):
    input_dir = tmp_path / "input"
    output_dir = tmp_path / "output"
    input_dir.mkdir()
    output_dir.mkdir()

    (input_dir / "part-0001.csv").write_text(
        "snowflake_id,ratio\n"
        "1234567890123456789,NaN\n"
        "9876543210987654321,Infinity\n",
        encoding="utf-8",
    )
    (input_dir / "schema.json").write_text(
        json.dumps(
            {
                "columns": [
                    {"name": "snowflake_id", "type": "BIGINT"},
                    {"name": "ratio", "type": "DOUBLE"},
                ]
            }
        ),
        encoding="utf-8",
    )

    pipeline = ExportPipeline(
        input_dir=str(input_dir),
        output_dir=str(output_dir),
        output_name="ids.xlsx",
    )
    manifest = pipeline.run()
    assert manifest["rowCount"] == 2
    with zipfile.ZipFile(output_dir / "ids.xlsx", "r") as archive:
        sheet_xml = archive.read("xl/worksheets/sheet1.xml").decode("utf-8")
        assert "1234567890123456789" in sheet_xml
        assert "9876543210987654321" in sheet_xml

