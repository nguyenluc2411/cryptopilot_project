package com.cryptopilot.paper.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.contains;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cryptopilot.admin.service.impl.StoredSettings;
import com.cryptopilot.admin.service.impl.SystemSettingReader;
import com.cryptopilot.auth.config.JwtConfig;
import com.cryptopilot.market.BookTop;
import com.cryptopilot.market.MarketTestData;
import com.cryptopilot.market.OrderBookDepth;
import com.cryptopilot.market.OrderBookDepth.PriceLevel;
import com.cryptopilot.market.client.StreamMessage.MarkPriceMessage;
import com.cryptopilot.market.client.StreamMessage.TickerMessage;
import com.cryptopilot.market.model.enums.MarketType;
import com.cryptopilot.market.service.PriceCacheService;
import com.cryptopilot.market.service.impl.TradingMarketData;
import com.cryptopilot.paper.PaperLedgerInvariant;
import com.cryptopilot.paper.dto.response.FuturesAccountResponse;
import com.cryptopilot.paper.dto.response.FuturesAlgoOrderResponse;
import com.cryptopilot.paper.dto.response.FuturesConfigUpdateResponse;
import com.cryptopilot.paper.dto.response.FuturesMarginCallResponse;
import com.cryptopilot.paper.dto.response.FuturesOrderUpdateResponse;
import com.cryptopilot.paper.event.FuturesAccountChanged;
import com.cryptopilot.paper.event.PaperPositionClosed;
import com.cryptopilot.paper.job.FuturesFundingJob;
import com.cryptopilot.paper.model.CrossAccount;
import com.cryptopilot.paper.model.LiquidationLevel;
import com.cryptopilot.paper.model.RestingOrder;
import com.cryptopilot.paper.model.TriggerOrder;
import com.cryptopilot.paper.model.enums.FillSource;
import com.cryptopilot.paper.model.enums.MarginType;
import com.cryptopilot.paper.model.enums.OrderSide;
import com.cryptopilot.paper.model.enums.OrderStatus;
import com.cryptopilot.paper.model.enums.PositionDirection;
import com.cryptopilot.paper.model.enums.TriggerCondition;
import com.cryptopilot.paper.service.FuturesOrderService;
import com.cryptopilot.paper.service.FuturesPositionWarningService;
import com.cryptopilot.paper.service.PaperMatchingService;
import com.cryptopilot.paper.service.impl.FuturesPairStop;
import com.cryptopilot.support.InAppNotifications;
import com.cryptopilot.support.TestcontainersConfig;
import com.cryptopilot.user.model.enums.UserRole;
import com.jayway.jsonpath.JsonPath;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.hamcrest.CustomMatcher;
import org.hamcrest.Matcher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.messaging.simp.SimpMessageSendingOperations;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.ResultMatcher;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Paper Futures orders end to end, on the database: placement with the exchange's refusals and codes, execution on
 * arrival against the Futures book, a waiting order filled by the engine, and what each fill does to the one-way
 * position, the Futures wallet, the isolated wallet and its audit rows; then the positions and the account read at
 * the mark, the transfer out limited by what can be withdrawn, the margin of an isolated position and the closes;
 * what each committed change pushes on the Trader's Futures queues; what a stale mark price refuses; and the
 * conditional orders, placed, triggered and ended; the liquidation of isolated positions; funding; the amendment of a
 * waiting order, the calculator and the order form's risk warnings; the warnings of held positions; GTD orders and
 * the commission; a pair taken out of service.
 *
 * <p>The Futures wallet is opened with 5,000 USDT. The commission is set to zero for these tests, so the amounts of
 * the margin, liquidation and funding rules read plainly; {@code FuturesCommissionApiTest} settles it at its rates.
 *
 * <p>Rule: TR-15, TR-16, TR-17, TR-18, TR-19, TR-20, TR-21, TR-22, TR-22a, TR-24, TR-25, TR-26, TR-27, TR-41, TR-44, TR-46; D-127; Q-T10.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
@RecordApplicationEvents
class FuturesOrderApiTest {

    private static final String FUTURES = "/api/v1/paper/futures";

    /** The PRO package of 30 days that V11 seeded, which has the Futures feature. */
    private static final UUID PRO_PACKAGE = UUID.fromString("019b76da-a800-7002-8000-000000000003");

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
    private TradingMarketData trading;

    @Autowired
    private PaperMatchingService matching;

    @MockitoSpyBean
    private SimpMessageSendingOperations broker;

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private FuturesFundingJob funding;

    @Autowired
    private FuturesPositionWarningService positionWarnings;

    @Autowired
    private FuturesOrderService futuresOrders;

    @Autowired
    private FuturesPairStop pairStop;

    @Autowired
    private ApplicationEvents closedEvents;

    private final List<UUID> traders = new ArrayList<>();
    private final List<String> preStoredCoins = new ArrayList<>();
    private UUID pair;
    private String symbol;

    @Autowired
    private SystemSettingReader settingReader;

    private StoredSettings settings;
    private final Map<String, String> feesBefore = new LinkedHashMap<>();

    @BeforeEach
    void noCommission() {
        settings = new StoredSettings(sql, settingReader);
        for (String key : List.of("FUTURES_MAKER_FEE", "FUTURES_TAKER_FEE")) {
            feesBefore.put(key, settings.get(key));
            settings.set(key, "0");
        }
    }

    @AfterEach
    void commissionBack() {
        feesBefore.forEach(settings::set);
    }

    @BeforeEach
    void insertPair() {
        preStoredCoins.addAll(sql.sql("select symbol from coin where symbol in ('USDT', 'BTC', 'ETH', 'BNB')")
                .query(String.class)
                .list());
        symbol = "FO" + Long.toString(System.nanoTime() % 1_000_000_000L) + "USDT";
        pair = new MarketTestData(sql, Instant.now()).pair(symbol, true, true, "TRADING", "TRADING", 0);
        sql.sql("""
                        update crypto_pair set spot_tick_size = 0.01, spot_step_size = 0.001, spot_min_notional = 5,
                               futures_tick_size = 0.1, futures_step_size = 0.001, futures_min_notional = 5
                         where pair_id = ?""").param(pair).update();
        bracket(1, "0", "50000", 125, "0.004", "0");
        bracket(2, "50000", "600000", 100, "0.005", "50");
        bracket(3, "600000", "3000000", 20, "0.0065", "950");
        mark("100");
    }

    @AfterEach
    void removeRows() {
        // The risk notices (TR-43) are written after the commit: wait for them before the Traders go.
        await().atMost(Duration.ofSeconds(10))
                .until(() -> sql.sql("select count(*) from event_publication"
                                        + " where listener_id like '%FuturesNotificationListener%'"
                                        + " and completion_date is null")
                                .query(Long.class)
                                .single()
                        == 0);
        for (UUID trader : traders) {
            sql.sql("delete from notification where user_id = ?").param(trader).update();
            for (String table : List.of(
                    "trading_journal",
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
            sql.sql("""
                            delete from user_subscription
                             where order_id in (select order_id from subscription_order where user_id = ?)""").param(trader).update();
            sql.sql("delete from subscription_order where user_id = ?")
                    .param(trader)
                    .update();
            // Paper notices (TR-29) and their pushes are written after the commit: awaited first.
            InAppNotifications.remove(sql, List.of(trader));
            sql.sql("delete from user_account where user_id = ?").param(trader).update();
        }
        trading.retainOnly(MarketType.FUTURES, List.of());
        sql.sql("delete from funding_rate_history where pair_id = ?")
                .param(pair)
                .update();
        sql.sql("delete from leverage_bracket where pair_id = ?").param(pair).update();
        sql.sql("delete from order_matching_watermark where pair_id = ?")
                .param(pair)
                .update();
        new MarketTestData(sql, Instant.now()).remove(pair);
        for (String coin : List.of("USDT", "BTC", "ETH", "BNB")) {
            if (!preStoredCoins.contains(coin)) {
                sql.sql("""
                                delete from coin where symbol = ?
                                   and not exists (select 1 from crypto_pair
                                                    where base_coin_id = coin.coin_id or quote_coin_id = coin.coin_id)""").param(coin).update();
            }
        }
    }

    // ------------------------------------------------------------------------------------------
    // Placement and refusals
    // ------------------------------------------------------------------------------------------

    @Test
    void D128_aFreeTrader_tradesPaperFutures_likeSpot() throws Exception {
        UUID trader = trader(false);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));

        place(trader, market("BUY", "1")).andExpect(status().isOk());
        assertThat(orderCount(trader)).isOne();
    }

    @Test
    void TR15_theShapeOfTheType_isChecked_andConditionalTypesAreAlgoOrders() throws Exception {
        UUID trader = trader(true);

        place(trader, """
                        {"symbol": "%s", "side": "BUY", "type": "STOP_MARKET", "quantity": "1"}""".formatted(symbol))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.type").value("MSG15"));
        place(trader, """
                        {"symbol": "%s", "side": "BUY", "type": "LIMIT", "quantity": "1"}""".formatted(symbol))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.price").value("MSG01"));
        place(trader, """
                        {"symbol": "%s", "side": "BUY", "type": "MARKET", "quantity": "1", "price": "100"}""".formatted(symbol))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.price").value("MSG15"));
        place(trader, """
                        {"symbol": "%s", "side": "BUY", "positionSide": "LONG", "type": "MARKET", "quantity": "1"}""".formatted(symbol))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PAPER_POSITION_SIDE"))
                .andExpect(jsonPath("$.binanceCode").value(-4061));
        assertThat(orderCount(trader)).isZero();
    }

