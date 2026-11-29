package com.cryptopilot.paper.service.impl;

import com.cryptopilot.billing.EffectivePlan;
import com.cryptopilot.billing.EntitlementApi;
import com.cryptopilot.billing.model.enums.PlanTier;
import com.cryptopilot.common.exception.BusinessException;
import com.cryptopilot.common.exception.ErrorCode;
import com.cryptopilot.common.exception.ResourceNotFoundException;
import com.cryptopilot.common.lock.UserLock;
import com.cryptopilot.market.CoinListing;
import com.cryptopilot.market.MarketApi;
import com.cryptopilot.market.MarketHealth;
import com.cryptopilot.market.TradablePair;
import com.cryptopilot.market.model.enums.MarketType;
import com.cryptopilot.paper.config.PaperAccountProperties;
import com.cryptopilot.paper.config.PaperResetProperties;
import com.cryptopilot.paper.dto.response.ResetQuotaResponse;
import com.cryptopilot.paper.dto.response.WalletResetResponse;
import com.cryptopilot.paper.entity.PaperBalance;
import com.cryptopilot.paper.entity.PaperLedgerEntry.Ref;
import com.cryptopilot.paper.entity.PaperWalletReset;
import com.cryptopilot.paper.model.PaperAccount;
import com.cryptopilot.paper.model.UsdtRate;
import com.cryptopilot.paper.model.enums.LedgerEntryType;
import com.cryptopilot.paper.model.enums.LedgerRefType;
import com.cryptopilot.paper.model.enums.PositionStatus;
import com.cryptopilot.paper.model.enums.WalletType;
import com.cryptopilot.paper.repository.FuturesPositionRepository;
import com.cryptopilot.paper.repository.PaperAccountRepository;
import com.cryptopilot.paper.repository.PaperBalanceRepository;
import com.cryptopilot.paper.repository.PaperOrderRepository;
import com.cryptopilot.paper.repository.PaperWalletResetRepository;
import com.cryptopilot.paper.service.PaperAccountService;
import com.cryptopilot.paper.service.PaperWalletResetService;
import com.cryptopilot.trading.SpotExitPrice;
import com.cryptopilot.trading.TradeJournal;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Resets both demo wallets to their opening grants under the Trader's paper lock, in one transaction, counted once.
 *
 * <ol>
 *   <li>Both markets must be trading (D-159): the reset values the wallets and the Spot grant's cost at their prices.
 *   <li>The tier must allow resets ({@code cryptopilot.paper.reset.per-period}) and the paid period must have one
 *       left: the period begins with the last payment for a subscription, so a renewal or an upgrade starts a fresh
 *       count.
 *   <li>Neither wallet may hold a working order (as Binance asks for pending orders to be cancelled first), nor the
 *       Futures wallet an open position, whose margin and liquidation price stand on the wallet. All of it is checked
 *       before anything changes, so a refusal leaves both wallets as they were.
 *   <li>Each coin of each wallet moves to its grant, a coin outside the grant to zero, through RESET ledger rows that
 *       point at the reset; the coins of the Spot grant start their cost again at their price now, as at the opening
 *       (TR-13).
 *   <li>The journal's OPEN Spot records of paper buys close at each pair's last price (MANUAL), so a later sale of
 *       the grant's coin never closes them (RF-35).
 *   <li>The reset is stored once with each wallet's worth before and after, which the PnL of the day leaves out
 *       (TR-28). When both wallets already hold their grants nothing is stored and nothing is counted.
 * </ol>
 *
 * <p>Rule: D-86, Q-T5 revised 2026-11-29; TR-13; TR-28.
 */
