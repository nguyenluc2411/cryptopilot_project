package com.cryptopilot.community.dto.response;

import java.time.Instant;
import java.util.UUID;

/**
 * A member's public page, as on CoinMarketCap Community (D-99): who they are and what they did in the community.
 * Their posts are the feed filtered by {@code author}. Nothing of their trading is shown.
 *
 * <p>Rule: D-99.
 *
 * @param userId the member
 * @param displayName their name
 * @param avatarUrl their avatar, or {@code null}
 * @param joinedAt when they joined
 * @param posts their published posts
 * @param likesReceived the likes their published posts received
 * @param followers how many follow them
 * @param following how many they follow
 * @param followedByMe whether the caller follows them; {@code false} for a Guest
 * @param blockedByMe whether the caller blocks them; {@code false} for a Guest
 * @param me whether this is the caller's own page
 * @param administrator whether the member is an administrator, who can be neither followed nor blocked (D-125)
 * @param bio the introduction the member wrote, or {@code null}
 * @param websiteUrl the link the member gave, or {@code null}
 * @param bannerUrl the cover image of the page, or {@code null} for the default
 * @param influenceScore their Social Influence (D-125), 0 when they published nothing
 * @param depthScore their Analytical Depth (D-125), 0 when they published nothing
 */
public record MemberProfileResponse(
        UUID userId,
        String displayName,
        String avatarUrl,
        Instant joinedAt,
        long posts,
        long likesReceived,
        long followers,
        long following,
        boolean followedByMe,
        boolean blockedByMe,
        boolean me,
        boolean administrator,
        String bio,
        String websiteUrl,
        String bannerUrl,
        double influenceScore,
        double depthScore) {}
