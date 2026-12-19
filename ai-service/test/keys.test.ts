import Bottleneck from "bottleneck";
import { afterEach, describe, expect, it } from "vitest";
import { buildApp, SECRET_HEADER } from "../src/app.js";
import type { Env } from "../src/config/env.js";
import { GEMINI_BASE_URL, GeminiProvider } from "../src/llm/gemini.js";
import { createChatProvider, createNewsBackupProvider, createProvider } from "../src/llm/index.js";
import { IN_USE_WINDOW_MS, KeyLedger } from "../src/llm/keys.js";
import { OPENROUTER_BASE_URL, OpenRouterProvider } from "../src/llm/openrouter.js";
import { OpenRouterAccount, type OpenRouterBalance } from "../src/llm/openrouterAccount.js";
import type { ChatRequest, GenerateRequest } from "../src/llm/provider.js";
import { FakeProvider } from "./fakes.js";

const SECRET = "s".repeat(48);
const T0 = new Date("2026-12-18T07:05:00Z");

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
  systemPrompt: "Explain.",
  turns: [{ role: "user", text: "What is RSI?" }],
  temperature: 0.3,
  maxOutputTokens: 800,
};

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });

/** A fetch that answers from a script, one response per call. */
function scripted(responses: (Response | Error)[]): { fetch: typeof fetch; urls: string[] } {
  const urls: string[] = [];
  const fetchFn = (async (input: string | URL | Request) => {
    urls.push(String(input));
    const next = responses.shift();
    if (next === undefined) {
      throw new Error("no scripted response left");
    }
    if (next instanceof Error) {
      throw next;
    }
    return next;
  }) as typeof fetch;
  return { fetch: fetchFn, urls };
}

const geminiAnswer = () =>
  json({ candidates: [{ content: { parts: [{ text: "{}" }] } }], usageMetadata: { promptTokenCount: 10 } });

function gemini(fetchFn: typeof fetch, ledger: KeyLedger) {
  return new GeminiProvider({
    apiKeys: ["key-AAAA", "key-BBBB"],
    timeoutMs: 1_000,
    fetch: fetchFn,
    sleep: async () => {},
    ledger,
    group: "news",
  });
}

function openRouter(fetchFn: typeof fetch, ledger: KeyLedger) {
  return new OpenRouterProvider({
    apiKey: "or-key-ZZZZ",
    models: ["google/gemini-test"],
    timeoutMs: 1_000,
    fetch: fetchFn,
    ledger,
  });
}

describe("KeyLedger", () => {
  it("UC50 names a key by its group and last four characters, never the key, numbering a second one alike", () => {
    const ledger = new KeyLedger(() => T0);

    expect(ledger.register("news", "secret-one-ab12")).toBe("news:ab12");
    expect(ledger.register("news", "secret-two-ab12")).toBe("news:ab12-2");
    expect(ledger.register("chat", "secret-one-ab12")).toBe("chat:ab12");
    expect(JSON.stringify(ledger.list())).not.toContain("secret");
    expect(ledger.list()[0]).toEqual({
      id: "news:ab12",
      group: "news",
      last4: "ab12",
      state: "UNUSED",
      lastUsedAt: null,
      lastErrorAt: null,
      lastError: null,
    });
  });

  it("UC50 keeps the state of the last call: a limit or a refusal changes it, another failure is only noted", () => {
    let time = T0.getTime();
    const ledger = new KeyLedger(() => new Date(time));
    const id = ledger.register("news", "key-ab12");

    ledger.failed(id, "TIMEOUT");
    expect(ledger.list()[0]).toMatchObject({ state: "UNUSED", lastError: "TIMEOUT", lastErrorAt: T0.toISOString() });
    ledger.failed(id, "429", "RATE_LIMITED");
    expect(ledger.list()[0]?.state).toBe("RATE_LIMITED");
    ledger.answered(id);
    expect(ledger.list()[0]).toMatchObject({ state: "IN_USE", lastUsedAt: T0.toISOString(), lastError: "429" });
    time += IN_USE_WINDOW_MS - 1;
    expect(ledger.list()[0]?.state).toBe("IN_USE");
    time += 1;
    expect(ledger.list()[0]?.state).toBe("OK");
    ledger.failed(id, "403", "REFUSED");
    expect(ledger.list()[0]?.state).toBe("REFUSED");
  });

  it("UC50 ignores an id it does not hold, and hands out copies", () => {
    const ledger = new KeyLedger();
    ledger.register("news", "key-ab12");

    ledger.answered("news:none");
    ledger.failed("news:none", "429", "RATE_LIMITED");
    const listed = ledger.list();
    (listed[0] as { state: string }).state = "OK";

    expect(ledger.list()[0]?.state).toBe("UNUSED");
  });
});

