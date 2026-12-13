import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

// The website must stay usable, and say what is wrong, when its calls are answered by a page instead of data.
describe('a website whose calls do not reach the Tellex server', () => {
  beforeEach(() => { vi.resetModules() })
  afterEach(() => { vi.unstubAllGlobals() })

  const answer = (body: string, status = 200) => vi.stubGlobal('fetch', vi.fn(async () => new Response(body, { status })))

  it('shows a clear message instead of failing on a missing field', async () => {
    answer('<!doctype html><html></html>')
    const { api, ApiError } = await import('./api')
    const e = await api.get('/v1/me').catch((x: unknown) => x)
    expect(e).toBeInstanceOf(ApiError)
    expect((e as InstanceType<typeof ApiError>).code).toBe('NO_SERVER')
  })

  it('treats an unreadable server answer as production, never an error', async () => {
    answer('<!doctype html><html></html>')
    const { serverInfo } = await import('./server')
    expect(await serverInfo()).toEqual({ testServer: false, codeOnScreen: false })
  })

  it('reads a test server', async () => {
    answer('{"testServer":true,"codeOnScreen":true}')
    const { serverInfo } = await import('./server')
    expect(await serverInfo()).toEqual({ testServer: true, codeOnScreen: true })
  })

  it('keeps empty answers working', async () => {
    answer('')
    const { api } = await import('./api')
    expect(await api.post('/v1/auth/logout')).toBeNull()
  })
})
