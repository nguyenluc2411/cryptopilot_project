package com.cryptopilot.ai.repository;

import com.cryptopilot.ai.model.AiKeyUsageRow;
import com.cryptopilot.ai.model.AiUsageFigures;
import com.cryptopilot.ai.model.enums.AiKeyGroup;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * The {@code ai_key_usage} table (V87): adds each answer of the AI Service to the row of its key, model and day, and
 * reads every key's use today and on every day. A technical table, so plain SQL and no entity; the add is one
 * statement, so two answers of the same key at once both count.
 *
 * <p>Rule: UC-50.
 */
@Repository
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class AiKeyUsageStore {

    private static final RowMapper<AiKeyUsageRow> ROW = (row, index) -> new AiKeyUsageRow(
            row.getString("key_id"),
            row.getString("model_name"),
            new AiUsageFigures(
                    row.getLong("calls_today"),
                    row.getLong("input_today"),
                    row.getLong("output_today"),
                    row.getBigDecimal("cost_today")),
            new AiUsageFigures(
                    row.getLong("calls_total"),
                    row.getLong("input_total"),
                    row.getLong("output_total"),
                    row.getBigDecimal("cost_total")));

    private final JdbcClient sql;

    /** Adds one answer to the row of its key, model and day, writing the row when it is the day's first. */
    public void add(
            String keyId,
            String model,
            LocalDate day,
            int inputTokens,
            int outputTokens,
            BigDecimal cost,
            Instant now) {
        sql.sql("""
                        insert into ai_key_usage (key_id, model_name, usage_date, calls, input_tokens, output_tokens,
                                                  cost_amount, updated_at)
                        values (:key, :model, :day, 1, :input, :output, :cost, :now)
                        on conflict (key_id, model_name, usage_date) do update
                           set calls = ai_key_usage.calls + 1,
                               input_tokens = ai_key_usage.input_tokens + excluded.input_tokens,
                               output_tokens = ai_key_usage.output_tokens + excluded.output_tokens,
                               cost_amount = ai_key_usage.cost_amount + excluded.cost_amount,
                               updated_at = excluded.updated_at""")
                .param("key", keyId)
                .param("model", model)
                .param("day", day)
                .param("input", inputTokens)
                .param("output", outputTokens)
                .param("cost", cost)
                .param("now", Timestamp.from(now))
                .update();
    }

    /**
     * The answers every key of a group gave on {@code day}, all models together: what the news backup spent of its
     * daily allowance. Matched on the name's start, so a key replaced by a new one still counts.
     */
    public long calls(AiKeyGroup group, LocalDate day) {
        return sql.sql("""
                        select coalesce(sum(calls), 0)
                          from ai_key_usage
                         where usage_date = :day
                           and starts_with(key_id, :prefix)""")
                .param("day", day)
                .param("prefix", group.keyPrefix())
                .query(Long.class)
                .single();
    }

    /** What every key spent through every model: on {@code today}, and on every day together. */
    public List<AiKeyUsageRow> usage(LocalDate today) {
        return sql.sql("""
                        select key_id, model_name,
                               coalesce(sum(calls) filter (where usage_date = :today), 0) as calls_today,
                               coalesce(sum(input_tokens) filter (where usage_date = :today), 0) as input_today,
                               coalesce(sum(output_tokens) filter (where usage_date = :today), 0) as output_today,
                               coalesce(sum(cost_amount) filter (where usage_date = :today), 0) as cost_today,
                               sum(calls) as calls_total,
                               sum(input_tokens) as input_total,
                               sum(output_tokens) as output_total,
                               sum(cost_amount) as cost_total
                          from ai_key_usage
                         group by key_id, model_name
                         order by key_id, model_name""").param("today", today).query(ROW).list();
    }
}
