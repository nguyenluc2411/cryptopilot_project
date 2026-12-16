package com.cryptopilot.community.entity;

import com.cryptopilot.common.entity.BaseEntity;
import com.cryptopilot.community.model.enums.OfficialCategory;
import com.cryptopilot.community.model.enums.PostSentiment;
import com.cryptopilot.community.model.enums.PostStatus;
import com.cryptopilot.community.model.enums.PostType;
import com.cryptopilot.market.model.enums.MarketType;
import jakarta.persistence.AttributeOverride;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import lombok.Getter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * A community post: a title, a text, the coins it is tagged with and the market it is about (UC-27). An official post
 * is an announcement of an administrator and is pinned above the feed (BR-61); only the announcement use case of the
 * administration console creates one, so the flag is fixed at creation.
 *
 * <p>A post is never deleted from the table. Its author deletes it by setting {@link PostStatus#DELETED} and a
 * moderator hides it with {@link PostStatus#HIDDEN}; who may still see it is {@link #isVisibleTo(UUID)} (BR-47).
 *
 * <p>The coin tags are the rows of {@code post_coin}, held as coin keys: the coins belong to the {@code market} module,
 * so they are referenced by id and validated by the caller, never mapped as an association.
 *
 * <p>Rule: UC-27, UC-29, UC-44; BR-47, BR-61; CR-06.
 */
@Getter
@Entity
@Table(name = "forum_post")
@AttributeOverride(name = "id", column = @Column(name = "post_id", nullable = false, updatable = false))
public class ForumPost extends BaseEntity {

    /** Shortest title, in characters (SRS 3.7.2). */
    public static final int TITLE_MIN_LENGTH = 5;

    /** Longest title, in characters (SRS 3.7.2); the column is wider. */
    public static final int TITLE_MAX_LENGTH = 150;

    /** Longest text, in characters (SRS 3.7.2). */
    public static final int CONTENT_MAX_LENGTH = 10_000;

    /** Most coins one post is tagged with (SRS 3.7.2). */
    public static final int MAX_COIN_TAGS = 5;

    @Column(name = "author_id", nullable = false, updatable = false)
    private UUID authorId;

    @Enumerated(EnumType.STRING)
    @Column(name = "post_type", nullable = false, length = 32)
    private PostType postType;

    @Column(name = "title", nullable = false)
    private String title;

    @Column(name = "content", nullable = false)
    private String content;

    /** The market the post is about, or {@code null} for none. */
    @Enumerated(EnumType.STRING)
    @Column(name = "market_type", length = 32)
    private MarketType marketType;

    @Column(name = "is_official", nullable = false, updatable = false)
    private boolean official;

    /** What an official post is (D-99); {@code null} for a Trader's post. */
    @Enumerated(EnumType.STRING)
    @Column(name = "official_category", length = 32)
    private OfficialCategory officialCategory;

    /**
     * When its author last saved an edit, or {@code null} if never: moderation (hide, restore) changes
     * {@code updatedAt} but is not an edit, so the "edited" label reads this instead.
     */
    @Column(name = "edited_at")
    private Instant editedAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "post_status", nullable = false, length = 32)
    private PostStatus status;

    /** The author's stance on the market (D-125), or {@code null} for none. */
    @Enumerated(EnumType.STRING)
    @Column(name = "sentiment", length = 16)
    private PostSentiment sentiment;

    /** The author's plan the post shares (D-165), or {@code null}; fixed at creation. */
    @Column(name = "plan_id", updatable = false)
    private UUID planId;

    /**
     * What the shared plan showed when the post was published, as JSON (D-165 (2)); {@code null} with {@link #planId}.
     * Written once: neither an edit nor the plan changing later alters it.
     */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "plan_snapshot", updatable = false)
    private String planSnapshot;

    @ElementCollection
    @CollectionTable(name = "post_coin", joinColumns = @JoinColumn(name = "post_id"))
    @Column(name = "coin_id", nullable = false)
    private Set<UUID> coinIds = new HashSet<>();

    /** For JPA only. */
    protected ForumPost() {}

    private ForumPost(UUID authorId, boolean official) {
        this.authorId = Objects.requireNonNull(authorId, "authorId must not be null");
        this.official = official;
        this.postType = PostType.TEXT;
        this.status = PostStatus.PUBLISHED;
    }

    /** A Trader's post, published at once (UC-27). */
    public static ForumPost publish(
            UUID authorId, String title, String content, MarketType marketType, Collection<UUID> coinIds) {
        ForumPost post = new ForumPost(authorId, false);
        post.revise(title, content, marketType, coinIds);
        return post;
    }

    /** An administrator's official post of a category, published at once and pinned (UC-44, BR-61, D-99). */
    public static ForumPost announce(
            UUID adminId,
            OfficialCategory category,
            String title,
            String content,
            MarketType marketType,
            Collection<UUID> coinIds) {
        ForumPost post = new ForumPost(adminId, true);
        post.categorize(category);
        post.revise(title, content, marketType, coinIds);
        return post;
    }

    /**
     * Shares one of the author's plans with the post being published (D-165): the plan and what it showed then. Only a
     * Trader's post shares a plan, and only once, before it is first stored.
     *
     * @throws IllegalStateException when the post is official, already stored or already shares a plan
     */
    public void sharePlan(UUID planId, String snapshot) {
        if (official) {
            throw new IllegalStateException("an official post shares no plan");
        }
        if (!isNew() || this.planId != null) {
            throw new IllegalStateException("post " + getId() + " already exists or already shares a plan");
        }
        this.planId = Objects.requireNonNull(planId, "planId must not be null");
        this.planSnapshot = Objects.requireNonNull(snapshot, "snapshot must not be null");
    }

    /** Marks the author's stance on the market, or clears it with {@code null} (D-125). */
    public void lean(PostSentiment sentiment) {
        this.sentiment = sentiment;
    }

    /** Changes what an official post is (D-99). */
    public void categorize(OfficialCategory category) {
        if (!official) {
            throw new IllegalStateException("post " + getId() + " is not official and has no category");
        }
        this.officialCategory = Objects.requireNonNull(category, "category must not be null");
    }

    /**
     * Replaces the title, text, market and coin tags (UC-29). Allowed on a published post only: a deleted post is gone
     * for its author, and a hidden one stays as moderation saw it (BR-47).
     */
    public void revise(String title, String content, MarketType marketType, Collection<UUID> coinIds) {
        if (status == PostStatus.DELETED) {
            throw new IllegalStateException("post " + getId() + " is deleted");
        }
        if (status == PostStatus.HIDDEN) {
            throw new IllegalStateException("post " + getId() + " is hidden");
        }
        this.title = requireTitle(title);
        this.content = requireContent(content);
        this.marketType = marketType;
        Set<UUID> tags = Set.copyOf(Objects.requireNonNull(coinIds, "coinIds must not be null"));
        if (tags.size() > MAX_COIN_TAGS) {
            throw new IllegalArgumentException("a post is tagged with at most " + MAX_COIN_TAGS + " coins");
        }
        this.coinIds.retainAll(tags);
        this.coinIds.addAll(tags);
    }

    /** Records that its author saved an edit (UC-29), for the "edited" label. */
    public void markEdited(Instant at) {
        this.editedAt = Objects.requireNonNull(at, "at must not be null");
    }

    /** Records what the post carries besides its text: a video makes it a VIDEO post (BR-43, BR-44). */
    public void carry(PostType type) {
        this.postType = Objects.requireNonNull(type, "type must not be null");
    }

    /** Hides the post from everyone but its author and Admin (UC-43, BR-47); a deleted post stays deleted. */
    public void hide() {
        if (status == PostStatus.PUBLISHED) {
            this.status = PostStatus.HIDDEN;
        }
    }

    /**
     * Shows a hidden post again (UC-43).
     *
     * @throws IllegalStateException when the post is not hidden
     */
    public void restore() {
        if (status != PostStatus.HIDDEN) {
            throw new IllegalStateException("post " + getId() + " is " + status + ", not hidden");
        }
        this.status = PostStatus.PUBLISHED;
    }

    /**
     * Removes a reported post for everyone but Admin (UC-43, REMOVE_POST, D-99): it becomes DELETED as if its author
     * had deleted it.
     */
    public void remove() {
        this.status = PostStatus.DELETED;
    }

    /** Deletes the post for everyone but Admin (BR-47); deleting it again changes nothing. */
    public void delete() {
        this.status = PostStatus.DELETED;
    }

    /** Whether the post was deleted; a deleted post can no longer be edited or deleted (BR-47). */
    public boolean isDeleted() {
        return status == PostStatus.DELETED;
    }

    /**
     * Whether a Trader may see the post: a published one everyone may, a hidden one only its author, a deleted one
     * nobody (BR-47).
     */
    public boolean isVisibleTo(UUID userId) {
        return switch (status) {
            case PUBLISHED -> true;
            case HIDDEN -> authorId.equals(userId);
            case DELETED -> false;
        };
    }

    private static String requireTitle(String title) {
        String text = Objects.requireNonNull(title, "title must not be null").strip();
        if (text.length() < TITLE_MIN_LENGTH || text.length() > TITLE_MAX_LENGTH) {
            throw new IllegalArgumentException(
                    "a title has " + TITLE_MIN_LENGTH + " to " + TITLE_MAX_LENGTH + " characters");
        }
        return text;
    }

    private static String requireContent(String content) {
        String text =
                Objects.requireNonNull(content, "content must not be null").strip();
        if (text.isEmpty() || text.length() > CONTENT_MAX_LENGTH) {
            throw new IllegalArgumentException("a text has 1 to " + CONTENT_MAX_LENGTH + " characters");
        }
        return text;
    }
}
