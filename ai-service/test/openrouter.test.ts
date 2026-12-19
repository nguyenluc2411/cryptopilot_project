import { describe, expect, it } from "vitest";
import { FallbackChatProvider } from "../src/llm/fallback.js";
import { jsonSchemaOf, OpenRouterProvider } from "../src/llm/openrouter.js";
import { LlmError, type ChatRequest, type GenerateRequest } from "../src/llm/provider.js";
import { NEWS_SUMMARY_RESPONSE_SCHEMA } from "../src/schemas/newsSummary.js";
import { FakeProvider } from "./fakes.js";

const CHAT: ChatRequest = {
  model: "gemini-test-flash",
  systemPrompt: "Explain; never tell the Trader to buy or sell.",
  turns: [
    { role: "user", text: "What is RSI?" },
    { role: "assistant", text: "A momentum gauge." },
    { role: "user", text: "And 72?" },
  ],
  temperature: 0.3,
  maxOutputTokens: 800,
};
const ANSWERED = {
  model: "google/gemini-test",
  choices: [{ message: { content: " Overbought. " }, finish_reason: "stop" }],
  usage: { prompt_tokens: 120, completion_tokens: 30 },
};

function openRouter(answer: () => Response | Promise<Response>, baseUrl?: string) {
  const calls: { url: string; init: RequestInit }[] = [];
  const warnings: string[] = [];
  const provider = new OpenRouterProvider({
    apiKey: "or-secret",
    models: ["google/gemini-test", "anthropic/haiku-test"],
    timeoutMs: 1_000,
    fetch: (async (input: string | URL | Request, init?: RequestInit) => {
      calls.push({ url: String(input), init: init ?? {} });
      return answer();
    }) as typeof fetch,
    warn: (message) => warnings.push(message),
    ...(baseUrl === undefined ? {} : { baseUrl }),
  });
  return { provider, calls, warnings };
}

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });

