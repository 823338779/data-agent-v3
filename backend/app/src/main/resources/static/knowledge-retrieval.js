const byId = id => document.getElementById(id);
const login = byId('login');
const workspace = byId('workspace');
const scope = byId('scope');
const query = byId('query');
const statusText = byId('status');
const errorText = byId('error');
const results = byId('results');
const list = byId('list');
const filters = byId('filters');

function showLogin() {
  byId('account').hidden = workspace.hidden = results.hidden = true;
  login.hidden = false;
  login.reset();
  scope.length = 1;
  query.value = '';
  list.replaceChildren();
  statusText.textContent = '';
}

async function request(path, body) {
  const options = { cache: 'no-store', headers: {} };
  if (body) {
    const csrf = await request('/api/auth/csrf');
    options.method = 'POST';
    options.headers[csrf.headerName] = csrf.token;
    if (body instanceof URLSearchParams) {
      options.body = body;
    } else {
      options.headers['Content-Type'] = 'application/json';
      options.body = JSON.stringify(body);
    }
  }
  const response = await fetch(path, options);
  if (response.status === 204) return;
  const data = response.headers.get('Content-Type')?.includes('json') ? await response.json() : {};
  if (!response.ok) {
    if (response.status === 401 && path !== '/api/auth/login') showLogin();
    if (response.status === 404) throw new Error('知识库服务未启用，请检查 RAG 配置。');
    throw new Error(data.message || '请求失败，请稍后重试。');
  }
  return data;
}

async function loadWorkspace() {
  errorText.textContent = '';
  try {
    const account = await request('/api/auth/me');
    byId('username').textContent = account.username;
    byId('account').hidden = false;
    login.hidden = true;
    const bases = await request('/api/knowledge-bases');
    for (const base of bases) scope.add(new Option(base.name, base.id));
    workspace.hidden = false;
    const hasDocuments = bases.some(base => base.documentCount > 0);
    byId('run').disabled = !hasDocuments;
    byId('guide').hidden = !hasDocuments;
    statusText.textContent = hasDocuments ? '' : '当前账号没有可检索的文档。请在工作台添加文档后刷新页面。';
    if (hasDocuments) query.focus();
  } catch (error) {
    statusText.textContent = '';
    if (login.hidden) errorText.textContent = error.message;
  }
}

login.onsubmit = async event => {
  event.preventDefault();
  const submit = login.querySelector('button');
  submit.disabled = true;
  errorText.textContent = '';
  try {
    await request('/api/auth/login', new URLSearchParams(new FormData(login)));
    login.reset();
    await loadWorkspace();
  } catch (error) {
    errorText.textContent = error.message;
  } finally {
    submit.disabled = false;
  }
};

byId('logout').onclick = async () => {
  try {
    await request('/api/auth/logout', new URLSearchParams());
    location.reload();
  } catch (error) {
    errorText.textContent = error.message;
  }
};

function number(value, places = 4) {
  return value == null ? '—' : value.toFixed(places);
}

function metric(cell, label, score, rank) {
  cell.dataset.label = label;
  cell.textContent = number(score);
  cell.setAttribute('aria-label', label + '，' + (score == null ? '未命中' : number(score)));
  if (score == null) {
    cell.classList.add('missing');
    return;
  }
  const caption = document.createElement('small');
  caption.textContent = rank == null ? '低于阈值' : '第 ' + rank + ' 名';
  cell.classList.toggle('low', rank == null);
  cell.append(caption);
}

