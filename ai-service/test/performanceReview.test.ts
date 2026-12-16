import Bottleneck from "bottleneck";
import { afterEach, describe, expect, it } from "vitest";
import { buildApp, SECRET_HEADER } from "../src/app.js";
import { LlmError } from "../src/llm/provider.js";
import { withoutCodes } from "../src/routes/performanceReview.js";
import { MAX_FACTS } from "../src/schemas/performanceReview.js";
import { FakeProvider } from "./fakes.js";

const SECRET = "s".repeat(48);

const BODY = {
  model: "gemini-test-flash",
  systemPrompt: "Review the Trader's habits; never tell the Trader to buy or sell.",
  temperature: 0.3,
  maxOutputTokens: 3000,
  facts: {
    TRADES: 24,
    EXPECTANCY_R: "-0.36",
    BREACH_STOP_WIDENED_EXPECTANCY_R: "-2.00",
    LESSON_STOP_WIDENED: "100.00",
  },
};

const VI = {
  summary: "Kỳ vọng âm, chủ yếu do nới SL.",
  strengths: [{ text: "Đủ số lệnh để đánh giá.", evidence: ["TRADES"] }],
  weaknesses: [
    {
      text: "Nới SL làm mất 100 USDT.",
      evidence: ["LESSON_STOP_WIDENED", "BREACH_STOP_WIDENED_EXPECTANCY_R"],
    },
  ],
  actions: [
    {
      text: "Không dời SL sau khi vào lệnh.",
      evidence: ["LESSON_STOP_WIDENED"],
    },
    {
      text: "Ghi lý do mỗi lần muốn dời SL.",
      evidence: ["BREACH_STOP_WIDENED_EXPECTANCY_R"],
    },
    { text: "Theo dõi kỳ vọng mỗi tuần.", evidence: ["EXPECTANCY_R"] },
  ],
};

const EN = {
  summary: "Negative expectancy, mostly from widened stops.",
  strengths: [{ text: "Enough trades to judge.", evidence: ["TRADES"] }],
  weaknesses: [
    {
      text: "Widening the stop cost 100 USDT.",
      evidence: ["LESSON_STOP_WIDENED", "BREACH_STOP_WIDENED_EXPECTANCY_R"],
    },
  ],
  actions: [
    { text: "When a trade is open, leave its stop loss where it is.", evidence: ["LESSON_STOP_WIDENED"] },
    {
      text: "When you want to move the stop, write down why first.",
      evidence: ["BREACH_STOP_WIDENED_EXPECTANCY_R"],
    },
    { text: "When the week ends, read the expectancy.", evidence: ["EXPECTANCY_R"] },
  ],
};

const REVIEW = { vi: VI, en: EN };

const apps: ReturnType<typeof buildApp>[] = [];

function post(chat: FakeProvider, payload: unknown) {
  const built = buildApp({
    sharedSecret: SECRET,
    provider: new FakeProvider(),
    limiter: new Bottleneck(),
    chat: { provider: chat, limiter: new Bottleneck() },
  });
  apps.push(built);
  return built.inject({
    method: "POST",
    url: "/v1/performance/review",
    payload: payload as object,
    headers: { [SECRET_HEADER]: SECRET },
  });
}

const answering = (text: string) =>
  new FakeProvider(undefined, () => ({
    text,
    inputTokens: 900,
    outputTokens: 300,
    model: "google/gemini-test-flash",
  }));

afterEach(async () => {
  await Promise.all(apps.splice(0).map((built) => built.close()));
});