describe("OpenRouterProvider", () => {
  it("NSF16 sends the conversation with its own models, the key in a header only", async () => {
    const { provider, calls } = openRouter(() => json(ANSWERED));

    await expect(provider.generateText(CHAT)).resolves.toEqual({
      text: "Overbought.",
      inputTokens: 120,
      outputTokens: 30,
      model: "google/gemini-test",
    });

    expect(calls).toHaveLength(1);
    expect(calls[0]?.url).toBe("https://openrouter.ai/api/v1/chat/completions");
    expect(calls[0]?.init.headers).toMatchObject({ authorization: "Bearer or-secret" });
    expect(JSON.parse(String(calls[0]?.init.body))).toEqual({
      models: ["google/gemini-test", "anthropic/haiku-test"],
      messages: [
        { role: "system", content: CHAT.systemPrompt },
        { role: "user", content: "What is RSI?" },
        { role: "assistant", content: "A momentum gauge." },
        { role: "user", content: "And 72?" },
      ],
      temperature: 0.3,
      max_tokens: 1600,
      reasoning: { effort: "low", exclude: true },
    });
  });

  it.each([
    ["haiku-test", ["anthropic/haiku-test", "google/gemini-test"]],
    ["gemini-test", ["google/gemini-test", "anthropic/haiku-test"]],
    ["claude-opus-5.5", ["google/gemini-test", "anthropic/haiku-test"]],
    ["anthropic/haiku-test", ["google/gemini-test", "anthropic/haiku-test"]],
  ])("UC50 the chosen model %s goes first, and one off the list is never asked for", async (model, models) => {
    const { provider, calls } = openRouter(() => json(ANSWERED));

    await provider.generateText({ ...CHAT, model });

    expect(JSON.parse(String(calls[0]?.init.body))).toMatchObject({ models });
  });

  it.each([
    [400, "REJECTED", 0],
    [401, "REJECTED", 1],
    [402, "REJECTED", 1],
    [403, "REJECTED", 1],
    [408, "TIMEOUT", 0],
    [429, "RATE_LIMITED", 0],
    [502, "UNAVAILABLE", 0],
  ] as const)("NSF16 HTTP %i is %s, in the status or inside a 200", async (code, kind, warned) => {
    const error = { code, message: "said so" };
    for (const response of [
      () => json({ error }, code),
      () => json({ error }),
      () => json({ choices: [{ error, finish_reason: "error" }] }),
    ]) {
      const { provider, warnings } = openRouter(response);

      const failure = await provider.generateText(CHAT).catch((e: unknown) => e);

      expect(failure).toMatchObject({ kind });
      expect(warnings).toHaveLength(warned);
      expect(`${String(failure)}${warnings.join()}`).not.toContain("or-secret");
    }
  });

  it("NSF16 fields sent as null count as absent", async () => {
    const { provider } = openRouter(() =>
      json({ model: null, error: null, usage: null, choices: [{ error: null, message: { content: "ok" } }] }),
    );
    await expect(provider.generateText(CHAT)).resolves.toEqual({ text: "ok", inputTokens: 0, outputTokens: 0 });
  });

  it("NSF16 a reason that is not text does not hide the failure", async () => {
    const { provider } = openRouter(() => json({ error: { code: 400, message: { detail: "x" } } }, 400));
    await expect(provider.generateText(CHAT)).rejects.toMatchObject({ kind: "REJECTED" });
  });

  it("NSF16 a provider failure quotes the provider's own error, text or not", async () => {
    const raw = "Request contains an invalid argument.";
    const said = (body: unknown) =>
      openRouter(() => json({ error: body }, 400)).provider.generateText(CHAT).catch((error: Error) => error.message);

    expect(await said({ code: 400, message: "Provider returned error", metadata: { provider_name: "Google", raw } })).toBe(
      `OpenRouter refused the request (HTTP 400): Provider returned error (Google): ${raw}`,
    );
    expect(await said({ message: "Provider returned error", metadata: { raw: { error: { code: 400 } } } })).toBe(
      'OpenRouter refused the request (HTTP 400): Provider returned error: {"error":{"code":400}}',
    );
    expect(await said({ message: "Provider returned error", metadata: { raw: null } })).toBe(
      "OpenRouter refused the request (HTTP 400): Provider returned error",
    );
    expect(await said({ message: "x", metadata: { raw: "y".repeat(900) } })).toHaveLength(
      "OpenRouter refused the request (HTTP 400): ".length + 500,
    );
  });

  it("NSF16 a failure without a readable reason still has a kind", async () => {
    await expect(openRouter(() => new Response("<html>", { status: 502 })).provider.generateText(CHAT)).rejects.toMatchObject({ kind: "UNAVAILABLE" });
    await expect(openRouter(() => json({ error: {} })).provider.generateText(CHAT)).rejects.toMatchObject({ kind: "UNAVAILABLE" });
  });

  it("NSF16 an answer that is not JSON, or has no text, is a bad response", async () => {
    for (const body of ["<html>", "null", "{}", JSON.stringify({ choices: [{ message: { content: null }, finish_reason: "length" }] })]) {
      await expect(openRouter(() => new Response(body)).provider.generateText(CHAT)).rejects.toMatchObject({ kind: "BAD_RESPONSE" });
    }
  });

  it("NSF16 a lost connection and a passed deadline may be tried again later", async () => {
    const lost = openRouter(() => Promise.reject(new TypeError("fetch failed")));
    await expect(lost.provider.generateText(CHAT)).rejects.toMatchObject({ kind: "UNAVAILABLE", retryable: true });
    const late = openRouter(() => Promise.reject(new DOMException("late", "TimeoutError")));
    await expect(late.provider.generateText(CHAT)).rejects.toMatchObject({ kind: "TIMEOUT", retryable: true });
  });

  it("NSF16 the deadline of the question reaches the call", async () => {
    const { provider, calls } = openRouter(() => json(ANSWERED));
    const deadline = new AbortController();
    await provider.generateText({ ...CHAT, signal: deadline.signal });
    deadline.abort();
    expect(calls[0]?.init.signal?.aborted).toBe(true);
  });

  it("NSF16 trims a trailing slash from a configured address, leaves absent usage at zero, and needs a model", async () => {
    const { provider, calls } = openRouter(() => json({ choices: [{ message: { content: "ok" } }] }), "https://proxy.example.com/v1/");
    await expect(provider.generateText(CHAT)).resolves.toEqual({ text: "ok", inputTokens: 0, outputTokens: 0 });
    expect(calls[0]?.url).toBe("https://proxy.example.com/v1/chat/completions");
    expect(() => new OpenRouterProvider({ apiKey: "k", models: [], timeoutMs: 1 })).toThrow(/at least one model/);
  });
});

