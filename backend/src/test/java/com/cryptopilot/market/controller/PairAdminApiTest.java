package com.cryptopilot.market.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cryptopilot.auth.config.JwtConfig;
import com.cryptopilot.common.exception.BusinessException;
import com.cryptopilot.market.LeverageTier;
import com.cryptopilot.market.MarketApi;
import com.cryptopilot.market.MarketTestData;
import com.cryptopilot.market.client.BinanceRestClient;
import com.cryptopilot.market.client.ExchangeSymbol;
import com.cryptopilot.market.event.PairMarketEnabled;
import com.cryptopilot.market.event.PairRegistered;
import com.cryptopilot.market.job.CandleBackfillJob;
import com.cryptopilot.market.job.MarketStreamSupervisor;
import com.cryptopilot.market.model.enums.MarketType;
import com.cryptopilot.market.service.PairAdminService;
import com.cryptopilot.support.InAppNotifications;
import com.cryptopilot.support.TestcontainersConfig;
import com.cryptopilot.user.model.enums.UserRole;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * SCR-37 and SCR-38: the pairs an administrator adds, switches and orders, BR-59 on the way out of service, and the
 * leverage brackets with their checks. The exchange is a mock, so adding a pair reads a fixed list.
 *
 * <p>Rule: UC-45, UC-46; BR-07, BR-26, BR-27, BR-57, BR-59.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
@RecordApplicationEvents
class PairAdminApiTest {

    private static final String PAIRS = "/api/v1/admin/pairs";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcClient sql;

    @Autowired
    private JwtEncoder jwtEncoder;

    @Autowired
    private MarketApi marketApi;

    @Autowired
    private PairAdminService pairAdmin;

    @MockitoBean
    private BinanceRestClient exchange;

    @Autowired
    private ApplicationEvents events;

    @MockitoSpyBean
    private MarketStreamSupervisor streams;

    @MockitoSpyBean
    private CandleBackfillJob backfill;

    private final List<UUID> accounts = new ArrayList<>();
    private final List<UUID> pairs = new ArrayList<>();
    private final List<String> removeAfter = new ArrayList<>();
    private MarketTestData market;
    private String base;
    private UUID admin;
    private UUID trader;

    @BeforeEach
    void setUp() {
        market = new MarketTestData(sql, Instant.now());
        base = "PA" + Long.toString(System.nanoTime() % 1_000_000_000L, 36).toUpperCase();
        admin = account(UserRole.ADMIN);
        trader = account(UserRole.TRADER);
    }

    @AfterEach
    void removeRows() {
        for (UUID pair : pairs) {
            sql.sql("delete from trading_journal where pair_id = ?").param(pair).update();
            sql.sql("delete from trade_order where pair_id = ?").param(pair).update();
            sql.sql("delete from futures_position where pair_id = ?")
                    .param(pair)
                    .update();
            sql.sql("delete from trading_plan where pair_id = ?").param(pair).update();
            sql.sql("delete from leverage_bracket where pair_id = ?")
                    .param(pair)
                    .update();
        }
        sql.sql("delete from audit_log where user_id = ?").param(admin).update();
        InAppNotifications.remove(sql, accounts);
        for (UUID pair : pairs) {
            market.remove(pair);
        }
        sql.sql("delete from crypto_pair where symbol like ?").param(base + "%").update();
        removeAfter.add(base);
        for (String coin : removeAfter) {
            sql.sql("delete from coin where symbol = ? and not exists (select 1 from crypto_pair p"
                            + " where p.base_coin_id = coin.coin_id or p.quote_coin_id = coin.coin_id)")
                    .param(coin)
                    .update();
        }
        for (UUID account : accounts) {
            sql.sql("delete from user_account where user_id = ?").param(account).update();
        }
    }

