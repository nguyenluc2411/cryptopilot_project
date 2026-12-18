import type { KeyStatus } from "../llm/keys.js";
import type { OpenRouterBalance } from "../llm/openrouterAccount.js";

/** `GET /v1/keys`: every key's state since the service started, and the OpenRouter credit when it has a key. */
export interface KeysResponse {
  keys: KeyStatus[];
  openRouter: OpenRouterBalance | null;
}
