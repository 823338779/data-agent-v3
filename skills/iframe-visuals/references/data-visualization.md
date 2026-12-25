# 用图说明数据，给用户核对和探索的空间

## 先确定一个要回答的问题

| 用户想判断 | 画法与交互 |
| --- | --- |
| 发生在什么时候 | 时间有序的折线或点图，标注转折和缺失区间。可切换粒度时，明确每个刻度的含义 |
| 谁更高、差多少 | 共同零点的横条、排序或点图，直接写数值。长名称保留可读宽度 |
| 谁带来变化、谁抵消变化 | 零线两侧的增减条或瀑布图，给出两期总量与差额，不能对账的部分单列 |
| 占比、分布、关联 | 同分母的堆叠条、直方图、散点图。说明分母、分桶或样本，区分相关性和因果证据 |
| 如何找到一条记录 | 本地筛选、排序和详情联动。标题显示筛选范围、结果条数和清除条件的入口 |

简单图优先用 HTML/CSS，精确坐标和连线用 SVG，大量点再考虑 Canvas。单个结论可画一张有重点标注的静态图。用户需要在多个切面之间来回比较时，再增加控件。窄屏优先展示关键数值和一张主图，图例或次要筛选按需展开；轴标签、数据标签和图例至少 12px。宽表或必要的横向图形单独横向滚动，不压缩标注字号。

## 让读者能复核

- 使用用户给出的数据或本轮已核实的工具结果。需要平台取数或归因时，先按项目的 `dbt-mql-query` 或 `dbt-metric-analysis` 技能核实。缺少真实数据时说清缺什么。只有做原型或演示时才用明确标注的样例，样例不能作为业务结论。
- 标明指标、单位、时间、范围和必要来源。核对两期口径、粒度、截断、缺失和可加性。不要把缺值画成零，把样本当全量，或对去重人数求和、对比率简单平均。分母为零时说明无法计算。区分百分比和百分点。
- 交互只能探索已嵌入的数据。不要展示需要重新查询才能兑现的筛选项。切换时将标签、图形、数字、注释与空状态同步更新。比较用相同尺度，标出零线，颜色之外保留正负号、标签或图例。重要数值无需悬停也能读到。
- 在图外写出默认视图对应的关键发现和证据边界。若用户切换视图后结论会变化，明确图外文字对应的范围。

## 示例 · 哪个渠道拉低了成交额？让我切换月份对比

这组示例中，2 月成交额比 1 月少了 10 万元。直营少了 15 万元，分销增加的 5 万元抵消了部分降幅。切换到 3 月，可以对比各渠道的回升情况。

```iframe
<style>
*{box-sizing:border-box}
body{margin:0;display:flex;flex-direction:column;background:#fff;padding:clamp(14px,4vw,28px);font:14px system-ui,sans-serif;color:#172e39;font-variant-numeric:tabular-nums}
header,section{display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap}
select{font:inherit;color:inherit;padding:6px;border:1px solid #abbcc3;border-radius:5px;background:white}
section{margin:14px 0;padding-bottom:10px;border-bottom:1px solid #dde5e9;color:#4b6270}
strong{font-size:24px;color:#172e39}
ul{padding:0;margin:0}
li{display:grid;grid-template-columns:3em 1fr 3em;align-items:center;gap:8px;height:36px}
i{position:relative;height:100%;background:linear-gradient(#9baeb6,#9baeb6) center/1px 100% no-repeat}
b{position:absolute;top:25%;height:50%}
span{text-align:right}
</style>
<header><span>示例成交额（万元）</span>
<select id="period" aria-label="比较月份">
  <option value="1">2 月比 1 月</option><option value="2">3 月比 2 月</option>
</select></header>
<section aria-live="polite"><span id="totals"></span><strong id="net"></strong></section>
<ul aria-label="渠道变化额"></ul>
<script>
const rows = [['直营',68,53,61], ['分销',20,25,23], ['门店',12,12,14]];
const select = document.querySelector('#period');
const list = document.querySelector('ul');
const sum = i => rows.reduce((n, row) => n + row[i], 0);
const signed = n => n > 0 ? '+' + n : String(n);
const extent = Math.max(1, ...rows.flatMap(r => [Math.abs(r[2]-r[1]), Math.abs(r[3]-r[2])]));
function render() {
  const i = Number(select.value);
  document.querySelector('#totals').textContent = sum(i) + ' → ' + sum(i+1);
  document.querySelector('#net').textContent = '净变化 ' + signed(sum(i+1)-sum(i));
  list.replaceChildren();
  for (const row of rows) {
    const delta = row[i+1] - row[i];
    const item = document.createElement('li');
    const axis = document.createElement('i');
    const bar = document.createElement('b');
    const label = document.createElement('span');
    bar.style.width = 50 * Math.abs(delta) / extent + '%';
    bar.style[delta < 0 ? 'right' : 'left'] = '50%';
    bar.style.background = delta < 0 ? '#b54425' : '#097566';
    label.textContent = signed(delta);
    axis.append(bar);
    item.append(row[0], axis, label);
    list.append(item);
  }
}
select.addEventListener('change', render);
render();
</script>
```

本例三个渠道互斥且覆盖全部成交额，两个月份共用同一刻度。切换到 3 月时应显示 90 → 98，三项分别为 +8、−2、+2。图中没有支持流量或价格归因的证据。
