import { describe, expect, it } from "vitest";
import { loadEnv } from "../src/config/env.js";
import { createLimiter } from "../src/limiter/limiter.js";
import { createChatProvider, createProvider } from "../src/llm/index.js";
import { GeminiProvider } from "../src/llm/gemini.js";
import { unfence } from "../src/prompts/newsSummary.js";

const VALID = { AI_SERVICE_SHARED_SECRET: "x".repeat(32), LLM_API_KEY: " key-a , ,key-b " };

describe("environment", () => {
  it("applies the defaults and splits the key list", () => {
    const env = loadEnv(VALID);

    expect(env).toMatchObject({
      HOST: "127.0.0.1",
      PORT: 7070,
      LLM_PROVIDER: "gemini",
      LLM_API_KEY: ["key-a", "key-b"],
      LLM_TIMEOUT_MS: 60_000,
      LLM_REQUESTS_PER_MINUTE: 10,
      LLM_MAX_CONCURRENT: 2,
    });
    expect(env.GEMINI_THINKING_LEVEL).toBeUndefined();
    expect(env.LLM_CHAT_API_KEY).toBeUndefined();
    expect(env).toMatchObject({ LLM_CHAT_REQUESTS_PER_MINUTE: 10, LLM_CHAT_MAX_CONCURRENT: 2 });
    expect(2 * env.LLM_CHAT_TIMEOUT_MS + 1_000).toBeLessThanOrEqual(env.LLM_CHAT_BUDGET_MS);
    expect(env.LLM_CHAT_BUDGET_MS).toBe(60_000);
    expect(env).toMatchObject({ OPENROUTER_NEWS_MODEL: "google/gemini-3.5-flash-lite", LLM_NEWS_BUDGET_MS: 125_000 });
    expect(2 * env.LLM_TIMEOUT_MS + 1_000).toBeLessThan(env.LLM_NEWS_BUDGET_MS);
  });

  it("NSF11 reads the news backup's model and budget, takes a blank model as the default, and allows Gemini only", () => {
    expect(
      loadEnv({ ...VALID, OPENROUTER_NEWS_MODEL: "google/gemini-3.5-flash-lite", LLM_NEWS_BUDGET_MS: "90000" }),
    ).toMatchObject({ OPENROUTER_NEWS_MODEL: "google/gemini-3.5-flash-lite", LLM_NEWS_BUDGET_MS: 90_000 });
    expect(loadEnv({ ...VALID, OPENROUTER_NEWS_MODEL: " " }).OPENROUTER_NEWS_MODEL).toBe("google/gemini-3.5-flash-lite");
    for (const model of ["anthropic/claude-haiku-5.5", "anthropic/claude-opus-5.5"]) {
      expect(() => loadEnv({ ...VALID, OPENROUTER_NEWS_MODEL: model })).toThrow(
        /OPENROUTER_NEWS_MODEL: only google\/gemini-3\.5-flash-lite is allowed/,
      );
    }
  });

  it("NSF16 reads the assistant's own keys and limits, and takes a blank key list as none", () => {
    const env = loadEnv({
      ...VALID,
      LLM_CHAT_API_KEY: " chat-a, chat-b ",
      LLM_CHAT_REQUESTS_PER_MINUTE: "5",
      LLM_CHAT_MAX_CONCURRENT: "1",
    });

    expect(env).toMatchObject({
      LLM_CHAT_API_KEY: ["chat-a", "chat-b"],
      LLM_CHAT_REQUESTS_PER_MINUTE: 5,
      LLM_CHAT_MAX_CONCURRENT: 1,
    });
    expect(loadEnv({ ...VALID, LLM_CHAT_API_KEY: "  " }).LLM_CHAT_API_KEY).toBeUndefined();
    expect(() => loadEnv({ ...VALID, LLM_CHAT_API_KEY: " , " })).toThrow(/LLM_CHAT_API_KEY: needs at least one key/);
  });

  it("NSF16 reads the second provider's settings, and takes a blank key as none", () => {
    expect(loadEnv({ ...VALID, OPENROUTER_API_KEY: " " })).toMatchObject({
      OPENROUTER_API_KEY: undefined,
      OPENROUTER_CHAT_MODELS: ["google/gemini-3.5-flash-lite", "anthropic/claude-haiku-5.5"],
      OPENROUTER_FIRST: true,
    });
    expect(
      loadEnv({
        ...VALID,
        OPENROUTER_API_KEY: " or-key ",
        OPENROUTER_CHAT_MODELS: " anthropic/claude-haiku-5.5, google/gemini-3.5-flash-lite",
        OPENROUTER_FIRST: "false",
      }),
    ).toMatchObject({
      OPENROUTER_API_KEY: "or-key",
      OPENROUTER_CHAT_MODELS: ["anthropic/claude-haiku-5.5", "google/gemini-3.5-flash-lite"],
      OPENROUTER_FIRST: false,
    });
    expect(() => loadEnv({ ...VALID, OPENROUTER_CHAT_MODELS: " , " })).toThrow(/needs at least one model/);
    // A name left blank in .env is not set: the service starts with the defaults.
    expect(loadEnv({ ...VALID, OPENROUTER_CHAT_MODELS: "", OPENROUTER_FIRST: " " })).toMatchObject({
      OPENROUTER_CHAT_MODELS: ["google/gemini-3.5-flash-lite", "anthropic/claude-haiku-5.5"],
      OPENROUTER_FIRST: true,
    });
  });

  it.each(["google/gemini-3.5-flash", "google/gemini-3.5-flash-lite,anthropic/claude-opus-5.5", "openrouter/auto"])(
    "NSF16 does not start with a paid model outside the two allowed: %s",
    (models) => {
      expect(() => loadEnv({ ...VALID, OPENROUTER_CHAT_MODELS: models })).toThrow(
        /OPENROUTER_CHAT_MODELS\.\d: only google\/gemini-3\.5-flash-lite and anthropic\/claude-haiku-5\.5 are allowed/,
      );
    },
  );

  it("names every wrong variable and echoes no value", () => {
    const attempt = () =>
      loadEnv({ AI_SERVICE_SHARED_SECRET: "too-short-secret", LLM_API_KEY: " , ", PORT: "99999", LLM_PROVIDER: "x" });

    expect(attempt).toThrow(/AI_SERVICE_SHARED_SECRET: must be at least 32 characters/);
    expect(attempt).toThrow(/LLM_API_KEY: needs at least one key/);
    expect(attempt).toThrow(/PORT/);
    expect(attempt).toThrow(/LLM_PROVIDER/);
    expect(attempt).not.toThrow(/too-short-secret/);
  });

  it("reads the optional provider settings", () => {
    const env = loadEnv({ ...VALID, LLM_BASE_URL: "https://proxy.example.com", GEMINI_THINKING_LEVEL: "low", PORT: "8081" });

    expect(env.LLM_BASE_URL).toBe("https://proxy.example.com");
    expect(env.GEMINI_THINKING_LEVEL).toBe("low");
    expect(env.PORT).toBe(8081);
  });
});

