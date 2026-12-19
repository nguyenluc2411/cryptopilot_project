package com.cryptopilot.ai.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cryptopilot.ai.calculator.QuotaDay;
import com.cryptopilot.ai.client.AiCallUsage;
import com.cryptopilot.ai.client.AiUsageListener;
import com.cryptopilot.ai.service.impl.NewsBackupAllowance;
import com.cryptopilot.auth.config.JwtConfig;
import com.cryptopilot.support.TestcontainersConfig;
import com.cryptopilot.user.model.enums.UserRole;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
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

/**
 * SCR-42's keys end to end: each answer the AI Service reports is added to its key's row of the day, a second answer
 * of the same key and model on the same day adds to it, and the administrator reads today's use beside every day's.
 * The tests run without an AI Service, so every key is listed from its counts with an unknown state. The Trader has no
 * access.
 *
 * <p>Rule: UC-50; BR-50; ADR-004.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
class AdminAiKeyApiTest {

    private static final String KEYS = "/api/v1/admin/ai-keys";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcClient sql;

    @Autowired
    private JwtEncoder jwtEncoder;

    @Autowired
    private AiUsageListener usage;

    @Autowired
    private NewsBackupAllowance backup;

    private final List<UUID> accounts = new ArrayList<>();
    private UUID admin;
    private UUID trader;

    @BeforeEach
    void setUp() {
        sql.sql("delete from ai_key_usage").update();
        admin = account(UserRole.ADMIN);
        trader = account(UserRole.TRADER);
    }

    @AfterEach
    void tearDown() throws Exception {
        sql.sql("delete from ai_key_usage").update();
        // Through the API, so the reader's cache is evicted as well; then the rows are as the seed wrote them.
        setting("AI_NEWS_BACKUP_ENABLED", "false");
        setting("AI_NEWS_BACKUP_DAILY_LIMIT", "100");
        sql.sql("""
                        update system_setting set updated_by = null, updated_at = timestamptz '2026-01-01 00:00:00+00'
                         where updated_by = ?""").param(admin).update();
        sql.sql("delete from audit_log where user_id = ?").param(admin).update();
        for (UUID account : accounts) {
            sql.sql("delete from user_account where user_id = ?").param(account).update();
        }
    }

    @Test
    void UC50_theKeys_areForAdministratorsOnly() throws Exception {
        as(trader).andExpect(status().isForbidden());
    }

    @Test
    void UC50_eachAnswerAddsToItsKeysDay_andTheAdministratorReadsTodayBesideEveryDay() throws Exception {
        LocalDate today = LocalDate.ofInstant(Instant.now(), QuotaDay.ZONE);
        sql.sql("""
                        insert into ai_key_usage (key_id, model_name, usage_date, calls, input_tokens, output_tokens,
                                                  cost_amount, updated_at)
                        values ('news:ab12', 'gemini-lite', ?, 50, 1000, 100, 0, now()),
                               ('openrouter:ZZZZ', 'anthropic/claude-haiku-5.5', ?, 10, 5000, 900, 1.5, now())""").params(today.minusDays(3), today.minusDays(3)).update();

        usage.answered(new AiCallUsage("news:ab12", "gemini-lite", 210, 40, null));
        usage.answered(new AiCallUsage("news:ab12", "gemini-lite", 190, 20, null));
        usage.answered(
                new AiCallUsage("openrouter:ZZZZ", "anthropic/claude-haiku-5.5", 900, 120, new BigDecimal("0.0012")));
        usage.answered(
                new AiCallUsage("openrouter:ZZZZ", "google/gemini-3.5-flash-lite", 800, 100, new BigDecimal("0.0003")));

        as(admin)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.serviceReachable").value(false))
                .andExpect(jsonPath("$.keys.length()").value(1))
                .andExpect(jsonPath("$.keys[0].id").value("news:ab12"))
                .andExpect(jsonPath("$.keys[0].group").value("NEWS"))
                .andExpect(jsonPath("$.keys[0].last4").value("ab12"))
                .andExpect(jsonPath("$.keys[0].state").value("UNKNOWN"))
                .andExpect(jsonPath("$.keys[0].today.calls").value(2))
                .andExpect(jsonPath("$.keys[0].today.inputTokens").value(400))
                .andExpect(jsonPath("$.keys[0].today.outputTokens").value(60))
                .andExpect(jsonPath("$.keys[0].total.calls").value(52))
                .andExpect(jsonPath("$.keys[0].total.inputTokens").value(1400))
                .andExpect(jsonPath("$.openRouter.key.id").value("openrouter:ZZZZ"))
                .andExpect(jsonPath("$.openRouter.key.today.calls").value(2))
                .andExpect(jsonPath("$.openRouter.key.today.cost").value("0.00150000"))
                .andExpect(jsonPath("$.openRouter.key.total.cost").value("1.50150000"))
                .andExpect(jsonPath("$.openRouter.totalCredits").doesNotExist())
                .andExpect(jsonPath("$.openRouter.models[0].model").value("anthropic/claude-haiku-5.5"))
                .andExpect(jsonPath("$.openRouter.models[0].total.calls").value(11))
                .andExpect(jsonPath("$.openRouter.models[1].model").value("google/gemini-3.5-flash-lite"))
                .andExpect(jsonPath("$.openRouter.models[1].today.cost").value("0.00030000"));
    }

    @Test
    void UC50_withNothingCounted_thereAreNoKeysAndNoOpenRouterPart() throws Exception {
        as(admin)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.keys.length()").value(0))
                .andExpect(jsonPath("$.openRouter").doesNotExist());
    }

    @Test
    void UC50_theNewsBackupIsOff_untilTheAdministratorTurnsItOn_andThenAnswersUntilTodaysLimit() throws Exception {
        as(admin)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.newsBackup.enabled").value(false))
                .andExpect(jsonPath("$.newsBackup.dailyLimit").value(100))
                .andExpect(jsonPath("$.newsBackup.usedToday").value(0))
                .andExpect(jsonPath("$.newsBackup.model").doesNotExist())
                .andExpect(jsonPath("$.newsBackup.key").doesNotExist());
        assertThat(backup.allowsAnother()).isFalse();

        setting("AI_NEWS_BACKUP_ENABLED", "true");
        setting("AI_NEWS_BACKUP_DAILY_LIMIT", "2");
        LocalDate today = LocalDate.ofInstant(Instant.now(), QuotaDay.ZONE);
        sql.sql("""
                        insert into ai_key_usage (key_id, model_name, usage_date, calls, input_tokens, output_tokens,
                                                  cost_amount, updated_at)
                        values ('news_backup:ZZZZ', 'google/gemini-3.5-flash-lite', ?, 40, 1000, 100, 0.01, now())""").param(today.minusDays(1)).update();
        assertThat(backup.allowsAnother()).isTrue();
        usage.answered(new AiCallUsage(
                "news_backup:ZZZZ", "google/gemini-3.5-flash-lite", 900, 400, new BigDecimal("0.0004")));

        assertThat(backup.allowsAnother()).isTrue();
        as(admin)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.newsBackup.enabled").value(true))
                .andExpect(jsonPath("$.newsBackup.dailyLimit").value(2))
                .andExpect(jsonPath("$.newsBackup.usedToday").value(1))
                .andExpect(jsonPath("$.newsBackup.key.id").value("news_backup:ZZZZ"))
                .andExpect(jsonPath("$.newsBackup.key.group").value("NEWS_BACKUP"))
                .andExpect(jsonPath("$.newsBackup.key.total.calls").value(41))
                .andExpect(jsonPath("$.keys.length()").value(0))
                .andExpect(jsonPath("$.openRouter").doesNotExist());

        usage.answered(new AiCallUsage(
                "news_backup:ZZZZ", "google/gemini-3.5-flash-lite", 900, 400, new BigDecimal("0.0004")));
        assertThat(backup.allowsAnother()).isFalse();
    }

    /** Changes a system setting as the administrator does, through the settings API (UC-51). */
    private void setting(String key, String value) throws Exception {
        mvc.perform(put("/api/v1/admin/settings/" + key)
                        .header(HttpHeaders.AUTHORIZATION, bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"value\":\"" + value + "\"}"))
                .andExpect(status().isOk());
    }

    private ResultActions as(UUID user) throws Exception {
        return mvc.perform(get(KEYS).header(HttpHeaders.AUTHORIZATION, bearer(user)));
    }

    private UUID account(UserRole role) {
        UUID id = UUID.randomUUID();
        Timestamp now = Timestamp.from(Instant.now());
        sql.sql("""
                        insert into user_account (user_id, email, password_hash, role, account_status, created_at,
                                                  updated_at)
                        values (?, ?, 'x', ?, 'ACTIVE', ?, ?)""").params(id, id + "@ai-keys.invalid", role.name(), now, now).update();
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
