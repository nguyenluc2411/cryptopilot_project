package com.cryptopilot.journal.dto.response;

import java.time.LocalDate;
import java.util.List;

/**
 * The performance insights of SCR-23: whether the Trader has an edge, where the money went and what to fix first.
 * {@code leaks}, {@code discipline}, {@code previous}, {@code afterLoss} and {@code edges} are {@code null} on a plan
 * without {@code ADVANCED_PERFORMANCE}, which also gets only the first lesson; {@code lessonsHidden} counts the others.
 *
 * <p>Rule: D-169, D-172; SRS 3.6.3; UC-25; BR-42, BR-62, BR-69, BR-70.
 *
 * @param from the first day counted, {@code null} when counted from the first trade
 * @param to the first day no longer counted
 * @param verdict the edge and the sample size
 * @param leaks the waterfall, or {@code null}
 * @param discipline as planned against off plan, or {@code null}
 * @param lessons the lessons, the costliest first
 * @param lessonMinTrades {@code PERFORMANCE_LESSON_MIN_TRADES}: the fewest trades a lesson is drawn from
 * @param lessonsHidden the lessons left out by the plan
 * @param previous the verdict of the period just before, or {@code null}, also when the period has no {@code from}
 * @param afterLoss the trades entered soon after a loss, or {@code null}
 * @param edges the edge groups, or {@code null}
 */
public record PerformanceInsightsResponse(
        LocalDate from,
        LocalDate to,
        InsightVerdictResponse verdict,
        InsightLeaksResponse leaks,
        InsightDisciplineResponse discipline,
        List<InsightLessonResponse> lessons,
        int lessonMinTrades,
        int lessonsHidden,
        InsightPreviousResponse previous,
        InsightAfterLossResponse afterLoss,
        InsightEdgesResponse edges) {}
