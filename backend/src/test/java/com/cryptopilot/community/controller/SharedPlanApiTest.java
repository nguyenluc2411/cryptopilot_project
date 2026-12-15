package com.cryptopilot.community.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cryptopilot.auth.config.JwtConfig;
import com.cryptopilot.journal.TradeRow;
import com.cryptopilot.market.MarketTestData;
import com.cryptopilot.support.InAppNotifications;
import com.cryptopilot.support.TestcontainersConfig;
import com.cryptopilot.user.model.enums.UserRole;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.hamcrest.CustomTypeSafeMatcher;
import org.hamcrest.Matcher;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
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
 * A Trader shares one of their plans in a post (T-154): who may share which plan, what the post stores of it, and how
 * its outcome follows the plan and the journal on every read.
 *
 * <p>Every test writes its own accounts, pair, plans and journal records and {@link #removeRows()} deletes them; the
 * feed is read filtered by the coin only this test's pair trades.
 *
 * <p>Rule: UC-26, UC-27, UC-29, UC-44; BR-42, BR-47; D-165; A-69.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
class SharedPlanApiTest {

    private static final String POSTS = "/api/v1/posts";
    private static final String MEMBERS = "/api/v1/community/members/";
    private static final String ANNOUNCEMENTS = "/api/v1/admin/announcements";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcClient sql;

    @Autowired
    private JwtEncoder jwtEncoder;

    private final List<UUID> accounts = new ArrayList<>();
    private final List<UUID> pairs = new ArrayList<>();

    /** The base coin of this test's pair, the coin the posts are tagged with. */
    private String coin;

    private UUID pair;

    @BeforeEach
    void insertPair() {
        coin = "SP" + Long.toString(System.nanoTime() % 1_000_000_000L);
        pair = pair(coin);
    }

    @AfterEach
    void removeRows() {
        InAppNotifications.remove(sql, accounts);
        for (UUID account : accounts) {
            sql.sql("delete from audit_log where user_id = ?").param(account).update();
            sql.sql("delete from forum_post where author_id = ?").param(account).update();
            sql.sql("delete from trading_journal where user_id = ?")
                    .param(account)
                    .update();
            sql.sql("delete from trading_plan where user_id = ?").param(account).update();
            sql.sql("delete from user_account where user_id = ?").param(account).update();
        }
        MarketTestData market = new MarketTestData(sql, Instant.now());
        pairs.forEach(market::remove);
    }

    // ------------------------------------------------------------------------------------------
    // Sharing (D-165 (1), (2), (4))
    // ------------------------------------------------------------------------------------------

    @Test
    void D165_aTraderSharesAnActivePlan_thePostShowsItsLevels_withoutAnyAmount_andItWaits() throws Exception {
        UUID trader = trader("Alice");
        UUID plan = plan(trader, "ACTIVE");

        String id = id(as(trader, post(POSTS), sharing("Breakout plan", plan, null))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.coins[0]").value(coin))
                .andExpect(jsonPath("$.sentiment").value("BULLISH"))
                .andExpect(jsonPath("$.plan.planId").value(plan.toString()))
                .andExpect(jsonPath("$.plan.symbol").value(coin + "USDT"))
                .andExpect(jsonPath("$.plan.market").value("SPOT"))
                .andExpect(jsonPath("$.plan.direction").value("LONG"))
                .andExpect(jsonPath("$.plan.entryType").value("LIMIT"))
                .andExpect(jsonPath("$.plan.entryPrice").value(decimal("100")))
                .andExpect(jsonPath("$.plan.stopLoss").value(decimal("90")))
                .andExpect(jsonPath("$.plan.takeProfit").value(decimal("120")))
                .andExpect(jsonPath("$.plan.riskPercent").value(decimal("1")))
                .andExpect(jsonPath("$.plan.analysisTimeframe").value("1h"))
                .andExpect(jsonPath("$.plan.statusAtShare").value("ACTIVE"))
                .andExpect(jsonPath("$.plan.activatedAt").isNotEmpty())
                .andExpect(jsonPath("$.plan.sharedAt").isNotEmpty())
                .andExpect(jsonPath("$.plan.capital").doesNotExist())
                .andExpect(jsonPath("$.plan.outcome.state").value("WAITING"))
                .andExpect(jsonPath("$.plan.outcome.sharedWhen").value("BEFORE_FILL"))
                .andExpect(jsonPath("$.plan.outcome.realizedR").doesNotExist()));

        String stored = sql.sql("select plan_snapshot::text from forum_post where post_id = ?::uuid")
                .param(id)
                .query(String.class)
                .single();
        assertThat(stored)
                .contains("\"entryPrice\"", "\"riskPercent\"")
                .doesNotContain("capital", "quantity", "notional", "margin\"", "Amount", "reward\"");

        UUID reader = trader("Bob");
        as(reader, get(POSTS).param("coin", coin), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(id))
                .andExpect(jsonPath("$.items[0].plan.symbol").value(coin + "USDT"))
                .andExpect(jsonPath("$.items[0].plan.outcome.state").value("WAITING"));
        mvc.perform(get(POSTS + "/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.plan.planId").value(plan.toString()));
    }

    @Test
    void D165_aPostWithoutAPlan_hasNoPlan() throws Exception {
        UUID trader = trader("Alice");

        as(trader, post(POSTS), sharing("Just a thought", null, null))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.plan").doesNotExist());
    }

    @Test
    void D165_theAuthorsSentiment_winsOverThePlansDirection() throws Exception {
        UUID trader = trader("Alice");

        as(trader, post(POSTS), sharing("Careful here", plan(trader, "ACTIVE"), "BEARISH"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.sentiment").value("BEARISH"));
    }

    @Test
    void D165_anotherTradersPlan_andAMissingPlan_areNotFound() throws Exception {
        UUID owner = trader("Alice");
        UUID other = trader("Bob");

        as(other, post(POSTS), sharing("Not mine", plan(owner, "ACTIVE"), null))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.messageCode").value("MSG41"));
        as(other, post(POSTS), sharing("Nothing", UUID.randomUUID(), null))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.messageCode").value("MSG41"));
        assertThat(postsOf(other)).isZero();
    }

    @Test
    void D165_aDraftPlan_isRefused() throws Exception {
        UUID trader = trader("Alice");

        as(trader, post(POSTS), sharing("Too early", plan(trader, "DRAFT"), null))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PLAN_NOT_SHAREABLE"))
                .andExpect(jsonPath("$.messageCode").value("MSG66"));
        assertThat(postsOf(trader)).isZero();
    }

    @Test
    void D165_aPlanIsSharedOnce_andAgainAfterItsPostIsDeleted() throws Exception {
        UUID trader = trader("Alice");
        UUID plan = plan(trader, "ACTIVE");
        String first = id(as(trader, post(POSTS), sharing("First share", plan, null)));

        as(trader, post(POSTS), sharing("Second share", plan, null))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PLAN_ALREADY_SHARED"))
                .andExpect(jsonPath("$.messageCode").value("MSG66"));

        as(trader, delete(POSTS + "/" + first), null).andExpect(status().isNoContent());
        as(trader, post(POSTS), sharing("Shared again", plan, null)).andExpect(status().isCreated());
    }

    @Test
    void D165_twoSharesOfOnePlanAtOnce_writeOnePost() throws Exception {
        UUID trader = trader("Alice");
        UUID plan = plan(trader, "ACTIVE");
        CountDownLatch start = new CountDownLatch(1);
        Callable<Integer> share = () -> {
            start.await();
            return as(trader, post(POSTS), sharing("Race to share", plan, null))
                    .andReturn()
                    .getResponse()
                    .getStatus();
        };
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> one = pool.submit(share);
            Future<Integer> two = pool.submit(share);
            start.countDown();
            assertThat(List.of(one.get(), two.get())).containsExactlyInAnyOrder(201, 409);
        } finally {
            pool.shutdownNow();
        }
        assertThat(postsOf(trader)).isOne();
    }

    @Test
    void D165_aPostsPlan_neverChanges_onAnEdit() throws Exception {
        UUID trader = trader("Alice");
        UUID plan = plan(trader, "ACTIVE");
        String id = id(as(trader, post(POSTS), sharing("Plan of the week", plan, null)));

        as(trader, put(POSTS + "/" + id), sharing("Plan of the week", plan(trader, "ACTIVE"), null))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.planId").value("MSG01"));
        as(trader, put(POSTS + "/" + id), sharing("Plan of the week, edited", null, null))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.coins[0]").value(coin))
                .andExpect(jsonPath("$.plan.planId").value(plan.toString()));
        as(trader, put(POSTS + "/" + id), sharing("Plan of the week, again", plan, null))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.plan.planId").value(plan.toString()));
    }

    @Test
    void D165_anAnnouncement_sharesNoPlan() throws Exception {
        UUID admin = account(UserRole.ADMIN, "Admin");
        UUID trader = trader("Alice");

        as(admin, UserRole.ADMIN, post(ANNOUNCEMENTS), sharing("Maintenance tonight", plan(trader, "ACTIVE"), null))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.planId").value("MSG01"));
    }

    @Test
    void D165_thePlansCoin_countsAgainstTheFiveCoinTags() throws Exception {
        UUID trader = trader("Alice");
        List<String> others = new ArrayList<>();
        for (int n = 0; n < 5; n++) {
            String other = coin + "O" + n;
            pair(other);
            others.add(other);
        }

        as(trader, post(POSTS), sharing("Too many coins", plan(trader, "ACTIVE"), null, others))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.coins").value("MSG01"));
        as(trader, post(POSTS), sharing("Four and the plan's", plan(trader, "ACTIVE"), null, others.subList(0, 4)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.coins.length()").value(5));
    }

    // ------------------------------------------------------------------------------------------
    // The outcome, read each time (D-165 (3))
    // ------------------------------------------------------------------------------------------

    @Test
    void D165_theOutcome_followsTheTrade_fromOpenToClosed_andAFundingCorrection() throws Exception {
        UUID trader = trader("Alice");
        UUID plan = plan(trader, "EXECUTED");
        UUID record = filled(TradeRow.open(trader, pair, Instant.now().minus(1, ChronoUnit.HOURS))
                .simulated(plan)
                .stop("90")
                .take("120")
                .risk("10")
                .insert(sql));
        String id = id(as(trader, post(POSTS), sharing("In the trade", plan, null)));

        detail(id)
                .andExpect(jsonPath("$.plan.statusAtShare").value("EXECUTED"))
                .andExpect(jsonPath("$.plan.outcome.state").value("OPEN"))
                .andExpect(jsonPath("$.plan.outcome.sharedWhen").value("WHILE_OPEN"))
                .andExpect(jsonPath("$.plan.outcome.filledAt").isNotEmpty())
                .andExpect(jsonPath("$.plan.outcome.closeReason").doesNotExist())
                .andExpect(jsonPath("$.plan.outcome.realizedR").doesNotExist());

        Instant exit = Instant.now().plus(1, ChronoUnit.MINUTES);
        sql.sql("""
                        update trading_journal
                           set trade_status = 'CLOSED', close_reason = 'TAKE_PROFIT', exit_price = 120,
                               exit_time = ?, realized_pnl = 20, fee_amount = 1, stop_widened = true,
                               level_change_count = 2
                         where journal_id = ?""").params(Timestamp.from(exit), record).update();

        detail(id)
                .andExpect(jsonPath("$.plan.outcome.state").value("CLOSED"))
                .andExpect(jsonPath("$.plan.outcome.closeReason").value("TAKE_PROFIT"))
                .andExpect(jsonPath("$.plan.outcome.realizedR").value(decimal("1.9")))
                .andExpect(jsonPath("$.plan.outcome.stopWidened").value(true))
                .andExpect(jsonPath("$.plan.outcome.levelsChanged").value(true))
                .andExpect(jsonPath("$.plan.outcome.sharedWhen").value("WHILE_OPEN"))
                .andExpect(jsonPath("$.plan.outcome.closedAt").isNotEmpty());

        sql.sql("update trading_journal set funding_fee_amount = -3 where journal_id = ?")
                .param(record)
                .update();

        detail(id).andExpect(jsonPath("$.plan.outcome.realizedR").value(decimal("1.6")));
    }

    @Test
    void D165_aPlanSharedAfterItsTradeClosed_saysSo() throws Exception {
        UUID trader = trader("Alice");
        UUID plan = plan(trader, "EXECUTED");
        filled(TradeRow.closed(trader, pair, Instant.now().minus(1, ChronoUnit.HOURS))
                .simulated(plan)
                .stop("90")
                .risk("10")
                .amounts("-10", "0")
                .reason("STOP_LOSS")
                .insert(sql));

        as(trader, post(POSTS), sharing("Lesson learned", plan, null))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.plan.outcome.state").value("CLOSED"))
                .andExpect(jsonPath("$.plan.outcome.closeReason").value("STOP_LOSS"))
                .andExpect(jsonPath("$.plan.outcome.realizedR").value(decimal("-1.0")))
                .andExpect(jsonPath("$.plan.outcome.sharedWhen").value("AFTER_CLOSE"));
    }

    @Test
    void D165_aPlanThatEndsWithoutAFill_showsHowItEnded() throws Exception {
        UUID trader = trader("Alice");
        UUID cancelled = plan(trader, "ACTIVE");
        UUID expired = plan(trader, "ACTIVE");
        UUID invalidated = plan(trader, "ACTIVE");
        String cancelledPost = id(as(trader, post(POSTS), sharing("Plan one", cancelled, null)));
        String expiredPost = id(as(trader, post(POSTS), sharing("Plan two", expired, null)));
        String invalidatedPost = id(as(trader, post(POSTS), sharing("Plan three", invalidated, null)));

        Timestamp now = Timestamp.from(Instant.now());
        sql.sql("update trading_plan set plan_status = 'CANCELLED', cancelled_at = ? where plan_id = ?")
                .params(now, cancelled)
                .update();
        sql.sql("update trading_plan set plan_status = 'EXPIRED', expired_at = ? where plan_id = ?")
                .params(now, expired)
                .update();
        sql.sql("""
                        update trading_plan set plan_status = 'INVALIDATED', invalidated_at = ?,
                                                invalidation_reason = 'INVALIDATION_PRICE'
                         where plan_id = ?""").params(now, invalidated).update();

        detail(cancelledPost)
                .andExpect(jsonPath("$.plan.statusAtShare").value("ACTIVE"))
                .andExpect(jsonPath("$.plan.outcome.state").value("CANCELLED"));
        detail(expiredPost).andExpect(jsonPath("$.plan.outcome.state").value("EXPIRED"));
        detail(invalidatedPost).andExpect(jsonPath("$.plan.outcome.state").value("INVALIDATED"));
        as(trader, get(POSTS).param("coin", coin), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(3))
                .andExpect(jsonPath("$.items[*].plan.outcome.state")
                        .value(Matchers.containsInAnyOrder("CANCELLED", "EXPIRED", "INVALIDATED")));
    }

    @Test
    void D165_thePlansStatusLater_doesNotChangeTheSnapshot() throws Exception {
        UUID trader = trader("Alice");
        UUID plan = plan(trader, "ACTIVE");
        String id = id(as(trader, post(POSTS), sharing("Frozen levels", plan, null)));

        sql.sql("update trading_plan set stop_loss_price = 80, take_profit_price = 150 where plan_id = ?")
                .param(plan)
                .update();

        detail(id)
                .andExpect(jsonPath("$.plan.stopLoss").value(decimal("90")))
                .andExpect(jsonPath("$.plan.takeProfit").value(decimal("120")));
    }

    // ------------------------------------------------------------------------------------------
    // The member's record (T-156)
    // ------------------------------------------------------------------------------------------

    @Test
    void D165_theMembersRecord_countsEachSharedPlanAsItsCardShowsIt_andLeavesHiddenAndDeletedPostsOut()
            throws Exception {
        UUID trader = trader("Alice");
        closedPlan(trader, "TAKE_PROFIT", "20", true, true);
        closedPlan(trader, "STOP_LOSS", "-10", true, true);
        closedPlan(trader, "MANUAL", "5", true, true);
        closedPlan(trader, "LIQUIDATION", "-30", false, true);
        // A winner shared once its result was known: counted apart only (D-171).
        closedPlan(trader, "TAKE_PROFIT", "40", true, false);
        UUID waiting = plan(trader, "ACTIVE");
        UUID cancelled = plan(trader, "ACTIVE");
        UUID open = plan(trader, "EXECUTED");
        filled(TradeRow.open(trader, pair, Instant.now().minus(1, ChronoUnit.HOURS))
                .simulated(open)
                .stop("90")
                .risk("10")
                .insert(sql));
        as(trader, post(POSTS), sharing("Waiting", waiting, null)).andExpect(status().isCreated());
        as(trader, post(POSTS), sharing("Cancelled", cancelled, null)).andExpect(status().isCreated());
        as(trader, post(POSTS), sharing("Open trade", open, null)).andExpect(status().isCreated());
        sql.sql("update trading_plan set plan_status = 'CANCELLED', cancelled_at = ? where plan_id = ?")
                .params(Timestamp.from(Instant.now()), cancelled)
                .update();
        String hidden = id(as(trader, post(POSTS), sharing("Hidden", plan(trader, "ACTIVE"), null)));
        String deleted = id(as(trader, post(POSTS), sharing("Deleted", plan(trader, "ACTIVE"), null)));
        sql.sql("update forum_post set post_status = 'HIDDEN' where post_id = ?")
                .param(UUID.fromString(hidden))
                .update();
        sql.sql("update forum_post set post_status = 'DELETED' where post_id = ?")
                .param(UUID.fromString(deleted))
                .update();

        mvc.perform(get(MEMBERS + trader + "/plan-record"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.shared").value(7))
                .andExpect(jsonPath("$.waiting").value(1))
                .andExpect(jsonPath("$.open").value(1))
                .andExpect(jsonPath("$.closed").value(4))
                .andExpect(jsonPath("$.takeProfit").value(1))
                .andExpect(jsonPath("$.stopLoss").value(1))
                .andExpect(jsonPath("$.otherCloses").value(2))
                .andExpect(jsonPath("$.notFilled").value(1))
                // The liquidation had no planned risk, so no R: (2.0 - 1.0 + 0.5) / 3.
                .andExpect(jsonPath("$.closedWithR").value(3))
                .andExpect(jsonPath("$.averageRealizedR").value(decimal("0.5")))
                .andExpect(jsonPath("$.sharedAfterClose").value(1));
    }

    @Test
    void D165_aMemberWhoSharedNothing_hasAnEmptyRecord_andAnUnknownMemberIsNotFound() throws Exception {
        UUID trader = trader("Bob");
        as(trader, post(POSTS), sharing("No plan", null, null)).andExpect(status().isCreated());

        mvc.perform(get(MEMBERS + trader + "/plan-record"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.shared").value(0))
                .andExpect(jsonPath("$.averageRealizedR").doesNotExist());
        mvc.perform(get(MEMBERS + UUID.randomUUID() + "/plan-record"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.messageCode").value("MSG41"));
    }

    @Test
    void D165_theRecord_followsTheJournal_onAFundingCorrection() throws Exception {
        UUID trader = trader("Carol");
        UUID record = closedPlan(trader, "TAKE_PROFIT", "20", true, true);
        mvc.perform(get(MEMBERS + trader + "/plan-record"))
                .andExpect(jsonPath("$.averageRealizedR").value(decimal("2.0")));

        sql.sql("update trading_journal set funding_fee_amount = -3 where journal_id = ?")
                .param(record)
                .update();

        mvc.perform(get(MEMBERS + trader + "/plan-record"))
                .andExpect(jsonPath("$.averageRealizedR").value(decimal("1.7")));
    }

    @Test
    void D165_thePlansTabOfAMember_listsOnlyTheirPostsThatShareAPlan() throws Exception {
        UUID trader = trader("Erin");
        UUID other = trader("Frank");
        String withPlan = id(as(trader, post(POSTS), sharing("With a plan", plan(trader, "ACTIVE"), null)));
        as(trader, post(POSTS), sharing("Only words", null, null)).andExpect(status().isCreated());
        as(other, post(POSTS), sharing("Not Erin's", plan(other, "ACTIVE"), null))
                .andExpect(status().isCreated());

        mvc.perform(get(POSTS).param("author", trader.toString()).param("withPlan", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(withPlan))
                .andExpect(jsonPath("$.items[0].plan.outcome.state").value("WAITING"));
        mvc.perform(get(POSTS).param("author", trader.toString()))
                .andExpect(jsonPath("$.items.length()").value(2));
    }

    @Test
    void D165_planFilter_ofMineTab_findsTheOwnersPostOfThatPlanOnly() throws Exception {
        UUID trader = trader("Gina");
        UUID other = trader("Hugo");
        UUID shared = plan(trader, "ACTIVE");
        UUID notShared = plan(trader, "ACTIVE");
        String post = id(as(trader, post(POSTS), sharing("Gina's plan", shared, null)));
        as(trader, post(POSTS), sharing("Another post", plan(trader, "ACTIVE"), null))
                .andExpect(status().isCreated());

        as(trader, get(POSTS).param("tab", "MINE").param("planId", shared.toString()), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(post));
        as(trader, get(POSTS).param("tab", "MINE").param("planId", notShared.toString()), null)
                .andExpect(jsonPath("$.items.length()").value(0));
        // Another member's own posts never hold it.
        as(other, get(POSTS).param("tab", "MINE").param("planId", shared.toString()), null)
                .andExpect(jsonPath("$.items.length()").value(0));
    }

    @Test
    void D165_planFilter_ofMineTab_keepsAHiddenPostAndDropsADeletedOne() throws Exception {
        UUID trader = trader("Ines");
        UUID plan = plan(trader, "ACTIVE");
        String post = id(as(trader, post(POSTS), sharing("Hidden later", plan, null)));

        // A hidden post still holds the plan (a second share is refused), so its owner still finds it.
        sql.sql("update forum_post set post_status = 'HIDDEN' where post_id = ?")
                .params(UUID.fromString(post))
                .update();
        as(trader, get(POSTS).param("tab", "MINE").param("planId", plan.toString()), null)
                .andExpect(jsonPath("$.items.length()").value(1));

        sql.sql("update forum_post set post_status = 'DELETED' where post_id = ?")
                .params(UUID.fromString(post))
                .update();
        as(trader, get(POSTS).param("tab", "MINE").param("planId", plan.toString()), null)
                .andExpect(jsonPath("$.items.length()").value(0));
    }

    @Test
    void D165_planFilter_notAnId_isRefused() throws Exception {
        UUID trader = trader("Jon");
        as(trader, get(POSTS).param("tab", "MINE").param("planId", "not-an-id"), null)
                .andExpect(status().isBadRequest());
    }

    /**
     * An executed plan of {@code owner} whose trade closed an hour ago with {@code realized} and no fee, then shared;
     * with {@code risked} its planned risk is 10, so its R is {@code realized / 10}. With {@code beforeClose} the post
     * says it was shared while the trade was open, 90 minutes ago. Returns the journal record.
     */
    private UUID closedPlan(UUID owner, String reason, String realized, boolean risked, boolean beforeClose)
            throws Exception {
        UUID plan = plan(owner, "EXECUTED");
        TradeRow row = TradeRow.closed(owner, pair, Instant.now().minus(1, ChronoUnit.HOURS))
                .simulated(plan)
                .amounts(realized, "0")
                .reason(reason);
        if (risked) {
            row.stop("90").risk("10");
        }
        UUID record = filled(row.insert(sql));
        String post = id(as(owner, post(POSTS), sharing("Closed " + reason, plan, null)));
        if (beforeClose) {
            sql.sql("""
                            update forum_post
                               set plan_snapshot = jsonb_set(plan_snapshot, '{sharedAt}', to_jsonb(?::text))
                             where post_id = ?""")
                    .params(Instant.now().minus(90, ChronoUnit.MINUTES).toString(), UUID.fromString(post))
                    .update();
        }
        return record;
    }

    // ------------------------------------------------------------------------------------------

    /** A decimal the API writes as a string, compared by value so its scale does not matter. */
    private static Matcher<Object> decimal(String expected) {
        return new CustomTypeSafeMatcher<>("a decimal equal to " + expected) {
            @Override
            protected boolean matchesSafely(Object actual) {
                return new BigDecimal(String.valueOf(actual)).compareTo(new BigDecimal(expected)) == 0;
            }
        };
    }

    /** Gives a simulated record the entry fee and role a plan's fill writes. */
    private UUID filled(UUID record) {
        sql.sql("update trading_journal set entry_fee_amount = 0, entry_liquidity = 'TAKER' where journal_id = ?")
                .param(record)
                .update();
        return record;
    }

    private ResultActions detail(String postId) throws Exception {
        return mvc.perform(get(POSTS + "/" + postId)).andExpect(status().isOk());
    }

    private ResultActions as(UUID trader, MockHttpServletRequestBuilder request, String body) throws Exception {
        return as(trader, UserRole.TRADER, request, body);
    }

    private ResultActions as(UUID user, UserRole role, MockHttpServletRequestBuilder request, String body)
            throws Exception {
        request.header(HttpHeaders.AUTHORIZATION, bearer(user, role));
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mvc.perform(request);
    }

    private static String id(ResultActions created) throws Exception {
        String body = created.andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString();
        return JsonPath.read(body, "$.id");
    }

    private static String sharing(String title, UUID plan, String sentiment) {
        return sharing(title, plan, sentiment, List.of());
    }

    private static String sharing(String title, UUID plan, String sentiment, List<String> coins) {
        StringBuilder json = new StringBuilder("{\"title\":\"")
                .append(title)
                .append("\",\"content\":\"Entry, stop and target on the card.\",\"marketType\":\"SPOT\",\"coins\":[");
        for (int n = 0; n < coins.size(); n++) {
            json.append(n == 0 ? "" : ",").append('"').append(coins.get(n)).append('"');
        }
        json.append(']');
        if (plan != null) {
            json.append(",\"planId\":\"").append(plan).append('"');
        }
        if (sentiment != null) {
            json.append(",\"sentiment\":\"").append(sentiment).append('"');
        }
        return json.append('}').toString();
    }

    private long postsOf(UUID author) {
        return sql.sql("select count(*) from forum_post where author_id = ?")
                .param(author)
                .query(Long.class)
                .single();
    }

    private UUID pair(String base) {
        UUID id = new MarketTestData(sql, Instant.now()).pair(base + "USDT", true, false, "TRADING", null, 0);
        pairs.add(id);
        return id;
    }

    /** A Spot LONG plan of {@code owner} on this test's pair: entry 100, stop 90, target 120, 1 % of 1000. */
    private UUID plan(UUID owner, String status) {
        UUID id = UUID.randomUUID();
        Instant created = Instant.now().minus(2, ChronoUnit.HOURS);
        Timestamp at = Timestamp.from(created);
        Timestamp activated = "DRAFT".equals(status) ? null : Timestamp.from(created.plusSeconds(60));
        Timestamp executed = "EXECUTED".equals(status) ? Timestamp.from(created.plusSeconds(120)) : null;
        sql.sql("""
                        insert into trading_plan (plan_id, user_id, pair_id, market_type, direction, entry_type,
                                                  entry_price, stop_loss_price, take_profit_price, capital_amount,
                                                  risk_percent, position_quantity, notional_value, risk_amount,
                                                  reward_amount, risk_reward_ratio, plan_status,
                                                  analysis_timeframe, activated_at,
                                                  executed_at, fill_price, fill_liquidity, created_at,
                                                  updated_at)
                        values (?, ?, ?, 'SPOT', 'LONG', 'LIMIT', 100, 90, 120, 1000, 1, 1, 100, 10, 20, 2, ?, '1h', ?, ?,
                                ?, ?, ?, ?)""")
                .params(
                        id,
                        owner,
                        pair,
                        status,
                        activated,
                        executed,
                        executed == null ? null : 100,
                        executed == null ? null : "TAKER",
                        at,
                        at)
                .update();
        return id;
    }

    private UUID trader(String displayName) {
        return account(UserRole.TRADER, displayName);
    }

    private UUID account(UserRole role, String displayName) {
        UUID id = UUID.randomUUID();
        Timestamp now = Timestamp.from(Instant.now());
        sql.sql("""
                        insert into user_account (user_id, email, password_hash, role, account_status, created_at,
                                                  updated_at)
                        values (?, ?, 'x', ?, 'ACTIVE', ?, ?)""").params(id, id + "@t154.invalid", role.name(), now, now).update();
        sql.sql("""
                        insert into user_profile (user_id, display_name, created_at, updated_at)
                        values (?, ?, ?, ?)""").params(id, displayName, now, now).update();
        accounts.add(id);
        return id;
    }

    private String bearer(UUID userId, UserRole role) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(JwtConfig.ISSUER)
                .subject(userId.toString())
                .issuedAt(now)
                .expiresAt(now.plusSeconds(900))
                .claim(JwtConfig.ROLE_CLAIM, role.name())
                .build();
        return "Bearer "
                + jwtEncoder
                        .encode(JwtEncoderParameters.from(
                                JwsHeader.with(JwtConfig.ALGORITHM).build(), claims))
                        .getTokenValue();
    }
}
