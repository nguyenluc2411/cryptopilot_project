package com.cryptopilot.community.service.impl;

import com.cryptopilot.common.exception.ErrorCode;
import com.cryptopilot.common.exception.FieldValidationException;
import com.cryptopilot.common.exception.ResourceNotFoundException;
import com.cryptopilot.community.dto.request.PostRequest;
import com.cryptopilot.community.dto.response.PostDetailResponse;
import com.cryptopilot.community.entity.ForumPost;
import com.cryptopilot.community.entity.PostMedia;
import com.cryptopilot.community.event.PostMediaReleased;
import com.cryptopilot.community.model.CheckedMedia;
import com.cryptopilot.community.model.PlanShare;
import com.cryptopilot.community.model.enums.OfficialCategory;
import com.cryptopilot.community.model.enums.PostMediaType;
import com.cryptopilot.community.model.enums.PostSentiment;
import com.cryptopilot.community.model.enums.PostStatus;
import com.cryptopilot.community.model.enums.PostType;
import com.cryptopilot.community.repository.ForumPostRepository;
import com.cryptopilot.community.repository.PostMediaRepository;
import com.cryptopilot.community.repository.PostReportRepository;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Writes a post together with its files, for a Trader's posts and an administrator's announcements alike.
 *
 * <p>The files are checked against the media storage before the transaction opens, so no database connection is held
 * while the storage answers; the transaction then writes the post and its file rows. Files a post no longer carries —
 * all of them when it is deleted, the ones an edit leaves out — are released with {@link PostMediaReleased} inside that
 * transaction and deleted from the storage after it commits (SRS 3.7.2). A deleted post that is hidden or reported
 * keeps its files as the evidence of the moderation, and an edit of a reported post cannot drop any.
 *
 * <p>A Trader's new post may share one of the Trader's plans (D-165): the plan is checked and its snapshot taken
 * before the transaction, written with the post, and tagged with the pair's base coin. The partial unique index on the
 * shared plan settles two posts that share the same plan at once: one is written, the other gets MSG66.
 *
 * <p>Rule: UC-27, UC-28, UC-29, UC-44; BR-43, BR-44, BR-47; D-98, D-165.
 */
