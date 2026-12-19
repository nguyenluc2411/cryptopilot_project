import type { KeyStatus } from "../llm/keys.js";
import type { OpenRouterBalance } from "../llm/openrouterAccount.js";

/**
 * `GET /v1/keys`: every key's state since the service started, the OpenRouter credit when it has a key, and the model
 * the news summaries fall back to there (null without an OpenRouter key: no backup).
 */
export interface KeysResponse {
  keys: KeyStatus[];
  openRouter: OpenRouterBalance | null;
  newsBackupModel: string | null;
}