    @Test
    void TR15_theFiltersOfTheFuturesPair_areChecked_neverRounded() throws Exception {
        UUID trader = trader(true);

        place(trader, limit("BUY", "GTC", "100.05", "1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PAPER_PRICE_FILTER"));
        place(trader, limit("BUY", "GTC", "100", "0.0005"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PAPER_LOT_SIZE"));
        place(trader, limit("BUY", "GTC", "100", "0.01"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PAPER_NOTIONAL"));
        assertThat(orderCount(trader)).isZero();
    }

    @Test
    void TR15_anOrderCostingMoreThanTheAvailableBalance_isRefused() throws Exception {
        UUID trader = trader(true);
        leverage(trader, 1);

        place(trader, limit("BUY", "GTC", "99", "60"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PAPER_INSUFFICIENT_MARGIN"))
                .andExpect(jsonPath("$.binanceCode").value(-2019))
                .andExpect(jsonPath("$.binanceMsg").value("Margin is insufficient."));
        // 50 at 99, 1x: 4,950 of the 5,000 available.
        place(trader, limit("BUY", "GTC", "99", "50")).andExpect(status().isOk());
        // The waiting order's margin is no longer available.
        place(trader, limit("BUY", "GTC", "99", "1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.binanceCode").value(-2019));
    }

    @Test
    void TR15_aPositionPastTheLeveragesLargestNotional_isRefused() throws Exception {
        UUID trader = trader(true);
        leverage(trader, 125);

        // 125x allows 50,000 of notional: 501 at 99.9 is 50,049.9.
        place(trader, limit("BUY", "GTC", "99.9", "501"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAPER_MAX_POSITION_AT_LEVERAGE"))
                .andExpect(jsonPath("$.binanceCode").value(-2027));
    }

    @Test
    void TR15_aReduceOnlyOrderWithoutAPosition_isRefused() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));

        place(trader, """
                        {"symbol": "%s", "side": "SELL", "type": "MARKET", "quantity": "1", "reduceOnly": true}""".formatted(symbol))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAPER_REDUCE_ONLY_REJECTED"))
                .andExpect(jsonPath("$.binanceCode").value(-2022));
    }

    @Test
    void TR15_aPostOnlyThatWouldTake_isRefused_andAFokTheBookCannotFill_expires() throws Exception {
        UUID trader = trader(true);
        // Only 0.5 at or below 100: the next level is past the FOK's price.
        depth(List.of(level("100", "0.5"), level("100.5", "5")), List.of(level("99.9", "5")));

        place(trader, limit("BUY", "GTX", "100", "1"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAPER_ORDER_WOULD_TAKE"))
                .andExpect(jsonPath("$.binanceCode").value(-5022));
        place(trader, limit("BUY", "FOK", "100", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("EXPIRED"))
                .andExpect(jsonPath("$.executedQty").value(numeric("0")));
        assertThat(openPositions(trader)).isZero();
    }

    /**
     * TR-39 (plan 5.1): with PERCENT_PRICE 1.05 / 0.95 and the mark at 100, a BUY LIMIT above 105 and a SELL LIMIT
     * below 95 are refused, as is a MARKET BUY whose best ask is above 105; at the bound the order is taken.
     */
    @Test
    void TR39_percentPrice_keepsALimitPriceNearTheMark_andAMarketOrderOffAFarBook() throws Exception {
        sql.sql("update crypto_pair set futures_multiplier_up = 1.05, futures_multiplier_down = 0.95 where pair_id = ?")
                .param(pair)
                .update();
        UUID trader = trader(true);

        place(trader, limit("BUY", "GTC", "105.1", "1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PAPER_PERCENT_PRICE"))
                .andExpect(jsonPath("$.binanceCode").value(-4016));
        place(trader, limit("SELL", "GTC", "94.9", "1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.binanceCode").value(-4024));
        place(trader, limit("BUY", "GTC", "95", "1")).andExpect(status().isOk());
        place(trader, limit("SELL", "GTC", "105", "1")).andExpect(status().isOk());

        depth(List.of(level("105.5", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.binanceCode").value(-4131));
        place(trader, market("SELL", "1")).andExpect(status().isOk());
    }

    @Test
    void TR15_aKeySentAgain_returnsTheOrderPlaced_andAKeyReusedForAnotherOrder_isAConflict() throws Exception {
        UUID trader = trader(true);
        String body = """
                {"symbol": "%s", "side": "BUY", "type": "LIMIT", "price": "90", "quantity": "1",
                 "newClientOrderId": "web-1"}""".formatted(symbol);

        String first = id(place(trader, body).andExpect(status().isOk()));
        place(trader, body)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderId").value(first));
        place(trader, body.replace("\"90\"", "\"91\"")).andExpect(status().isConflict());
        assertThat(orderCount(trader)).isEqualTo(1);
    }

    // ------------------------------------------------------------------------------------------
    // Waiting orders, cancels and reads
    // ------------------------------------------------------------------------------------------

    @Test
    void TR15_aLimitBelowTheBook_waits_isListed_andCancelled_andNeverShowsOnSpot() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));

        String id = id(place(trader, limit("BUY", "GTC", "95", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NEW"))
                .andExpect(jsonPath("$.positionSide").value("BOTH"))
                .andExpect(jsonPath("$.reduceOnly").value(false)));

        as(trader, get(FUTURES + "/openOrders"), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].orderId").value(id))
                .andExpect(jsonPath("$[0].symbol").value(symbol));
        as(trader, get("/api/v1/paper/orders/open"), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        as(trader, get("/api/v1/paper/orders/" + id), null).andExpect(status().isNotFound());
        as(trader, get(FUTURES + "/order").param("symbol", symbol).param("orderId", id), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.price").value(numeric("95.0")));

        as(trader, delete(FUTURES + "/order").param("symbol", symbol).param("orderId", id), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELED"));
        as(trader, delete(FUTURES + "/order").param("symbol", symbol).param("orderId", id), null)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.binanceCode").value(-2011));
        as(trader, get(FUTURES + "/allOrders").param("symbol", symbol), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].status").value("CANCELED"));
    }

    @Test
    void TR15_cancelAll_endsEveryWorkingOrderOfThePair() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, limit("BUY", "GTC", "95", "1")).andExpect(status().isOk());
        place(trader, limit("SELL", "GTC", "105", "1")).andExpect(status().isOk());

        as(trader, delete(FUTURES + "/allOpenOrders").param("symbol", symbol), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));
        as(trader, get(FUTURES + "/openOrders").param("symbol", symbol), null)
                .andExpect(jsonPath("$.length()").value(0));
    }

    // ------------------------------------------------------------------------------------------
    // Executions and the position
    // ------------------------------------------------------------------------------------------

    @Test
    void TR16_aMarketBuy_takesTheLevels_andOpensACrossLongAtTheirAverage() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "0.5"), level("101", "2")), List.of(level("99.9", "5")));

        String id = id(place(trader, market("BUY", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FILLED"))
                .andExpect(jsonPath("$.executedQty").value(numeric("1.0")))
                .andExpect(jsonPath("$.avgPrice").value(numeric("100.5"))));

        Map<String, Object> position = position(trader);
        assertThat(position.get("direction")).isEqualTo("LONG");
        assertThat(position.get("margin_type")).isEqualTo("CROSSED");
        assertThat((BigDecimal) position.get("quantity")).isEqualByComparingTo("1");
        assertThat((BigDecimal) position.get("entry_price")).isEqualByComparingTo("100.5");
        assertThat(position.get("isolated_wallet_amount")).isNull();
        as(trader, get(FUTURES + "/userTrades").param("symbol", symbol), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].orderId").value(id))
                .andExpect(jsonPath("$[0].maker").value(false))
                .andExpect(jsonPath("$[0].buyer").value(true))
                .andExpect(jsonPath("$[0].commissionAsset").value("USDT"))
                .andExpect(jsonPath("$[0].realizedPnl").value(numeric("0")));
        assertThat(wallet(trader)).isEqualByComparingTo("5000");
    }

    @Test
    void TR16_closingAtAProfit_realisesItIntoTheFuturesWallet() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());

        depth(List.of(level("110.1", "5")), List.of(level("110", "5")));
        place(trader, market("SELL", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FILLED"));

        assertThat(openPositions(trader)).isZero();
        Map<String, Object> closed = sql.sql("select * from futures_position where user_id = ?")
                .param(trader)
                .query()
                .singleRow();
        assertThat(closed.get("position_status")).isEqualTo("CLOSED");
        assertThat(closed.get("close_reason")).isEqualTo("MANUAL");
        assertThat((BigDecimal) closed.get("realized_pnl_amount")).isEqualByComparingTo("10");
        assertThat((BigDecimal) closed.get("close_avg_price")).isEqualByComparingTo("110");
        assertThat(wallet(trader)).isEqualByComparingTo("5010");
        assertThat(ledgerSum(trader)).isEqualByComparingTo(wallet(trader));
    }

    @Test
    void TR16_aReversal_closesTheLong_andOpensAShort_inTwoFills() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());

        depth(List.of(level("110.1", "5")), List.of(level("110", "5")));
        String id = id(place(trader, market("SELL", "1.5")).andExpect(status().isOk()));

        List<Map<String, Object>> fills =
                sql.sql("""
                        select f.fill_quantity, f.realized_pnl_amount, p.direction, p.position_status
                          from order_fill f join futures_position p on p.position_id = f.position_id
                         where f.order_id = ? order by p.direction""").param(UUID.fromString(id)).query().listOfRows();
        assertThat(fills).hasSize(2);
        assertThat(fills.get(0).get("direction")).isEqualTo("LONG");
        assertThat(fills.get(0).get("position_status")).isEqualTo("CLOSED");
        assertThat((BigDecimal) fills.get(0).get("fill_quantity")).isEqualByComparingTo("1");
        assertThat((BigDecimal) fills.get(0).get("realized_pnl_amount")).isEqualByComparingTo("10");
        assertThat(fills.get(1).get("direction")).isEqualTo("SHORT");
        assertThat(fills.get(1).get("position_status")).isEqualTo("OPEN");
        assertThat((BigDecimal) fills.get(1).get("fill_quantity")).isEqualByComparingTo("0.5");
        Map<String, Object> position = position(trader);
        assertThat((BigDecimal) position.get("entry_price")).isEqualByComparingTo("110");
        assertThat(wallet(trader)).isEqualByComparingTo("5010");
    }

    @Test
    void TR16_anIsolatedPosition_takesItsMarginFromTheCrossWallet_andReleasesItWhenClosed() throws Exception {
        UUID trader = trader(true);
        isolated(trader, 10);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));

        place(trader, market("BUY", "2")).andExpect(status().isOk());

        Map<String, Object> position = position(trader);
        UUID positionId = (UUID) position.get("position_id");
        // 2 at 100, 10x, the mark at 100: no open loss.
        assertThat((BigDecimal) position.get("isolated_wallet_amount")).isEqualByComparingTo("20");
        depth(List.of(level("95.1", "5")), List.of(level("95", "5")));
        place(trader, market("SELL", "1")).andExpect(status().isOk());
        assertThat((BigDecimal) position(trader).get("isolated_wallet_amount")).isEqualByComparingTo("10");

        place(trader, market("SELL", "1")).andExpect(status().isOk());

        assertThat(openPositions(trader)).isZero();
        List<Map<String, Object>> rows = sql.sql("""
                        select adjustment_type, amount, iw_after_amount from futures_margin_adjustment
                         where position_id = ? order by created_at, adjustment_id""").param(positionId).query().listOfRows();
        assertThat(rows).extracting(row -> row.get("adjustment_type")).containsExactly("OPEN", "RELEASE", "CLOSE");
        assertThat(rows.stream().map(row -> (BigDecimal) row.get("amount")).reduce(BigDecimal.ZERO, BigDecimal::add))
                .isEqualByComparingTo("0");
        assertThat((BigDecimal) rows.getLast().get("iw_after_amount")).isEqualByComparingTo("0");
        // Lost 5 on each unit: the loss stayed within the isolated margin released.
        assertThat(wallet(trader)).isEqualByComparingTo("4990");
        assertThat(ledgerSum(trader)).isEqualByComparingTo(wallet(trader));
    }

    @Test
    void TR16_aReduceOnlyOrderLargerThanThePosition_closesItAndExpiresTheRest() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());

        place(trader, """
                        {"symbol": "%s", "side": "SELL", "type": "MARKET", "quantity": "3", "reduceOnly": true}""".formatted(symbol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("EXPIRED"))
                .andExpect(jsonPath("$.executedQty").value(numeric("1.0")));

        assertThat(openPositions(trader)).isZero();
    }

    @Test
    void TR16_aWaitingLimit_filledByTheEngine_opensThePositionAsAMaker() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        String id = id(place(trader, limit("BUY", "GTC", "98", "1")).andExpect(status().isOk()));

        boolean filled = matching.fill(
                new RestingOrder(
                        UUID.fromString(id),
                        trader,
                        MarketType.FUTURES,
                        pair,
                        OrderSide.BUY,
                        new BigDecimal("98"),
                        Instant.now().minusSeconds(1)),
                Instant.now(),
                FillSource.LIVE);

        assertThat(filled).isTrue();
        as(trader, get(FUTURES + "/order").param("symbol", symbol).param("orderId", id), null)
                .andExpect(jsonPath("$.status").value("FILLED"));
        assertThat((BigDecimal) position(trader).get("entry_price")).isEqualByComparingTo("98");
        as(trader, get(FUTURES + "/userTrades").param("symbol", symbol), null)
                .andExpect(jsonPath("$[0].maker").value(true));
    }

    @Test
    void TR15_anIocLimit_takesWhatIsThere_andTheRestExpires() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "0.4"), level("100.5", "5")), List.of(level("99.9", "5")));

        place(trader, limit("BUY", "IOC", "100", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("EXPIRED"))
                .andExpect(jsonPath("$.statusReason").value("NOT_FILLABLE_ON_ARRIVAL"))
                .andExpect(jsonPath("$.executedQty").value(numeric("0.4")));
        assertThat((BigDecimal) position(trader).get("quantity")).isEqualByComparingTo("0.4");
    }

    @Test
    void TR15_withoutACurrentPrice_aMarketOrIocOrder_isRefused_andAGtcWaits() throws Exception {
        UUID trader = trader(true);

        place(trader, market("BUY", "1")).andExpect(status().isServiceUnavailable());
        place(trader, limit("BUY", "IOC", "100", "1")).andExpect(status().isServiceUnavailable());
        place(trader, limit("BUY", "GTC", "100", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NEW"));
    }

    @Test
    void TR15_anOrder_isNamedByItsIdOrItsClientOrderId_onItsPairOnly() throws Exception {
        UUID trader = trader(true);
        place(trader, """
                        {"symbol": "%s", "side": "BUY", "type": "LIMIT", "price": "90", "quantity": "1",
                         "newClientOrderId": "web-2"}""".formatted(symbol)).andExpect(status().isOk());

        as(trader, get(FUTURES + "/order").param("symbol", symbol), null)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.orderId").value("MSG01"));
        as(trader, get(FUTURES + "/order").param("symbol", symbol).param("origClientOrderId", "nope"), null)
                .andExpect(status().isNotFound());
        as(trader, delete(FUTURES + "/order").param("symbol", symbol).param("origClientOrderId", "web-2"), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELED"))
                .andExpect(jsonPath("$.clientOrderId").value("web-2"));
        as(trader, get(FUTURES + "/allOrders").param("symbol", symbol).param("limit", "0"), null)
                .andExpect(status().isBadRequest());
        as(
                        trader,
                        get(FUTURES + "/userTrades")
                                .param("symbol", symbol)
                                .param("startTime", "2026-10-02T00:00:00Z")
                                .param("endTime", "2026-10-01T00:00:00Z"),
                        null)
                .andExpect(status().isBadRequest());
        as(trader, get(FUTURES + "/userTrades").param("symbol", symbol).param("limit", "1000"), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void TR15_whileALiquidationRuns_orInHedgeMode_noOrderIsTaken() throws Exception {
        UUID trader = trader(true);
        as(trader, get(FUTURES + "/accountConfig"), null).andExpect(status().isOk());

        sql.sql("update futures_account_config set dual_side_position = true where user_id = ?")
                .param(trader)
                .update();
        place(trader, market("BUY", "1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.binanceCode").value(-4061));
        sql.sql("update futures_account_config set liquidating_since = now() where user_id = ?")
                .param(trader)
                .update();
        place(trader, market("BUY", "1"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.binanceCode").value(-2023));
    }

    @Test
    void TR16_onceThePositionIsSmaller_theReduceOnlyOrdersThatNoLongerFit_expire_newestFirst() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        String older = id(place(trader, """
                        {"symbol": "%s", "side": "SELL", "type": "LIMIT", "price": "120", "quantity": "0.4",
                         "reduceOnly": true}""".formatted(symbol)).andExpect(status().isOk()));
        String newer = id(place(trader, """
                        {"symbol": "%s", "side": "SELL", "type": "LIMIT", "price": "121", "quantity": "0.4",
                         "reduceOnly": true}""".formatted(symbol)).andExpect(status().isOk()));

        place(trader, market("SELL", "0.5")).andExpect(status().isOk());

        assertThat(statusOf(older)).isEqualTo("NEW");
        assertThat(statusOf(newer)).isEqualTo("EXPIRED");
        place(trader, market("SELL", "0.5")).andExpect(status().isOk());
        assertThat(statusOf(older)).isEqualTo("EXPIRED");
    }

    @Test
    void TR16_anIsolatedLossBeyondItsWallet_isAnInsuranceCover_andNeverReachesTheCrossWallet() throws Exception {
        UUID trader = trader(true);
        isolated(trader, 10);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        UUID positionId = (UUID) position(trader).get("position_id");

        // 15 lost on a wallet of 10: the 5 beyond it is covered.
        depth(List.of(level("85.1", "5")), List.of(level("85", "5")));
        place(trader, market("SELL", "1")).andExpect(status().isOk());

        assertThat(wallet(trader)).isEqualByComparingTo("4990");
        assertThat(ledgerSum(trader)).isEqualByComparingTo(wallet(trader));
        assertThat(sql.sql("""
                                select amount from wallet_ledger_entry
                                 where user_id = ? and entry_type = 'INSURANCE_COVER'""").param(trader).query(BigDecimal.class).single()).isEqualByComparingTo("5");
        Map<String, Object> close = sql.sql("""
                        select amount, ref_type from futures_margin_adjustment
                         where position_id = ? and adjustment_type = 'CLOSE'""").param(positionId).query().singleRow();
        assertThat((BigDecimal) close.get("amount")).isEqualByComparingTo("-10");
        assertThat(close.get("ref_type")).isEqualTo("LEDGER");
    }

    @Test
    void TR16_aCrossWalletLeftBelowZeroWithNoCrossPosition_isMadeGoodByAnInsuranceCover() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "500")), List.of(level("99.9", "500")));
        place(trader, market("BUY", "100")).andExpect(status().isOk());

        // 6,000 lost on a wallet of 5,000.
        depth(List.of(level("40.1", "500")), List.of(level("40", "500")));
        place(trader, market("SELL", "100")).andExpect(status().isOk());

        assertThat(wallet(trader)).isEqualByComparingTo("0");
        assertThat(ledgerSum(trader)).isEqualByComparingTo("0");
    }

    @Test
    void TR16_anIsolatedOrderThatCanNoLongerBeFundedAtItsFill_expires() throws Exception {
        UUID trader = trader(true);
        isolated(trader, 10);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        String id = id(place(trader, limit("BUY", "GTC", "98", "1")).andExpect(status().isOk()));
        // The cross wallet emptied meanwhile.
        sql.sql("update wallet_balance set free_amount = 1 where user_id = ? and wallet_type = 'FUTURES'")
                .param(trader)
                .update();

        matching.fill(
                new RestingOrder(
                        UUID.fromString(id),
                        trader,
                        MarketType.FUTURES,
                        pair,
                        OrderSide.BUY,
                        new BigDecimal("98"),
                        Instant.now().minusSeconds(1)),
                Instant.now(),
                FillSource.LIVE);

        assertThat(statusOf(id)).isEqualTo("EXPIRED");
        assertThat(openPositions(trader)).isZero();
    }

    // ------------------------------------------------------------------------------------------
    // Positions and the account at the mark
    // ------------------------------------------------------------------------------------------

    /** Plan 4.5, example 1: Long 0.1 at 60,000, 10x, a wallet of 600, MMR 0.4 %: liquidated at 54,216.87. */
    @Test
    void TR18_anIsolatedLong_showsItsLiquidationPrice_marginAndMarginRatio() throws Exception {
        UUID trader = trader(true);
        isolated(trader, 10);
        mark("60000");
        depth(List.of(level("60000", "5")), List.of(level("59999.9", "5")));
        place(trader, market("BUY", "0.1")).andExpect(status().isOk());

        as(trader, get(FUTURES + "/positionRisk").param("symbol", symbol), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].positionAmt").value(numeric("0.1")))
                .andExpect(jsonPath("$[0].entryPrice").value(numeric("60000")))
                .andExpect(jsonPath("$[0].breakEvenPrice").value(numeric("60000")))
                .andExpect(jsonPath("$[0].markPrice").value(numeric("60000")))
                .andExpect(jsonPath("$[0].liquidationPrice").value(numeric("54216.9")))
                .andExpect(jsonPath("$[0].isolatedWallet").value(numeric("600")))
                .andExpect(jsonPath("$[0].isolatedMargin").value(numeric("600")))
                .andExpect(jsonPath("$[0].notional").value(numeric("6000")))
                .andExpect(jsonPath("$[0].positionInitialMargin").value(numeric("600")))
                .andExpect(jsonPath("$[0].maintMargin").value(numeric("24")))
                .andExpect(jsonPath("$[0].marginRatio").value(numeric("0.04")))
                .andExpect(jsonPath("$[0].marginType").value("ISOLATED"))
                .andExpect(jsonPath("$[0].leverage").value(10))
                .andExpect(jsonPath("$[0].marginAsset").value("USDT"));

        mark("59000");
        as(trader, get(FUTURES + "/positionRisk"), null)
                .andExpect(jsonPath("$[0].unRealizedProfit").value(numeric("-100")))
                .andExpect(jsonPath("$[0].isolatedMargin").value(numeric("500")))
                .andExpect(jsonPath("$[0].notional").value(numeric("5900")))
                .andExpect(jsonPath("$[0].liquidationPrice").value(numeric("54216.9")));
        // The isolated wallet is outside the cross wallet, and its loss does not reach the cross side.
        as(trader, get(FUTURES + "/account"), null)
                .andExpect(jsonPath("$.totalWalletBalance").value(numeric("5000")))
                .andExpect(jsonPath("$.totalCrossWalletBalance").value(numeric("4400")))
                .andExpect(jsonPath("$.totalUnrealizedProfit").value(numeric("-100")))
                .andExpect(jsonPath("$.totalMarginBalance").value(numeric("4900")))
                .andExpect(jsonPath("$.availableBalance").value(numeric("4400")))
                .andExpect(jsonPath("$.maxWithdrawAmount").value(numeric("4400")));
    }

    @Test
    void TR18_aCrossPosition_movesTheAvailableBalance_andTheTransferOutIsLimitedByIt() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        place(trader, limit("BUY", "GTC", "90", "1")).andExpect(status().isOk());

        mark("110");
        // 20x: a position margin of 5.5 at 110, an order margin of 4.5, a profit of 10 that cannot leave.
        as(trader, get(FUTURES + "/account"), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalPositionInitialMargin").value(numeric("5.5")))
                .andExpect(jsonPath("$.totalOpenOrderInitialMargin").value(numeric("4.5")))
                .andExpect(jsonPath("$.totalInitialMargin").value(numeric("10")))
                .andExpect(jsonPath("$.totalMaintMargin").value(numeric("0.44")))
                .andExpect(jsonPath("$.totalCrossUnPnl").value(numeric("10")))
                .andExpect(jsonPath("$.availableBalance").value(numeric("5000")))
                .andExpect(jsonPath("$.maxWithdrawAmount").value(numeric("4990")))
                .andExpect(jsonPath("$.assets[0].asset").value("USDT"))
                .andExpect(jsonPath("$.positions[0].symbol").value(symbol))
                .andExpect(jsonPath("$.positions[0].initialMargin").value(numeric("10")));
        as(trader, get(FUTURES + "/positionRisk"), null)
                .andExpect(jsonPath("$[0].liquidationPrice").value(numeric("0")))
                .andExpect(jsonPath("$[0].bidNotional").value(numeric("90")))
                .andExpect(jsonPath("$[0].openOrderInitialMargin").value(numeric("4.5")));
        as(trader, get(FUTURES + "/balance"), null)
                .andExpect(jsonPath("$[0].balance").value(numeric("5000")))
                .andExpect(jsonPath("$[0].maxWithdrawAmount").value(numeric("4990")));

        as(trader, post("/api/v1/paper/transfers"), """
                        {"asset": "USDT", "from": "FUTURES", "amount": "4990.01"}""")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PAPER_INSUFFICIENT_BALANCE"));
        as(trader, post("/api/v1/paper/transfers"), """
                        {"asset": "USDT", "from": "FUTURES", "amount": "4990"}""").andExpect(status().isCreated());
        assertThat(wallet(trader)).isEqualByComparingTo("10");
    }

    @Test
    void TR18_withoutAPosition_theAccountIsItsWallet() throws Exception {
        UUID trader = trader(true);

        as(trader, get(FUTURES + "/positionRisk"), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        as(trader, get(FUTURES + "/account"), null)
                .andExpect(jsonPath("$.totalWalletBalance").value(numeric("5000")))
                .andExpect(jsonPath("$.availableBalance").value(numeric("5000")))
                .andExpect(jsonPath("$.marginRatio").value(numeric("0")))
                .andExpect(jsonPath("$.positions.length()").value(0));
    }

    // ------------------------------------------------------------------------------------------
    // Margin of an isolated position, and closes
    // ------------------------------------------------------------------------------------------

    /** Plan 4.9: example 1 with 200 added, its liquidation price moves from 54,216.87 to 52,208.84. */
    @Test
    void TR17_marginAdded_toAnIsolatedPosition_movesItsLiquidationPriceAway_andCanBeTakenOutAgain() throws Exception {
        UUID trader = trader(true);
        isolated(trader, 10);
        mark("60000");
        depth(List.of(level("60000", "5")), List.of(level("59999.9", "5")));
        place(trader, market("BUY", "0.1")).andExpect(status().isOk());

        positionMargin(trader, "200", 1)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.type").value(1))
                .andExpect(jsonPath("$.isolatedWallet").value(numeric("800")));
        as(trader, get(FUTURES + "/positionRisk"), null)
                .andExpect(jsonPath("$[0].liquidationPrice").value(numeric("52208.9")));
        as(trader, get(FUTURES + "/account"), null)
                .andExpect(jsonPath("$.totalCrossWalletBalance").value(numeric("4200")));

        // At 60,000 and 10x the position needs 600: 200 can come out, not 200.01.
        positionMargin(trader, "200.01", 2)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAPER_POSITION_MARGIN"))
                .andExpect(jsonPath("$.binanceCode").value(-4051));
        positionMargin(trader, "200", 2)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isolatedWallet").value(numeric("600")));
        positionMargin(trader, "5000", 1)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.binanceCode").value(-2019));

        as(trader, get(FUTURES + "/positionMargin/history").param("symbol", symbol), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].type").value(2))
                .andExpect(jsonPath("$[0].amount").value(numeric("200")))
                .andExpect(jsonPath("$[0].deltaType").value("USER_ADJUST"))
                .andExpect(jsonPath("$[1].type").value(1));
        as(
                        trader,
                        get(FUTURES + "/positionMargin/history")
                                .param("symbol", symbol)
                                .param("type", "1"),
                        null)
                .andExpect(jsonPath("$.length()").value(1));
        as(
                        trader,
                        get(FUTURES + "/positionMargin/history")
                                .param("symbol", symbol)
                                .param("type", "3"),
                        null)
                .andExpect(status().isBadRequest());
        assertThat(wallet(trader)).isEqualByComparingTo("5000");
    }

    @Test
    void TR17_aCrossPosition_orNoPosition_hasNoMarginToChange() throws Exception {
        UUID trader = trader(true);

        positionMargin(trader, "10", 1)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.binanceCode").value(-4054));
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        positionMargin(trader, "10", 1)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.binanceCode").value(-4049));
        positionMargin(trader, "-1", 1).andExpect(status().isBadRequest());
    }

    @Test
    void TR17_aShareOfThePosition_isClosedByAReduceOnlyMarket_roundedDownToTheStep() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());

        close(trader, """
                        {"symbol": "%s", "type": "MARKET", "percent": 33.33}""".formatted(symbol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].reduceOnly").value(true))
                .andExpect(jsonPath("$[0].side").value("SELL"))
                .andExpect(jsonPath("$[0].executedQty").value(numeric("0.333")));
        assertThat((BigDecimal) position(trader).get("quantity")).isEqualByComparingTo("0.667");

        close(trader, """
                        {"symbol": "%s", "type": "LIMIT", "price": "120"}""".formatted(symbol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("NEW"))
                .andExpect(jsonPath("$[0].origQty").value(numeric("0.667")));
        close(trader, """
                        {"symbol": "%s", "type": "LIMIT"}""".formatted(symbol))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.price").value("MSG01"));
        close(trader, """
                        {"symbol": "%s", "type": "MARKET", "percent": 0.01}""".formatted(symbol)).andExpect(status().isBadRequest());
    }

    @Test
    void TR17_closeAll_closesEveryPosition_andWithNoneThereIsNothingToClose() throws Exception {
        UUID trader = trader(true);
        close(trader, """
                        {"type": "MARKET"}""")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        close(trader, """
                        {"symbol": "%s", "type": "MARKET"}""".formatted(symbol))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.binanceCode").value(-2022));
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("SELL", "2")).andExpect(status().isOk());

        close(trader, """
                        {"type": "MARKET"}""")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].side").value("BUY"))
                .andExpect(jsonPath("$[0].status").value("FILLED"));

        assertThat(openPositions(trader)).isZero();
        close(trader, """
                        {"type": "LIMIT", "price": "100"}""")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.symbol").value("MSG01"));
    }

    // ------------------------------------------------------------------------------------------
    // Pushes on the Futures queues
    // ------------------------------------------------------------------------------------------

    @Test
    void TR41_anExecution_pushesTheOrderWithItsFills_andTheAccount_onTheFuturesQueuesOnly() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "0.5"), level("101", "2")), List.of(level("99.9", "5")));
        clearInvocations(broker);

        String id = id(place(trader, market("BUY", "1")).andExpect(status().isOk()));

        FuturesOrderUpdateResponse update = (FuturesOrderUpdateResponse) single(trader, "/queue/futures.orders");
        assertThat(update.order().orderId()).hasToString(id);
        assertThat(update.order().status()).isEqualTo(OrderStatus.FILLED);
        assertThat(update.trades()).hasSize(2);
        assertThat(update.trades())
                .allSatisfy(trade -> assertThat(trade.orderId()).hasToString(id));
        FuturesAccountResponse account = (FuturesAccountResponse) single(trader, "/queue/futures.account");
        assertThat(account.positions()).singleElement().satisfies(position -> assertThat(position.positionAmt())
                .isEqualByComparingTo("1"));
        verify(broker, never()).convertAndSendToUser(eq(trader.toString()), eq("/queue/orders"), any(Object.class));
        verify(broker, never()).convertAndSendToUser(eq(trader.toString()), eq("/queue/fills"), any(Object.class));
    }

    @Test
    void TR41_aRefusedOrder_pushesNothing_andAMarginChangeOrATransfer_pushesTheAccount() throws Exception {
        UUID trader = trader(true);
        leverage(trader, 1);
        clearInvocations(broker);

        place(trader, limit("BUY", "GTC", "99", "60")).andExpect(status().isBadRequest());

        verify(broker, never())
                .convertAndSendToUser(eq(trader.toString()), eq("/queue/futures.orders"), any(Object.class));
        verify(broker, never())
                .convertAndSendToUser(eq(trader.toString()), eq("/queue/futures.account"), any(Object.class));

        as(trader, post("/api/v1/paper/transfers"), """
                        {"asset": "USDT", "from": "FUTURES", "amount": "1000"}""").andExpect(status().isCreated());
        FuturesAccountResponse account = (FuturesAccountResponse) single(trader, "/queue/futures.account");
        assertThat(account.totalWalletBalance()).isEqualByComparingTo("4000");

        isolated(trader, 10);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        clearInvocations(broker);
        positionMargin(trader, "5", 1).andExpect(status().isOk());
        account = (FuturesAccountResponse) single(trader, "/queue/futures.account");
        assertThat(account.positions().getFirst().isolatedWallet()).isEqualByComparingTo("15");
        verify(broker, never())
                .convertAndSendToUser(eq(trader.toString()), eq("/queue/futures.orders"), any(Object.class));
    }

    /** The one body pushed to the Trader on the queue since the last clear. */
    private Object single(UUID trader, String queue) {
        ArgumentCaptor<Object> body = ArgumentCaptor.forClass(Object.class);
        verify(broker).convertAndSendToUser(eq(trader.toString()), eq(queue), body.capture());
        return body.getValue();
    }

    // ------------------------------------------------------------------------------------------
    // A stale mark price (MARK_STALE)
    // ------------------------------------------------------------------------------------------

    /** 8.2.1 rules 1 and 2: on a stale pair, what opens risk at once waits, a waiting LIMIT and every close go on. */
    @Test
    void TR22a_onAStalePair_marketAndMarketableOpeningsWait_andClosesGoOn() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());

        staleMark("100");

        place(trader, market("BUY", "1"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("MARKET_PRICE_UNAVAILABLE"));
        place(trader, limit("BUY", "GTC", "100", "1")).andExpect(status().isServiceUnavailable());
        place(trader, limit("BUY", "GTC", "95", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NEW"));
        leverage(trader, 10, status().isServiceUnavailable());
        // Closing never waits for the mark: valued at the book it takes.
        place(trader, market("SELL", "0.5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FILLED"));
        close(trader, """
                        {"symbol": "%s", "type": "MARKET"}""".formatted(symbol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("FILLED"));
        assertThat(openPositions(trader)).isZero();
    }

    /** TR-42 (plan 9.5): while the engine catches up on a pair's marks, the pair is stale whatever its latest mark. */
    @Test
    void TR42_aPairCatchingUpOnItsMarks_isStale_untilTheEngineIsLiveAgain() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));

        matching.markCatchingUp(pair, true);
        try {
            place(trader, market("BUY", "1"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("MARKET_PRICE_UNAVAILABLE"));
        } finally {
            matching.markCatchingUp(pair, false);
        }
        place(trader, market("BUY", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FILLED"));
    }

    /** TR-42: the mark watermark only moves forward, and the last price watermark of the pair is kept apart. */
    @Test
    void TR42_theMarkWatermark_movesForwardOnly_besideTheLastPriceOne() {
        Instant minute = Instant.parse("2026-10-29T08:00:00Z");
        assertThat(matching.markWatermark(pair)).isEmpty();

        matching.advanceMarkWatermark(pair, minute.plusSeconds(60));
        matching.advanceMarkWatermark(pair, minute);
        assertThat(matching.markWatermark(pair)).contains(minute.plusSeconds(60));
        assertThat(matching.watermark(MarketType.FUTURES, pair)).isEmpty();

        matching.advanceWatermark(MarketType.FUTURES, pair, minute);
        matching.advanceMarkWatermark(pair, minute.plusSeconds(120));
        assertThat(matching.watermark(MarketType.FUTURES, pair)).contains(minute);
        assertThat(matching.markWatermark(pair)).contains(minute.plusSeconds(120));
    }

    /** 8.2.1 rule 3: while a pair of a cross position is stale, nothing opens risk elsewhere and nothing leaves. */
    @Test
    void TR22a_aStaleCrossPosition_holdsTransfersOut_andOpeningsOnOtherPairs() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        String other = "FO" + Long.toString(System.nanoTime() % 1_000_000_000L) + "USDT";
        UUID otherPair = new MarketTestData(sql, Instant.now()).pair(other, true, true, "TRADING", "TRADING", 1);
        try {
            sql.sql("""
                            update crypto_pair set futures_tick_size = 0.1, futures_step_size = 0.001,
                                   futures_min_notional = 5
                             where pair_id = ?""").param(otherPair).update();
            sql.sql("""
                            insert into leverage_bracket (pair_id, bracket_no, notional_floor, notional_cap, max_leverage,
                                                          maintenance_margin_rate, maintenance_amount, updated_at)
                            values (?, 1, 0, 3000000, 125, 0.004, 0, now())""").param(otherPair).update();
            prices.record(
                    MarketType.FUTURES,
                    new MarkPriceMessage(
                            other,
                            new BigDecimal("50"),
                            new BigDecimal("50"),
                            BigDecimal.ZERO,
                            Instant.now().plus(Duration.ofHours(1)),
                            Instant.now().plusMillis(TICKS.incrementAndGet())));
            prices.flush();

            staleMark("100");

            as(trader, post(FUTURES + "/order"), """
                            {"symbol": "%s", "side": "BUY", "type": "LIMIT", "price": "40", "quantity": "1"}""".formatted(other)).andExpect(status().isServiceUnavailable());
            as(trader, post("/api/v1/paper/transfers"), """
                            {"asset": "USDT", "from": "FUTURES", "amount": "10"}""").andExpect(status().isServiceUnavailable());
            as(trader, post("/api/v1/paper/transfers"), """
                            {"asset": "USDT", "from": "SPOT", "amount": "10"}""").andExpect(status().isCreated());
        } finally {
            sql.sql("delete from leverage_bracket where pair_id = ?")
                    .param(otherPair)
                    .update();
            sql.sql("delete from trade_order where pair_id = ?")
                    .param(otherPair)
                    .update();
            new MarketTestData(sql, Instant.now()).remove(otherPair);
        }
    }

    @Test
    void TR22a_theMarginOfAPositionOnAStalePair_doesNotChange() throws Exception {
        UUID trader = trader(true);
        isolated(trader, 10);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());

        staleMark("100");

        positionMargin(trader, "5", 1).andExpect(status().isServiceUnavailable());
        positionMargin(trader, "1", 2).andExpect(status().isServiceUnavailable());
    }

    /**
     * 8.2.1 rule 4: an isolated order filled while a cross position's pair is stale counts that position at its loss
     * less 1 % of its notional. Here the plain free cash (2,900) would fund the 2,890, the conservative one (2,880) not.
     */
    @Test
    void TR22a_anIsolatedFill_whileACrossPairIsStale_countsItConservatively() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "100")), List.of(level("99.9", "100")));
        place(trader, market("BUY", "40")).andExpect(status().isOk());
        String other = "FO" + Long.toString(System.nanoTime() % 1_000_000_000L) + "USDT";
        UUID otherPair = new MarketTestData(sql, Instant.now()).pair(other, true, true, "TRADING", "TRADING", 1);
        try {
            sql.sql("""
                            update crypto_pair set futures_tick_size = 0.1, futures_step_size = 0.001,
                                   futures_min_notional = 5
                             where pair_id = ?""").param(otherPair).update();
            sql.sql("""
                            insert into leverage_bracket (pair_id, bracket_no, notional_floor, notional_cap, max_leverage,
                                                          maintenance_margin_rate, maintenance_amount, updated_at)
                            values (?, 1, 0, 3000000, 125, 0.004, 0, now())""").param(otherPair).update();
            prices.record(
                    MarketType.FUTURES,
                    new MarkPriceMessage(
                            other,
                            new BigDecimal("50"),
                            new BigDecimal("50"),
                            BigDecimal.ZERO,
                            Instant.now().plus(Duration.ofHours(1)),
                            Instant.now().plusMillis(TICKS.incrementAndGet())));
            prices.flush();
            as(trader, post(FUTURES + "/leverage"), """
                            {"symbol": "%s", "leverage": 10}""".formatted(other)).andExpect(status().isOk());
            as(trader, post(FUTURES + "/marginType"), """
                            {"symbol": "%s", "marginType": "ISOLATED"}""".formatted(other)).andExpect(status().isOk());
            String id = id(as(trader, post(FUTURES + "/order"), """
                            {"symbol": "%s", "side": "BUY", "type": "LIMIT", "price": "50", "quantity": "578"}""".formatted(other))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("NEW")));

            // 40 long at 100, now 50 and stale: a loss of 2,000; the haircut 1 % of 2,000.
            staleMark("50");
            matching.fill(
                    new RestingOrder(
                            UUID.fromString(id),
                            trader,
                            MarketType.FUTURES,
                            otherPair,
                            OrderSide.BUY,
                            new BigDecimal("50"),
                            Instant.now().minusSeconds(1)),
                    Instant.now(),
                    FillSource.LIVE);

            assertThat(statusOf(id)).isEqualTo("EXPIRED");
            assertThat(sql.sql("select status_reason from trade_order where order_id = ?")
                            .param(UUID.fromString(id))
                            .query(String.class)
                            .single())
                    .isEqualTo("MARGIN_INSUFFICIENT");
        } finally {
            sql.sql("delete from futures_symbol_config where pair_id = ?")
                    .param(otherPair)
                    .update();
            sql.sql("delete from leverage_bracket where pair_id = ?")
                    .param(otherPair)
                    .update();
            sql.sql("delete from trade_order where pair_id = ?")
                    .param(otherPair)
                    .update();
            new MarketTestData(sql, Instant.now()).remove(otherPair);
        }
    }

    // ------------------------------------------------------------------------------------------
    // Conditional (algo) orders
    // ------------------------------------------------------------------------------------------

    @Test
    void TR20_aConditionalOrder_waitsOnTheAlgoEndpoints_andOneThatWouldTriggerAtOnce_isRefused() throws Exception {
        UUID trader = trader(true);

        String id = algoId(algo(trader, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "SELL", "type": "STOP_MARKET",
                         "triggerPrice": "95", "quantity": "1", "workingType": "MARK_PRICE", "clientAlgoId": "sl-1"}""".formatted(symbol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.algoStatus").value("NEW"))
                .andExpect(jsonPath("$.algoType").value("CONDITIONAL"))
                .andExpect(jsonPath("$.workingType").value("MARK_PRICE"))
                .andExpect(jsonPath("$.clientAlgoId").value("sl-1")));

        as(trader, get(FUTURES + "/openAlgoOrders"), null)
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].algoId").value(id));
        as(trader, get(FUTURES + "/openOrders"), null)
                .andExpect(jsonPath("$.length()").value(0));
        as(trader, get(FUTURES + "/algoOrder").param("symbol", symbol).param("clientAlgoId", "sl-1"), null)
                .andExpect(jsonPath("$.algoId").value(id));
        // The mark is at 100: a stop SELL at 105 is already met.
        algo(trader, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "SELL", "type": "STOP_MARKET",
                         "triggerPrice": "105", "quantity": "1", "workingType": "MARK_PRICE"}""".formatted(symbol))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAPER_ORDER_WOULD_TRIGGER"))
                .andExpect(jsonPath("$.binanceCode").value(-2021));
        algo(trader, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "SELL", "type": "STOP_MARKET",
                         "triggerPrice": "95", "quantity": "1", "closePosition": true}""".formatted(symbol))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.quantity").value("MSG15"));
        algo(trader, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "BUY", "type": "STOP",
                         "triggerPrice": "105", "quantity": "1"}""".formatted(symbol))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.price").value("MSG01"));
        algo(trader, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "SELL", "type": "TRAILING_STOP_MARKET",
                         "triggerPrice": "95", "quantity": "1", "callbackRate": "1"}""".formatted(symbol)).andExpect(status().isBadRequest());
        // The last price is not known here: an order on it cannot be judged.
        algo(trader, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "SELL", "type": "STOP_MARKET",
                         "triggerPrice": "95", "quantity": "1"}""".formatted(symbol)).andExpect(status().isServiceUnavailable());

        as(trader, delete(FUTURES + "/algoOrder").param("symbol", symbol).param("algoId", id), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.algoStatus").value("CANCELED"));
        as(trader, delete(FUTURES + "/algoOrder").param("symbol", symbol).param("algoId", id), null)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.binanceCode").value(-2011));
    }

    @Test
    void TR20_aTriggeredStopLoss_closesThePosition_andFinishes() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        String id = algoId(algo(trader, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "SELL", "type": "STOP_MARKET",
                         "triggerPrice": "95", "closePosition": true, "workingType": "MARK_PRICE"}""".formatted(symbol)).andExpect(status().isOk()));

        depth(List.of(level("94.6", "5")), List.of(level("94.5", "5")));
        trigger(trader, id, OrderSide.SELL, TriggerCondition.AT_OR_BELOW, "95");

        assertThat(openPositions(trader)).isZero();
        String placed = JsonPath.read(
                as(trader, get(FUTURES + "/algoOrder").param("symbol", symbol).param("algoId", id), null)
                        .andExpect(jsonPath("$.algoStatus").value("FINISHED"))
                        .andExpect(jsonPath("$.actualPrice").value(numeric("94.5")))
                        .andReturn()
                        .getResponse()
                        .getContentAsString(),
                "$.actualOrderId");
        as(trader, get(FUTURES + "/order").param("symbol", symbol).param("orderId", placed), null)
                .andExpect(jsonPath("$.status").value("FILLED"))
                .andExpect(jsonPath("$.reduceOnly").value(true));
        as(trader, get(FUTURES + "/allAlgoOrders").param("symbol", symbol), null)
                .andExpect(jsonPath("$[0].actualOrderId").value(placed));
    }

    @Test
    void TR20_aStopLimit_placesItsLimitOrder_whichWaits_andTheAlgoOrderIsTriggered() throws Exception {
        UUID trader = trader(true);
        String id = algoId(algo(trader, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "BUY", "type": "STOP",
                         "triggerPrice": "105", "price": "106", "quantity": "1", "workingType": "MARK_PRICE"}""".formatted(symbol)).andExpect(status().isOk()));

        depth(List.of(level("107", "5")), List.of(level("106.9", "5")));
        trigger(trader, id, OrderSide.BUY, TriggerCondition.AT_OR_ABOVE, "105");

        as(trader, get(FUTURES + "/algoOrder").param("symbol", symbol).param("algoId", id), null)
                .andExpect(jsonPath("$.algoStatus").value("TRIGGERED"));
        as(trader, get(FUTURES + "/openOrders").param("symbol", symbol), null)
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].price").value(numeric("106")));
    }

    @Test
    void TR20_marginIsCheckedWhenItTriggers_notWhenItIsPlaced() throws Exception {
        UUID trader = trader(true);
        leverage(trader, 1);
        String id = algoId(algo(trader, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "BUY", "type": "STOP_MARKET",
                         "triggerPrice": "105", "quantity": "60", "workingType": "MARK_PRICE"}""".formatted(symbol)).andExpect(status().isOk()));

        depth(List.of(level("105", "100")), List.of(level("104.9", "100")));
        trigger(trader, id, OrderSide.BUY, TriggerCondition.AT_OR_ABOVE, "105");

        as(trader, get(FUTURES + "/algoOrder").param("symbol", symbol).param("algoId", id), null)
                .andExpect(jsonPath("$.algoStatus").value("REJECTED"))
                .andExpect(jsonPath("$.statusReason").value("MARGIN_INSUFFICIENT"));
        assertThat(openPositions(trader)).isZero();
    }

    @Test
    void TR20_closingConditionalOrders_endWithThePosition_andOnesWithNothingToClose_expire() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        String takeProfit = algoId(algo(trader, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "SELL", "type": "TAKE_PROFIT_MARKET",
                         "triggerPrice": "110", "closePosition": true, "workingType": "MARK_PRICE"}""".formatted(symbol)).andExpect(status().isOk()));
        String reduce = algoId(algo(trader, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "SELL", "type": "STOP_MARKET",
                         "triggerPrice": "90", "quantity": "1", "reduceOnly": true, "workingType": "MARK_PRICE"}""".formatted(symbol)).andExpect(status().isOk()));

        place(trader, market("SELL", "1")).andExpect(status().isOk());

        assertThat(statusOf(takeProfit)).isEqualTo("EXPIRED");
        assertThat(statusOf(reduce)).isEqualTo("EXPIRED");

        String orphan = algoId(algo(trader, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "SELL", "type": "STOP_MARKET",
                         "triggerPrice": "95", "closePosition": true, "workingType": "MARK_PRICE"}""".formatted(symbol)).andExpect(status().isOk()));
        trigger(trader, orphan, OrderSide.SELL, TriggerCondition.AT_OR_BELOW, "95");
        as(trader, get(FUTURES + "/algoOrder").param("symbol", symbol).param("algoId", orphan), null)
                .andExpect(jsonPath("$.algoStatus").value("EXPIRED"))
                .andExpect(jsonPath("$.statusReason").value("NOTHING_TO_CLOSE"));
        as(trader, delete(FUTURES + "/algoOpenOrders").param("symbol", symbol), null)
                .andExpect(jsonPath("$.length()").value(0));
    }

    /** With priceProtect, no last price to compare the mark with means it does not trigger and keeps waiting. */
    @Test
    void TR20_aProtectedOrder_withoutALastPriceToCompare_keepsWaiting() throws Exception {
        UUID trader = trader(true);
        String id = algoId(algo(trader, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "BUY", "type": "STOP_MARKET",
                         "triggerPrice": "105", "quantity": "1", "workingType": "MARK_PRICE", "priceProtect": true}""".formatted(symbol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.priceProtect").value(true)));

        trigger(trader, id, OrderSide.BUY, TriggerCondition.AT_OR_ABOVE, "105");

        assertThat(statusOf(id)).isEqualTo("NEW");
    }

    /** Plan 5.6: an opening order's TP/SL is placed once it executed; one closing the position cancels the other. */
    @Test
    void TR20_aTakeProfitAndStopLoss_comeWithAnOpeningOrder_andOneCancelsTheOther() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));

        place(trader, """
                        {"symbol": "%s", "side": "BUY", "type": "MARKET", "quantity": "1", "takeProfitPrice": "110",
                         "stopLossPrice": "90", "tpSlWorkingType": "MARK_PRICE"}""".formatted(symbol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FILLED"));

        String body = as(trader, get(FUTURES + "/openAlgoOrders"), null)
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].closePosition").value(true))
                .andExpect(jsonPath("$[0].side").value("SELL"))
                .andReturn()
                .getResponse()
                .getContentAsString();
        List<String> types = JsonPath.read(body, "$[*].orderType");
        List<String> ids = JsonPath.read(body, "$[*].algoId");
        String stopLoss = ids.get(types.indexOf("STOP_MARKET"));
        String takeProfit = ids.get(types.indexOf("TAKE_PROFIT_MARKET"));

        depth(List.of(level("90.1", "5")), List.of(level("90", "5")));
        trigger(trader, stopLoss, OrderSide.SELL, TriggerCondition.AT_OR_BELOW, "90");

        assertThat(openPositions(trader)).isZero();
        assertThat(statusOf(takeProfit)).isEqualTo("CANCELED");
        as(trader, get(FUTURES + "/openAlgoOrders"), null)
                .andExpect(jsonPath("$.length()").value(0));
    }

    /**
     * DEF-01: a position closed by hand takes its TP/SL with it whatever the shape, on every closing path. Each leg
     * ends once (the first expires, its sibling is cancelled by the group), no order is left open, and nothing fails.
     */
    @ParameterizedTest(name = "{0} with {1}")
    @CsvSource({
        "CLOSE_ENDPOINT, TP",
        "CLOSE_ENDPOINT, SL",
        "CLOSE_ENDPOINT, TP_SL",
        "OPPOSITE_MARKET, TP",
        "OPPOSITE_MARKET, SL",
        "OPPOSITE_MARKET, TP_SL"
    })
    void TR20_closingAPositionByHand_endsItsTpSl_onEveryPath(String path, String legs) throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        String takeProfit = legs.contains("TP") ? ", \"takeProfitPrice\": \"110\"" : "";
        String stopLoss = legs.contains("SL") ? ", \"stopLossPrice\": \"90\"" : "";
        place(trader, """
                        {"symbol": "%s", "side": "BUY", "type": "MARKET", "quantity": "1"%s%s,
                         "tpSlWorkingType": "MARK_PRICE"}""".formatted(symbol, takeProfit, stopLoss)).andExpect(status().isOk());
        String body = as(trader, get(FUTURES + "/openAlgoOrders"), null)
                .andExpect(jsonPath("$.length()").value(legs.equals("TP_SL") ? 2 : 1))
                .andReturn()
                .getResponse()
                .getContentAsString();
        List<String> ids = JsonPath.read(body, "$[*].algoId");

        if (path.equals("CLOSE_ENDPOINT")) {
            close(trader, """
                            {"symbol": "%s", "type": "MARKET"}""".formatted(symbol))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[0].status").value("FILLED"));
        } else {
            place(trader, market("SELL", "1")).andExpect(status().isOk());
        }

        assertThat(openPositions(trader)).isZero();
        List<String> ended = ids.stream().map(this::statusOf).toList();
        assertThat(ended).allMatch(status -> status.equals("EXPIRED") || status.equals("CANCELED"));
        assertThat(ended).contains("EXPIRED");
        as(trader, get(FUTURES + "/openAlgoOrders"), null)
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void TR20_theTpSlOfAWaitingOrder_waitsWithIt_goesWithItsCancel_andIsCheckedForItsSide() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));

        place(trader, """
                        {"symbol": "%s", "side": "BUY", "type": "LIMIT", "price": "95", "quantity": "1",
                         "takeProfitPrice": "94"}""".formatted(symbol))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.takeProfitPrice").value("MSG15"));
        place(trader, """
                        {"symbol": "%s", "side": "SELL", "type": "MARKET", "quantity": "1", "reduceOnly": true,
                         "stopLossPrice": "110"}""".formatted(symbol))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.reduceOnly").value("MSG15"));
        String id = id(place(trader, """
                        {"symbol": "%s", "side": "BUY", "type": "LIMIT", "price": "95", "quantity": "1",
                         "takeProfitPrice": "105", "stopLossPrice": "90"}""".formatted(symbol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NEW")));

        as(trader, get(FUTURES + "/openAlgoOrders"), null)
                .andExpect(jsonPath("$.length()").value(0));
        as(trader, delete(FUTURES + "/order").param("symbol", symbol).param("orderId", id), null)
                .andExpect(status().isOk());

        assertThat(sql.sql("""
                                select count(*) from trade_order
                                 where user_id = ? and order_type in ('TAKE_PROFIT_MARKET', 'STOP_MARKET')
                                   and order_status = 'CANCELED'""").param(trader).query(Long.class).single()).isEqualTo(2);
    }

    /** A stop loss already met when its waiting order fills is not placed: it would trigger at once. */
    @Test
    void TR20_aStopLossAlreadyMetWhenItsOrderFills_isRejected() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        String id = id(place(trader, """
                        {"symbol": "%s", "side": "BUY", "type": "LIMIT", "price": "95", "quantity": "1",
                         "stopLossPrice": "94", "tpSlWorkingType": "MARK_PRICE"}""".formatted(symbol)).andExpect(status().isOk()));
        mark("93");

        matching.fill(
                new RestingOrder(
                        UUID.fromString(id),
                        trader,
                        MarketType.FUTURES,
                        pair,
                        OrderSide.BUY,
                        new BigDecimal("95"),
                        Instant.now().minusSeconds(1)),
                Instant.now(),
                FillSource.LIVE);

        assertThat(sql.sql("""
                                select order_status || ':' || status_reason from trade_order
                                 where user_id = ? and order_type = 'STOP_MARKET'""").param(trader).query(String.class).single()).isEqualTo("REJECTED:WOULD_TRIGGER");
    }

    /** TR-21: a trailing stop takes a callback of 0.1 to 20 % and an optional activation not yet reached. */
    @Test
    void TR21_aTrailingStop_isPlacedWithItsCallback_andTriggeredItClosesThePosition() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());

        String id = algoId(algo(trader, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "SELL", "type": "TRAILING_STOP_MARKET",
                         "quantity": "1", "callbackRate": "1", "activatePrice": "105", "reduceOnly": true,
                         "workingType": "MARK_PRICE"}""".formatted(symbol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.algoStatus").value("NEW"))
                .andExpect(jsonPath("$.activatePrice").value(numeric("105")))
                .andExpect(jsonPath("$.priceRate").value(numeric("1")))
                .andExpect(jsonPath("$.triggerPrice").doesNotExist()));
        algo(trader, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "SELL", "type": "TRAILING_STOP_MARKET",
                         "quantity": "1", "callbackRate": "1", "activatePrice": "95", "workingType": "MARK_PRICE"}""".formatted(symbol))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.binanceCode").value(-2021));
        algo(trader, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "SELL", "type": "TRAILING_STOP_MARKET",
                         "quantity": "1", "callbackRate": "25"}""".formatted(symbol))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.callbackRate").value("MSG15"));
        algo(trader, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "SELL", "type": "TRAILING_STOP_MARKET",
                         "quantity": "1"}""".formatted(symbol))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.callbackRate").value("MSG01"));

        // The engine found the pull-back: 1 % below a peak of 110.
        depth(List.of(level("109", "5")), List.of(level("108.9", "5")));
        trigger(trader, id, OrderSide.SELL, TriggerCondition.AT_OR_ABOVE, "108.9");

        assertThat(openPositions(trader)).isZero();
        as(trader, get(FUTURES + "/algoOrder").param("symbol", symbol).param("algoId", id), null)
                .andExpect(jsonPath("$.algoStatus").value("FINISHED"));
    }

    @Test
    void TR20_anAlgoKeySentAgain_returnsTheOrderPlaced_andAKeyReusedForAnotherOrder_isAConflict() throws Exception {
        UUID trader = trader(true);
        String stop = """
                {"algoType": "CONDITIONAL", "symbol": "%s", "side": "SELL", "type": "STOP_MARKET",
                 "triggerPrice": "95", "quantity": "1", "workingType": "MARK_PRICE", "clientAlgoId": "sl-1"}""".formatted(symbol);
        String trailing = """
                {"algoType": "CONDITIONAL", "symbol": "%s", "side": "SELL", "type": "TRAILING_STOP_MARKET",
                 "quantity": "1", "callbackRate": "1", "activatePrice": "105", "workingType": "MARK_PRICE",
                 "clientAlgoId": "tr-1"}""".formatted(symbol);
        place(trader, """
                        {"symbol": "%s", "side": "BUY", "type": "LIMIT", "price": "90", "quantity": "1",
                         "newClientOrderId": "web-1"}""".formatted(symbol)).andExpect(status().isOk());

        String stopId = algoId(algo(trader, stop).andExpect(status().isOk()));
        algo(trader, stop)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.algoId").value(stopId));
        algo(trader, stop.replace("\"95\"", "\"94\"")).andExpect(status().isConflict());
        algo(trader, stop.replace("\"1\"", "\"2\"")).andExpect(status().isConflict());
        String trailingId = algoId(algo(trader, trailing).andExpect(status().isOk()));
        algo(trader, trailing)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.algoId").value(trailingId));
        algo(trader, trailing.replace("\"callbackRate\": \"1\"", "\"callbackRate\": \"2\""))
                .andExpect(status().isConflict());
        // A key of an ordinary order names no conditional order.
        algo(trader, stop.replace("sl-1", "web-1")).andExpect(status().isConflict());

        as(trader, get(FUTURES + "/openAlgoOrders").param("symbol", symbol), null)
                .andExpect(jsonPath("$.length()").value(2));
        as(trader, get(FUTURES + "/algoOrder").param("symbol", symbol), null).andExpect(status().isBadRequest());
        as(trader, get(FUTURES + "/algoOrder").param("symbol", symbol).param("clientAlgoId", "web-1"), null)
                .andExpect(status().isNotFound());
        as(trader, get(FUTURES + "/allAlgoOrders").param("symbol", symbol).param("limit", "1"), null)
                .andExpect(jsonPath("$.length()").value(1));
        as(trader, get(FUTURES + "/allAlgoOrders").param("symbol", symbol).param("limit", "0"), null)
                .andExpect(status().isBadRequest());
        as(trader, get(FUTURES + "/allAlgoOrders").param("symbol", symbol).param("limit", "1001"), null)
                .andExpect(status().isBadRequest());
    }

    private ResultActions algo(UUID trader, String body) throws Exception {
        return as(trader, post(FUTURES + "/algoOrder"), body);
    }

    private static String algoId(ResultActions placed) throws Exception {
        return JsonPath.read(placed.andReturn().getResponse().getContentAsString(), "$.algoId");
    }

    /** The engine triggers the conditional order at its trigger price, as a mark or a trade reaching it does. */
    private void trigger(UUID trader, String id, OrderSide side, TriggerCondition condition, String price) {
        matching.trigger(
                new TriggerOrder(
                        UUID.fromString(id),
                        trader,
                        MarketType.FUTURES,
                        pair,
                        side,
                        condition,
                        new BigDecimal(price),
                        null,
                        null,
                        Instant.now().minusSeconds(1)),
                Instant.now(),
                new BigDecimal(price),
                FillSource.LIVE,
                null);
    }

    // ------------------------------------------------------------------------------------------
    // Liquidation of isolated positions
    // ------------------------------------------------------------------------------------------

    /**
     * Plan 4.12, example 1: Long 0.1 at 60,000, 10x, a wallet of 600, liquidated at 54,216.9: a loss of 578.31 and a
     * clearance fee of what is left, 21.69 (less than 1.25 % of the notional): the Trader loses the 600, no more.
     */
    @Test
    void TR22_anIsolatedLong_isLiquidatedAtItsPrice_andLosesExactlyItsWallet() throws Exception {
        UUID trader = trader(true);
        isolated(trader, 10);
        mark("60000");
        depth(List.of(level("60000", "5")), List.of(level("59999.9", "5")));
        place(trader, market("BUY", "0.1")).andExpect(status().isOk());
        String waiting = id(place(trader, limit("BUY", "GTC", "55000", "0.1")).andExpect(status().isOk()));
        UUID positionId = (UUID) position(trader).get("position_id");

        mark("56000");
        assertThat(liquidate(trader, positionId, "56000")).isFalse();
        assertThat(liquidate(trader, positionId, "54216.9")).isTrue();

        Map<String, Object> closed = sql.sql("select * from futures_position where position_id = ?")
                .param(positionId)
                .query()
                .singleRow();
        assertThat(closed.get("close_reason")).isEqualTo("LIQUIDATION");
        assertThat((BigDecimal) closed.get("realized_pnl_amount")).isEqualByComparingTo("-578.31");
        assertThat((BigDecimal) closed.get("liquidation_fee_amount")).isEqualByComparingTo("21.69");
        assertThat(wallet(trader)).isEqualByComparingTo("4400");
        assertThat(ledgerSum(trader)).isEqualByComparingTo(wallet(trader));
        assertThat(sql.sql("""
                                select count(*) from wallet_ledger_entry
                                 where user_id = ? and entry_type = 'INSURANCE_COVER'""").param(trader).query(Long.class).single()).isZero();
        assertThat(statusOf(waiting)).isEqualTo("CANCELED");
        as(trader, get(FUTURES + "/forceOrders"), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].status").value("FILLED"))
                .andExpect(jsonPath("$[0].avgPrice").value(numeric("54216.9")))
                .andExpect(jsonPath("$[0].reduceOnly").value(true));
        String clientId = JsonPath.read(
                as(trader, get(FUTURES + "/forceOrders").param("symbol", symbol), null)
                        .andReturn()
                        .getResponse()
                        .getContentAsString(),
                "$[0].clientOrderId");
        assertThat(clientId).startsWith("autoclose-");
        as(trader, get(FUTURES + "/forceOrders").param("limit", "101"), null).andExpect(status().isBadRequest());
    }

    /** A mark past the bankruptcy price: the loss beyond the wallet is an insurance cover, no fee is left to take. */
    @Test
    void TR22_aMarkPastTheBankruptcyPrice_leavesTheCrossWalletWhole() throws Exception {
        UUID trader = trader(true);
        isolated(trader, 10);
        mark("60000");
        depth(List.of(level("60000", "5")), List.of(level("59999.9", "5")));
        place(trader, market("BUY", "0.1")).andExpect(status().isOk());
        UUID positionId = (UUID) position(trader).get("position_id");

        assertThat(liquidate(trader, positionId, "50000")).isTrue();

        // Lost 1,000 on a wallet of 600: 400 covered.
        assertThat(wallet(trader)).isEqualByComparingTo("4400");
        assertThat(sql.sql("""
                                select amount from wallet_ledger_entry
                                 where user_id = ? and entry_type = 'INSURANCE_COVER'""").param(trader).query(BigDecimal.class).single()).isEqualByComparingTo("400");
        Map<String, Object> adjustment = sql.sql("""
                        select amount, ref_type from futures_margin_adjustment
                         where position_id = ? and adjustment_type = 'LIQUIDATION'""").param(positionId).query().singleRow();
        assertThat((BigDecimal) adjustment.get("amount")).isEqualByComparingTo("-600");
        assertThat(adjustment.get("ref_type")).isEqualTo("LEDGER");
        assertThat(liquidate(trader, positionId, "40000")).isFalse();
    }

    /**
     * TR-23 (plan 4.12, 9.3): a cross long of 0.1 at 60,000 on a cross wallet of 5,000 is due once its margin balance,
     * {@code 5,000 + 0.1 × (mark − 60,000)}, is at most its maintenance, {@code 0.1 × mark × 0.4 %}: at a mark of
     * 10,040.16 or less. A step for no pair only names the pair; the account is then liquidating and its orders are
     * cancelled. The step of the pair closes the position at the mark, and the fee is what the margin balance has left.
     */
    @Test
    void TR23_aCrossLongPastItsMaintenance_isLiquidated_inSteps_andTheAccountIsFreedAfter() throws Exception {
        UUID trader = trader(true);
        mark("60000");
        depth(List.of(level("60000", "5")), List.of(level("59999.9", "5")));
        place(trader, market("BUY", "0.1")).andExpect(status().isOk());
        String waiting = id(place(trader, limit("BUY", "GTC", "50000", "0.01")).andExpect(status().isOk()));
        CrossAccount snapshot = matching.crossAccount(trader).orElseThrow();
        assertThat(snapshot.crossWalletBalance()).isEqualByComparingTo("5000");
        assertThat(snapshot.legs()).singleElement().satisfies(leg -> {
            assertThat(leg.pairId()).isEqualTo(pair);
            assertThat(leg.quantity()).isEqualByComparingTo("0.1");
            assertThat(leg.tiers()).hasSize(3);
        });
        assertThat(matching.crossAccounts()).extracting(CrossAccount::userId).contains(trader);

        mark("10050");
        assertThat(matching.liquidateCross(trader, pair, Instant.now())).isEmpty();
        assertThat(liquidatingSince(trader)).isNull();

        mark("10030");
        assertThat(matching.liquidateCross(trader, null, Instant.now())).contains(pair);
        assertThat(liquidatingSince(trader)).isNotNull();
        assertThat(statusOf(waiting)).isEqualTo("CANCELED");
        assertThat(openPositions(trader)).isOne();
        place(trader, market("BUY", "0.01"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.binanceCode").value(-2023));
        assertThat(matching.liquidatingSince(Instant.now())).contains(trader);

        assertThat(matching.liquidateCross(trader, pair, Instant.now())).isEmpty();

        assertThat(openPositions(trader)).isZero();
        assertThat(liquidatingSince(trader)).isNull();
        assertThat(matching.crossAccount(trader)).isEmpty();
        Map<String, Object> closed = sql.sql("""
                        select close_reason, realized_pnl_amount, liquidation_fee_amount from futures_position
                         where user_id = ?""").param(trader).query().singleRow();
        assertThat(closed.get("close_reason")).isEqualTo("LIQUIDATION");
        assertThat((BigDecimal) closed.get("realized_pnl_amount")).isEqualByComparingTo("-4997");
        // 0.1 × 10,030 × 1.25 % = 12.54 is more than the 3 the margin balance has left.
        assertThat((BigDecimal) closed.get("liquidation_fee_amount")).isEqualByComparingTo("3");
        assertThat(wallet(trader)).isEqualByComparingTo("0");
        assertThat(ledgerSum(trader)).isEqualByComparingTo(wallet(trader));
        as(trader, get(FUTURES + "/forceOrders"), null)
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].avgPrice").value(numeric("10030")));
    }

    /** TR-23: a mark past the bankruptcy price leaves the cross wallet below zero, made good once no cross is left. */
    @Test
    void TR23_aCrossLossBeyondTheWallet_isAnInsuranceCover_onceNoCrossPositionIsLeft() throws Exception {
        UUID trader = trader(true);
        mark("60000");
        depth(List.of(level("60000", "5")), List.of(level("59999.9", "5")));
        place(trader, market("BUY", "0.1")).andExpect(status().isOk());

        mark("9000");
        assertThat(matching.liquidateCross(trader, pair, Instant.now())).isEmpty();

        // Lost 5,100 on a wallet of 5,000: 100 covered, no fee left to take.
        assertThat(wallet(trader)).isEqualByComparingTo("0");
        assertThat(sql.sql("""
                                select amount from wallet_ledger_entry
                                 where user_id = ? and entry_type = 'INSURANCE_COVER'""").param(trader).query(BigDecimal.class).single()).isEqualByComparingTo("100");
        assertThat(sql.sql("""
                                select count(*) from wallet_ledger_entry
                                 where user_id = ? and entry_type = 'LIQUIDATION_FEE'""").param(trader).query(Long.class).single()).isZero();
        assertThat(liquidatingSince(trader)).isNull();
    }

    private Instant liquidatingSince(UUID trader) {
        return sql.sql("select liquidating_since from futures_account_config where user_id = ?")
                .param(trader)
                .query(Instant.class)
                .optional()
                .orElse(null);
    }

    /** The engine liquidates a position the way the matching service does it for a mark that reached its level. */
    private boolean liquidate(UUID trader, UUID positionId, String mark) {
        return matching.liquidate(
                new LiquidationLevel(positionId, trader, pair, PositionDirection.LONG, new BigDecimal("54216.9")),
                new BigDecimal(mark),
                Instant.now());
    }

    // ------------------------------------------------------------------------------------------
    // Funding
    // ------------------------------------------------------------------------------------------

    /** A long pays a positive rate on its size at the settlement, once, however often the run goes. */
    @Test
    void TR24_aCrossLong_paysThePositiveRate_once() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        backdate(trader, Duration.ofHours(2));
        settlement(Duration.ofHours(1), "0.0001", "100");

        assertThat(funding.run()).isEqualTo(1);
        assertThat(funding.run()).isZero();

        // -1 x 1 x 100 x 0.0001
        assertThat(wallet(trader)).isEqualByComparingTo("4999.99");
        assertThat(ledgerSum(trader)).isEqualByComparingTo(wallet(trader));
        assertThat((BigDecimal) position(trader).get("funding_amount")).isEqualByComparingTo("-0.01");
        assertThat(sql.sql("""
                                select ref_type from wallet_ledger_entry
                                 where user_id = ? and entry_type = 'FUNDING_FEE'""").param(trader).query(String.class).single()).isEqualTo("FUNDING");
    }

    /**
     * An isolated short takes funding in its wallet both ways (rule B): received, the wallet grows; paid beyond it, the
     * wallet goes to zero and the rest is an insurance cover, never the cross wallet.
     */
    @Test
    void TR24_anIsolatedShort_takesFundingInItsWallet_andAPaymentBeyondItIsCovered() throws Exception {
        UUID trader = trader(true);
        isolated(trader, 10);
        depth(List.of(level("100.1", "5")), List.of(level("100", "5")));
        place(trader, market("SELL", "2")).andExpect(status().isOk());
        UUID positionId = (UUID) position(trader).get("position_id");
        backdate(trader, Duration.ofHours(3));
        settlement(Duration.ofHours(2), "0.01", "100");
        settlement(Duration.ofHours(1), "-0.2", "100");

        assertThat(funding.run()).isEqualTo(2);

        // +2 into a wallet of 20, then -40 on 22: 18 covered.
        assertThat((BigDecimal) position(trader).get("isolated_wallet_amount")).isEqualByComparingTo("0");
        assertThat(wallet(trader)).isEqualByComparingTo("4980");
        assertThat(ledgerSum(trader)).isEqualByComparingTo(wallet(trader));
        assertThat(sql.sql("""
                                select string_agg(amount::text, ',' order by created_at, adjustment_id)
                                  from futures_margin_adjustment
                                 where position_id = ? and adjustment_type = 'FUNDING'""").param(positionId).query(String.class).single()).isEqualTo("2.00000000,-22.00000000");
    }

    /** A position opened after a settlement owes nothing of it. */
    @Test
    void TR24_aPositionOpenedAfterTheSettlement_owesNothing() throws Exception {
        UUID trader = trader(true);
        settlement(Duration.ofMinutes(30), "0.0001", "100");
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());

        assertThat(funding.run()).isZero();
        assertThat(wallet(trader)).isEqualByComparingTo("5000");
    }

    // ------------------------------------------------------------------------------------------
    // Income and position history
    // ------------------------------------------------------------------------------------------

    @Test
    void TR19_theIncome_namesThePairOfEachChange_inTheExchangesTypes_andTheClosedPositionIsInTheHistory()
            throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        backdate(trader, Duration.ofHours(2));
        settlement(Duration.ofHours(1), "0.0001", "100");
        funding.run();
        depth(List.of(level("110.1", "5")), List.of(level("110", "5")));
        place(trader, market("SELL", "1")).andExpect(status().isOk());

        as(trader, get(FUTURES + "/income"), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3))
                .andExpect(jsonPath("$[0].incomeType").value("TRANSFER"))
                .andExpect(jsonPath("$[0].symbol").value(""))
                .andExpect(jsonPath("$[0].income").value(numeric("5000")))
                .andExpect(jsonPath("$[1].incomeType").value("FUNDING_FEE"))
                .andExpect(jsonPath("$[1].symbol").value(symbol))
                .andExpect(jsonPath("$[1].income").value(numeric("-0.01")))
                .andExpect(jsonPath("$[2].incomeType").value("REALIZED_PNL"))
                .andExpect(jsonPath("$[2].income").value(numeric("10")))
                .andExpect(jsonPath("$[2].asset").value("USDT"));
        as(trader, get(FUTURES + "/income").param("incomeType", "REALIZED_PNL"), null)
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].tradeId").isNotEmpty());
        as(trader, get(FUTURES + "/income").param("symbol", symbol).param("limit", "1"), null)
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].incomeType").value("REALIZED_PNL"));
        as(trader, get(FUTURES + "/income").param("incomeType", "BONUS"), null).andExpect(status().isBadRequest());

        as(trader, get(FUTURES + "/positionHistory"), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].symbol").value(symbol))
                .andExpect(jsonPath("$[0].direction").value("LONG"))
                .andExpect(jsonPath("$[0].closeReason").value("MANUAL"))
                .andExpect(jsonPath("$[0].avgClosePrice").value(numeric("110")))
                .andExpect(jsonPath("$[0].realizedPnl").value(numeric("10")))
                .andExpect(jsonPath("$[0].fundingFee").value(numeric("-0.01")))
                .andExpect(jsonPath("$[0].netProfit").value(numeric("9.99")));
        as(trader, get(FUTURES + "/positionHistory").param("symbol", symbol).param("limit", "0"), null)
                .andExpect(status().isBadRequest());
    }

    /** Moves the Trader's positions and fills back in time, as if opened then. */
    private void backdate(UUID trader, Duration ago) {
        Timestamp then = Timestamp.from(Instant.now().minus(ago));
        sql.sql("update futures_position set opened_at = ? where user_id = ?")
                .params(then, trader)
                .update();
        sql.sql("update order_fill set traded_at = ? where user_id = ?")
                .params(then, trader)
                .update();
    }

    /** A funding settlement of the test pair, stored as the market stores it. */
    private void settlement(Duration ago, String rate, String mark) {
        sql.sql("""
                        insert into funding_rate_history (pair_id, funding_time, funding_rate, mark_price)
                        values (?, ?, ?, ?)""")
                .params(pair, Timestamp.from(Instant.now().minus(ago)), new BigDecimal(rate), new BigDecimal(mark))
                .update();
    }

    /** A mark the exchange produced longer ago than mark-max-age (5 s): the cache holds it, but it is not current. */
    private void staleMark(String mark) {
        redis.delete("px:FUTURES:" + symbol);
        BigDecimal value = new BigDecimal(mark);
        prices.record(
                MarketType.FUTURES,
                new MarkPriceMessage(
                        symbol,
                        value,
                        value,
                        BigDecimal.ZERO,
                        Instant.now().plus(Duration.ofHours(1)),
                        Instant.now().minusSeconds(30)));
        prices.flush();
    }

    // ------------------------------------------------------------------------------------------
    // Review fixes
    // ------------------------------------------------------------------------------------------

    /** A MARKET order with a take profit on a pair with no mark nor last price waits for the mark, it does not fail. */
    @Test
    void TR20_aTakeProfit_onAPairWithoutAnyPrice_waitsForTheMark() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        redis.delete("px:FUTURES:" + symbol);

        place(trader, """
                        {"symbol": "%s", "side": "BUY", "type": "MARKET", "quantity": "1",
                         "takeProfitPrice": "110"}""".formatted(symbol)).andExpect(status().isServiceUnavailable());
        assertThat(orderCount(trader)).isZero();
    }

    /** 8.2.1 rule 2: on a stale pair a closing order skips PERCENT_PRICE, which is judged at the mark. */
    @Test
    void TR22a_aClosingOrder_onAStalePair_skipsPercentPrice() throws Exception {
        sql.sql("update crypto_pair set futures_multiplier_up = 1.05, futures_multiplier_down = 0.95 where pair_id = ?")
                .param(pair)
                .update();
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());

        place(trader, """
                        {"symbol": "%s", "side": "SELL", "type": "LIMIT", "timeInForce": "GTC", "price": "94.9",
                         "quantity": "1", "reduceOnly": true}""".formatted(symbol))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.binanceCode").value(-4024));
        staleMark("100");
        place(trader, """
                        {"symbol": "%s", "side": "SELL", "type": "LIMIT", "timeInForce": "GTC", "price": "94.9",
                         "quantity": "1", "reduceOnly": true}""".formatted(symbol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FILLED"));
        assertThat(openPositions(trader)).isZero();
    }

    /** Plan 4.12 step 2: a liquidation cancels an order with its take profit and stop loss, and their group ends. */
    @Test
    void TR22_aLiquidation_endsTheGroupOfAnOrderWithItsTakeProfitAndStopLoss() throws Exception {
        UUID trader = trader(true);
        isolated(trader, 10);
        mark("60000");
        depth(List.of(level("60000", "5")), List.of(level("59999.9", "5")));
        place(trader, market("BUY", "0.1")).andExpect(status().isOk());
        String waiting = id(place(trader, """
                                {"symbol": "%s", "side": "BUY", "type": "LIMIT", "timeInForce": "GTC", "price": "55000",
                                 "quantity": "0.1", "takeProfitPrice": "60000", "stopLossPrice": "50000"}""".formatted(symbol)).andExpect(status().isOk()));
        UUID list = sql.sql("select list_id from trade_order where order_id = ?")
                .param(UUID.fromString(waiting))
                .query(UUID.class)
                .single();
        UUID positionId = (UUID) position(trader).get("position_id");

        assertThat(liquidate(trader, positionId, "54216.9")).isTrue();

        assertThat(statusOf(waiting)).isEqualTo("CANCELED");
        assertThat(sql.sql("select count(*) from trade_order where list_id = ? and order_status <> 'CANCELED'")
                        .param(list)
                        .query(Long.class)
                        .single())
                .isZero();
        assertThat(sql.sql("select list_status from order_list where list_id = ?")
                        .param(list)
                        .query(String.class)
                        .single())
                .isEqualTo("ALL_DONE");
    }

    /**
     * 4.3 rule 6: an isolated SELL FOK that takes bids above its price needs more margin than its price showed; it is
     * checked whole before the sweep, so it fills all or nothing rather than a part.
     */
    @Test
    void TR15_anIsolatedFok_thatCannotFundItsWholeSweep_fillsNothing() throws Exception {
        UUID trader = trader(true);
        isolated(trader, 10);
        depth(List.of(level("130.1", "5")), List.of(level("130", "300"), level("120", "150")));

        place(trader, limit("SELL", "FOK", "100", "450"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("EXPIRED"))
                .andExpect(jsonPath("$.executedQty").value(numeric("0")));
        assertThat(openPositions(trader)).isZero();
        assertThat(wallet(trader)).isEqualByComparingTo("5000");
        assertThat(sql.sql("select status_reason from trade_order where user_id = ?")
                        .param(trader)
                        .query(String.class)
                        .single())
                .isEqualTo("MARGIN_INSUFFICIENT");
    }

    /** Plan 9.6 rule 3: a transfer moves the cross wallet, so the engine reads the cross account again after it. */
    @Test
    void TR18_aTransfer_tellsTheEngineTheCrossAccountChanged() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        closedEvents.clear();

        as(trader, post("/api/v1/paper/transfers"), """
                        {"asset": "USDT", "from": "FUTURES", "amount": "100"}""").andExpect(status().isCreated());

        assertThat(closedEvents.stream(FuturesAccountChanged.class))
                .containsExactly(new FuturesAccountChanged(trader, pair));
    }

    /** 8.2.1: on a stale pair an opening order is told the mark is stale, not judged against it by PERCENT_PRICE. */
    @Test
    void TR22a_anOpeningOrder_onAStalePair_isToldTheMarkIsStale_beforePercentPrice() throws Exception {
        sql.sql("update crypto_pair set futures_multiplier_up = 1.05, futures_multiplier_down = 0.95 where pair_id = ?")
                .param(pair)
                .update();
        UUID trader = trader(true);
        staleMark("100");
        depth(List.of(level("110", "5")), List.of(level("109.9", "5")));

        place(trader, market("BUY", "1")).andExpect(status().isServiceUnavailable());
    }

    /** Plan 9.3: a cross position on a stale pair is liquidated at the price of the book it takes, not the stale mark. */
    @Test
    void TR23_aCrossPositionOnAStalePair_isLiquidatedAtTheBook() throws Exception {
        UUID trader = trader(true);
        mark("60000");
        depth(List.of(level("60000", "5")), List.of(level("59999.9", "5")));
        place(trader, market("BUY", "0.1")).andExpect(status().isOk());

        staleMark("9000");
        depth(List.of(level("8000.1", "5")), List.of(level("8000", "0.05"), level("7000", "5")));
        matching.liquidateCross(trader, pair, Instant.now());

        // 0.05 at 8,000 and 0.05 at 7,000.
        as(trader, get(FUTURES + "/forceOrders"), null)
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].avgPrice").value(numeric("7500")));
        assertThat(openPositions(trader)).isZero();
    }

    /** Plan 9.5: a replayed fill is dated when it is applied and keeps the time of the candle whose price it took. */
    @Test
    void TR42_aReplayedFill_isDatedWhenApplied_andKeepsItsCandleTime() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        String waiting = id(place(trader, limit("BUY", "GTC", "99", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NEW")));
        Instant candle = Instant.now().minus(Duration.ofMinutes(10)).truncatedTo(ChronoUnit.MINUTES);
        Instant before = Instant.now().truncatedTo(ChronoUnit.MILLIS);

        assertThat(matching.fill(
                        new RestingOrder(
                                UUID.fromString(waiting),
                                trader,
                                MarketType.FUTURES,
                                pair,
                                OrderSide.BUY,
                                new BigDecimal("99"),
                                Instant.now().minus(Duration.ofHours(1))),
                        candle,
                        FillSource.REPLAY))
                .isTrue();

        Map<String, Object> fill = sql.sql("select traded_at, source_time from order_fill where order_id = ?")
                .param(UUID.fromString(waiting))
                .query()
                .singleRow();
        assertThat(((Timestamp) fill.get("source_time")).toInstant()).isEqualTo(candle);
        assertThat(((Timestamp) fill.get("traded_at")).toInstant()).isAfterOrEqualTo(before);
        assertThat(((Timestamp) position(trader).get("opened_at")).toInstant()).isAfterOrEqualTo(before);
        as(trader, get(FUTURES + "/userTrades").param("symbol", symbol), null)
                .andExpect(jsonPath("$[0].sourceTime").isNotEmpty());
    }

    /**
     * 8.2.1: a stale mark decides nothing for a close, which PERCENT_PRICE does not judge at it, flagged reduce-only or
     * not; an opening LIMIT order that waits is still held to the last mark known, so that it cannot rest far from the
     * market and later fill at its own price.
     */
    @Test
    void TR22a_onAStalePair_percentPriceIsNotJudgedAtTheStaleMark() throws Exception {
        sql.sql("update crypto_pair set futures_multiplier_up = 1.05, futures_multiplier_down = 0.95 where pair_id = ?")
                .param(pair)
                .update();
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        staleMark("100");

        place(trader, limit("SELL", "GTC", "94.9", "0.5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FILLED"));
        depth(List.of(level("110", "5")), List.of(level("109.9", "5")));
        place(trader, limit("BUY", "GTC", "106", "0.5"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.binanceCode").value(-4016));
        place(trader, limit("BUY", "GTC", "104", "0.5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NEW"));
    }

    /** 8.2.1 rule 2: a close on a stale pair fills on the book alone; a book as old as the mark is no price either. */
    @Test
    void TR22a_aCloseOnAStalePair_withAStaleBookToo_isRefused() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        staleMark("100");
        oldDepth(List.of(level("100", "5")), List.of(level("99.9", "5")));

        place(trader, """
                        {"symbol": "%s", "side": "SELL", "type": "MARKET", "quantity": "1",
                         "reduceOnly": true}""".formatted(symbol)).andExpect(status().isServiceUnavailable());
        assertThat(openPositions(trader)).isOne();
    }

    /** Plan 9.3 with 8.2.1 rule 2: a cross position whose pair's mark and book are both stale is not closed yet. */
    @Test
    void TR23_aCrossPosition_whoseMarkAndBookAreStale_waits() throws Exception {
        UUID trader = trader(true);
        mark("60000");
        depth(List.of(level("60000", "5")), List.of(level("59999.9", "5")));
        place(trader, market("BUY", "0.1")).andExpect(status().isOk());

        staleMark("9000");
        oldDepth(List.of(level("8000.1", "5")), List.of(level("8000", "5")));
        matching.liquidateCross(trader, pair, Instant.now());

        assertThat(openPositions(trader)).isOne();
        as(trader, get(FUTURES + "/forceOrders"), null)
                .andExpect(jsonPath("$.length()").value(0));
        // Not held in liquidation meanwhile: the Trader may still act.
        assertThat(liquidatingSince(trader)).isNull();
    }

    /** 8.2.1 rule 2 for every close on a stale pair: an IOC close and a triggered stop take no book as old as the mark. */
    @Test
    void TR22a_closesOnAStalePairWithAStaleBook_takeNothing() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        String stop = algoId(algo(trader, """
                                {"algoType": "CONDITIONAL", "symbol": "%s", "side": "SELL", "type": "STOP_MARKET",
                                 "triggerPrice": "95", "closePosition": true, "workingType": "MARK_PRICE"}""".formatted(symbol)).andExpect(status().isOk()));
        staleMark("100");
        oldDepth(List.of(level("94.1", "5")), List.of(level("94", "5")));

        place(trader, """
                        {"symbol": "%s", "side": "SELL", "type": "LIMIT", "timeInForce": "IOC", "price": "90",
                         "quantity": "1", "reduceOnly": true}""".formatted(symbol)).andExpect(status().isServiceUnavailable());
        trigger(trader, stop, OrderSide.SELL, TriggerCondition.AT_OR_BELOW, "95");

        assertThat((BigDecimal) position(trader).get("quantity")).isEqualByComparingTo("1");
        // The stop is not spent on an order with nothing to fill at: it waits for the next price.
        assertThat(statusOf(stop)).isEqualTo("NEW");
    }

    /** 8.2.1 rule 1: with no book left at all, whether an opening LIMIT would take is judged on the last trade. */
    @Test
    void TR22a_anOpeningLimitPastTheLastTrade_onAStalePairWithNoBook_isRefused() throws Exception {
        UUID trader = trader(true);
        staleMark("100");
        prices.record(
                MarketType.FUTURES,
                new TickerMessage(
                        symbol,
                        new BigDecimal("100"),
                        new BigDecimal("99.9"),
                        new BigDecimal("100.1"),
                        new BigDecimal("101"),
                        new BigDecimal("99"),
                        BigDecimal.ZERO,
                        BigDecimal.ONE,
                        new BigDecimal("100"),
                        Instant.now()));
        prices.flush();

        place(trader, limit("BUY", "GTC", "101", "1")).andExpect(status().isServiceUnavailable());
        place(trader, limit("BUY", "GTC", "99", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NEW"));
    }

    /**
     * A conditional order whose placed order must fill at once, a MARKET one or an IOC/FOK LIMIT one, waits when there is
     * no price to fill at; an opening one on a stale pair is refused MARK_STALE, with or without a book.
     */
    @Test
    void TR20_onAStalePair_anIocStopWaits_andAnOpeningStopIsRefused() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        String closingStop = algoId(algo(trader, """
                                {"algoType": "CONDITIONAL", "symbol": "%s", "side": "SELL", "type": "STOP",
                                 "triggerPrice": "95", "price": "94", "quantity": "1", "timeInForce": "IOC",
                                 "reduceOnly": true, "workingType": "MARK_PRICE"}""".formatted(symbol)).andExpect(status().isOk()));
        String openingStop = algoId(algo(trader, """
                                {"algoType": "CONDITIONAL", "symbol": "%s", "side": "SELL", "type": "STOP_MARKET",
                                 "triggerPrice": "95", "quantity": "2", "workingType": "MARK_PRICE"}""".formatted(symbol)).andExpect(status().isOk()));
        staleMark("100");
        oldDepth(List.of(level("94.1", "5")), List.of(level("94", "5")));

        trigger(trader, closingStop, OrderSide.SELL, TriggerCondition.AT_OR_BELOW, "95");
        trigger(trader, openingStop, OrderSide.SELL, TriggerCondition.AT_OR_BELOW, "95");

        assertThat(statusOf(closingStop)).isEqualTo("NEW");
        assertThat(statusOf(openingStop)).isEqualTo("REJECTED");
        assertThat(sql.sql("select status_reason from trade_order where order_id = ?")
                        .param(UUID.fromString(openingStop))
                        .query(String.class)
                        .single())
                .isEqualTo("MARK_STALE");
        assertThat((BigDecimal) position(trader).get("quantity")).isEqualByComparingTo("1");
    }

    /**
     * 8.2.1 rule 1: on a stale pair whether an opening order would take is judged on every price still shown, so a newer
     * best ask that reaches it refuses it even when the older depth does not, by hand or at a trigger alike.
     */
    @Test
    void TR22a_anOpeningOrderReachedByAnyPriceShown_onAStalePair_isRefused() throws Exception {
        UUID trader = trader(true);
        String stop = algoId(algo(trader, """
                                {"algoType": "CONDITIONAL", "symbol": "%s", "side": "BUY", "type": "STOP",
                                 "triggerPrice": "101", "price": "90", "quantity": "1", "workingType": "MARK_PRICE"}""".formatted(symbol)).andExpect(status().isOk()));
        staleMark("100");
        oldDepth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        trading.recordBookTop(new BookTop(
                MarketType.FUTURES,
                pair,
                TICKS.incrementAndGet(),
                new BigDecimal("88.9"),
                new BigDecimal("5"),
                new BigDecimal("89"),
                new BigDecimal("5"),
                Instant.now()));

        place(trader, limit("BUY", "GTC", "90", "1")).andExpect(status().isServiceUnavailable());
        trigger(trader, stop, OrderSide.BUY, TriggerCondition.AT_OR_ABOVE, "101");

        assertThat(statusOf(stop)).isEqualTo("REJECTED");
        assertThat(openPositions(trader)).isZero();
    }

    /** 8.2.1 rule 1 at a trigger as on placement: an opening stop LIMIT that would not take is placed and waits. */
    @Test
    void TR20_onAStalePair_anOpeningStopLimitThatWaits_isPlaced() throws Exception {
        UUID trader = trader(true);
        String stop = algoId(algo(trader, """
                                {"algoType": "CONDITIONAL", "symbol": "%s", "side": "BUY", "type": "STOP",
                                 "triggerPrice": "101", "price": "90", "quantity": "1", "workingType": "MARK_PRICE"}""".formatted(symbol)).andExpect(status().isOk()));
        staleMark("100");
        oldDepth(List.of(level("100", "5")), List.of(level("99.9", "5")));

        trigger(trader, stop, OrderSide.BUY, TriggerCondition.AT_OR_ABOVE, "101");

        assertThat(statusOf(stop)).isEqualTo("FILLED");
        as(trader, get(FUTURES + "/openOrders").param("symbol", symbol), null)
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].status").value("NEW"));
    }

    /** 8.2.1 rule 1: an opening LIMIT that would take is refused on a stale pair, whatever the age of the book. */
    @Test
    void TR22a_aMarketableOpeningLimit_onAStalePairWithAnOldBook_isRefused() throws Exception {
        UUID trader = trader(true);
        staleMark("100");
        oldDepth(List.of(level("100", "5")), List.of(level("99.9", "5")));

        place(trader, limit("BUY", "GTC", "101", "1")).andExpect(status().isServiceUnavailable());
        assertThat(orderCount(trader)).isZero();
    }

    /**
     * Plan 9.3: a cross liquidation under way stays so while the next position to close has no recent price, so the
     * safety job, which resumes accounts in liquidation, closes it once there is one.
     */
    @Test
    void TR23_aLiquidationUnderWay_staysSo_whileThePairToCloseHasNoPrice() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        String other = "FO" + Long.toString(System.nanoTime() % 1_000_000_000L) + "USDT";
        UUID otherPair = secondPair(other);
        try {
            otherDepth(otherPair, List.of(level("50", "500")), List.of(level("49.9", "500")));
            as(trader, post(FUTURES + "/order"), """
                            {"symbol": "%s", "side": "BUY", "type": "MARKET", "quantity": "100"}""".formatted(other)).andExpect(status().isOk());
            mark("50");
            otherDepth(otherPair, List.of(), List.of());
            redis.delete("px:FUTURES:" + other);
            prices.record(
                    MarketType.FUTURES,
                    new MarkPriceMessage(
                            other,
                            new BigDecimal("0.4"),
                            new BigDecimal("0.4"),
                            BigDecimal.ZERO,
                            Instant.now().plus(Duration.ofHours(1)),
                            Instant.now().minusSeconds(30)));
            prices.flush();

            // The pair with a current mark goes first and closes; the stale one is next and has nothing to close at.
            assertThat(matching.liquidateCross(trader, pair, Instant.now())).contains(otherPair);
            assertThat(matching.liquidateCross(trader, otherPair, Instant.now()))
                    .isEmpty();

            assertThat(openPositions(trader)).isOne();
            assertThat(liquidatingSince(trader)).isNotNull();
        } finally {
            removeSecondPair(trader, otherPair);
        }
    }

    /** TR-44: a GTD order whose good-till date came before the replayed candle is not filled by it. */
    @Test
    void TR44_aReplayedCandleAfterTheGoodTillDate_fillsNothing() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        String waiting = id(place(trader, gtd("99", Instant.now().plus(Duration.ofHours(1))))
                .andExpect(status().isOk()));
        Instant until = Instant.now().minus(Duration.ofMinutes(10)).truncatedTo(ChronoUnit.MILLIS);
        sql.sql("update trade_order set good_till_date = ? where order_id = ?")
                .params(Timestamp.from(until), UUID.fromString(waiting))
                .update();

        assertThat(matching.fill(
                        new RestingOrder(
                                UUID.fromString(waiting),
                                trader,
                                MarketType.FUTURES,
                                pair,
                                OrderSide.BUY,
                                new BigDecimal("99"),
                                Instant.now().minus(Duration.ofHours(1))),
                        until.plus(Duration.ofMinutes(5)),
                        FillSource.REPLAY))
                .isFalse();
        assertThat(openPositions(trader)).isZero();
    }

    /**
     * Plan 9.5: a GTD order a candle reached before its good-till date is filled when the replay applies it, dated then,
     * its candle's time kept; the good-till date does not move its date back.
     */
    @Test
    void TR44_aGtdOrderReachedInTime_isFilledWhenApplied() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        String waiting = id(place(trader, gtd("99", Instant.now().plus(Duration.ofHours(1))))
                .andExpect(status().isOk()));
        Instant until = Instant.now().minus(Duration.ofMinutes(5)).truncatedTo(ChronoUnit.MILLIS);
        sql.sql("update trade_order set good_till_date = ? where order_id = ?")
                .params(Timestamp.from(until), UUID.fromString(waiting))
                .update();
        Instant candle = until.minus(Duration.ofMinutes(5)).truncatedTo(ChronoUnit.MINUTES);

        assertThat(matching.fill(
                        new RestingOrder(
                                UUID.fromString(waiting),
                                trader,
                                MarketType.FUTURES,
                                pair,
                                OrderSide.BUY,
                                new BigDecimal("99"),
                                Instant.now().minus(Duration.ofHours(1))),
                        candle,
                        FillSource.REPLAY))
                .isTrue();

        Timestamp traded = sql.sql("select traded_at from order_fill where order_id = ?")
                .param(UUID.fromString(waiting))
                .query(Timestamp.class)
                .single();
        assertThat(traded.toInstant()).isAfter(until);
    }

    /** V58 works out what an isolated position gave back to the cross wallet as the settlement records it. */
    @Test
    void TR24_theBackfillOfWhatAnIsolatedPositionGaveBack_matchesTheSettlement() throws Exception {
        UUID trader = trader(true);
        isolated(trader, 10);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        place(trader, market("SELL", "0.4")).andExpect(status().isOk());
        depth(List.of(level("103.1", "5")), List.of(level("103", "5")));
        place(trader, market("SELL", "0.6")).andExpect(status().isOk());
        UUID positionId = sql.sql("select position_id from futures_position where user_id = ?")
                .param(trader)
                .query(UUID.class)
                .single();
        BigDecimal settled = returnedToCross(positionId);
        // 10 of margin: 0.4 gave back 4 less 0.04, then 0.6 gave back 6 and 1.8.
        assertThat(settled).isEqualByComparingTo("11.76");

        sql.sql("update futures_position set returned_to_cross_amount = 0 where position_id = ?")
                .param(positionId)
                .update();
        try (InputStream backfill = new ClassPathResource(
                        "db/migration/V58__futures_position_returned_to_cross_backfill.sql")
                .getInputStream()) {
            String script = new String(backfill.readAllBytes(), StandardCharsets.UTF_8);
            // The UPDATE only: the check the script adds after it is already there.
            String update = script.substring(
                            script.indexOf("UPDATE"), script.indexOf(';', script.indexOf("WHERE p.margin_type")))
                    .replace(
                            "WHERE p.margin_type = 'ISOLATED'",
                            "WHERE p.position_id = ? AND p.margin_type = 'ISOLATED'");
            sql.sql(update).param(positionId).update();
        }

        assertThat(returnedToCross(positionId)).isEqualByComparingTo(settled);
    }

    private BigDecimal returnedToCross(UUID positionId) {
        return sql.sql("select returned_to_cross_amount from futures_position where position_id = ?")
                .param(positionId)
                .query(BigDecimal.class)
                .single();
    }

    /** A reduce-only FOK larger than the position fills nothing rather than the part it could close. */
    @Test
    void TR15_aReduceOnlyFok_largerThanThePosition_fillsNothing() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());

        place(trader, """
                        {"symbol": "%s", "side": "SELL", "type": "LIMIT", "timeInForce": "FOK", "price": "99",
                         "quantity": "2", "reduceOnly": true}""".formatted(symbol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("EXPIRED"))
                .andExpect(jsonPath("$.executedQty").value(numeric("0")));
        assertThat((BigDecimal) position(trader).get("quantity")).isEqualByComparingTo("1");
    }

    /** 8.2.1 rule 2 holds for an amendment too: a closing order on a stale pair moves past PERCENT_PRICE. */
    @Test
    void TR25_amendingAClosingOrder_onAStalePair_skipsPercentPrice() throws Exception {
        sql.sql("update crypto_pair set futures_multiplier_up = 1.05, futures_multiplier_down = 0.95 where pair_id = ?")
                .param(pair)
                .update();
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        String waiting = id(place(trader, """
                                {"symbol": "%s", "side": "SELL", "type": "LIMIT", "timeInForce": "GTC", "price": "101",
                                 "quantity": "1", "reduceOnly": true}""".formatted(symbol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NEW")));

        staleMark("100");

        amend(trader, waiting, "SELL", "94.9", "1")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FILLED"));
        assertThat(openPositions(trader)).isZero();
    }

    /**
     * Plan 8.2: a MARKET fill is judged by PERCENT_PRICE before it executes, a triggered stop's too: an opening stop
     * whose book is past the bound is rejected at its trigger rather than placed.
     */
    @Test
    void TR39_aTriggeredOpeningStop_pastPercentPrice_isRejected() throws Exception {
        sql.sql("update crypto_pair set futures_multiplier_up = 1.05, futures_multiplier_down = 0.95 where pair_id = ?")
                .param(pair)
                .update();
        UUID trader = trader(true);
        String id = algoId(algo(trader, """
                                {"algoType": "CONDITIONAL", "symbol": "%s", "side": "BUY", "type": "STOP_MARKET",
                                 "triggerPrice": "101", "quantity": "1", "workingType": "MARK_PRICE"}""".formatted(symbol)).andExpect(status().isOk()));
        depth(List.of(level("106", "5")), List.of(level("105.9", "5")));

        trigger(trader, id, OrderSide.BUY, TriggerCondition.AT_OR_ABOVE, "101");

        assertThat(statusOf(id)).isEqualTo("REJECTED");
        assertThat(sql.sql("select status_reason from trade_order where order_id = ?")
                        .param(UUID.fromString(id))
                        .query(String.class)
                        .single())
                .isEqualTo("PERCENT_PRICE");
        assertThat(openPositions(trader)).isZero();
    }

    /** Close all closes what it can: a pair with no price keeps its position open, and the others still close. */
    @Test
    void TR17_closeAll_leavesAnUnpricedPairOpen_andClosesTheOthers() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        String other = "FO" + Long.toString(System.nanoTime() % 1_000_000_000L) + "USDT";
        UUID otherPair = secondPair(other);
        try {
            otherDepth(otherPair, List.of(level("50", "5")), List.of(level("49.9", "5")));
            as(trader, post(FUTURES + "/order"), """
                            {"symbol": "%s", "side": "BUY", "type": "MARKET", "quantity": "1"}""".formatted(other)).andExpect(status().isOk());
            assertThat(openPositions(trader)).isEqualTo(2);
            otherDepth(otherPair, List.of(), List.of());
            redis.delete("px:FUTURES:" + other);

            close(trader, """
                            {"type": "MARKET"}""")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.length()").value(1))
                    .andExpect(jsonPath("$[0].symbol").value(symbol));
            assertThat(openPositions(trader)).isOne();
        } finally {
            removeSecondPair(trader, otherPair);
        }
    }

    /**
     * Rule (B): a late funding fee of an isolated position closed since is paid from the cross wallet only up to what
     * its wallet gave back at the close; the rest is an insurance cover, even while a cross position is open.
     */
    @Test
    void TR24_aLateFeeOfAClosedIsolatedPosition_beyondWhatItGaveBack_isCovered() throws Exception {
        UUID trader = trader(true);
        String other = "FO" + Long.toString(System.nanoTime() % 1_000_000_000L) + "USDT";
        UUID otherPair = secondPair(other);
        try {
            otherDepth(otherPair, List.of(level("50", "5")), List.of(level("49.9", "5")));
            as(trader, post(FUTURES + "/order"), """
                            {"symbol": "%s", "side": "BUY", "type": "MARKET", "quantity": "1"}""".formatted(other)).andExpect(status().isOk());
            isolated(trader, 10);
            depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
            place(trader, market("BUY", "1")).andExpect(status().isOk());
            backdate(trader, Duration.ofHours(2));
            settlement(Duration.ofHours(1), "0.001", "100000");
            place(trader, market("SELL", "1")).andExpect(status().isOk());

            assertThat(funding.run()).isEqualTo(1);

            // Paid 100; the isolated wallet of 10 gave back 9.9 after its loss of 0.1: 90.1 is covered.
            assertThat(sql.sql("""
                                    select amount from wallet_ledger_entry
                                     where user_id = ? and entry_type = 'INSURANCE_COVER' and ref_type = 'FUNDING'""").param(trader).query(BigDecimal.class).single())
                    .isEqualByComparingTo("90.1");
            assertThat(wallet(trader)).isEqualByComparingTo("4990");
            assertThat(ledgerSum(trader)).isEqualByComparingTo(wallet(trader));
        } finally {
            removeSecondPair(trader, otherPair);
        }
    }

    /** Close all with no price for any position's pair is refused whole, and nothing is placed. */
    @Test
    void TR17_closeAll_withNoPriceToCloseAt_isRefused() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        long placed = orderCount(trader);
        depth(List.of(), List.of());
        redis.delete("px:FUTURES:" + symbol);

        close(trader, """
                        {"type": "MARKET"}""")
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("MARKET_PRICE_UNAVAILABLE"));
        assertThat(orderCount(trader)).isEqualTo(placed);
        assertThat(openPositions(trader)).isOne();
    }

    /**
     * R1-04 (TC_FPS_015), invariant: with no book and no last price, a MARKET order that only reduces closes at the
     * mark while it is current; one that opens risk is refused; with the mark stale too everything is MSG43 (TR17
     * above). Matrix: {close, reduce-only order, opening order} × fresh mark, no book, no last.
     */
    @Test
    void R104_withoutABookOrALastPrice_aCloseFillsAtTheCurrentMark_andAnOpeningIsRefused() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "2")).andExpect(status().isOk());
        depth(List.of(), List.of());
        redis.delete("px:FUTURES:" + symbol);
        mark("98");

        place(trader, market("BUY", "1"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("MARKET_PRICE_UNAVAILABLE"));
        place(trader, """
                        {"symbol": "%s", "side": "SELL", "type": "MARKET", "quantity": "0.5",
                         "reduceOnly": true}""".formatted(symbol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FILLED"))
                .andExpect(jsonPath("$.avgPrice").value(numeric("98")));
        close(trader, """
                        {"symbol": "%s", "type": "MARKET"}""".formatted(symbol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("FILLED"))
                .andExpect(jsonPath("$[0].avgPrice").value(numeric("98")));
        assertThat(openPositions(trader)).isZero();
        assertThat(ledgerSum(trader)).isEqualByComparingTo(wallet(trader));
    }

    /**
     * 4.3 rule 5: a funding fee paid from the cross wallet, late, after the cross position closed, leaves it below zero
     * with no cross position to recover it; an insurance cover named after the funding makes it whole.
     */
    @Test
    void TR24_aLateFundingFee_beyondTheCrossWallet_isCovered_onceNoCrossPositionIsLeft() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        backdate(trader, Duration.ofHours(2));
        settlement(Duration.ofHours(1), "0.001", "10000000");
        place(trader, market("SELL", "1")).andExpect(status().isOk());
        assertThat(openPositions(trader)).isZero();

        assertThat(funding.run()).isEqualTo(1);

        // Paid 10,000 on a wallet of 4,999.9: 5,000.1 covered.
        assertThat(wallet(trader)).isEqualByComparingTo("0");
        assertThat(ledgerSum(trader)).isEqualByComparingTo(wallet(trader));
        assertThat(sql.sql("""
                                select ref_type from wallet_ledger_entry
                                 where user_id = ? and entry_type = 'INSURANCE_COVER'""").param(trader).query(String.class).single()).isEqualTo("FUNDING");
    }

    // ------------------------------------------------------------------------------------------
    // Stale-pair invariants (8.2.1 rule 1), over every time in force and every path
    // ------------------------------------------------------------------------------------------

    /*
     * The mark is stale at 100 and the stream still shows an ask of 100, older than mark-max-age (5 s) but within the
     * market data's limit (10 s), so it is no book to fill on. Whatever the time in force, the price and the path, an
     * opening BUY must neither open a position nor be left waiting at a price that reaches a shown price: I1 and I2 of
     * assertNoTakerOnAStalePair. 101 reaches the shown ask, 95 does not.
     */

    @ParameterizedTest(name = "place {0} at {1}")
    @CsvSource({
        "GTC, 101",
        "GTC, 95",
        "GTD, 101",
        "GTD, 95",
        "IOC, 101",
        "IOC, 95",
        "FOK, 101",
        "FOK, 95",
        "GTX, 101",
        "GTX, 95"
    })
    void TR22a_invariant_aPlacedOpeningOrder_onAStalePair_neverTakes(String timeInForce, String price)
            throws Exception {
        UUID trader = trader(true);
        staleMark("100");
        oldDepth(List.of(level("100", "5")), List.of(level("99.9", "5")));

        int status = place(trader, openingLimit(timeInForce, price))
                .andReturn()
                .getResponse()
                .getStatus();

        assertThat(status).isNotEqualTo(500);
        assertNoTakerOnAStalePair(trader);
    }

    @ParameterizedTest(name = "amend {0} to {1}")
    @CsvSource({"GTC, 101", "GTC, 96", "GTD, 101", "GTD, 96", "GTX, 101", "GTX, 96"})
    void TR22a_invariant_anAmendedOpeningOrder_onAStalePair_neverTakes(String timeInForce, String price)
            throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        String waiting = id(place(trader, openingLimit(timeInForce, "95"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NEW")));
        staleMark("100");
        oldDepth(List.of(level("100", "5")), List.of(level("99.9", "5")));

        int status = amend(trader, waiting, "BUY", price, "1")
                .andReturn()
                .getResponse()
                .getStatus();

        assertThat(status).isNotEqualTo(500);
        assertNoTakerOnAStalePair(trader);
    }

    @ParameterizedTest(name = "trigger a stop {0} at {1}")
    @CsvSource({"GTC, 101", "GTC, 95", "IOC, 101", "IOC, 95", "FOK, 101", "FOK, 95", "GTX, 101", "GTX, 95"})
    void TR22a_invariant_aTriggeredOpeningStop_onAStalePair_neverTakes(String timeInForce, String price)
            throws Exception {
        UUID trader = trader(true);
        String stop =
                algoId(algo(trader, """
                                {"algoType": "CONDITIONAL", "symbol": "%s", "side": "BUY", "type": "STOP",
                                 "triggerPrice": "101", "price": "%s", "quantity": "1", "timeInForce": "%s",
                                 "workingType": "MARK_PRICE"}""".formatted(symbol, price, timeInForce)).andExpect(status().isOk()));
        staleMark("100");
        oldDepth(List.of(level("100", "5")), List.of(level("99.9", "5")));

        trigger(trader, stop, OrderSide.BUY, TriggerCondition.AT_OR_ABOVE, "101");

        assertNoTakerOnAStalePair(trader);
    }

    /** An opening BUY LIMIT of the time in force at the price, GTD with a date an hour ahead. */
    private String openingLimit(String timeInForce, String price) {
        String date = timeInForce.equals("GTD")
                ? ", \"goodTillDate\": \"" + Instant.now().plus(Duration.ofHours(1)) + "\""
                : "";
        return """
                {"symbol": "%s", "side": "BUY", "type": "LIMIT", "timeInForce": "%s", "price": "%s",
                 "quantity": "1"%s}""".formatted(symbol, timeInForce, price, date);
    }

    /**
     * I1: no position was opened on the stale pair. I2: no LIMIT order waits at a price that reaches the shown ask of
     * 100, which would fill it at its own price through the market on the next trade.
     */
    private void assertNoTakerOnAStalePair(UUID trader) {
        assertThat(openPositions(trader)).isZero();
        List<BigDecimal> waiting =
                sql.sql("""
                        select limit_price from trade_order
                         where user_id = ? and order_type = 'LIMIT' and order_status in ('NEW', 'PARTIALLY_FILLED')""").param(trader).query(BigDecimal.class).list();
        assertThat(waiting).allSatisfy(limit -> assertThat(limit).isLessThan(new BigDecimal("100")));
    }

    // ------------------------------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------------------------------

    /** A second Futures pair, one bracket up to 125x, its mark at 50. */
    private UUID secondPair(String other) {
        UUID otherPair = new MarketTestData(sql, Instant.now()).pair(other, true, true, "TRADING", "TRADING", 1);
        sql.sql("""
                        update crypto_pair set futures_tick_size = 0.1, futures_step_size = 0.001,
                               futures_min_notional = 5
                         where pair_id = ?""").param(otherPair).update();
        sql.sql("""
                        insert into leverage_bracket (pair_id, bracket_no, notional_floor, notional_cap, max_leverage,
                                                      maintenance_margin_rate, maintenance_amount, updated_at)
                        values (?, 1, 0, 3000000, 125, 0.004, 0, now())""").param(otherPair).update();
        prices.record(
                MarketType.FUTURES,
                new MarkPriceMessage(
                        other,
                        new BigDecimal("50"),
                        new BigDecimal("50"),
                        BigDecimal.ZERO,
                        Instant.now().plus(Duration.ofHours(1)),
                        Instant.now().plusMillis(TICKS.incrementAndGet())));
        prices.flush();
        return otherPair;
    }

    /**
     * A Futures depth20 snapshot of the test pair, newer than every earlier one, read 7 s ago: still served by the market
     * data (max-age 10 s), but older than mark-max-age (5 s), so too old to fill on beside a stale mark.
     */
    private void oldDepth(List<PriceLevel> asks, List<PriceLevel> bids) {
        trading.recordDepth(new OrderBookDepth(
                MarketType.FUTURES,
                pair,
                TICKS.incrementAndGet(),
                bids,
                asks,
                Instant.now().minusSeconds(7)));
    }

    /** A Futures depth20 snapshot of the second pair, newer than every earlier one. */
    private void otherDepth(UUID otherPair, List<PriceLevel> asks, List<PriceLevel> bids) {
        trading.recordDepth(
                new OrderBookDepth(MarketType.FUTURES, otherPair, TICKS.incrementAndGet(), bids, asks, Instant.now()));
    }

    /** Removes the Trader's rows first, as they point at the second pair, then the pair. */
    private void removeSecondPair(UUID trader, UUID otherPair) {
        for (String table : List.of(
                "trading_journal",
                "futures_margin_adjustment",
                "order_fill",
                "futures_position",
                "futures_symbol_config",
                "trade_order",
                "order_list",
                "wallet_ledger_entry")) {
            sql.sql("delete from " + table + " where user_id = ?").param(trader).update();
        }
        sql.sql("delete from leverage_bracket where pair_id = ?")
                .param(otherPair)
                .update();
        new MarketTestData(sql, Instant.now()).remove(otherPair);
    }

    // ------------------------------------------------------------------------------------------
    // Hedge mode (TR-14b)
    // ------------------------------------------------------------------------------------------

    /** Plan 5.3: the mode changes only to the other one, with no open order and no position on any pair. */
    @Test
    void TR14b_thePositionMode_changesOnlyWithNothingOpen() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));

        positionMode(trader, false)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.binanceCode").value(-4059));
        String waiting = id(place(trader, limit("BUY", "GTC", "90", "1")).andExpect(status().isOk()));
        positionMode(trader, true)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.binanceCode").value(-4067));
        as(trader, delete(FUTURES + "/order").param("symbol", symbol).param("orderId", waiting), null)
                .andExpect(status().isOk());
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        positionMode(trader, true)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.binanceCode").value(-4068));
        close(trader, """
                        {"symbol": "%s", "type": "MARKET"}""".formatted(symbol)).andExpect(status().isOk());

        positionMode(trader, true)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dualSidePosition").value(true));
        as(trader, get(FUTURES + "/positionSide/dual"), null)
                .andExpect(jsonPath("$.dualSidePosition").value(true));
        as(trader, post(FUTURES + "/positionSide/dual"), "{}").andExpect(status().isBadRequest());
    }

    /**
     * Plan 4.4, 5.1: in hedge mode a LONG and a SHORT of the pair are held together; an order names its side and takes
     * no reduceOnly; SELL on LONG closes the long only, never more than it holds; in cross the two share one
     * liquidation price; closing the pair without a side closes both.
     */
    @Test
    void TR14b_inHedgeMode_aLongAndAShort_areHeldTogether_andClosedSideBySide() throws Exception {
        UUID trader = trader(true);
        positionMode(trader, true).andExpect(status().isOk());
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));

        place(trader, market("BUY", "1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.binanceCode").value(-4061));
        place(trader, hedge("BUY", "LONG", "1").replace("}", ", \"reduceOnly\": false}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.reduceOnly").value("MSG15"));
        place(trader, hedge("BUY", "SHORT", "1"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.binanceCode").value(-2022));

        place(trader, hedge("BUY", "LONG", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.positionSide").value("LONG"))
                .andExpect(jsonPath("$.status").value("FILLED"));
        place(trader, hedge("SELL", "SHORT", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FILLED"));
        assertThat(openPositions(trader)).isEqualTo(2);
        String risk = as(trader, get(FUTURES + "/positionRisk").param("symbol", symbol), null)
                .andExpect(jsonPath("$.length()").value(2))
                .andReturn()
                .getResponse()
                .getContentAsString();
        List<String> sides = JsonPath.read(risk, "$[*].positionSide");
        assertThat(sides).containsExactlyInAnyOrder("LONG", "SHORT");
        List<Object> prices = JsonPath.read(risk, "$[*].liquidationPrice");
        assertThat(prices.get(0)).isEqualTo(prices.get(1));

        place(trader, hedge("SELL", "LONG", "3"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.binanceCode").value(-2022));
        place(trader, hedge("SELL", "LONG", "0.5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FILLED"));
        assertThat(sql.sql("""
                                select quantity from futures_position
                                 where user_id = ? and position_status = 'OPEN' and position_side = 'LONG'""").param(trader).query(BigDecimal.class).single()).isEqualByComparingTo("1.5");
        assertThat(openPositions(trader)).isEqualTo(2);

        close(trader, """
                        {"symbol": "%s", "type": "MARKET"}""".formatted(symbol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));
        assertThat(openPositions(trader)).isZero();
        assertThat(ledgerSum(trader)).isEqualByComparingTo(wallet(trader));
    }

    /** Plan 4.7: in hedge mode each side's orders are margined from flat, and a side's closing orders cost nothing. */
    @Test
    void TR14b_inHedgeMode_eachSidesOrders_areMarginedApart_andClosingOrdersAreFree() throws Exception {
        UUID trader = trader(true);
        positionMode(trader, true).andExpect(status().isOk());
        leverage(trader, 10);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, hedge("BUY", "LONG", "1")).andExpect(status().isOk());

        place(trader, """
                        {"symbol": "%s", "side": "BUY", "positionSide": "LONG", "type": "LIMIT", "timeInForce": "GTC",
                         "price": "90", "quantity": "1"}""".formatted(symbol)).andExpect(status().isOk());
        place(trader, """
                        {"symbol": "%s", "side": "SELL", "positionSide": "SHORT", "type": "LIMIT", "timeInForce": "GTC",
                         "price": "110", "quantity": "1"}""".formatted(symbol)).andExpect(status().isOk());
        place(trader, """
                        {"symbol": "%s", "side": "SELL", "positionSide": "LONG", "type": "LIMIT", "timeInForce": "GTC",
                         "price": "120", "quantity": "1"}""".formatted(symbol)).andExpect(status().isOk());

        // 90 / 10 = 9 for the BUY on LONG and 110 × 1.0015 / 10 = 11.0165 for the SELL on SHORT, added rather than the
        // larger of the two as in one-way mode; the SELL closing the LONG is free.
        as(trader, get(FUTURES + "/account"), null)
                .andExpect(jsonPath("$.totalOpenOrderInitialMargin").value(numeric("20.0165")));
    }

    /** Plan 5.4: in hedge mode a closePosition stop closes its side only: SELL on LONG, never BUY on LONG. */
    @Test
    void TR14b_inHedgeMode_aStopLossClosesItsSideOnly() throws Exception {
        UUID trader = trader(true);
        positionMode(trader, true).andExpect(status().isOk());
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, hedge("BUY", "LONG", "1")).andExpect(status().isOk());
        place(trader, hedge("SELL", "SHORT", "1")).andExpect(status().isOk());

        algo(trader, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "BUY", "positionSide": "LONG",
                         "type": "STOP_MARKET", "triggerPrice": "105", "closePosition": true,
                         "workingType": "MARK_PRICE"}""".formatted(symbol))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.binanceCode").value(-4061));
        algo(trader, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "SELL", "positionSide": "LONG",
                         "type": "STOP_MARKET", "triggerPrice": "95", "quantity": "1", "reduceOnly": true,
                         "workingType": "MARK_PRICE"}""".formatted(symbol))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.reduceOnly").value("MSG15"));
        String id = algoId(algo(trader, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "SELL", "positionSide": "LONG",
                         "type": "STOP_MARKET", "triggerPrice": "95", "closePosition": true,
                         "workingType": "MARK_PRICE"}""".formatted(symbol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.positionSide").value("LONG")));

        depth(List.of(level("95", "5")), List.of(level("94.9", "5")));
        trigger(trader, id, OrderSide.SELL, TriggerCondition.AT_OR_BELOW, "95");

        assertThat(openPositions(trader)).isOne();
        assertThat(position(trader).get("position_side")).isEqualTo("SHORT");
    }

    // ------------------------------------------------------------------------------------------
    // Settings, conditional orders and margin calls on the user queues (TR-43)
    // ------------------------------------------------------------------------------------------

    /** A settings change goes on futures.config, a conditional order on futures.algo and never on futures.orders. */
    @Test
    void TR43_aSettingsChange_andAConditionalOrder_arePushedOnTheirOwnQueues() throws Exception {
        UUID trader = trader(true);
        clearInvocations(broker);

        leverage(trader, 10);
        FuturesConfigUpdateResponse leverage = (FuturesConfigUpdateResponse) single(trader, "/queue/futures.config");
        assertThat(leverage.symbol()).isEqualTo(symbol);
        assertThat(leverage.leverage()).isEqualTo(10);
        clearInvocations(broker);
        positionMode(trader, true).andExpect(status().isOk());
        FuturesConfigUpdateResponse mode = (FuturesConfigUpdateResponse) single(trader, "/queue/futures.config");
        assertThat(mode.dualSidePosition()).isTrue();
        assertThat(mode.symbol()).isNull();
        positionMode(trader, false).andExpect(status().isOk());

        clearInvocations(broker);
        String id = algoId(algo(trader, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "SELL", "type": "STOP_MARKET",
                         "triggerPrice": "95", "quantity": "1", "workingType": "MARK_PRICE"}""".formatted(symbol)).andExpect(status().isOk()));

        FuturesAlgoOrderResponse algo = (FuturesAlgoOrderResponse) single(trader, "/queue/futures.algo");
        assertThat(algo.algoId()).hasToString(id);
        assertThat(algo.algoStatus()).isEqualTo("NEW");
        verify(broker, never())
                .convertAndSendToUser(eq(trader.toString()), eq("/queue/futures.orders"), any(Object.class));
    }

    /**
     * Plan 4.10: an isolated long of 0.1 at 60,000 with a wallet of 600 gets a margin call once
     * {@code 0.1 × mark × 0.4 % / (600 + 0.1 × (mark − 60,000))} reaches 80 %: at 54,271.4 or below. The engine
     * watches that price beside the liquidation price; the call goes on futures.marginCall and in a notice, and the
     * liquidation that follows is told too.
     */
    @Test
    void TR43_anIsolatedPositionPastTheRatio_getsAMarginCall_andTheLiquidationANotice() throws Exception {
        UUID trader = trader(true);
        isolated(trader, 10);
        mark("60000");
        depth(List.of(level("60000", "5")), List.of(level("59999.9", "5")));
        place(trader, market("BUY", "0.1")).andExpect(status().isOk());
        UUID positionId = (UUID) position(trader).get("position_id");

        assertThat(matching.liquidationLevels(trader, pair)).singleElement().satisfies(level -> {
            assertThat(level.price()).isEqualByComparingTo("54216.9");
            assertThat(level.marginCallPrice()).isEqualByComparingTo("54271.4");
        });
        clearInvocations(broker);
        assertThat(matching.marginCall(trader, positionId, new BigDecimal("56000"), Instant.now()))
                .isFalse();
        verify(broker, never())
                .convertAndSendToUser(eq(trader.toString()), eq("/queue/futures.marginCall"), any(Object.class));

        assertThat(matching.marginCall(trader, positionId, new BigDecimal("54250"), Instant.now()))
                .isTrue();

        FuturesMarginCallResponse call = (FuturesMarginCallResponse) single(trader, "/queue/futures.marginCall");
        assertThat(call.symbol()).isEqualTo(symbol);
        // 21.7 / 25
        assertThat(call.marginRatio()).isEqualByComparingTo("0.868");
        assertThat(liquidate(trader, positionId, "54216.9")).isTrue();
        await().atMost(Duration.ofSeconds(10)).until(() -> notices(trader).size() == 2);
        assertThat(notices(trader)).containsExactlyInAnyOrder("Margin call", "Position liquidated");
    }

    /** Plan 4.10: the cross positions together get a margin call once their ratio reaches 80 %, below liquidation. */
    @Test
    void TR43_crossPositionsPastTheRatio_getAMarginCall() throws Exception {
        UUID trader = trader(true);
        mark("60000");
        depth(List.of(level("60000", "5")), List.of(level("59999.9", "5")));
        place(trader, market("BUY", "0.1")).andExpect(status().isOk());

        // 0.1 × 20,000 × 0.4 % = 8 over 5,000 − 4,000 = 1,000: no call.
        mark("20000");
        assertThat(matching.marginCall(trader, null, null, Instant.now())).isFalse();
        // 4.018 over 4.5: 89 %, not yet liquidated (at 10,040.16).
        mark("10045");
        clearInvocations(broker);
        assertThat(matching.marginCall(trader, null, null, Instant.now())).isTrue();

        FuturesMarginCallResponse call = (FuturesMarginCallResponse) single(trader, "/queue/futures.marginCall");
        assertThat(call.symbol()).isNull();
        assertThat(call.marginType()).isEqualTo(MarginType.CROSSED);
        assertThat(call.marginBalance()).isEqualByComparingTo("4.5");
        await().atMost(Duration.ofSeconds(10)).until(() -> notices(trader).contains("Margin call"));
    }

    // ------------------------------------------------------------------------------------------
    // Amending a waiting LIMIT order (TR-25)
    // ------------------------------------------------------------------------------------------

    /**
     * Plan 5.7: a new price and a larger quantity are stored in place, the order waits again from the amendment, and
     * the copy the engine tracked before it never fills: only the amended order does, at its new price.
     */
    @Test
    void TR25_anAmendedOrder_waitsAtItsNewPrice_andTheOldCopyNeverFills() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        String id = id(place(trader, limit("BUY", "GTC", "98", "1")).andExpect(status().isOk()));
        Instant placed = Instant.now().minusSeconds(1);

        amend(trader, id, "BUY", "97", "2")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NEW"))
                .andExpect(jsonPath("$.price").value(numeric("97")))
                .andExpect(jsonPath("$.origQty").value(numeric("2")));

        Map<String, Object> row = orderRow(id);
        assertThat(row.get("amend_count")).isEqualTo(1);
        Instant amendedAt = ((Timestamp) row.get("amended_at")).toInstant();
        assertThat(matching.fill(
                        new RestingOrder(
                                UUID.fromString(id),
                                trader,
                                MarketType.FUTURES,
                                pair,
                                OrderSide.BUY,
                                new BigDecimal("98"),
                                placed),
                        Instant.now(),
                        FillSource.LIVE))
                .isFalse();
        assertThat(matching.fill(
                        new RestingOrder(
                                UUID.fromString(id),
                                trader,
                                MarketType.FUTURES,
                                pair,
                                OrderSide.BUY,
                                new BigDecimal("97"),
                                amendedAt),
                        Instant.now(),
                        FillSource.LIVE))
                .isTrue();
        assertThat(statusOf(id)).isEqualTo("FILLED");
        assertThat((BigDecimal) position(trader).get("quantity")).isEqualByComparingTo("2");
        assertThat((BigDecimal) position(trader).get("entry_price")).isEqualByComparingTo("97");
    }

    /** A smaller quantity at the same price keeps the order's place: the copy the engine tracks still fills it. */
    @Test
    void TR25_aSmallerQuantity_keepsTheOrdersPlace() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        String id = id(place(trader, limit("BUY", "GTC", "98", "2")).andExpect(status().isOk()));

        amend(trader, id, "BUY", "98", "1").andExpect(status().isOk());

        assertThat(orderRow(id).get("amended_at")).isNull();
        assertThat(matching.fill(
                        new RestingOrder(
                                UUID.fromString(id),
                                trader,
                                MarketType.FUTURES,
                                pair,
                                OrderSide.BUY,
                                new BigDecimal("98"),
                                Instant.now().minusSeconds(1)),
                        Instant.now(),
                        FillSource.LIVE))
                .isTrue();
        assertThat((BigDecimal) position(trader).get("quantity")).isEqualByComparingTo("1");
    }

    @Test
    void TR25_aNewPriceThatReachesTheBook_executesAsATaker() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        String id = id(place(trader, limit("BUY", "GTC", "98", "1")).andExpect(status().isOk()));

        amend(trader, id, "BUY", "100", "1")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FILLED"))
                .andExpect(jsonPath("$.avgPrice").value(numeric("100")));
        as(trader, get(FUTURES + "/userTrades").param("symbol", symbol), null)
                .andExpect(jsonPath("$[0].maker").value(false));
    }

    /**
     * Plan 5.7: the exchange cancels rather than amends a partly filled order asked for no more than it executed, and
     * a post-only order its new price would execute.
     */
    @Test
    void TR25_noMoreThanWhatExecuted_orAPostOnlyThatWouldTake_cancelsTheOrder() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "0.4"), level("100.5", "5")), List.of(level("99.9", "5")));
        String partly = id(place(trader, limit("BUY", "GTC", "100", "1"))
                .andExpect(jsonPath("$.status").value("PARTIALLY_FILLED")));
        String postOnly = id(place(trader, limit("BUY", "GTX", "99", "1")).andExpect(status().isOk()));

        amend(trader, partly, "BUY", "100", "0.4")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELED"))
                .andExpect(jsonPath("$.executedQty").value(numeric("0.4")));
        amend(trader, postOnly, "BUY", "100.5", "1")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELED"));
        assertThat((BigDecimal) position(trader).get("quantity")).isEqualByComparingTo("0.4");
    }

    /** A refused amendment leaves the order as it was. */
    @Test
    void TR25_refusals_leaveTheOrderAsItWas() throws Exception {
        UUID trader = trader(true);
        leverage(trader, 1);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        String id = id(place(trader, limit("BUY", "GTC", "98", "10")).andExpect(status().isOk()));

        amend(trader, id, "BUY", "98", "10")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAPER_ORDER_UNCHANGED"))
                .andExpect(jsonPath("$.binanceCode").value(-5027));
        amend(trader, id, "BUY", "97.05", "10")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PAPER_PRICE_FILTER"));
        amend(trader, id, "SELL", "97", "10")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.side").value("MSG15"));
        // 60 at 98, 1x: 5,880 of the 5,000.
        amend(trader, id, "BUY", "98", "60")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.binanceCode").value(-2019));
        Map<String, Object> row = orderRow(id);
        assertThat((BigDecimal) row.get("limit_price")).isEqualByComparingTo("98");
        assertThat((BigDecimal) row.get("orig_quantity")).isEqualByComparingTo("10");
        assertThat(row.get("amend_count")).isEqualTo(0);

        // The order's own margin is not counted against it: 4,900 of the 5,000.
        amend(trader, id, "BUY", "98", "50").andExpect(status().isOk());
        as(trader, delete(FUTURES + "/order").param("symbol", symbol).param("orderId", id), null)
                .andExpect(status().isOk());
        amend(trader, id, "BUY", "97", "50")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAPER_ORDER_NOT_OPEN"))
                .andExpect(jsonPath("$.binanceCode").value(-2011));
    }

    // ------------------------------------------------------------------------------------------
    // Calculator (TR-25)
    // ------------------------------------------------------------------------------------------

    @Test
    void TR25_calculator_pnlAndTargetPrice() throws Exception {
        UUID trader = trader(true);

        calculate(trader, "pnl", """
                        {"symbol": "%s", "side": "LONG", "leverage": 10, "entryPrice": "100", "exitPrice": "110",
                         "quantity": "1"}""".formatted(symbol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.initialMargin").value(numeric("10")))
                .andExpect(jsonPath("$.pnl").value(numeric("10")))
                .andExpect(jsonPath("$.roe").value(numeric("100")))
                .andExpect(jsonPath("$.maxPositionAtLeverage").value(numeric("3000000")));
        calculate(trader, "pnl", """
                        {"symbol": "%s", "side": "SHORT", "leverage": 10, "entryPrice": "100", "exitPrice": "110",
                         "quantity": "1"}""".formatted(symbol))
                .andExpect(jsonPath("$.pnl").value(numeric("-10")))
                .andExpect(jsonPath("$.roe").value(numeric("-100")));
        calculate(trader, "target", """
                        {"symbol": "%s", "side": "LONG", "leverage": 10, "entryPrice": "100", "roe": "50"}""".formatted(symbol))
                .andExpect(jsonPath("$.targetPrice").value(numeric("105")));
        calculate(trader, "target", """
                        {"symbol": "%s", "side": "SHORT", "leverage": 10, "entryPrice": "100", "roe": "50"}""".formatted(symbol))
                .andExpect(jsonPath("$.targetPrice").value(numeric("95")));
        // A long loses at most its margin: no price makes -1,000 % at 10x.
        calculate(trader, "target", """
                        {"symbol": "%s", "side": "LONG", "leverage": 10, "entryPrice": "100", "roe": "-1000"}""".formatted(symbol))
                .andExpect(jsonPath("$.targetPrice").value(numeric("0")));
    }

    @Test
    void TR25_calculator_liquidationMaxOpenAndOpenPrice() throws Exception {
        UUID trader = trader(true);

        // Isolated, margin = IM 10: LP = (10 − 100) / (1 × (0.004 − 1)) = 90.36…, rounded up to 90.4.
        calculate(trader, "liquidation", """
                        {"symbol": "%s", "side": "LONG", "marginType": "ISOLATED", "leverage": 10,
                         "entryPrice": "100", "quantity": "1"}""".formatted(symbol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.liquidationPrice").value(numeric("90.4")))
                .andExpect(jsonPath("$.walletBalance").value(numeric("10")));
        calculate(trader, "liquidation", """
                        {"symbol": "%s", "side": "LONG", "marginType": "CROSSED", "leverage": 10,
                         "entryPrice": "100", "quantity": "1"}""".formatted(symbol))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.walletBalance").value("MSG01"));
        // 125x allows 50,000: 501 at 100 is past it.
        calculate(trader, "liquidation", """
                        {"symbol": "%s", "side": "LONG", "marginType": "CROSSED", "leverage": 125,
                         "entryPrice": "100", "quantity": "501", "walletBalance": "1000"}""".formatted(symbol))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.binanceCode").value(-2027));

        // 1,000 at 10x: 100 long at 100; a short costed at 100.15 opens 99.850.
        calculate(trader, "maxOpen", """
                        {"symbol": "%s", "side": "LONG", "leverage": 10, "entryPrice": "100",
                         "walletBalance": "1000"}""".formatted(symbol))
                .andExpect(jsonPath("$.maxQuantity").value(numeric("100")))
                .andExpect(jsonPath("$.maxNotional").value(numeric("10000")));
        calculate(trader, "maxOpen", """
                        {"symbol": "%s", "side": "SHORT", "leverage": 10, "entryPrice": "100",
                         "walletBalance": "1000"}""".formatted(symbol))
                .andExpect(jsonPath("$.maxQuantity").value(numeric("99.85")));

        calculate(trader, "openPrice", """
                        {"symbol": "%s", "lots": [{"price": "100", "quantity": "1"},
                                                  {"price": "110", "quantity": "3"}]}""".formatted(symbol))
                .andExpect(jsonPath("$.openPrice").value(numeric("107.5")))
                .andExpect(jsonPath("$.quantity").value(numeric("4")));
        assertThat(orderCount(trader)).isZero();
    }

    @Test
    void D128_theCalculator_refusesALeverageAboveThePairs_onEveryPlan() throws Exception {
        String body = """
                {"symbol": "%s", "side": "LONG", "leverage": 126, "entryPrice": "100", "roe": "10"}""".formatted(symbol);

        calculate(trader(true), "target", body)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PAPER_LEVERAGE"))
                .andExpect(jsonPath("$.binanceCode").value(-4028));
        calculate(trader(false), "target", body)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PAPER_LEVERAGE"));
    }

    // ------------------------------------------------------------------------------------------
    // Risk warnings of the order form (TR-26)
    // ------------------------------------------------------------------------------------------

    /**
     * A CONSERVATIVE Trader (max 3x, 0.5 % per trade) at the default 20x cross: a long at 100 with its stop 11 % away
     * and a take profit of 5 (reward to risk 0.45, minimum 1.5). The cross wallet of 5,000 keeps it from any
     * liquidation price. Nothing is placed.
     */
    @Test
    void TR26_theFormsWarnings_comeTheMostSevereFirst_andNothingIsPlaced() throws Exception {
        UUID trader = trader(true);

        warnings(trader, """
                        {"symbol": "%s", "side": "BUY", "type": "LIMIT", "price": "100", "quantity": "1",
                         "stopLossPrice": "89", "takeProfitPrice": "105"}""".formatted(symbol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cost").value(numeric("5")))
                .andExpect(jsonPath("$.budget").value(numeric("5000")))
                .andExpect(jsonPath("$.liquidationPrice").value(numeric("0")))
                .andExpect(jsonPath("$.warnings[*].type").value(contains("HIGH_LEVERAGE", "LOW_RR", "WIDE_STOP_LOSS")))
                .andExpect(jsonPath("$.warnings[0].severity").value("WARNING"))
                .andExpect(jsonPath("$.warnings[2].severity").value("INFO"));
        assertThat(orderCount(trader)).isZero();
    }

    /**
     * Isolated 10x, 600 at 100: the cost of 6,000 is above the 5,000 the cross wallet has free, the liquidation price
     * of the position funded with it is 90.4, so a stop at 90 could never act, and its loss of 6,000 is far above
     * 0.5 % of the wallet.
     */
    @Test
    void TR26_aStopBeyondTheLiquidationPrice_andAnOrderTheMarginCannotPay_areBlocking() throws Exception {
        UUID trader = trader(true);
        isolated(trader, 10);

        warnings(trader, """
                        {"symbol": "%s", "side": "BUY", "type": "LIMIT", "price": "100", "quantity": "600",
                         "stopLossPrice": "90"}""".formatted(symbol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cost").value(numeric("6000")))
                .andExpect(jsonPath("$.liquidationPrice").value(numeric("90.4")))
                .andExpect(jsonPath("$.warnings[*].type")
                        .value(contains(
                                "INSUFFICIENT_MARGIN", "SL_BEYOND_LIQUIDATION", "HIGH_LEVERAGE", "OVERSIZED_POSITION")))
                .andExpect(jsonPath("$.warnings[0].severity").value("BLOCKING"));
    }

    @Test
    void TR26_aHighFundingRate_warnsTheSideThatPaysIt_andAnOrderThatOnlyReduces_raisesNothing() throws Exception {
        UUID trader = trader(true);
        leverage(trader, 3);
        prices.record(
                MarketType.FUTURES,
                new MarkPriceMessage(
                        symbol,
                        new BigDecimal("100"),
                        new BigDecimal("100"),
                        new BigDecimal("0.002"),
                        Instant.now().plus(Duration.ofHours(1)),
                        Instant.now().plusMillis(TICKS.incrementAndGet())));
        prices.flush();
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));

        warnings(trader, market("BUY", "1"))
                .andExpect(jsonPath("$.warnings[*].type").value(contains("HIGH_FUNDING_RATE")));
        warnings(trader, market("SELL", "1")).andExpect(jsonPath("$.warnings").isEmpty());

        place(trader, market("BUY", "1")).andExpect(status().isOk());
        warnings(trader, """
                        {"symbol": "%s", "side": "SELL", "type": "MARKET", "quantity": "1", "reduceOnly": true}""".formatted(symbol))
                .andExpect(jsonPath("$.cost").value(numeric("0")))
                .andExpect(jsonPath("$.warnings").isEmpty());
    }

    /**
     * An order that adds to a held position is judged on the position after it: isolated 10x, long 1 at 100 with 10 in
     * its wallet, one more at 100 brings 10 more, so 2 at 100 on 20 are liquidated at 90.4.
     */
    @Test
    void TR26_anOrderAddingToAPosition_isJudgedOnThePositionAfterIt() throws Exception {
        UUID trader = trader(true);
        isolated(trader, 10);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());

        warnings(trader, limit("BUY", "GTC", "100", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cost").value(numeric("10")))
                .andExpect(jsonPath("$.liquidationPrice").value(numeric("90.4")));
    }

    /**
     * In hedge mode the other side of the pair is one of the other cross positions the estimate counts; an order that
     * closes a side raises nothing.
     */
    @Test
    void TR26_inHedgeMode_theOtherSideCounts_andClosingASideRaisesNothing() throws Exception {
        UUID trader = trader(true);
        leverage(trader, 3);
        positionMode(trader, true).andExpect(status().isOk());
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, hedge("BUY", "LONG", "1")).andExpect(status().isOk());
        place(trader, hedge("SELL", "SHORT", "1")).andExpect(status().isOk());

        warnings(trader, hedge("BUY", "LONG", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.liquidationPrice").value(numeric("0")))
                .andExpect(jsonPath("$.warnings").isEmpty());
        warnings(trader, hedge("SELL", "LONG", "1"))
                .andExpect(jsonPath("$.cost").value(numeric("0")))
                .andExpect(jsonPath("$.warnings").isEmpty());
    }

    @Test
    void D128_theFormsWarnings_needAWellShapedOrder_onEveryPlan() throws Exception {
        warnings(trader(false), market("BUY", "1")).andExpect(status().isOk());
        warnings(trader(true), """
                        {"symbol": "%s", "side": "BUY", "type": "LIMIT", "quantity": "1"}""".formatted(symbol))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.price").value("MSG01"));
    }

    // ------------------------------------------------------------------------------------------
    // GTD orders and the commission (TR-44)
    // ------------------------------------------------------------------------------------------

    /**
     * Plan 5.1: a GTD order carries a date more than 600 seconds ahead and before the year 10000; no other time in
     * force takes one, nor does a conditional order. It waits as GTC and shows its date.
     */
    @Test
    void TR44_aGtdOrder_needsADateFarEnoughAhead_andWaitsWithIt() throws Exception {
        UUID trader = trader(true);
        Instant date = Instant.now().plus(Duration.ofHours(2)).truncatedTo(ChronoUnit.SECONDS);

        place(trader, gtd("98", null))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.goodTillDate").value("MSG01"));
        place(trader, gtd("98", Instant.now().plusSeconds(300)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.goodTillDate").value("MSG15"));
        place(trader, gtd("98", Instant.parse("+10000-01-01T00:00:00Z")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.goodTillDate").value("MSG15"));
        place(trader, """
                        {"symbol": "%s", "side": "BUY", "type": "LIMIT", "timeInForce": "GTC", "price": "98",
                         "quantity": "1", "goodTillDate": "%s"}""".formatted(symbol, date))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.goodTillDate").value("MSG15"));
        algo(trader, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "BUY", "type": "STOP", "price": "105",
                         "triggerPrice": "105", "quantity": "1", "timeInForce": "GTD"}""".formatted(symbol))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.timeInForce").value("MSG15"));

        place(trader, gtd("98", date))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NEW"))
                .andExpect(jsonPath("$.timeInForce").value("GTD"))
                .andExpect(jsonPath("$.goodTillDate").value(date.toString()));
    }

    /** Its date come, a GTD order expires; one that ended meanwhile is left alone. */
    @Test
    void TR44_aGtdOrderWhoseDateCame_expires() throws Exception {
        UUID trader = trader(true);
        String id = id(place(trader, gtd("98", Instant.now().plus(Duration.ofHours(2))))
                .andExpect(status().isOk()));
        sql.sql("update trade_order set good_till_date = ? where order_id = ?")
                .params(Timestamp.from(Instant.now().minusSeconds(1)), UUID.fromString(id))
                .update();
        Instant now = Instant.now();

        assertThat(futuresOrders.dueGoodTill(now)).contains(UUID.fromString(id));
        assertThat(futuresOrders.expireGoodTill(UUID.fromString(id), now)).isTrue();
        assertThat(futuresOrders.expireGoodTill(UUID.fromString(id), now)).isFalse();
        assertThat(futuresOrders.expireGoodTill(UUID.randomUUID(), now)).isFalse();

        as(trader, get(FUTURES + "/order").param("symbol", symbol).param("orderId", id), null)
                .andExpect(jsonPath("$.status").value("EXPIRED"))
                .andExpect(jsonPath("$.statusReason").value("GOOD_TILL_DATE"));
        assertThat(futuresOrders.dueGoodTill(now)).doesNotContain(UUID.fromString(id));
    }

    /** The rates the plan estimates with, for the TR-44 tests; set back after each test. */
    private void binanceRates() {
        settings.set("FUTURES_MAKER_FEE", "0.0002");
        settings.set("FUTURES_TAKER_FEE", "0.0005");
    }

    private List<Map<String, Object>> feeRows(UUID trader) {
        return sql.sql("""
                        select amount from wallet_ledger_entry
                         where user_id = ? and wallet_type = 'FUTURES' and entry_type = 'FEE'
                         order by created_at, entry_id""").param(trader).query().listOfRows();
    }

    private List<BigDecimal> fillFees(UUID trader) {
        return sql.sql("select fee_amount from order_fill where user_id = ? order by created_at, fill_id")
                .param(trader)
                .query(BigDecimal.class)
                .list();
    }

    /**
     * TR-44 I1-I3, cross: a taker buy of 2 at 100 pays 200 × 0.05 % = 0.1, a sale of 2 at 110 pays 0.11; each is a FEE
     * row, the fill's fee and the position's commission; the wallet is 5,000 − 0.1 + 20 − 0.11 and equals its ledger.
     */
    @Test
    void TR44_aCrossTrade_paysTheTakerFee_onEachFill() throws Exception {
        UUID trader = trader(true);
        binanceRates();
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));

        place(trader, market("BUY", "2")).andExpect(status().isOk());
        UUID positionId = (UUID) position(trader).get("position_id");
        assertThat((BigDecimal) position(trader).get("commission_amount")).isEqualByComparingTo("0.1");
        assertThat(wallet(trader)).isEqualByComparingTo("4999.9");

        depth(List.of(level("110.1", "5")), List.of(level("110", "5")));
        place(trader, market("SELL", "2")).andExpect(status().isOk());

        assertThat(openPositions(trader)).isZero();
        assertThat(fillFees(trader))
                .usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("0.1"), new BigDecimal("0.11"));
        assertThat(feeRows(trader))
                .extracting(row -> ((BigDecimal) row.get("amount")).stripTrailingZeros())
                .containsExactly(new BigDecimal("-0.1"), new BigDecimal("-0.11"));
        assertThat(sql.sql("select commission_amount from futures_position where position_id = ?")
                        .param(positionId)
                        .query(BigDecimal.class)
                        .single())
                .isEqualByComparingTo("0.21");
        assertThat(wallet(trader)).isEqualByComparingTo("5019.79");
        assertThat(ledgerSum(trader)).isEqualByComparingTo(wallet(trader));
    }

    /**
     * TR-44 I3-I4, isolated, branch RELEASE: 2 at 100 at 10x take 20 of margin into the isolated wallet and 0.1 of fee
     * from the cross wallet; closed at 95 the loss 10 and the fee 0.095 come out of the released 20, and the cross
     * wallet gets 9.905 back.
     */
    @Test
    void TR44_anIsolatedClose_countsItsFeeInTheClosingEvent() throws Exception {
        UUID trader = trader(true);
        binanceRates();
        isolated(trader, 10);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));

        place(trader, market("BUY", "2")).andExpect(status().isOk());
        assertThat((BigDecimal) position(trader).get("isolated_wallet_amount")).isEqualByComparingTo("20");
        assertThat(wallet(trader)).isEqualByComparingTo("4999.9");

        depth(List.of(level("95.1", "5")), List.of(level("95", "5")));
        place(trader, market("SELL", "2")).andExpect(status().isOk());

        assertThat(openPositions(trader)).isZero();
        // 4,999.9 − 10 − 190 × 0.0005 (0.095).
        assertThat(wallet(trader)).isEqualByComparingTo("4989.805");
        assertThat(ledgerSum(trader)).isEqualByComparingTo(wallet(trader));
    }

    /**
     * TR-44 I4, isolated, branch INSURANCE: closed at 89 the loss 22 and the fee 0.089 are beyond the 20 of margin; the
     * position loses exactly its isolated wallet, and the 2.089 beyond it is an insurance cover, not the cross
     * wallet's.
     */
    @Test
    void TR44_aFeeBeyondTheIsolatedWallet_isCovered_andNeverReachesTheCrossWallet() throws Exception {
        UUID trader = trader(true);
        binanceRates();
        isolated(trader, 10);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "2")).andExpect(status().isOk());

        depth(List.of(level("89.1", "5")), List.of(level("89", "5")));
        place(trader, market("SELL", "2")).andExpect(status().isOk());

        assertThat(openPositions(trader)).isZero();
        assertThat(wallet(trader)).as("4,999.9 less the isolated 20").isEqualByComparingTo("4979.9");
        assertThat(sql.sql("""
                        select sum(amount) from wallet_ledger_entry
                         where user_id = ? and entry_type = 'INSURANCE_COVER'""").param(trader).query(BigDecimal.class).single()).isEqualByComparingTo("2.089");
        assertThat(ledgerSum(trader)).isEqualByComparingTo(wallet(trader));
    }

    /**
     * TR-44 I3: an isolated fill must find its margin and its fee in the cross wallet's free cash. 50 at 100 at 1x is
     * a margin of 5,000, the whole wallet, and the fee of 2.5 does not fit: nothing is opened and nothing is paid.
     */
    @Test
    void TR44_anIsolatedFill_whoseMarginAndFeeDoNotFit_opensNothing() throws Exception {
        UUID trader = trader(true);
        binanceRates();
        isolated(trader, 1);
        depth(List.of(level("100", "60")), List.of(level("99.9", "60")));

        place(trader, market("BUY", "50"));

        assertThat(openPositions(trader)).isZero();
        assertThat(feeRows(trader)).isEmpty();
        assertThat(wallet(trader)).isEqualByComparingTo("5000");
    }

    @Test
    void TR44_theCommissionRate_isTheConfiguredOne() throws Exception {
        UUID trader = trader(true);
        binanceRates();

        as(trader, get(FUTURES + "/commissionRate").param("symbol", symbol), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.symbol").value(symbol))
                .andExpect(jsonPath("$.makerCommissionRate").value(numeric("0.0002")))
                .andExpect(jsonPath("$.takerCommissionRate").value(numeric("0.0005")));
    }

    /**
     * TR-39 (plan 10.4): the stored Futures bounds refuse a LIMIT order above LOT_SIZE's maxQty or below PRICE_FILTER's
     * minPrice, and a MARKET order above MARKET_LOT_SIZE's maxQty, never rounding them.
     */
    @Test
    void TR39_theFuturesPriceAndQuantityBounds_areChecked() throws Exception {
        sql.sql("""
                        update crypto_pair set futures_min_price = 1, futures_max_qty = 10, futures_market_max_qty = 2
                         where pair_id = ?""").param(pair).update();
        UUID trader = trader(true);
        depth(List.of(level("100", "50")), List.of(level("99.9", "50")));

        place(trader, limit("BUY", "GTC", "99", "11"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PAPER_LOT_SIZE"));
        place(trader, limit("BUY", "GTC", "0.5", "11"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PAPER_PRICE_FILTER"));
        place(trader, market("BUY", "3"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PAPER_MARKET_LOT_SIZE"));
        place(trader, market("BUY", "2")).andExpect(status().isOk());
        assertThat(orderCount(trader)).isEqualTo(1);
    }

    // ------------------------------------------------------------------------------------------
    // A pair taken out of service (TR-46)
    // ------------------------------------------------------------------------------------------

    /**
     * Plan 9.7: the pair's waiting order and conditional order are cancelled with PAIR_NOT_TRADING, then the isolated
     * long of 1 at 100 is closed at the mark of 102 by the system: +2 realised, its wallet released, closed as SYSTEM.
     * Run again, it does nothing.
     */
    @Test
    void TR46_aPairOutOfService_cancelsItsOrders_andClosesItsPositionsAtTheMark() throws Exception {
        UUID trader = trader(true);
        isolated(trader, 10);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        String waiting = id(place(trader, limit("BUY", "GTC", "90", "1")).andExpect(status().isOk()));
        String stop = algoId(algo(trader, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "SELL", "type": "STOP_MARKET",
                         "triggerPrice": "90", "closePosition": true, "workingType": "MARK_PRICE"}""".formatted(symbol)).andExpect(status().isOk()));
        mark("102");
        closedEvents.clear();

        assertThat(pairStop.pairsInUse()).contains(pair);
        assertThat(pairStop.accountsOn(pair)).containsExactly(trader);
        assertThat(pairStop.outOfService(pair)).isFalse();
        assertThat(pairStop.outOfService(UUID.randomUUID())).isTrue();
        assertThat(pairStop.stop(trader, pair)).isEqualTo(3);
        assertThat(pairStop.stop(trader, pair)).isZero();

        for (String orderId : List.of(waiting, stop)) {
            assertThat(sql.sql("select order_status || ':' || status_reason from trade_order where order_id = ?")
                            .param(UUID.fromString(orderId))
                            .query(String.class)
                            .single())
                    .isEqualTo("CANCELED:PAIR_NOT_TRADING");
        }
        Map<String, Object> closed = sql.sql("select * from futures_position where user_id = ?")
                .param(trader)
                .query()
                .singleRow();
        assertThat(closed.get("position_status")).isEqualTo("CLOSED");
        assertThat(closed.get("close_reason")).isEqualTo("SYSTEM");
        assertThat((BigDecimal) closed.get("close_avg_price")).isEqualByComparingTo("102");
        assertThat(wallet(trader)).isEqualByComparingTo("5002");
        assertThat(ledgerSum(trader)).isEqualByComparingTo(wallet(trader));
        assertThat(closedEvents.stream(PaperPositionClosed.class))
                .singleElement()
                .satisfies(event -> assertThat(event.closeReason()).isEqualTo("SYSTEM"));
        assertThat(pairStop.accountsOn(pair)).isEmpty();
    }

    /** In hedge mode both sides are closed, each by its closing side. */
    @Test
    void TR46_inHedgeMode_bothSidesAreClosed() throws Exception {
        UUID trader = trader(true);
        positionMode(trader, true).andExpect(status().isOk());
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, hedge("BUY", "LONG", "1")).andExpect(status().isOk());
        place(trader, hedge("SELL", "SHORT", "1")).andExpect(status().isOk());

        assertThat(pairStop.stop(trader, pair)).isEqualTo(2);

        assertThat(openPositions(trader)).isZero();
    }

    /** With no mark in the cache, the positions are closed at the latest stored mark, after the cancels. */
    @Test
    void TR46_withoutACachedMark_closesAtTheLatestStoredMark() throws Exception {
        UUID trader = trader(true);
        isolated(trader, 10);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        String waiting = id(place(trader, limit("BUY", "GTC", "90", "1")).andExpect(status().isOk()));
        storedMark(Duration.ofMinutes(2), "98");
        storedMark(Duration.ofMinutes(1), "101");
        redis.delete("px:FUTURES:" + symbol);

        assertThat(pairStop.stop(trader, pair)).isEqualTo(2);

        assertThat(orderStatus(waiting)).isEqualTo("CANCELED:PAIR_NOT_TRADING");
        Map<String, Object> closed = sql.sql("select * from futures_position where user_id = ?")
                .param(trader)
                .query()
                .singleRow();
        assertThat(closed.get("position_status")).isEqualTo("CLOSED");
        assertThat(closed.get("close_reason")).isEqualTo("SYSTEM");
        assertThat((BigDecimal) closed.get("close_avg_price")).isEqualByComparingTo("101");
        assertThat(wallet(trader)).isEqualByComparingTo("5001");
    }

    /** With no mark at all, the cancels still commit and the positions stay open; run again, nothing more ends. */
    @Test
    void TR46_withoutAnyMark_cancelsTheOrders_andKeepsThePositionsOpen() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        String waiting = id(place(trader, limit("BUY", "GTC", "90", "1")).andExpect(status().isOk()));
        redis.delete("px:FUTURES:" + symbol);

        assertThat(pairStop.stop(trader, pair)).isOne();
        assertThat(pairStop.stop(trader, pair)).isZero();

        assertThat(orderStatus(waiting)).isEqualTo("CANCELED:PAIR_NOT_TRADING");
        assertThat(openPositions(trader)).isOne();
        assertThat(pairStop.accountsOn(pair)).containsExactly(trader);
    }

    /** A minute mark price snapshot of the test pair, stored as NSF-03 stores it. */
    private void storedMark(Duration ago, String mark) {
        sql.sql("""
                        insert into futures_market_data (pair_id, snapshot_time, mark_price)
                        values (?, ?, ?)""")
                .params(pair, Timestamp.from(Instant.now().minus(ago)), new BigDecimal(mark))
                .update();
    }

    private String orderStatus(String orderId) {
        return sql.sql("select order_status || ':' || status_reason from trade_order where order_id = ?")
                .param(UUID.fromString(orderId))
                .query(String.class)
                .single();
    }

    private String gtd(String price, Instant date) {
        return """
                {"symbol": "%s", "side": "BUY", "type": "LIMIT", "timeInForce": "GTD", "price": "%s",
                 "quantity": "1"%s}""".formatted(symbol, price, date == null ? "" : ", \"goodTillDate\": \"" + date + "\"");
    }

    // ------------------------------------------------------------------------------------------
    // Warnings of held positions, and the close event (TR-27)
    // ------------------------------------------------------------------------------------------

    /** A position held past the 5-minute grace without a stop loss is warned once; one with a stop never is. */
    @Test
    void TR27_aPositionHeldWithoutAStopLoss_isWarnedOnce() throws Exception {
        UUID bare = trader(true);
        UUID covered = trader(true);
        depth(List.of(level("100", "50")), List.of(level("99.9", "50")));
        place(bare, market("BUY", "1")).andExpect(status().isOk());
        place(covered, market("BUY", "1")).andExpect(status().isOk());
        algo(covered, """
                        {"algoType": "CONDITIONAL", "symbol": "%s", "side": "SELL", "type": "STOP_MARKET",
                         "triggerPrice": "90", "closePosition": true, "workingType": "MARK_PRICE"}""".formatted(symbol)).andExpect(status().isOk());

        assertThat(positionWarnings.warn(bare, Instant.now())).isZero();
        Instant later = Instant.now().plus(Duration.ofMinutes(6));
        assertThat(positionWarnings.warn(bare, later)).isEqualTo(1);
        assertThat(positionWarnings.warn(bare, later.plusSeconds(60))).isZero();
        assertThat(positionWarnings.warn(covered, later)).isZero();
        assertThat(positionWarnings.holders()).contains(bare, covered);
        await().atMost(Duration.ofSeconds(10)).until(() -> notices(bare).contains("No stop loss"));
    }

    /**
     * Isolated 10x, long 1 at 100: liquidated at 90.4. At a mark of 94 the room left is 3.6 of 94, 3.8 %, within 5 %:
     * warned, then not again before the 30-minute cooldown.
     */
    @Test
    void TR27_aPositionNearItsLiquidationPrice_isWarned_atMostOncePerCooldown() throws Exception {
        UUID trader = trader(true);
        isolated(trader, 10);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        Instant now = Instant.now();

        assertThat(positionWarnings.warn(trader, now)).isZero();
        mark("94");
        assertThat(positionWarnings.warn(trader, now)).isEqualTo(1);
        assertThat(positionWarnings.warn(trader, now.plus(Duration.ofMinutes(1))))
                .isZero();
        await().atMost(Duration.ofSeconds(10)).until(() -> notices(trader).contains("Near liquidation"));
    }

    @Test
    void TR27_aPositionClosed_isPublished_withHowItClosed() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        place(trader, market("BUY", "1")).andExpect(status().isOk());
        String positionId = position(trader).get("position_id").toString();
        closedEvents.clear();

        place(trader, market("SELL", "1")).andExpect(status().isOk());

        assertThat(closedEvents.stream(PaperPositionClosed.class))
                .singleElement()
                .satisfies(closed -> {
                    assertThat(closed.positionId()).hasToString(positionId);
                    assertThat(closed.closeReason()).isEqualTo("MANUAL");
                    // Bought at 100, sold at 99.9.
                    assertThat(closed.realizedPnl()).isEqualByComparingTo("-0.1");
                });
    }

    private ResultActions warnings(UUID trader, String body) throws Exception {
        return as(trader, post(FUTURES + "/order/warnings"), body);
    }

    private ResultActions amend(UUID trader, String orderId, String side, String price, String quantity)
            throws Exception {
        return as(trader, put(FUTURES + "/order"), """
                {"symbol": "%s", "orderId": "%s", "side": "%s", "price": "%s",
                 "quantity": "%s"}""".formatted(symbol, orderId, side, price, quantity));
    }

    private ResultActions calculate(UUID trader, String tab, String body) throws Exception {
        return as(trader, post(FUTURES + "/calculator/" + tab), body);
    }

    private Map<String, Object> orderRow(String orderId) {
        return sql.sql("select * from trade_order where order_id = ?")
                .param(UUID.fromString(orderId))
                .query()
                .singleRow();
    }

    /** The Futures risk notices (TR-43); the order notices of TR-29, which open an order, are left out. */
    private List<String> notices(UUID trader) {
        return sql.sql("""
                        select title from notification
                         where user_id = ? and notification_type = 'FUTURES'
                           and coalesce(reference_type, '') <> 'PAPER_ORDER'""").param(trader).query(String.class).list();
    }

    private ResultActions positionMode(UUID trader, boolean dual) throws Exception {
        return as(trader, post(FUTURES + "/positionSide/dual"), """
                {"dualSidePosition": %s}""".formatted(dual));
    }

    private String hedge(String side, String positionSide, String quantity) {
        return """
                {"symbol": "%s", "side": "%s", "positionSide": "%s", "type": "MARKET", "quantity": "%s"}""".formatted(symbol, side, positionSide, quantity);
    }

    // ------------------------------------------------------------------------------------------
    // TR-31: races. Invariants: (1) a waiting order is either filled or cancelled, never both and never neither; (2)
    // one client order id is one order however many requests carry it at once; (3) two closes of one position close
    // it once and never open the other side; (4) after each race the ledger adds up to every balance and no balance
    // is negative (PaperLedgerInvariant).

    /** TR-31: a cancel and a fill of the same waiting Futures order at once: exactly one wins, every time. */
    @Test
    void TR31_aCancelAndAFillOfTheSameFuturesOrder_atOnce_exactlyOneWins() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        int fills = 0;
        try {
            for (int i = 0; i < 30; i++) {
                String id = id(place(trader, limit("BUY", "GTC", "98", "0.1")).andExpect(status().isOk()));
                RestingOrder resting = new RestingOrder(
                        UUID.fromString(id),
                        trader,
                        MarketType.FUTURES,
                        pair,
                        OrderSide.BUY,
                        new BigDecimal("98"),
                        Instant.now().minusSeconds(1));
                CyclicBarrier start = new CyclicBarrier(2);
                Future<Integer> cancel = pool.submit(() -> {
                    start.await();
                    return as(
                                    trader,
                                    delete(FUTURES + "/order")
                                            .param("symbol", symbol)
                                            .param("orderId", id),
                                    null)
                            .andReturn()
                            .getResponse()
                            .getStatus();
                });
                Future<Boolean> fill = pool.submit(() -> {
                    start.await();
                    return matching.fill(resting, Instant.now(), FillSource.LIVE);
                });
                boolean filled = fill.get(30, TimeUnit.SECONDS);
                int cancelled = cancel.get(30, TimeUnit.SECONDS);

                assertThat(filled)
                        .as("iteration %s: the cancel answered %s", i, cancelled)
                        .isEqualTo(cancelled != 200);
                assertThat(sql.sql("select order_status from trade_order where order_id = ?")
                                .param(UUID.fromString(id))
                                .query(String.class)
                                .single())
                        .isEqualTo(filled ? "FILLED" : "CANCELED");
                fills += filled ? 1 : 0;
                PaperLedgerInvariant.assertHolds(sql, trader);
            }
        } finally {
            pool.shutdownNow();
        }
        if (fills > 0) {
            assertThat((BigDecimal) position(trader).get("quantity"))
                    .isEqualByComparingTo(new BigDecimal("0.1").multiply(BigDecimal.valueOf(fills)));
        } else {
            assertThat(openPositions(trader)).isZero();
        }
    }

    /** TR-31: one newClientOrderId sent twice at once, as a double click does, places one order, answered to both. */
    @Test
    void TR31_theSameClientOrderId_twiceAtOnce_isOneOrder() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "5")), List.of(level("99.9", "5")));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 10; i++) {
                String body = """
                        {"symbol": "%s", "side": "BUY", "type": "LIMIT", "timeInForce": "GTC", "price": "95",
                         "quantity": "0.1", "newClientOrderId": "dbl-%d"}""".formatted(symbol, i);
                CyclicBarrier start = new CyclicBarrier(2);
                List<Future<String>> answers = new ArrayList<>();
                for (int n = 0; n < 2; n++) {
                    answers.add(pool.submit(() -> {
                        start.await();
                        return place(trader, body)
                                .andExpect(status().isOk())
                                .andReturn()
                                .getResponse()
                                .getContentAsString();
                    }));
                }
                String first = JsonPath.read(answers.get(0).get(30, TimeUnit.SECONDS), "$.orderId");
                String second = JsonPath.read(answers.get(1).get(30, TimeUnit.SECONDS), "$.orderId");

                assertThat(second).as("iteration %s", i).isEqualTo(first);
                assertThat(sql.sql("select count(*) from trade_order where user_id = ? and client_order_id = ?")
                                .params(trader, "dbl-" + i)
                                .query(Long.class)
                                .single())
                        .isEqualTo(1);
            }
            PaperLedgerInvariant.assertHolds(sql, trader);
        } finally {
            pool.shutdownNow();
        }
    }

    /** TR-31: two market closes of one position at once close it once; the other side is never opened. */
    @Test
    void TR31_twoClosesOfOnePositionAtOnce_closeItOnce() throws Exception {
        UUID trader = trader(true);
        depth(List.of(level("100", "50")), List.of(level("99.9", "50")));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 10; i++) {
                place(trader, market("BUY", "1")).andExpect(status().isOk());
                CyclicBarrier start = new CyclicBarrier(2);
                List<Future<Integer>> closes = new ArrayList<>();
                for (int n = 0; n < 2; n++) {
                    closes.add(pool.submit(() -> {
                        start.await();
                        return close(trader, """
                                        {"symbol": "%s", "type": "MARKET"}""".formatted(symbol))
                                .andReturn()
                                .getResponse()
                                .getStatus();
                    }));
                }
                int a = closes.get(0).get(30, TimeUnit.SECONDS);
                int b = closes.get(1).get(30, TimeUnit.SECONDS);

                assertThat(List.of(a, b)).as("iteration %s", i).contains(200);
                assertThat(openPositions(trader))
                        .as("iteration %s: %s and %s", i, a, b)
                        .isZero();
                assertThat(sql.sql("select count(*) from futures_position where user_id = ? and direction = 'SHORT'")
                                .param(trader)
                                .query(Long.class)
                                .single())
                        .as("a close never opens a short")
                        .isZero();
                PaperLedgerInvariant.assertHolds(sql, trader);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private String market(String side, String quantity) {
        return """
                {"symbol": "%s", "side": "%s", "type": "MARKET", "quantity": "%s"}""".formatted(symbol, side, quantity);
    }

    private String limit(String side, String timeInForce, String price, String quantity) {
        return """
                {"symbol": "%s", "side": "%s", "type": "LIMIT", "timeInForce": "%s", "price": "%s",
                 "quantity": "%s"}""".formatted(symbol, side, timeInForce, price, quantity);
    }

    private ResultActions place(UUID trader, String body) throws Exception {
        return as(trader, post(FUTURES + "/order"), body);
    }

    private ResultActions positionMargin(UUID trader, String amount, int type) throws Exception {
        return as(trader, post(FUTURES + "/positionMargin"), """
                {"symbol": "%s", "amount": "%s", "type": %d}""".formatted(symbol, amount, type));
    }

    private ResultActions close(UUID trader, String body) throws Exception {
        return as(trader, post(FUTURES + "/closePosition"), body);
    }

    private void leverage(UUID trader, int leverage) throws Exception {
        leverage(trader, leverage, status().isOk());
    }

    private void leverage(UUID trader, int leverage, ResultMatcher expected) throws Exception {
        as(trader, post(FUTURES + "/leverage"), """
                        {"symbol": "%s", "leverage": %d}""".formatted(symbol, leverage)).andExpect(expected);
    }

    private void isolated(UUID trader, int leverage) throws Exception {
        leverage(trader, leverage);
        as(trader, post(FUTURES + "/marginType"), """
                        {"symbol": "%s", "marginType": "ISOLATED"}""".formatted(symbol)).andExpect(status().isOk());
    }

    private static String id(ResultActions placed) throws Exception {
        String body = placed.andReturn().getResponse().getContentAsString();
        return body.contains("\"orderId\"") ? JsonPath.read(body, "$.orderId") : null;
    }

    private Map<String, Object> position(UUID trader) {
        return sql.sql("select * from futures_position where user_id = ? and position_status = 'OPEN'")
                .param(trader)
                .query()
                .singleRow();
    }

    private long openPositions(UUID trader) {
        return sql.sql("select count(*) from futures_position where user_id = ? and position_status = 'OPEN'")
                .param(trader)
                .query(Long.class)
                .single();
    }

    private String statusOf(String orderId) {
        return sql.sql("select order_status from trade_order where order_id = ?")
                .param(UUID.fromString(orderId))
                .query(String.class)
                .single();
    }

    private long orderCount(UUID trader) {
        return sql.sql("select count(*) from trade_order where user_id = ?")
                .param(trader)
                .query(Long.class)
                .single();
    }

    private BigDecimal wallet(UUID trader) {
        return sql.sql("""
                        select b.free_amount from wallet_balance b join coin c on c.coin_id = b.coin_id
                         where b.user_id = ? and b.wallet_type = 'FUTURES' and c.symbol = 'USDT'""").param(trader).query(BigDecimal.class).single();
    }

    private BigDecimal ledgerSum(UUID trader) {
        return sql.sql("select sum(amount) from wallet_ledger_entry where user_id = ? and wallet_type = 'FUTURES'")
                .param(trader)
                .query(BigDecimal.class)
                .single();
    }

    private void bracket(int number, String floor, String cap, int leverage, String mmr, String cum) {
        sql.sql("""
                        insert into leverage_bracket (pair_id, bracket_no, notional_floor, notional_cap, max_leverage,
                                                      maintenance_margin_rate, maintenance_amount, updated_at)
                        values (?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(
                        pair,
                        number,
                        new BigDecimal(floor),
                        new BigDecimal(cap),
                        leverage,
                        new BigDecimal(mmr),
                        new BigDecimal(cum),
                        Timestamp.from(Instant.now()))
                .update();
    }

    /** Streams a Futures mark price of the test pair into the price cache, newer than every earlier one. */
    private void mark(String mark) {
        BigDecimal value = new BigDecimal(mark);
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

    /** A Futures depth20 snapshot of the test pair, newer than every earlier one. */
    private void depth(List<PriceLevel> asks, List<PriceLevel> bids) {
        trading.recordDepth(
                new OrderBookDepth(MarketType.FUTURES, pair, TICKS.incrementAndGet(), bids, asks, Instant.now()));
    }

    /** A decimal of a response, written as a string (D-51), equal in value to {@code expected}. */
    private static Matcher<Object> numeric(String expected) {
        return new CustomMatcher<>("a decimal equal to " + expected) {
            @Override
            public boolean matches(Object actual) {
                return actual != null && new BigDecimal(actual.toString()).compareTo(new BigDecimal(expected)) == 0;
            }
        };
    }

    private static PriceLevel level(String price, String quantity) {
        return new PriceLevel(new BigDecimal(price), new BigDecimal(quantity));
    }

    /** A Trader with an opened paper account, on the PRO plan when {@code futures}. */
    private UUID trader(boolean futures) throws Exception {
        UUID id = UUID.randomUUID();
        Timestamp now = Timestamp.from(Instant.now());
        sql.sql("""
                        insert into user_account (user_id, email, password_hash, role, account_status, created_at,
                                                  updated_at)
                        values (?, ?, 'x', 'TRADER', 'ACTIVE', ?, ?)""").params(id, id + "@tr15.invalid", now, now).update();
        traders.add(id);
        if (futures) {
            subscribeToPro(id);
        }
        as(id, post("/api/v1/paper/account"), null).andExpect(status().isCreated());
        return id;
    }

    private void subscribeToPro(UUID trader) {
        Instant start = Instant.now().minus(Duration.ofDays(1));
        UUID order = UUID.randomUUID();
        sql.sql("""
                        insert into subscription_order (order_id, user_id, package_id, order_code, amount, currency,
                                                        payment_gateway, order_status, created_at, paid_at, expires_at,
                                                        updated_at)
                        values (?, ?, ?, ?, 1, 'VND', 'VNPAY', 'PAID', ?, ?, ?, ?)""")
                .params(
                        order,
                        trader,
                        PRO_PACKAGE,
                        "TR15-" + order,
                        Timestamp.from(start),
                        Timestamp.from(start),
                        Timestamp.from(start.plusSeconds(900)),
                        Timestamp.from(start))
                .update();
        sql.sql("""
                        insert into user_subscription (subscription_id, order_id, start_at, end_at,
                                                       subscription_status, created_at, updated_at)
                        values (?, ?, ?, ?, 'ACTIVE', ?, ?)""")
                .params(
                        UUID.randomUUID(),
                        order,
                        Timestamp.from(start),
                        Timestamp.from(start.plus(Duration.ofDays(30))),
                        Timestamp.from(start),
                        Timestamp.from(start))
                .update();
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
