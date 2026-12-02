/** 先解码 UTF-8 再按行拆事件；一次网络读取可能包含半个字符或多条事件。 */
export async function readTurnStream(body, onEvent) {
  const reader = body.pipeThrough(new TextDecoderStream()).getReader()
  let pending = ''
  try {
    while (true) {
      const { value, done } = await reader.read()
      if (done) throw new Error('连接提前结束，请重试以恢复本轮回复。')
      pending += value
      let boundary
      while ((boundary = pending.indexOf('\n')) !== -1) {
        const line = pending.slice(0, boundary).trim()
        pending = pending.slice(boundary + 1)
        if (!line) continue
        const event = JSON.parse(line)
        if (event.type === 'error') throw new Error(event.data)
        if (event.type === 'done') return event.data
        onEvent(event)
      }
    }
  } finally {
    await reader.cancel()
    reader.releaseLock()
  }
}
