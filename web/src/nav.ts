/**
 * Where to go after signing in: only a page of this site. Parsed the way the browser will parse it, so tricks like
 * "/\\evil.example" or "/%09/evil.example" (which browsers turn into another site) fall back to the home page.
 */
export function safeNext(raw: string | undefined, origin: string = window.location.origin): string {
  if (!raw || !raw.startsWith('/') || raw.length > 500) return '/'
  try {
    const u = new URL(raw, origin)
    if (u.origin !== origin || !/^\/[A-Za-z0-9/_\-.]*$/.test(u.pathname)) return '/'
    return u.pathname + u.search + u.hash
  } catch {
    return '/'
  }
}