describe("the providers report every call to the key ledger", () => {
  it("UC50 Gemini names the key that answered and marks the one that was rate limited", async () => {
    const ledger = new KeyLedger(() => T0);
    const { fetch } = scripted([json({}, 429), geminiAnswer()]);

    const result = await gemini(fetch, ledger).generateJson(REQUEST);

    expect(result.keyId).toBe("news:BBBB");
    expect(ledger.list().map((key) => [key.id, key.state, key.lastError])).toEqual([
      ["news:AAAA", "RATE_LIMITED", "429"],
      ["news:BBBB", "IN_USE", null],
    ]);
  });

  it("UC50 Gemini marks a refused key with its status, and notes a failure that says nothing of the key", async () => {
    const ledger = new KeyLedger(() => T0);
    const { fetch } = scripted([json({ error: { message: "blocked" } }, 403), json({}, 503), json({}, 503)]);

    await expect(gemini(fetch, ledger).generateJson(REQUEST)).rejects.toMatchObject({ kind: "UNAVAILABLE" });

    expect(ledger.list().map((key) => [key.state, key.lastError])).toEqual([
      ["REFUSED", "403"],
      ["UNUSED", "UNAVAILABLE"],
    ]);
  });

  it("UC50 Gemini without a ledger names no key", async () => {
    const { fetch } = scripted([geminiAnswer()]);
    const plain = new GeminiProvider({ apiKeys: ["key-AAAA"], timeoutMs: 1_000, fetch });

    expect((await plain.generateJson(REQUEST)).keyId).toBeUndefined();
  });

  it("UC50 OpenRouter names its key and passes on what the call cost", async () => {
    const ledger = new KeyLedger(() => T0);
    const { fetch } = scripted([
      json({
        model: "google/gemini-test",
        choices: [{ message: { content: "Overbought." } }],
        usage: { prompt_tokens: 120, completion_tokens: 30, cost: 0.000123 },
      }),
    ]);

    const result = await openRouter(fetch, ledger).generateText(CHAT);

    expect(result).toMatchObject({ keyId: "openrouter:ZZZZ", cost: 0.000123, inputTokens: 120 });
    expect(ledger.list()[0]).toMatchObject({ id: "openrouter:ZZZZ", group: "openrouter", state: "IN_USE" });
  });

  it("UC50 OpenRouter leaves the cost out when the answer has none", async () => {
    const ledger = new KeyLedger();
    const { fetch } = scripted([json({ choices: [{ message: { content: "Yes." } }], usage: { cost: null } })]);

    expect(await openRouter(fetch, ledger).generateText(CHAT)).not.toHaveProperty("cost");
  });

  it.each([
    [401, "REFUSED"],
    [402, "REFUSED"],
    [429, "RATE_LIMITED"],
    [403, "UNUSED"],
    [500, "UNUSED"],
  ])("UC50 OpenRouter keeps a failure with HTTP %i as the state %s", async (code, state) => {
    const ledger = new KeyLedger();
    const { fetch } = scripted([json({ error: { message: "no" } }, code)]);

    await expect(openRouter(fetch, ledger).generateText(CHAT)).rejects.toBeInstanceOf(Error);

    expect(ledger.list()[0]).toMatchObject({ state, lastError: String(code) });
  });

  it("UC50 OpenRouter notes a failure without a status by its kind", async () => {
    const ledger = new KeyLedger();
    const lost = scripted([new TypeError("socket hang up")]);
    const late = scripted([json({ choices: [{ error: { code: "x", message: "gone" } }] })]);

    await expect(openRouter(lost.fetch, ledger).generateText(CHAT)).rejects.toMatchObject({ kind: "UNAVAILABLE" });
    expect(ledger.list()[0]?.lastError).toBe("UNAVAILABLE");
    await expect(openRouter(late.fetch, ledger).generateText(CHAT)).rejects.toMatchObject({ kind: "UNAVAILABLE" });
  });

  it("UC50 the factories put the news keys, the assistant's keys and the news backup's key in their groups", () => {
    const ledger = new KeyLedger();
    const env = {
      LLM_PROVIDER: "gemini",
      LLM_API_KEY: ["news-1111", "news-2222", "news-3333"],
      LLM_CHAT_API_KEY: ["chat-4444"],
      LLM_TIMEOUT_MS: 1_000,
      LLM_CHAT_TIMEOUT_MS: 1_000,
      OPENROUTER_API_KEY: "or-5555",
      OPENROUTER_CHAT_MODELS: ["google/gemini-3.5-flash-lite"],
      OPENROUTER_FIRST: true,
      OPENROUTER_NEWS_MODEL: "google/gemini-3.5-flash-lite",
    } as unknown as Env;

    createProvider(env, fetch, undefined, ledger);
    createChatProvider(env, fetch, undefined, ledger);
    expect(createNewsBackupProvider(env, fetch, undefined, ledger)).toBeInstanceOf(OpenRouterProvider);
    const geminiOnly = { ...env, OPENROUTER_API_KEY: undefined, LLM_CHAT_API_KEY: ["solo-6666"] };
    createChatProvider(geminiOnly, fetch, undefined, ledger);
    expect(createNewsBackupProvider(geminiOnly, fetch, undefined, ledger)).toBeUndefined();

    expect(ledger.list().map((key) => key.id)).toEqual([
      "news:1111",
      "news:2222",
      "news:3333",
      "chat:4444",
      "openrouter:5555",
      "news_backup:5555",
      "chat:6666",
    ]);
    expect(ledger.list().find((key) => key.id === "news_backup:5555")).toMatchObject({ group: "news_backup" });
  });
});

