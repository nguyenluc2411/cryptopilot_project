import {
  LlmError,
  type ChatRequest,
  type GenerateRequest,
  type GenerateResult,
  type LlmProvider,
} from "./provider.js";
import { KEY_CHECK_TIMEOUT_MS, type KeyGroup, type KeyLedger } from "./keys.js";

export const GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta";

export type GeminiThinkingLevel = "minimal" | "low" | "medium" | "high";

export interface GeminiOptions {
  apiKeys: readonly string[];
  baseUrl?: string;
  timeoutMs: number;
  /** Sent as generationConfig.thinkingConfig.thinkingLevel (Gemini 3 models); omitted when not set. */
  thinkingLevel?: GeminiThinkingLevel;
  /** False when another provider stands behind this one: the time of the retry is worth more there. Default true. */
  retry?: boolean;
  /** How long to wait before the one retry of a server error or a timeout. */
  retryDelayMs?: number;
  fetch?: typeof fetch;
  sleep?: (ms: number) => Promise<void>;
  /** Told of every key the provider refuses, so an operator replaces it; only the key's last characters are named. */
  warn?: (message: string) => void;
  /** Where each call's outcome is kept per key, under `group`, for the administration page. */
  ledger?: KeyLedger;
  group?: KeyGroup;
}

interface GeminiPart {
  text?: string;
  thought?: boolean;
}

interface GeminiResponse {
  candidates?: { content?: { parts?: GeminiPart[] }; finishReason?: string }[];
  usageMetadata?: { promptTokenCount?: number; candidatesTokenCount?: number; thoughtsTokenCount?: number };
}

/** The provider refuses the key, not the request: the same request may pass with another key. */
class KeyRefusedError extends LlmError {
  constructor(
    readonly status: number,
    message: string,
  ) {
    super("REJECTED", message);
  }
}

/** A failure as the key ledger keeps it: the HTTP status when it had one, else the kind. */
function errorName(error: LlmError): string {
  if (error instanceof KeyRefusedError) {
    return String(error.status);
  }
  return error.kind === "RATE_LIMITED" ? "429" : error.kind;
}

/**
 * Whether a failure says the keys could not answer rather than that the request is at fault: every key rate limited or
 * refused, or Gemini down or too slow. Only then may the news summaries' paid backup be asked; a request Gemini refused
 * or answered badly would fare no better there.
 */
export function keysCannotAnswer(error: LlmError): boolean {
  return error.retryable || error instanceof KeyRefusedError;
}

/**
 * Google Gemini over its REST API (`models/{model}:generateContent`).
 *
 * The key travels in the `x-goog-api-key` header, never in the address, so it cannot end up in an access log or an
 * error message. A 429 moves to the next key, each key tried once per request: free-tier quotas are per project. So
 * does a key that is deleted, blocked or out of credit, which would otherwise stop the work the other keys can do. A
 * server error, a timeout or a lost connection is retried once after a short pause (TECHNICAL_DESIGN 7.14: one retry
 * on 429/5xx), unless `retry` is off. Any other refusal is final: the same request would be refused again.
 */
export class GeminiProvider implements LlmProvider {
  readonly name = "gemini";

  private readonly keys: readonly string[];
  private readonly baseUrl: string;
  private readonly fetchFn: typeof fetch;
  private readonly sleep: (ms: number) => Promise<void>;
  /** Each key's id in the ledger, in the order of `keys`; empty without a ledger. */
  private readonly keyIds: readonly string[];
  private nextKey = 0;

  constructor(private readonly options: GeminiOptions) {
    if (options.apiKeys.length === 0) {
      throw new Error("Gemini needs at least one API key");
    }
    this.keys = [...options.apiKeys];
    this.baseUrl = (options.baseUrl ?? GEMINI_BASE_URL).replace(/\/+$/, "");
    this.fetchFn = options.fetch ?? fetch;
    this.sleep = options.sleep ?? ((ms) => new Promise((resolve) => setTimeout(resolve, ms)));
    const ledger = options.ledger;
    this.keyIds = ledger === undefined ? [] : this.keys.map((key) => ledger.register(options.group ?? "news", key));
    ledger?.addCheck(() => this.checkKeys());
  }

