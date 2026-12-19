package com.cryptopilot.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cryptopilot.support.TestcontainersConfig;
import com.jayway.jsonpath.JsonPath;
import com.jayway.jsonpath.PathNotFoundException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The OpenAPI document of TECHNICAL_DESIGN 8: served at {@code /v3/api-docs} to anyone where it is enabled, listing
 * every HTTP operation of auth, user, market and analysis, with decimals described as strings and the bearer scheme on the
 * operations that need a session — and switched off by the {@code prod} profile.
 *
 * <p>Rule: TECHNICAL_DESIGN 1.3, 5.4 and 8; SRS 3.1.3.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
class OpenApiDocsTest {

    /** Every path the controllers map, and the number of operations under them. */
    private static final Set<String> PATHS = Set.of(
            "/api/v1/auth/register",
            "/api/v1/auth/verify-email",
            "/api/v1/auth/resend-verification",
            "/api/v1/auth/login",
            "/api/v1/auth/refresh",
            "/api/v1/auth/logout",
            "/api/v1/auth/forgot-password",
            "/api/v1/auth/reset-password",
            "/api/v1/me/password",
            "/api/v1/me/profile",
            "/api/v1/me/notification-preferences",
            "/api/v1/me/community-profile",
            "/api/v1/me/profile-images/upload-signature",
            "/api/v1/me/risk-profile",
            "/api/v1/me/risk-questionnaire",
            "/api/v1/me/devices",
            "/api/v1/me/devices/{deviceId}",
            "/api/v1/market/pairs",
            "/api/v1/market/coins",
            "/api/v1/market/status",
            "/api/v1/market/{market}/{symbol}/candles",
            "/api/v1/market/{market}/{symbol}/depth",
            "/api/v1/market/{market}/{symbol}/trades",
            "/api/v1/market/spot/{symbol}/stats",
            "/api/v1/market/futures/{symbol}/stats",
            "/api/v1/market/futures/{symbol}/metrics",
            "/api/v1/analysis/{market}/{symbol}",
            "/api/v1/plans",
            "/api/v1/plans/calculate",
            "/api/v1/plans/{id}",
            "/api/v1/journal",
            "/api/v1/journal/{id}",
            "/api/v1/journal/{id}/review",
            "/api/v1/journal/{id}/chart-image/upload-signature",
            "/api/v1/strategies",
            "/api/v1/journal/performance/summary",
            "/api/v1/journal/performance/by-coin",
            "/api/v1/journal/performance/by-strategy",
            "/api/v1/journal/performance/by-market",
            "/api/v1/journal/performance/equity-curve",
            "/api/v1/journal/performance/insights",
            "/api/v1/plans/{id}/activate",
            "/api/v1/plans/{id}/cancel",
            "/api/v1/plans/{id}/close-estimate",
            "/api/v1/plans/{id}/close-position",
            "/api/v1/plans/{id}/position-levels",
            "/api/v1/paper/account",
            "/api/v1/paper/wallets/{wallet}",
            "/api/v1/paper/resets",
            "/api/v1/paper/transfers",
            "/api/v1/paper/ledger",
            "/api/v1/paper/orders",
            "/api/v1/paper/orders/open",
            "/api/v1/paper/orders/{orderId}",
            "/api/v1/paper/orders/{orderId}/cancel",
            "/api/v1/paper/orders/{orderId}/replace",
            "/api/v1/paper/orders/export",
            "/api/v1/paper/fills",
            "/api/v1/paper/fills/export",
            "/api/v1/paper/order-lists",
            "/api/v1/paper/order-lists/{listId}",
            "/api/v1/paper/order-lists/{listId}/cancel",
            "/api/v1/paper/spot/pnl",
            "/api/v1/paper/equity",
            "/api/v1/paper/pnl/analysis",
            "/api/v1/admin/paper/overview",
            "/api/v1/market/{market}/{symbol}/chart-candles",
            "/api/v1/analysis/latency-samples",
            "/api/v1/admin/latency",
            "/api/v1/paper/futures/accountConfig",
            "/api/v1/paper/futures/commissionRate",
            "/api/v1/paper/futures/positionSide/dual",
            "/api/v1/paper/futures/symbolConfig",
            "/api/v1/paper/futures/leverage",
            "/api/v1/paper/futures/marginType",
            "/api/v1/paper/futures/leverageBracket",
            "/api/v1/paper/futures/order",
            "/api/v1/paper/futures/order/warnings",
            "/api/v1/paper/futures/allOpenOrders",
            "/api/v1/paper/futures/openOrders",
            "/api/v1/paper/futures/allOrders",
            "/api/v1/paper/futures/userTrades",
            "/api/v1/paper/futures/positionRisk",
            "/api/v1/paper/futures/account",
            "/api/v1/paper/futures/balance",
            "/api/v1/paper/futures/positionMargin",
            "/api/v1/paper/futures/positionMargin/history",
            "/api/v1/paper/futures/closePosition",
            "/api/v1/paper/futures/algoOrder",
            "/api/v1/paper/futures/algoOpenOrders",
            "/api/v1/paper/futures/openAlgoOrders",
            "/api/v1/paper/futures/allAlgoOrders",
            "/api/v1/paper/futures/forceOrders",
            "/api/v1/paper/futures/income",
            "/api/v1/paper/futures/positionHistory",
            "/api/v1/paper/futures/calculator/pnl",
            "/api/v1/paper/futures/calculator/target",
            "/api/v1/paper/futures/calculator/liquidation",
            "/api/v1/paper/futures/calculator/maxOpen",
            "/api/v1/paper/futures/calculator/openPrice",
            "/api/v1/watchlist",
            "/api/v1/watchlist/{id}",
            "/api/v1/chart-drawings",
            "/api/v1/chart-drawings/{id}",
            "/api/v1/chart-layouts",
            "/api/v1/chart-layouts/{id}",
            "/api/v1/alerts",
            "/api/v1/alerts/{id}",
            "/api/v1/alerts/{id}/pause",
            "/api/v1/alerts/{id}/resume",
            "/api/v1/posts",
            "/api/v1/posts/pinned",
            "/api/v1/posts/{id}",
            "/api/v1/admin/announcements",
            "/api/v1/admin/announcements/{id}",
            "/api/v1/media/upload-signature",
            "/api/v1/admin/media/upload-signature",
            "/api/v1/posts/{postId}/comments",
            "/api/v1/comments/{id}",
            "/api/v1/posts/{id}/like",
            "/api/v1/posts/{id}/save",
            "/api/v1/comments/{id}/like",
            "/api/v1/posts/{id}/reports",
            "/api/v1/admin/reports-queue",
            "/api/v1/admin/reports-queue/{postId}",
            "/api/v1/admin/reports-queue/{postId}/decision",
            "/api/v1/admin/posts/{id}",
            "/api/v1/admin/posts/{id}/restore",
            "/api/v1/admin/hidden-posts",
            "/api/v1/posts/coins/{symbol}/discussion",
            "/api/v1/academy/topics",
            "/api/v1/academy/articles",
            "/api/v1/academy/articles/{slug}",
            "/api/v1/academy/path",
            "/api/v1/academy/terms",
            "/api/v1/me/academy/progress",
            "/api/v1/me/academy/progress/{slug}",
            "/api/v1/admin/academy/articles",
            "/api/v1/admin/academy/articles/{id}",
            "/api/v1/admin/academy/articles/{id}/publish",
            "/api/v1/admin/academy/articles/{id}/hide",
            "/api/v1/admin/academy/terms",
            "/api/v1/admin/academy/terms/{id}",
            "/api/v1/admin/academy/topics",
            "/api/v1/admin/academy/topics/{id}",
            "/api/v1/admin/academy/covers/upload-signature",
            "/api/v1/posts/trending-coins",
            "/api/v1/posts/coin-sentiment",
            "/api/v1/posts/{id}/vote",
            "/api/v1/community/influencers",
            "/api/v1/community/members/{memberId}",
            "/api/v1/community/members/{memberId}/follow",
            "/api/v1/community/members/{memberId}/followers",
            "/api/v1/community/members/{memberId}/following",
            "/api/v1/community/members/{memberId}/token-mentions",
            "/api/v1/community/members/{memberId}/comments",
            "/api/v1/community/members/{memberId}/reactions",
            "/api/v1/community/members/{memberId}/plan-record",
            "/api/v1/community/members/{memberId}/block",
            "/api/v1/community/blocks",
            "/api/v1/community/members",
            "/api/v1/comments/{id}/reports",
            "/api/v1/admin/comment-reports-queue",
            "/api/v1/admin/comment-reports-queue/{commentId}",
            "/api/v1/admin/comment-reports-queue/{commentId}/decision",
            "/api/v1/admin/comments/{id}/restore",
            "/api/v1/notifications",
            "/api/v1/notifications/unread-count",
            "/api/v1/notifications/{id}/read",
            "/api/v1/notifications/read-all",
            "/api/v1/admin/pairs",
            "/api/v1/admin/market/maintenance",
            "/api/v1/admin/market/incidents",
            "/api/v1/admin/market/resume",
            "/api/v1/market/fallback",
            "/api/v1/market/fallback/candles",
            "/api/v1/admin/pairs/exchange-symbols",
            "/api/v1/admin/pairs/{id}",
            "/api/v1/admin/pairs/{id}/brackets",
            "/api/v1/admin/settings",
            "/api/v1/admin/settings/{key}",
            "/api/v1/admin/users",
            "/api/v1/admin/users/{id}",
            "/api/v1/admin/users/{id}/lock",
            "/api/v1/admin/users/{id}/unlock",
            "/api/v1/admin/users/{id}/ban",
            "/api/v1/admin/users/{id}/role",
            "/api/v1/admin/dashboard",
            "/api/v1/admin/reports",
            "/api/v1/admin/reports/export",
            "/api/v1/admin/audit-log",
            "/api/v1/admin/audit-log/export",
            "/api/v1/admin/system-events",
            "/api/v1/admin/system-health",
            "/api/v1/admin/pairs/bracket-templates",
            "/api/v1/admin/news-sources",
            "/api/v1/admin/news-sources/{id}",
            "/api/v1/admin/news-sources/{id}/crawl-logs",
            "/api/v1/news",
            "/api/v1/news/{articleId}",
            "/api/v1/admin/news-sources/{id}/crawl",
            "/api/v1/admin/news-articles",
            "/api/v1/admin/news-articles/sentiment-summary",
            "/api/v1/admin/news-articles/{id}/hide",
            "/api/v1/admin/news-articles/{id}/restore",
            "/api/v1/admin/news-articles/{id}/summarize",
            "/api/v1/ai/conversations",
            "/api/v1/ai/conversations/{id}",
            "/api/v1/ai/conversations/{id}/messages",
            "/api/v1/ai/quota",
            "/api/v1/ai/performance-review",
            "/api/v1/admin/ai-configurations",
            "/api/v1/admin/ai-configurations/{id}/activate",
            "/api/v1/admin/ai-keys",
            "/api/v1/billing/packages",
            "/api/v1/billing/gateways",
            "/api/v1/billing/orders/quote",
            "/api/v1/billing/orders",
            "/api/v1/billing/orders/{orderCode}",
            "/api/v1/billing/orders/{orderCode}/cancel",
            "/api/v1/billing/subscription",
            "/api/v1/billing/ipn/sepay",
            "/api/v1/billing/ipn/momo",
            "/api/v1/admin/orders",
            "/api/v1/admin/orders/{orderCode}",
            "/api/v1/admin/orders/{orderCode}/reconcile",
            "/api/v1/admin/orders/{orderCode}/handled",
            "/api/v1/admin/packages",
            "/api/v1/admin/packages/{packageId}",
            "/api/v1/admin/packages/{packageId}/active",
            "/api/v1/admin/packages/tiers/{tier}/limits");

