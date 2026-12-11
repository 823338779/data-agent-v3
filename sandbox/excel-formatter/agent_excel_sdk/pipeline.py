from __future__ import annotations

import csv
import json
import math
import os
import zipfile
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Dict, Iterator, List, Optional, Sequence, Tuple

import xlsxwriter

from .themes import THEMES, Theme

NUMERIC_SCHEMA_TYPES = {
    "TINYINT",
    "SMALLINT",
    "INT",
    "INTEGER",
    "BIGINT",
    "LARGEINT",
    "FLOAT",
    "DOUBLE",
    "DECIMAL",
    "NUMERIC",
}

DATE_SCHEMA_TYPES = {"DATE", "DATETIME", "TIMESTAMP", "TIMESTAMPTZ"}


@dataclass(frozen=True)
class TitleBlock:
    title: str
    subtitle: Optional[str] = None
    meta_lines: List[str] = field(default_factory=list)


@dataclass(frozen=True)
class ColumnStyle:
    title: Optional[str] = None
    width: Optional[float] = None
    num_format: Optional[str] = None
    align: Optional[str] = None
    hidden: bool = False


@dataclass(frozen=True)
class ConditionalRule:
    column: str
    rule_type: str  # negative_red | threshold_highlight | data_bar | color_scale
    criteria: Optional[str] = None
    value: Optional[float] = None
    style: Optional[Dict[str, Any]] = None


@dataclass(frozen=True)
class ChartSpec:
    chart_type: str  # column | bar | line | pie
    title: str
    categories_col: str
    values_cols: List[str]
    position: str = "F2"


@dataclass(frozen=True)
class SummarySheetSpec:
    name: str
    columns: List[str]
    rows: List[List[Any]]
    title_block: Optional[TitleBlock] = None
    charts: List[ChartSpec] = field(default_factory=list)


def estimate_cjk_width(text: str) -> float:
    width = 0.0
    for ch in text:
        width += 2.0 if ord(ch) > 127 else 1.1
    return width