    @Test
    void UC45_theListIsForAdministrators_andShowsTheExchangeStatus() throws Exception {
        UUID pair = pair(false, false, "TRADING", "NOT_TRADING");

        as(admin, get(PAIRS + "?q=" + base))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].pairId").value(pair.toString()))
                .andExpect(jsonPath("$[0].status").value("INACTIVE"))
                .andExpect(jsonPath("$[0].spot.exchangeStatus").value("TRADING"))
                .andExpect(jsonPath("$[0].futures.exchangeStatus").value("NOT_TRADING"))
                .andExpect(jsonPath("$[0].bracketCount").value(0));
        as(trader, get(PAIRS)).andExpect(status().isForbidden());
        mvc.perform(get(PAIRS)).andExpect(status().isUnauthorized());
    }

    @Test
    void UC45_anAdministratorSwitchesAMarketOn_setsTheLeverage_andIsAudited() throws Exception {
        UUID pair = pair(false, false, "TRADING", "TRADING");
        filters(pair);

        update(pair, "ACTIVE", true, true, null, 3)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.maxLeverage").value("MSG01"));
        update(pair, "ACTIVE", true, true, 50, 3)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.spotEnabled").value(true))
                .andExpect(jsonPath("$.futuresEnabled").value(true))
                .andExpect(jsonPath("$.maxLeverage").value(50))
                .andExpect(jsonPath("$.displayOrder").value(3));

        assertThat(sql.sql("select count(*) from audit_log where user_id = ? and action_code = 'CONFIGURATION_CHANGED'"
                                + " and entity_type = 'CRYPTO_PAIR' and entity_id = ?")
                        .params(admin, pair)
                        .query(Long.class)
                        .single())
                .isEqualTo(1);
        update(pair, "ACTIVE", true, false, 50, 3)
                .andExpect(jsonPath("$.futuresEnabled").value(false))
                .andExpect(jsonPath("$.maxLeverage").doesNotExist());
    }

    /**
     * A market brought into service is announced once, after the change commits, so its streams and candles follow at
     * once; a change that keeps it in service, takes it out, or is refused announces nothing.
     */
    @Test
    void UC45_aMarketSwitchedOn_isAnnouncedOnce_andNothingElseIs() throws Exception {
        UUID pair = pair(false, false, "TRADING", "TRADING");
        filters(pair);

        update(pair, "INACTIVE", true, false, null, 1)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.spotEnabled").value(false))
                .andExpect(jsonPath("$.futuresEnabled").value(false));
        assertThat(events.stream(PairMarketEnabled.class))
                .as("inactive: not in service")
                .isEmpty();

        update(pair, "ACTIVE", true, false, null, 1).andExpect(status().isOk());
        assertThat(events.stream(PairMarketEnabled.class)).singleElement().satisfies(event -> {
            assertThat(event.pairId()).isEqualTo(pair);
            assertThat(event.market()).isEqualTo(MarketType.SPOT);
        });
        // Both listeners hear it; they act after the commit, on the scheduler (MarketStreamSupervisorTest).
        verify(streams, timeout(5_000)).onPairMarketEnabled(any(PairMarketEnabled.class));
        verify(backfill, timeout(5_000)).onPairMarketEnabled(any(PairMarketEnabled.class));

        events.clear();
        update(pair, "ACTIVE", true, false, null, 2).andExpect(status().isOk());
        update(pair, "ACTIVE", true, true, null, 2).andExpect(status().isBadRequest());
        update(pair, "ACTIVE", false, false, null, 2).andExpect(status().isOk());
        assertThat(events.stream(PairMarketEnabled.class)).isEmpty();
    }

    /** A whole-number field refuses a fraction rather than cutting it; a search with a NUL byte is a 400. */
    @Test
    void UC45_aFractionalLeverage_isRefused_andANulSearchIs400() throws Exception {
        UUID pair = pair(false, false, "TRADING", "TRADING");
        filters(pair);

        as(admin, put(PAIRS + "/" + pair), """
                        {"status": "ACTIVE", "spotEnabled": false, "futuresEnabled": true, "maxLeverage": 20.5,
                         "displayOrder": 1}""")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.messageCode").value("MSG01"));
        as(admin, get("/api/v1/admin/users").param("q", "\0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    /** An INACTIVE pair stores both markets off even when the request still has their switches on. */
    @Test
    void UC45_inactiveWithItsSwitchesOn_isStoredWithBothMarketsOff() throws Exception {
        UUID pair = pair(false, false, "TRADING", "TRADING");
        filters(pair);
        update(pair, "ACTIVE", true, true, 20, 1).andExpect(status().isOk());

        update(pair, "INACTIVE", true, true, 20, 1)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("INACTIVE"))
                .andExpect(jsonPath("$.spotEnabled").value(false))
                .andExpect(jsonPath("$.futuresEnabled").value(false))
                .andExpect(jsonPath("$.maxLeverage").doesNotExist());
        update(pair, "INACTIVE", false, true, null, 1).andExpect(status().isOk());
    }

    /**
     * Futures turned on without brackets gets the default template, its first bracket above the ceiling, audited as
     * created; brackets once there are kept when the market is turned off and on again.
     */
    @Test
    void UC45_futuresTurnedOnWithoutBrackets_getsTheDefaultTemplate_once() throws Exception {
        UUID pair = pair(false, false, "TRADING", "TRADING");
        filters(pair);

        update(pair, "ACTIVE", false, true, 50, 1).andExpect(status().isOk());

        List<LeverageTier> tiers = marketApi.leverageBrackets(pair);
        assertThat(tiers).hasSize(10);
        assertThat(tiers.getFirst().maxLeverage()).isEqualTo(75);
        String created = "select count(*) from audit_log where user_id = ? and entity_type = 'LEVERAGE_BRACKET'"
                + " and action_code = 'CONFIGURATION_CREATED' and new_value ->> 'template' = 'ALTCOIN'";
        assertThat(sql.sql(created).param(admin).query(Long.class).single()).isEqualTo(1);

        update(pair, "ACTIVE", false, false, null, 1).andExpect(status().isOk());
        update(pair, "ACTIVE", false, true, 20, 1).andExpect(status().isOk());
        assertThat(marketApi.leverageBrackets(pair)).hasSize(10);
        assertThat(sql.sql(created).param(admin).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void UC46_theTemplates_areListedWithTheirAmounts_forAdministratorsOnly() throws Exception {
        as(admin, get(PAIRS + "/bracket-templates"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].id").value(org.hamcrest.Matchers.contains("MAJOR", "ALTCOIN", "SMALL_CAP")))
                .andExpect(jsonPath("$[0].firstLeverage").value(125))
                .andExpect(jsonPath("$[0].brackets[11].maintenanceAmount").value("421481450.00000000"));
        as(trader, get(PAIRS + "/bracket-templates")).andExpect(status().isForbidden());
    }

    @Test
    void UC45_aMarketTheExchangeDoesNotTrade_cannotBeSwitchedOn() throws Exception {
        UUID pair = pair(false, false, "TRADING", "NOT_TRADING");
        filters(pair);

        update(pair, "ACTIVE", false, true, 20, 1)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAIR_NOT_TRADING"));
        update(pair, "ACTIVE", true, false, null, 1).andExpect(status().isOk());
    }

    @Test
    void BR59_aMarketWithAnOpenPosition_cannotBeDisabled_andNothingChanges() throws Exception {
        UUID pair = pair(true, false, "TRADING", null);
        filters(pair);
        openPosition(pair);

        update(pair, "ACTIVE", false, false, null, 1)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAIR_HAS_OPEN_POSITIONS"));
        update(pair, "INACTIVE", true, false, null, 1).andExpect(status().isConflict());
        as(admin, get(PAIRS + "/" + pair))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.spotEnabled").value(true));
    }

    /**
     * R1-10 (TC_PAR_010), invariant: disable(pair, m) is refused ⇔ a journal OPEN SIMULATED record on (pair, m) ∨ (m
     * = FUTURES ∧ an OPEN paper Futures position of the pair) ∨ a working demo order on (pair, m) without a plan.
     * Matrix: {Futures position OPEN, CLOSED} × {disable Futures, disable Spot}.
     */
    @Test
    void BR59_anOpenDemoFuturesPosition_blocksTheFuturesMarket_only() throws Exception {
        UUID pair = pair(true, true, "TRADING", "TRADING");
        filters(pair);
        futuresPosition(pair, true);

        update(pair, "ACTIVE", true, false, null, 1)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAIR_HAS_OPEN_POSITIONS"))
                .andExpect(jsonPath("$.messageCode").value("MSG40"));
        update(pair, "INACTIVE", false, false, null, 1).andExpect(status().isConflict());
        as(admin, get(PAIRS + "/" + pair))
                .andExpect(jsonPath("$.futuresEnabled").value(true));
        assertThat(openFuturesPositions(pair)).isEqualTo(1);
        // The Spot market of the pair holds nothing, so it may go.
        update(pair, "ACTIVE", false, true, 20, 1).andExpect(status().isOk());
    }

    @Test
    void BR59_aClosedDemoFuturesPosition_blocksNothing() throws Exception {
        UUID pair = pair(true, true, "TRADING", "TRADING");
        filters(pair);
        futuresPosition(pair, false);

        update(pair, "ACTIVE", true, false, null, 1).andExpect(status().isOk());
    }

    /** Matrix: {working, closed, plan's} demo order × {its own market, the other market}. */
    @Test
    void BR59_aWorkingDemoOrder_blocksItsOwnMarket_only() throws Exception {
        UUID pair = pair(true, true, "TRADING", "TRADING");
        filters(pair);
        demoOrder(pair, "SPOT", "NEW", null);

        update(pair, "ACTIVE", false, true, 20, 1)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAIR_HAS_OPEN_POSITIONS"));
        update(pair, "ACTIVE", true, false, null, 1).andExpect(status().isOk());

        UUID futuresPair = pairWithSuffix("F", true, true);
        filters(futuresPair);
        demoOrder(futuresPair, "FUTURES", "NEW", null);
        update(futuresPair, "ACTIVE", true, false, null, 1)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAIR_HAS_OPEN_POSITIONS"));
        update(futuresPair, "ACTIVE", false, true, 20, 1).andExpect(status().isOk());
    }

    @Test
    void BR59_aClosedOrAPlansOrder_blocksNothing() throws Exception {
        UUID pair = pair(true, false, "TRADING", null);
        filters(pair);
        demoOrder(pair, "SPOT", "FILLED", null);
        demoOrder(pair, "SPOT", "CANCELED", null);
        demoOrder(pair, "SPOT", "NEW", plan(pair, "ACTIVE"));

        update(pair, "ACTIVE", false, false, null, 1).andExpect(status().isOk());
    }

    @Test
    void BR59_disablingAMarket_cancelsItsActivePlans_only() throws Exception {
        UUID pair = pair(true, false, "TRADING", null);
        filters(pair);
        UUID active = plan(pair, "ACTIVE");
        UUID draft = plan(pair, "DRAFT");

        update(pair, "INACTIVE", true, false, null, 1).andExpect(status().isOk());

        assertThat(planStatus(active)).isEqualTo("CANCELLED");
        assertThat(planStatus(draft)).isEqualTo("DRAFT");
        // The owner is told, once the change has committed.
        await().atMost(Duration.ofSeconds(10)).until(() -> notificationsOf(trader) > 0);
        assertThat(sql.sql("select notification_type || ':' || reference_id from notification where user_id = ?")
                        .param(trader)
                        .query(String.class)
                        .list())
                .containsExactly("PLAN:" + active);
        assertThat(marketApi.tradablePair(pair, com.cryptopilot.market.model.enums.MarketType.SPOT))
                .isEmpty();
    }

    @Test
    void UC46_brackets_areStoredWithTheMaintenanceAmountsOfBr27_andServeThePlans() throws Exception {
        UUID pair = pair(false, true, null, "TRADING");

        as(admin, put(PAIRS + "/" + pair + "/brackets"), """
                        {"brackets": [
                          {"notionalFloor": 0, "notionalCap": 50000, "maxLeverage": 125, "maintenanceMarginRate": 0.004},
                          {"notionalFloor": 50000, "notionalCap": 500000, "maxLeverage": 100,
                           "maintenanceMarginRate": 0.005, "maintenanceAmount": 50},
                          {"notionalFloor": 500000, "notionalCap": 8000000, "maxLeverage": 50,
                           "maintenanceMarginRate": 0.01}
                        ]}""")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.brackets[0].maintenanceAmount").value("0.00000000"))
                .andExpect(jsonPath("$.brackets[1].maintenanceAmount").value("50.00000000"))
                .andExpect(jsonPath("$.brackets[2].maintenanceAmount").value("2550.00000000"))
                .andExpect(jsonPath("$.brackets[2].bracketNo").value(3));

        List<LeverageTier> tiers = marketApi.leverageBrackets(pair);
        assertThat(tiers).hasSize(3);
        assertThat(tiers.get(2).maintenanceAmount()).isEqualByComparingTo(new BigDecimal("2550"));
        as(admin, get(PAIRS + "?q=" + base))
                .andExpect(jsonPath("$[0].bracketCount").value(3));
        assertThat(sql.sql("select count(*) from audit_log where user_id = ? and entity_type = 'LEVERAGE_BRACKET'")
                        .param(admin)
                        .query(Long.class)
                        .single())
                .isEqualTo(1);
    }

    @Test
    void UC46_bracketsWithAGap_aRisingLeverage_orAWrongAmount_areRefusedRowByRow() throws Exception {
        UUID pair = pair(false, true, null, "TRADING");

        as(admin, put(PAIRS + "/" + pair + "/brackets"), """
                        {"brackets": [
                          {"notionalFloor": 10, "notionalCap": 50000, "maxLeverage": 50, "maintenanceMarginRate": 0.004},
                          {"notionalFloor": 60000, "notionalCap": 40000, "maxLeverage": 75,
                           "maintenanceMarginRate": 0.005, "maintenanceAmount": 1}
                        ]}""")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors['brackets[0].notionalFloor']").value("MSG15"))
                .andExpect(jsonPath("$.errors['brackets[1].notionalFloor']").value("MSG15"))
                .andExpect(jsonPath("$.errors['brackets[1].notionalCap']").value("MSG15"))
                .andExpect(jsonPath("$.errors['brackets[1].maxLeverage']").value("MSG15"))
                .andExpect(jsonPath("$.errors['brackets[1].maintenanceAmount']").value("MSG15"));
        as(admin, put(PAIRS + "/" + pair + "/brackets"), """
                        {"brackets": [{"notionalFloor": 0, "notionalCap": 100, "maxLeverage": 20,
                                       "maintenanceMarginRate": 1}]}""").andExpect(status().isBadRequest());
        assertThat(marketApi.leverageBrackets(pair)).isEmpty();
    }

    /** BR-26: the pair's leverage ceiling stays within its first bracket, whichever of the two is changed. */
    @Test
    void BR26_thePairsMaximumLeverage_neverExceedsItsFirstBracket() throws Exception {
        UUID pair = pair(false, false, "TRADING", "TRADING");
        filters(pair);
        as(admin, put(PAIRS + "/" + pair + "/brackets"), """
                        {"brackets": [{"notionalFloor": 0, "notionalCap": 50000, "maxLeverage": 50,
                                       "maintenanceMarginRate": 0.01}]}""").andExpect(status().isOk());

        update(pair, "ACTIVE", false, true, 75, 1)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.maxLeverage").value("MSG15"));
        update(pair, "ACTIVE", false, true, 50, 1).andExpect(status().isOk());
        as(admin, put(PAIRS + "/" + pair + "/brackets"), """
                        {"brackets": [{"notionalFloor": 0, "notionalCap": 50000, "maxLeverage": 20,
                                       "maintenanceMarginRate": 0.01}]}""")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors['brackets[0].maxLeverage']").value("MSG15"));
        assertThat(marketApi.leverageBrackets(pair).getFirst().maxLeverage()).isEqualTo(50);
    }

    @Test
    void UC46_aPairNeverListedOnFutures_hasNoBrackets() throws Exception {
        UUID pair = pair(true, false, "TRADING", null);

        as(admin, put(PAIRS + "/" + pair + "/brackets"), """
                        {"brackets": [{"notionalFloor": 0, "notionalCap": 100, "maxLeverage": 20,
                                       "maintenanceMarginRate": 0.01}]}""")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAIR_NOT_TRADING"));
    }

    @Test
    void UC45_aSymbolOfTheExchange_isAddedInactive_withItsFilters_andOnlyOnce() throws Exception {
        String symbol = base + "USDT";
        when(exchange.spotExchangeInfo()).thenReturn(List.of(listed(symbol, null)));
        when(exchange.futuresExchangeInfo()).thenReturn(List.of(listed(symbol, "PERPETUAL")));

        as(admin, get(PAIRS + "/exchange-symbols?q=" + base))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].symbol").value(symbol))
                .andExpect(jsonPath("$[0].spotTrading").value(true))
                .andExpect(jsonPath("$[0].futuresTrading").value(true));
        as(admin, post(PAIRS), "{\"symbol\": \"" + symbol.toLowerCase() + "\"}")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.symbol").value(symbol))
                .andExpect(jsonPath("$.status").value("INACTIVE"))
                .andExpect(jsonPath("$.baseAsset").value(base))
                .andExpect(jsonPath("$.spot.tickSize").value(0.01))
                .andExpect(jsonPath("$.futures.exchangeStatus").value("TRADING"));
        as(admin, post(PAIRS), "{\"symbol\": \"" + symbol + "\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAIR_ALREADY_REGISTERED"));
        as(admin, get(PAIRS + "/exchange-symbols?q=" + base))
                .andExpect(jsonPath("$.length()").value(0));
        as(admin, post(PAIRS), "{\"symbol\": \"" + base + "XYZ\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAIR_NOT_TRADING"));
    }

    /**
     * An added pair is announced once, with the markets the exchange trades it on, so its candles and its coin's logo are
     * read before it is turned on; an addition that is refused announces nothing (D-168).
     */
    @Test
    void UC45_anAddedPair_isAnnouncedOnceWithItsMarkets_andARefusedOneIsNot() throws Exception {
        String symbol = base + "USDT";
        String spotOnly = base + "SUSDT";
        removeAfter.add(base + "S");
        when(exchange.spotExchangeInfo()).thenReturn(List.of(listed(symbol, null), listed(spotOnly, null)));
        when(exchange.futuresExchangeInfo()).thenReturn(List.of(listed(symbol, "PERPETUAL")));

        as(admin, post(PAIRS), "{\"symbol\": \"" + symbol + "\"}").andExpect(status().isCreated());
        assertThat(events.stream(PairRegistered.class)).singleElement().satisfies(event -> {
            assertThat(event.symbol()).isEqualTo(symbol);
            assertThat(event.markets()).containsExactlyInAnyOrder(MarketType.SPOT, MarketType.FUTURES);
        });
        // The backfill hears it; it acts after the commit, on the scheduler (CandleBackfillJobTest).
        verify(backfill, timeout(5_000)).onPairRegistered(any(PairRegistered.class));

        events.clear();
        as(admin, post(PAIRS), "{\"symbol\": \"" + spotOnly + "\"}").andExpect(status().isCreated());
        assertThat(events.stream(PairRegistered.class)).singleElement().satisfies(event -> assertThat(event.markets())
                .containsExactly(MarketType.SPOT));

        events.clear();
        as(admin, post(PAIRS), "{\"symbol\": \"" + symbol + "\"}")
                .andExpect(jsonPath("$.code").value("PAIR_ALREADY_REGISTERED"));
        as(admin, post(PAIRS), "{\"symbol\": \"" + base + "XYZ\"}")
                .andExpect(jsonPath("$.code").value("PAIR_NOT_TRADING"));
        assertThat(events.stream(PairRegistered.class)).isEmpty();
    }

    /**
     * A symbol the exchange trades but spelt with characters the system does not store (Chinese characters, in the
     * pair or in its coin) is still listed, so the administrator sees what the exchange has, and adding it is refused
     * with its own message instead of failing; neither the pair nor its coin is written. A symbol longer than the
     * column is refused by the request already (T-164).
     */
    @Test
    void UC45_aSymbolTheSystemCannotStore_isListed_butRefusedWithNothingWritten() throws Exception {
        String chinese = "\u5E01\u5B89" + base + "USDT";
        String latinOfAChineseCoin = base + "CNUSDT";
        String chineseCoin = "\u4EBA\u751F" + base;
        removeAfter.add(chinese.replace("USDT", ""));
        removeAfter.add(chineseCoin);
        ExchangeSymbol ofChineseCoin = new ExchangeSymbol(
                latinOfAChineseCoin,
                ExchangeSymbol.TRADING,
                chineseCoin,
                "USDT",
                null,
                new BigDecimal("0.01"),
                new BigDecimal("0.001"),
                new BigDecimal("0.001"),
                new BigDecimal("5"));
        when(exchange.spotExchangeInfo()).thenReturn(List.of(listed(chinese, null), ofChineseCoin));
        when(exchange.futuresExchangeInfo()).thenReturn(List.of());

        as(admin, get(PAIRS + "/exchange-symbols?q=" + base))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));
        for (String symbol : List.of(chinese, latinOfAChineseCoin)) {
            as(admin, post(PAIRS), "{\"symbol\": \"" + symbol + "\"}")
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("PAIR_SYMBOL_NOT_SUPPORTED"))
                    .andExpect(jsonPath("$.messageCode").value("MSG67"));
        }
        as(admin, post(PAIRS), "{\"symbol\": \"" + base + "X".repeat(30) + "USDT\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.symbol").value("MSG01"));
        assertThat(sql.sql("select count(*) from crypto_pair where symbol in (?, ?)")
                        .params(chinese, latinOfAChineseCoin)
                        .query(Long.class)
                        .single())
                .isZero();
        assertThat(sql.sql("select count(*) from coin where symbol in (?, ?)")
                        .params(chinese.replace("USDT", ""), chineseCoin)
                        .query(Long.class)
                        .single())
                .as("no coin left behind without its pair")
                .isZero();
    }

    /**
     * Two administrators adding the same symbol at once: one pair, placed, with one CREATED audit row; the other is
     * told it is already a pair. The pair, its place and its audit row are written in one transaction (BR-57).
     */
    @Test
    void UC45_twoAdministratorsAddingOneSymbol_makeOnePair_auditedOnce() throws Exception {
        String symbol = base + "USDT";
        when(exchange.spotExchangeInfo()).thenReturn(List.of(listed(symbol, null)));
        when(exchange.futuresExchangeInfo()).thenReturn(List.of());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> calls = new ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) {
                calls.add(pool.submit(() -> {
                    start.await();
                    try {
                        pairAdmin.register(admin, symbol);
                        return "CREATED";
                    } catch (BusinessException refused) {
                        return refused.errorCode().name();
                    }
                }));
            }
            start.countDown();
            List<String> outcomes = new ArrayList<>();
            for (Future<String> call : calls) {
                outcomes.add(call.get(60, TimeUnit.SECONDS));
            }
            assertThat(outcomes).containsExactlyInAnyOrder("CREATED", "PAIR_ALREADY_REGISTERED");
        } finally {
            pool.shutdownNow();
        }
        UUID pair = sql.sql("select pair_id from crypto_pair where symbol = ?")
                .param(symbol)
                .query(UUID.class)
                .single();
        pairs.add(pair);
        assertThat(sql.sql("select display_order from crypto_pair where pair_id = ?")
                        .param(pair)
                        .query(Integer.class)
                        .single())
                .isPositive();
        assertThat(sql.sql("""
                        select count(*) from audit_log
                         where entity_id = ? and action_code = 'CONFIGURATION_CREATED'""").param(pair).query(Long.class).single()).isEqualTo(1);
    }

    /**
     * Two administrators adding two pairs of one new coin at once ({@code <base>USDT} and {@code <base>USDC}): if the
     * coin's uniqueness refuses one, it is told of a conflict to retry, never that its pair already exists.
     */
    @Test
    void UC45_twoPairsOfOneNewCoinAtOnce_neverAnswerAlreadyRegistered() throws Exception {
        String usdt = base + "USDT";
        String usdc = base + "USDC";
        boolean usdcStored = sql.sql("select count(*) from coin where symbol = 'USDC'")
                        .query(Long.class)
                        .single()
                > 0;
        when(exchange.spotExchangeInfo()).thenReturn(List.of(listed(usdt, null), quotedIn(usdc, "USDC")));
        when(exchange.futuresExchangeInfo()).thenReturn(List.of());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> calls = new ArrayList<>();
        try {
            for (String symbol : List.of(usdt, usdc)) {
                calls.add(pool.submit(() -> {
                    start.await();
                    try {
                        pairAdmin.register(admin, symbol);
                        return "CREATED";
                    } catch (BusinessException refused) {
                        return refused.errorCode().name();
                    } catch (DataIntegrityViolationException conflict) {
                        return "DATA_CONFLICT";
                    }
                }));
            }
            start.countDown();
            List<String> outcomes = new ArrayList<>();
            for (Future<String> call : calls) {
                outcomes.add(call.get(60, TimeUnit.SECONDS));
            }
            assertThat(outcomes).doesNotContain("PAIR_ALREADY_REGISTERED").contains("CREATED");
            assertThat(outcomes).allMatch(outcome -> outcome.equals("CREATED") || outcome.equals("DATA_CONFLICT"));
        } finally {
            pool.shutdownNow();
            sql.sql("select pair_id from crypto_pair where symbol in (?, ?)")
                    .params(usdt, usdc)
                    .query(UUID.class)
                    .list()
                    .forEach(pairs::add);
            if (!usdcStored) {
                removeAfter.add("USDC");
            }
        }
    }

    /**
     * BR-26 under two administrators at once: one raises the pair's leverage ceiling to bracket 1's 50 while the other
     * lowers bracket 1 to the ceiling's 20. Each is valid against what it read; without the pair's row lock both
     * would commit and leave a ceiling of 50 above a first bracket of 20. With it the second waits, reads the first's
     * value and is refused, so the ceiling never ends above bracket 1.
     */
    @Test
    void BR26_aCeilingRaiseAndABracketCutAtOnce_neverLeaveTheCeilingAboveBracketOne() throws Exception {
        UUID pair = pair(false, true, null, "TRADING");
        filters(pair);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 20; round++) {
                brackets(pair, 50).andExpect(status().isOk());
                update(pair, "ACTIVE", false, true, 20, 1).andExpect(status().isOk());
                CyclicBarrier start = new CyclicBarrier(2);
                Future<Integer> raise = pool.submit(() -> {
                    start.await();
                    return update(pair, "ACTIVE", false, true, 50, 1)
                            .andReturn()
                            .getResponse()
                            .getStatus();
                });
                Future<Integer> cut = pool.submit(() -> {
                    start.await();
                    return brackets(pair, 20).andReturn().getResponse().getStatus();
                });

                assertThat(List.of(raise.get(60, TimeUnit.SECONDS), cut.get(60, TimeUnit.SECONDS)))
                        .containsExactlyInAnyOrder(200, 400);
                assertThat(sql.sql("""
                                select p.max_leverage <= b.max_leverage from crypto_pair p
                                  join leverage_bracket b on b.pair_id = p.pair_id and b.bracket_no = 1
                                 where p.pair_id = ?""").param(pair).query(Boolean.class).single())
                        .as("round %d: the ceiling stays at or below bracket 1", round)
                        .isTrue();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------------------------------

    private ResultActions update(UUID pair, String status, boolean spot, boolean futures, Integer leverage, int order)
            throws Exception {
        return as(admin, put(PAIRS + "/" + pair), """
                {"status": "%s", "spotEnabled": %s, "futuresEnabled": %s, "maxLeverage": %s, "displayOrder": %d}""".formatted(status, spot, futures, leverage, order));
    }

    /** Replaces the pair's brackets with two, the first at {@code firstLeverage}, the second at 10. */
    private ResultActions brackets(UUID pair, int firstLeverage) throws Exception {
        return as(admin, put(PAIRS + "/" + pair + "/brackets"), """
                {"brackets": [
                  {"notionalFloor": 0, "notionalCap": 50000, "maxLeverage": %d, "maintenanceMarginRate": 0.004},
                  {"notionalFloor": 50000, "notionalCap": 500000, "maxLeverage": 10, "maintenanceMarginRate": 0.005}
                ]}""".formatted(firstLeverage));
    }

    /** A Spot symbol of the exchange quoted in {@code quote}, e.g. USDC. */
    private static ExchangeSymbol quotedIn(String symbol, String quote) {
        return new ExchangeSymbol(
                symbol,
                ExchangeSymbol.TRADING,
                symbol.substring(0, symbol.length() - quote.length()),
                quote,
                null,
                new BigDecimal("0.01"),
                new BigDecimal("0.001"),
                new BigDecimal("0.001"),
                new BigDecimal("5"));
    }

    private static ExchangeSymbol listed(String symbol, String contractType) {
        return new ExchangeSymbol(
                symbol,
                ExchangeSymbol.TRADING,
                symbol.replace("USDT", ""),
                "USDT",
                contractType,
                new BigDecimal("0.01"),
                new BigDecimal("0.001"),
                new BigDecimal("0.001"),
                new BigDecimal("5"));
    }

    private UUID pair(boolean spot, boolean futures, String spotStatus, String futuresStatus) {
        UUID id = market.pair(base + "USDT", spot, futures, spotStatus, futuresStatus, 0);
        pairs.add(id);
        return id;
    }

    private void filters(UUID pair) {
        sql.sql("""
                        update crypto_pair set spot_tick_size = 0.01, spot_step_size = 0.001, spot_min_notional = 5,
                               futures_tick_size = 0.1, futures_step_size = 0.001, futures_min_notional = 5
                         where pair_id = ?""").param(pair).update();
    }

    private UUID plan(UUID pair, String status) {
        UUID id = UUID.randomUUID();
        Timestamp now = Timestamp.from(Instant.now());
        sql.sql("""
                        insert into trading_plan (plan_id, user_id, pair_id, market_type, direction, entry_type,
                                                  stop_loss_price, take_profit_price, capital_amount, risk_percent,
                                                  plan_status, activated_at, executed_at, fill_price, fill_liquidity,
                                                  analysis_timeframe, created_at, updated_at)
                        values (?, ?, ?, 'SPOT', 'LONG', 'MARKET', 90, 120, 1000, 1, ?, ?, ?, ?, ?, '1h', ?, ?)""")
                .params(
                        id,
                        trader,
                        pair,
                        status,
                        status.equals("DRAFT") ? null : now,
                        status.equals("EXECUTED") ? now : null,
                        status.equals("EXECUTED") ? new BigDecimal("100") : null,
                        status.equals("EXECUTED") ? "TAKER" : null,
                        now,
                        now)
                .update();
        return id;
    }

    private UUID pairWithSuffix(String suffix, boolean spot, boolean futures) {
        UUID id = market.pair(base + suffix + "USDT", spot, futures, "TRADING", "TRADING", 0);
        pairs.add(id);
        return id;
    }

    private void futuresPosition(UUID pair, boolean open) {
        Timestamp now = Timestamp.from(Instant.now());
        sql.sql("""
                        insert into futures_position (position_id, user_id, pair_id, position_side, direction,
                                                      margin_type, leverage, quantity, max_quantity, entry_price,
                                                      position_status, close_reason, opened_at, closed_at, created_at,
                                                      updated_at)
                        values (?, ?, ?, 'BOTH', 'LONG', 'CROSSED', 10, ?, 1, 100, ?, ?, ?, ?, ?, ?)""")
                .params(
                        UUID.randomUUID(),
                        trader,
                        pair,
                        open ? BigDecimal.ONE : BigDecimal.ZERO,
                        open ? "OPEN" : "CLOSED",
                        open ? null : "MANUAL",
                        now,
                        open ? null : now,
                        now,
                        now)
                .update();
    }

    private void demoOrder(UUID pair, String market, String orderStatus, UUID plan) {
        Timestamp now = Timestamp.from(Instant.now());
        boolean closed = !orderStatus.equals("NEW");
        boolean filled = orderStatus.equals("FILLED");
        sql.sql("""
                        insert into trade_order (order_id, user_id, pair_id, market_type, client_order_id, plan_id, side,
                                                 position_side, order_type, time_in_force, limit_price, orig_quantity,
                                                 executed_quantity, cum_quote_amount, reduce_only, close_position,
                                                 order_status, closed_at, created_at, updated_at)
                        values (?, ?, ?, ?, ?, ?, 'BUY', ?, 'LIMIT', 'GTC', 100, 1, ?, ?, false, false, ?, ?, ?, ?)""")
                .params(
                        UUID.randomUUID(),
                        trader,
                        pair,
                        market,
                        "r110-" + UUID.randomUUID().toString().substring(0, 18),
                        plan,
                        market.equals("FUTURES") ? "BOTH" : null,
                        filled ? BigDecimal.ONE : BigDecimal.ZERO,
                        filled ? new BigDecimal("100") : BigDecimal.ZERO,
                        orderStatus,
                        closed ? now : null,
                        now,
                        now)
                .update();
    }

    private long openFuturesPositions(UUID pair) {
        return sql.sql("select count(*) from futures_position where pair_id = ? and position_status = 'OPEN'")
                .param(pair)
                .query(Long.class)
                .single();
    }

    private void openPosition(UUID pair) {
        UUID plan = plan(pair, "EXECUTED");
        Timestamp now = Timestamp.from(Instant.now());
        sql.sql("""
                        insert into trading_journal (journal_id, user_id, pair_id, plan_id, source, market_type,
                                                     direction, entry_price, quantity, entry_time, trade_status,
                                                     created_at, updated_at)
                        values (?, ?, ?, ?, 'SIMULATED', 'SPOT', 'LONG', 100, 1, ?, 'OPEN', ?, ?)""")
                .params(UUID.randomUUID(), trader, pair, plan, now, now, now)
                .update();
    }

    private long notificationsOf(UUID user) {
        return sql.sql("select count(*) from notification where user_id = ?")
                .param(user)
                .query(Long.class)
                .single();
    }

    private String planStatus(UUID plan) {
        return sql.sql("select plan_status from trading_plan where plan_id = ?")
                .param(plan)
                .query(String.class)
                .single();
    }

    private ResultActions as(UUID user, MockHttpServletRequestBuilder request) throws Exception {
        return as(user, request, null);
    }

    private ResultActions as(UUID user, MockHttpServletRequestBuilder request, String body) throws Exception {
        request.header(HttpHeaders.AUTHORIZATION, bearer(user));
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mvc.perform(request);
    }

    private UUID account(UserRole role) {
        UUID id = UUID.randomUUID();
        Timestamp now = Timestamp.from(Instant.now());
        sql.sql("""
                        insert into user_account (user_id, email, password_hash, role, account_status, created_at,
                                                  updated_at)
                        values (?, ?, 'x', ?, 'ACTIVE', ?, ?)""").params(id, id + "@t085.invalid", role.name(), now, now).update();
        accounts.add(id);
        return id;
    }

    private String bearer(UUID userId) {
        String role = sql.sql("select role from user_account where user_id = ?")
                .param(userId)
                .query(String.class)
                .single();
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(JwtConfig.ISSUER)
                .subject(userId.toString())
                .issuedAt(now)
                .expiresAt(now.plusSeconds(900))
                .claim(JwtConfig.ROLE_CLAIM, role)
                .build();
        return "Bearer "
                + jwtEncoder
                        .encode(JwtEncoderParameters.from(
                                JwsHeader.with(JwtConfig.ALGORITHM).build(), claims))
                        .getTokenValue();
    }
}
