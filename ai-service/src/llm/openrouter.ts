import { KEY_CHECK_TIMEOUT_MS, type KeyGroup, type KeyLedger } from "./keys.js";
import {
  LlmError,
  type ChatRequest,
  type GenerateRequest,
  type GenerateResult,
  type LlmProvider,
} from "./provider.js";

export const OPENROUTER_BASE_URL = "https://openrouter.ai/api/v1";

/**
 * The backend's output limit is sized in Gemini tokens. Claude counts about twice as many for the same Vietnamese text
 * and its reasoning comes out of the same limit, so at the plain limit its answers stopped in mid-sentence.
 */
const OUTPUT_HEADROOM = 2;

export interface OpenRouterOptions {
  apiKey: string;
  /** Tried by OpenRouter itself, within one call, the requested one first: the next answers when the one before fails. */
  models: readonly string[];
  baseUrl?: string;
  timeoutMs: number;
  fetch?: typeof fetch;
  /** Told when the key is refused or its credit is used up, so an operator acts on it; the key is never named. */
  warn?: (message: string) => void;
  /** Where each call's outcome is kept, for the administration page. */
  ledger?: KeyLedger;
  /** The group the key is kept under in the ledger: the assistant's by default, or the news summaries' backup. */
  group?: KeyGroup;
}

/** A failure OpenRouter answered with a status, which the key ledger keeps. */
class HttpFailure extends LlmError {
  constructor(
    readonly status: number,
    kind: LlmError["kind"],
    message: string,
  ) {
    super(kind, message);
  }
}

interface OpenRouterError {
  code?: number | string;
  message?: unknown;
  /** Set when the provider behind OpenRouter failed: its own error, `raw`, under a generic message. */
  metadata?: { provider_name?: unknown; raw?: unknown } | null;
}

/** Any field may be left out or sent as null. */
interface OpenRouterResponse {
  model?: string | null;
  choices?:
    | {
        message?: { content?: string | null } | null;
        finish_reason?: string | null;
        error?: OpenRouterError | null;
      }[]
    | null;
  /** `cost` is in credits, one credit a US dollar, sent with every answer. */
  usage?: { prompt_tokens?: number; completion_tokens?: number; cost?: number | null } | null;
  error?: OpenRouterError | null;
}

/**
 * OpenRouter over its OpenAI-style REST API (`/chat/completions`): the assistant's paid provider, with the
 * free Gemini keys behind it, and the news summaries' backup when every free key fails and the administrator allows it.
 *
 * The request names its model without the maker ("claude-haiku-5.5"), as the AI configuration stores it (UC-50). It only
 * chooses which model of the list goes first; one that is not on the list is never asked for, and leaves the list in its
 * own order. There is no retry here, since OpenRouter already moves to the next host and the next model inside the
 * one call.
 */
export class OpenRouterProvider implements LlmProvider {
  readonly name = "openrouter";

  private readonly baseUrl: string;
  private readonly url: string;
  private readonly fetchFn: typeof fetch;
  private readonly keyId: string | undefined;

  constructor(private readonly options: OpenRouterOptions) {
    if (options.models.length === 0) {
      throw new Error("OpenRouter needs at least one model");
    }
    this.baseUrl = (options.baseUrl ?? OPENROUTER_BASE_URL).replace(/\/+$/, "");
    this.url = `${this.baseUrl}/chat/completions`;
    this.fetchFn = options.fetch ?? fetch;
    this.keyId = options.ledger?.register(options.group ?? "openrouter", options.apiKey);
    options.ledger?.addCheck(() => this.checkKey());
  }

  /**
   * Checks the key without a model call (UC-50): reading the key's own record spends no credit. A key OpenRouter does not
   * know is marked refused; one it knows and nothing was known of, working. Running out of credit does not show here,
   * only on a call; any other failure changes nothing.
   */
  async checkKey(): Promise<void> {
    const { ledger } = this.options;
    if (ledger === undefined || this.keyId === undefined) {
      return;
    }
    let response: Response;
    try {
      response = await this.fetchFn(`${this.baseUrl}/key`, {
        headers: { authorization: `Bearer ${this.options.apiKey}` },
        signal: AbortSignal.timeout(KEY_CHECK_TIMEOUT_MS),
      });
    } catch {
      return;
    }
    await response.body?.cancel();
    if (response.ok) {
      ledger.verified(this.keyId);
    } else if (response.status === 401 || response.status === 402) {
      ledger.failed(this.keyId, String(response.status), "REFUSED");
    }
  }