@Component
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class PostWriter {

    /** The partial unique index that keeps one post per shared plan (V82). */
    static final String SHARED_PLAN_INDEX = "uq_forum_post_shared_plan";

    private final ForumPostRepository posts;
    private final PostMediaRepository media;
    private final PostReportRepository reports;
    private final PostAssembler assembler;
    private final MediaRules rules;
    private final MentionResolver mentions;
    private final SharedPlans sharedPlans;
    private final ApplicationEventPublisher events;
    private final TransactionOperations transactions;
    private final Clock clock;

    /**
     * Publishes a post of {@code author}: a Trader's, or an announcement when {@code official}.
     *
     * @throws com.cryptopilot.common.exception.BusinessException MSG01 per field, MSG32, MSG29,
     *     {@code MEDIA_STORAGE_UNAVAILABLE}, MSG41 for a plan that is not the author's or MSG66 for a plan that cannot
     *     be shared
     */
    PostDetailResponse create(UUID author, PostRequest request, boolean official) {
        requireCategoryOnlyWhenOfficial(request, official);
        requirePlanOnlyOnATradersPost(request, official);
        PlanShare share = request.planId() == null ? null : sharedPlans.prepare(author, request.planId());
        Set<UUID> coins = withBaseCoin(assembler.coinTags(request.coins()), share == null ? null : share.baseCoinId());
        List<CheckedMedia> files = rules.check(author, request.media(), Map.of(), !official);
        return transactions.execute(status -> {
            ForumPost post = official
                    ? ForumPost.announce(
                            author,
                            categoryOf(request),
                            request.title(),
                            request.content(),
                            request.marketType(),
                            coins)
                    : ForumPost.publish(author, request.title(), request.content(), request.marketType(), coins);
            post.carry(typeOf(files));
            post.lean(sentimentOf(request, share));
            if (share != null) {
                post.sharePlan(share.planId(), sharedPlans.json(share, clock.instant()));
            }
            posts.save(post);
            write(post, files, Map.of());
            flush(files, share);
            mentions.mention(post.getId(), null, author, request.mentions());
            return assembler.detail(post, author);
        });
    }

    /**
     * Replaces the content and files of the post {@code lookup} finds and that is neither deleted nor hidden; MSG41
     * otherwise. A hidden post is kept as moderation saw it. A post whose files are the evidence of the moderation
     * keeps every file it carries: its text, coins and market may change and files may be added, but an edit that
     * drops one is refused with MSG56.
     *
     * <p>Rule: BR-47; D-99.
     *
     * <p>Reference: Evans, E. <i>Domain-Driven Design</i> (Addison-Wesley, 2003), ch. 6.
     *
     * @param caller who edits it, in whose folder new files must be
     * @param trader whether the caller is a Trader, whose new videos need video posting
     */
    PostDetailResponse update(
            UUID caller, UUID postId, PostRequest request, Function<UUID, Optional<ForumPost>> lookup, boolean trader) {
        ForumPost found = revisable(postId, lookup);
        requireCategoryOnlyWhenOfficial(request, found.isOfficial());
        requireSamePlan(request, found);
        Set<UUID> coins = withBaseCoin(assembler.coinTags(request.coins()), sharedPlans.baseCoin(found));
        Map<String, PostMedia> attached = byKey(found.getId());
        List<CheckedMedia> files = rules.check(caller, request.media(), attached, trader);
        requireEvidenceKept(found.getId(), files, attached);
        return transactions.execute(status -> {
            ForumPost post = revisable(postId, lookup);
            Map<String, PostMedia> current = byKey(post.getId());
            // A report may have come in since the check above.
            requireEvidenceKept(post.getId(), files, current);
            post.revise(request.title(), request.content(), request.marketType(), coins);
            if (post.isOfficial()) {
                post.categorize(categoryOf(request));
            }
            post.carry(typeOf(files));
            post.lean(request.sentiment());
            post.markEdited(clock.instant());
            write(post, files, current);
            flush(files, null);
            mentions.mention(post.getId(), null, post.getAuthorId(), request.mentions());
            return assembler.detail(post, caller);
        });
    }

    /**
     * Deletes the post {@code lookup} finds and that is not deleted (BR-47); MSG41 otherwise. Its files are released,
     * unless the post is hidden or has a report not decided yet or decided against it: they are then kept as the
     * evidence of the moderation (D-99).
     */
    void delete(UUID postId, Function<UUID, Optional<ForumPost>> lookup) {
        transactions.executeWithoutResult(status -> {
            ForumPost post = editable(postId, lookup);
            boolean evidence = post.getStatus() == PostStatus.HIDDEN || reports.holdsEvidence(post.getId());
            post.delete();
            if (!evidence) {
                release(post.getId(), media.findAllByPostIdOrderBySortOrderAsc(post.getId()));
            }
        });
    }

    private void write(ForumPost post, List<CheckedMedia> files, Map<String, PostMedia> current) {
        Set<String> named = new HashSet<>();
        for (int position = 0; position < files.size(); position++) {
            CheckedMedia file = files.get(position);
            named.add(file.publicId());
            if (file.kept()) {
                PostMedia row = current.get(file.publicId());
                if (row == null) {
                    // An edit of the same post removed it between the check and this transaction.
                    throw MediaRules.invalid("file " + file.publicId() + " is no longer on the post", file.publicId());
                }
                row.moveTo(position);
            } else {
                media.save(PostMedia.attach(
                        post.getId(),
                        file.type(),
                        file.publicId(),
                        file.upload().url(),
                        file.upload().thumbnailUrl(),
                        file.upload().bytes(),
                        file.upload().durationSeconds(),
                        file.upload().width(),
                        file.upload().height(),
                        position));
            }
        }
        List<PostMedia> dropped = current.values().stream()
                .filter(Predicate.not(row -> named.contains(row.getStoragePublicId())))
                .toList();
        dropped.forEach(media::delete);
        release(post.getId(), dropped);
    }

    /**
     * Writes the post and its file rows. Two posts that name the same new file at the same moment both pass the check;
     * {@code uq_post_media_storage_public_id} lets one attach it, and the other is refused like any file already
     * attached (MSG32). Two posts that share the same plan at the same moment both pass {@link
     * SharedPlans#requireNotShared}; {@code uq_forum_post_shared_plan} lets one be written, and the other is refused
     * with MSG66 (D-165 (4)).
     */
    private void flush(List<CheckedMedia> files, PlanShare share) {
        try {
            posts.flush();
        } catch (DataIntegrityViolationException raced) {
            if (share != null
                    && Objects.toString(raced.getMostSpecificCause().getMessage(), "")
                            .contains(SHARED_PLAN_INDEX)) {
                throw SharedPlans.alreadyShared(share.planId());
            }
            String keys = files.stream().map(CheckedMedia::publicId).collect(Collectors.joining(", "));
            throw MediaRules.invalid("a file of " + keys + " was attached to another post meanwhile", keys);
        }
    }

    private void release(UUID postId, List<PostMedia> rows) {
        if (rows.isEmpty()) {
            return;
        }
        List<PostMediaReleased.File> files = new ArrayList<>();
        for (PostMedia row : rows) {
            files.add(new PostMediaReleased.File(row.getMediaType(), row.getStoragePublicId()));
        }
        events.publishEvent(new PostMediaReleased(postId, files));
    }

    /**
     * Refuses an edit that drops a file of a post whose files are the evidence of the moderation: 400
     * {@code MEDIA_KEPT_AS_EVIDENCE}, MSG56 under {@code media}.
     *
     * <p>Rule: BR-47; D-99.
     */
    private void requireEvidenceKept(UUID postId, List<CheckedMedia> files, Map<String, PostMedia> current) {
        Set<String> named = files.stream().map(CheckedMedia::publicId).collect(Collectors.toSet());
        if (!named.containsAll(current.keySet()) && reports.holdsEvidence(postId)) {
            ErrorCode kept = ErrorCode.MEDIA_KEPT_AS_EVIDENCE;
            throw new FieldValidationException(
                    kept,
                    "post " + postId + " keeps its files as the evidence of the moderation",
                    Map.of("media", kept.messageCode()));
        }
    }

    private Map<String, PostMedia> byKey(UUID postId) {
        return media.findAllByPostIdOrderBySortOrderAsc(postId).stream()
                .collect(Collectors.toMap(PostMedia::getStoragePublicId, Function.identity()));
    }

    private static ForumPost editable(UUID postId, Function<UUID, Optional<ForumPost>> lookup) {
        return lookup.apply(postId)
                .filter(post -> !post.isDeleted())
                .orElseThrow(() -> new ResourceNotFoundException("Post", postId));
    }

    private static ForumPost revisable(UUID postId, Function<UUID, Optional<ForumPost>> lookup) {
        return lookup.apply(postId)
                .filter(post -> !post.isDeleted() && post.getStatus() != PostStatus.HIDDEN)
                .orElseThrow(() -> new ResourceNotFoundException("Post", postId));
    }

    /** Only a Trader's new post shares a plan (D-165); an announcement naming one is refused under {@code planId}. */
    private static void requirePlanOnlyOnATradersPost(PostRequest request, boolean official) {
        if (official && request.planId() != null) {
            throw new FieldValidationException("an official post shares no plan", Map.of("planId", "MSG01"));
        }
    }

    /**
     * A post's plan never changes (D-165 (1)): an edit may leave {@code planId} out or repeat the post's own; any
     * other value is refused under {@code planId}.
     */
    private static void requireSamePlan(PostRequest request, ForumPost post) {
        if (request.planId() != null && !request.planId().equals(post.getPlanId())) {
            throw new FieldValidationException(
                    "the plan of post " + post.getId() + " cannot change", Map.of("planId", "MSG01"));
        }
    }

    /**
     * The coin tags with the shared plan's base coin added, on the new post and on every edit (D-165 (4)); refused
     * under {@code coins} (MSG01) when that makes more than {@link ForumPost#MAX_COIN_TAGS}.
     */
    private static Set<UUID> withBaseCoin(Set<UUID> coins, UUID baseCoin) {
        if (baseCoin == null || coins.contains(baseCoin)) {
            return coins;
        }
        if (coins.size() >= ForumPost.MAX_COIN_TAGS) {
            throw new FieldValidationException(
                    "a post sharing a plan is tagged with its coin, so at most " + (ForumPost.MAX_COIN_TAGS - 1)
                            + " other coins",
                    Map.of("coins", "MSG01"));
        }
        Set<UUID> tagged = new HashSet<>(coins);
        tagged.add(baseCoin);
        return Set.copyOf(tagged);
    }

    /** The sentiment the form names; on a post sharing a plan without one, the plan's direction (D-165 (4)). */
    private static PostSentiment sentimentOf(PostRequest request, PlanShare share) {
        if (request.sentiment() != null || share == null) {
            return request.sentiment();
        }
        return SharedPlans.sentimentOf(share.direction());
    }

    /** A Trader's post has no category; an announcement without one is an ANNOUNCEMENT (D-99). */
    private static void requireCategoryOnlyWhenOfficial(PostRequest request, boolean official) {
        if (!official && request.officialCategory() != null) {
            throw new FieldValidationException(
                    "only an official post has a category", Map.of("officialCategory", "MSG01"));
        }
    }

    private static OfficialCategory categoryOf(PostRequest request) {
        return request.officialCategory() == null ? OfficialCategory.ANNOUNCEMENT : request.officialCategory();
    }

    private static PostType typeOf(List<CheckedMedia> files) {
        return files.stream().anyMatch(file -> file.type() == PostMediaType.VIDEO) ? PostType.VIDEO : PostType.TEXT;
    }
}
