import assert from 'node:assert/strict'
import test from 'node:test'
import { readTurnStream } from '../src/turn-stream.mjs'

// 每次只送一个字节，覆盖中文字符和 JSON 行横跨多个网络包的情况。
function responseBody(text) {
  return new ReadableStream({
    start(controller) {
      for (const byte of new TextEncoder().encode(text)) {
        controller.enqueue(Uint8Array.of(byte))
      }
      controller.close()
    },
  })
}

test('按顺序解码增量和工具事件，并返回已提交的轮次', async () => {
  const turn = { question: '几点？', answer: '东京', tools: [] }
  const events = [{ type: 'delta', data: '东' }, { type: 'tool', data: { id: '1' } },
    { type: 'delta', data: '京' }, { type: 'done', data: turn }]
  const body = responseBody(': heartbeat\r\n\r\n' + events.map((event, index) => {
    const newline = ['\r\n', '\r', '\n', '\r\n'][index]
    return ['event: ' + event.type, 'data: ' + JSON.stringify(event.data), '', ''].join(newline)
  }).join(''))
  const received = []
  assert.deepEqual(await readTurnStream(body, event => received.push(event)), turn)
  assert.deepEqual(received, events.slice(0, -1))
})

test('错误终止和缺少 done 的断流都不能当作提交成功', async () => {
  await assert.rejects(readTurnStream(responseBody('event: error\ndata: "失败"\n\n'), () => {}), /失败/)
  await assert.rejects(readTurnStream(responseBody('event: delta\ndata: "半条"\n\nevent: done\ndata: {}\n'), () => {}), /提前结束/)
})

test('合并多行 data，并保留 JSON 内的空格与换行', async () => {
  const body = responseBody('event: done\ndata: {\ndata: "answer":"  第一行\\n第二行  "}\n\n')
  assert.deepEqual(await readTurnStream(body, () => {}), { answer: '  第一行\n第二行  ' })
})
