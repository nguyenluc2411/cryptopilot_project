package com.cryptopilot.market.config;

import com.cryptopilot.common.config.SchedulingConfig;
import com.cryptopilot.market.client.BinanceAssetClient;
import com.cryptopilot.market.client.BinanceAssetProperties;
import com.cryptopilot.market.client.CoinPaprikaClient;
import com.cryptopilot.market.client.CoinPaprikaProperties;
import com.cryptopilot.market.job.CoinDescriptionJob;
import com.cryptopilot.market.job.MarketReferenceJob;
import com.cryptopilot.market.model.MarketReferenceStore;
import com.cryptopilot.market.repository.CoinRepository;
import com.cryptopilot.market.service.CoinDescriptionService;
import com.cryptopilot.market.service.MarketReferenceService;
import com.cryptopilot.market.service.impl.CoinDescriptionServiceImpl;
import com.cryptopilot.market.service.impl.MarketReferenceServiceImpl;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

/**
 * The coin names, logos and supplies and the whole market's cap from CoinPaprika, only when
 * {@code cryptopilot.market.coinpaprika.enabled} is on: off, no client, no job; the coins keep their symbols for names
 * and no logo, and the market list shows no market cap. Binance's asset list is read first for the names and logos when
 * {@code cryptopilot.market.binance-assets.enabled} is on as well (D-167).
 *
 * <p>Rule: SRS 3.1.5.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({CoinPaprikaProperties.class, BinanceAssetProperties.class})
@ConditionalOnProperty(prefix = "cryptopilot.market.coinpaprika", name = "enabled", havingValue = "true")
public class CoinPaprikaConfig {

    @Bean(destroyMethod = "close")
    CoinPaprikaClient coinPaprikaClient(CoinPaprikaProperties properties, JsonMapper json, Clock clock) {
        return new CoinPaprikaClient(properties, json, clock);
    }

    /** Binance's asset list, read before CoinPaprika for the names and logos (D-167); only when its switch is on. */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "cryptopilot.market.binance-assets", name = "enabled", havingValue = "true")
    BinanceAssetClient binanceAssetClient(BinanceAssetProperties properties, JsonMapper json) {
        return new BinanceAssetClient(properties, json);
    }

    @Bean
    CoinDescriptionService coinDescriptionService(
            CoinRepository coins,
            ObjectProvider<BinanceAssetClient> binanceAssets,
            CoinPaprikaClient client,
            CoinPaprikaProperties properties,
            PlatformTransactionManager transactions,
            Clock clock) {
        return new CoinDescriptionServiceImpl(
                coins, binanceAssets.getIfAvailable(), client, properties, transactions, clock);
    }

    @Bean
    MarketReferenceService marketReferenceService(
            CoinPaprikaClient client,
            CoinPaprikaProperties properties,
            CoinRepository coins,
            MarketReferenceStore store,
            Clock clock) {
        return new MarketReferenceServiceImpl(client, properties, coins, store, clock);
    }

    @Bean
    MarketReferenceJob marketReferenceJob(
            MarketReferenceService reference,
            @Qualifier(SchedulingConfig.BACKGROUND) TaskScheduler scheduler,
            Clock clock) {
        return new MarketReferenceJob(reference, scheduler, clock);
    }

    @Bean
    CoinDescriptionJob coinDescriptionJob(
            CoinDescriptionService descriptions,
            @Qualifier(SchedulingConfig.BACKGROUND) TaskScheduler scheduler,
            Clock clock) {
        return new CoinDescriptionJob(descriptions, scheduler, clock);
    }
}
