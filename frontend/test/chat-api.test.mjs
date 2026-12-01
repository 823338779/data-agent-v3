import test from 'node:test'
import assert from 'node:assert/strict'
import { readEvents } from '../src/chat-api.ts'
import * as chat from '../src/chat-api.ts'

test('新建会话读取环境目录并在创建请求中绑定所选环境', async context => {
  const selected = 'e85e0ab9-47fc-4511-866f-08bf44f65fc4'
  const options = [{environmentId: selected, name: '华东销售'}]
  const requests = []
  const signal = new AbortController().signal
  context.mock.method(globalThis, 'fetch', async (url, init) => {
    assert.equal(init.signal, signal)
    requests.push([url, init.method ?? 'GET', init.body && JSON.parse(init.body)])
    return Response.json(url === '/api/environments' ? options : {sessionId: 's'})
  })
  assert.deepEqual(await chat.listEnvironments(signal), options)
  assert.equal(await chat.createSession(selected, signal), 's')
  assert.deepEqual(requests, [
    ['/api/environments', 'GET', undefined],
    ['/api/sessions', 'POST', {environmentId: selected}],
  ])
})

test('建模会话使用分支端点并可重用同一创建请求键', async context => {
  const requests = []
  context.mock.method(globalThis, 'fetch', async (url, init) => {
    requests.push([url, init.body && JSON.parse(init.body)])
    return Response.json(init.method === 'POST' ? {sessionId:'model-1'} : {branches:['dbt-dev']})
  })
  assert.deepEqual(await chat.listModelingBranches(), ['dbt-dev'])
  await chat.createModelingSession('dbt-dev','same-id')
  await chat.createModelingSession('dbt-dev','same-id')
  assert.deepEqual(requests[1], requests[2])
  assert.deepEqual(requests[1][1], {mode:'MODELING',baseBranch:'dbt-dev',clientRequestId:'same-id'})
  assert.equal(requests[0][0], '/api/modeling/branches')
})

test('未选择环境时不能提交会话创建请求', async context => {
  let posts = 0
  context.mock.method(globalThis, 'fetch', async () => {
    posts++
    return Response.json({sessionId: 's'})
  })
  await assert.rejects(chat.createSession(''), /环境/)
  assert.equal(posts, 0)
})

test('在中文 UTF-8 字符和 CRLF 帧边界中间切分仍可解码', async () => {
  const raw = 'event:text.delta\r\ndata:{"seq":1,"text":"时间"}\r\n\r\nevent:run.completed\ndata:{"seq":2,"text":"完成"}\n\n'
  const bytes = new TextEncoder().encode(raw)
  const stream = new ReadableStream({start(controller) {
    for (const byte of bytes) controller.enqueue(Uint8Array.of(byte))
    controller.close()
  }})
  const received = []
  await readEvents(stream, event => received.push(event))
  assert.deepEqual(received.map(({type, seq, text}) => [type, seq, text]), [
    ['text.delta', 1, '时间'], ['run.completed', 2, '完成'],
  ])
})

test('提交连接中断且首次快照失败时持续恢复，只发送一次 POST', async context => {
  const methods = []
  const statuses = []
  let reads = 0
  context.mock.method(globalThis, 'fetch', async (_url, options) => {
    methods.push(options?.method ?? 'GET')
    if (options?.method === 'POST') {
      const stream = new ReadableStream({ pull(controller) { controller.error(new TypeError('offline')) } })
      return new Response(stream)
    }
    if (++reads === 1) throw new TypeError('offline')
    const active = reads === 2
    return Response.json({ sessionId: 's', activeRunId: active ? 'r' : null,
      runs: [{id: 'r', status: active ? 'RUNNING' : 'SUCCEEDED', messages: []}] })
  })
  await assert.rejects(chat.runAndRestore('s', 'hello', () => {}, state => statuses.push(state.runs[0].status), () => {}), /offline/)
  assert.deepEqual(methods, ['POST', 'GET', 'GET', 'GET'])
  assert.deepEqual(statuses, ['RUNNING', 'SUCCEEDED'])
})

test('补充网络失败后重试仍发送原 Run 和 UUID', async context => {
  const input = {clientMessageId: 'same-id', message: '也给我北京时间'}
  const sent = []
  context.mock.method(globalThis, 'fetch', async (url, options) => {
    sent.push([url, options.method, JSON.parse(options.body)])
    if (sent.length === 1) throw new TypeError('offline')
    return Response.json({runId: 'old-run', ...input, runStatus: 'SUCCEEDED', messageSeq: 2})
  })
  await assert.rejects(chat.submitSteer('s', 'old-run', input), /offline/)
  assert.equal((await chat.submitSteer('s', 'old-run', input)).messageSeq, 2)
  assert.deepEqual(sent, Array(2).fill(['/api/sessions/s/runs/old-run/steers', 'POST', input]))
})
