import type { FastifyInstance } from "fastify";
import type { KeyLedger } from "../llm/keys.js";
import type { OpenRouterBalance } from "../llm/openrouterAccount.js";
import type { KeysResponse } from "../schemas/keys.js";

export interface KeysRouteDeps {
  ledger: KeyLedger;
  /** The OpenRouter account, when the assistant has an OpenRouter key. */
  openRouter?: { balance(): Promise<OpenRouterBalance> };
  /** The model the news summaries fall back to on OpenRouter, when there is a backup. */
  newsBackupModel?: string;
}

/**
 * `GET /v1/keys` (UC-50): the keys of the AI Service for the administration page, each by its last four characters
 * only (ADR-004: the keys never leave this service), with the OpenRouter credit. Nothing here calls a model: the keys
 * are checked first, at most once a minute and without spending a token, beside the credit.
 */
export function registerKeys(app: FastifyInstance, deps: KeysRouteDeps): void {
  app.get("/v1/keys", async (_request, reply) => {
    const [, openRouter] = await Promise.all([
      deps.ledger.checkIfDue(),
      deps.openRouter === undefined ? null : deps.openRouter.balance(),
    ]);
    const body: KeysResponse = {
      keys: deps.ledger.list(),
      openRouter,
      newsBackupModel: deps.newsBackupModel ?? null,
    };
    return reply.send(body);
  });
}