describe("OpenRouterProvider as the news summaries' backup", () => {
  const SUMMARY: GenerateRequest = {
    model: "haiku-test",
    systemPrompt: "Summarize in Vietnamese.",
    userPrompt: "TITLE: Bitcoin holds",
    temperature: 0.2,
    maxOutputTokens: 1_500,
    responseSchema: NEWS_SUMMARY_RESPONSE_SCHEMA,
  };

  it("NSF11 asks for the summary's shape as a strict JSON schema, only from a host that keeps to it", async () => {
    const answer = '{"title":"t","summary":"s","body":"b","sentiment":"NEUTRAL"}';
    const { provider, calls } = openRouter(() =>
      json({ ...ANSWERED, choices: [{ message: { content: answer } }], usage: { prompt_tokens: 900, completion_tokens: 400, cost: 0.0004 } }),
    );

    await expect(provider.generateJson(SUMMARY)).resolves.toEqual({
      text: answer,
      inputTokens: 900,
      outputTokens: 400,
      model: "google/gemini-test",
      cost: 0.0004,
    });
    expect(JSON.parse(String(calls[0]?.init.body))).toEqual({
      models: ["anthropic/haiku-test", "google/gemini-test"],
      messages: [
        { role: "system", content: SUMMARY.systemPrompt },
        { role: "user", content: SUMMARY.userPrompt },
      ],
      temperature: 0.2,
      max_tokens: 3_000,
      reasoning: { effort: "low", exclude: true },
      response_format: {
        type: "json_schema",
        json_schema: {
          name: "answer",
          strict: true,
          schema: {
            type: "object",
            properties: {
              title: { type: "string" },
              summary: { type: "string" },
              body: { type: "string" },
              sentiment: { type: "string", enum: ["BULLISH", "NEUTRAL", "BEARISH"] },
            },
            required: ["title", "summary", "body", "sentiment"],
            additionalProperties: false,
          },
        },
      },
      provider: { require_parameters: true },
    });
  });

  it("NSF11 writes a list's items in the JSON schema dialect too", () => {
    expect(
      jsonSchemaOf({ type: "ARRAY", items: { type: "OBJECT", properties: { n: { type: "INTEGER" } }, propertyOrdering: ["n"] } }),
    ).toEqual({
      type: "array",
      items: { type: "object", properties: { n: { type: "integer" } }, additionalProperties: false },
    });
  });

  it("NSF11 stops once the caller's deadline passes", async () => {
    const provider = new OpenRouterProvider({
      apiKey: "or-secret",
      models: ["google/gemini-test"],
      timeoutMs: 1_000,
      fetch: (async (_input: string | URL | Request, init?: RequestInit) => {
        init?.signal?.throwIfAborted();
        return json(ANSWERED);
      }) as typeof fetch,
    });
    const deadline = new AbortController();
    deadline.abort();

    await expect(provider.generateJson({ ...SUMMARY, signal: deadline.signal })).rejects.toMatchObject({
      kind: "TIMEOUT",
      retryable: true,
    });
  });
});

describe("FallbackChatProvider", () => {
  const answered = { text: "ok", inputTokens: 1, outputTokens: 1 };
  const failing = (error: Error) =>
    new FakeProvider(undefined, () => {
      throw error;
    });
  const answering = () => new FakeProvider(undefined, () => answered);

  it("NSF16 does not ask the second when the first answers", async () => {
    const second = answering();
    await expect(new FallbackChatProvider(answering(), second).generateText(CHAT)).resolves.toBe(answered);
    expect(second.chats).toHaveLength(0);
  });

  it.each(["RATE_LIMITED", "UNAVAILABLE", "TIMEOUT", "REJECTED", "BAD_RESPONSE"] as const)(
    "NSF16 the second answers the same question after %s",
    async (kind) => {
      const second = answering();
      const warnings: string[] = [];
      const pair = new FallbackChatProvider(failing(new LlmError(kind, "down")), second, (message) => warnings.push(message));

      await expect(pair.generateText(CHAT)).resolves.toBe(answered);

      expect(second.chats).toEqual([CHAT]);
      expect(warnings).toEqual([`fake failed (${kind}), asking fake: down`]);
    },
  );

  it("NSF16 the second is not asked once the deadline passed, nor after a bug", async () => {
    const second = answering();
    const late = new LlmError("TIMEOUT", "late");
    const bug = new TypeError("a bug");
    await expect(
      new FallbackChatProvider(failing(late), second).generateText({ ...CHAT, signal: AbortSignal.abort() }),
    ).rejects.toBe(late);
    await expect(new FallbackChatProvider(failing(bug), second).generateText(CHAT)).rejects.toBe(bug);
    expect(second.chats).toHaveLength(0);
  });

  it("NSF16 when both fail, a failure that may pass is reported before a final one", async () => {
    const busy = new LlmError("RATE_LIMITED", "busy");
    const refused = new LlmError("REJECTED", "no credit");
    const down = new LlmError("UNAVAILABLE", "down");
    await expect(new FallbackChatProvider(failing(busy), failing(refused)).generateText(CHAT)).rejects.toBe(busy);
    await expect(new FallbackChatProvider(failing(refused), failing(down)).generateText(CHAT)).rejects.toBe(down);
    await expect(new FallbackChatProvider(failing(refused), failing(refused)).generateText(CHAT)).rejects.toBe(refused);
  });
});
