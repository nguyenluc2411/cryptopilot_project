package com.cryptopilot.ai.service.impl;

import com.cryptopilot.ai.calculator.QuotaDay;
import com.cryptopilot.ai.client.AiServiceClient;
import com.cryptopilot.ai.config.AiReviewProperties;
import com.cryptopilot.ai.dto.request.PerformanceReviewRequest;
import com.cryptopilot.ai.dto.response.PerformanceReviewResponse;
import com.cryptopilot.ai.dto.response.ReviewPointResponse;
import com.cryptopilot.ai.entity.AiConfiguration;
import com.cryptopilot.ai.entity.AiPerformanceReview;
import com.cryptopilot.ai.model.PerformanceReviewAnswer;
import com.cryptopilot.ai.model.PerformanceReviewCall;
import com.cryptopilot.ai.model.PerformanceReviewContent;
import com.cryptopilot.ai.model.PerformanceReviewTexts;
import com.cryptopilot.ai.model.ReviewPoint;
import com.cryptopilot.ai.model.enums.MessageStatus;
import com.cryptopilot.ai.repository.AiConfigurationRepository;
import com.cryptopilot.ai.repository.AiMessageRepository;
import com.cryptopilot.ai.repository.AiPerformanceReviewRepository;
import com.cryptopilot.ai.service.AiAssistantService;
import com.cryptopilot.ai.service.PerformanceReviewService;
import com.cryptopilot.billing.EntitlementApi;
import com.cryptopilot.billing.model.enums.Feature;
import com.cryptopilot.common.exception.BusinessException;
import com.cryptopilot.common.exception.ErrorCode;
import com.cryptopilot.common.lock.UserLock;
import com.cryptopilot.journal.JournalApi;
import com.cryptopilot.journal.PerformanceReviewFacts;
import com.cryptopilot.journal.PerformanceReviewQuery;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * The AI review of a Trader's performance (D-169 (5), T-163). Only a plan with {@code AI_PERFORMANCE_CONTEXT} has it
 * (MSG29). The figures are those of the performance insights over the same filters, every block included, sent as
 * aggregates under stable codes and never as trades (BR-51).
 *
 * <p>One call writes the review in Vietnamese and English (D-173 (1)). A review written from the very same figures,
 * compared by their hash, is read back in either language and costs nothing; the newest review of the same filters is
 * otherwise shown marked stale (D-173 (2)). A new one is written for one question of the day's quota (BR-50): under
 * the Trader's AI lock (D-63), in one short transaction, the quota is checked and a PENDING row stored, which is what
 * counts; the AI Service is then called outside any transaction, and the row becomes COMPLETED or FAILED in another. A
 * failure uses no quota and answers MSG31. The model and the temperature are the active configuration's, never named
 * here; the instructions are the review's own. A point keeps only the codes of figures that were sent, a point left
 * with none is dropped, and a review without an action in either language is a failure.
 *
 * <p>Rule: BR-50, BR-51, BR-62; D-63, D-169 (5), D-173.
 */
@Service
public class PerformanceReviewServiceImpl implements PerformanceReviewService {

    private static final Logger log = LoggerFactory.getLogger(PerformanceReviewServiceImpl.class);

    private final AiPerformanceReviewRepository reviews;
    private final AiMessageRepository messages;
    private final AiConfigurationRepository configurations;
    private final AiServiceClient client;
    private final AiReviewProperties properties;
    private final AiAssistantService assistant;
    private final JournalApi journal;
    private final EntitlementApi entitlements;
    private final UserLock locks;
    private final JsonMapper json;
    private final Clock clock;
    private final TransactionTemplate readWrite;
    private volatile String systemPrompt;

    public PerformanceReviewServiceImpl(
            AiPerformanceReviewRepository reviews,
            AiMessageRepository messages,
            AiConfigurationRepository configurations,
            AiServiceClient client,
            AiReviewProperties properties,
            AiAssistantService assistant,
            JournalApi journal,
            EntitlementApi entitlements,
            UserLock locks,
            JsonMapper json,
            Clock clock,
            PlatformTransactionManager transactions) {
        this.reviews = reviews;
        this.messages = messages;
        this.configurations = configurations;
        this.client = client;
        this.properties = properties;
        this.assistant = assistant;
        this.journal = journal;
        this.entitlements = entitlements;
        this.locks = locks;
        this.json = json;
        this.clock = clock;
        this.readWrite = new TransactionTemplate(transactions);
    }