describe("OpenRouterAccount", () => {
  const CREDITS = { data: { total_credits: 10, total_usage: 3.42 } };
  const KEY = {
    data: {
      limit: 5,
      limit_remaining: 1.58,
      limit_reset: null,
      usage: 3.42,
      usage_daily: 0.21,
      usage_monthly: 3.42,
      expires_at: "2027-01-13T00:00:00Z",
    },
  };

  it("UC50 reads the account and the key at once, with the key in a header", async () => {
    const seen: { url: string; auth: string | undefined }[] = [];
    const account = new OpenRouterAccount({
      apiKey: "or-secret",
      fetch: (async (input: string | URL | Request, init?: RequestInit) => {
        const url = String(input);
        seen.push({ url, auth: (init?.headers as Record<string, string>).authorization });
        return json(url.endsWith("/credits") ? CREDITS : KEY);
      }) as typeof fetch,
    });

    await expect(account.balance()).resolves.toEqual({
      totalCredits: 10,
      totalUsage: 3.42,
      keyLimit: 5,
      keyLimitRemaining: 1.58,
      keyLimitReset: null,
      keyUsage: 3.42,
      keyUsageDaily: 0.21,
      keyUsageMonthly: 3.42,
      keyExpiresAt: "2027-01-13T00:00:00Z",
    } satisfies OpenRouterBalance);
    expect(seen.map((call) => call.url).sort()).toEqual([
      "https://openrouter.ai/api/v1/credits",
      "https://openrouter.ai/api/v1/key",
    ]);
    expect(seen.every((call) => call.auth === "Bearer or-secret")).toBe(true);
  });

  it("UC50 returns what one side said when the other fails, and nothing of a broken answer", async () => {
    const forbidden = scripted([json({ error: { message: "Only management keys" } }, 403), json(KEY)]);
    const broken = scripted([new TypeError("offline"), json({ data: "nope" })]);

    const keyOnly = await new OpenRouterAccount({ apiKey: "k", fetch: forbidden.fetch }).balance();
    const nothing = await new OpenRouterAccount({ apiKey: "k", fetch: broken.fetch }).balance();

    expect(keyOnly).toMatchObject({ totalCredits: null, totalUsage: null, keyLimitRemaining: 1.58 });
    expect(Object.values(nothing).every((value) => value === null)).toBe(true);
  });

  it("UC50 reads OpenRouter again only once a reading is older than the cache time", async () => {
    let now = 0;
    const { fetch, urls } = scripted([json(CREDITS), json(KEY), json(CREDITS), json(KEY)]);
    const account = new OpenRouterAccount({ apiKey: "k", baseUrl: "https://or.test/api/", fetch, now: () => now });

    await account.balance();
    now = 29_999;
    await account.balance();
    expect(urls).toHaveLength(2);
    now = 30_000;
    await account.balance();
    expect(urls).toHaveLength(4);
    expect(urls[0]).toBe("https://or.test/api/credits");
  });
});

