package com.cryptopilot.ai.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cryptopilot.ai.AiServiceException;
import com.cryptopilot.ai.calculator.QuotaDay;
import com.cryptopilot.ai.client.AiServiceClient;
import com.cryptopilot.ai.model.PerformanceReviewAnswer;
import com.cryptopilot.ai.model.PerformanceReviewCall;
import com.cryptopilot.ai.model.PerformanceReviewContent;
import com.cryptopilot.ai.model.PerformanceReviewTexts;
import com.cryptopilot.ai.model.ReviewPoint;
import com.cryptopilot.auth.config.JwtConfig;
import com.cryptopilot.journal.TradeRow;
import com.cryptopilot.market.MarketTestData;
import com.cryptopilot.support.TestcontainersConfig;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * The AI review of the performance end to end against the real schema, billing and journal (T-163, D-169 (5)); only
 * the AI Service is replaced.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
class PerformanceReviewApiTest {

    private static final String REVIEW = "/api/v1/ai/performance-review?source=ALL";
    private static final String PRO_MONTHLY = "019b76da-a800-7002-8000-000000000002";
    private static final String PREMIUM_MONTHLY = "019b76da-a800-7002-8000-000000000004";

    private static final PerformanceReviewTexts WRITTEN = new PerformanceReviewTexts(
            new PerformanceReviewContent(
                    "Ba lệnh, kỳ vọng dương.",
                    List.of(new ReviewPoint("Thắng nhiều hơn thua.", List.of("WIN_RATE_PCT"))),
                    List.of(new ReviewPoint("Một điểm không có số liệu.", List.of("MADE_UP"))),
                    List.of(
                            new ReviewPoint("Giữ nguyên SL.", List.of("EXPECTANCY_R", "MADE_UP")),
                            new ReviewPoint("Ghi nhật ký mỗi lệnh.", List.of("TRADES")))),
            new PerformanceReviewContent(
                    "Three trades, positive expectancy.",
                    List.of(new ReviewPoint("More wins than losses.", List.of("WIN_RATE_PCT"))),
                    List.of(),
                    List.of(new ReviewPoint("When a trade is open, keep its SL.", List.of("EXPECTANCY_R")))));

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcClient sql;

    @Autowired
    private JwtEncoder jwtEncoder;

    @Autowired
    private Clock clock;

    @MockitoBean
    private AiServiceClient client;

    private final List<UUID> accounts = new ArrayList<>();
    private final List<UUID> pairs = new ArrayList<>();
    private UUID premium;

    @BeforeEach
    void setUp() {
        premium = account();
        subscribe(premium, PREMIUM_MONTHLY);
    }

    @AfterEach
    void removeRows() {
        for (UUID account : accounts) {
            sql.sql("delete from trading_journal where user_id = ?")
                    .param(account)
                    .update();
            sql.sql("delete from ai_performance_review where user_id = ?")
                    .param(account)
                    .update();
            sql.sql("delete from ai_conversation where user_id = ?")
                    .param(account)
                    .update();
            sql.sql("""
                    delete from user_subscription where order_id in
                        (select order_id from subscription_order where user_id = ?)""").param(account).update();
            sql.sql("delete from subscription_order where user_id = ?")
                    .param(account)
                    .update();
            sql.sql("delete from user_account where user_id = ?").param(account).update();
        }
        pairs.forEach(new MarketTestData(sql, Instant.now())::remove);
    }

    @Test
    void D169_belowPremium_theReviewIsRefusedWithMsg29() throws Exception {
        UUID pro = account();
        subscribe(pro, PRO_MONTHLY);

        as(pro, post(REVIEW))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.messageCode").value("MSG29"));
        as(pro, get(REVIEW)).andExpect(status().isForbidden());
        verify(client, never()).reviewPerformance(any());
    }

    @Test
    void D169_withoutAClosedTrade_nothingIsAskedAndNoQuotaIsUsed() throws Exception {
        as(premium, post(REVIEW))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.messageCode").value("MSG43"));
        verify(client, never()).reviewPerformance(any());
    }

