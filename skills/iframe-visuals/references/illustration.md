# 拓扑图、插图与海报

## 拓扑图与数据血缘

- 先确定连线代表什么。数据依赖从输入指向使用方，实体关联和维度归属单独标注。字段同名不能证明依赖。无法核实的路径留空并说明范围。
- 画仓库资产时，沿用 `dbt-asset-discovery` 核实的仓库、分支、提交与定义。区分源表、物理模型、语义数据集和指标。维度可列在所属数据集的详情中，跨数据集可达的维度需要另外核对实体路径。不要把 Git 定义当作已发布状态。
- 小图直接标出方向与名称。节点多时按域或层次组织，先展示全局结构，点选后突出相邻连线、直接上下游和口径。若只展示部分节点，标明覆盖范围。用同一份关系生成连线、详情与计数，区分直接依赖和传递影响。窄屏时按层次分段或纵向重排，用单个详情区域显示当前节点，不把大型拓扑缩成不可读的小字；SVG 标签至少 12px。
- 用户要看图时，在最终回复中直接给出可渲染的 `iframe` 代码块。保留首尾围栏，内部从样式或画面元素开始。仅当用户指定文本树、Mermaid 或图源文件时才按该格式交付。

### 示例 · 把订单和退款的数据集、维度、指标画成一张能点的拓扑图

这组示例里，退款占比依赖成交金额和退款金额。从左往右读，点数据集看维度，点指标看计算口径和直接依赖。

```iframe
<style>
*{box-sizing:border-box}
body{margin:0;padding:clamp(12px,4vw,28px);background:#f6f8f5;color:#173b38;font:14px/1.5 system-ui,sans-serif}
h1{font-size:clamp(17px,4vw,23px);margin:0 0 4px}
p{margin:0 0 16px;color:#516962;font-size:13px}
header,main{display:grid;grid-template-columns:repeat(3,28%);justify-content:space-between;text-align:center}
header{grid-template-columns:28% 8% 28% 8% 28%;font-size:12px;color:#516962;margin-bottom:7px}
main{position:relative;row-gap:16px;align-items:center}
svg{position:absolute;width:100%;height:100%;pointer-events:none}
path{fill:none;stroke:#b2c6bd;stroke-width:1.5;vector-effect:non-scaling-stroke}
path.active{stroke:#087861;stroke-width:3}
button{position:relative;height:48px;padding:2px;background:white;color:inherit;border:1px solid #9eb9ae;border-radius:6px;font:600 clamp(12px,3vw,15px) system-ui;cursor:pointer}
button[aria-pressed=true]{background:#105b50;color:white;border-color:#105b50}
button:focus-visible{outline:3px solid #c56022;outline-offset:2px}
#ratio{grid-area:1/3/3/4}
output{display:block;white-space:pre-line;margin-top:16px;padding-top:12px;border-top:1px solid #c8d8cf;line-height:1.7}
@media(max-height:320px){
  body{padding:8px 10px}h1{font-size:16px;line-height:1.25}p{display:none}
  header{margin-bottom:3px}output{margin-top:6px;padding-top:6px;font-size:13px;line-height:1.35}
}
</style>
<h1>退款占比的来源 · 示例</h1>
<p>从左向右追踪依赖，选择节点查看详情。</p>
<header><span>数据集</span><span>→</span><span>基础指标</span><span>→</span><span>比率指标</span></header>
<main>
  <svg viewBox="0 0 100 112" preserveAspectRatio="none" aria-hidden="true">
    <path data-from="orders" data-to="sales" d="M28 24H36"/>
    <path data-from="refunds" data-to="amount" d="M28 88H36"/>
    <path data-from="sales" data-to="ratio" d="M64 24C69 24 67 49 72 49"/>
    <path data-from="amount" data-to="ratio" d="M64 88C69 88 67 63 72 63"/>
  </svg>
  <button id="orders" data-note="订单明细的维度有成交日、店铺和渠道。">订单明细</button>
  <button id="sales" data-note="按成交日汇总已成交订单金额。">成交金额</button>
  <button id="refunds" data-note="退款明细的维度有退款日、店铺和退款原因。">退款明细</button>
  <button id="amount" data-note="按退款日汇总成功退款金额。">退款金额</button>
  <button id="ratio" data-note="同期退款金额 ÷ 成交金额。成交金额为零时不计算。">退款占比</button>
</main>
<output aria-live="polite"></output>
<script>
const nodes = document.querySelectorAll('button');
const edges = document.querySelectorAll('path');
function select(node) {
  const upstream = [], downstream = [];
  for (const other of nodes) other.setAttribute('aria-pressed', String(other === node));
  for (const edge of edges) {
    const {from, to} = edge.dataset;
    edge.classList.toggle('active', from === node.id || to === node.id);
    if (to === node.id) upstream.push(document.getElementById(from).textContent);
    if (from === node.id) downstream.push(document.getElementById(to).textContent);
  }
  const lines = [node.dataset.note];
  if (upstream.length) lines.push('直接上游　' + upstream.join('、'));
  if (downstream.length) lines.push('直接下游　' + downstream.join('、'));
  document.querySelector('output').textContent = lines.join('\n');
}
for (const node of nodes) node.addEventListener('click', () => select(node));
select(document.querySelector('#ratio'));
</script>
```

