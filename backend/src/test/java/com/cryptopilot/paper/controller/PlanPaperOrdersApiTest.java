package com.cryptopilot.paper.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cryptopilot.auth.config.JwtConfig;
import com.cryptopilot.journal.service.impl.PaperFillJournal;
import com.cryptopilot.market.MarketTestData;
import com.cryptopilot.market.MarketTrade;
import com.cryptopilot.market.OrderBookDepth;
import com.cryptopilot.market.OrderBookDepth.PriceLevel;
import com.cryptopilot.market.client.StreamMessage.MarkPriceMessage;
import com.cryptopilot.market.client.StreamMessage.TickerMessage;
import com.cryptopilot.market.model.enums.MarketType;
import com.cryptopilot.market.service.PriceCacheService;
import com.cryptopilot.market.service.impl.TradingMarketData;
import com.cryptopilot.paper.event.PaperSpotFilled;
import com.cryptopilot.paper.job.PaperMatchingWorker;
import com.cryptopilot.support.InAppNotifications;
import com.cryptopilot.support.TestcontainersConfig;
import com.cryptopilot.user.model.enums.UserRole;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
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
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Activating a plan places its paper orders (RF-33, D-117: one engine): a MARKET entry fills at once on the demo
 * account and makes the plan EXECUTED, a LIMIT entry waits in the paper book and goes when the plan is cancelled, and a
 * refusal of the order paths leaves nothing stored.
 *
 * <p>The Trader plans with a capital of 1,000 at the BALANCED 1 %: 10 at risk over a stop 5 below an entry of 100 is a
 * quantity of 2. The demo account opens with 10,000 USDT on Spot and 5,000 on Futures.
 *
 * <p>Rule: BR-33, BR-68, BR-71; D-117; RF-33; BM04 WF-01, DS-01a.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
class PlanPaperOrdersApiTest {

    private static final String PLANS = "/api/v1/plans";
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
    private PaperMatchingWorker paperWorker;

    @Autowired
    private PaperFillJournal fillJournal;

    @Autowired
    private TradingMarketData trading;

    @Autowired
    private TransactionTemplate transactions;

    private final List<UUID> traders = new ArrayList<>();
    private final List<String> preStoredCoins = new ArrayList<>();
    private UUID pair;
    private String symbol;
    private UUID otherPair;

