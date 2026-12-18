package com.cryptopilot.ai.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cryptopilot.ai.calculator.QuotaDay;
import com.cryptopilot.ai.client.AiCallUsage;
import com.cryptopilot.ai.client.AiUsageListener;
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
    void tearDown() {
        sql.sql("delete from ai_key_usage").update();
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