    private static final int OPERATIONS = 296;

    @Autowired
    private MockMvc mvc;

    @Test
    void TD8_theDocument_isServedToAGuest_andListsEveryOperation() throws Exception {
        String body = mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();

        Map<String, Map<String, Object>> paths = JsonPath.read(body, "$.paths");
        assertThat(paths.keySet()).containsExactlyInAnyOrderElementsOf(PATHS);
        int operations = 0;
        for (Map<String, Object> path : paths.values()) {
            operations += (int) path.keySet().stream()
                    .filter(key ->
                            Set.of("get", "put", "post", "delete", "patch").contains(key))
                    .count();
        }
        assertThat(operations).isEqualTo(OPERATIONS);
        assertThat((String) JsonPath.read(body, "$.info.title")).isEqualTo("CryptoPilot API");
    }

    /** TECHNICAL_DESIGN 5.4: a decimal travels as a string, and the document says so. */
    @Test
    void TD54_decimals_areDescribedAsStrings() throws Exception {
        String body = mvc.perform(get("/v3/api-docs")).andReturn().getResponse().getContentAsString();

        assertThat((String) JsonPath.read(body, "$.components.schemas.PairResponse.properties.tickSize.type"))
                .isEqualTo("string");
        assertThat((String) JsonPath.read(body, "$.components.schemas.PairResponse.properties.tickSize.format"))
                .isEqualTo("decimal");
    }

