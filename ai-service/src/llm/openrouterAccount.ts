import { OPENROUTER_BASE_URL } from "./openrouter.js";

/**
 * The credit behind the OpenRouter key, in US dollars (one OpenRouter credit is one dollar). The account's figures are
 * null when OpenRouter refuses them, as it does for a key of an organization that an administrator did not create;
 * the key's figures are null when the key has no spending limit or the call failed.
 */
export interface OpenRouterBalance {
  /** Everything ever bought for the account. */
  totalCredits: number | null;
  /** Everything ever spent by the account, every key together. */
  totalUsage: number | null;
  /** What this key may spend, or null without a limit. */
  keyLimit: number | null;
  keyLimitRemaining: number | null;
  /** When the limit starts again: daily, weekly or monthly; null when it never does. */
  keyLimitReset: string | null;
  /** What this key has spent: ever, today (UTC), this month (UTC). */
  keyUsage: number | null;
  keyUsageDaily: number | null;
  keyUsageMonthly: number | null;
  /** When the key stops working, or null when it does not expire. */
  keyExpiresAt: string | null;
}

export interface OpenRouterAccountOptions {
  apiKey: string;
  baseUrl?: string;
  timeoutMs?: number;
  /** How long one reading is reused: OpenRouter limits these reads per address. Default 30 s. */
  cacheMs?: number;
  fetch?: typeof fetch;
  now?: () => number;
}

/**
 * The balance of the assistant's OpenRouter key, read from `GET /credits` (the account) and `GET /key` (the key
 * itself) at once. Either may fail alone, and what the other said is still returned; the reading is kept a short time,
 * so a page opened by several administrators reads OpenRouter once.
 */
export class OpenRouterAccount {
  private readonly baseUrl: string;
  private readonly fetchFn: typeof fetch;
  private readonly now: () => number;
  private cached: { at: number; balance: Promise<OpenRouterBalance> } | undefined;

  constructor(private readonly options: OpenRouterAccountOptions) {
    this.baseUrl = (options.baseUrl ?? OPENROUTER_BASE_URL).replace(/\/+$/, "");
    this.fetchFn = options.fetch ?? fetch;
    this.now = options.now ?? Date.now;
  }

  balance(): Promise<OpenRouterBalance> {
    const at = this.now();
    if (this.cached === undefined || at - this.cached.at >= (this.options.cacheMs ?? 30_000)) {
      this.cached = { at, balance: this.read() };
    }
    return this.cached.balance;
  }

  private async read(): Promise<OpenRouterBalance> {
    const [credits, key] = await Promise.all([this.data("/credits"), this.data("/key")]);
    return {
      totalCredits: numberOf(credits, "total_credits"),
      totalUsage: numberOf(credits, "total_usage"),
      keyLimit: numberOf(key, "limit"),
      keyLimitRemaining: numberOf(key, "limit_remaining"),
      keyLimitReset: textOf(key, "limit_reset"),
      keyUsage: numberOf(key, "usage"),
      keyUsageDaily: numberOf(key, "usage_daily"),
      keyUsageMonthly: numberOf(key, "usage_monthly"),
      keyExpiresAt: textOf(key, "expires_at"),
    };
  }

  /** The `data` object of one answer, or undefined when the call failed in any way. */
  private async data(path: string): Promise<Record<string, unknown> | undefined> {
    try {
      const response = await this.fetchFn(`${this.baseUrl}${path}`, {
        headers: { authorization: `Bearer ${this.options.apiKey}` },
        signal: AbortSignal.timeout(this.options.timeoutMs ?? 10_000),
      });
      if (!response.ok) {
        return undefined;
      }
      const payload = (await response.json()) as { data?: unknown };
      return typeof payload.data === "object" && payload.data !== null
        ? (payload.data as Record<string, unknown>)
        : undefined;
    } catch {
      return undefined;
    }
  }
}

function numberOf(data: Record<string, unknown> | undefined, field: string): number | null {
  const value = data?.[field];
  return typeof value === "number" && Number.isFinite(value) ? value : null;
}

function textOf(data: Record<string, unknown> | undefined, field: string): string | null {
  const value = data?.[field];
  return typeof value === "string" && value.length > 0 ? value : null;
}