describe("GET /v1/keys and the key of each answer", () => {
  const apps: ReturnType<typeof buildApp>[] = [];
  afterEach(async () => {
    await Promise.all(apps.splice(0).map((built) => built.close()));
  });

  function app(provider: FakeProvider, keys?: Parameters<typeof buildApp>[0]["keys"]) {
    const built = buildApp({ sharedSecret: SECRET, provider, limiter: new Bottleneck(), ...(keys ? { keys } : {}) });
    apps.push(built);
    return built;
  }

  it("UC50 lists every key by its last characters with the OpenRouter credit, behind the secret", async () => {
    const ledger = new KeyLedger(() => T0);
    ledger.register("news", "key-ab12");
    const balance = { totalCredits: 10 } as OpenRouterBalance;
    const built = app(new FakeProvider(), {
      ledger,
      openRouter: { balance: async () => balance },
      newsBackupModel: "google/gemini-3.5-flash-lite",
    });

    const refused = await built.inject({ method: "GET", url: "/v1/keys" });
    const listed = await built.inject({ method: "GET", url: "/v1/keys", headers: { [SECRET_HEADER]: SECRET } });

    expect(refused.statusCode).toBe(401);
    expect(listed.statusCode).toBe(200);
    expect(listed.json()).toEqual({
      keys: ledger.list(),
      openRouter: balance,
      newsBackupModel: "google/gemini-3.5-flash-lite",
    });
  });

  it("UC50 has no OpenRouter credit without an OpenRouter key, and no route without a ledger", async () => {
    const withLedger = await app(new FakeProvider(), { ledger: new KeyLedger() }).inject({
      method: "GET",
      url: "/v1/keys",
      headers: { [SECRET_HEADER]: SECRET },
    });
    const without = await app(new FakeProvider()).inject({
      method: "GET",
      url: "/v1/keys",
      headers: { [SECRET_HEADER]: SECRET },
    });

    expect(withLedger.json()).toEqual({ keys: [], openRouter: null, newsBackupModel: null });
    expect(without.statusCode).toBe(404);
  });

  it("UC50 a news summary and a chat answer say which key answered and what it cost", async () => {
    const provider = new FakeProvider(
      () => ({
        text: '{"title":"t","summary":"s","body":"b","sentiment":"NEUTRAL"}',
        inputTokens: 1,
        outputTokens: 2,
        keyId: "news:ab12",
      }),
      () => ({ text: "Overbought.", inputTokens: 3, outputTokens: 4, keyId: "openrouter:ZZZZ", cost: 0.5 }),
    );
    const built = app(provider);
    const headers = { [SECRET_HEADER]: SECRET };

    const news = await built.inject({
      method: "POST",
      url: "/v1/news/summary",
      headers,
      payload: {
        model: "m",
        systemPrompt: "p",
        temperature: 0.2,
        maxOutputTokens: 256,
        article: { title: "t", text: "x" },
      },
    });
    const chat = await built.inject({
      method: "POST",
      url: "/v1/chat",
      headers,
      payload: { model: "m", systemPrompt: "p", temperature: 0.2, maxOutputTokens: 256, question: "RSI?" },
    });

    expect(news.json()).toMatchObject({ keyId: "news:ab12" });
    expect(news.json()).not.toHaveProperty("cost");
    expect(chat.json()).toMatchObject({ keyId: "openrouter:ZZZZ", cost: 0.5 });
  });
});