    /** SCR-21: the detail documents the fields of a list row at the top level, beside the review. */
    @Test
    void UC22_theEntryDetail_documentsTheRowFieldsBesideTheReview() throws Exception {
        String body = mvc.perform(get("/v3/api-docs")).andReturn().getResponse().getContentAsString();

        Map<String, Object> properties =
                JsonPath.read(body, "$.components.schemas.JournalEntryDetailResponse.properties");
        assertThat(properties).containsKeys("id", "strategyName", "netPnl", "setupDescription", "chartImageUrl");
        assertThat(properties).doesNotContainKey("entry");
    }

    /** D-140: each list names the column of its period and the default of its source. */
    @Test
    void D140_theDescriptions_nameThePeriodColumnAndTheSourceDefault() throws Exception {
        String body = mvc.perform(get("/v3/api-docs")).andReturn().getResponse().getContentAsString();

        assertThat(parameter(body, "/api/v1/journal", "from")).contains("entry_time");
        assertThat(parameter(body, "/api/v1/journal", "to")).contains("entry_time");
        assertThat(parameter(body, "/api/v1/journal", "source")).contains("default ALL");
        assertThat(parameter(body, "/api/v1/journal", "market")).contains("ALL");
        String summary = "/api/v1/journal/performance/summary";
        assertThat(parameter(body, summary, "from")).contains("exit_time");
        assertThat(parameter(body, summary, "to")).contains("exit_time");
        assertThat(parameter(body, summary, "source")).contains("default SIMULATED");
    }

