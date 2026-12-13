package com.cryptopilot.market.service.impl;

import com.cryptopilot.market.client.BinanceAsset;
import com.cryptopilot.market.client.BinanceAssetClient;
import com.cryptopilot.market.client.BinanceAssetException;
import com.cryptopilot.market.client.CoinPaprikaClient;
import com.cryptopilot.market.client.CoinPaprikaCoin;
import com.cryptopilot.market.client.CoinPaprikaException;
import com.cryptopilot.market.client.CoinPaprikaProperties;
import com.cryptopilot.market.entity.Coin;
import com.cryptopilot.market.model.CoinPaprikaDirectory;
import com.cryptopilot.market.repository.CoinRepository;
import com.cryptopilot.market.service.CoinDescriptionService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Fills in the names and logos of the coins Binance lists: from Binance's own asset list first, then from CoinPaprika's
 * coin list for what that left out (D-167).
 *
 * <h2>Binance's asset list</h2>
 *
 * <p>One call names every asset the exchange lists by the code its symbols use, so a coin is found by its symbol with
 * no matching, tokenised stocks and newly listed coins included, which CoinPaprika may not list or may list under
 * another ticker. A futures contract in thousands takes its coin's logo, as below. An unreadable list is logged and the
 * run goes on with CoinPaprika alone; while it fails, no coin is put aside (see below), since the list may have it once
 * it answers again.
 *
 * <h2>How CoinPaprika matches a coin</h2>
 *
 * <p>By ticker, the only thing the two share. A ticker is not unique (many tokens call themselves {@code BTC}), so of
 * the tracked, ranked coins with the ticker the one with the best rank by market cap wins: the coin a major exchange
 * lists is the large one. Where that is still wrong, because CoinPaprika spells the coin otherwise (Toncoin is
 * {@code GRAM} there) or a larger coin shares its ticker, configuration names the CoinPaprika id by symbol
 * ({@link CoinPaprikaProperties#overrides()}). A Binance Futures contract that counts in thousands ({@code 1000PEPE},
 * {@code 1MBABYDOGE}) takes the logo of its coin ({@code PEPE}) but keeps its own name, which is not the coin's.
 *
 * <h2>What is read</h2>
 *
 * <p>Only for the coins Binance's list left without a name or a logo: the list once per run, then one coin at a time
 * for the logo, which the list lacks: only for a coin still without a logo, each id at most once, with a pause between
 * two calls. A coin is described once, so after the first run only newly listed coins cost a call, and a coin
 * CoinPaprika had nothing more for is tried again only after {@code retry-unmatched-after}, since CoinPaprika may list
 * it later.
 *
 * <h2>What a failure does</h2>
 *
 * <p>Everything is read before anything is written, outside any transaction, so the database is never held while
 * Binance or CoinPaprika is waited for. A failed CoinPaprika list is thrown once what Binance's list gave is written.
 * A coin CoinPaprika refuses (a 4xx) goes without a logo this time; a rate limit or no answer stops the logo calls, and
 * the names and logos read so far are still written. A coin found by neither stays as it is, its symbol for a name and
 * no logo, which the pages show with a letter badge.
 *
 * <h2>A pair brought into service</h2>
 *
 * <p>{@link #retryTried()} forgets which coins were put aside, so the run that follows a pair the administrator turns on
 * or adds tries its coin at once rather than a day later.
 *
 * <p>Rule: SRS 3.1.5; BR-09; UC-45; D-167.
 *
 * <p>Reference: Nygard, M. T. (2018). <i>Release It!</i> (2nd ed.). Pragmatic Bookshelf ("Steady State": what is
 * remembered expires, so the set stays bounded and a coin listed later is found).
 */
public class CoinDescriptionServiceImpl implements CoinDescriptionService {

    private static final Logger log = LoggerFactory.getLogger(CoinDescriptionServiceImpl.class);

    /** A contract quoted per thousand or per million of its coin, and the coin. */
    private static final Pattern MULTIPLIED = Pattern.compile("^(?:1000000|1000|1M)([A-Z][A-Z0-9]*)$");

    private final CoinRepository coins;
    private final BinanceAssetClient binanceAssets;
    private final CoinPaprikaClient client;
    private final CoinPaprikaProperties properties;
    private final TransactionTemplate readWrite;
    private final Clock clock;

    /**
     * Symbols tried in this process with nothing more CoinPaprika could give (no match, or a match without a name or
     * logo to add), and when. While every undescribed coin is one settled within {@code retry-unmatched-after}, a run
     * reads nothing.
     */
    private final ConcurrentMap<String, Instant> settled = new ConcurrentHashMap<>();

    /** Described by CoinPaprika alone. */
    public CoinDescriptionServiceImpl(
            CoinRepository coins,
            CoinPaprikaClient client,
            CoinPaprikaProperties properties,
            PlatformTransactionManager transactions,
            Clock clock) {
        this(coins, null, client, properties, transactions, clock);
    }

    /** @param binanceAssets Binance's asset list, read first; null to describe by CoinPaprika alone */
    public CoinDescriptionServiceImpl(
            CoinRepository coins,
            BinanceAssetClient binanceAssets,
            CoinPaprikaClient client,
            CoinPaprikaProperties properties,
            PlatformTransactionManager transactions,
            Clock clock) {
        this.coins = coins;
        this.binanceAssets = binanceAssets;
        this.client = client;
        this.properties = properties;
        this.readWrite = new TransactionTemplate(transactions);
        this.clock = clock;
    }

    /** What one coin is to become. */
    private record Description(String name, String logo) {

        static final Description NONE = new Description(null, null);

        boolean isEmpty() {
            return name == null && logo == null;
        }
    }

    @Override
    public int describeCoins() {
        Instant now = clock.instant();
        Instant expired = now.minus(properties.retryUnmatchedAfter());
        settled.values().removeIf(at -> at.isBefore(expired));
        List<Coin> undescribed = coins.findUndescribed();
        if (undescribed.isEmpty() || undescribed.stream().allMatch(coin -> settled.containsKey(coin.getSymbol()))) {
            return 0;
        }
        Optional<Map<String, BinanceAsset>> binance = binanceAssets();
        Map<UUID, Description> planned = new HashMap<>();
        List<Coin> rest = new ArrayList<>();
        for (Coin coin : undescribed) {
            Description fromBinance =
                    binance.map(assets -> fromBinance(coin, assets)).orElse(Description.NONE);
            if (!fromBinance.isEmpty()) {
                planned.put(coin.getId(), fromBinance);
            }
            if (lacksAfter(coin, fromBinance)) {
                rest.add(coin);
            }
        }
        Set<String> tried = new HashSet<>();
        CoinPaprikaException failure = null;
        if (!rest.isEmpty()) {
            try {
                fromCoinPaprika(rest, planned, tried);
            } catch (CoinPaprikaException e) {
                failure = e;
            }
        }
        int result = write(planned);
        if (binanceAssets == null || binance.isPresent()) {
            // While Binance's list fails a coin is not put aside: the list may name it once it answers again.
            settle(tried, now);
        }
        if (result > 0) {
            log.info("Coin descriptions: {} of {} undescribed coins described", result, undescribed.size());
        }
        if (failure != null) {
            throw failure;
        }
        return result;
    }

    @Override
    public void retryTried() {
        settled.clear();
    }

    /** Binance's assets by code, or empty when there is no client or its list could not be read. */
    private Optional<Map<String, BinanceAsset>> binanceAssets() {
        if (binanceAssets == null) {
            return Optional.empty();
        }
        try {
            Map<String, BinanceAsset> byCode = new HashMap<>();
            binanceAssets.assets().forEach(asset -> byCode.putIfAbsent(asset.code(), asset));
            return Optional.of(byCode);
        } catch (BinanceAssetException failure) {
            log.warn("Coin descriptions: Binance's asset list failed ({}); CoinPaprika alone", failure.getMessage());
            return Optional.empty();
        } catch (RuntimeException unexpected) {
            log.error("Coin descriptions: Binance's asset list failed unexpectedly; CoinPaprika alone", unexpected);
            return Optional.empty();
        }
    }

    /** What Binance's list gives a coin: its asset's name and logo, or a contract in thousands its coin's logo. */
    private static Description fromBinance(Coin coin, Map<String, BinanceAsset> assets) {
        BinanceAsset own = assets.get(coin.getSymbol());
        BinanceAsset logoOf = own != null
                ? own
                : underlying(coin.getSymbol()).map(assets::get).orElse(null);
        String name = own == null || !namedAfterSymbol(coin) ? null : own.name();
        String logo = logoOf == null || coin.getLogoUrl() != null ? null : logoOf.logoUrl();
        return new Description(name, logo);
    }

    /**
     * Whether a coin still lacks something once {@code given} is applied: its name, unless it is a contract in
     * thousands, which keeps its own, or its logo.
     */
    private static boolean lacksAfter(Coin coin, Description given) {
        boolean name = namedAfterSymbol(coin)
                && given.name() == null
                && underlying(coin.getSymbol()).isEmpty();
        boolean logo = coin.getLogoUrl() == null && given.logo() == null;
        return name || logo;
    }

    private static boolean namedAfterSymbol(Coin coin) {
        return coin.getCoinName().equals(coin.getSymbol());
    }

    /**
     * Fills in from CoinPaprika what Binance's list left out of these coins, adding to {@code planned}; the symbols with
     * nothing more CoinPaprika could give go to {@code tried}.
     *
     * @throws CoinPaprikaException when CoinPaprika's list could not be read
     */
    private void fromCoinPaprika(List<Coin> rest, Map<UUID, Description> planned, Set<String> tried) {
        CoinPaprikaDirectory directory = new CoinPaprikaDirectory(client.coins(), properties.overrides());
        Logos logos = new Logos();
        for (Coin coin : rest) {
            Description before = planned.getOrDefault(coin.getId(), Description.NONE);
            Optional<CoinPaprikaCoin> same = directory.find(coin.getSymbol());
            Optional<CoinPaprikaCoin> logoOf =
                    same.isPresent() ? same : underlying(coin.getSymbol()).flatMap(directory::find);
            if (logoOf.isEmpty()) {
                tried.add(coin.getSymbol());
                continue;
            }
            String name = before.name() != null
                    ? before.name()
                    : same.map(CoinPaprikaCoin::name).orElse(null);
            boolean hasLogo = coin.getLogoUrl() != null || before.logo() != null;
            String logo = hasLogo ? before.logo() : logos.of(logoOf.get().id());
            if (hasLogo || logos.answered(logoOf.get().id())) {
                tried.add(coin.getSymbol());
            }
            Description description = new Description(name, logo);
            if (!description.isEmpty()) {
                planned.put(coin.getId(), description);
            }
        }
    }

    /** Writes what was read, in one short transaction; how many coins changed. */
    private int write(Map<UUID, Description> planned) {
        if (planned.isEmpty()) {
            return 0;
        }
        Integer changed = readWrite.execute(status -> {
            int count = 0;
            for (Coin coin : coins.findAllByIdIn(planned.keySet())) {
                Description description = planned.get(coin.getId());
                if (description != null && coin.describe(description.name(), description.logo())) {
                    coins.save(coin);
                    count++;
                }
            }
            return count;
        });
        return changed == null ? 0 : changed;
    }

    private void settle(Set<String> symbols, Instant at) {
        symbols.forEach(symbol -> settled.put(symbol, at));
    }

    /** {@code PEPE} for {@code 1000PEPE}, or empty for a symbol that is a coin itself. */
    static Optional<String> underlying(String symbol) {
        Matcher matcher = MULTIPLIED.matcher(symbol);
        return matcher.matches() ? Optional.of(matcher.group(1)) : Optional.empty();
    }

    /** The logo calls of one run: each id at most once, paced, stopped by a rate limit or an outage. */
    private final class Logos {

        private final Map<String, Optional<String>> read = new HashMap<>();
        private boolean stopped;
        private int calls;

        String of(String id) {
            Optional<String> known = read.get(id);
            if (known != null) {
                return known.orElse(null);
            }
            if (stopped) {
                return null;
            }
            if (calls++ > 0) {
                pause(properties.detailDelay());
            }
            Optional<String> logo;
            try {
                logo = client.logo(id);
            } catch (CoinPaprikaException failure) {
                if (failure.serviceAnswered() && !failure.rateLimited()) {
                    logo = Optional.empty();
                } else {
                    stopped = true;
                    log.warn(
                            "Coin descriptions: CoinPaprika logo calls stopped ({}); the next synchronisation goes on",
                            failure.getMessage());
                    return null;
                }
            }
            read.put(id, logo);
            return logo.orElse(null);
        }

        /** Whether CoinPaprika answered for this id in this run (a logo or none), rather than the calls stopping. */
        boolean answered(String id) {
            return read.containsKey(id);
        }
    }

    private static void pause(Duration delay) {
        if (delay.isZero() || delay.isNegative()) {
            return;
        }
        try {
            Thread.sleep(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CoinPaprikaException("interrupted between CoinPaprika calls", 0, e);
        }
    }
}
