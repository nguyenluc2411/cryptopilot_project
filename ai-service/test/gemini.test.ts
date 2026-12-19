import { describe, expect, it } from "vitest";
import { GEMINI_BASE_URL, GeminiProvider, keysCannotAnswer, type GeminiOptions } from "../src/llm/gemini.js";
import { LlmError, type ChatRequest, type GenerateRequest } from "../src/llm/provider.js";

const REQUEST: GenerateRequest = {
  model: "gemini-test-lite",
  systemPrompt: "Summarize.",
  userPrompt: "TITLE: Bitcoin holds",
  temperature: 0.2,
  maxOutputTokens: 256,
  responseSchema: { type: "OBJECT" },
};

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

interface Call {
  url: string;
  init: RequestInit;
}

/** A fetch that answers from a script, one response per call, and records what it was asked. */
function scriptedFetch(responses: (Response | Error)[]): { fetch: typeof fetch; calls: Call[] } {
  const calls: Call[] = [];
  const fetchFn = (async (input: string | URL | Request, init?: RequestInit) => {
    calls.push({ url: String(input), init: init ?? {} });
    const next = responses.shift();
    if (next === undefined) {
      throw new Error("no scripted response left");
    }
    if (next instanceof Error) {
      throw next;
    }
    return next;
  }) as typeof fetch;
  return { fetch: fetchFn, calls };
}

function answer(text: string, usage = { promptTokenCount: 120, candidatesTokenCount: 30, thoughtsTokenCount: 5 }) {
  return new Response(
    JSON.stringify({ candidates: [{ content: { parts: [{ text }] }, finishReason: "STOP" }], usageMetadata: usage }),
    { status: 200, headers: { "content-type": "application/json" } },
  );
}

function status(code: number, body: unknown = { error: { message: "nope" } }) {
  return new Response(JSON.stringify(body), { status: code, headers: { "content-type": "application/json" } });
}

function provider(fetchFn: typeof fetch, overrides: Partial<GeminiOptions> = {}) {
  return new GeminiProvider({
    apiKeys: ["key-one", "key-two"],
    timeoutMs: 1_000,
    fetch: fetchFn,
    sleep: async () => {},
    ...overrides,
  });
}

function headerOf(call: Call | undefined, name: string): string | undefined {
  return (call?.init.headers as Record<string, string> | undefined)?.[name];
}