    private static String parameter(String body, String path, String name) {
        List<String> descriptions =
                JsonPath.read(body, "$.paths['" + path + "'].get.parameters[?(@.name == '" + name + "')].description");
        return String.join(" ", descriptions);
    }

    /** D-76: a line cross has no threshold, and the MSG26 confirmation may name the count it confirms. */
    @Test
    @SuppressWarnings("unchecked") // T-054: the schema object of a JSON document is read as a raw map
    void D76_theThresholdIsOptional_andTheRemovalTakesAnOptionalExpectedCount() throws Exception {
        String body = mvc.perform(get("/v3/api-docs")).andReturn().getResponse().getContentAsString();

        Map<String, Object> alert = JsonPath.read(body, "$.components.schemas.AlertResponse");
        assertThat((Map<String, Object>) alert.get("properties")).containsKey("threshold");
        assertThat((java.util.List<Object>) alert.getOrDefault("required", java.util.List.of()))
                .doesNotContain("threshold");
        java.util.List<Map<String, Object>> parameters = JsonPath.read(
                body, "$.paths['/api/v1/watchlist/{id}'].delete.parameters[?(@.name == 'expectedAlertCount')]");
        assertThat(parameters).singleElement().satisfies(p -> assertThat(p.get("required"))
                .isNotEqualTo(true));
    }

