/**
 * What a key serves: the news summaries, the assistant's free Gemini keys, the assistant's paid OpenRouter key, or the
 * same OpenRouter key as the news summaries' backup, counted apart since it spends the credit on other work.
 */
export type KeyGroup = "news" | "chat" | "openrouter" | "news_backup";

/**
 * What the last call through a key showed. UNUSED: no call and no check since the service started. IN_USE: it answered
 * a real call in the last {@link IN_USE_WINDOW_MS}, so it is the key doing the work. OK: it works, by an older answer or
 * a check, but is standing by. RATE_LIMITED: the provider asked to wait (429), it works again later. REFUSED: the
 * provider refuses the key itself (deleted, blocked, out of credit), so an operator has to replace it.
 */
export type KeyState = "UNUSED" | "IN_USE" | "OK" | "RATE_LIMITED" | "REFUSED";

/** How recent an answer keeps a key IN_USE: the news summaries run every five minutes. */
export const IN_USE_WINDOW_MS = 15 * 60_000;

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

/** How a provider checks its own keys without a model call, so a broken key shows before it is needed. */
export type KeyCheck = () => Promise<void>;

/** How often the keys are checked at most: the administration page reads them every minute while it is open. */
export const KEY_CHECK_EVERY_MS = 60_000;

/** How long one key check may take: the administration page waits for it. */
export const KEY_CHECK_TIMEOUT_MS = 5_000;

/**
 * The state of every key the providers hold, kept in memory since the service started: the administration page shows
 * which key answers, which one waits out a limit and which one has to be replaced. A key's id is its group and its
 * last four characters, stable when keys are added or reordered, which is what the backend counts each call against.
 * The same key in two groups is two entries, since each group spends it on other work.
 *
 * The providers also leave here how to check their keys without spending a token; the checks run at start and when the
 * page asks, at most once a minute, so a key that was never needed still shows whether it works.
 */
export class KeyLedger {
  private readonly entries = new Map<string, Entry>();
  private readonly checks: KeyCheck[] = [];
  private lastCheckAt = Number.NEGATIVE_INFINITY;
  private running: Promise<void> | undefined;

  constructor(
    private readonly now: () => Date = () => new Date(),
    private readonly checkEveryMs: number = KEY_CHECK_EVERY_MS,
  ) {}

  /** Adds how a provider checks its keys; {@link checkIfDue} runs it. */
  addCheck(check: KeyCheck): void {
    this.checks.push(check);
  }

  /**
   * Checks every key, unless the last check began less than the interval ago; a caller meanwhile waits for the check in
   * flight. A check that fails says nothing about the key and changes nothing.
   */
  checkIfDue(): Promise<void> {
    if (this.running !== undefined) {
      return this.running;
    }
    const at = this.now().getTime();
    if (at - this.lastCheckAt < this.checkEveryMs) {
      return Promise.resolve();
    }
    this.lastCheckAt = at;
    this.running = Promise.allSettled(this.checks.map((check) => check())).then(() => {
      this.running = undefined;
    });
    return this.running;
  }

  /**
   * A check showed the provider accepts the key: an unused key is working. A known limit or refusal is kept, since a key
   * that is valid may still be out of credit or quota, which only a real call shows.
   */
  verified(id: string): void {
    const entry = this.entries.get(id);
    if (entry !== undefined && entry.status.state === "UNUSED") {
      entry.status.state = "OK";
    }
  }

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

  /** Every key, in the order they were added, as copies; a working key that answered lately is IN_USE. */
  list(): KeyStatus[] {
    const now = this.now().getTime();
    return [...this.entries.values()].map((entry) => {
      const status = { ...entry.status };
      if (
        status.state === "OK" &&
        status.lastUsedAt !== null &&
        now - Date.parse(status.lastUsedAt) < IN_USE_WINDOW_MS
      ) {
        status.state = "IN_USE";
      }
      return status;
    });
  }
}
