/**
 * Best-effort read of the wallet JWT roles claim for UI affordances only.
 * The wallet-service @PreAuthorize checks remain the security boundary.
 * Returns null when the token is absent, malformed or has no roles claim;
 * callers must treat null as "no actions" rather than granting default access.
 */
export function decodeWalletRoles(jwt: string): string[] | null {
  if (!jwt) return null;
  const parts = jwt.split(".");
  if (parts.length < 2) return null;
  try {
    const base64 = parts[1].replace(/-/g, "+").replace(/_/g, "/");
    const padded = base64.padEnd(Math.ceil(base64.length / 4) * 4, "=");
    const payload = JSON.parse(atob(padded)) as { roles?: unknown; role?: unknown };
    const raw = payload.roles ?? payload.role;
    let roles: string[];
    if (Array.isArray(raw)) {
      roles = raw.filter((r): r is string => typeof r === "string");
    } else if (typeof raw === "string") {
      roles = raw.split(",");
    } else {
      return null;
    }
    const normalized = roles
      .map((r) =>
        r
          .trim()
          .replace(/^ROLE_/i, "")
          .toUpperCase(),
      )
      .filter(Boolean);
    return normalized.length > 0 ? Array.from(new Set(normalized)) : null;
  } catch {
    return null;
  }
}
