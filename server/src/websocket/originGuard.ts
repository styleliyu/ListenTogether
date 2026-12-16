export function isAllowedWsOrigin(
  originHeader: string | undefined,
  hostHeader: string | undefined,
  corsOrigin: string
): boolean {
  if (!originHeader) return true
  const origin = originHeader.trim()
  if (!origin) return true
  if (corsOrigin === "*") return true

  let parsedOrigin: URL
  try {
    parsedOrigin = new URL(origin)
  } catch {
    return false
  }

  if (hostHeader && parsedOrigin.host.toLowerCase() === hostHeader.trim().toLowerCase()) {
    return true
  }

  const allowedList = corsOrigin.split(",").map(s => s.trim()).filter(Boolean)
  for (const allowed of allowedList) {
    if (allowed === "*") return true
    if (allowed.toLowerCase() === origin.toLowerCase()) return true
    try {
      if (new URL(allowed).origin.toLowerCase() === parsedOrigin.origin.toLowerCase()) return true
    } catch {}
  }
  return false
}
