# 页面设计与样式对比

## 定义设计目标

先抓住用户要判断的部分。首页看定位、主视觉和行动入口，列表看扫描效率，表单看输入顺序和出错后的修正，设计系统看同一规则在不同状态下的表现。只需要一个局部时，直接展示该模块及必要上下文。

- **已有界面改版**　保留关键文案、品牌元素、数据和操作语义。把“更高级”“更清爽”落到实际改变，例如缩短标题行宽、增加边距、强调主操作、统一金额对齐。若没有原图或原始布局，把假设说清楚。
- **从零设计**　用接近真实长度的内容建立版式。挑一个与主题相关的视觉特征，例如书店的封面、展览的日期或行程的路线，让它承担信息。工具型页面优先清晰、安静、紧凑。
- **比较方案**　保留相同文案、数据、选中项和视口。差异小且空间充裕时可并排展示，窄屏或差异较大时用切换控件。指出各方案适合什么任务。不要把两套桌面全页缩成读不清的缩略图。
- **交互原型**　只呈现能操作的入口，点击后给出本地状态变化。要呈现完整静态设计稿时，说明是静态稿。真实登录、购买、保存等动作只能在对应系统执行。
- **适配**　用 CSS 变量统一色彩、字号和间距。用 Flex、Grid、`minmax(0,1fr)` 与断点重排内容。检查中文长标题、英文长串和放大字体。页面避免横向溢出，明细表可在自己的区域横向滚动。桌面多列在窄屏重排，若列表和详情并排放不下，用点选后切换到详情并提供返回入口；不把详情堆在长列表末尾。

仅需要视觉对比时用一个紧凑的内嵌预览；完整页面也以关键任务为首屏，避免在有限高度内复制多级导航、筛选栏和重复卡片。使用本地 CSS 配色并显式设置背景和文字，不能依赖宿主注入的主题变量。

## 示例 · 同一份书单，做两种排版让我选

切换右上角的“书架”和“目录”，可以用同一组示例书目比较两种布局。书架方便按封面选书，目录方便扫读标题。

```iframe
<style>
*{box-sizing:border-box}
body{margin:0;padding:clamp(14px,min(4vw,6vh),30px);background:#f8f6ef;color:#212823;font:14px system-ui,sans-serif}
main{display:grid;grid-template-columns:1fr auto auto;align-items:center;gap:7px}
h1{font:700 clamp(19px,4vw,28px)/1.3 "Songti SC",SimSun,serif;margin:0}
label{cursor:pointer;padding:7px 2px;display:flex;align-items:center;gap:4px}
input{margin:0;accent-color:#185f46}
ul{grid-column:1/-1;display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:clamp(10px,3vw,24px);margin:10px 0 0;padding:16px 0 0;border-top:1px solid #cbcbbd;list-style:none}
li{display:grid;gap:6px;align-content:start}
main:has(#shelf:checked) li{width:100%;max-width:min(150px,36vh);justify-self:center}
i{display:block;aspect-ratio:4/5;width:100%;box-shadow:inset 4px 0 #0002,1px 3px 4px #342d181c;margin-bottom:4px}
li:nth-child(1) i{background:radial-gradient(circle at 50% 36%,#fce7b3 24%,transparent 25%),linear-gradient(165deg,#bb3e22 60%,#542727 60%)}
li:nth-child(2) i{background:repeating-radial-gradient(ellipse at 85% 100%,#254c43 0 9%,#afca91 9% 11%)}
li:nth-child(3) i{background:linear-gradient(60deg,transparent 48%,#ffd567 48% 57%,transparent 57%),linear-gradient(120deg,#293258 48%,#4e77b6 48%)}
small{color:#64655d}
main:has(#list:checked) ul{grid-template-columns:1fr;gap:0;padding:0}
main:has(#list:checked) li{grid-template-columns:min(12vh,36px) 1fr auto;align-items:center;gap:12px;padding:min(3vh,10px) 0;border-bottom:1px solid #dfded4}
main:has(#list:checked) i{margin:0}
</style>
<main>
  <h1>本周选读</h1>
  <label><input type="radio" name="layout" id="shelf" checked>书架</label>
  <label><input type="radio" name="layout" id="list">目录</label>
  <ul>
    <li><i></i><strong>日落之前</strong><small>散文集</small></li>
    <li><i></i><strong>林间回声</strong><small>自然笔记</small></li>
    <li><i></i><strong>蓝色航线</strong><small>旅行文学</small></li>
  </ul>
</main>
```

这里用同一个预览块容纳两种布局，靠单选框和 CSS 切换。切到目录再切回书架，书目及顺序应一致。若用户关心品牌风格，可把切换对象换成字体、色彩和图形语言，保留内容与布局。
