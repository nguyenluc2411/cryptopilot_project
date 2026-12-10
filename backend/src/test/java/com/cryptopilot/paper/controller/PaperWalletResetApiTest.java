package com.cryptopilot.paper.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cryptopilot.auth.config.JwtConfig;
import com.cryptopilot.billing.model.enums.PlanTier;
import com.cryptopilot.market.MarketTestData;
import com.cryptopilot.market.client.StreamMessage.MarkPriceMessage;
import com.cryptopilot.market.client.StreamMessage.TickerMessage;
import com.cryptopilot.market.model.enums.MarketType;
import com.cryptopilot.market.service.PriceCacheService;
import com.cryptopilot.paper.model.enums.WalletType;
import com.cryptopilot.paper.repository.PaperPnlQueries;
import com.cryptopilot.paper.repository.PaperWalletResetRepository;
import com.cryptopilot.support.InAppNotifications;
import com.cryptopilot.support.PlanTraders;
import com.cryptopilot.support.TestcontainersConfig;
import com.cryptopilot.user.model.enums.UserRole;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Both demo wallets reset to their opening grants in one go (D-86, Q-T5 revised 2026-11-29): PRO 5 and PREMIUM 10
 * times per paid period, each reset counted once, FREE never; refused before any change while either wallet has a
 * working order or the Futures wallet an open position; nothing deleted; what it brought into each wallet left out of
 * that wallet's PnL.
 *
 * <p>The demo account opens with 10,000 USDT, 0.1 BTC, 1 ETH and 10 BNB on Spot and 5,000 USDT on Futures.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
class PaperWalletResetApiTest {

    private static final String PLANS = "/api/v1/plans";
    private static final String RESETS = "/api/v1/paper/resets";
    private static final List<String> GRANTED = List.of("USDT", "BTC", "ETH", "BNB");
    private static final AtomicLong TICKS = new AtomicLong();

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcClient sql;

    @Autowired
    private JwtEncoder jwtEncoder;

    @Autowired
    private PriceCacheService prices;

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private PaperPnlQueries pnl;

    @Autowired
    private PaperWalletResetRepository resets;

    private final List<UUID> traders = new ArrayList<>();
    private final List<String> preStoredCoins = new ArrayList<>();
    private PlanTraders plans;
    private UUID pair;
    private String symbol;

    @BeforeEach
    void insertPair() {
        plans = new PlanTraders(sql, jwtEncoder, Instant.now());
        preStoredCoins.addAll(sql.sql("select symbol from coin where symbol in ('USDT', 'BTC', 'ETH', 'BNB')")
                .query(String.class)
                .list());
        symbol = "RS" + Long.toString(System.nanoTime() % 1_000_000_000L) + "USDT";
        pair = new MarketTestData(sql, Instant.now()).pair(symbol, true, true, "TRADING", "TRADING", 0);
        sql.sql("""
                        update crypto_pair set spot_tick_size = 0.01, spot_step_size = 0.001, spot_min_notional = 5,
                               futures_tick_size = 0.01, futures_step_size = 0.001, futures_min_notional = 5
                         where pair_id = ?""").param(pair).update();
        sql.sql("""
                        insert into leverage_bracket (pair_id, bracket_no, notional_floor, notional_cap, max_leverage,
                                                      maintenance_margin_rate, maintenance_amount, updated_at)
                        values (?, 1, 0, 50000, 125, 0.004, 0, ?)""").params(pair, now()).update();
    }

