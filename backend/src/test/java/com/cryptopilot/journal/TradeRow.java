package com.cryptopilot.journal;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * A journal row written straight to the table, for the journal and statistics tests: a manual Spot LONG of quantity 1
 * at 100 unless a method says otherwise. The rows are the shape the closing code leaves; only the amounts under test
 * vary.
 */
public final class TradeRow {

    private final UUID user;
    private final UUID pair;
    private final Instant entry;
    private final Instant exit;
    private final Map<String, Object> values = new HashMap<>();

    private TradeRow(UUID user, UUID pair, Instant entry, Instant exit) {
        this.user = user;
        this.pair = pair;
        this.entry = entry;
        this.exit = exit;
        values.put("market", "SPOT");
        values.put("direction", "LONG");
        values.put("leverage", null);
        values.put("entry", new BigDecimal("100"));
        values.put("quantity", BigDecimal.ONE);
        values.put("source", "MANUAL");
        values.put("plan", null);
        values.put("strategy", null);
        values.put("status", "CLOSED");
        values.put("reason", "MANUAL");
        values.put("realized", BigDecimal.ZERO);
        values.put("fee", BigDecimal.ZERO);
        values.put("funding", null);
        values.put("incomplete", false);
        values.put("widened", false);
        for (String nullable : new String[] {
            "stop",
            "take",
            "originalStop",
            "originalTake",
            "risk",
            "plannedEntry",
            "deviation",
            "adverse",
            "favorable",
            "scoreAtPlan",
            "timeframe",
            "scoreAtFill",
            "setup",
            "lessons",
            "mistakes",
            "chart"
        }) {
            values.put(nullable, null);
        }
    }

    /** A closed trade with this exit, entered an hour before it. */
    public static TradeRow closed(UUID user, UUID pair, Instant exit) {
        return new TradeRow(user, pair, exit.minusSeconds(3600), exit);
    }

    /** A closed trade entered and exited at these instants. */
    public static TradeRow closed(UUID user, UUID pair, Instant entry, Instant exit) {
        return new TradeRow(user, pair, entry, exit);
    }

    /** An open trade with this entry. */
    public static TradeRow open(UUID user, UUID pair, Instant entry) {
        TradeRow row = new TradeRow(user, pair, entry, null);
        row.values.put("status", "OPEN");
        row.values.put("reason", null);
        row.values.put("realized", null);
        row.values.put("fee", null);
        return row;
    }

    /** The gross result and the fees; the net P/L is their difference, plus any funding. */
    public TradeRow amounts(String realized, String fee) {
        values.put("realized", new BigDecimal(realized));
        values.put("fee", new BigDecimal(fee));
        return this;
    }

    /** Without the amounts, as a manual record may be. */
    public TradeRow noAmounts() {
        values.put("realized", null);
        values.put("fee", null);
        return this;
    }

    /** Without a fee, as a manual record may be. */
    public TradeRow noFee() {
        values.put("fee", null);
        return this;
    }

    public TradeRow funding(String funding) {
        values.put("funding", new BigDecimal(funding));
        return this;
    }

    public TradeRow fundingIncomplete() {
        values.put("incomplete", true);
        return this;
    }

    /** A Futures trade at leverage 5. */
    public TradeRow futures(String direction) {
        values.put("market", "FUTURES");
        values.put("direction", direction);
        values.put("leverage", 5);
        return this;
    }

    public TradeRow entry(String price, String quantity) {
        values.put("entry", new BigDecimal(price));
        values.put("quantity", new BigDecimal(quantity));
        return this;
    }

    /** The stop loss at the fill, which is also the current one. */
    public TradeRow stop(String price) {
        values.put("stop", new BigDecimal(price));
        values.put("originalStop", new BigDecimal(price));
        return this;
    }

    /** A stop loss moved after the fill. */
    public TradeRow movedStop(String current) {
        values.put("stop", new BigDecimal(current));
        return this;
    }