    /** The session-only operations name the bearer scheme; sign-in and the market data do not. */
    @Test
    void SRS313_onlyTheOperationsThatNeedASession_nameTheBearerScheme() throws Exception {
        String body = mvc.perform(get("/v3/api-docs")).andReturn().getResponse().getContentAsString();

        assertThat(securityOf(body, "/api/v1/me/profile", "get")).containsExactly(OpenApiConfig.BEARER);
        assertThat(securityOf(body, "/api/v1/me/password", "put")).containsExactly(OpenApiConfig.BEARER);
        assertThat(securityOf(body, "/api/v1/me/devices", "post")).containsExactly(OpenApiConfig.BEARER);
        assertThat(securityOf(body, "/api/v1/analysis/{market}/{symbol}", "get"))
                .containsExactly(OpenApiConfig.BEARER);
        assertThat(securityOf(body, "/api/v1/plans", "post")).containsExactly(OpenApiConfig.BEARER);
        assertThat(securityOf(body, "/api/v1/auth/login", "post")).isEmpty();
        assertThat(securityOf(body, "/api/v1/market/pairs", "get")).isEmpty();
        assertThat((String) JsonPath.read(body, "$.components.securitySchemes.bearerAuth.scheme"))
                .isEqualTo("bearer");
    }

    /** TP-A (D-111, D-112): the plan's validity fields, the STOP entry and the INVALIDATED status are documented. */
    @Test
    @SuppressWarnings("unchecked") // TP-A: the schema object of a JSON document is read as a raw map
    void D111_thePlanSchemas_documentTheValidityFields() throws Exception {
        String body = mvc.perform(get("/v3/api-docs")).andReturn().getResponse().getContentAsString();

        Map<String, Object> request = JsonPath.read(body, "$.components.schemas.CreateTradingPlanRequest.properties");
        assertThat(request).containsKeys("invalidationPrice", "maxEntryDeviationR", "analysisTimeframe");
        assertThat((java.util.List<String>)
                        JsonPath.read(body, "$.components.schemas.CreateTradingPlanRequest.properties.entryType.enum"))
                .containsExactly("LIMIT", "MARKET", "STOP");
        assertThat((String) JsonPath.read(
                        body, "$.components.schemas.CreateTradingPlanRequest.properties.invalidationPrice.type"))
                .isEqualTo("string");
        Map<String, Object> plan = JsonPath.read(body, "$.components.schemas.TradingPlanResponse.properties");
        assertThat(plan)
                .containsKeys(
                        "plannedEntryPrice",
                        "invalidationPrice",
                        "maxEntryDeviationR",
                        "analysisTimeframe",
                        "invalidationReason",
                        "setupScoreAtPlan",
                        "setupScorePreset");
        assertThat((java.util.List<String>)
                        JsonPath.read(body, "$.components.schemas.TradingPlanResponse.properties.status.enum"))
                .contains("INVALIDATED");
        assertThat((Map<String, Object>)
                        JsonPath.read(body, "$.components.schemas.TradingPlanSummaryResponse.properties"))
                .containsKeys("invalidatedAt", "invalidationReason");
    }

    /**
     * TP-0 (D-116): the plan snapshot documents the fee figures as decimal strings, and the panel says which fees they
     * leave out.
     */
    @Test
    @SuppressWarnings("unchecked") // TP-0: the schema object of a JSON document is read as a raw map
    void D116_theSnapshot_documentsTheFeeFiguresAsStrings() throws Exception {
        String body = mvc.perform(get("/v3/api-docs")).andReturn().getResponse().getContentAsString();

        Map<String, Map<String, Object>> snapshot =
                JsonPath.read(body, "$.components.schemas.PlanSnapshotResponse.properties");
        for (String figure : java.util.List.of(
                "estimatedEntryFee",
                "estimatedStopLossExitFee",
                "estimatedTakeProfitExitFee",
                "estimatedSlippage",
                "lossAtStopLoss",
                "feeShareOfRisk",
                "netRiskReward")) {
            assertThat(snapshot).containsKey(figure);
            assertThat(snapshot.get(figure)).containsEntry("type", "string").containsEntry("format", "decimal");
        }
        assertThat((Map<String, Object>) JsonPath.read(
                        body, "$.components.schemas.PlanCalculationResponse.properties.expectedFillPrice"))
                .containsEntry("type", "string")
                .containsEntry("format", "decimal");
        assertThat((String) JsonPath.read(body, "$.paths['/api/v1/plans/calculate'].post.responses.200.description"))
                .contains("funding and the liquidation clearance fee are not included");
        assertThat((java.util.List<String>)
                        JsonPath.read(body, "$.components.schemas.PlanWarningResponse.properties.type.enum"))
                .contains("HIGH_FEE_SHARE");
    }

