package com.cryptopilot.journal.repository;

import com.cryptopilot.journal.model.AfterLossFigures;
import com.cryptopilot.journal.model.EquityPoint;
import com.cryptopilot.journal.model.InsightEdge;
import com.cryptopilot.journal.model.InsightGroup;
import com.cryptopilot.journal.model.InsightLeak;
import com.cryptopilot.journal.model.LessonTradePage;
import com.cryptopilot.journal.model.PerformanceCounts;
import com.cryptopilot.journal.model.PerformanceDetail;
import com.cryptopilot.journal.model.PerformanceFilter;
import com.cryptopilot.journal.model.PerformanceGroup;
import com.cryptopilot.journal.model.PerformanceInsightFigures;
import com.cryptopilot.journal.model.enums.InsightDimension;
import com.cryptopilot.journal.model.enums.PerformanceBreach;
import com.cryptopilot.journal.model.enums.PerformanceLeak;
import com.cryptopilot.journal.model.enums.PerformanceLessonCode;
import com.cryptopilot.journal.model.enums.PerformanceMarket;
import com.cryptopilot.journal.model.enums.PerformanceSource;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * The performance statistics, aggregated by PostgreSQL over the closed trades; no trade is loaded here. A closed
 * record without a realized P/L (the schema demands it of a simulated one only) has no result and is left out; a
 * missing fee counts as 0, like missing funding (D-139). Ratios and means are rounded to 8 decimals, the scale of the
 * amounts; a division by zero yields {@code null}, as does a mean or an extreme of nothing. A trade's R uses the
 * planned risk, or without one the risk of its original stop loss, so moving a stop never changes it; a trade without
 * a stop loss is left out of every R metric.
 *
 * <p>Rule: UC-25; BR-38, BR-42, BR-69, BR-70; D-97, D-111, D-124, D-139, D-169; TECHNICAL_DESIGN 7.8, 7.10.
 *
 * <p>Reference: Tharp, V. K. (2007). <i>Trade Your Way to Financial Freedom</i> (2nd ed.). McGraw-Hill (R-multiples,
 * expectancy). Schwager, J. D. (1989). <i>Market Wizards</i>. New York Institute of Finance (profit factor).
 * Magdon-Ismail, M. &amp; Atiya, A. (2004). "Maximum Drawdown". <i>Risk</i> 17(10). Sweeney, J. (1996). <i>Maximum
 * Adverse Excursion</i>. Wiley (MAE, MFE).
 */