    public TradeRow take(String price) {
        values.put("take", new BigDecimal(price));
        values.put("originalTake", new BigDecimal(price));
        return this;
    }

    /** A take profit moved after the fill. */
    public TradeRow movedTake(String current) {
        values.put("take", new BigDecimal(current));
        return this;
    }

    public TradeRow risk(String amount) {
        values.put("risk", new BigDecimal(amount));
        return this;
    }

    public TradeRow plannedEntry(String price) {
        values.put("plannedEntry", new BigDecimal(price));
        return this;
    }

    public TradeRow deviation(String r) {
        values.put("deviation", new BigDecimal(r));
        return this;
    }

    public TradeRow excursions(String adverse, String favorable) {
        values.put("adverse", new BigDecimal(adverse));
        values.put("favorable", new BigDecimal(favorable));
        return this;
    }

    /** The setup score at activation and at the fill. */
    public TradeRow setupScores(String atPlan, String atFill) {
        values.put("scoreAtPlan", new BigDecimal(atPlan));
        values.put("scoreAtFill", new BigDecimal(atFill));
        return this;
    }

    /** The timeframe the plan was analysed on (D-112). */
    public TradeRow timeframe(String timeframe) {
        values.put("timeframe", timeframe);
        return this;
    }

    /** The stop loss was widened after the fill (D-111). */
    public TradeRow widened() {
        values.put("widened", true);
        return this;
    }

    public TradeRow reason(String reason) {
        values.put("reason", reason);
        return this;
    }

    public TradeRow strategy(UUID strategy) {
        values.put("strategy", strategy);
        return this;
    }

    /** A simulated trade of this plan. */
    public TradeRow simulated(UUID plan) {
        values.put("source", "SIMULATED");
        values.put("plan", plan);
        return this;
    }

    /** The Trader's review. */
    public TradeRow review(String setup, String lessons, String mistakes, String chart) {
        values.put("setup", setup);
        values.put("lessons", lessons);
        values.put("mistakes", mistakes);
        values.put("chart", chart);
        return this;
    }

    /** Writes the row. */
    public UUID insert(JdbcClient sql) {
        UUID id = UUID.randomUUID();
        Instant written = exit == null ? entry : exit;
        sql.sql("""
                        insert into trading_journal (journal_id, user_id, pair_id, plan_id, strategy_id, source,
                                                     market_type, direction, leverage, entry_price, stop_loss_price,
                                                     take_profit_price, original_stop_loss_price,
                                                     original_take_profit_price, exit_price, quantity, entry_time,
                                                     exit_time, close_reason, fee_amount, funding_fee_amount,
                                                     funding_incomplete, realized_pnl, risk_amount,
                                                     planned_entry_price, entry_deviation_r, max_adverse_price,
                                                     max_favorable_price, setup_score_at_plan,
                                                     setup_score_at_fill, analysis_timeframe, stop_widened,
                                                     trade_status,
                                                     setup_description,
                                                     lessons_learned, mistakes, chart_image_url, created_at, updated_at,
                                                     version)
                        values (:id, :user, :pair, :plan, :strategy, :source, :market, :direction, :leverage, :entry,
                                :stop, :take, :originalStop, :originalTake, :exitPrice, :quantity, :entryTime,
                                :exitTime, :reason, :fee, :funding, :incomplete, :realized, :risk, :plannedEntry,
                                :deviation, :adverse, :favorable, :scoreAtPlan, :scoreAtFill, :timeframe, :widened, :status,
                                :setup,
                                :lessons, :mistakes, :chart, :written, :written, 1)""")
                .params(values)
                .param("id", id)
                .param("user", user)
                .param("pair", pair)
                .param("entryTime", Timestamp.from(entry))
                .param("exitTime", exit == null ? null : Timestamp.from(exit))
                .param("exitPrice", exit == null ? null : values.get("entry"))
                .param("written", Timestamp.from(written))
                .update();
        return id;
    }
}