@Service
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class PaperWalletResetServiceImpl implements PaperWalletResetService {

    private static final Logger log = LoggerFactory.getLogger(PaperWalletResetServiceImpl.class);
    private static final List<WalletType> WALLETS = List.of(WalletType.SPOT, WalletType.FUTURES);

    private final PaperAccountRepository accounts;
    private final PaperBalanceRepository balances;
    private final PaperOrderRepository orders;
    private final FuturesPositionRepository positions;
    private final PaperWalletResetRepository resets;
    private final PaperWallets wallets;
    private final PaperEquity equity;
    private final QuoteUsdtRate usdtRates;
    private final PaperAccountProperties grants;
    private final PaperResetProperties limits;
    private final PaperAccountService accountService;
    private final EntitlementApi entitlements;
    private final MarketApi market;
    private final MarketHealth health;
    private final UserLock lock;
    private final Clock clock;
    private final TradeJournal journal;

    @Override
    @Transactional
    public WalletResetResponse reset(UUID userId) {
        lock.lock(PaperAccountServiceImpl.LOCK_SCOPE, userId);
        // D-159: the reset values both wallets and the Spot grant's cost at the market's prices.
        health.requireTrading(MarketType.SPOT);
        health.requireTrading(MarketType.FUTURES);
        PaperAccount account =
                accounts.findByUserId(userId).orElseThrow(() -> new ResourceNotFoundException("PaperAccount", userId));
        Quota quota = quotaOf(userId);
        if (quota.periodStart() == null && limits.allowed(quota.tier()) > 0) {
            // A paid tier held without a payment (granted by an administrator): no paid period to count resets in.
            throw new BusinessException(
                    ErrorCode.PAPER_RESET_NO_PAID_PERIOD,
                    quota.tier() + " counts its demo wallet resets per paid period from its payment, and this"
                            + " subscription has none",
                    quota.tier().name());
        }
        if (quota.allowed() == 0) {
            throw new BusinessException(
                    ErrorCode.PLAN_FEATURE_NOT_INCLUDED,
                    quota.tier() + " has no demo wallet reset; " + lowestTierWithResets() + " has",
                    lowestTierWithResets());
        }
        if (quota.used() >= quota.allowed()) {
            throw new BusinessException(
                    ErrorCode.PAPER_RESET_LIMIT_REACHED,
                    quota.tier() + " allows " + quota.allowed() + " demo wallet resets per paid period and "
                            + quota.used() + " were made",
                    String.valueOf(quota.allowed()),
                    String.valueOf(quota.used()),
                    quota.tier().name());
        }
        // Every refusal comes before the first change, so a refused reset leaves both wallets as they were.
        WALLETS.forEach(wallet -> requireNothingWorking(userId, wallet));

        Map<WalletType, Plan> plans = new LinkedHashMap<>();
        WALLETS.forEach(wallet -> plans.put(wallet, planOf(userId, wallet)));
        if (plans.values().stream().noneMatch(Plan::changes)) {
            return response(userId, quota);
        }

        Instant now = clock.instant();
        // The coin the records stand on goes back to the grant: they close now, not at a later sale (F3).
        journal.closeSpotOnReset(userId, exitPrices(journal.openSpotPairs(userId)), now);
        PaperEquity.Worth before = equity.worth(userId);
        PaperWalletReset reset =
                resets.save(PaperWalletReset.of(userId, quota.periodStart(), now, before.spot(), before.futures()));
        Ref ref = Ref.to(LedgerRefType.RESET, reset.getId());
        plans.forEach((wallet, plan) -> plan.targets()
                .forEach((coinId, target) -> moveTo(
                        account, wallet, plan.coins().get(coinId), plan.held().get(coinId), target, ref)));
        resets.flush();
        PaperEquity.Worth after = equity.worth(userId);
        reset.worthAfter(after.spot(), after.futures());
        log.info(
                "Demo wallets of user {} reset to their grants ({} of {} resets of the period since {})",
                userId,
                quota.used() + 1,
                quota.allowed(),
                quota.periodStart());
        return response(userId, quotaOf(userId));
    }

    @Override
    @Transactional(readOnly = true)
    public ResetQuotaResponse quota(UUID userId) {
        return quotaOf(userId).response();
    }

    /** Refuses while the wallet has a working order or, for Futures, an open position. */
    private void requireNothingWorking(UUID userId, WalletType wallet) {
        MarketType market = wallet == WalletType.SPOT ? MarketType.SPOT : MarketType.FUTURES;
        long working = orders.countByUserIdAndMarketTypeAndOrderStatusIn(userId, market, PaperPlanServiceImpl.LIVE);
        if (working > 0) {
            throw new BusinessException(
                    ErrorCode.PAPER_RESET_OPEN_ORDERS,
                    "the " + wallet + " wallet has " + working + " working order(s): cancel them first",
                    wallet.name(),
                    String.valueOf(working));
        }
        if (wallet == WalletType.FUTURES) {
            long open = positions.countByUserIdAndPositionStatus(userId, PositionStatus.OPEN);
            if (open > 0) {
                throw new BusinessException(
                        ErrorCode.PAPER_RESET_OPEN_POSITIONS,
                        "the Futures wallet has " + open + " open position(s): close them first",
                        wallet.name(),
                        String.valueOf(open));
            }
        }
    }

    /** What the reset sets {@code wallet} to: each coin it touches, its balance now and its grant. */
    private Plan planOf(UUID userId, WalletType wallet) {
        Map<String, BigDecimal> grant = wallet == WalletType.SPOT ? grants.spotGrant() : grants.futuresGrant();
        Map<UUID, CoinListing> coins = coinsOf(userId, wallet, grant.keySet());
        Map<UUID, BigDecimal> targets = new LinkedHashMap<>();
        coins.values().forEach(coin -> targets.put(coin.coinId(), grant.getOrDefault(coin.symbol(), BigDecimal.ZERO)));
        Map<UUID, PaperBalance> held = balances.findByUserIdAndWalletType(userId, wallet).stream()
                .collect(Collectors.toMap(PaperBalance::getCoinId, Function.identity()));
        return new Plan(coins, targets, held);
    }

    private WalletResetResponse response(UUID userId, Quota quota) {
        return new WalletResetResponse(
                accountService.wallet(userId, WalletType.SPOT),
                accountService.wallet(userId, WalletType.FUTURES),
                quota.response());
    }

    /**
     * The coins the reset touches: those of the grant (stored first if the symbol synchronisation has not stored them
     * yet) and every coin the wallet holds.
     */
    private Map<UUID, CoinListing> coinsOf(UUID userId, WalletType wallet, Set<String> granted) {
        Map<UUID, CoinListing> coins = new LinkedHashMap<>();
        market.ensureCoins(granted).forEach(coin -> coins.put(coin.coinId(), coin));
        Set<UUID> heldIds = new HashSet<>();
        balances.findByUserIdAndWalletType(userId, wallet).forEach(balance -> heldIds.add(balance.getCoinId()));
        heldIds.removeAll(coins.keySet());
        if (!heldIds.isEmpty()) {
            market.coins(heldIds).forEach(coin -> coins.put(coin.coinId(), coin));
        }
        return coins;
    }

    /** Moves one coin of the wallet to {@code target} through a RESET row; the Spot grant's cost starts again. */
    private void moveTo(
            PaperAccount account,
            WalletType wallet,
            CoinListing coin,
            PaperBalance balance,
            BigDecimal target,
            Ref ref) {
        if (coin == null) {
            throw new IllegalStateException("a coin of the reset is not stored");
        }
        if (balance != null && balance.getLockedAmount().signum() != 0) {
            // No working order is left, so nothing can be locked; a lock here is a defect, and the reset rolls back.
            throw new IllegalStateException("paper balance " + balance.getId() + " is locked with no working order");
        }
        BigDecimal delta = target.subtract(totalOf(balance));
        PaperBalance moved = balance;
        if (delta.signum() != 0) {
            // As a transfer moves USDT in and out of either wallet; no position is open, so the Futures wallet is
            // free to take from.
            moved = delta.signum() > 0
                    ? wallets.credit(account, wallet, coin, delta, LedgerEntryType.RESET, ref)
                    : wallets.debit(account, wallet, coin, delta.negate(), LedgerEntryType.RESET, ref);
        }
        if (moved != null && wallet == WalletType.SPOT && !QuoteUsdtRate.isUsdt(coin)) {
            if (target.signum() == 0) {
                moved.restartCost(BigDecimal.ZERO);
            } else {
                UsdtRate price = usdtRates.current(coin);
                moved.restartCost(price.known() ? price.valueOf(target) : null);
            }
        }
    }

    /**
     * The last price of each pair with its quote's USDT rate, for the records a Spot reset closes.
     *
     * @throws BusinessException {@code MARKET_PRICE_UNAVAILABLE} when a pair has no price; the reset rolls back
     */
    private Map<UUID, SpotExitPrice> exitPrices(Set<UUID> pairIds) {
        Map<UUID, SpotExitPrice> prices = new LinkedHashMap<>();
        for (UUID pairId : pairIds) {
            TradablePair pair = market.tradablePair(pairId, MarketType.SPOT)
                    .orElseThrow(() -> new ResourceNotFoundException("CryptoPair", pairId));
            BigDecimal last = market.currentLastPrice(MarketType.SPOT, pair.symbol())
                    .orElseThrow(() -> new BusinessException(
                            ErrorCode.MARKET_PRICE_UNAVAILABLE,
                            "no current last price for " + pair.symbol() + " to close its journal records"));
            BigDecimal rate = market.pairCoins(pairId)
                    .map(coins -> usdtRates.current(coins.quote()).rate())
                    .orElse(null);
            prices.put(pairId, new SpotExitPrice(last, rate));
        }
        return prices;
    }

    private static BigDecimal totalOf(PaperBalance balance) {
        return balance == null ? BigDecimal.ZERO : balance.total();
    }

    private Quota quotaOf(UUID userId) {
        EffectivePlan plan = entitlements.effectivePlan(userId);
        Optional<Instant> start = entitlements.paidPeriodStart(userId);
        int allowed = start.isPresent() ? limits.allowed(plan.tier()) : 0;
        long used = start.map(from -> resets.countByUserIdAndResetAtGreaterThanEqual(userId, from))
                .orElse(0L);
        return new Quota(plan.tier(), allowed, used, start.orElse(null));
    }

    private PlanTier lowestTierWithResets() {
        return Arrays.stream(PlanTier.values())
                .filter(tier -> limits.allowed(tier) > 0)
                .findFirst()
                .orElse(PlanTier.PRO);
    }

    /** One wallet's coins, their target amounts and the balances they hold now. */
    private record Plan(Map<UUID, CoinListing> coins, Map<UUID, BigDecimal> targets, Map<UUID, PaperBalance> held) {

        boolean changes() {
            return targets.entrySet().stream()
                    .anyMatch(target -> totalOf(held.get(target.getKey())).compareTo(target.getValue()) != 0);
        }
    }

    /** The resets of the current paid period. */
    private record Quota(PlanTier tier, int allowed, long used, Instant periodStart) {

        ResetQuotaResponse response() {
            return new ResetQuotaResponse(tier.name(), allowed, used, Math.max(0, allowed - used), periodStart);
        }
    }
}
