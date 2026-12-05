package com.cryptopilot.paper.repository;

import com.cryptopilot.market.OpenPositionCheck;
import com.cryptopilot.market.model.enums.MarketType;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * What the demo trading account holds on a pair's market, so that an administrator cannot take the market out of
 * service under it (BR-59, MSG40): an OPEN paper Futures position of the pair blocks its Futures market, and a working
 * demo order (not closed: NEW, PENDING_NEW, PARTIALLY_FILLED, a waiting algo order too) blocks the market it was
 * placed on. An order that carries a plan is left to the plans' rule: an ACTIVE plan is cancelled with its order when
 * the market is disabled, and an executed one is counted by its journal record.
 *
 * <p>Invariant (R1-10): disable(pair, m) is refused ⇔ journal OPEN SIMULATED on (pair, m) ∨ (m = FUTURES ∧ an OPEN
 * futures_position on pair) ∨ a demo trade_order on (pair, m) with closed_at null and no plan.
 *
 * <p>Rule: BR-59; UC-45.
 */
@Repository
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class PaperOpenPositions implements OpenPositionCheck {

    private static final String ANY_OPEN_ORDER = """
            select exists (select 1 from trade_order
                            where pair_id = ? and market_type = ?
                              and closed_at is null and plan_id is null)""";

    private static final String ANY_OPEN_FUTURES_POSITION = """
            select exists (select 1 from futures_position
                            where pair_id = ? and position_status = 'OPEN')""";

    private final JdbcClient sql;

    @Override
    public boolean anyOpen(UUID pairId, MarketType market) {
        if (market == MarketType.FUTURES && exists(ANY_OPEN_FUTURES_POSITION, pairId)) {
            return true;
        }
        return exists(ANY_OPEN_ORDER, pairId, market.name());
    }

    private boolean exists(String query, Object... params) {
        return sql.sql(query).params(params).query(Boolean.class).single();
    }
}