  /** The request body. The lowest effort every model of the list accepts: reasoning counts in `max_tokens`. */
  chatBody(request: ChatRequest): Record<string, unknown> {
    return {
      models: this.modelsFor(request.model),
      messages: [
        { role: "system", content: request.systemPrompt },
        ...request.turns.map((turn) => ({ role: turn.role, content: turn.text })),
      ],
      temperature: request.temperature,
      max_tokens: request.maxOutputTokens * OUTPUT_HEADROOM,
      reasoning: { effort: "low", exclude: true },
    };
  }

  /**
   * The request body of a JSON answer: the shape goes as a strict JSON schema, and only a host that keeps to it may
   * take the call, so the answer has the shape or the call fails.
   */
  jsonBody(request: GenerateRequest): Record<string, unknown> {
    return {
      models: this.modelsFor(request.model),
      messages: [
        { role: "system", content: request.systemPrompt },
        { role: "user", content: request.userPrompt },
      ],
      temperature: request.temperature,
      max_tokens: request.maxOutputTokens * OUTPUT_HEADROOM,
      reasoning: { effort: "low", exclude: true },
      response_format: {
        type: "json_schema",
        json_schema: { name: "answer", strict: true, schema: jsonSchemaOf(request.responseSchema) },
      },
      provider: { require_parameters: true },
    };
  }

  async generateText(request: ChatRequest): Promise<GenerateResult> {
    return this.counted(this.chatBody(request), request.signal);
  }

  async generateJson(request: GenerateRequest): Promise<GenerateResult> {
    return this.counted(this.jsonBody(request), request.signal);
  }

  /** One call, its outcome kept against the key when there is a ledger. */
  private async counted(body: Record<string, unknown>, deadline: AbortSignal | undefined): Promise<GenerateResult> {
    const { ledger } = this.options;
    if (ledger === undefined || this.keyId === undefined) {
      return this.send(body, deadline);
    }
    try {
      const result = await this.send(body, deadline);
      ledger.answered(this.keyId);
      return { ...result, keyId: this.keyId };
    } catch (error) {
      if (error instanceof HttpFailure) {
        // 403 is also a question a model's moderation refused, which says nothing about the key.
        const state =
          error.status === 401 || error.status === 402
            ? "REFUSED"
            : error.status === 429
              ? "RATE_LIMITED"
              : undefined;
        ledger.failed(this.keyId, String(error.status), state);
      } else if (error instanceof LlmError) {
        ledger.failed(this.keyId, error.kind);
      }
      throw error;
    }
  }

  private async send(body: Record<string, unknown>, deadline: AbortSignal | undefined): Promise<GenerateResult> {
    const timeout = AbortSignal.timeout(this.options.timeoutMs);
    const signal = deadline === undefined ? timeout : AbortSignal.any([timeout, deadline]);
    let response: Response;
    let payload: OpenRouterResponse | undefined;
    try {
      response = await this.fetchFn(this.url, {
        method: "POST",
        headers: { "content-type": "application/json", authorization: `Bearer ${this.options.apiKey}` },
        body: JSON.stringify(body),
        signal,
      });
      payload = await jsonOf(response);
    } catch (error) {
      const name = error instanceof Error ? error.name : "";
      if (name === "TimeoutError" || name === "AbortError") {
        throw new LlmError("TIMEOUT", `OpenRouter did not answer within ${this.options.timeoutMs} ms`, { cause: error });
      }
      throw new LlmError("UNAVAILABLE", "OpenRouter could not be reached", { cause: error });
    }
    if (!response.ok) {
      throw this.failure(response.status, payload?.error);
    }
    if (payload === undefined) {
      throw new LlmError("BAD_RESPONSE", "OpenRouter answered with something that is not JSON");
    }
    const choice = payload.choices?.[0];
    // A model that fails after OpenRouter accepted the call is reported inside a 200.
    const late = payload.error ?? choice?.error;
    if (late !== undefined && late !== null) {
      throw this.failure(Number(late.code), late);
    }
    const text = (choice?.message?.content ?? "").trim();
    if (text.length === 0) {
      throw new LlmError("BAD_RESPONSE", `OpenRouter returned no text (finish_reason ${choice?.finish_reason ?? "none"})`);
    }
    return {
      text,
      inputTokens: payload.usage?.prompt_tokens ?? 0,
      outputTokens: payload.usage?.completion_tokens ?? 0,
      ...(payload.model ? { model: payload.model } : {}),
      ...(typeof payload.usage?.cost === "number" ? { cost: payload.usage.cost } : {}),
    };
  }