@Repository
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class PerformanceQueryRepository {

    /** The one SQL expression of the net P/L, which has no column (D-97). */
    static final String NET_PNL = "realized_pnl - coalesce(fee_amount, 0) + coalesce(funding_fee_amount, 0)";

    private static final String COUNTS = """
            count(*) as trades,
            count(*) filter (where net_pnl > 0) as wins,
            count(*) filter (where net_pnl < 0) as losses,
            count(*) filter (where net_pnl = 0) as breakeven,
            round((count(*) filter (where net_pnl > 0))::numeric / nullif(count(*) filter (where net_pnl <> 0), 0), 8)
                as win_rate,
            round(coalesce(sum(net_pnl), 0), 8) as total_net_pnl,
            count(*) filter (where funding_incomplete) as provisional_trades,
            round(coalesce(sum(fee_amount), 0), 8) as total_fees,
            round(coalesce(sum(funding_fee_amount), 0), 8) as total_funding""";

    private static final String PROFIT_FACTOR = """
            round(coalesce(sum(net_pnl) filter (where net_pnl > 0), 0)
                  / nullif(abs(sum(net_pnl) filter (where net_pnl < 0)), 0), 8) as profit_factor""";

    private static final String AVERAGE_R = "round(avg(realized_r), 8) as average_realized_r";

    /** The groups of the insights: the alias of each and the condition on a trade of {@code costed}. */
    private static final Map<String, String> INSIGHT_GROUPS = insightGroups();

    private final JdbcClient sql;

    /** The metrics of every plan. */
    public PerformanceCounts counts(PerformanceFilter filter) {
        Map<String, Object> params = new HashMap<>();
        return sql.sql(trades(filter, params) + "select " + COUNTS + " from trades")
                .params(params)
                .query((row, index) -> counts(row))
                .single();
    }

    /**
     * Every metric of the summary. {@code streak} is the gaps-and-islands key: the count of trades that are not losses
     * so far stays constant along a run of losses, and needs no second sort. Any such trade, breakeven included, ends a
     * run.
     */
    public PerformanceDetail detail(PerformanceFilter filter) {
        Map<String, Object> params = new HashMap<>();
        String query = trades(filter, params) + """
                , sequenced as (
                    select net_pnl,
                           sum(net_pnl) over ordered as equity,
                           row_number() over ordered as position,
                           count(*) filter (where net_pnl >= 0) over ordered as streak
                      from trades
                    window ordered as (order by exit_time, journal_id)
                ), peaks as (
                    select equity, max(equity) over (order by position) as peak from sequenced
                )
                select %s, %s, %s,
                       round(avg(net_pnl) filter (where net_pnl > 0), 8) as average_win,
                       round(avg(net_pnl) filter (where net_pnl < 0), 8) as average_loss,
                       round(avg(planned_reward_risk), 8) as average_planned_risk_reward,
                       count(realized_r) as trades_with_r,
                       round(max(net_pnl) filter (where net_pnl > 0), 8) as largest_win,
                       round(min(net_pnl) filter (where net_pnl < 0), 8) as largest_loss,
                       round(avg(entry_deviation_r), 8) as average_entry_deviation_r,
                       sum(entry_deviation_r) as cost_of_late_entry_r,
                       round(avg(mae_r), 8) as average_mae_r,
                       round(avg(mfe_r), 8) as average_mfe_r,
                       (select round(max(greatest(peak, 0) - equity), 8) from peaks) as max_drawdown,
                       (select coalesce(max(run), 0)
                          from (select count(*) as run from sequenced where net_pnl < 0 group by streak) runs)
                           as max_consecutive_losses
                  from trades""".formatted(COUNTS, PROFIT_FACTOR, AVERAGE_R);
        return sql.sql(query).params(params).query((row, index) -> detail(row)).single();
    }

    /**
     * Every figure of the performance insights (D-169). A trade is off plan when it has no stop loss, its stop was
     * widened, its entry deviation reached {@code lateEntryR} or it was closed by hand. The leaks are measured on each
     * trade, in R of its risk and in the quote currency: a late entry costs its positive entry deviation; a loss beyond
     * the stop is the part of a gross loss below −1R that the late entry does not explain (a widened stop, slippage,
     * a liquidation); a manual close gives back its maximum favourable excursion less its gross result. The gross
     * result leaves the fees and funding out, which are leaks of their own. A trade without a risk has no R and no leak
     * in R, but counts in every amount.
     *
     * <p>Rule: D-169, D-172; UC-25; BR-42, BR-69, BR-70.
     *
     * <p>Reference: Tharp, V. K. (2007). <i>Trade Your Way to Financial Freedom</i> (2nd ed.). McGraw-Hill
     * (R-multiples, expectancy). Sweeney, J. (1996). <i>Maximum Adverse Excursion</i>. Wiley (MFE).
     *
     * @param lateEntryR {@code ENTRY_DEVIATION_CONFIRM_R}: the deviation from which an entry counts as late
     * @param afterLossMinutes {@code PERFORMANCE_AFTER_LOSS_MINUTES}: how soon after a loss an entry counts (D-172)
     */
    public PerformanceInsightFigures insights(PerformanceFilter filter, BigDecimal lateEntryR, int afterLossMinutes) {
        Map<String, Object> params = new HashMap<>();
        String groups = INSIGHT_GROUPS.entrySet().stream()
                .map(group -> group(group.getKey(), group.getValue()))
                .collect(Collectors.joining(",\n"));
        String query = costed(filter, lateEntryR, afterLossMinutes, params)
                + """
                select %s,
                       round(avg(realized_r) filter (where net_pnl > 0), 8) as average_win_r,
                       round(avg(realized_r) filter (where net_pnl < 0), 8) as average_loss_r,
                       %s, %s, %s,
                       round(coalesce(sum(fee_amount), 0), 8) as total_fees,
                       round(coalesce(sum(funding_fee_amount), 0), 8) as total_funding,
                       round(avg(risk) filter (where after_loss), 8) as after_loss_average_risk,
                       round(avg(risk) filter (where not after_loss), 8) as other_average_risk
                  from costed""".formatted(
                                groups,
                                leak("late", "late_cost_r"),
                                leak("beyond", "beyond_r"),
                                leak("giveback", "giveback_r"));
        return sql.sql(query)
                .params(params)
                .query((row, index) -> insights(row))
                .single();
    }

    /**
     * The edge groups of one dimension: the figures of the trades that share each value, the values in their natural
     * order; a trade without the value is in no group. A band of setup score holds its lower bound; an hour block is
     * {@code [h, h + 4)} of {@code zone}.
     *
     * <p>Rule: D-169 (1), D-172.
     */
    public List<InsightEdge> edges(PerformanceFilter filter, InsightDimension dimension, String zone) {
        Map<String, Object> params = new HashMap<>();
        params.put("zone", zone);
        String query =
                trades(filter, params) + """
                , keyed as (select *, %s as edge_key from trades)
                select edge_key, %s
                  from keyed
                 where edge_key is not null
                 group by edge_key
                 order by %s""".formatted(edgeKey(dimension), group("edge", "true"), edgeOrder(dimension));
        return sql.sql(query)
                .params(params)
                .query((row, index) -> new InsightEdge(row.getString("edge_key"), insightGroup(row, "edge")))
                .list();
    }

    /**
     * One page of the trades a lesson counts, the latest exit first: the trades of its breach that have R, those
     * without a stop loss, the losses beyond the stop, or the trades entered soon after a loss that have R, as
     * {@link #insights} counts them.
     *
     * <p>Rule: D-169 (3), D-172.
     *
     * @param resultSign the {@code sign} of the net P/L a trade must have, or {@code null} for any
     */
    public LessonTradePage lessonTrades(
            PerformanceFilter filter,
            PerformanceLessonCode lesson,
            BigDecimal lateEntryR,
            int afterLossMinutes,
            Integer resultSign,
            Pageable page) {
        return listed(filter, lessonCondition(lesson), lateEntryR, afterLossMinutes, resultSign, page);
    }

    /**
     * One page of the trades a leak counts, the latest exit first: those it cost more than nothing, as
     * {@link #insights} counts them.
     *
     * <p>Rule: D-169 (2).
     *
     * @param resultSign the {@code sign} of the net P/L a trade must have, or {@code null} for any
     */
    public LessonTradePage leakTrades(
            PerformanceFilter filter,
            PerformanceLeak leak,
            BigDecimal lateEntryR,
            int afterLossMinutes,
            Integer resultSign,
            Pageable page) {
        return listed(filter, leakCondition(leak), lateEntryR, afterLossMinutes, resultSign, page);
    }

    private LessonTradePage listed(
            PerformanceFilter filter,
            String where,
            BigDecimal lateEntryR,
            int afterLossMinutes,
            Integer resultSign,
            Pageable page) {
        Map<String, Object> params = new HashMap<>();
        String condition = where;
        if (resultSign != null) {
            condition += " and sign(net_pnl) = :resultSign";
            params.put("resultSign", resultSign);
        }
        String base = costed(filter, lateEntryR, afterLossMinutes, params);
        long total = sql.sql(base + "select count(*) from costed where " + condition)
                .params(params)
                .query(Long.class)
                .single();
        params.put("limit", page.getPageSize());
        params.put("offset", page.getOffset());
        List<UUID> ids = sql.sql(base + "select journal_id from costed where " + condition
                        + " order by exit_time desc, journal_id desc limit :limit offset :offset")
                .params(params)
                .query(UUID.class)
                .list();
        return new LessonTradePage(ids, total);
    }

    /** One group per pair, the highest total first. */
    public List<PerformanceGroup> byPair(PerformanceFilter filter) {
        return groups(filter, "pair_id::text");
    }

    /** One group per strategy, the trades without one forming a group of their own, the highest total first. */
    public List<PerformanceGroup> byStrategy(PerformanceFilter filter) {
        return groups(filter, "strategy_id::text");
    }

    /** One group per market, the highest total first. */
    public List<PerformanceGroup> byMarket(PerformanceFilter filter) {
        return groups(filter, "market_type");
    }

    /** One point per day with an exit in {@code zone}, oldest first. */
    public List<EquityPoint> equityCurve(PerformanceFilter filter, String zone) {
        Map<String, Object> params = new HashMap<>();
        params.put("zone", zone);
        String query = trades(filter, params) + """
                select day, trades, net_pnl, sum(net_pnl) over (order by day) as cumulative_net_pnl
                  from (select (exit_time at time zone :zone)::date as day, count(*) as trades, sum(net_pnl) as net_pnl
                          from trades
                         group by day) days
                 order by day""";
        return sql.sql(query)
                .params(params)
                .query((row, index) -> new EquityPoint(
                        row.getObject("day", LocalDate.class),
                        row.getLong("trades"),
                        row.getBigDecimal("net_pnl"),
                        row.getBigDecimal("cumulative_net_pnl")))
                .list();
    }

    private List<PerformanceGroup> groups(PerformanceFilter filter, String keyColumn) {
        Map<String, Object> params = new HashMap<>();
        String query = trades(filter, params) + "select " + keyColumn + " as group_key, " + COUNTS + ", "
                + PROFIT_FACTOR + ", " + AVERAGE_R + " from trades group by group_key"
                + " order by total_net_pnl desc, group_key";
        return sql.sql(query)
                .params(params)
                .query((row, index) -> new PerformanceGroup(
                        row.getString("group_key"),
                        counts(row),
                        row.getBigDecimal("profit_factor"),
                        row.getBigDecimal("average_realized_r")))
                .list();
    }

    /** The {@code with} clause naming the filtered trades and their per-trade ratios (TECHNICAL_DESIGN 7.8). */
    private static String trades(PerformanceFilter filter, Map<String, Object> params) {
        StringBuilder where = new StringBuilder("user_id = :userId and exit_time < :to");
        params.put("userId", filter.userId());
        params.put("to", Timestamp.from(filter.to()));
        if (filter.from() != null) {
            where.append(" and exit_time >= :from");
            params.put("from", Timestamp.from(filter.from()));
        }
        if (filter.market() != PerformanceMarket.ALL) {
            where.append(" and market_type = :market");
            params.put("market", filter.market().name());
        }
        if (filter.source() != PerformanceSource.ALL) {
            where.append(" and source = :source");
            params.put("source", filter.source().name());
        }
        if (filter.pairId() != null) {
            where.append(" and pair_id = :pairId");
            params.put("pairId", filter.pairId());
        }
        if (filter.strategyId() != null) {
            where.append(" and strategy_id = :strategyId");
            params.put("strategyId", filter.strategyId());
        }
        return """
                with levels as (
                    select journal_id, pair_id, strategy_id, market_type, direction, quantity, entry_price, entry_time,
                           exit_time, setup_score_at_plan, analysis_timeframe,
                           risk_amount, entry_deviation_r, max_adverse_price, max_favorable_price, fee_amount,
                           funding_fee_amount, funding_incomplete, realized_pnl, stop_widened, close_reason,
                           %s as net_pnl,
                           coalesce(original_stop_loss_price, stop_loss_price) as stop_level,
                           coalesce(original_take_profit_price, take_profit_price) as target_level,
                           coalesce(planned_entry_price, entry_price) as plan_entry
                      from trading_journal
                     where trade_status = 'CLOSED' and realized_pnl is not null and not excluded_from_stats
                       and %s
                ), risked as (
                    select *,
                           nullif(coalesce(risk_amount, abs(entry_price - stop_level) * quantity), 0) as risk
                      from levels
                ), trades as (
                    select *,
                           net_pnl / risk as realized_r,
                           abs(target_level - plan_entry) / nullif(abs(plan_entry - stop_level), 0)
                               as planned_reward_risk,
                           case direction when 'LONG' then entry_price - max_adverse_price
                                          else max_adverse_price - entry_price end * quantity / risk as mae_r,
                           case direction when 'LONG' then max_favorable_price - entry_price
                                          else entry_price - max_favorable_price end * quantity / risk as mfe_r
                      from risked
                )
                """.formatted(NET_PNL, where);
    }

    /**
     * The filtered trades flagged as {@link #insights} reads them. A trade is entered soon after a loss when one of the
     * Trader's closed losing trades, of any market or source, exited at most {@code afterLossMinutes} before its entry.
     */
    private static String costed(
            PerformanceFilter filter, BigDecimal lateEntryR, int afterLossMinutes, Map<String, Object> params) {
        params.put("lateEntryR", lateEntryR);
        params.put("afterLossMinutes", afterLossMinutes);
        return trades(filter, params) + """
                , flagged as (
                    select *,
                           realized_pnl / risk as gross_r,
                           greatest(coalesce(entry_deviation_r, 0), 0) as late_r,
                           stop_level is null as no_stop,
                           stop_widened as widened,
                           coalesce(entry_deviation_r > 0 and entry_deviation_r >= :lateEntryR, false) as late,
                           coalesce(close_reason = 'MANUAL', false) as manual,
                           exists (select 1
                                     from trading_journal loss
                                    where loss.user_id = :userId and loss.trade_status = 'CLOSED'
                                      and loss.realized_pnl is not null and not loss.excluded_from_stats
                                      and loss.journal_id <> trades.journal_id
                                      and loss.exit_time <= trades.entry_time
                                      and loss.exit_time > trades.entry_time - make_interval(mins => :afterLossMinutes)
                                      and loss.realized_pnl - coalesce(loss.fee_amount, 0)
                                          + coalesce(loss.funding_fee_amount, 0) < 0) as after_loss
                      from trades
                ), costed as (
                    select *,
                           no_stop or widened or late or manual as off_plan,
                           case when risk is not null then late_r end as late_cost_r,
                           case when realized_pnl / risk < -1 then greatest(-(realized_pnl / risk) - 1 - late_r, 0)
                           end as beyond_r,
                           case when manual then greatest(mfe_r - realized_pnl / risk, 0) end as giveback_r
                      from flagged
                )
                """;
    }

    /** The same conditions as the counts of {@link #leak}. */
    private static String leakCondition(PerformanceLeak leak) {
        return switch (leak) {
            case LATE_ENTRY -> "late_cost_r > 0";
            case LOSS_BEYOND_STOP -> "beyond_r > 0";
            case GIVEBACK -> "giveback_r > 0";
        };
    }

    private static String lessonCondition(PerformanceLessonCode lesson) {
        return switch (lesson) {
            case NO_STOP_LOSS -> "no_stop";
            case STOP_WIDENED -> "widened and realized_r is not null";
            case LATE_ENTRY -> "late and realized_r is not null";
            case MANUAL_CLOSE -> "manual and realized_r is not null";
            case LOSS_BEYOND_STOP -> "beyond_r > 0";
            case AFTER_LOSS -> "after_loss and realized_r is not null";
        };
    }

    private static String edgeKey(InsightDimension dimension) {
        return switch (dimension) {
            case SETUP_SCORE -> """
                    case when setup_score_at_plan is null then null
                         when setup_score_at_plan < 40 then '0-39'
                         when setup_score_at_plan < 60 then '40-59'
                         when setup_score_at_plan < 80 then '60-79'
                         else '80-100' end""";
            case DIRECTION -> "direction";
            case TIMEFRAME -> "analysis_timeframe";
            case HOUR -> """
                    to_char(extract(hour from entry_time at time zone :zone)::int / 4 * 4, 'FM00') || '-'
                    || to_char(extract(hour from entry_time at time zone :zone)::int / 4 * 4 + 4, 'FM00')""";
        };
    }

    private static String edgeOrder(InsightDimension dimension) {
        return dimension == InsightDimension.TIMEFRAME
                ? "array_position(array['15m', '1h', '4h', '1d'], edge_key), edge_key"
                : "edge_key";
    }

    private static Map<String, String> insightGroups() {
        Map<String, String> groups = new LinkedHashMap<>();
        groups.put("all_trades", "true");
        groups.put("as_planned", "not off_plan");
        groups.put("off_plan", "off_plan");
        groups.put(breachAlias(PerformanceBreach.NO_STOP_LOSS), "no_stop");
        groups.put(breachAlias(PerformanceBreach.STOP_WIDENED), "widened");
        groups.put(breachAlias(PerformanceBreach.LATE_ENTRY), "late");
        groups.put(breachAlias(PerformanceBreach.MANUAL_CLOSE), "manual");
        groups.put("after_loss", "after_loss");
        groups.put("not_after_loss", "not after_loss");
        return Collections.unmodifiableMap(groups);
    }

    private static String breachAlias(PerformanceBreach breach) {
        return breach.name().toLowerCase(Locale.ROOT);
    }

    /** The columns of one insight group, each prefixed with {@code alias}. */
    private static String group(String alias, String condition) {
        return """
                count(*) filter (where %2$s) as %1$s_trades,
                count(*) filter (where %2$s and net_pnl > 0) as %1$s_wins,
                count(*) filter (where %2$s and net_pnl < 0) as %1$s_losses,
                round((count(*) filter (where %2$s and net_pnl > 0))::numeric
                      / nullif(count(*) filter (where %2$s and net_pnl <> 0), 0), 8) as %1$s_win_rate,
                round(coalesce(sum(net_pnl) filter (where %2$s), 0), 8) as %1$s_net,
                count(realized_r) filter (where %2$s) as %1$s_with_r,
                round(avg(realized_r) filter (where %2$s), 8) as %1$s_expectancy_r,
                round(coalesce(sum(risk) filter (where %2$s and realized_r is not null), 0), 8) as %1$s_risk,
                round(coalesce(sum(net_pnl) filter (where %2$s and realized_r is not null), 0), 8)
                    as %1$s_net_with_r""".formatted(alias, condition);
    }

    /** The columns of one leak: the trades with a cost, and the cost summed in R and in the quote currency. */
    private static String leak(String alias, String costR) {
        return """
                count(*) filter (where %2$s > 0) as %1$s_trades,
                round(coalesce(sum(%2$s), 0), 8) as %1$s_r,
                round(coalesce(sum(%2$s * risk), 0), 8) as %1$s_amount""".formatted(alias, costR);
    }

    private static PerformanceInsightFigures insights(ResultSet row) throws SQLException {
        Map<PerformanceBreach, InsightGroup> breaches = new EnumMap<>(PerformanceBreach.class);
        for (PerformanceBreach breach : PerformanceBreach.values()) {
            breaches.put(breach, insightGroup(row, breachAlias(breach)));
        }
        return new PerformanceInsightFigures(
                insightGroup(row, "all_trades"),
                row.getBigDecimal("average_win_r"),
                row.getBigDecimal("average_loss_r"),
                insightLeak(row, "late"),
                insightLeak(row, "beyond"),
                insightLeak(row, "giveback"),
                row.getBigDecimal("total_fees"),
                row.getBigDecimal("total_funding"),
                insightGroup(row, "as_planned"),
                insightGroup(row, "off_plan"),
                breaches,
                new AfterLossFigures(
                        insightGroup(row, "after_loss"),
                        insightGroup(row, "not_after_loss"),
                        row.getBigDecimal("after_loss_average_risk"),
                        row.getBigDecimal("other_average_risk")));
    }

    private static InsightGroup insightGroup(ResultSet row, String alias) throws SQLException {
        return new InsightGroup(
                row.getLong(alias + "_trades"),
                row.getLong(alias + "_wins"),
                row.getLong(alias + "_losses"),
                row.getBigDecimal(alias + "_win_rate"),
                row.getBigDecimal(alias + "_net"),
                row.getLong(alias + "_with_r"),
                row.getBigDecimal(alias + "_expectancy_r"),
                row.getBigDecimal(alias + "_risk"),
                row.getBigDecimal(alias + "_net_with_r"));
    }

    private static InsightLeak insightLeak(ResultSet row, String alias) throws SQLException {
        return new InsightLeak(
                row.getLong(alias + "_trades"), row.getBigDecimal(alias + "_amount"), row.getBigDecimal(alias + "_r"));
    }

    private static PerformanceCounts counts(ResultSet row) throws SQLException {
        return new PerformanceCounts(
                row.getLong("trades"),
                row.getLong("wins"),
                row.getLong("losses"),
                row.getLong("breakeven"),
                row.getBigDecimal("win_rate"),
                row.getBigDecimal("total_net_pnl"),
                row.getLong("provisional_trades"),
                row.getBigDecimal("total_fees"),
                row.getBigDecimal("total_funding"));
    }

    private static PerformanceDetail detail(ResultSet row) throws SQLException {
        return new PerformanceDetail(
                counts(row),
                row.getBigDecimal("average_win"),
                row.getBigDecimal("average_loss"),
                row.getBigDecimal("profit_factor"),
                row.getBigDecimal("average_planned_risk_reward"),
                row.getBigDecimal("average_realized_r"),
                row.getLong("trades_with_r"),
                row.getBigDecimal("largest_win"),
                row.getBigDecimal("largest_loss"),
                row.getLong("max_consecutive_losses"),
                row.getBigDecimal("max_drawdown"),
                row.getBigDecimal("average_entry_deviation_r"),
                row.getBigDecimal("cost_of_late_entry_r"),
                row.getBigDecimal("average_mae_r"),
                row.getBigDecimal("average_mfe_r"));
    }
}
