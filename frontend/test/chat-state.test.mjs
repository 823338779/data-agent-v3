import test from 'node:test'
import assert from 'node:assert/strict'
import { applyRunEvent, mergeRunSnapshot } from '../src/chat-state.ts'

const event = (type, seq, fields = {}) => ({type, seq, runId: 'r', messageSeq: 1, text: null,
  call: null, result: null, ...fields})
const question = {role: 'user', content: '问题', calls: []}
const answer = {role: 'assistant', content: '回答', calls: []}

test('同一轮的增量只拼接一次，完成后下一次提问开启新轮', () => {
  let history = applyRunEvent([], event('run.started', 1), question.content)
  const delta = event('text.delta', 2, {text: '回'})
  history = applyRunEvent(history, delta, '')
  history = applyRunEvent(history, delta, '')
  history = applyRunEvent(history, event('text.delta', 3, {text: '答'}), '')
  assert.deepEqual(history[0].messages, [question, answer])
  history = applyRunEvent(history, event('run.completed', 4, {text: answer.content}), '')
  const finished = history[0]
  assert.equal(finished.status, 'SUCCEEDED')
  assert.deepEqual(finished.messages, [question, answer])
  history = applyRunEvent(history, event('text.delta', 5, {text: '迟到的帧'}), '')
  history = applyRunEvent(history, event('run.started', 1, {runId: 'next'}), '追问')
  assert.equal(history[0], finished)
  assert.equal(history[1].status, 'RUNNING')
  assert.deepEqual(history[1].messages, [{...question, content: '追问'}])
})

test('工具回执按调用 ID 保留在历史中，中断后保留已收到的内容', () => {
  const call = {id: 'c', name: 'current_time', arguments: '{}'}
  const result = {role: 'tool', content: '12:00', toolCallId: call.id, calls: [], success: true}
  let history = applyRunEvent([], event('run.started', 1), question.content)
  history = applyRunEvent(history, event('tool.started', 2, {call}), '')
  history = applyRunEvent(history, event('tool.finished', 3, {call, result}), '')
  history = applyRunEvent(history, event('text.delta', 4, {messageSeq: 3, text: answer.content}), '')
  history = applyRunEvent(history, event('run.failed', 5, {text: '运行中断'}), '')
  assert.deepEqual(history[0].messages, [question, {...answer, content: '', calls: [call]}, result, answer])
  assert.equal(history[0].status, 'FAILED')
  assert.equal(history[0].failure, '运行中断')
})

test('活动快照保留未落库的增量，终态以服务端记录为准', () => {
  const active = {id: 'r', status: 'RUNNING', messages: [question]}
  const local = {...active, messages: [question, answer]}
  assert.deepEqual(mergeRunSnapshot([local], [active])[0].messages, [question, answer])
  const finished = {...active, status: 'FAILED'}
  assert.deepEqual(mergeRunSnapshot([local], [finished])[0].messages, [question])
  assert.equal(mergeRunSnapshot([finished], [active])[0], finished)
})