    @Test
    void D169_aReview_sendsOnlyAggregates_keepsCitedFiguresOnly_andUsesOneQuestion() throws Exception {
        trades();
        when(client.reviewPerformance(any())).thenReturn(new PerformanceReviewAnswer(WRITTEN, "gemini-test", 900, 300));

        as(premium, post(REVIEW))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary").value("Ba lệnh, kỳ vọng dương."))
                .andExpect(jsonPath("$.strengths[0].evidence[0]").value("WIN_RATE_PCT"))
                .andExpect(jsonPath("$.weaknesses.length()").value(0))
                .andExpect(jsonPath("$.actions.length()").value(2))
                .andExpect(jsonPath("$.actions[0].evidence.length()").value(1))
                .andExpect(jsonPath("$.trades").value(3))
                .andExpect(jsonPath("$.currentTrades").value(3))
                .andExpect(jsonPath("$.language").value("vi"))
                .andExpect(jsonPath("$.cached").value(false))
                .andExpect(jsonPath("$.stale").value(false))
                .andExpect(jsonPath("$.disclaimer").isNotEmpty())
                .andExpect(jsonPath("$.quota.used").value(1));

        ArgumentCaptor<PerformanceReviewCall> sent = ArgumentCaptor.forClass(PerformanceReviewCall.class);
        verify(client).reviewPerformance(sent.capture());
        PerformanceReviewCall call = sent.getValue();
        assertThat(call.model()).as("the active configuration's model").isEqualTo(activeModel());
        assertThat(call.maxOutputTokens())
                .as("both languages in one call (D-173)")
                .isGreaterThanOrEqualTo(3000);
        assertThat(call.facts())
                .containsEntry("TRADES", 3L)
                .containsEntry("WIN_RATE_PCT", "66.7")
                .containsEntry("NET_PNL", "25.00")
                .containsKeys(
                        "EXPECTANCY_R",
                        "AS_PLANNED_TRADES",
                        "BREACH_MANUAL_CLOSE_TRADES",
                        "MIN_TRADES",
                        "AFTER_LOSS_TRADES",
                        "NOT_AFTER_LOSS_TRADES");
        assertThat(call.facts().keySet()).allMatch(code -> code.matches("[A-Z][A-Z0-9_]+"));
        assertThat(call.facts().values().toString())
                .as("no pair, id or note leaves (BR-51)")
                .doesNotContain("USDT")
                .doesNotContain(premium.toString());
        assertThat(sql.sql("select review_status from ai_performance_review where user_id = ?")
                        .param(premium)
                        .query(String.class)
                        .single())
                .isEqualTo("COMPLETED");
        assertThat(sql.sql("select count(*) from ai_performance_review where user_id = ?")
                        .param(premium)
                        .query(Long.class)
                        .single())
                .as("one row for both languages")
                .isEqualTo(1);
    }

