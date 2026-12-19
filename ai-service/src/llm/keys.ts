/**
 * What a key serves: the news summaries, the assistant's free Gemini keys, the assistant's paid OpenRouter key, or the
 * same OpenRouter key as the news summaries' backup, counted apart since it spends the credit on other work.
 */
export type KeyGroup = "news" | "chat" | "openrouter" | "news_backup";

/**
 * What the last call through a key showed. UNUSED: no call since the service started. OK: it answered. RATE_LIMITED:
 * the provider asked to wait (429), it works again later. REFUSED: the provider refuses the key itself (deleted,
 * blocked, out of credit), so an operator has to replace it.
 */
export type KeyState = "UNUSED" | "OK" | "RATE_LIMITED" | "REFUSED";

/** One key as the administrator may see it: never the key, only its last four characters. */
export interface KeyStatus {
  id: string;
  group: KeyGroup;
  /** The key's last four characters. */
  last4: string;
  state: KeyState;
  lastUsedAt: string | null;
  lastErrorAt: string | null;
  /** The HTTP status of the last failure, or the kind of failure when there was none (TIMEOUT, UNAVAILABLE ...). */
  lastError: string | null;
}

interface Entry {
  status: KeyStatus;
}

/**
 * The state of every key the providers hold, kept in memory since the service started: the administration page shows
 * which key answers, which one waits out a limit and which one has to be replaced. A key's id is its group and its
 * last four characters, stable when keys are added or reordered, which is what the backend counts each call against.
 * The same key in two groups is two entries, since each group spends it on other work.
 */
export class KeyLedger {
  private readonly entries = new Map<string, Entry>();

  constructor(private readonly now: () => Date = () => new Date()) {}

  /** Adds a key and returns its id; a second key of the group with the same last characters gets a number. */
  register(group: KeyGroup, key: string): string {
    const last4 = key.slice(-4);
    const base = `${group}:${last4}`;
    let id = base;
    for (let n = 2; this.entries.has(id); n++) {
      id = `${base}-${n}`;
    }
    this.entries.set(id, {
      status: { id, group, last4, state: "UNUSED", lastUsedAt: null, lastErrorAt: null, lastError: null },
    });
    return id;
  }

  /** The key answered. */
  answered(id: string): void {
    const entry = this.entries.get(id);
    if (entry !== undefined) {
      entry.status.state = "OK";
      entry.status.lastUsedAt = this.now().toISOString();
    }
  }

  /**
   * A call through the key failed. Only a limit or a refusal says something about the key and changes its state; any
   * other failure is kept as the last error, the state left as it was.
   */
  failed(id: string, error: string, state?: "RATE_LIMITED" | "REFUSED"): void {
    const entry = this.entries.get(id);
    if (entry !== undefined) {
      entry.status.lastErrorAt = this.now().toISOString();
      entry.status.lastError = error;
      if (state !== undefined) {
        entry.status.state = state;
      }
    }
  }

  /** Every key, in the order they were added, as copies. */
  list(): KeyStatus[] {
    return [...this.entries.values()].map((entry) => ({ ...entry.status }));
  }
}
