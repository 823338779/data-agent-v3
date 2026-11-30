import assert from 'node:assert/strict'
import test from 'node:test'
import { binding, bindPlatform, currentSession } from '../src/account-api.ts'

test('writes a credential once with CSRF and reads metadata separately', async context => {
  const token = 'mpat_fixture'
  const view = { state: 'CONNECTED', version: 1, subject: 'reader' }
  const requests = []
  context.mock.method(globalThis, 'fetch', async (url, init) => {
    requests.push([url, init])
    return Response.json(url === '/api/auth/session' ? { authenticated: true, csrfToken: 'csrf-fixture' } : view)
  })
  await currentSession()
  assert.deepEqual(await bindPlatform(token, 0), view)
  assert.deepEqual(await binding(), view)
  assert.equal(new Headers(requests[1][1].headers).get('X-CSRF-TOKEN'), 'csrf-fixture')
  assert.deepEqual(JSON.parse(requests[1][1].body), { token, expectedVersion: 0 })
  assert.equal(requests[2][1].body, undefined)
})

test('refreshes stale CSRF without replaying the submitted credential', async context => {
  const requests = []
  let sessions = 0
  context.mock.method(globalThis, 'fetch', async (url, init) => {
    requests.push([url, init.method ?? 'GET', new Headers(init.headers).get('X-CSRF-TOKEN')])
    if (url === '/api/auth/session') return Response.json({ authenticated: true, csrfToken: `csrf-${++sessions}` })
    if (requests.length === 2) return new Response(null, { status: 403 })
    return Response.json({ state: 'CONNECTED', version: 1 })
  })
  await currentSession()
  await assert.rejects(bindPlatform('mpat_fixture', 0))
  assert.deepEqual(requests.map(row => row.slice(0, 2)), [
    ['/api/auth/session', 'GET'], ['/api/account/platform-binding', 'PUT'], ['/api/auth/session', 'GET'],
  ])
  await bindPlatform('mpat_fixture', 0)
  assert.equal(requests[3][2], 'csrf-2')
})
