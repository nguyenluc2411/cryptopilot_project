package com.cryptopilot.schema;

import static org.assertj.core.api.Assertions.assertThat;

import com.cryptopilot.support.TestcontainersConfig;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * V79 and V80 run over rows the plans' own engine left at V78 (PR #120, F2): an ACTIVE plan that never placed a paper order is
 * CANCELLED, so ACTIVE_PLAN_MAX no longer counts it, and an OPEN SIMULATED record with no paper link is closed MANUAL
 * at its entry price and left out of the figures; a record the old engine closed on its own keeps counting.
 *
 * <p>Runs in a database of its own on the shared container, migrated to V78 first.
 *
 * <p>Rule: RF-33, RF-35; BR-32.
 * <p>Reference: Ambler, S. & Sadalage, P. (2006). Refactoring Databases, ch. 5.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
class PreOneEngineRowsMigrationTest {

    private static final String DATABASE = "cryptopilot_v79";

    /** The administrator V3 seeded; any account will do as the owner. */
    private static final UUID SEEDED_ACCOUNT = UUID.fromString("019b76da-a800-7000-8000-000000000001");

    private static final OffsetDateTime AT = OffsetDateTime.parse("2026-11-01T08:00:00Z");

    @Autowired
    private PostgreSQLContainer container;

    @Autowired
    private Flyway configuredFlyway;

    private String url;
    private SingleConnectionDataSource dataSource;
    private JdbcClient jdbc;
    private UUID pair;

