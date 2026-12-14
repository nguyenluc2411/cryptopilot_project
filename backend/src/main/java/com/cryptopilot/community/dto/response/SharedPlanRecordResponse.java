package com.cryptopilot.community.dto.response;

import java.math.BigDecimal;

/**
 * A member's record of shared plans (D-165, T-156): how the plans of their published posts went, read from trading and
 * the journal on every request as each post's card is. Only plans shared before their trade closed are counted; those
 * shared after it are only counted apart. A hidden or deleted post is not counted. No amount is given, only counts and
 * the result in R.
 *
 * <p>Rule: BR-42; D-165 (3); D-171.
 *
 * @param shared the plans shared in published posts before their trade closed, the ones every other count splits
 * @param waiting not filled yet
 * @param open filled, the position still open
 * @param closed the position closed
 * @param takeProfit closed at the take profit
 * @param stopLoss closed at the stop loss
 * @param otherCloses closed by hand or liquidated
 * @param notFilled cancelled, expired or invalidated before a fill
 * @param closedWithR closed with a planned risk, so with a realized R
 * @param averageRealizedR the mean net result in R of those, two decimals, or {@code null} when there is none
 * @param sharedAfterClose plans shared only after their trade had closed, so with a known result; in no other count
 */
public record SharedPlanRecordResponse(
        long shared,
        long waiting,
        long open,
        long closed,
        long takeProfit,
        long stopLoss,
        long otherCloses,
        long notFilled,
        long closedWithR,
        BigDecimal averageRealizedR,
        long sharedAfterClose) {}