class ExportPipeline:
    """恒定内存流式 Excel 排版引擎，仅做格式排版与自动分片，不修改数据口径。"""

    def __init__(
        self,
        input_dir: str,
        output_dir: str,
        output_name: str,
        theme: str = "business_blue",
        max_rows_per_file: int = 1_000_000,
    ) -> None:
        if theme not in THEMES:
            raise ValueError(f"Unsupported theme: {theme}. Available: {sorted(THEMES.keys())}")
        self.input_dir = Path(input_dir)
        self.output_dir = Path(output_dir)
        self.output_name = Path(output_name).name
        self.theme: Theme = THEMES[theme]
        self.max_rows_per_file = max_rows_per_file

        self.title_block: Optional[TitleBlock] = None
        self.freeze_panes: Optional[Tuple[int, int]] = (1, 0)
        self.auto_filter: bool = True
        self.column_styles: Dict[str, ColumnStyle] = {}
        self.column_order: Optional[List[str]] = None
        self.conditional_rules: List[ConditionalRule] = []
        self.summary_sheet: Optional[SummarySheetSpec] = None
        self.header_overrides: Dict[str, Any] = {}

    def configure(
        self,
        title_block: Optional[TitleBlock] = None,
        freeze_panes: Optional[Tuple[int, int]] = (1, 0),
        auto_filter: bool = True,
        columns: Optional[Dict[str, ColumnStyle]] = None,
        column_order: Optional[List[str]] = None,
        conditional_rules: Optional[List[ConditionalRule]] = None,
        summary_sheet: Optional[SummarySheetSpec] = None,
        header_style: Optional[Dict[str, Any]] = None,
    ) -> "ExportPipeline":
        self.title_block = title_block
        self.freeze_panes = freeze_panes
        self.auto_filter = auto_filter
        self.column_styles = dict(columns or {})
        self.column_order = list(column_order) if column_order else None
        self.conditional_rules = list(conditional_rules or [])
        self.summary_sheet = summary_sheet
        self.header_overrides = dict(header_style or {})
        return self

    def run(self) -> Dict[str, Any]:
        self.output_dir.mkdir(parents=True, exist_ok=True)
        csv_parts = sorted(self.input_dir.glob("part-*.csv"))
        if not csv_parts:
            raise FileNotFoundError(f"No part-*.csv files found in {self.input_dir}")

        schema_types = self._load_schema_types()
        source_columns, sample_rows = self._read_header_and_sample(csv_parts, sample_limit=1000)
        selected_columns = self._resolve_selected_columns(source_columns)
        col_indices = [source_columns.index(name) for name in selected_columns]
        estimated_widths = self._estimate_column_widths(selected_columns, col_indices, sample_rows)

        base_stem = self.output_name[:-5] if self.output_name.lower().endswith(".xlsx") else self.output_name
        generated_paths: List[Path] = []
        total_rows = 0
        part_index = 0

        row_iter = self._iter_all_rows(csv_parts)
        first_row = next(row_iter, None)
        if first_row is None:
            part_index = 1
            out_path = self.output_dir / f"{base_stem}.xlsx"
            self._write_part_workbook(
                out_path, selected_columns, col_indices, schema_types, estimated_widths, iter([])
            )
            generated_paths.append(out_path)
        else:
            pending_row: Optional[List[str]] = first_row
            while pending_row is not None:
                part_index += 1
                part_path = self.output_dir / f"{base_stem}_part{part_index}.xlsx"
                written_in_part, pending_row = self._write_chunked_part(
                    part_path,
                    selected_columns,
                    col_indices,
                    schema_types,
                    estimated_widths,
                    pending_row,
                    row_iter,
                )
                total_rows += written_in_part
                generated_paths.append(part_path)

        if len(generated_paths) == 1:
            final_name = f"{base_stem}.xlsx"
            final_path = self.output_dir / final_name
            if generated_paths[0] != final_path:
                generated_paths[0].replace(final_path)
            is_zip = False
        else:
            final_name = f"{base_stem}.zip"
            final_path = self.output_dir / final_name
            with zipfile.ZipFile(final_path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
                for path in generated_paths:
                    archive.write(path, arcname=path.name)
            for path in generated_paths:
                path.unlink(missing_ok=True)
            is_zip = True

        manifest = {
            "artifactFileName": final_name,
            "isZip": is_zip,
            "partCount": len(generated_paths),
            "rowCount": total_rows,
            "fileSizeBytes": final_path.stat().st_size,
        }
        (self.output_dir / "manifest.json").write_text(
            json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8"
        )
        return manifest

    def _load_schema_types(self) -> Dict[str, str]:
        schema_file = self.input_dir / "schema.json"
        if not schema_file.exists():
            return {}
        data = json.loads(schema_file.read_text(encoding="utf-8"))
        return {col["name"]: str(col.get("type", "STRING")).upper() for col in data.get("columns", [])}

    def _read_header_and_sample(
        self, csv_parts: Sequence[Path], sample_limit: int
    ) -> Tuple[List[str], List[List[str]]]:
        header: List[str] = []
        samples: List[List[str]] = []
        for part in csv_parts:
            with part.open("r", encoding="utf-8", newline="") as handle:
                reader = csv.reader(handle)
                part_header = next(reader, None)
                if not header and part_header is not None:
                    header = part_header
                for row in reader:
                    samples.append(row)
                    if len(samples) >= sample_limit:
                        return header, samples
        return header, samples

    def _resolve_selected_columns(self, source_columns: List[str]) -> List[str]:
        ordered = self.column_order if self.column_order is not None else source_columns
        result: List[str] = []
        for col in ordered:
            style = self.column_styles.get(col)
            if style is not None and style.hidden:
                continue
            if col in source_columns:
                result.append(col)
        return result

    def _estimate_column_widths(
        self, selected_columns: List[str], col_indices: List[int], sample_rows: List[List[str]]
    ) -> List[float]:
        widths: List[float] = []
        for pos, col_name in enumerate(selected_columns):
            style = self.column_styles.get(col_name)
            if style is not None and style.width is not None:
                widths.append(float(style.width))
                continue
            title = style.title if (style is not None and style.title) else col_name
            max_width = estimate_cjk_width(title) + 4.0
            src_idx = col_indices[pos]
            for row in sample_rows:
                if src_idx < len(row) and row[src_idx]:
                    candidate = estimate_cjk_width(row[src_idx]) + 3.0
                    if candidate > max_width:
                        max_width = candidate
            widths.append(max(10.0, min(60.0, round(max_width, 1))))
        return widths

    def _iter_all_rows(self, csv_parts: Sequence[Path]) -> Iterator[List[str]]:
        for part in csv_parts:
            with part.open("r", encoding="utf-8", newline="") as handle:
                reader = csv.reader(handle)
                next(reader, None)  # skip header
                for row in reader:
                    yield row

    def _write_chunked_part(
        self,
        out_path: Path,
        selected_columns: List[str],
        col_indices: List[int],
        schema_types: Dict[str, str],
        estimated_widths: List[float],
        first_row: List[str],
        row_iter: Iterator[List[str]],
    ) -> Tuple[int, Optional[List[str]]]:
        count = 0
        next_overflow: Optional[List[str]] = None

        def part_generator() -> Iterator[List[str]]:
            nonlocal count, next_overflow
            current: Optional[List[str]] = first_row
            while current is not None:
                if count >= self.max_rows_per_file:
                    next_overflow = current
                    return
                count += 1
                yield current
                current = next(row_iter, None)

        self._write_part_workbook(
            out_path, selected_columns, col_indices, schema_types, estimated_widths, part_generator()
        )
        return count, next_overflow

    def _write_part_workbook(
        self,
        out_path: Path,
        selected_columns: List[str],
        col_indices: List[int],
        schema_types: Dict[str, str],
        estimated_widths: List[float],
        rows: Iterator[List[str]],
    ) -> None:
        workbook = xlsxwriter.Workbook(str(out_path), {"constant_memory": True, "strings_to_numbers": False})
        try:
            if self.summary_sheet is not None:
                self._write_summary_sheet(workbook, self.summary_sheet)
            worksheet = workbook.add_worksheet("数据明细")
            if not self.theme.show_gridlines:
                worksheet.hide_gridlines(2)

            for col_idx, width in enumerate(estimated_widths):
                worksheet.set_column(col_idx, col_idx, width)

            current_row = self._write_title_block(workbook, worksheet, self.title_block, len(selected_columns))
            header_row = current_row

            header_props: Dict[str, Any] = {
                "font_name": self.theme.font_name,
                "font_size": 11,
                "bold": True,
                "bg_color": self.theme.header_bg,
                "font_color": self.theme.header_font_color,
                "align": "center",
                "valign": "vcenter",
                "border": 1,
                "border_color": self.theme.border_color,
                "text_wrap": True,
            }
            header_props.update(self.header_overrides)
            header_fmt = workbook.add_format(header_props)
            worksheet.set_row(header_row, 26)
            for col_idx, col_name in enumerate(selected_columns):
                style = self.column_styles.get(col_name)
                label = style.title if (style is not None and style.title) else col_name
                worksheet.write_string(header_row, col_idx, label, header_fmt)
            current_row += 1

            even_formats, odd_formats, numeric_flags = self._build_column_formats(
                workbook, selected_columns, schema_types
            )
            data_start_row = current_row
            data_row_index = 0
            for raw_row in rows:
                fmts = odd_formats if (data_row_index % 2 == 1) else even_formats
                for col_idx, src_idx in enumerate(col_indices):
                    raw_val = raw_row[src_idx] if src_idx < len(raw_row) else ""
                    fmt = fmts[col_idx]
                    if raw_val == "":
                        worksheet.write_blank(current_row, col_idx, None, fmt)
                    elif numeric_flags[col_idx]:
                        stripped = raw_val.strip()
                        digits_only = stripped.lstrip("+-")
                        if digits_only.isdigit() and len(digits_only) > 15:
                            worksheet.write_string(current_row, col_idx, raw_val, fmt)
                        else:
                            try:
                                num = float(stripped)
                                if math.isfinite(num):
                                    worksheet.write_number(current_row, col_idx, num, fmt)
                                else:
                                    worksheet.write_string(current_row, col_idx, raw_val, fmt)
                            except ValueError:
                                worksheet.write_string(current_row, col_idx, raw_val, fmt)
                    else:
                        worksheet.write_string(current_row, col_idx, raw_val, fmt)
                current_row += 1
                data_row_index += 1

            last_data_row = max(data_start_row, current_row - 1)
            if self.freeze_panes is not None:
                freeze_row_offset, freeze_col = self.freeze_panes
                worksheet.freeze_panes(header_row + freeze_row_offset, freeze_col)
            if (self.auto_filter and selected_columns and data_row_index > 0):
                worksheet.autofilter(header_row, 0, last_data_row, len(selected_columns) - 1)
            if data_row_index > 0 and self.conditional_rules:
                self._apply_conditional_rules(
                    workbook, worksheet, selected_columns, data_start_row, last_data_row
                )
        finally:
            workbook.close()

    def _write_title_block(
        self,
        workbook: xlsxwriter.Workbook,
        worksheet: Any,
        block: Optional[TitleBlock],
        col_count: int,
    ) -> int:
        if block is None or col_count == 0:
            return 0
        last_col = max(0, col_count - 1)
        row = 0
        title_fmt = workbook.add_format(
            {
                "font_name": self.theme.font_name,
                "font_size": 16,
                "bold": True,
                "bg_color": self.theme.title_bg,
                "font_color": self.theme.title_font_color,
                "valign": "vcenter",
            }
        )
        worksheet.set_row(row, 32)
        if last_col > 0:
            worksheet.merge_range(row, 0, row, last_col, block.title, title_fmt)
        else:
            worksheet.write_string(row, 0, block.title, title_fmt)
        row += 1

        if block.subtitle:
            sub_fmt = workbook.add_format(
                {
                    "font_name": self.theme.font_name,
                    "font_size": 11,
                    "font_color": self.theme.subtitle_font_color,
                    "bg_color": self.theme.title_bg,
                    "valign": "vcenter",
                }
            )
            worksheet.set_row(row, 22)
            if last_col > 0:
                worksheet.merge_range(row, 0, row, last_col, block.subtitle, sub_fmt)
            else:
                worksheet.write_string(row, 0, block.subtitle, sub_fmt)
            row += 1

        if block.meta_lines:
            meta_fmt = workbook.add_format(
                {
                    "font_name": self.theme.font_name,
                    "font_size": 9,
                    "font_color": self.theme.meta_font_color,
                    "valign": "vcenter",
                }
            )
            for line in block.meta_lines:
                worksheet.set_row(row, 18)
                if last_col > 0:
                    worksheet.merge_range(row, 0, row, last_col, line, meta_fmt)
                else:
                    worksheet.write_string(row, 0, line, meta_fmt)
                row += 1
        return row + 1

    def _build_column_formats(
        self,
        workbook: xlsxwriter.Workbook,
        selected_columns: List[str],
        schema_types: Dict[str, str],
    ) -> Tuple[List[Any], List[Any], List[bool]]:
        even_formats: List[Any] = []
        odd_formats: List[Any] = []
        numeric_flags: List[bool] = []
        for col_name in selected_columns:
            style = self.column_styles.get(col_name)
            col_type = schema_types.get(col_name, "STRING")
            explicit_text = style is not None and style.num_format == "@"
            is_numeric = (not explicit_text) and (col_type in NUMERIC_SCHEMA_TYPES)
            numeric_flags.append(is_numeric)

            default_align = "right" if is_numeric else ("center" if col_type in DATE_SCHEMA_TYPES else "left")
            align = style.align if (style is not None and style.align) else default_align
            base_props: Dict[str, Any] = {
                "font_name": self.theme.font_name,
                "font_size": 10,
                "align": align,
                "valign": "vcenter",
                "border": 1,
                "border_color": self.theme.border_color,
            }
            if style is not None and style.num_format:
                base_props["num_format"] = style.num_format
            even_formats.append(workbook.add_format(base_props))
            odd_props = dict(base_props)
            odd_props["bg_color"] = self.theme.zebra_bg
            odd_formats.append(workbook.add_format(odd_props))
        return even_formats, odd_formats, numeric_flags

    def _apply_conditional_rules(
        self,
        workbook: xlsxwriter.Workbook,
        worksheet: Any,
        selected_columns: List[str],
        start_row: int,
        end_row: int,
    ) -> None:
        neg_fmt = workbook.add_format(
            {
                "font_color": self.theme.negative_font_color,
                "bg_color": self.theme.negative_bg,
            }
        )
        for rule in self.conditional_rules:
            if rule.column not in selected_columns:
                continue
            col_idx = selected_columns.index(rule.column)
            if rule.rule_type == "negative_red":
                worksheet.conditional_format(
                    start_row, col_idx, end_row, col_idx, {"type": "cell", "criteria": "<", "value": 0, "format": neg_fmt}
                )
            elif rule.rule_type == "threshold_highlight":
                custom_fmt = workbook.add_format(rule.style or {"bg_color": "#FFF3CD", "font_color": "#856404"})
                worksheet.conditional_format(
                    start_row,
                    col_idx,
                    end_row,
                    col_idx,
                    {
                        "type": "cell",
                        "criteria": rule.criteria or ">=",
                        "value": rule.value if rule.value is not None else 0,
                        "format": custom_fmt,
                    },
                )
            elif rule.rule_type == "data_bar":
                worksheet.conditional_format(
                    start_row, col_idx, end_row, col_idx, {"type": "data_bar", "bar_color": self.theme.data_bar_color}
                )
            elif rule.rule_type == "color_scale":
                worksheet.conditional_format(start_row, col_idx, end_row, col_idx, {"type": "3_color_scale"})

    def _write_summary_sheet(self, workbook: xlsxwriter.Workbook, summary: SummarySheetSpec) -> None:
        sheet_name = summary.name[:31]
        if sheet_name == "数据明细":
            sheet_name = "汇总概览"
        sheet = workbook.add_worksheet(sheet_name)
        row = self._write_title_block(workbook, sheet, summary.title_block, len(summary.columns))
        header_row = row
        header_fmt = workbook.add_format(
            {
                "font_name": self.theme.font_name,
                "bold": True,
                "bg_color": self.theme.header_bg,
                "font_color": self.theme.header_font_color,
                "align": "center",
                "border": 1,
                "border_color": self.theme.border_color,
            }
        )
        cell_fmt = workbook.add_format(
            {"font_name": self.theme.font_name, "border": 1, "border_color": self.theme.border_color}
        )
        for col_idx, col_name in enumerate(summary.columns):
            sheet.write_string(header_row, col_idx, col_name, header_fmt)
        row += 1
        data_start = row
        for data_row in summary.rows:
            for col_idx, val in enumerate(data_row):
                if isinstance(val, (int, float)):
                    sheet.write_number(row, col_idx, val, cell_fmt)
                else:
                    sheet.write_string(row, col_idx, "" if val is None else str(val), cell_fmt)
            row += 1
        data_end = max(data_start, row - 1)
        for spec in summary.charts:
            if spec.categories_col not in summary.columns:
                continue
            cat_idx = summary.columns.index(spec.categories_col)
            chart = workbook.add_chart({"type": spec.chart_type})
            chart.set_title({"name": spec.title})
            for val_col in spec.values_cols:
                if val_col not in summary.columns:
                    continue
                val_idx = summary.columns.index(val_col)
                chart.add_series(
                    {
                        "name": [sheet_name, header_row, val_idx],
                        "categories": [sheet_name, data_start, cat_idx, data_end, cat_idx],
                        "values": [sheet_name, data_start, val_idx, data_end, val_idx],
                    }
                )
            sheet.insert_chart(spec.position, chart)