describe("the keys are checked without spending a token", () => {
  /** A fetch that answers from a script and keeps each address and its headers. */
  function recording(responses: (Response | Error)[]) {
    const calls: { url: string; headers: Record<string, string> }[] = [];
    const fetchFn = (async (input: string | URL | Request, init?: RequestInit) => {
      calls.push({ url: String(input), headers: (init?.headers ?? {}) as Record<string, string> });
      const next = responses.shift();
      if (next === undefined || next instanceof Error) {
        throw next ?? new Error("no scripted response left");
      }
      return next;
    }) as typeof fetch;
    return { fetch: fetchFn, calls };
  }

  const stateOf = (ledger: KeyLedger, id: string) => ledger.list().find((key) => key.id === id);

  it("UC50 checks at most once a minute, a caller meanwhile sharing the check in flight, a failing check changing nothing", async () => {
    let time = T0.getTime();
    const ledger = new KeyLedger(() => new Date(time), 60_000);
    let runs = 0;
    let release: () => void = () => undefined;
    ledger.addCheck(() => {
      runs++;
      return new Promise<void>((resolve) => {
        release = resolve;
      });
    });
    ledger.addCheck(async () => {
      throw new Error("network down");
    });

    const first = ledger.checkIfDue();
    const second = ledger.checkIfDue();
    expect(runs).toBe(1);
    release();
    await Promise.all([first, second]);

    time += 59_000;
    await ledger.checkIfDue();
    expect(runs).toBe(1);
    time += 1_000;
    const third = ledger.checkIfDue();
    expect(runs).toBe(2);
    release();
    await third;
  });

  it("UC50 a check marks an unused key working, and keeps a limit or a refusal a real call found", () => {
    const ledger = new KeyLedger(() => T0);
    const unused = ledger.register("chat", "key-1111");
    const limited = ledger.register("chat", "key-2222");
    const refused = ledger.register("openrouter", "key-3333");
    ledger.failed(limited, "429", "RATE_LIMITED");
    ledger.failed(refused, "402", "REFUSED");

    for (const id of [unused, limited, refused, "chat:none"]) {
      ledger.verified(id);
    }

    expect(ledger.list().map((key) => key.state)).toEqual(["OK", "RATE_LIMITED", "REFUSED"]);
  });

  it("UC50 Gemini lists one model per key, the key in a header only, and marks what each key answered", async () => {
    const ledger = new KeyLedger(() => T0);
    const { fetch, calls } = recording([
      json({ models: [] }),
      json({ error: { message: "API key not valid", details: [{ reason: "API_KEY_INVALID" }] } }, 400),
      json({ error: { message: "slow down" } }, 429),
      json({ error: { message: "down" } }, 503),
      new Error("connection reset"),
      json({ error: { message: "bad field" } }, 400),
    ]);
    new GeminiProvider({
      apiKeys: ["key-AAAA", "key-BBBB", "key-CCCC", "key-DDDD", "key-EEEE", "key-FFFF"],
      timeoutMs: 1_000,
      fetch,
      ledger,
      group: "news",
    });

    await ledger.checkIfDue();

    expect(calls).toHaveLength(6);
    for (const [index, call] of calls.entries()) {
      expect(call.url).toBe(`${GEMINI_BASE_URL}/models?pageSize=1`);
      expect(call.headers["x-goog-api-key"]).toBe(["key-AAAA", "key-BBBB", "key-CCCC", "key-DDDD", "key-EEEE", "key-FFFF"][index]);
    }
    expect(ledger.list().map((key) => [key.id, key.state, key.lastError])).toEqual([
      ["news:AAAA", "OK", null],
      ["news:BBBB", "REFUSED", "400"],
      ["news:CCCC", "RATE_LIMITED", "429"],
      ["news:DDDD", "UNUSED", null],
      ["news:EEEE", "UNUSED", null],
      ["news:FFFF", "UNUSED", null],
    ]);
  });

  it("UC50 Gemini without a ledger has nothing to check", async () => {
    const { fetch, calls } = recording([]);

    await new GeminiProvider({ apiKeys: ["key-AAAA"], timeoutMs: 1_000, fetch }).checkKeys();

    expect(calls).toHaveLength(0);
  });

  it("UC50 OpenRouter reads its key's record, a key it does not know being refused", async () => {
    const ledger = new KeyLedger(() => T0);
    const { fetch, calls } = recording([json({ data: {} }), json({ error: {} }, 401)]);
    const chat = openRouter(fetch, ledger);
    new OpenRouterProvider({
      apiKey: "or-key-YYYY",
      models: ["google/gemini-test"],
      timeoutMs: 1_000,
      fetch,
      ledger,
      group: "news_backup",
    });

    await ledger.checkIfDue();

    expect(calls.map((call) => [call.url, call.headers.authorization])).toEqual([
      [`${OPENROUTER_BASE_URL}/key`, "Bearer or-key-ZZZZ"],
      [`${OPENROUTER_BASE_URL}/key`, "Bearer or-key-YYYY"],
    ]);
    expect(stateOf(ledger, "openrouter:ZZZZ")).toMatchObject({ state: "OK" });
    expect(stateOf(ledger, "news_backup:YYYY")).toMatchObject({ state: "REFUSED", lastError: "401" });
    expect(chat.name).toBe("openrouter");
  });

  it("UC50 OpenRouter keeps what it knew when the check fails, and has nothing to check without a ledger", async () => {
    const ledger = new KeyLedger(() => T0);
    const { fetch } = recording([json({}, 500), new Error("connection reset")]);
    const provider = openRouter(fetch, ledger);

    await provider.checkKey();
    await provider.checkKey();
    const without = recording([]);
    await new OpenRouterProvider({ apiKey: "k", models: ["m"], timeoutMs: 1, fetch: without.fetch }).checkKey();

    expect(stateOf(ledger, "openrouter:ZZZZ")).toMatchObject({ state: "UNUSED", lastError: null });
    expect(without.calls).toHaveLength(0);
  });

  it("UC50 GET /v1/keys checks the keys before listing them", async () => {
    const ledger = new KeyLedger(() => T0);
    const id = ledger.register("chat", "key-4444");
    ledger.addCheck(async () => ledger.verified(id));
    const built = buildApp({ sharedSecret: SECRET, provider: new FakeProvider(), limiter: new Bottleneck(), keys: { ledger } });

    const listed = await built.inject({ method: "GET", url: "/v1/keys", headers: { [SECRET_HEADER]: SECRET } });
    await built.close();

    expect(listed.json().keys).toEqual([expect.objectContaining({ id: "chat:4444", state: "OK" })]);
  });
});
