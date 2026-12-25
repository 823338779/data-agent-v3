# 在预览内完成一次有用的操作

先写清楚用户能改变什么、系统如何响应、用户从中能判断什么。只做支撑这条路径的控件。初始状态直接演示一个有效结果，用户无需先填一整张表。

## 按任务选择反馈

- **试算与配置**　给参数写清单位、初值、取值范围和计算规则。连续探索用滑块，输入精确数值用数字框。允许反复修改并回到初始状态。分清事实、用户输入和假设，展示临界值的变化。
- **搭配与编辑**　颜色、字号、间距、文案或产品选项改变后，直接更新同一件作品。若需要把方案交给 Agent，展示可选择复制的参数摘要，由用户发回聊天。
- **筛选与表单**　给出可清除的条件、无结果提示和修正方式。局部校验用原生约束和就近的具体提示。不索要密码、令牌等敏感输入。模拟操作明确标为“本地试填”或“模拟结果”。
- **教学、推演与小测**　一步只改变一个关键因素，标出当前步骤、累计影响和理由。允许暂停、重试或回看。答案揭晓后解释推导过程。
- **动态演示**　用 CSS 处理简单过渡，连续绘制用 `requestAnimationFrame` 和时间差。提供暂停或重播，停止时取消循环。对 `prefers-reduced-motion: reduce` 提供静态关键帧或手动步进。

## 让状态可预测

采用原生 `button`、`label`、`input`、`select` 等。脚本放在元素后，用事件监听把输入映射到同一份状态，统一更新画面、数值和可读提示。保留键盘焦点和当前选择，重要结果可用 `output` 或 `aria-live="polite"`。不依赖鼠标悬停、拖拽或颜色作为唯一操作方式。默认展示一组主要控件，次要参数按需展开；将输入、反馈和主要结果放在相邻位置。步骤过多时在同一区域切换，不创建固定高度的内部滚动列表。

## 示例 · 做一张能改活动名称、按人数算总价的夜游票

改活动名称就能看到新票面，拖动人数可以按每人 36 元试算总价。预览在本地运行，不会提交订单。

```iframe
<style>
*{box-sizing:border-box}
body{margin:0;background:#f4f3f8;color:#211e36;font:14px system-ui,sans-serif}
main{display:grid;grid-template-columns:1.2fr 1fr;gap:24px;align-items:center;align-content:center;padding:clamp(14px,4vw,28px)}
article{position:relative;isolation:isolate;overflow:hidden;background:#31216e;color:white;padding:20px;border-radius:12px}
article::before{content:"";position:absolute;z-index:-1;right:-44px;top:-58px;width:160px;height:160px;border-radius:50%;background:repeating-conic-gradient(#b9a2ff55 0 6deg,transparent 6deg 12deg)}
small{color:#e3fa8c;letter-spacing:.12em}
h1{font-size:clamp(22px,5vw,34px);line-height:1.2;margin:18px 0;overflow-wrap:anywhere}
output{display:block;border-top:1px dashed #c4b1f0;padding-top:12px;font-weight:bold;font-variant-numeric:tabular-nums}
section,label{display:grid;gap:7px}
section{gap:14px;min-width:0}
input,button{font:inherit;accent-color:#5430ac}
input{width:100%;min-width:0;margin:0}
input[type=text],button{padding:8px;border-radius:6px;border:1px solid #ada8c3}
button{cursor:pointer;color:white;background:#332568;border:none}
@media(max-width:500px){
  main{grid-template-columns:1fr;gap:10px;padding:12px}
  article{padding:12px}h1{margin:8px 0}
  section{grid-template-columns:minmax(0,1fr) auto;align-items:center;gap:10px}
  label:first-child{grid-column:1/-1;display:flex;align-items:center;white-space:nowrap}
  input[type=text]{flex:1;width:0}
}
</style>
<main>
  <article><small>票样预览 · 模拟价格</small><h1></h1><output for="count"></output></article>
  <section>
    <label>活动名称<input id="title" type="text" value="星空夜游" maxlength="20"></label>
    <label>人数 · 每人 36 元<input id="count" type="range" min="1" max="8" value="2"></label>
    <button type="button">恢复初始值</button>
  </section>
</main>
<script>
const title = document.querySelector('#title');
const count = document.querySelector('#count');
function render() {
  document.querySelector('h1').textContent = title.value.trim() || '未命名活动';
  document.querySelector('output').textContent = count.value + ' 人　合计 ¥' + 36 * Number(count.value);
}
title.addEventListener('input', render);
count.addEventListener('input', render);
document.querySelector('button').addEventListener('click', () => {
  title.value = title.defaultValue;
  count.value = count.defaultValue;
  render();
});
render();
</script>
```

核对空标题、最长标题、1 人和 8 人，以及重置后的票面与 72 元合计。输入内容始终作为文字呈现，用户若要真正订票，需要另行通过可用的业务渠道完成。