    /**
     * D-121: the plan requests carry no capital, the plan and the panel still answer the one they were sized on, and
     * each plan write documents MSG01 on {@code capital} for a profile without a default capital.
     */
    @Test
    @SuppressWarnings("unchecked") // TP-D: JsonPath reads untyped maps
    void D121_thePlanRequestsHaveNoCapital_theResponsesKeepIt() throws Exception {
        String body = mvc.perform(get("/v3/api-docs")).andReturn().getResponse().getContentAsString();

        for (String request : java.util.List.of("CreateTradingPlanRequest", "UpdateTradingPlanRequest")) {
            assertThat((Map<String, Object>) JsonPath.read(body, "$.components.schemas." + request + ".properties"))
                    .containsKey("riskPercent")
                    .doesNotContainKey("capital");
        }
        for (String response : java.util.List.of("PlanCalculationResponse", "TradingPlanResponse")) {
            assertThat((Map<String, Object>) JsonPath.read(body, "$.components.schemas." + response + ".properties"))
                    .containsKey("capital");
        }
        for (String path : java.util.List.of(
                "$.paths['/api/v1/plans/calculate'].post",
                "$.paths['/api/v1/plans'].post",
                "$.paths['/api/v1/plans/{id}'].put",
                "$.paths['/api/v1/plans/{id}/activate'].post")) {
            assertThat((String) JsonPath.read(body, path + ".responses.400.description"))
                    .as(path)
                    .contains("MSG01 on `capital`");
        }
    }

    /**
     * D-60: the futures metrics name the bearer scheme and document MSG44 and MSG29; the analysis documents MSG29 and
     * describes {@code componentsLocked}; the futures stats stay public and say which blocks need the plan.
     */
    @Test
    void D60_theGatedOperations_documentThePlanTheyNeed() throws Exception {
        String body = mvc.perform(get("/v3/api-docs")).andReturn().getResponse().getContentAsString();

        assertThat(securityOf(body, "/api/v1/market/futures/{symbol}/metrics", "get"))
                .containsExactly(OpenApiConfig.BEARER);
        Map<String, Map<String, Object>> metrics =
                JsonPath.read(body, "$.paths['/api/v1/market/futures/{symbol}/metrics'].get.responses");
        assertThat((String) metrics.get("401").get("description")).contains("MSG44");
        assertThat((String) metrics.get("403").get("description")).contains("MSG29");
        Map<String, Map<String, Object>> analysis =
                JsonPath.read(body, "$.paths['/api/v1/analysis/{market}/{symbol}'].get.responses");
        assertThat((String) analysis.get("403").get("description")).contains("MSG29");
        assertThat((String) JsonPath.read(body, "$.paths['/api/v1/analysis/{market}/{symbol}'].get.description"))
                .contains("componentsLocked");
        assertThat((String)
                        JsonPath.read(body, "$.components.schemas.AnalysisResponse.properties.componentsLocked.type"))
                .isEqualTo("boolean");
        assertThat(securityOf(body, "/api/v1/market/futures/{symbol}/stats", "get"))
                .isEmpty();
        assertThat((String) JsonPath.read(body, "$.paths['/api/v1/market/futures/{symbol}/stats'].get.description"))
                .contains("FUTURES_ANALYSIS");
    }

    /** D-65: the unconfirmed switch to AGGRESSIVE is documented as the 400 of MSG48, like every validation error. */
    @Test
    void D65_theRiskProfileChoice_documentsMsg48UnderBadRequest() throws Exception {
        String body = mvc.perform(get("/v3/api-docs")).andReturn().getResponse().getContentAsString();

        Map<String, Map<String, Object>> responses =
                JsonPath.read(body, "$.paths['/api/v1/me/risk-profile'].put.responses");
        assertThat(responses).containsKeys("200", "400", "401").doesNotContainKeys("409", "422");
        assertThat((String) responses.get("400").get("description")).contains("MSG48");
    }