    @Test
    void D173_theOtherLanguage_isReadBackFreeFromTheSameReview() throws Exception {
        trades();
        when(client.reviewPerformance(any())).thenReturn(new PerformanceReviewAnswer(WRITTEN, "gemini-test", 1, 1));
        as(premium, get(REVIEW)).andExpect(status().isNoContent());
        as(premium, post(REVIEW)).andExpect(status().isOk());

        as(premium, post(REVIEW))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cached").value(true))
                .andExpect(jsonPath("$.quota.used").value(1));
        as(premium, get(REVIEW + "&language=en"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary").value("Three trades, positive expectancy."))
                .andExpect(jsonPath("$.language").value("en"))
                .andExpect(jsonPath("$.cached").value(true))
                .andExpect(jsonPath("$.stale").value(false));
        as(premium, post(REVIEW + "&language=en"))
                .andExpect(jsonPath("$.cached").value(true))
                .andExpect(jsonPath("$.quota.used").value(1));
        verify(client, times(1)).reviewPerformance(any());
    }

    @Test
    void D173_theSameFiguresUnderOtherFilters_areReadBackFree() throws Exception {
        trades();
        when(client.reviewPerformance(any())).thenReturn(new PerformanceReviewAnswer(WRITTEN, "gemini-test", 1, 1));
        as(premium, post(REVIEW)).andExpect(status().isOk());

        as(premium, post(REVIEW + "&to=" + LocalDate.now(ZoneOffset.ofHours(7)).plusDays(3)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cached").value(true))
                .andExpect(jsonPath("$.quota.used").value(1));
        verify(client, times(1)).reviewPerformance(any());
    }

    @Test
    void D173_aRowWrittenBeforeT165_isShownStale_inItsOwnLanguageOnly() throws Exception {
        trades();
        Timestamp at = Timestamp.from(Instant.now().minus(2, ChronoUnit.DAYS));
        sql.sql("""
                        insert into ai_performance_review (review_id, user_id, filter_key, trades, review_status,
                                                           review, created_at, updated_at, version)
                        values (?, ?, ?, 2, 'COMPLETED', cast(? as jsonb), ?, ?, 0)""")
                .params(UUID.randomUUID(), premium, "from=-;to=-;market=ALL;source=ALL;pair=-;strategy=-", """
                        {"vi":{"summary":"Bản cũ.","strengths":[],"weaknesses":[],
                               "actions":[{"text":"Giữ SL.","evidence":["TRADES"]}]}}""", at, at)
                .update();

        as(premium, get(REVIEW))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary").value("Bản cũ."))
                .andExpect(jsonPath("$.trades").value(2))
                .andExpect(jsonPath("$.currentTrades").value(3))
                .andExpect(jsonPath("$.stale").value(true));
        as(premium, get(REVIEW + "&language=en")).andExpect(status().isNoContent());
    }

    @Test
    void D173_rowsWrittenBeforeT165InEachLanguage_showTheNewestOneOfTheLanguageAsked() throws Exception {
        trades();
        String filter = "from=-;to=-;market=ALL;source=ALL;pair=-;strategy=-";
        oldReview(filter, "vi", "Bản tiếng Việt.", Instant.now().minus(3, ChronoUnit.HOURS));
        oldReview(filter, "en", "The English one.", Instant.now().minus(2, ChronoUnit.HOURS));

        as(premium, get(REVIEW))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary").value("Bản tiếng Việt."))
                .andExpect(jsonPath("$.stale").value(true));
        as(premium, get(REVIEW + "&language=en"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary").value("The English one."));
    }

    @Test
    void D173_aNewTrade_marksTheReviewStale_andWritingAgainUsesAQuestion() throws Exception {
        UUID pair = trades();
        when(client.reviewPerformance(any())).thenReturn(new PerformanceReviewAnswer(WRITTEN, "gemini-test", 1, 1));
        as(premium, post(REVIEW)).andExpect(status().isOk());
        TradeRow.closed(premium, pair, Instant.now().minus(1, ChronoUnit.HOURS))
                .amounts("5", "0")
                .insert(sql);

        as(premium, get(REVIEW))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.trades").value(3))
                .andExpect(jsonPath("$.currentTrades").value(4))
                .andExpect(jsonPath("$.stale").value(true));
        as(premium, post(REVIEW))
                .andExpect(jsonPath("$.trades").value(4))
                .andExpect(jsonPath("$.cached").value(false))
                .andExpect(jsonPath("$.stale").value(false))
                .andExpect(jsonPath("$.quota.used").value(2));
    }

    @Test
    void D169_aFailedReview_answersMsg31_andUsesNoQuota() throws Exception {
        trades();
        when(client.reviewPerformance(any()))
                .thenThrow(new AiServiceException(AiServiceException.UNREACHABLE, true, "down"));

        as(premium, post(REVIEW))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.messageCode").value("MSG31"));
        as(premium, get("/api/v1/ai/quota")).andExpect(jsonPath("$.used").value(0));
        assertThat(sql.sql("select review_status from ai_performance_review where user_id = ?")
                        .param(premium)
                        .query(String.class)
                        .single())
                .isEqualTo("FAILED");
    }

    @Test
    void D169_aReviewWhoseActionsCiteNoFigureSent_isAFailure() throws Exception {
        trades();
        PerformanceReviewContent ungrounded = new PerformanceReviewContent(
                "Mua thêm.", List.of(), List.of(), List.of(new ReviewPoint("Mua BTC.", List.of("BTC_PRICE"))));
        when(client.reviewPerformance(any()))
                .thenReturn(new PerformanceReviewAnswer(
                        new PerformanceReviewTexts(WRITTEN.vi(), ungrounded), "gemini-test", 1, 1));

        as(premium, post(REVIEW))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.messageCode").value("MSG31"));
        as(premium, get("/api/v1/ai/quota")).andExpect(jsonPath("$.used").value(0));
    }

    @Test
    void BR50_aReviewCountsWithTheQuestions_andIsRefusedWithMsg30_onceTheDayIsUsedUp() throws Exception {
        trades();
        int limit = sql.sql("select ai_daily_quota from subscription_package where package_id = ?")
                .param(UUID.fromString(PREMIUM_MONTHLY))
                .query(Integer.class)
                .single();
        UUID conversation = UUID.randomUUID();
        Timestamp at = Timestamp.from(QuotaDay.start(clock.instant()).plusSeconds(1));
        sql.sql("""
                        insert into ai_conversation (conversation_id, user_id, created_at, updated_at, version)
                        values (?, ?, ?, ?, 0)""").params(conversation, premium, at, at).update();
        for (int i = 0; i < limit; i++) {
            sql.sql("""
                            insert into ai_message (message_id, conversation_id, sender_role, content, message_status,
                                                    created_at, updated_at, version)
                            values (?, ?, 'USER', 'q', 'COMPLETED', ?, ?, 0)""").params(UUID.randomUUID(), conversation, at, at).update();
        }

        as(premium, post(REVIEW))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.messageCode").value("MSG30"));
        verify(client, never()).reviewPerformance(any());
    }

    /** Three closed trades with a 10-unit risk: +20, +10 and -5 net, the last two closed by hand. */
    private UUID trades() {
        String symbol = "RV" + Long.toString(System.nanoTime() % 1_000_000_000L) + "USDT";
        UUID pair = new MarketTestData(sql, Instant.now()).pair(symbol, true, true, "TRADING", "TRADING", 0);
        pairs.add(pair);
        Instant yesterday = Instant.now().minus(1, ChronoUnit.DAYS);
        TradeRow.closed(premium, pair, yesterday)
                .stop("90")
                .risk("10")
                .amounts("20", "0")
                .reason("TAKE_PROFIT")
                .insert(sql);
        TradeRow.closed(premium, pair, yesterday.plusSeconds(60))
                .stop("90")
                .risk("10")
                .amounts("10", "0")
                .insert(sql);
        TradeRow.closed(premium, pair, yesterday.plusSeconds(120))
                .stop("90")
                .risk("10")
                .amounts("-5", "0")
                .insert(sql);
        return pair;
    }

    private void oldReview(String filterKey, String language, String summary, Instant at) {
        sql.sql("""
                        insert into ai_performance_review (review_id, user_id, filter_key, trades, review_status,
                                                           review, created_at, updated_at, version)
                        values (?, ?, ?, 2, 'COMPLETED', jsonb_build_object(?, cast(? as jsonb)), ?, ?, 0)""")
                .params(
                        UUID.randomUUID(),
                        premium,
                        filterKey,
                        language,
                        "{\"summary\":\"" + summary + "\",\"actions\":[{\"text\":\"x\",\"evidence\":[\"TRADES\"]}]}",
                        Timestamp.from(at),
                        Timestamp.from(at))
                .update();
    }

    private String activeModel() {
        return sql.sql("select model_name from ai_configuration where is_active")
                .query(String.class)
                .single();
    }

    private UUID account() {
        UUID id = UUID.randomUUID();
        Timestamp at = Timestamp.from(Instant.now());
        sql.sql("""
                        insert into user_account (user_id, email, password_hash, role, account_status, created_at,
                                                  updated_at)
                        values (?, ?, 'x', 'TRADER', 'ACTIVE', ?, ?)""").params(id, id + "@ai-assistant.invalid", at, at).update();
        accounts.add(id);
        return id;
    }

    private void subscribe(UUID user, String packageId) {
        UUID order = UUID.randomUUID();
        Instant now = Instant.now();
        sql.sql("""
                        insert into subscription_order (order_id, user_id, package_id, order_code, amount, currency,
                                                        payment_gateway, order_status, created_at, paid_at,
                                                        expires_at, updated_at, version)
                        values (?, ?, ?, ?, 99000, 'VND', 'VNPAY', 'PAID', ?, ?, ?, ?, 0)""")
                .params(
                        order,
                        user,
                        UUID.fromString(packageId),
                        "AI-" + order,
                        Timestamp.from(now),
                        Timestamp.from(now),
                        Timestamp.from(now.plusSeconds(900)),
                        Timestamp.from(now))
                .update();
        sql.sql("""
                        insert into user_subscription (subscription_id, order_id, start_at, end_at,
                                                       subscription_status, created_at, updated_at, version)
                        values (?, ?, ?, ?, 'ACTIVE', ?, ?, 0)""")
                .params(
                        UUID.randomUUID(),
                        order,
                        Timestamp.from(now.minusSeconds(60)),
                        Timestamp.from(now.plus(30, ChronoUnit.DAYS)),
                        Timestamp.from(now),
                        Timestamp.from(now))
                .update();
    }

    private ResultActions as(UUID user, MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header(HttpHeaders.AUTHORIZATION, bearer(user)));
    }

    private String bearer(UUID userId) {
        Instant issued = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(JwtConfig.ISSUER)
                .subject(userId.toString())
                .issuedAt(issued)
                .expiresAt(issued.plusSeconds(900))
                .claim(JwtConfig.ROLE_CLAIM, "TRADER")
                .build();
        return "Bearer "
                + jwtEncoder
                        .encode(JwtEncoderParameters.from(
                                JwsHeader.with(JwtConfig.ALGORITHM).build(), claims))
                        .getTokenValue();
    }
}