    @Override
    public Optional<PerformanceReviewResponse> latest(UUID userId, PerformanceReviewRequest request) {
        entitlements.requireFeature(userId, Feature.AI_PERFORMANCE_CONTEXT);
        PerformanceReviewFacts facts = journal.performanceReviewFacts(userId, query(request));
        if (facts.trades() < 1) {
            return Optional.empty();
        }
        Map<String, Object> sent = ReviewFacts.of(facts);
        Optional<PerformanceReviewResponse> current = cached(userId, request, ReviewFacts.hash(sent), facts.trades());
        if (current.isPresent()) {
            return current;
        }
        return reviews
                .findTop10ByUserIdAndFilterKeyAndStatusOrderByCreatedAtDesc(
                        userId, filterKey(request), MessageStatus.COMPLETED)
                .stream()
                .map(review -> shown(review, request.languageOrDefault(), facts.trades(), true, userId))
                .flatMap(Optional::stream)
                .findFirst();
    }

    @Override
    public PerformanceReviewResponse review(UUID userId, PerformanceReviewRequest request) {
        entitlements.requireFeature(userId, Feature.AI_PERFORMANCE_CONTEXT);
        PerformanceReviewFacts facts = journal.performanceReviewFacts(userId, query(request));
        if (facts.trades() < 1) {
            throw new BusinessException(ErrorCode.AI_REVIEW_NO_TRADES, "no closed trade matches the filters");
        }
        Map<String, Object> sent = ReviewFacts.of(facts);
        String hash = ReviewFacts.hash(sent);
        Optional<PerformanceReviewResponse> cached = cached(userId, request, hash, facts.trades());
        if (cached.isPresent()) {
            return cached.get();
        }
        AiConfiguration config = configurations
                .findByActiveTrue()
                .orElseThrow(
                        () -> new BusinessException(ErrorCode.AI_REVIEW_UNAVAILABLE, "no AI configuration is active"));
        UUID reviewId = readWrite.execute(status -> {
            locks.lock(AiAssistantServiceImpl.LOCK_SCOPE, userId);
            long used = messages.countQuotaUsesSince(userId, QuotaDay.start(clock.instant()));
            entitlements.checkDailyQuota(userId, Feature.AI_CHAT_DAILY, used);
            return reviews.save(AiPerformanceReview.start(userId, filterKey(request), hash, facts.trades()))
                    .getId();
        });
        PerformanceReviewTexts texts;
        PerformanceReviewAnswer answer;
        try {
            answer = client.reviewPerformance(new PerformanceReviewCall(
                    config.getModelName(),
                    systemPrompt(),
                    config.getTemperature(),
                    Math.max(properties.maxOutputTokens(), config.getMaxOutputTokens()),
                    sent,
                    properties.timeout()));
            texts = grounded(answer.texts(), sent.keySet());
        } catch (RuntimeException failure) {
            log.warn("D-169 review {} failed: {}", reviewId, failure.getMessage());
            settle(reviewId, review -> review.fail());
            throw new BusinessException(ErrorCode.AI_REVIEW_UNAVAILABLE, "the review could not be written", failure);
        }
        String stored = json.writeValueAsString(texts);
        AiPerformanceReview done = settle(
                reviewId,
                review -> review.complete(stored, answer.model(), answer.inputTokens(), answer.outputTokens()));
        PerformanceReviewContent content = texts.in(request.languageOrDefault()).orElseThrow();
        return response(
                done,
                content,
                request.languageOrDefault(),
                facts.trades(),
                config.getDisclaimer(),
                false,
                false,
                userId);
    }

    /** The review written from these very figures, in the language asked for, if there is one. */
    private Optional<PerformanceReviewResponse> cached(
            UUID userId, PerformanceReviewRequest request, String hash, long trades) {
        return reviews.findFirstByUserIdAndFactsHashAndStatusOrderByCreatedAtDesc(userId, hash, MessageStatus.COMPLETED)
                .flatMap(review -> shown(review, request.languageOrDefault(), trades, false, userId));
    }