    /** ADR-014: the 429 of the request limits is documented with Retry-After and the MSG50 problem body. */
    @Test
    void ADR014_everyApiOperation_documentsTheRateLimited429() throws Exception {
        String body = mvc.perform(get("/v3/api-docs")).andReturn().getResponse().getContentAsString();

        Map<String, Object> plans = JsonPath.read(body, "$.paths['/api/v1/plans'].post.responses['429']");
        assertThat((String) plans.get("description")).contains("MSG50");
        assertThat((String) JsonPath.read(
                        body, "$.paths['/api/v1/plans'].post.responses['429'].headers['Retry-After'].schema.type"))
                .isEqualTo("integer");
        assertThat((String) JsonPath.read(
                        body,
                        "$.paths['/api/v1/plans'].post.responses['429'].content['application/problem+json'].schema"
                                + "['$ref']"))
                .isEqualTo("#/components/schemas/" + OpenApiConfig.RATE_LIMITED_PROBLEM);
        assertThat((String)
                        JsonPath.read(body, "$.components.schemas.RateLimitedProblem.properties.messageCode.example"))
                .isEqualTo("MSG50");
        List<String> missing = new ArrayList<>();
        Map<String, Map<String, Object>> paths = JsonPath.read(body, "$.paths");
        paths.forEach((path, operations) -> operations.forEach((method, operation) -> {
            if (operation instanceof Map<?, ?> op
                    && op.get("responses") instanceof Map<?, ?> responses
                    && !responses.containsKey("429")) {
                missing.add(method + " " + path);
            }
        }));
        assertThat(missing).isEmpty();
    }

    /** BR-65, T-105: the resend documents its own 429, MSG46 with retryAfter and the Retry-After header. */
    @Test
    void BR65_theResend_documentsMsg46WithRetryAfter() throws Exception {
        String body = mvc.perform(get("/v3/api-docs")).andReturn().getResponse().getContentAsString();
        String resend = "$.paths['/api/v1/auth/resend-verification'].post.responses['429']";

        assertThat((String) JsonPath.read(body, resend + ".description")).contains("MSG46", "retryAfter");
        assertThat((String) JsonPath.read(body, resend + ".headers['Retry-After'].schema.type"))
                .isEqualTo("integer");
        assertThat((String) JsonPath.read(body, "$.components.schemas.RateLimitedProblem.properties.retryAfter.type"))
                .isEqualTo("integer");
    }

    /** Swagger UI is reachable for reading where the document is. */
    @Test
    void TD8_swaggerUi_isReachable() throws Exception {
        int status =
                mvc.perform(get("/swagger-ui.html")).andReturn().getResponse().getStatus();

        assertThat(status).isIn(200, 302);
    }

    /** TECHNICAL_DESIGN 8: the prod profile turns off both the document and Swagger UI; the default keeps them. */
    @Test
    void TD8_theProdProfile_switchesTheDocumentOff() throws Exception {
        assertThat(flag("springdoc.api-docs.enabled", "application-prod.yml")).isFalse();
        assertThat(flag("springdoc.swagger-ui.enabled", "application-prod.yml")).isFalse();
        assertThat(flag("springdoc.api-docs.enabled")).isTrue();
        assertThat(flag("springdoc.api-docs.enabled", "application-dev.yml")).isTrue();
    }

    private static List<String> securityOf(String body, String path, String method) {
        List<String> names = new ArrayList<>();
        try {
            List<Map<String, Object>> requirements =
                    JsonPath.read(body, "$.paths['" + path + "']." + method + ".security");
            requirements.forEach(requirement -> names.addAll(requirement.keySet()));
        } catch (PathNotFoundException publicOperation) {
            // No security key: the operation is public.
        }
        return names;
    }

    /** A boolean as the given profile files over application.yml resolve it; springdoc's own default is true. */
    private static boolean flag(String name, String... profileFiles) throws Exception {
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        List<PropertySource<?>> sources = new ArrayList<>();
        for (String file : profileFiles) {
            sources.addAll(loader.load(file, new ClassPathResource(file)));
        }
        sources.addAll(loader.load("application.yml", new ClassPathResource("application.yml")));
        return new Binder(ConfigurationPropertySources.from(sources))
                .bind(name, Boolean.class)
                .orElse(true);
    }
}
