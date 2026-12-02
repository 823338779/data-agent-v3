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
  const body = responseBody(events.map(event => JSON.stringify(event) + '\n').join(''))
  const received = []
  assert.deepEqual(await readTurnStream(body, event => received.push(event)), turn)
  assert.deepEqual(received, events.slice(0, -1))
})

test('错误终止和缺少 done 的断流都不能当作提交成功', async () => {
  await assert.rejects(readTurnStream(responseBody('{"type":"error","data":"失败"}\n'), () => {}), /失败/)
  await assert.rejects(readTurnStream(responseBody('{"type":"delta","data":"半条"}\n'), () => {}), /提前结束/)
})