    /** A stored review read back in {@code language}; empty when the row lacks that language or cannot be read. */
    private Optional<PerformanceReviewResponse> shown(
            AiPerformanceReview review, String language, long currentTrades, boolean stale, UUID userId) {
        return read(review)
                .flatMap(texts -> texts.in(language))
                .map(content -> response(
                        review,
                        content,
                        language,
                        currentTrades,
                        configurations
                                .findByActiveTrue()
                                .map(AiConfiguration::getDisclaimer)
                                .orElse(null),
                        true,
                        stale,
                        userId));
    }

    private Optional<PerformanceReviewTexts> read(AiPerformanceReview review) {
        try {
            return Optional.of(json.readValue(review.getReview(), PerformanceReviewTexts.class));
        } catch (JacksonException e) {
            log.warn("D-169 review {} cannot be read back; a new one will be written", review.getId());
            return Optional.empty();
        }
    }

    private AiPerformanceReview settle(UUID reviewId, Consumer<AiPerformanceReview> change) {
        return readWrite.execute(status -> {
            AiPerformanceReview review = reviews.findById(reviewId).orElseThrow();
            change.accept(review);
            return reviews.save(review);
        });
    }

    private PerformanceReviewResponse response(
            AiPerformanceReview review,
            PerformanceReviewContent content,
            String language,
            long currentTrades,
            String disclaimer,
            boolean cached,
            boolean stale,
            UUID userId) {
        Instant createdAt = review.getCreatedAt();
        return new PerformanceReviewResponse(
                content.summary(),
                points(content.strengths()),
                points(content.weaknesses()),
                points(content.actions()),
                disclaimer,
                review.getTrades(),
                currentTrades,
                language,
                createdAt,
                cached,
                stale,
                assistant.quota(userId));
    }

    private static List<ReviewPointResponse> points(List<ReviewPoint> points) {
        return points.stream()
                .map(point -> new ReviewPointResponse(point.text(), point.evidence()))
                .toList();
    }

    /** Grounds both languages; a review that lacks one of them is a failure (D-173 (1)). */
    static PerformanceReviewTexts grounded(PerformanceReviewTexts texts, Set<String> sent) {
        if (texts.vi() == null || texts.en() == null) {
            throw new IllegalStateException("the review is not written in both languages");
        }
        return new PerformanceReviewTexts(grounded(texts.vi(), sent), grounded(texts.en(), sent));
    }

    /** Keeps, in each point, only codes that were sent; drops a point left with none; refuses a review with no action. */
    static PerformanceReviewContent grounded(PerformanceReviewContent content, Set<String> sent) {
        PerformanceReviewContent kept = new PerformanceReviewContent(
                content.summary().strip(),
                grounded(content.strengths(), sent),
                grounded(content.weaknesses(), sent),
                grounded(content.actions(), sent));
        if (kept.summary().isEmpty() || kept.actions().isEmpty()) {
            throw new IllegalStateException("the review has no summary or no action that cites a figure");
        }
        return kept;
    }

    private static List<ReviewPoint> grounded(List<ReviewPoint> points, Set<String> sent) {
        return points.stream()
                .filter(point -> !point.text().isBlank())
                .map(point -> new ReviewPoint(
                        point.text().strip(),
                        List.copyOf(new LinkedHashSet<>(
                                point.evidence().stream().filter(sent::contains).toList()))))
                .filter(point -> !point.evidence().isEmpty())
                .limit(3)
                .toList();
    }

    /** The cache key of the filters: each one, defaults spelled out, so equal filters give equal keys. */
    static String filterKey(PerformanceReviewRequest request) {
        return "from=" + Objects.toString(request.from(), "-")
                + ";to=" + Objects.toString(request.to(), "-")
                + ";market=" + Objects.toString(request.market(), "ALL")
                + ";source=" + Objects.toString(request.source(), "SIMULATED")
                + ";pair=" + Objects.toString(request.pairId(), "-")
                + ";strategy=" + Objects.toString(request.strategyId(), "-");
    }

    private static PerformanceReviewQuery query(PerformanceReviewRequest request) {
        return new PerformanceReviewQuery(
                request.from(),
                request.to(),
                request.market(),
                request.source(),
                request.pairId(),
                request.strategyId());
    }

    /** The review's instructions, read once from the configured resource. */
    private String systemPrompt() {
        String prompt = systemPrompt;
        if (prompt == null) {
            try {
                prompt = properties.prompt().getContentAsString(StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException("the performance review prompt cannot be read", e);
            }
            systemPrompt = prompt;
        }
        return prompt;
    }
}
