/** 浏览器通过 POST 建立 SSE，按空行派发完整事件。 */
export async function readTurnStream(body, onEvent) {
  const reader = body.pipeThrough(new TextDecoderStream()).getReader()
  let pending = ''
  let endedWithCR = false
  try {
    while (true) {
      const { value, done } = await reader.read()
      if (done) throw new Error('连接提前结束，请重试以恢复本轮回复。')
      // CRLF 可能横跨两次读取，同时兼容 SSE 允许的单独 CR 和 LF。
      const chunk = endedWithCR && value.startsWith('\n') ? value.slice(1) : value
      endedWithCR = value.endsWith('\r')
      pending += chunk.replace(/\r\n?/g, '\n')
      let boundary
      while ((boundary = pending.indexOf('\n\n')) !== -1) {
        const frame = pending.slice(0, boundary)
        pending = pending.slice(boundary + 2)
        let type = 'message'
        const data = []
        for (const line of frame.split('\n')) {
          const colon = line.indexOf(':')
          const field = colon < 0 ? line : line.slice(0, colon)
          const content = colon < 0 ? '' : line.slice(colon + 1).replace(/^ /, '')
          if (field === 'event') type = content
          if (field === 'data') data.push(content)
        }
        // 注释、心跳和空帧没有 data；多行 data 按 SSE 规则拼接。
        if (!data.length) continue
        const event = { type, data: JSON.parse(data.join('\n')) }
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