describe("wiring", () => {
  it("builds the provider the environment names, with and without the optional settings", () => {
    expect(createProvider(loadEnv(VALID))).toBeInstanceOf(GeminiProvider);
    const configured = createProvider(
      loadEnv({ ...VALID, LLM_BASE_URL: "https://proxy.example.com", GEMINI_THINKING_LEVEL: "minimal" }),
    );
    expect(configured.name).toBe("gemini");
  });

  it("NSF16 the assistant calls Gemini with its own key, or the shared one when it has none", async () => {
    const keys: string[] = [];
    const fetchFn = (async (_input: string | URL | Request, init?: RequestInit) => {
      keys.push((init?.headers as Record<string, string>)["x-goog-api-key"] ?? "");
      return new Response(JSON.stringify({ candidates: [{ content: { parts: [{ text: "ok" }] } }] }));
    }) as typeof fetch;
    const chat = {
      model: "m",
      systemPrompt: "s",
      turns: [{ role: "user" as const, text: "q" }],
      temperature: 0,
      maxOutputTokens: 16,
    };

    await createChatProvider(loadEnv({ ...VALID, LLM_CHAT_API_KEY: "chat-a" }), fetchFn).generateText(chat);
    await createChatProvider(loadEnv(VALID), fetchFn).generateText(chat);
    await createProvider(loadEnv({ ...VALID, LLM_CHAT_API_KEY: "chat-a" }), fetchFn).generateText(chat);

    expect(keys).toEqual(["chat-a", "key-a", "key-a"]);
  });

  it("NSF16 with an OpenRouter key OpenRouter is asked first and the free keys last, or the other way round", async () => {
    const asked = async (extra: Record<string, string>) => {
      const hosts: string[] = [];
      const fetchFn = (async (input: string | URL | Request) => {
        hosts.push(new URL(String(input)).host);
        return new Response("{}", { status: 503 });
      }) as typeof fetch;
      const warnings: string[] = [];
      const provider = createChatProvider(loadEnv({ ...VALID, ...extra }), fetchFn, (message) => warnings.push(message));
      await expect(
        provider.generateText({
          model: "m",
          systemPrompt: "s",
          turns: [{ role: "user", text: "q" }],
          temperature: 0,
          maxOutputTokens: 16,
        }),
      ).rejects.toMatchObject({ kind: "UNAVAILABLE" });
      return { name: provider.name, hosts, warnings: warnings.length };
    };
    const gemini = "generativelanguage.googleapis.com";

    // Gemini is retried only as the last resort; asked first, it leaves the time to OpenRouter.
    expect(await asked({ OPENROUTER_API_KEY: "or-key", OPENROUTER_FIRST: "false" })).toEqual({
      name: "gemini+openrouter",
      hosts: [gemini, "openrouter.ai"],
      warnings: 1,
    });
    expect(await asked({ OPENROUTER_API_KEY: "or-key" })).toEqual({
      name: "openrouter+gemini",
      hosts: ["openrouter.ai", gemini, gemini],
      warnings: 1,
    });
  });

  it.each([
    ["claude-haiku-5.5", "gemini-3.5-flash-lite"],
    ["gemini-3.1-flash-lite", "gemini-3.1-flash-lite"],
  ])("UC50 with %s chosen the free keys answer with %s, and say so", async (chosen, asked) => {
    const urls: string[] = [];
    const fetchFn = (async (input: string | URL | Request) => {
      urls.push(String(input));
      return new Response(JSON.stringify({ candidates: [{ content: { parts: [{ text: "ok" }] } }] }));
    }) as typeof fetch;

    const answer = await createChatProvider(loadEnv(VALID), fetchFn).generateText({
      model: chosen,
      systemPrompt: "s",
      turns: [{ role: "user", text: "q" }],
      temperature: 0,
      maxOutputTokens: 16,
    });

    expect(answer.model).toBe(asked);
    expect(urls).toEqual([expect.stringContaining(`/models/${asked}:generateContent`)]);
  });

  it("builds a limiter that queues instead of refusing", async () => {
    const limiter = createLimiter({ requestsPerMinute: 2, maxConcurrent: 1 });

    await expect(Promise.all([1, 2].map((n) => limiter.schedule(async () => n)))).resolves.toEqual([1, 2]);
    expect(await limiter.currentReservoir()).toBe(0);
    await limiter.stop({ dropWaitingJobs: true });
  });

  it("unwraps a fenced answer and leaves a plain one alone", () => {
    expect(unfence('```json\n{"a":1}\n```')).toBe('{"a":1}');
    expect(unfence('```\n{"a":1}```')).toBe('{"a":1}');
    expect(unfence('  {"a":1} ')).toBe('{"a":1}');
  });
});