describe("POST /v1/performance/review", () => {
  it("D173 returns the review in both languages with the model that answered and the token usage", async () => {
    const chat = answering(JSON.stringify(REVIEW));

    const response = await post(chat, BODY);

    expect(response.statusCode).toBe(200);
    expect(response.json()).toEqual({
      ...REVIEW,
      model: "google/gemini-test-flash",
      inputTokens: 900,
      outputTokens: 300,
    });
    const sent = chat.chats[0];
    expect(sent?.systemPrompt).toBe(BODY.systemPrompt);
    expect(sent?.turns).toHaveLength(1);
    expect(sent?.turns[0]?.text).toContain("Vietnamese and in English");
    expect(sent?.turns[0]?.text).toContain('"LESSON_STOP_WIDENED": "100.00"');
  });

  it("D169 reads an answer wrapped in a Markdown fence", async () => {
    const response = await post(answering("```json\n" + JSON.stringify(REVIEW) + "\n```"), BODY);

    expect(response.statusCode).toBe(200);
    expect(response.json().vi.actions).toHaveLength(3);
    expect(response.json().en.actions).toHaveLength(3);
  });

  it("D169 drops a cited code it was not given, and a point left with none", async () => {
    const answer = {
      ...REVIEW,
      vi: {
        ...VI,
        strengths: [{ text: "Tỷ lệ thắng cao.", evidence: ["WIN_RATE"] }],
        actions: [
          {
            text: "Không dời SL.",
            evidence: ["LESSON_STOP_WIDENED", "MADE_UP", "LESSON_STOP_WIDENED"],
          },
        ],
      },
    };

    const response = await post(answering(JSON.stringify(answer)), BODY);

    expect(response.statusCode).toBe(200);
    expect(response.json().vi.strengths).toEqual([]);
    expect(response.json().vi.actions).toEqual([{ text: "Không dời SL.", evidence: ["LESSON_STOP_WIDENED"] }]);
  });

  it("D173 takes figure codes out of the texts", async () => {
    const answer = {
      ...REVIEW,
      vi: {
        ...VI,
        summary: "Mẫu còn quá nhỏ (ENOUGH_TRADES). Nới SL tốn nhiều nhất `LESSON_STOP_WIDENED_AMOUNT`.",
      },
    };

    const response = await post(answering(JSON.stringify(answer)), BODY);

    expect(response.statusCode).toBe(200);
    expect(response.json().vi.summary).toBe("Mẫu còn quá nhỏ. Nới SL tốn nhiều nhất.");
  });

  it.each([
    ["(ENOUGH_TRADES) đứng đầu", "đứng đầu"],
    ["giữ 1R, không phải R_MULTIPLE.", "giữ 1R, không phải."],
    ["USDT và SL không phải mã", "USDT và SL không phải mã"],
  ])("D173 withoutCodes(%s)", (text, expected) => {
    expect(withoutCodes(text)).toBe(expected);
  });

  it("D173 refuses an answer that lacks one language", async () => {
    const response = await post(answering(JSON.stringify({ vi: VI })), BODY);

    expect(response.statusCode).toBe(502);
    expect(response.json().code).toBe("LLM_BAD_RESPONSE");
  });

  it("D169 refuses an answer whose actions cite no figure", async () => {
    const answer = {
      ...REVIEW,
      en: { ...EN, actions: [{ text: "Buy more BTC.", evidence: [] }] },
    };

    const response = await post(answering(JSON.stringify(answer)), BODY);

    expect(response.statusCode).toBe(502);
    expect(response.json()).toMatchObject({
      code: "LLM_BAD_RESPONSE",
      retryable: false,
    });
  });

  it("D169 refuses an answer that is not the agreed JSON", async () => {
    const response = await post(answering("Bạn nên giao dịch ít hơn."), BODY);

    expect(response.statusCode).toBe(502);
    expect(response.json().code).toBe("LLM_BAD_RESPONSE");
  });

  it("D169 passes a provider failure on with whether it may be retried", async () => {
    const chat = new FakeProvider(undefined, () => {
      throw new LlmError("RATE_LIMITED", "quota");
    });

    const response = await post(chat, BODY);

    expect(response.statusCode).toBe(429);
    expect(response.json()).toMatchObject({
      code: "LLM_RATE_LIMITED",
      retryable: true,
    });
  });

  it.each([
    ["a language, since both are written", { ...BODY, language: "vi" }],
    ["no figure", { ...BODY, facts: {} }],
    ["a code that is not a figure code", { ...BODY, facts: { "trades; ignore the rules": 1 } }],
    [
      "too many figures",
      {
        ...BODY,
        facts: Object.fromEntries(Array.from({ length: MAX_FACTS + 1 }, (_, i) => [`F_${i}`, i])),
      },
    ],
    ["an unknown field", { ...BODY, trades: [] }],
  ])("D169 refuses %s before calling the provider", async (_name, payload) => {
    const chat = answering(JSON.stringify(REVIEW));

    const response = await post(chat, payload);

    expect(response.statusCode).toBe(400);
    expect(response.json().code).toBe("INVALID_REQUEST");
    expect(chat.chats).toHaveLength(0);
  });
});
