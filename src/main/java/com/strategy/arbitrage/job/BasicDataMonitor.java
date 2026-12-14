package com.strategy.arbitrage.job;

import com.strategy.arbitrage.common.constant.StaticConstant;
import com.strategy.arbitrage.model.FundingRate;
import com.strategy.arbitrage.model.Position;
import com.strategy.arbitrage.model.Price;
import com.strategy.arbitrage.model.TickerLimit;
import com.strategy.arbitrage.service.BgApiService;
import com.strategy.arbitrage.service.BnApiService;
import com.strategy.arbitrage.service.OkxApiService;
import com.strategy.arbitrage.util.TelegramNotifier;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Component
public class BasicDataMonitor {

    @Resource
    private BnApiService bnApiService;
    @Resource
    private BgApiService bgApiService;
    @Resource
    private OkxApiService okxApiService;

    @Scheduled(fixedRate = 5 * 60 * 1000)
    public void run() {
        log.info("🔍 开始同步费率和价格数据");
        // 先取合约信息，读费率时过滤掉没有合约信息的币（如 Bitget 的测试币）
        Map<String, TickerLimit> bnFilters = bnApiService.tickerLimit().stream().collect(Collectors.toMap(TickerLimit::getSymbol, Function.identity()));
        Map<String, TickerLimit> bgFilters = bgApiService.tickerLimit().stream().collect(Collectors.toMap(TickerLimit::getSymbol, Function.identity()));
        Map<String, TickerLimit> okxFilters = okxApiService.tickerLimit().stream().collect(Collectors.toMap(TickerLimit::getSymbol, Function.identity()));

        StaticConstant.binanceFunding = onlyWithContract(bnApiService.fundRate(null), bnFilters);
        StaticConstant.bitgetFunding = onlyWithContract(bgApiService.fundRate(null), bgFilters);
        StaticConstant.okxFunding = onlyWithContract(okxApiService.fundRate(null), okxFilters);

        StaticConstant.binancePrice = bnApiService.price(null).stream().collect(Collectors.toMap(Price::getSymbol, Price::getPrice));
        StaticConstant.bitgetPrice = bgApiService.price(null).stream().collect(Collectors.toMap(Price::getSymbol, Price::getPrice));
        StaticConstant.okxPrice = okxApiService.price(null).stream().collect(Collectors.toMap(Price::getSymbol, Price::getPrice));

        // 持仓总量：OKX、Bitget 一次取全；币安按需查，这里只清空旧缓存
        StaticConstant.okxOi = okxApiService.openInterestUsd();
        StaticConstant.bitgetOi = bgApiService.openInterestUsd();
        StaticConstant.binanceOi = new ConcurrentHashMap<>();

        StaticConstant.bnSymbolFilters = bnFilters;
        StaticConstant.bgSymbolFilters = bgFilters;
        StaticConstant.okxSymbolFilters = okxFilters;
        StaticConstant.initFlag = true;
        log.info("🔍 同步费率和价格数据结束");
    }

    private Map<String, FundingRate> onlyWithContract(List<FundingRate> rates, Map<String, TickerLimit> filters) {
        // 合约信息为空说明接口异常，此时不过滤，避免费率全被清空
        return rates.stream()
                .filter(r -> filters.isEmpty() || filters.containsKey(r.getSymbol()))
                .collect(Collectors.toMap(FundingRate::getSymbol, Function.identity()));
    }

}
