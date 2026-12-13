"""Static, offline figure for the archived report. Read the development grid only."""
import sys
from pathlib import Path

from evaluate import KS, read_json, read_tsv


def chart(run):
    grid = {(int(row["kB"]), int(row["kV"])): float(row["recall5"]) * 100
            for row in read_tsv(run / "grid.tsv")}
    selected = read_json(run / "selection.json")
    low, high = min(grid.values()), max(grid.values())
    marks = {tuple(selected["shared"]): "#212444", tuple(selected["dual"]): "#fb8622"}
    svg = ['<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1200 870" width="1200" height="870">',
           '<title>双 k 调参集 Recall@5，横轴向量 k，纵轴 BM25 k</title>',
           '<rect width="1200" height="870" fill="#ffffff"/>',
           '<g font-family="Arial, Microsoft YaHei, sans-serif" style="font-variant-numeric:tabular-nums">']

    def label(x, y, text, color="#1a3041", size=16, align="middle"):
        svg.append(f'<text x="{x}" y="{y}" text-anchor="{align}" font-size="{size}" fill="{color}">{text}</text>')

    label(36, 44, "双 k 调参集   /   Recall@5 (%)", size=26, align="start")
    label(36, 78, f"每格为宏平均召回率  ·  最低 {low:.2f}%  ·  最高 {high:.2f}%  ·  {sum(v == high for v in grid.values())} 组并列最高",
          "#496274", 17, "start")
    label(1162, 78, "深色框  共享 k 入选", "#212444", 17, "end")
    label(966, 78, "橙框  双 k 入选", "#ab4907", 17, "end")
    label(627, 115, "向量 k", size=18)
    svg.append('<g transform="translate(27 493) rotate(-90)">')
    label(0, 0, "BM25 k", size=18)
    svg.append("</g>")
    for i, k in enumerate(KS):
        label(125 + 67 * i, 146, k)
        label(64, 182 + 42 * i, k)
    for i, b in enumerate(KS):
        for j, v in enumerate(KS):
            value = grid[b, v]
            t = (value - low) / (high - low)
            color = "#" + "".join(f"{round(a + t * (z - a)):02x}" for a, z in zip((241, 247, 249), (0, 91, 93)))
            x, y = 93 + 67 * j, 157 + 42 * i
            svg.append(f'<g><title>BM25 k={b} · 向量 k={v} · {value:.2f}%</title>')
            svg.append(f'<rect x="{x}" y="{y}" width="65" height="40" fill="{color}"/>')
            if (b, v) in marks:
                svg.append(f'<rect x="{x+2}" y="{y+2}" width="61" height="36" fill="none" '
                           f'stroke="{marks[b, v]}" stroke-width="4"/>')
            label(x + 32.5, y + 25, f"{value:.1f}", "#ffffff" if t >= 0.62 else "#0c2536")
            svg.append("</g>")
    label(93, 854, "相同 k 位于左上至右下的对角线。各行列等距显示离散候选值。", "#496274", 15, "start")
    svg.append("</g></svg>")
    (run / "grid.svg").write_text("\n".join(svg), encoding="utf-8")


if __name__ == "__main__":
    chart(Path("runs") / sys.argv[1])
