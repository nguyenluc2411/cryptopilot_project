import { LlmError, type ChatProvider, type ChatRequest, type GenerateResult } from "./provider.js";

/**
 * Two providers behind one: the second answers a question the first could not, whatever the reason, so an overloaded
 * model or a spent quota does not reach the Trader. Once the caller's deadline has passed the second is not called,
 * since nobody waits for its answer. When both fail, a failure that may pass later is reported before a final one:
 * the question itself was not shown to be at fault.
 */
export class FallbackChatProvider implements ChatProvider {
  readonly name: string;

  constructor(
    private readonly first: ChatProvider,
    private readonly second: ChatProvider,
    private readonly warn?: (message: string) => void,
  ) {
    this.name = `${first.name}+${second.name}`;
  }

  async generateText(request: ChatRequest): Promise<GenerateResult> {
    let failed: LlmError;
    try {
      return await this.first.generateText(request);
    } catch (error) {
      if (!(error instanceof LlmError) || request.signal?.aborted) {
        throw error;
      }
      failed = error;
    }
    this.warn?.(`${this.first.name} failed (${failed.kind}), asking ${this.second.name}: ${failed.message}`);
    try {
      return await this.second.generateText(request);
    } catch (error) {
      throw error instanceof LlmError && !error.retryable && failed.retryable ? failed : error;
    }
  }
}
