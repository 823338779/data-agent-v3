from __future__ import annotations

from dataclasses import dataclass
from typing import Dict


@dataclass(frozen=True)
class Theme:
    name: str
    font_name: str
    title_bg: str
    title_font_color: str
    subtitle_font_color: str
    meta_font_color: str
    header_bg: str
    header_font_color: str
    zebra_bg: str
    border_color: str
    negative_font_color: str
    negative_bg: str
    data_bar_color: str
    show_gridlines: bool = True


THEMES: Dict[str, Theme] = {
    "business_blue": Theme(
        name="business_blue",
        font_name="Microsoft YaHei",
        title_bg="#EBF3FA",
        title_font_color="#1F4E78",
        subtitle_font_color="#4A6B8A",
        meta_font_color="#6B7280",
        header_bg="#1F4E78",
        header_font_color="#FFFFFF",
        zebra_bg="#F7FAFD",
        border_color="#D9E2EC",
        negative_font_color="#C00000",
        negative_bg="#FDECEA",
        data_bar_color="#4F81BD",
        show_gridlines=True,
    ),
    "minimal_slate": Theme(
        name="minimal_slate",
        font_name="Microsoft YaHei",
        title_bg="#F3F4F6",
        title_font_color="#111827",
        subtitle_font_color="#4B5563",
        meta_font_color="#6B7280",
        header_bg="#334155",
        header_font_color="#FFFFFF",
        zebra_bg="#F8FAFC",
        border_color="#E2E8F0",
        negative_font_color="#B91C1C",
        negative_bg="#FEF2F2",
        data_bar_color="#64748B",
        show_gridlines=False,
    ),
    "finance": Theme(
        name="finance",
        font_name="Microsoft YaHei",
        title_bg="#ECFDF5",
        title_font_color="#065F46",
        subtitle_font_color="#047857",
        meta_font_color="#4B5563",
        header_bg="#065F46",
        header_font_color="#FFFFFF",
        zebra_bg="#F0FDF4",
        border_color="#D1FAE5",
        negative_font_color="#991B1B",
        negative_bg="#FEE2E2",
        data_bar_color="#10B981",
        show_gridlines=True,
    ),
}