  /**
   * Checks every key without a model call (UC-50): listing one model spends no token and no generation quota. A key
   * Gemini refuses is marked refused and a rate limited one rate limited; one it accepts and nothing was known of is
   * marked working. A check that fails for another reason, a server error or a timeout, changes nothing.
   */
  async checkKeys(): Promise<void> {
    const ledger = this.options.ledger;
    if (ledger === undefined) {
      return;
    }
    await Promise.all(
      this.keys.map(async (key, index) => {
        const keyId = this.keyIds[index] as string;
        let response: Response;
        try {
          response = await this.fetchFn(`${this.baseUrl}/models?pageSize=1`, {
            headers: { "x-goog-api-key": key },
            signal: AbortSignal.timeout(KEY_CHECK_TIMEOUT_MS),
          });
        } catch {
          return;
        }
        if (response.ok) {
          await response.body?.cancel();
          ledger.verified(keyId);
        } else if (response.status === 429) {
          await response.body?.cancel();
          ledger.failed(keyId, "429", "RATE_LIMITED");
        } else {
          const refusal = await refusalOf(response);
          if (refusesTheKey(response.status, refusal.code)) {
            ledger.failed(keyId, String(response.status), "REFUSED");
          }
        }
      }),
    );
  }

  async generateJson(request: GenerateRequest): Promise<GenerateResult> {
    return this.send(request.model, JSON.stringify(this.body(request)), undefined);
  }

  async generateText(request: ChatRequest): Promise<GenerateResult> {
    return this.send(request.model, JSON.stringify(this.chatBody(request)), request.signal);
  }

  /** The request body of a conversation: plain text out, the assistant's turns under the role Gemini calls "model". */
  chatBody(request: ChatRequest): Record<string, unknown> {
    return {
      systemInstruction: { parts: [{ text: request.systemPrompt }] },
      contents: request.turns.map((turn) => ({
        role: turn.role === "assistant" ? "model" : "user",
        parts: [{ text: turn.text }],
      })),
      generationConfig: this.generationConfig(request, {}),
    };
  }

  /**
   * One call with the key rotation and the retry: a 429 or a refused key moves to the next key, each key tried once; a
   * server error, a timeout or a lost connection is retried once after a pause; anything else is final. When no key is
   * left the call is rate limited if any key was, since that key works again later. Once `signal` is aborted nothing
   * is sent any more.
   */
  private async send(model: string, body: string, signal: AbortSignal | undefined): Promise<GenerateResult> {
    let spentKeys = 0;
    let rateLimited: LlmError | undefined;
    let retried = this.options.retry === false;
    let index = this.nextKey;
    for (;;) {
      const keyIndex = index % this.keys.length;
      if (signal?.aborted) {
        throw new LlmError("TIMEOUT", "the caller's deadline passed, Gemini was not called again");
      }
      try {
        const result = await this.call(this.keys[keyIndex] as string, model, body, signal);
        this.nextKey = keyIndex;
        const keyId = this.keyIds[keyIndex];
        if (keyId === undefined) {
          return result;
        }
        this.options.ledger?.answered(keyId);
        return { ...result, keyId };
      } catch (error) {
        if (!(error instanceof LlmError)) {
          throw error;
        }
        const keyRefused = error instanceof KeyRefusedError;
        this.record(keyIndex, error, keyRefused);
        if (keyRefused) {
          this.options.warn?.(`${this.keyName(keyIndex)} was refused, replace it: ${error.message}`);
        }
        if (keyRefused || error.kind === "RATE_LIMITED") {
          rateLimited ??= keyRefused ? undefined : error;
          if (++spentKeys < this.keys.length) {
            index++;
            continue;
          }
          throw rateLimited ?? error;
        }
        if ((error.kind === "UNAVAILABLE" || error.kind === "TIMEOUT") && !retried) {
          retried = true;
          await this.sleep(this.options.retryDelayMs ?? 1_000);
          continue;
        }
        throw error;
      }
    }
  }

  /** Keeps a failure against the key it went through. */
  private record(keyIndex: number, error: LlmError, keyRefused: boolean): void {
    const keyId = this.keyIds[keyIndex];
    if (keyId !== undefined) {
      const state = keyRefused ? "REFUSED" : error.kind === "RATE_LIMITED" ? "RATE_LIMITED" : undefined;
      this.options.ledger?.failed(keyId, errorName(error), state);
    }
  }

  /** A key as a log may name it: its place in the list and its last four characters. */
  private keyName(index: number): string {
    return `Gemini key ${index + 1} of ${this.keys.length} (...${(this.keys[index] as string).slice(-4)})`;
  }