describe("GeminiProvider", () => {
  it("NSF11 sends the request as the REST reference writes it, the key in a header and never in the address", async () => {
    const { fetch, calls } = scriptedFetch([answer('{"summary":"s","sentiment":"NEUTRAL"}')]);

    const result = await provider(fetch, { thinkingLevel: "minimal" }).generateJson(REQUEST);

    expect(result).toEqual({ text: '{"summary":"s","sentiment":"NEUTRAL"}', inputTokens: 120, outputTokens: 35 });
    expect(calls).toHaveLength(1);
    expect(calls[0]?.url).toBe(`${GEMINI_BASE_URL}/models/gemini-test-lite:generateContent`);
    expect(calls[0]?.url).not.toContain("key");
    expect(headerOf(calls[0], "x-goog-api-key")).toBe("key-one");
    expect(JSON.parse(String(calls[0]?.init.body))).toEqual({
      systemInstruction: { parts: [{ text: "Summarize." }] },
      contents: [{ role: "user", parts: [{ text: "TITLE: Bitcoin holds" }] }],
      generationConfig: {
        temperature: 0.2,
        maxOutputTokens: 256,
        responseMimeType: "application/json",
        responseSchema: { type: "OBJECT" },
        thinkingConfig: { thinkingLevel: "minimal" },
      },
    });
  });

  it("NSF11 leaves the thinking setting out when none is configured, and joins the visible parts only", async () => {
    const body = {
      candidates: [{ content: { parts: [{ text: "reasoning", thought: true }, { text: '{"a":' }, { text: "1}" }] } }],
    };
    const { fetch, calls } = scriptedFetch([new Response(JSON.stringify(body), { status: 200 })]);

    const result = await provider(fetch).generateJson(REQUEST);

    expect(result).toEqual({ text: '{"a":1}', inputTokens: 0, outputTokens: 0 });
    expect(JSON.parse(String(calls[0]?.init.body)).generationConfig).not.toHaveProperty("thinkingConfig");
  });

  it("NSF11 moves to the next key on a 429, and keeps using the key that worked", async () => {
    const { fetch, calls } = scriptedFetch([status(429), answer("{}"), answer("{}")]);
    const gemini = provider(fetch);

    await gemini.generateJson(REQUEST);
    await gemini.generateJson(REQUEST);

    expect(calls.map((call) => headerOf(call, "x-goog-api-key"))).toEqual(["key-one", "key-two", "key-two"]);
  });

  it("NSF11 is rate limited only once every key was refused", async () => {
    const { fetch, calls } = scriptedFetch([status(429), status(429)]);

    await expect(provider(fetch).generateJson(REQUEST)).rejects.toMatchObject({ kind: "RATE_LIMITED", retryable: true });
    expect(calls).toHaveLength(2);
  });

  it.each([
    ["deleted", 401, "ACCESS_TOKEN_TYPE_UNSUPPORTED"],
    ["out of prepaid credit", 402, undefined],
    ["blocked", 403, "CONSUMER_SUSPENDED"],
    ["not valid, of the older kind", 400, "API_KEY_INVALID"],
  ])("NSF11 moves to the next key when one is %s, and keeps using the key that worked", async (_case, code, why) => {
    const refused = status(code, { error: { message: "bad key", ...(why ? { details: [{ reason: why }] } : {}) } });
    const { fetch, calls } = scriptedFetch([refused, answer("{}"), answer("{}")]);
    const warnings: string[] = [];
    const gemini = provider(fetch, { warn: (message) => void warnings.push(message) });

    await gemini.generateJson(REQUEST);
    await gemini.generateJson(REQUEST);

    expect(calls.map((call) => headerOf(call, "x-goog-api-key"))).toEqual(["key-one", "key-two", "key-two"]);
    expect(warnings).toEqual([
      `Gemini key 1 of 2 (...-one) was refused, replace it: Gemini refused the key (HTTP ${code}): bad key`,
    ]);
    expect(warnings[0]).not.toContain("key-one");
  });

  it("NSF11 is refused for good only once every key was refused", async () => {
    const { fetch, calls } = scriptedFetch([status(401), status(401)]);

    await expect(provider(fetch).generateJson(REQUEST)).rejects.toMatchObject({ kind: "REJECTED", retryable: false });
    expect(calls).toHaveLength(2);
  });

  it("NSF11 the keys could not answer when all were refused or limited or Gemini failed, never for a refused request", async () => {
    const refusedKeys: unknown = await provider(scriptedFetch([status(401), status(401)]).fetch)
      .generateJson(REQUEST)
      .catch((error: unknown) => error);
    const refusedRequest: unknown = await provider(scriptedFetch([status(400)]).fetch)
      .generateJson(REQUEST)
      .catch((error: unknown) => error);

    expect(keysCannotAnswer(refusedKeys as LlmError)).toBe(true);
    for (const kind of ["RATE_LIMITED", "UNAVAILABLE", "TIMEOUT"] as const) {
      expect(keysCannotAnswer(new LlmError(kind, kind))).toBe(true);
    }
    expect(refusedRequest).toMatchObject({ kind: "REJECTED" });
    expect(keysCannotAnswer(refusedRequest as LlmError)).toBe(false);
    expect(keysCannotAnswer(new LlmError("BAD_RESPONSE", "no text"))).toBe(false);
  });

  it.each([
    [429, 401],
    [401, 429],
  ])("NSF11 stays retryable when one key is rate limited and the other refused (%i, %i)", async (first, second) => {
    const { fetch, calls } = scriptedFetch([status(first), status(second)]);

    await expect(provider(fetch).generateJson(REQUEST)).rejects.toMatchObject({ kind: "RATE_LIMITED", retryable: true });
    expect(calls).toHaveLength(2);
  });

  it("NSF11 retries a server error once, then gives up", async () => {
    const recovered = scriptedFetch([status(503), answer("{}")]);
    await expect(provider(recovered.fetch).generateJson(REQUEST)).resolves.toMatchObject({ text: "{}" });

    const down = scriptedFetch([status(500), status(502)]);
    await expect(provider(down.fetch).generateJson(REQUEST)).rejects.toMatchObject({ kind: "UNAVAILABLE" });
    expect(down.calls).toHaveLength(2);
  });

  it("NSF11 reports a timeout and a lost connection as retryable, after one retry", async () => {
    const timeout = Object.assign(new Error("timed out"), { name: "TimeoutError" });
    const slow = scriptedFetch([timeout, timeout]);
    await expect(provider(slow.fetch).generateJson(REQUEST)).rejects.toMatchObject({ kind: "TIMEOUT", retryable: true });

    const lost = scriptedFetch([new TypeError("fetch failed"), new TypeError("fetch failed")]);
    await expect(provider(lost.fetch).generateJson(REQUEST)).rejects.toMatchObject({ kind: "UNAVAILABLE" });
  });

  it("NSF11 does not retry a refusal, and quotes the provider's reason without the key", async () => {
    const { fetch, calls } = scriptedFetch([status(400, { error: { message: "model not found" } })]);

    const failure = provider(fetch).generateJson(REQUEST);

    await expect(failure).rejects.toMatchObject({ kind: "REJECTED", retryable: false });
    await expect(failure).rejects.toThrow("model not found");
    await expect(failure).rejects.not.toThrow("key-one");
    expect(calls).toHaveLength(1);
  });

  it("NSF11 a refusal without a readable reason still says so", async () => {
    const { fetch } = scriptedFetch([new Response("<html>", { status: 403 }), new Response("<html>", { status: 403 })]);

    await expect(provider(fetch).generateJson(REQUEST)).rejects.toThrow("no message");
  });

  it("NSF11 an answer that is not JSON, or has no text, is a bad response", async () => {
    const notJson = scriptedFetch([new Response("<html>", { status: 200 })]);
    await expect(provider(notJson.fetch).generateJson(REQUEST)).rejects.toMatchObject({ kind: "BAD_RESPONSE" });

    const empty = scriptedFetch([new Response(JSON.stringify({ candidates: [{ finishReason: "SAFETY" }] }))]);
    await expect(provider(empty.fetch).generateJson(REQUEST)).rejects.toThrow("finishReason SAFETY");

    const nothing = scriptedFetch([new Response("{}")]);
    await expect(provider(nothing.fetch).generateJson(REQUEST)).rejects.toThrow("finishReason none");
  });

  it("NSF11 a body that cannot be read is a bad response of the provider", async () => {
    const broken = (async () => ({
      status: 200,
      ok: true,
      json: () => Promise.reject(new SyntaxError("Unexpected end of JSON input")),
    })) as unknown as typeof fetch;

    await expect(provider(broken).generateJson(REQUEST)).rejects.toBeInstanceOf(LlmError);
    await expect(provider(broken).generateJson(REQUEST)).rejects.toMatchObject({ kind: "BAD_RESPONSE" });
  });

  it("NSF11 needs a key, and trims a trailing slash from a configured address", async () => {
    expect(() => new GeminiProvider({ apiKeys: [], timeoutMs: 1 })).toThrow("at least one API key");

    const { fetch, calls } = scriptedFetch([answer("{}")]);
    await provider(fetch, { baseUrl: "https://proxy.example.com/v1beta/" }).generateJson(REQUEST);
    expect(calls[0]?.url).toBe("https://proxy.example.com/v1beta/models/gemini-test-lite:generateContent");
  });

  it("NSF11 waits before the retry with the default pause when none is configured", async () => {
    const waits: number[] = [];
    const { fetch } = scriptedFetch([status(503), answer("{}")]);

    await provider(fetch, { sleep: async (ms) => void waits.push(ms) }).generateJson(REQUEST);

    expect(waits).toEqual([1_000]);
  });

  it("NSF16 sends a conversation as plain text, the assistant's turns under the role model", async () => {
    const { fetch, calls } = scriptedFetch([answer("An RSI of 72 is overbought.")]);

    const result = await provider(fetch, { thinkingLevel: "low" }).generateText(CHAT);

    expect(result).toEqual({ text: "An RSI of 72 is overbought.", inputTokens: 120, outputTokens: 35 });
    expect(calls[0]?.url).toBe(`${GEMINI_BASE_URL}/models/gemini-test-flash:generateContent`);
    expect(headerOf(calls[0], "x-goog-api-key")).toBe("key-one");
    expect(JSON.parse(String(calls[0]?.init.body))).toEqual({
      systemInstruction: { parts: [{ text: CHAT.systemPrompt }] },
      contents: [
        { role: "user", parts: [{ text: "What is RSI?" }] },
        { role: "model", parts: [{ text: "A momentum gauge." }] },
        { role: "user", parts: [{ text: "And 72?" }] },
      ],
      generationConfig: { temperature: 0.3, maxOutputTokens: 800, thinkingConfig: { thinkingLevel: "low" } },
    });
  });

  it("NSF16 sends nothing once the caller's deadline has passed", async () => {
    const { fetch, calls } = scriptedFetch([answer("ok")]);
    const deadline = new AbortController();
    deadline.abort();

    await expect(provider(fetch).generateText({ ...CHAT, signal: deadline.signal })).rejects.toMatchObject({
      kind: "TIMEOUT",
    });
    expect(calls).toHaveLength(0);
  });

  it("NSF16 does not retry a timeout once the deadline passed during the pause", async () => {
    const timeout = Object.assign(new Error("timed out"), { name: "TimeoutError" });
    const { fetch, calls } = scriptedFetch([timeout, answer("too late")]);
    const deadline = new AbortController();

    const asked = provider(fetch, { sleep: async () => deadline.abort() }).generateText({
      ...CHAT,
      signal: deadline.signal,
    });

    await expect(asked).rejects.toMatchObject({ kind: "TIMEOUT" });
    expect(calls).toHaveLength(1);
  });

  it("NSF16 the deadline aborts the call in flight", async () => {
    const { fetch, calls } = scriptedFetch([answer("ok")]);
    const deadline = new AbortController();

    await provider(fetch).generateText({ ...CHAT, signal: deadline.signal });

    const sent = calls[0]?.init.signal;
    expect(sent?.aborted).toBe(false);
    deadline.abort();
    expect(sent?.aborted).toBe(true);
  });

  it("NSF16 a conversation gets the same key rotation and retry as a summary", async () => {
    const { fetch, calls } = scriptedFetch([status(429), status(503), answer("ok")]);

    await expect(provider(fetch).generateText(CHAT)).resolves.toMatchObject({ text: "ok" });
    expect(calls.map((call) => headerOf(call, "x-goog-api-key"))).toEqual(["key-one", "key-two", "key-two"]);

    const deleted = scriptedFetch([status(401), answer("ok")]);
    await expect(provider(deleted.fetch).generateText(CHAT)).resolves.toMatchObject({ text: "ok" });

    const blocked = scriptedFetch([new Response(JSON.stringify({ candidates: [{ finishReason: "SAFETY" }] }))]);
    await expect(provider(blocked.fetch).generateText(CHAT)).rejects.toMatchObject({ kind: "BAD_RESPONSE" });
  });
});