    @BeforeEach
    void insertPair() {
        preStoredCoins.addAll(sql.sql("select symbol from coin where symbol in ('USDT', 'BTC', 'ETH', 'BNB')")
                .query(String.class)
                .list());
        symbol = "PP" + Long.toString(System.nanoTime() % 1_000_000_000L) + "USDT";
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
                    "wallet_balance",
                    "equity_snapshot")) {
                sql.sql("delete from " + table + " where user_id = ?")
                        .param(trader)
                        .update();
            }
            sql.sql("delete from trading_plan where user_id = ?").param(trader).update();
            InAppNotifications.remove(sql, List.of(trader));
            sql.sql("delete from user_profile where user_id = ?").param(trader).update();
            sql.sql("delete from user_account where user_id = ?").param(trader).update();
        }
        sql.sql("delete from order_matching_watermark where pair_id = ?")
                .param(pair)
                .update();
        if (otherPair != null) {
            UUID otherBase = sql.sql("select base_coin_id from crypto_pair where pair_id = ?")
                    .param(otherPair)
                    .query(UUID.class)
                    .single();
            new MarketTestData(sql, Instant.now()).remove(otherPair);
            sql.sql("delete from coin where coin_id = ?").param(otherBase).update();
        }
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

    /**
     * DS-01a on Spot: activated with the last price at 100, the plan's MARKET buy of 2 fills at once, the take profit
     * and stop loss wait as an OCO sale of what it bought, the plan is EXECUTED and the fill is in the journal as the
     * plan's trade.
     */
    @Test
    void RF33_aSpotMarketPlan_fillsOnTheDemoAccount_andIsExecuted() throws Exception {
        UUID trader = traderWithAccount();
        spotLast("100");

        String created = body(as(trader, post(PLANS), spot("MARKET", null, true))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("EXECUTED")));
        UUID plan = UUID.fromString(JsonPath.read(created, "$.id"));

        List<Map<String, Object>> orders = ordersOf(plan);
        assertThat(orders)
                .extracting(row -> row.get("order_type"))
                .containsExactly("MARKET", "LIMIT_MAKER", "STOP_LOSS");
        assertThat(orders).extracting(row -> row.get("order_status")).containsExactly("FILLED", "NEW", "NEW");
        assertThat((BigDecimal) orders.getFirst().get("executed_quantity")).isEqualByComparingTo("2");
        assertThat(spot(trader, "USDT")).as("2 bought at 100").isEqualByComparingTo("9800");
        assertThat(spot(trader, base())).as("2 less the 0.1 % fee").isEqualByComparingTo("1.998");
        assertThat(sql.sql("select source from trading_journal where plan_id = ?")
                        .param(plan)
                        .query(String.class)
                        .list())
                .containsExactly("SIMULATED");
    }

    /**
     * A LIMIT plan below the price waits: its OTOCO is in the paper book with the cost locked, the plan ACTIVE. Cancelled,
     * the plan takes its orders with it and the cost is free again (BR-68).
     */
    @Test
    void RF33_aSpotLimitPlan_waitsInThePaperBook_andGoesWithThePlan() throws Exception {
        UUID trader = traderWithAccount();
        spotLast("105");

        String created = body(as(trader, post(PLANS), spot("LIMIT", "100", true))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("ACTIVE")));
        UUID plan = UUID.fromString(JsonPath.read(created, "$.id"));
        assertThat(ordersOf(plan))
                .extracting(row -> row.get("order_status"))
                .containsExactly("NEW", "PENDING_NEW", "PENDING_NEW");
        assertThat(locked(trader, "USDT")).isEqualByComparingTo("200");

        as(trader, post(PLANS + "/" + plan + "/cancel"), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        assertThat(ordersOf(plan)).extracting(row -> row.get("order_status")).containsOnly("CANCELED");
        assertThat(locked(trader, "USDT")).isZero();
        assertThat(spot(trader, "USDT")).isEqualByComparingTo("10000");
    }

    /** A Futures LIMIT plan waits as a LIMIT order with the plan's leverage on isolated margin, and goes with it. */
    @Test
    void RF33_aFuturesLimitPlan_waitsWithItsLeverage_andGoesWithThePlan() throws Exception {
        UUID trader = traderWithAccount();
        futuresLast("105");

        String created = body(as(trader, post(PLANS), futuresLimit())
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("ACTIVE")));
        UUID plan = UUID.fromString(JsonPath.read(created, "$.id"));
        assertThat(ordersOf(plan))
                .as("the LIMIT entry works; its take profit and stop loss wait on it")
                .extracting(row -> row.get("order_type") + " " + row.get("order_status"))
                .containsExactlyInAnyOrder("LIMIT NEW", "TAKE_PROFIT_MARKET PENDING_NEW", "STOP_MARKET PENDING_NEW");
        assertThat(sql.sql("select leverage || ' ' || margin_type from futures_symbol_config where user_id = ?")
                        .param(trader)
                        .query(String.class)
                        .single())
                .isEqualTo("5 ISOLATED");

        as(trader, post(PLANS + "/" + plan + "/cancel"), null).andExpect(status().isOk());

        assertThat(ordersOf(plan))
                .extracting(row -> row.get("order_status"))
                .doesNotContain("NEW", "PENDING_NEW", "PARTIALLY_FILLED");
    }

    /**
     * A Futures STOP plan waits as a STOP_MARKET conditional order. A trade through the entry triggers it; the MARKET
     * order it places carries the plan, so the fill makes the plan EXECUTED and opens its journal record.
     */
    @Test
    void RF33_aFuturesStopPlan_isExecutedWhenItsStopTriggers() throws Exception {
        UUID trader = traderWithAccount();
        futuresLast("100");
        String created = body(as(trader, post(PLANS), futuresStop())
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("ACTIVE")));
        UUID plan = UUID.fromString(JsonPath.read(created, "$.id"));

        futuresLast("102.5");
        paperWorker.onTrade(new MarketTrade(
                MarketType.FUTURES,
                pair,
                TICKS.incrementAndGet(),
                new BigDecimal("102.5"),
                BigDecimal.ONE,
                Instant.now().plusSeconds(1),
                false,
                Instant.now().plusSeconds(1)));

        await().atMost(Duration.ofSeconds(10)).until(() -> "EXECUTED"
                .equals(sql.sql("select plan_status from trading_plan where plan_id = ?")
                        .param(plan)
                        .query(String.class)
                        .single()));
        assertThat(ordersOf(plan))
                .extracting(row -> row.get("order_type") + " " + row.get("order_status"))
                .contains("STOP_MARKET FILLED", "MARKET FILLED");
        assertThat(sql.sql("select source from trading_journal where plan_id = ?")
                        .param(plan)
                        .query(String.class)
                        .list())
                .containsExactly("SIMULATED");
    }

    /** BR-68: without a demo account the activation is refused, and no plan and no order is stored. */
    @Test
    void BR68_withoutADemoAccount_theActivationIsRefused_andNothingIsStored() throws Exception {
        UUID trader = trader();
        spotLast("100");

        as(trader, post(PLANS), spot("MARKET", null, true)).andExpect(status().isNotFound());

        assertThat(planCount(trader)).isZero();
        assertThat(orderCount(trader)).isZero();
    }

    /** BR-71: an entry the demo wallet cannot pay is refused, and the activation rolls back with it. */
    @Test
    void BR71_anEntryTheWalletCannotPay_rollsTheActivationBack() throws Exception {
        UUID trader = traderWithAccount();
        sql.sql("""
                        update wallet_balance set free_amount = 50
                         where user_id = ? and wallet_type = 'SPOT'
                           and coin_id = (select coin_id from coin where symbol = 'USDT')""").param(trader).update();
        spotLast("100");

        as(trader, post(PLANS), spot("MARKET", null, true))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PAPER_INSUFFICIENT_BALANCE"));

        assertThat(planCount(trader)).isZero();
        assertThat(orderCount(trader)).isZero();
    }

    /** A draft places nothing. */
    @Test
    void RF33_aDraft_placesNoOrder() throws Exception {
        UUID trader = traderWithAccount();
        spotLast("100");

        as(trader, post(PLANS), spot("MARKET", null, false))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DRAFT"));

        assertThat(orderCount(trader)).isZero();
    }

    /**
     * UC-21 on the demo account: the Spot plan's position is estimated and closed at the market. Its take profit and
     * stop loss are cancelled, the coin it holds is sold, and the journal record closes as a manual close.
     */
    @Test
    void UC21_aSpotPlansPosition_isEstimatedAndClosedOnTheDemoAccount() throws Exception {
        UUID trader = traderWithAccount();
        spotLast("100");
        UUID plan = executedSpotMarket(trader);
        spotLast("104");

        String estimate = body(
                as(trader, get(PLANS + "/" + plan + "/close-estimate"), null).andExpect(status().isOk()));
        assertThat(decimal(estimate, "$.currentPrice")).isEqualByComparingTo("104");
        // 1.998 held (2 less the 0.1 % fee): (104 − 100) × 1.998 = 7.992; fees 0.2 at entry, 104 × 1.998 × 0.001.
        assertThat(decimal(estimate, "$.priceResult")).isEqualByComparingTo("7.992");
        assertThat(decimal(estimate, "$.estimatedExitFee")).isEqualByComparingTo("0.207792");

        String closed = body(as(trader, post(PLANS + "/" + plan + "/close-position"), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("EXECUTED")));
        assertThat((String) JsonPath.read(closed, "$.position.status")).isEqualTo("CLOSED");
        assertThat((String) JsonPath.read(closed, "$.position.closeReason")).isEqualTo("MANUAL");
        await().atMost(Duration.ofSeconds(10)).until(() -> closedNotices(trader) == 1);

        assertThat(ordersOf(plan))
                .extracting(row -> row.get("order_status"))
                .doesNotContain("NEW", "PENDING_NEW", "PARTIALLY_FILLED");
        assertThat(spot(trader, base())).as("all of the coin sold").isZero();
        assertThat(sql.sql("select trade_status from trading_journal where plan_id = ?")
                        .param(plan)
                        .query(String.class)
                        .single())
                .isEqualTo("CLOSED");
    }

    /** D-124 on the demo account: new levels replace the Spot OCO with one at the new prices. */
    @Test
    void D124_newLevels_replaceTheSpotOcoOfThePlan() throws Exception {
        UUID trader = traderWithAccount();
        spotLast("100");
        UUID plan = executedSpotMarket(trader);

        as(trader, patch(PLANS + "/" + plan + "/position-levels"), "{\"stopLoss\": 97, \"takeProfit\": 115}")
                .andExpect(status().isOk());

        List<Map<String, Object>> live = sql.sql("""
                        select order_type, coalesce(limit_price, stop_price) as level from trade_order
                         where plan_id = ? and order_status = 'NEW' order by order_type""").param(plan).query().listOfRows();
        assertThat(live).extracting(row -> row.get("order_type")).containsExactly("LIMIT_MAKER", "STOP_LOSS");
        assertThat((BigDecimal) live.get(0).get("level")).isEqualByComparingTo("115");
        assertThat((BigDecimal) live.get(1).get("level")).isEqualByComparingTo("97");
        assertThat(sql.sql("select stop_loss_price from trading_journal where plan_id = ?")
                        .param(plan)
                        .query(BigDecimal.class)
                        .single())
                .isEqualByComparingTo("97");
    }

    /**
     * A Futures plan's position on the demo account: its detail shows the liquidation price paper trading reads, new
     * levels replace its conditional orders, and a close reduces it at the market.
     */
    @Test
    void UC21_D124_aFuturesPlansPosition_isManagedOnTheDemoAccount() throws Exception {
        UUID trader = traderWithAccount();
        futuresLast("100");
        String created = body(as(trader, post(PLANS), futuresMarket())
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("EXECUTED")));
        UUID plan = UUID.fromString(JsonPath.read(created, "$.id"));

        String detail = body(as(trader, get(PLANS + "/" + plan), null).andExpect(status().isOk()));
        assertThat(decimal(detail, "$.position.liquidationPrice")).isPositive();

        as(trader, patch(PLANS + "/" + plan + "/position-levels"), "{\"stopLoss\": 96, \"takeProfit\": 112}")
                .andExpect(status().isOk());
        List<Map<String, Object>> live = sql.sql("""
                        select order_type, stop_price from trade_order
                         where plan_id = ? and order_status = 'NEW' order by order_type""").param(plan).query().listOfRows();
        assertThat(live).extracting(row -> row.get("order_type")).containsExactly("STOP_MARKET", "TAKE_PROFIT_MARKET");
        assertThat((BigDecimal) live.get(0).get("stop_price")).isEqualByComparingTo("96");
        assertThat((BigDecimal) live.get(1).get("stop_price")).isEqualByComparingTo("112");

        String closed = body(
                as(trader, post(PLANS + "/" + plan + "/close-position"), null).andExpect(status().isOk()));
        assertThat((String) JsonPath.read(closed, "$.position.status")).isEqualTo("CLOSED");
        assertThat(sql.sql("select position_status from futures_position where user_id = ?")
                        .param(trader)
                        .query(String.class)
                        .single())
                .isEqualTo("CLOSED");
    }

    /**
     * BR-35 on the demo account: the take profit of the plan's OCO fills on a trade through it. The stop expires and
     * gives the coin back, the journal record closes as a take profit, and MSG23 is sent once.
     */
    @Test
    void BR35_theTakeProfitOfASpotPlan_fillsOnPaper_closesTheRecord_andSendsMsg23() throws Exception {
        UUID trader = traderWithAccount();
        spotLast("100");
        UUID plan = executedSpotMarket(trader);

        paperWorker.onTrade(new MarketTrade(
                MarketType.SPOT,
                pair,
                TICKS.incrementAndGet(),
                new BigDecimal("110.01"),
                BigDecimal.ONE,
                Instant.now().plusSeconds(1),
                false,
                Instant.now().plusSeconds(1)));

        await().atMost(Duration.ofSeconds(10)).until(() -> "CLOSED"
                .equals(sql.sql("select trade_status from trading_journal where plan_id = ?")
                        .param(plan)
                        .query(String.class)
                        .single()));
        assertThat(sql.sql("select close_reason from trading_journal where plan_id = ?")
                        .param(plan)
                        .query(String.class)
                        .single())
                .isEqualTo("TAKE_PROFIT");
        assertThat(locked(trader, base())).as("the stop's lock given back").isZero();
        assertThat(spot(trader, base())).as("all of the coin sold").isZero();
        assertThat(ordersOf(plan))
                .extracting(row -> row.get("order_status"))
                .doesNotContain("NEW", "PENDING_NEW", "PARTIALLY_FILLED");
        await().atMost(Duration.ofSeconds(10)).until(() -> closedNotices(trader) == 1);
    }

    /**
     * F1, BR-35: a quantity whose fee leaves coin off the step (0.3417 bought, 0.3413583 held at a step of 0.0001).
     * The take profit sells what the step allows; the record, with less than one step left, closes as a take profit and
     * MSG23 is sent once.
     */
    @Test
    void F1_aRestBelowTheStep_closesTheRecordOnTheTakeProfit_andSendsMsg23Once() throws Exception {
        sql.sql("update crypto_pair set spot_step_size = 0.0001 where pair_id = ?")
                .param(pair)
                .update();
        UUID trader = traderWithAccount();
        sql.sql("update user_profile set default_capital = 170.85 where user_id = ?")
                .param(trader)
                .update();
        spotLast("100");
        UUID plan = executedSpotMarket(trader);
        assertThat(spot(trader, base())).as("0.3417 less its 0.1 % fee").isEqualByComparingTo("0.3413583");

        tradeAt(MarketType.SPOT, "110.01");

        await().atMost(Duration.ofSeconds(10)).until(() -> "CLOSED".equals(recordStatus(plan)));
        assertThat(sql.sql("select close_reason from trading_journal where plan_id = ?")
                        .param(plan)
                        .query(String.class)
                        .single())
                .isEqualTo("TAKE_PROFIT");
        assertThat(spot(trader, base())).as("less than one step left").isEqualByComparingTo("0.0000583");
        await().atMost(Duration.ofSeconds(10)).until(() -> closedNotices(trader) == 1);
        InAppNotifications.awaitDeliveries(sql);
        assertThat(closedNotices(trader)).isEqualTo(1);
    }

    /**
     * F1, UC-21: closing a position that holds less than one step of the coin places no order and answers 200; the
     * record closes as a manual close at the current price.
     */
    @Test
    void F1_closingARestBelowTheStep_answers200_andClosesTheRecord() throws Exception {
        UUID trader = traderWithAccount();
        spotLast("100");
        UUID plan = executedSpotMarket(trader);
        UUID list = sql.sql("select list_id from trade_order where plan_id = ? and list_id is not null limit 1")
                .param(plan)
                .query(UUID.class)
                .single();
        as(trader, post("/api/v1/paper/order-lists/" + list + "/cancel"), null).andExpect(status().isOk());
        // What a record of before the fix kept: coin below the step, which no order can sell.
        sql.sql("""
                        update wallet_balance set free_amount = 0.0005
                         where user_id = ? and wallet_type = 'SPOT'
                           and coin_id = (select base_coin_id from crypto_pair where pair_id = ?)""").params(trader, pair).update();
        long ordersBefore = orderCount(trader);

        String closed = body(
                as(trader, post(PLANS + "/" + plan + "/close-position"), null).andExpect(status().isOk()));

        assertThat((String) JsonPath.read(closed, "$.position.status")).isEqualTo("CLOSED");
        assertThat((String) JsonPath.read(closed, "$.position.closeReason")).isEqualTo("MANUAL");
        assertThat(orderCount(trader)).as("no order placed").isEqualTo(ordersBefore);
        await().atMost(Duration.ofSeconds(10)).until(() -> closedNotices(trader) == 1);
    }

    /**
     * F2: a demo order's buy, then a plan's buy of the same pair. The plan's take profit closes the plan's record and
     * leaves the demo order's record open.
     */
    @Test
    void F2_aPlansTakeProfit_closesThePlansRecord_notTheDemoOne() throws Exception {
        UUID trader = traderWithAccount();
        spotLast("100");
        demoSpotOrder(trader, "BUY", "1");
        UUID plan = executedSpotMarket(trader);

        tradeAt(MarketType.SPOT, "110.01");

        await().atMost(Duration.ofSeconds(10)).until(() -> "CLOSED".equals(recordStatus(plan)));
        assertThat(sql.sql("select close_reason from trading_journal where plan_id = ?")
                        .param(plan)
                        .query(String.class)
                        .single())
                .isEqualTo("TAKE_PROFIT");
        assertThat(demoRecords(trader)).as("the demo order's record untouched").containsExactly("OPEN 0");
    }

    /** F2: with a plan's record older than a demo order's, a manual sale closes the demo order's record first. */
    @Test
    void F2_aManualSale_closesTheDemoRecordFirst() throws Exception {
        UUID trader = traderWithAccount();
        spotLast("100");
        UUID plan = executedSpotMarket(trader);
        demoSpotOrder(trader, "BUY", "1");

        demoSpotOrder(trader, "SELL", "0.999");

        assertThat(demoRecords(trader)).containsExactly("CLOSED 0.999");
        assertThat(recordStatus(plan)).isEqualTo("OPEN");
        assertThat(sql.sql("select exit_quantity from trading_journal where plan_id = ?")
                        .param(plan)
                        .query(BigDecimal.class)
                        .single())
                .isZero();
    }

    /** F3 (a): an open paper position on the symbol refuses a Futures plan (MSG58); nothing of the plan is stored. */
    @Test
    void F3_anOpenFuturesPosition_refusesAFuturesPlan_butAnotherSymbolActivates() throws Exception {
        UUID trader = traderWithAccount();
        futuresLast("100");
        futuresOrder(
                trader,
                "{\"symbol\": \"" + symbol + "\", \"side\": \"BUY\", \"type\": \"MARKET\"," + " \"quantity\": 0.1}");

        refusedAsSymbolInUse(trader, futuresMarket());

        otherFuturesPair();
        as(trader, post(PLANS), futuresMarket(otherPair))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("EXECUTED"));
    }

    /** F3 (b): a live paper Futures order on the symbol refuses a Futures plan (MSG58). */
    @Test
    void F3_aLiveFuturesOrder_refusesAFuturesPlan() throws Exception {
        UUID trader = traderWithAccount();
        futuresLast("100");
        futuresOrder(
                trader,
                "{\"symbol\": \"" + symbol + "\", \"side\": \"BUY\", \"type\": \"LIMIT\","
                        + " \"timeInForce\": \"GTC\", \"quantity\": 0.1, \"price\": 90}");

        refusedAsSymbolInUse(trader, futuresMarket());
    }

    /**
     * F3 (c): another Futures plan of the pair, ACTIVE or EXECUTED with its position open, refuses a second one
     * (MSG58); nothing of the second plan is stored. A second Spot plan of the pair still activates (BM04 DS-01g).
     */
    @Test
    void F3_anotherFuturesPlanOfThePair_refusesASecondOne() throws Exception {
        UUID trader = traderWithAccount();
        futuresLast("100");
        activePlan(trader, futuresStop());
        refusedAsSymbolInUse(trader, futuresMarket());

        UUID other = traderWithAccount();
        as(other, post(PLANS), futuresMarket())
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("EXECUTED"));
        refusedAsSymbolInUse(other, futuresLimit());

        spotLast("105");
        as(other, post(PLANS), spot("LIMIT", "100", true)).andExpect(status().isCreated());
        as(other, post(PLANS), spot("LIMIT", "101", true))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("ACTIVE"));
    }

    /**
     * F4: a Spot STOP plan's entry triggers; its fill places the take profit and stop loss as an OCO of the plan, so
     * the position is never without its stop loss.
     */
    @Test
    void F4_aSpotStopEntry_getsItsTakeProfitAndStopLossWhenItFills() throws Exception {
        UUID trader = traderWithAccount();
        spotLast("100");
        UUID plan = activePlan(trader, spot("STOP", "102", true));

        spotLast("102.5");
        tradeAt(MarketType.SPOT, "102.5");

        await().atMost(Duration.ofSeconds(10)).until(() -> "EXECUTED".equals(planStatus(plan)));
        assertThat(ordersOf(plan))
                .extracting(row -> row.get("order_type") + " " + row.get("order_status"))
                .containsExactly("STOP_LOSS FILLED", "LIMIT_MAKER NEW", "STOP_LOSS NEW");
    }

    /** F4: a Futures STOP plan's entry triggers; its fill places the closing take profit and stop loss of the plan. */
    @Test
    void F4_aFuturesStopEntry_getsItsTakeProfitAndStopLossWhenItFills() throws Exception {
        UUID trader = traderWithAccount();
        futuresLast("100");
        UUID plan = activePlan(trader, futuresStop());

        futuresLast("102.5");
        tradeAt(MarketType.FUTURES, "102.5");

        await().atMost(Duration.ofSeconds(10)).until(() -> "EXECUTED".equals(planStatus(plan)));
        assertThat(sql.sql("""
                        select order_type || ' ' || side || ' ' || trim(trailing '.' from trim(trailing '0' from stop_price::text))
                          from trade_order
                         where plan_id = ? and order_status = 'NEW' and close_position order by order_type""").param(plan).query(String.class).list())
                .containsExactly("STOP_MARKET SELL 97", "TAKE_PROFIT_MARKET SELL 110");
    }

    /**
     * F4: when the price has already passed the stop loss at the fill, the fill commits, no exit order is placed and
     * the Trader is told (MSG59).
     */
    @Test
    void F4_aStopLossAlreadyPassedAtTheFill_leavesTheFill_andTellsTheTrader() throws Exception {
        UUID trader = traderWithAccount();
        spotLast("100");
        UUID plan = activePlan(trader, spot("STOP", "102", true));

        spotLast("94");
        tradeAt(MarketType.SPOT, "102.5");

        await().atMost(Duration.ofSeconds(10)).until(() -> "EXECUTED".equals(planStatus(plan)));
        assertThat(ordersOf(plan))
                .extracting(row -> row.get("order_type") + " " + row.get("order_status"))
                .containsExactly("STOP_LOSS FILLED");
        assertThat(recordStatus(plan)).isEqualTo("OPEN");
        await().atMost(Duration.ofSeconds(10))
                .until(() -> sql.sql("select count(*) from notification where user_id = ? and source_key = ?")
                                .params(trader, "PLAN_UNPROTECTED:" + plan)
                                .query(Long.class)
                                .single()
                        == 1);
    }

    /**
     * PR #120 F1: a manual sale of coin no record holds (the grant's) while a plan's OCO works leaves the plan's
     * record OPEN and untouched, and announces no close.
     */
    @Test
    void F1_aManualSaleOfUntrackedCoin_leavesThePlansRecordOpen() throws Exception {
        UUID trader = traderWithAccount();
        spotLast("100");
        UUID plan = executedSpotMarket(trader);
        sql.sql("""
                        update wallet_balance b set free_amount = free_amount + 1 from coin c
                         where c.coin_id = b.coin_id and b.user_id = ? and b.wallet_type = 'SPOT' and c.symbol = ?""").params(trader, base()).update();

        demoSpotOrder(trader, "SELL", "1");

        assertThat(recordStatus(plan)).isEqualTo("OPEN");
        assertThat(sql.sql("select exit_quantity from trading_journal where plan_id = ?")
                        .param(plan)
                        .query(BigDecimal.class)
                        .single())
                .isZero();
        assertThat(closedNotices(trader)).isZero();
    }

    /** PR #120 F1: a plan's sale larger than its own record takes the rest from the demo orders' records. */
    @Test
    void F1_aPlansSaleLargerThanItsRecord_fallsThroughToTheDemoRecords() throws Exception {
        UUID trader = traderWithAccount();
        spotLast("100");
        demoSpotOrder(trader, "BUY", "1");
        UUID plan = executedSpotMarket(trader);

        transactions.executeWithoutResult(status -> fillJournal.on(new PaperSpotFilled(
                trader,
                UUID.randomUUID(),
                plan,
                pair,
                false,
                "MARKET",
                false,
                new BigDecimal("101"),
                new BigDecimal("2.5"),
                BigDecimal.ZERO,
                new BigDecimal("2.5"),
                BigDecimal.ONE,
                Instant.now())));

        assertThat(recordStatus(plan)).isEqualTo("CLOSED");
        assertThat(demoRecords(trader))
                .as("1.998 by the plan's record, 0.502 by the demo one")
                .containsExactly("OPEN 0.502");
    }

    /**
     * PR #120 F4: a LIMIT entry that filled in part and was then cancelled leaves its coin with a take profit and stop
     * loss of the plan, sized from what filled.
     */
    @Test
    void F4_aPartlyFilledEntryCancelled_getsItsStopLossForWhatFilled() throws Exception {
        UUID trader = traderWithAccount();
        spotLast("100");
        // One coin offered at 100, the next at 101: the plan's limit buy of 2 at 100 takes one and the rest waits.
        trading.recordDepth(new OrderBookDepth(
                MarketType.SPOT,
                pair,
                TICKS.incrementAndGet(),
                List.of(new PriceLevel(new BigDecimal("99"), BigDecimal.ONE)),
                List.of(
                        new PriceLevel(new BigDecimal("100"), BigDecimal.ONE),
                        new PriceLevel(new BigDecimal("101"), BigDecimal.TEN)),
                Instant.now()));
        String created = body(as(trader, post(PLANS), spot("LIMIT", "100", true))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("EXECUTED")));
        UUID plan = UUID.fromString(JsonPath.read(created, "$.id"));
        UUID entry = sql.sql("select order_id from trade_order where plan_id = ? and order_type = 'LIMIT'")
                .param(plan)
                .query(UUID.class)
                .single();
        assertThat(sql.sql("select order_status || ' ' || executed_quantity || '/' || orig_quantity from trade_order"
                                + " where order_id = ?")
                        .param(entry)
                        .query(String.class)
                        .single())
                .startsWith("PARTIALLY_FILLED");

        as(trader, post("/api/v1/paper/orders/" + entry + "/cancel"), null).andExpect(status().isOk());

        assertThat(sql.sql("""
                        select order_type || ' ' || trim(trailing '.' from trim(trailing '0' from orig_quantity::text))
                          from trade_order where plan_id = ? and order_status = 'NEW' order by order_type""").param(plan).query(String.class).list())
                .as("1 bought less its 0.1 % fee")
                .containsExactly("LIMIT_MAKER 0.999", "STOP_LOSS 0.999");
    }

    private void refusedAsSymbolInUse(UUID trader, String plan) throws Exception {
        long plans = planCount(trader);
        long orders = orderCount(trader);
        as(trader, post(PLANS), plan)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PLAN_SYMBOL_IN_USE"));
        assertThat(planCount(trader)).isEqualTo(plans);
        assertThat(orderCount(trader)).isEqualTo(orders);
    }

    private UUID activePlan(UUID trader, String plan) throws Exception {
        String created = body(as(trader, post(PLANS), plan)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("ACTIVE")));
        return UUID.fromString(JsonPath.read(created, "$.id"));
    }

    private void demoSpotOrder(UUID trader, String side, String quantity) throws Exception {
        as(
                        trader,
                        post("/api/v1/paper/orders"),
                        "{\"pairId\": \"" + pair + "\", \"market\": \"SPOT\", \"side\": \"" + side
                                + "\", \"type\": \"MARKET\", \"quantity\": " + quantity + "}")
                .andExpect(status().is2xxSuccessful());
    }

    private void futuresOrder(UUID trader, String order) throws Exception {
        as(trader, post("/api/v1/paper/futures/order"), order).andExpect(status().is2xxSuccessful());
    }

    /** The demo orders' records of the trader, as status and quantity sold. */
    private List<String> demoRecords(UUID trader) {
        return sql.sql("""
                        select trade_status || ' ' || trim(trailing '.' from trim(trailing '0' from exit_quantity::text))
                          from trading_journal where user_id = ? and plan_id is null order by entry_time""").param(trader).query(String.class).list();
    }

    private String recordStatus(UUID plan) {
        return sql.sql("select trade_status from trading_journal where plan_id = ?")
                .param(plan)
                .query(String.class)
                .single();
    }

    private String planStatus(UUID plan) {
        return sql.sql("select plan_status from trading_plan where plan_id = ?")
                .param(plan)
                .query(String.class)
                .single();
    }

    private void tradeAt(MarketType marketType, String price) {
        paperWorker.onTrade(new MarketTrade(
                marketType,
                pair,
                TICKS.incrementAndGet(),
                new BigDecimal(price),
                BigDecimal.ONE,
                Instant.now().plusSeconds(1),
                false,
                Instant.now().plusSeconds(1)));
    }

    /** A second Futures pair, with its prices, for a plan on another symbol. */
    private void otherFuturesPair() {
        String other = "PQ" + Long.toString(System.nanoTime() % 1_000_000_000L) + "USDT";
        otherPair = new MarketTestData(sql, Instant.now()).pair(other, true, true, "TRADING", "TRADING", 0);
        sql.sql("""
                        update crypto_pair set spot_tick_size = 0.01, spot_step_size = 0.001, spot_min_notional = 5,
                               futures_tick_size = 0.01, futures_step_size = 0.001, futures_min_notional = 5
                         where pair_id = ?""").param(otherPair).update();
        sql.sql("""
                        insert into leverage_bracket (pair_id, bracket_no, notional_floor, notional_cap, max_leverage,
                                                      maintenance_margin_rate, maintenance_amount, updated_at)
                        values (?, 1, 0, 50000, 125, 0.004, 0, ?)""").params(otherPair, now()).update();
        futuresLast(other, "100");
    }

    private long closedNotices(UUID trader) {
        return sql.sql("select count(*) from notification where user_id = ? and source_key like 'POSITION_CLOSED:%'")
                .param(trader)
                .query(Long.class)
                .single();
    }

    private UUID executedSpotMarket(UUID trader) throws Exception {
        String created = body(as(trader, post(PLANS), spot("MARKET", null, true))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("EXECUTED")));
        return UUID.fromString(JsonPath.read(created, "$.id"));
    }

    private String futuresMarket() {
        return futuresMarket(pair);
    }

    private static String futuresMarket(UUID pair) {
        return "{\"pairId\": \"" + pair + "\", \"market\": \"FUTURES\", \"direction\": \"LONG\","
                + " \"entryType\": \"MARKET\", \"stopLoss\": 95, \"takeProfit\": 110,"
                + " \"leverage\": 5, \"activate\": true}";
    }

    private static BigDecimal decimal(String json, String path) {
        Object value = JsonPath.read(json, path);
        return new BigDecimal(String.valueOf(value));
    }

    // ------------------------------------------------------------------------------------------

    private String spot(String entryType, String entry, boolean activate) {
        return "{\"pairId\": \"" + pair + "\", \"market\": \"SPOT\", \"direction\": \"LONG\", \"entryType\": \""
                + entryType + "\"" + (entry == null ? "" : ", \"entryPrice\": " + entry)
                + ", \"stopLoss\": 95, \"takeProfit\": 110, \"activate\": " + activate + "}";
    }

    private String futuresStop() {
        return "{\"pairId\": \"" + pair + "\", \"market\": \"FUTURES\", \"direction\": \"LONG\","
                + " \"entryType\": \"STOP\", \"entryPrice\": 102, \"stopLoss\": 97, \"takeProfit\": 110,"
                + " \"leverage\": 5, \"activate\": true}";
    }

    private String futuresLimit() {
        return "{\"pairId\": \"" + pair + "\", \"market\": \"FUTURES\", \"direction\": \"LONG\","
                + " \"entryType\": \"LIMIT\", \"entryPrice\": 100, \"stopLoss\": 95, \"takeProfit\": 110,"
                + " \"leverage\": 5, \"activate\": true}";
    }

    private List<Map<String, Object>> ordersOf(UUID plan) {
        return sql.sql("""
                        select order_type, order_status, executed_quantity from trade_order
                         where plan_id = ? order by created_at, order_id""").param(plan).query().listOfRows();
    }

    private long planCount(UUID trader) {
        return sql.sql("select count(*) from trading_plan where user_id = ?")
                .param(trader)
                .query(Long.class)
                .single();
    }

    private long orderCount(UUID trader) {
        return sql.sql("select count(*) from trade_order where user_id = ?")
                .param(trader)
                .query(Long.class)
                .single();
    }

    private BigDecimal spot(UUID trader, String coin) {
        return balance(trader, coin, "b.free_amount + b.locked_amount");
    }

    private BigDecimal locked(UUID trader, String coin) {
        return balance(trader, coin, "b.locked_amount");
    }

    private BigDecimal balance(UUID trader, String coin, String column) {
        return sql.sql("select coalesce(sum(" + column + "), 0) from wallet_balance b join coin c on c.coin_id ="
                        + " b.coin_id where b.user_id = ? and b.wallet_type = 'SPOT' and c.symbol = ?")
                .params(trader, coin)
                .query(BigDecimal.class)
                .single();
    }

    private String base() {
        return symbol.replace("USDT", "");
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
        futuresLast(symbol, last);
    }

    private void futuresLast(String symbol, String last) {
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

    private UUID traderWithAccount() throws Exception {
        UUID id = trader();
        as(id, post("/api/v1/paper/account"), null).andExpect(status().isCreated());
        return id;
    }

    private UUID trader() {
        UUID id = UUID.randomUUID();
        sql.sql("""
                        insert into user_account (user_id, email, password_hash, role, account_status, created_at,
                                                  updated_at)
                        values (?, ?, 'x', 'TRADER', 'ACTIVE', ?, ?)""").params(id, id + "@rf33.invalid", now(), now()).update();
        sql.sql("""
                        insert into user_profile (user_id, display_name, default_capital, risk_profile, created_at,
                                                  updated_at)
                        values (?, 'Trader', 1000, 'BALANCED', ?, ?)""").params(id, now(), now()).update();
        traders.add(id);
        return id;
    }

    private static Timestamp now() {
        return Timestamp.from(Instant.now());
    }

    private static String body(ResultActions result) throws Exception {
        return result.andReturn().getResponse().getContentAsString();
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