    @AfterEach
    void removeRows() {
        InAppNotifications.awaitDeliveries(sql);
        for (UUID trader : traders) {
            sql.sql("""
                            delete from trading_journal_level_change where journal_id in
                                   (select journal_id from trading_journal where user_id = ?)""").param(trader).update();
            sql.sql("delete from trading_journal where user_id = ?")
                    .param(trader)
                    .update();
            for (String table : List.of(
                    "futures_margin_adjustment",
                    "order_fill",
                    "futures_position",
                    "futures_symbol_config",
                    "futures_account_config",
                    "trade_order",
                    "order_list",
                    "wallet_ledger_entry",
                    "wallet_reset",
                    "wallet_balance",
                    "equity_snapshot")) {
                sql.sql("delete from " + table + " where user_id = ?")
                        .param(trader)
                        .update();
            }
            sql.sql("delete from trading_plan where user_id = ?").param(trader).update();
            InAppNotifications.remove(sql, List.of(trader));
        }
        plans.clear();
        for (UUID trader : traders) {
            sql.sql("delete from user_profile where user_id = ?").param(trader).update();
            sql.sql("delete from user_account where user_id = ?").param(trader).update();
        }
        sql.sql("delete from order_matching_watermark where pair_id = ?")
                .param(pair)
                .update();
        UUID base = sql.sql("select base_coin_id from crypto_pair where pair_id = ?")
                .param(pair)
                .query(UUID.class)
                .single();
        new MarketTestData(sql, Instant.now()).remove(pair);
        sql.sql("delete from coin where coin_id = ?").param(base).update();
        for (String coin : GRANTED) {
            if (!preStoredCoins.contains(coin)) {
                sql.sql("delete from coin where symbol = ?").param(coin).update();
            }
        }
        Set<String> keys = redis.keys("px:*");
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    /** FREE has no reset: MSG29 naming PRO, and nothing changes. */
    @Test
    void Q_T5_aFreeTrader_cannotReset() throws Exception {
        UUID trader = traderWithAccount(PlanTier.FREE);
        transfer(trader, "SPOT", "100");

        as(trader, post(RESETS))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PLAN_FEATURE_NOT_INCLUDED"))
                .andExpect(jsonPath("$.messageArgs[0]").value("PRO"));

        assertThat(balance(trader, "SPOT", "USDT")).isEqualByComparingTo("9900");
        as(trader, get(RESETS))
                .andExpect(jsonPath("$.tier").value("FREE"))
                .andExpect(jsonPath("$.allowed").value(0))
                .andExpect(jsonPath("$.remaining").value(0));
    }

    /**
     * PRO resets both wallets in one go: every coin of each is back at its grant through RESET rows that point at one
     * reset, the transfer stays in the history, and one of the five resets of the period is used.
     */
    @Test
    void Q_T5_aProTrader_resetsBothWallets_countedOnce() throws Exception {
        UUID trader = traderWithAccount(PlanTier.PRO);
        transfer(trader, "SPOT", "1000");

        as(trader, post(RESETS))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.spot.wallet").value("SPOT"))
                .andExpect(jsonPath("$.futures.wallet").value("FUTURES"))
                .andExpect(jsonPath("$.quota.tier").value("PRO"))
                .andExpect(jsonPath("$.quota.allowed").value(5))
                .andExpect(jsonPath("$.quota.used").value(1))
                .andExpect(jsonPath("$.quota.remaining").value(4));

        assertThat(balance(trader, "SPOT", "USDT")).isEqualByComparingTo("10000");
        assertThat(balance(trader, "SPOT", "BTC")).isEqualByComparingTo("0.1");
        assertThat(balance(trader, "FUTURES", "USDT")).isEqualByComparingTo("5000");
        assertThat(ledgerSum(trader, "SPOT", "USDT")).isEqualByComparingTo("10000");
        assertThat(ledgerSum(trader, "FUTURES", "USDT")).isEqualByComparingTo("5000");
        assertThat(count("select count(*) from wallet_reset where user_id = ?", trader))
                .isEqualTo(1);
        assertThat(count(
                        "select count(*) from wallet_ledger_entry where user_id = ? and entry_type = 'TRANSFER'",
                        trader))
                .as("the history stays")
                .isEqualTo(2);
        assertThat(count(
                        "select count(distinct e.wallet_type) from wallet_ledger_entry e join wallet_reset r"
                                + " on r.reset_id = e.ref_id where e.user_id = ? and e.entry_type = 'RESET'"
                                + " and e.ref_type = 'RESET'",
                        trader))
                .as("one reset row for both wallets")
                .isEqualTo(2);
    }

    /**
     * A working order of the Spot wallet alone blocks the whole reset, as Binance asks for pending orders to be
     * cancelled first: the Futures wallet, which has none, does not change either.
     */
    @Test
    void Q_T5_aWorkingSpotOrder_blocksTheReset_ofBothWallets() throws Exception {
        UUID trader = traderWithAccount(PlanTier.PRO);
        transfer(trader, "SPOT", "1000");
        spotLast("105");
        as(trader, post(PLANS), spotLimitPlan()).andExpect(status().isCreated());
        BigDecimal spotBefore = balance(trader, "SPOT", "USDT");

        as(trader, post(RESETS))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAPER_RESET_OPEN_ORDERS"))
                .andExpect(jsonPath("$.messageArgs[0]").value("SPOT"));

        assertThat(balance(trader, "SPOT", "USDT")).isEqualByComparingTo(spotBefore);
        assertThat(balance(trader, "FUTURES", "USDT")).as("no partial reset").isEqualByComparingTo("6000");
        assertNothingReset(trader);
    }

    /**
     * PR #120 F3: the coin a demo order bought goes back to the grant with the Spot wallet, so its OPEN record closes
     * with the reset at the last price, MANUAL; a later sale finds no record of it to take.
     */
    @Test
    void F3_aReset_closesTheOpenSpotRecords() throws Exception {
        UUID trader = traderWithAccount(PlanTier.PRO);
        spotLast("100");
        as(
                        trader,
                        post("/api/v1/paper/orders"),
                        "{\"pairId\": \"" + pair + "\", \"market\": \"SPOT\", \"side\": \"BUY\","
                                + " \"type\": \"MARKET\", \"quantity\": 1}")
                .andExpect(status().is2xxSuccessful());
        spotLast("104");

        as(trader, post(RESETS)).andExpect(status().isOk());

        Map<String, Object> record = sql.sql("""
                        select trade_status, close_reason, exit_price, exit_quantity, quantity from trading_journal
                         where user_id = ? and source = 'DEMO_ORDER'""").param(trader).query().singleRow();
        assertThat(record.get("trade_status")).isEqualTo("CLOSED");
        assertThat(record.get("close_reason")).isEqualTo("MANUAL");
        assertThat((BigDecimal) record.get("exit_price")).isEqualByComparingTo("104");
        assertThat((BigDecimal) record.get("exit_quantity")).isEqualByComparingTo((BigDecimal) record.get("quantity"));
        assertThat(count("select count(*) from trading_journal where user_id = ? and trade_status = 'OPEN'", trader))
                .isZero();
    }

    /**
     * An open Futures position alone blocks the whole reset, as its margin stands on the Futures wallet: the Spot
     * wallet, away from its grant, does not change either.
     */
    @Test
    void Q_T5_anOpenFuturesPosition_blocksTheReset_ofBothWallets() throws Exception {
        UUID trader = traderWithAccount(PlanTier.PREMIUM);
        transfer(trader, "SPOT", "100");
        futuresLast("100");
        as(trader, post(PLANS), futuresMarketPlan()).andExpect(status().isCreated());
        // Its take profit and stop loss are working orders too; with them cancelled the position alone still blocks.
        sql.sql(
                        "update trade_order set order_status = 'CANCELED', closed_at = now() where user_id = ? and order_status in ('NEW', 'PENDING_NEW')")
                .param(trader)
                .update();
        BigDecimal futuresBefore = balance(trader, "FUTURES", "USDT");

        as(trader, post(RESETS))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAPER_RESET_OPEN_POSITIONS"))
                .andExpect(jsonPath("$.messageArgs[0]").value("FUTURES"))
                .andExpect(jsonPath("$.messageArgs[1]").value("1"));

        assertThat(balance(trader, "SPOT", "USDT")).as("no partial reset").isEqualByComparingTo("9900");
        assertThat(balance(trader, "FUTURES", "USDT")).isEqualByComparingTo(futuresBefore);
        assertNothingReset(trader);
    }

    /** PRO's five resets are used up: the sixth is MSG27 with the limit, the count and the tier. */
    @Test
    void Q_T5_theSixthResetOfAPro_isRefused() throws Exception {
        UUID trader = traderWithAccount(PlanTier.PRO);
        for (int i = 0; i < 5; i++) {
            transfer(trader, "SPOT", "10");
            as(trader, post(RESETS)).andExpect(status().isOk());
        }
        transfer(trader, "SPOT", "10");

        as(trader, post(RESETS))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAPER_RESET_LIMIT_REACHED"))
                .andExpect(jsonPath("$.messageCode").value("MSG27"))
                .andExpect(jsonPath("$.messageArgs[0]").value("5"))
                .andExpect(jsonPath("$.messageArgs[1]").value("5"))
                .andExpect(jsonPath("$.messageArgs[2]").value("PRO"));
        assertThat(balance(trader, "SPOT", "USDT")).isEqualByComparingTo("9990");
        assertThat(balance(trader, "FUTURES", "USDT")).isEqualByComparingTo("5010");
    }

    /** Wallets that both hold exactly their grants are left as they are, and the reset is not counted. */
    @Test
    void Q_T5_walletsAtTheirGrants_areNotCounted() throws Exception {
        UUID trader = traderWithAccount(PlanTier.PRO);

        as(trader, post(RESETS))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.quota.used").value(0));

        assertNothingReset(trader);
    }

    /**
     * PR #120 review (6): a PRO granted without a payment has no paid period to count resets in; the refusal says so
     * rather than "PRO has no reset; PRO has", and nothing changes.
     */
    @Test
    void Q_T5_aPaidTierWithoutAPayment_isToldItHasNoPaidPeriod() throws Exception {
        UUID trader = traderWithAccount(PlanTier.PRO);
        sql.sql("update subscription_order set paid_at = null, order_status = 'PENDING' where user_id = ?")
                .param(trader)
                .update();
        transfer(trader, "SPOT", "100");

        as(trader, post(RESETS))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAPER_RESET_NO_PAID_PERIOD"))
                .andExpect(jsonPath("$.messageCode").value("MSG65"))
                .andExpect(jsonPath("$.messageArgs[0]").value("PRO"));

        assertThat(balance(trader, "SPOT", "USDT")).isEqualByComparingTo("9900");
        assertNothingReset(trader);
    }

    /** A payment (a renewal or an upgrade) begins a new paid period: its resets count from zero again. */
    @Test
    void Q_T5_aRenewal_startsTheCountAgain() throws Exception {
        UUID trader = traderWithAccount(PlanTier.PRO);
        transfer(trader, "SPOT", "10");
        as(trader, post(RESETS)).andExpect(jsonPath("$.quota.used").value(1));

        renewNow(trader);

        as(trader, get(RESETS))
                .andExpect(jsonPath("$.used").value(0))
                .andExpect(jsonPath("$.remaining").value(5));
    }

    /**
     * TR-28: what a reset brought in is no gain or loss, wallet by wallet. 1,000 moved from Spot into Futures and the
     * reset set Spot from 9,000 back to 10,000 and Futures from 6,000 back to 5,000 the same day: each wallet's flows
     * of the day add up to nothing, and the reset is stored with each wallet's own difference.
     */
    @Test
    void TR28_whatAResetBroughtIntoEachWallet_isLeftOutOfItsPnl() throws Exception {
        UUID trader = traderWithAccount(PlanTier.PRO);
        transfer(trader, "SPOT", "1000");

        as(trader, post(RESETS)).andExpect(status().isOk());

        Map<String, Object> reset = sql.sql("""
                        select worth_after_spot_amount - worth_before_spot_amount as spot,
                               worth_after_futures_amount - worth_before_futures_amount as futures
                          from wallet_reset where user_id = ?""").param(trader).query().singleRow();
        assertThat((BigDecimal) reset.get("spot")).isEqualByComparingTo("1000");
        assertThat((BigDecimal) reset.get("futures")).isEqualByComparingTo("-1000");
        as(trader, get("/api/v1/paper/futures/income").param("incomeType", "RESET"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].incomeType").value("RESET"))
                .andExpect(jsonPath("$[0].income").value(org.hamcrest.Matchers.startsWith("-1000")));
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        assertThat(pnl.transfersIn(trader, WalletType.SPOT, today).getOrDefault(today, BigDecimal.ZERO))
                .isEqualByComparingTo("0");
        assertThat(pnl.transfersIn(trader, WalletType.FUTURES, today).getOrDefault(today, BigDecimal.ZERO))
                .isEqualByComparingTo("0");
        assertThat(resets.broughtInSince(trader, today.atStartOfDay().toInstant(ZoneOffset.UTC)))
                .as("the account's PnL leaves out both wallets' differences together")
                .isEqualByComparingTo(((BigDecimal) reset.get("spot")).add((BigDecimal) reset.get("futures")));
    }

    // ------------------------------------------------------------------------------------------

    private void assertNothingReset(UUID trader) {
        assertThat(count("select count(*) from wallet_reset where user_id = ?", trader))
                .isZero();
        assertThat(count("select count(*) from wallet_ledger_entry where user_id = ? and entry_type = 'RESET'", trader))
                .isZero();
    }

    private void transfer(UUID trader, String from, String amount) throws Exception {
        as(
                        trader,
                        post("/api/v1/paper/transfers")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"from\": \"" + from + "\", \"asset\": \"USDT\", \"amount\": " + amount
                                        + ", \"clientTransferId\": \"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isCreated());
    }

    private void renewNow(UUID trader) {
        Timestamp at = Timestamp.from(Instant.now());
        sql.sql("""
                        insert into subscription_order (order_id, user_id, package_id, order_code, amount, currency,
                                                        payment_gateway, order_status, created_at, paid_at, expires_at,
                                                        updated_at)
                        select ?, user_id, package_id, ?, 1, 'VND', 'VNPAY', 'PAID', ?, ?, ?, ?
                          from subscription_order where user_id = ? limit 1""")
                .params(UUID.randomUUID(), "RENEW-" + UUID.randomUUID(), at, at, at, at, trader)
                .update();
    }

    private String spotLimitPlan() {
        return "{\"pairId\": \"" + pair + "\", \"market\": \"SPOT\", \"direction\": \"LONG\", \"entryType\": \"LIMIT\","
                + " \"entryPrice\": 100, \"stopLoss\": 95, \"takeProfit\": 110, \"activate\": true}";
    }

    private String futuresMarketPlan() {
        return "{\"pairId\": \"" + pair + "\", \"market\": \"FUTURES\", \"direction\": \"LONG\","
                + " \"entryType\": \"MARKET\", \"stopLoss\": 95, \"takeProfit\": 110,"
                + " \"leverage\": 5, \"activate\": true}";
    }

    private long count(String query, UUID trader) {
        return sql.sql(query).param(trader).query(Long.class).single();
    }

    private BigDecimal balance(UUID trader, String wallet, String coin) {
        return sql.sql("select coalesce(sum(b.free_amount + b.locked_amount), 0) from wallet_balance b join coin c"
                        + " on c.coin_id = b.coin_id where b.user_id = ? and b.wallet_type = ? and c.symbol = ?")
                .params(trader, wallet, coin)
                .query(BigDecimal.class)
                .single();
    }

    private BigDecimal ledgerSum(UUID trader, String wallet, String coin) {
        return sql.sql("select coalesce(sum(e.amount), 0) from wallet_ledger_entry e join coin c on c.coin_id ="
                        + " e.coin_id where e.user_id = ? and e.wallet_type = ? and c.symbol = ?")
                .params(trader, wallet, coin)
                .query(BigDecimal.class)
                .single();
    }

    private void spotLast(String last) {
        BigDecimal value = new BigDecimal(last);
        prices.record(
                MarketType.SPOT,
                new TickerMessage(
                        symbol,
                        value,
                        value,
                        value,
                        value,
                        value,
                        BigDecimal.ZERO,
                        BigDecimal.ONE,
                        BigDecimal.ONE,
                        Instant.now().plusMillis(TICKS.incrementAndGet())));
        prices.flush();
    }

    private void futuresLast(String last) {
        BigDecimal value = new BigDecimal(last);
        prices.record(
                MarketType.FUTURES,
                new TickerMessage(
                        symbol,
                        value,
                        value,
                        value,
                        value,
                        value,
                        BigDecimal.ZERO,
                        BigDecimal.ONE,
                        BigDecimal.ONE,
                        Instant.now().plusMillis(TICKS.incrementAndGet())));
        prices.record(
                MarketType.FUTURES,
                new MarkPriceMessage(
                        symbol,
                        value,
                        value,
                        BigDecimal.ZERO,
                        Instant.now().plus(Duration.ofHours(1)),
                        Instant.now().plusMillis(TICKS.incrementAndGet())));
        prices.flush();
    }

    private UUID traderWithAccount(PlanTier tier) throws Exception {
        UUID id = UUID.randomUUID();
        sql.sql("""
                        insert into user_account (user_id, email, password_hash, role, account_status, created_at,
                                                  updated_at)
                        values (?, ?, 'x', 'TRADER', 'ACTIVE', ?, ?)""").params(id, id + "@reset.invalid", now(), now()).update();
        sql.sql("""
                        insert into user_profile (user_id, display_name, default_capital, risk_profile, created_at,
                                                  updated_at)
                        values (?, 'Trader', 1000, 'BALANCED', ?, ?)""").params(id, now(), now()).update();
        traders.add(id);
        if (tier != PlanTier.FREE) {
            plans.subscribe(id, tier);
        }
        as(id, post("/api/v1/paper/account")).andExpect(status().isCreated());
        return id;
    }

    private static Timestamp now() {
        return Timestamp.from(Instant.now());
    }

    private ResultActions as(UUID trader, MockHttpServletRequestBuilder request) throws Exception {
        return as(trader, request, null);
    }

    private ResultActions as(UUID trader, MockHttpServletRequestBuilder request, String body) throws Exception {
        request.header(HttpHeaders.AUTHORIZATION, bearer(trader));
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mvc.perform(request);
    }

    private String bearer(UUID userId) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(JwtConfig.ISSUER)
                .subject(userId.toString())
                .issuedAt(now)
                .expiresAt(now.plusSeconds(900))
                .claim(JwtConfig.ROLE_CLAIM, UserRole.TRADER.name())
                .build();
        return "Bearer "
                + jwtEncoder
                        .encode(JwtEncoderParameters.from(
                                JwsHeader.with(JwtConfig.ALGORITHM).build(), claims))
                        .getTokenValue();
    }
}
