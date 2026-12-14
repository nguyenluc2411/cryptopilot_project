package com.cryptopilot.journal.dto.response;

import java.math.BigDecimal;

/**
 * Where the money went: the net P/L and each measured leak between it and the result the plans allowed. The result
 * without the leaks is {@code netPnl + lateEntry + lossBeyondStop + givebackBeforeManualClose + fees − funding}.
 *
 * <p>Rule: D-169 (2)(4); UC-25; BR-42, BR-69, BR-70.
 *
 * @param netPnl the sum of the net P/L
 * @param lateEntry the fills worse than the planned entry
 * @param lossBeyondStop the losses deeper than the planned risk that the late entry does not explain
 * @param givebackBeforeManualClose the open profit handed back before a manual close
 * @param fees the sum of the fees, 0 or more
 * @param funding the sum of the signed funding, + received, − paid
 */
public record InsightLeaksResponse(
        BigDecimal netPnl,
        InsightLeakResponse lateEntry,
        InsightLeakResponse lossBeyondStop,
        InsightLeakResponse givebackBeforeManualClose,
        BigDecimal fees,
        BigDecimal funding) {}