核对时，选择“退款金额”应同时突出“退款明细”和“退款占比”两条相邻连线。点“退款明细”后应看到退款日、店铺和退款原因。换成真实资产时按实际关系布局，换行或折叠会移动节点时，依据节点位置重算连线。

## 插图和海报

- 画一个主体时，先定轮廓和视点，再用遮挡、尺度、留白表现远近。把颜色和材质绑定到具体物件。海报可以像版画，产品说明可以像精细的剖面线稿。让主题决定画法。
- 需要用户读字时，先为标题和正文留出版面。将文字放在低细节区域，用 HTML 覆盖在插画上，字号随容器调整。需要对齐的短标注可以在 SVG 内完成。避免把大段正文画进 Canvas。
- 画流程时，按阅读方向布线，给箭头和分支写动词。窄屏可以换成纵向步骤。地理位置不精确时标注为示意图。
- 线条、图标、几何插图优先内联 SVG。装饰性画面可以裁边，精确图解用 `viewBox` 完整容纳标注，保留边距。大量粒子、逐帧绘制或像素处理再用 Canvas。为有意义的画面提供标题或文字描述。
- 需要真实照片、编辑原图或交付独立图片文件时，先确认有对应素材和工具。可用现有资料做构图预览，说明它的用途。不要把外链图片、虚构的文件地址或手写的大段 Base64 当作成品。

### 示例 · 给海岸放映会做一张复古海报

海报用落日衬出灯塔的轮廓，把片名留在左上角。时间和地点用了示例文案。

```iframe
<style>
body{margin:0;color:#103c43;background:#f7eacb;font:14px system-ui,sans-serif}
main{position:relative;isolation:isolate;min-height:clamp(220px,48vw,320px);box-sizing:border-box;padding:clamp(18px,min(6vw,7vh),44px);display:flex;flex-direction:column;justify-content:space-between}
svg{position:absolute;inset:0;width:100%;height:100%;z-index:-1}
h1{font:700 clamp(46px,12vw,86px)/1.1 "Songti SC",SimSun,serif;margin:10px 0}
header{letter-spacing:.12em}
footer{color:#fff6db;font-weight:550;line-height:1.6}
</style>
<main>
  <svg viewBox="0 0 720 420" preserveAspectRatio="xMaxYMid slice" role="img" aria-label="落日下的红白灯塔和层叠海浪">
    <circle cx="577" cy="151" r="87" fill="#ed6037"/>
    <path d="M0 258H720V420H0Z" fill="#509e96"/>
    <path d="M0 300Q130 265 282 303T540 303L720 270V420H0Z" fill="#1b7776"/>
    <path d="M0 334Q144 294 315 329T610 316L720 314V420H0Z" fill="#103c43"/>
    <path d="M720 230L648 244L622 230L556 250L536 273L473 294L720 331Z" fill="#103c43"/>
    <path d="M580 145H607L617 241L568 247Z" fill="#fff4d9"/>
    <path d="M576 181H611L613 202H574Z" fill="#ed6037"/>
    <path d="M572 145H615M579 142V120H607V142M594 118V103M592 163V173M591 217V232" fill="#ffd16f" stroke="#103c43" stroke-width="5"/>
    <path d="M572 120L594 107L615 120Z" fill="#103c43"/>
    <path d="M35 276H204M258 286H392M407 269H498M250 310H313" stroke="#ffedbf" stroke-width="3"/>
    <path d="M384 195q12 -4 22 6q4 -14 20 -16M421 219q8 -3 15 4q4 -9 13 -10" fill="none" stroke="#103c43" stroke-width="3"/>
  </svg>
  <header>海岸放映会<h1>潮声</h1></header>
  <footer>07.12　19:30　北岸灯塔草坪</footer>
</main>
```

预览前想象一下最窄的画幅。若主体可能被裁掉，改为完整缩放或调整构图。若日期或人物来自用户，按原文核对，避免把示例信息带入成品。
