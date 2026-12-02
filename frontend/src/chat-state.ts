import type { Message, Run, RunEvent } from './chat-api'

const RUNNING = 'RUNNING', FAILED = 'FAILED', SUCCEEDED = 'SUCCEEDED'
const ASSISTANT = 'assistant', USER = 'user', TOOL = 'tool'
const STARTED = 'run.started', COMPLETED = 'run.completed', FAILURE = 'run.failed'
const DELTA = 'text.delta'
const TOOL_STARTED = 'tool.started', TOOL_FINISHED = 'tool.finished'

export function mergeRunSnapshot(current: Run[], incoming: Run[]): Run[] {
  const existing = new Map(current.map(run => [run.id, run]))
  const merged = incoming.map(run => {
    const local = existing.get(run.id)
    existing.delete(run.id)
    if (!local) return run
    // 活动快照不覆盖流式尾巴；终态快照是消息正文的最终来源。
    if (run.status === RUNNING && local.status !== RUNNING) return local
    const messages = run.status === RUNNING ? [...run.messages, ...local.messages.slice(run.messages.length)] : run.messages
    return { ...run, eventSeq: local.eventSeq, messages }
  })
  return [...merged, ...existing.values()]
}

export function applyRunEvent(history: Run[], event: RunEvent, question: string): Run[] {
  // 新一轮始终从当前提问开始，历史轮次保持原样。
  if (event.type === STARTED && !history.some(turn => turn.id === event.runId)) {
    return [...history, { id: event.runId, status: RUNNING,
      eventSeq: event.seq, messages: [{ role: USER, content: question, calls: [] }] }]
  }
  return history.map(turn => {
    // 重复、迟到的帧不能让状态倒退或再次拼接文字。
    if (turn.id !== event.runId || turn.status !== RUNNING || (turn.eventSeq ?? 0) >= event.seq) return turn
    const tracked = { ...turn, eventSeq: event.seq }
    if (event.type === FAILURE) {
      return { ...tracked, status: FAILED, failure: event.text ?? undefined }
    }
    const messages = [...turn.messages]
    const index = event.messageSeq
    const assistant: Message = messages[index] ?? { role: ASSISTANT, content: '', calls: [] }
    if (event.type === DELTA || event.type === COMPLETED) {
      messages[index] = { ...assistant, content: (event.type === DELTA ? assistant.content : '') + (event.text ?? '') }
    }
    if ((event.type === TOOL_STARTED || event.type === TOOL_FINISHED) && event.call) {
      const call = event.call
      if (!assistant.calls.some(old => old.id === call.id)) {
        messages[index] = { ...assistant, calls: [...assistant.calls, call] }
      }
      if (event.result) {
        // 工具结果的位置由当前助手消息及已写入的连续结果决定。
        let next = index + 1
        while (messages[next]?.role === TOOL) next++
        messages[next] = event.result
      }
    }
    return event.type === COMPLETED
      ? { ...tracked, messages, status: SUCCEEDED }
      : { ...tracked, messages }
  })
}