  private modelsFor(requested: string): string[] {
    const chosen = this.options.models.filter((model) => model.slice(model.indexOf("/") + 1) === requested);
    return [...chosen, ...this.options.models.filter((model) => !chosen.includes(model))];
  }

  private failure(status: number, error: OpenRouterError | null | undefined): LlmError {
    const said = describe(error);
    if (status === 401 || status === 402 || status === 403) {
      // 403 is also what a question refused by a model's moderation answers with, so the reason is quoted.
      this.options.warn?.(`OpenRouter: check the key and its credit (HTTP ${status}): ${said}`);
      return new HttpFailure(status, "REJECTED", `OpenRouter refused the call (HTTP ${status}): ${said}`);
    }
    if (status === 429) {
      return new HttpFailure(status, "RATE_LIMITED", "OpenRouter rate limited the request (HTTP 429)");
    }
    if (status === 408) {
      return new HttpFailure(status, "TIMEOUT", "OpenRouter's model did not answer in time (HTTP 408)");
    }
    if (status >= 400 && status < 500) {
      return new HttpFailure(status, "REJECTED", `OpenRouter refused the request (HTTP ${status}): ${said}`);
    }
    if (Number.isNaN(status)) {
      return new LlmError("UNAVAILABLE", "OpenRouter failed (no status)");
    }
    return new HttpFailure(status, "UNAVAILABLE", `OpenRouter failed (HTTP ${status})`);
  }
}

/**
 * A shape written in Gemini's OpenAPI dialect as the JSON schema OpenRouter takes: lower-case types, no property order,
 * and no property beyond those named, which strict mode requires.
 */
export function jsonSchemaOf(schema: Record<string, unknown>): Record<string, unknown> {
  const out: Record<string, unknown> = {};
  for (const [name, value] of Object.entries(schema)) {
    if (name === "propertyOrdering") {
      continue;
    }
    if (name === "type" && typeof value === "string") {
      out[name] = value.toLowerCase();
    } else if (name === "properties" && typeof value === "object" && value !== null) {
      out[name] = Object.fromEntries(
        Object.entries(value as Record<string, Record<string, unknown>>).map(([key, child]) => [key, jsonSchemaOf(child)]),
      );
    } else if (name === "items" && typeof value === "object" && value !== null) {
      out[name] = jsonSchemaOf(value as Record<string, unknown>);
    } else {
      out[name] = value;
    }
  }
  if (out.type === "object") {
    out.additionalProperties = false;
  }
  return out;
}

/** The body as JSON, or undefined when it is not JSON; a connection lost while reading is still thrown. */
async function jsonOf(response: Response): Promise<OpenRouterResponse | undefined> {
  const body = await response.text();
  try {
    const parsed: unknown = JSON.parse(body);
    return typeof parsed === "object" && parsed !== null ? (parsed as OpenRouterResponse) : undefined;
  } catch {
    return undefined;
  }
}

/** OpenRouter's message, with the provider's own error behind it when OpenRouter only says the provider failed. */
function describe(error: OpenRouterError | null | undefined): string {
  const message = typeof error?.message === "string" ? error.message : "no message";
  const raw = error?.metadata?.raw;
  if (raw === undefined || raw === null) {
    return message.slice(0, 300);
  }
  const provider = typeof error?.metadata?.provider_name === "string" ? ` (${error.metadata.provider_name})` : "";
  const detail = typeof raw === "string" ? raw : JSON.stringify(raw);
  return `${message}${provider}: ${detail}`.slice(0, 500);
}