  /** The request body; exported shape checked by the tests, as the official REST reference writes it. */
  body(request: GenerateRequest): Record<string, unknown> {
    return {
      systemInstruction: { parts: [{ text: request.systemPrompt }] },
      contents: [{ role: "user", parts: [{ text: request.userPrompt }] }],
      generationConfig: this.generationConfig(request, {
        responseMimeType: "application/json",
        responseSchema: request.responseSchema,
      }),
    };
  }

  private generationConfig(
    request: { temperature: number; maxOutputTokens: number },
    extra: Record<string, unknown>,
  ): Record<string, unknown> {
    const config: Record<string, unknown> = {
      temperature: request.temperature,
      maxOutputTokens: request.maxOutputTokens,
      ...extra,
    };
    if (this.options.thinkingLevel !== undefined) {
      config["thinkingConfig"] = { thinkingLevel: this.options.thinkingLevel };
    }
    return config;
  }

  private async call(
    key: string,
    model: string,
    body: string,
    deadline: AbortSignal | undefined,
  ): Promise<GenerateResult> {
    const url = `${this.baseUrl}/models/${encodeURIComponent(model)}:generateContent`;
    let response: Response;
    try {
      response = await this.fetchFn(url, {
        method: "POST",
        headers: { "content-type": "application/json", "x-goog-api-key": key },
        body,
        signal:
          deadline === undefined
            ? AbortSignal.timeout(this.options.timeoutMs)
            : AbortSignal.any([AbortSignal.timeout(this.options.timeoutMs), deadline]),
      });
    } catch (error) {
      const name = error instanceof Error ? error.name : "";
      if (name === "TimeoutError" || name === "AbortError") {
        throw new LlmError("TIMEOUT", `Gemini did not answer within ${this.options.timeoutMs} ms`, { cause: error });
      }
      throw new LlmError("UNAVAILABLE", "Gemini could not be reached", { cause: error });
    }
    if (response.status === 429) {
      throw new LlmError("RATE_LIMITED", "Gemini rate limited the request (HTTP 429)");
    }
    if (response.status >= 500) {
      throw new LlmError("UNAVAILABLE", `Gemini failed (HTTP ${response.status})`);
    }
    if (!response.ok) {
      const refusal = await refusalOf(response);
      if (refusesTheKey(response.status, refusal.code)) {
        throw new KeyRefusedError(
          response.status,
          `Gemini refused the key (HTTP ${response.status}): ${refusal.message}`,
        );
      }
      throw new LlmError("REJECTED", `Gemini refused the request (HTTP ${response.status}): ${refusal.message}`);
    }
    let payload: GeminiResponse;
    try {
      payload = (await response.json()) as GeminiResponse;
    } catch (error) {
      throw new LlmError("BAD_RESPONSE", "Gemini answered with something that is not JSON", { cause: error });
    }
    const candidate = payload.candidates?.[0];
    const text = (candidate?.content?.parts ?? [])
      .filter((part) => part.thought !== true)
      .map((part) => part.text ?? "")
      .join("")
      .trim();
    if (text.length === 0) {
      throw new LlmError("BAD_RESPONSE", `Gemini returned no text (finishReason ${candidate?.finishReason ?? "none"})`);
    }
    const usage = payload.usageMetadata ?? {};
    return {
      text,
      inputTokens: usage.promptTokenCount ?? 0,
      outputTokens: (usage.candidatesTokenCount ?? 0) + (usage.thoughtsTokenCount ?? 0),
    };
  }
}

interface Refusal {
  message: string;
  /** The machine-readable reason (`google.rpc.ErrorInfo`), such as `API_KEY_INVALID`; absent when none is given. */
  code?: string;
}

/**
 * Whether a refusal is about the key: 401 (not valid or deleted), 402 (the prepaid credit is used up), 403 (blocked, or
 * its project may not use the API). An older kind of key is refused with a 400, told from a bad request by its reason.
 */
function refusesTheKey(status: number, code: string | undefined): boolean {
  return status === 401 || status === 402 || status === 403 || (status === 400 && code === "API_KEY_INVALID");
}

/** The provider's own words for a refusal, short; they name the field at fault and never the key. */
async function refusalOf(response: Response): Promise<Refusal> {
  try {
    const payload = (await response.json()) as { error?: { message?: string; details?: { reason?: string }[] } };
    const code = payload.error?.details?.find((detail) => detail.reason !== undefined)?.reason;
    return { message: (payload.error?.message ?? "no message").slice(0, 300), ...(code === undefined ? {} : { code }) };
  } catch {
    return { message: "no message" };
  }
}