function renderCandidate(item, index, report) {
  const row = byId('candidate').content.firstElementChild.cloneNode(true);
  const accepted = index < report.returnedCount;
  row.className = accepted ? 'accepted' : 'rejected';
  const heading = item.headingPath.split(' > ').pop() || item.documentTitle;
  row.querySelector('strong').textContent = heading;
  row.querySelector('.doc small').textContent =
    [item.knowledgeBaseName, item.documentTitle, '分块 ' + item.chunkId.split('#').pop()].join(' · ');
  metric(row.querySelector('.bm'), 'BM25', item.bm25Score, item.bm25Rank);
  metric(row.querySelector('.cosine'), '余弦相似度', item.cosineSimilarity, item.vectorRank);
  const rrf = row.querySelector('.rrf');
  rrf.dataset.label = 'RRF 得分';
  rrf.textContent = number(item.rrfScore, 6);
  const reason = item.rrfScore == null ? '未过阈值' : '排名靠后';
  row.querySelector('.outcome').textContent = accepted ? '召回第 ' + (index + 1) + ' 名' : reason;
  row.querySelector('.path').textContent = [item.headingPath || item.documentTitle, item.chunkId].join(' · ');
  const terms = [];
  if (item.bm25Rank != null) terms.push('1 / (' + report.bm25RrfK + ' + ' + item.bm25Rank + ')');
  if (item.vectorRank != null) terms.push('1 / (' + report.vectorRrfK + ' + ' + item.vectorRank + ')');
  const formula = terms.length ? 'RRF = ' + terms.join(' + ') + ' = ' + number(item.rrfScore, 6) : '两路均未入选，不参与融合';
  const vector = item.vectorScore == null ? '未进入向量候选' :
    '向量 _score ' + number(item.vectorScore, 6) + '，余弦相似度 ' + number(item.cosineSimilarity, 6);
  row.querySelector('.scores').textContent = vector + '　·　' + formula;
  row.querySelector('pre').textContent = item.content;
  return row;
}

function filterRows(group) {
  let visible = 0;
  for (const row of list.children) {
    row.hidden = group !== 'all' && !row.classList.contains(group);
    if (!row.hidden) visible++;
  }
  for (const button of filters.children) {
    button.setAttribute('aria-pressed', String(button.dataset.group === group));
  }
  byId('empty').hidden = visible > 0;
  byId('empty').textContent = group === 'accepted' ? '没有分块进入最终召回，可切换到全部候选查看原因。'
    : group === 'rejected' ? '没有未入选的候选分块。' : '没有找到候选分块，请检查文档的索引状态或更换检索范围。';
}

filters.onclick = event => {
  const button = event.target.closest('button');
  if (button) filterRows(button.dataset.group);
};

function render(report, text, elapsed) {
  const total = report.candidates.length;
  const counts = { all: total, accepted: report.returnedCount, rejected: total - report.returnedCount };
  for (const button of filters.children) {
    button.querySelector('span').textContent = counts[button.dataset.group];
  }
  const keywordHits = report.candidates.filter(item => item.bm25Rank != null).length;
  const vectorHits = report.candidates.filter(item => item.vectorRank != null).length;
  byId('summary').textContent = '在「' + scope.selectedOptions[0].text + '」检索“' + text + '”，BM25 达标 '
    + keywordHits + ' 条，向量达标 ' + vectorHits + ' 条，融合后返回 ' + report.returnedCount + ' 条（上限 ' + report.topK + ' 条）。';
  byId('elapsed').textContent = '耗时 ' + (elapsed / 1000).toFixed(2) + ' 秒';
  byId('bmMin').textContent = '≥ ' + report.bm25MinScore;
  byId('cosMin').textContent = '≥ ' + report.vectorMinSimilarity;
  byId('note').textContent = 'BM25 ≥ ' + report.bm25MinScore + '（前 ' + report.bm25TopK + '），余弦相似度 ≥ '
    + report.vectorMinSimilarity + '（前 ' + report.vectorTopK + '）。仅达标的排名计入 RRF（BM25 k = '
    + report.bm25RrfK + '，向量 k = ' + report.vectorRrfK
    + '）。横线表示该路无候选或没有融合分。展开分块可查看原文和计算过程。';
  list.replaceChildren(...report.candidates.map((item, i) => renderCandidate(item, i, report)));
  filterRows('all');
  results.hidden = false;
}

byId('search').onsubmit = async event => {
  event.preventDefault();
  const text = query.value.trim();
  if (!text) {
    query.focus();
    errorText.textContent = '请输入问题或关键词。';
    return;
  }
  const run = byId('run');
  errorText.textContent = '';
  statusText.textContent = '正在检索关键词和向量分数…';
  results.hidden = byId('guide').hidden = true;
  run.disabled = scope.disabled = query.disabled = byId('logout').disabled = true;
  run.querySelector('span').textContent = '检索中…';
  const start = performance.now();
  try {
    const report = await request('/api/knowledge-bases/retrieval-test', { query: text, knowledgeBaseId: scope.value || null });
    render(report, text, performance.now() - start);
  } catch (error) {
    errorText.textContent = error.message;
  } finally {
    run.disabled = scope.disabled = query.disabled = byId('logout').disabled = false;
    run.querySelector('span').textContent = '开始检索';
    statusText.textContent = '';
  }
};

loadWorkspace();