    @BeforeEach
    void migrateToV78() throws SQLException {
        String adminUrl = container.getJdbcUrl();
        try (Connection connection =
                        DriverManager.getConnection(adminUrl, container.getUsername(), container.getPassword());
                Statement statement = connection.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + DATABASE + " WITH (FORCE)");
            statement.execute("CREATE DATABASE " + DATABASE);
        }
        url = adminUrl.substring(0, adminUrl.lastIndexOf('/') + 1) + DATABASE;
        flyway("78").migrate();
        dataSource = new SingleConnectionDataSource(url, container.getUsername(), container.getPassword(), true);
        jdbc = JdbcClient.create(dataSource);
        pair = insertPair();
    }

    @AfterEach
    void release() {
        if (dataSource != null) {
            dataSource.destroy();
            dataSource = null;
        }
    }

    @Test
    void F2_anOldActivePlan_isCancelled_andNoLongerCountsAsActive() {
        UUID old = insertPlan("ACTIVE");

        flyway("latest").migrate();

        Map<String, Object> plan = jdbc.sql(
                        "select plan_status, cancelled_at, version from trading_plan where plan_id = ?")
                .param(old)
                .query()
                .singleRow();
        assertThat(plan.get("plan_status")).isEqualTo("CANCELLED");
        assertThat(plan.get("cancelled_at")).isNotNull();
        assertThat((Long) plan.get("version")).isEqualTo(1L);
        assertThat(jdbc.sql("select count(*) from trading_plan where user_id = ? and plan_status = 'ACTIVE'")
                        .param(SEEDED_ACCOUNT)
                        .query(Long.class)
                        .single())
                .as("what ACTIVE_PLAN_MAX counts")
                .isZero();
    }

    @Test
    void F2_anOldOpenRecord_isClosedAtItsEntry_withItsEntryFee() {
        UUID plan = insertPlan("EXECUTED");
        UUID record = UUID.randomUUID();
        jdbc.sql("""
                        insert into trading_journal (journal_id, user_id, pair_id, plan_id, market_type, direction,
                                                     entry_price, entry_time, quantity, entry_liquidity,
                                                     entry_fee_amount, source, trade_status, created_at, updated_at,
                                                     version)
                        values (?, ?, ?, ?, 'SPOT', 'LONG', 100, ?, 1, 'TAKER', 0.1, 'SIMULATED', 'OPEN', ?, ?, 0)""").params(record, SEEDED_ACCOUNT, pair, plan, AT, AT, AT).update();

        flyway("latest").migrate();

        Map<String, Object> closed = jdbc.sql("""
                        select trade_status, close_reason, exit_price, exit_time, realized_pnl, fee_amount,
                               excluded_from_stats
                          from trading_journal where journal_id = ?""").param(record).query().singleRow();
        assertThat(closed.get("trade_status")).isEqualTo("CLOSED");
        assertThat(closed.get("close_reason")).isEqualTo("MANUAL");
        assertThat((BigDecimal) closed.get("exit_price")).isEqualByComparingTo("100");
        assertThat(closed.get("exit_time")).isNotNull();
        assertThat((BigDecimal) closed.get("realized_pnl")).isZero();
        assertThat((BigDecimal) closed.get("fee_amount")).isEqualByComparingTo("0.1");
        assertThat(closed.get("excluded_from_stats"))
                .as("no trade of the Trader's: left out of the figures")
                .isEqualTo(true);
    }

    /** PR #120 review (3): a record the old engine closed on its own is a real trade and keeps counting. */
    @Test
    void F2_anOldClosedRecord_staysInTheFigures() {
        UUID plan = insertPlan("EXECUTED");
        UUID record = UUID.randomUUID();
        jdbc.sql("""
                        insert into trading_journal (journal_id, user_id, pair_id, plan_id, market_type, direction,
                                                     entry_price, entry_time, quantity, entry_liquidity,
                                                     entry_fee_amount, source, trade_status, exit_price, exit_time,
                                                     close_reason, realized_pnl, fee_amount, created_at, updated_at,
                                                     version)
                        values (?, ?, ?, ?, 'SPOT', 'LONG', 100, ?, 1, 'TAKER', 0.1, 'SIMULATED', 'CLOSED', 110, ?,
                                'TAKE_PROFIT', 10, 0.2, ?, ?, 0)""").params(record, SEEDED_ACCOUNT, pair, plan, AT, AT, AT, AT).update();

        flyway("latest").migrate();

        Map<String, Object> kept = jdbc.sql(
                        "select trade_status, realized_pnl, excluded_from_stats from trading_journal where journal_id = ?")
                .param(record)
                .query()
                .singleRow();
        assertThat(kept.get("trade_status")).isEqualTo("CLOSED");
        assertThat((BigDecimal) kept.get("realized_pnl")).isEqualByComparingTo("10");
        assertThat(kept.get("excluded_from_stats")).isEqualTo(false);
    }

    /**
     * V80 over a database that ran V78 and V79 as first pushed: a reset V78 stored for one wallet keeps that wallet's
     * worth and gives the other 0, and the record V79 closed is marked only once V80 runs.
     */
    @Test
    void V80_overTheFirstV78AndV79_movesTheResetsAndMarksTheClosedRecords() {
        UUID spotReset = insertReset("SPOT", "9000", "10000");
        UUID futuresReset = insertReset("FUTURES", "6000", "5000");
        UUID plan = insertPlan("EXECUTED");
        UUID record = insertOpenRecord(plan);

        flyway("79").migrate();
        assertThat(jdbc.sql("select trade_status from trading_journal where journal_id = ?")
                        .param(record)
                        .query(String.class)
                        .single())
                .isEqualTo("CLOSED");
        assertThat(jdbc.sql("select count(*) from information_schema.columns where table_name = 'trading_journal'"
                                + " and column_name = 'excluded_from_stats'")
                        .query(Long.class)
                        .single())
                .as("V79 as first pushed adds no flag")
                .isZero();

        flyway("latest").migrate();

        Map<String, Object> spot = reset(spotReset);
        assertThat((BigDecimal) spot.get("worth_before_spot_amount")).isEqualByComparingTo("9000");
        assertThat((BigDecimal) spot.get("worth_after_spot_amount")).isEqualByComparingTo("10000");
        assertThat((BigDecimal) spot.get("worth_before_futures_amount")).isZero();
        assertThat((BigDecimal) spot.get("worth_after_futures_amount")).isZero();
        Map<String, Object> futures = reset(futuresReset);
        assertThat((BigDecimal) futures.get("worth_before_futures_amount")).isEqualByComparingTo("6000");
        assertThat((BigDecimal) futures.get("worth_after_futures_amount")).isEqualByComparingTo("5000");
        assertThat((BigDecimal) futures.get("worth_before_spot_amount")).isZero();
        assertThat(jdbc.sql("select count(*) from information_schema.columns where table_name = 'wallet_reset'"
                                + " and column_name in ('wallet_type', 'worth_before_amount', 'worth_after_amount')")
                        .query(Long.class)
                        .single())
                .isZero();
        assertThat(jdbc.sql("select excluded_from_stats from trading_journal where journal_id = ?")
                        .param(record)
                        .query(Boolean.class)
                        .single())
                .isTrue();
    }

    /** V80: a record closed MANUAL at its entry with an exit fee was closed by its Trader, and keeps counting. */
    @Test
    void V80_aManualCloseAtTheEntryWithAnExitFee_staysInTheFigures() {
        UUID plan = insertPlan("EXECUTED");
        UUID record = UUID.randomUUID();
        jdbc.sql("""
                        insert into trading_journal (journal_id, user_id, pair_id, plan_id, market_type, direction,
                                                     entry_price, entry_time, quantity, entry_liquidity,
                                                     entry_fee_amount, source, trade_status, exit_price, exit_time,
                                                     close_reason, realized_pnl, fee_amount, created_at, updated_at,
                                                     version)
                        values (?, ?, ?, ?, 'SPOT', 'LONG', 100, ?, 1, 'TAKER', 0.1, 'SIMULATED', 'CLOSED', 100, ?,
                                'MANUAL', 0, 0.2, ?, ?, 0)""").params(record, SEEDED_ACCOUNT, pair, plan, AT, AT, AT, AT).update();

        flyway("latest").migrate();

        assertThat(jdbc.sql("select excluded_from_stats from trading_journal where journal_id = ?")
                        .param(record)
                        .query(Boolean.class)
                        .single())
                .isFalse();
    }

    private UUID insertReset(String wallet, String before, String after) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        insert into wallet_reset (reset_id, user_id, wallet_type, period_start, reset_at,
                                                  worth_before_amount, worth_after_amount, created_at, updated_at)
                        values (?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(id, SEEDED_ACCOUNT, wallet, AT, AT, new BigDecimal(before), new BigDecimal(after), AT, AT)
                .update();
        return id;
    }

    private UUID insertOpenRecord(UUID plan) {
        UUID record = UUID.randomUUID();
        jdbc.sql("""
                        insert into trading_journal (journal_id, user_id, pair_id, plan_id, market_type, direction,
                                                     entry_price, entry_time, quantity, entry_liquidity,
                                                     entry_fee_amount, source, trade_status, created_at, updated_at,
                                                     version)
                        values (?, ?, ?, ?, 'SPOT', 'LONG', 100, ?, 1, 'TAKER', 0.1, 'SIMULATED', 'OPEN', ?, ?, 0)""").params(record, SEEDED_ACCOUNT, pair, plan, AT, AT, AT).update();
        return record;
    }

    private Map<String, Object> reset(UUID id) {
        return jdbc.sql("select * from wallet_reset where reset_id = ?")
                .param(id)
                .query()
                .singleRow();
    }

    private Flyway flyway(String target) {
        return Flyway.configure()
                .dataSource(url, container.getUsername(), container.getPassword())
                .locations("classpath:db/migration")
                .placeholders(configuredFlyway.getConfiguration().getPlaceholders())
                .target(target)
                .load();
    }

    private UUID insertPair() {
        UUID base = UUID.randomUUID();
        UUID quote = UUID.randomUUID();
        UUID id = UUID.randomUUID();
        for (Object[] coin : new Object[][] {{base, "OEB"}, {quote, "OEQ"}}) {
            jdbc.sql("insert into coin (coin_id, symbol, coin_name, created_at, updated_at) values (?, ?, ?, ?, ?)")
                    .params(coin[0], coin[1], coin[1], AT, AT)
                    .update();
        }
        jdbc.sql("""
                        insert into crypto_pair (pair_id, base_coin_id, quote_coin_id, symbol, pair_status,
                                                 created_at, updated_at)
                        values (?, ?, ?, 'OEBOEQ', 'INACTIVE', ?, ?)""").params(id, base, quote, AT, AT).update();
        return id;
    }

    private UUID insertPlan(String status) {
        UUID id = UUID.randomUUID();
        boolean executed = "EXECUTED".equals(status);
        jdbc.sql("""
                        insert into trading_plan (plan_id, user_id, pair_id, market_type, direction, entry_type,
                                                  entry_price, stop_loss_price, take_profit_price, capital_amount,
                                                  risk_percent, plan_status, analysis_timeframe, activated_at,
                                                  executed_at, fill_price, fill_liquidity, created_at, updated_at)
                        values (?, ?, ?, 'SPOT', 'LONG', 'LIMIT', 100, 95, 110, 1000, 1, ?, '1h', ?, ?, ?, ?, ?, ?)""")
                .params(
                        id,
                        SEEDED_ACCOUNT,
                        pair,
                        status,
                        AT,
                        executed ? AT : null,
                        executed ? new BigDecimal("100") : null,
                        executed ? "TAKER" : null,
                        AT,
                        AT)
                .update();
        return id;
    }
}
