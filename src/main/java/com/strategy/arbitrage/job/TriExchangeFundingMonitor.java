package com.strategy.arbitrage.job;

import com.strategy.arbitrage.common.constant.StaticConstant;
import com.strategy.arbitrage.common.enums.ExchangeEnum;
import com.strategy.arbitrage.model.FundingRate;
import com.strategy.arbitrage.service.BgApiService;
import com.strategy.arbitrage.service.BnApiService;
import com.strategy.arbitrage.service.OkxApiService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Component
public class TriExchangeFundingMonitor {

    private static final int TOP_N = 10;
    private static final int POLLING_INTERVAL_MINUTES = 5;
    /** 本地保存目录，相对于启动目录 */
    private static final Path OUTPUT_DIR = Paths.get("data", "funding");

    @Value("${switch.diff-fund-rate-show: false}")
    private Boolean diffFundRateShow;

    @Value("${switch.top-fund-rate-show: false}")
    private Boolean topFundRateShow;

    /** 持仓总量（USD）低于这个值的币不进排行，0 表示不过滤 */
    @Value("${filter.min-open-interest-usd:500000}")
    private double minOpenInterestUsd;

    @Resource
    private BnApiService bnApiService;
    @Resource
    private BgApiService bgApiService;
    @Resource
    private OkxApiService okxApiService;

    @Scheduled(fixedRate = POLLING_INTERVAL_MINUTES * 60 * 1000, initialDelay = 3 * 1000)
    public void run() {
        while (!StaticConstant.initFlag) {
            long sleepTime = 5;
            log.info("⏳ 数据未初始化，休眠 {} 秒后重试", sleepTime);
            try {
                Thread.sleep(sleepTime * 1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("等待数据初始化被中断，退出本轮资金费率监控");
                return;
            }
        }

        StringBuilder report = new StringBuilder();
        List<RateDiff> shownDiffs = new ArrayList<>();
        Map<String, List<FundingRate>> shownTop = new LinkedHashMap<>();

        if (diffFundRateShow) {
            log.info("🔍 三交易所资金费率监控系统启动（OKX + 币安 + Bitget）...");
            log.info("📊 每 {} 分钟输出资金费率差距最大的前 {} 组合", POLLING_INTERVAL_MINUTES, TOP_N);

            List<RateDiff> diffs = new ArrayList<>();
            // 两两对比：OKX vs 币安
            compareAndAdd(diffs, "OKX", "Binance", StaticConstant.okxFunding, StaticConstant.binanceFunding, StaticConstant.okxPrice, StaticConstant.binancePrice);
            // OKX vs Bitget
            compareAndAdd(diffs, "OKX", "Bitget", StaticConstant.okxFunding, StaticConstant.bitgetFunding, StaticConstant.okxPrice, StaticConstant.bitgetPrice);
            // 币安 vs Bitget
            compareAndAdd(diffs, "Binance", "Bitget", StaticConstant.binanceFunding, StaticConstant.bitgetFunding, StaticConstant.binancePrice, StaticConstant.bitgetPrice);

            // 按利差排序，取 Top 20
            diffs.sort((a, b) -> Double.compare(b.diff, a.diff));
            // 两边持仓都够大的才进排行
            List<RateDiff> top20 = diffs.stream()
                    .filter(d -> isLiquid(d.exchangeA, d.symbol) && isLiquid(d.exchangeB, d.symbol))
                    .limit(TOP_N)
                    .toList();
            shownDiffs.addAll(top20);
            report.append(buildTop20(top20));
        }

        if (topFundRateShow) {
            shownTop.put(ExchangeEnum.OKX.getAbbr(), topRates(StaticConstant.okxFunding.values(), "OKX"));
            shownTop.put(ExchangeEnum.BINANCE.getAbbr(), topRates(StaticConstant.binanceFunding.values(), "Binance"));
            shownTop.put(ExchangeEnum.BITGET.getAbbr(), topRates(StaticConstant.bitgetFunding.values(), "Bitget"));
            shownTop.forEach((exchange, rates) -> report.append(buildTopByExchange(rates, exchange)));
        }

        if (report.length() > 0) {
            System.out.print(report);
            saveToFile(report.toString());
            saveImage(shownTop, shownDiffs);
        }
    }

    // ================== 保存最新一轮的图片（覆盖写），供外部推送读取 ==================
    private static void saveImage(Map<String, List<FundingRate>> top, List<RateDiff> diffs) {
        try {
            Files.createDirectories(OUTPUT_DIR);
            String time = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
            // 先写临时文件再改名，避免外部读到写了一半的图片
            Path tmp = OUTPUT_DIR.resolve("latest.png.tmp");
            FundingImageRenderer.render(time, top, diffs, tmp);
            Files.move(tmp, OUTPUT_DIR.resolve("latest.png"),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            log.error("保存资金费率图片失败", e);
        }
    }

    private List<FundingRate> topRates(java.util.Collection<FundingRate> rates, String exchange) {
        return rates.stream()
                .sorted((a, b) -> Double.compare(b.getAbsRate(), a.getAbsRate()))
                .filter(r -> isLiquid(exchange, r.getSymbol()))
                .limit(10)
                .toList();
    }

    /**
     * 该币在该所的持仓总量（USD）是否达到下限。
     * 查不到持仓数据时不过滤，避免接口出错时榜单被清空。
     */
    boolean isLiquid(String exchange, String symbol) {
        if (minOpenInterestUsd <= 0) {
            return true;
        }
        Double oi = openInterestUsd(exchange, symbol);
        return oi == null || oi >= minOpenInterestUsd;
    }

    /** 持仓总量（USD），查不到返回 null。币安没有批量接口，按需查询，结果缓存到下一轮同步 */
    Double openInterestUsd(String exchange, String symbol) {
        switch (exchange) {
            case "OKX":
                return StaticConstant.okxOi.get(symbol);
            case "Bitget":
                return StaticConstant.bitgetOi.get(symbol);
            default:
                Double oi = StaticConstant.binanceOi.get(symbol);
                if (oi == null) {
                    oi = bnApiService.openInterestUsd(symbol);
                    if (oi != null) {
                        StaticConstant.binanceOi.put(symbol, oi);
                    }
                }
                return oi;
        }
    }

    // ================== 保存最新一轮到本地文件（覆盖写） ==================
    private static void saveToFile(String content) {
        try {
            Files.createDirectories(OUTPUT_DIR);
            // 只保存最新一轮（覆盖写），供外部推送读取
            Files.writeString(OUTPUT_DIR.resolve("latest.txt"), content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.error("保存资金费率文件失败", e);
        }
    }

    // ================== 对比并添加 ==================
    static void compareAndAdd(List<RateDiff> list,
                                     String exchangeA, String exchangeB,
                                     Map<String, FundingRate> fundingA, Map<String, FundingRate> fundingB,
                                     Map<String, Double> priceA, Map<String, Double> priceB) {

        for (String symbolA : fundingA.keySet()) {
            FundingRate rateB = fundingB.get(symbolA);
            if (rateB == null) continue;

            FundingRate rateA = fundingA.get(symbolA);
            double diff = Math.abs(rateA.getRate() - rateB.getRate());
            if (diff < 1e-8) continue; // 忽略极小差异

            Double priceAA = priceA.get(symbolA);
            Double priceBB = priceB.get(symbolA);
            if (priceAA == null || priceBB == null || priceAA <= 0 || priceBB <= 0) {
                continue;
            }

            list.add(new RateDiff(
                getCommonSymbol(symbolA, exchangeA),
                exchangeA, exchangeB, priceAA, priceBB,
                rateA.getInterval(), rateB.getInterval(),
                rateA.getRate(), rateB.getRate(), diff
            ));
        }
    }

    // ================== 获取公共显示名称 ==================
    private static String getCommonSymbol(String symbol, String exchange) {
        if (exchange.equals("OKX")) {
            return symbol.replace("-SWAP", "");
        } else {
            return symbol.split("_")[0];
        }
    }

    // ================== 利差 Top N ==================
    private static String buildTop20(List<RateDiff> list) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("%n%s%n", "=".repeat(140)));
        sb.append(String.format("%-16s %-8s %-8s %-8s %-10s %-10s %-10s %-10s %-8s %-8s %-10s %-10s%n",
                "代币", "交易所A", "交易所B", "A价格", "B价格", "价差(%)", "A费率(%)", "B费率(%)", "A间隔", "B间隔", "利差(%)", "A-B方向"));
        sb.append(String.format("%s%n", "-".repeat(140)));

        for (RateDiff d : list) {
            String direction = d.fundingRateA > d.fundingRateB ? "高→低" : "低→高";
            sb.append(String.format("%-16s %-10s %-10s %-10.6f %-12.6f %-8.2f % -12.6f % -12.6f %-10d %-10d %-12.6f %-10s%n",
                    d.symbol,
                    d.exchangeA,
                    d.exchangeB,
                    d.priceA,
                    d.priceB,
                    Math.abs(d.priceA - d.priceB) / d.priceA * 100,
                    d.fundingRateA * 100,
                    d.fundingRateB * 100,
                    d.intervalA,
                    d.intervalB,
                    d.diff * 100,
                    direction));
        }
        sb.append(String.format("%s%n", "=".repeat(140)));
        sb.append(String.format("✅ 当前时间: %s | 共匹配 %d 个组合，已输出前 %d 名%n", new Date(), list.size(), Math.min(TOP_N, list.size())));
        return sb.toString();
    }

    // ================== 交易所 |费率| Top 10 ==================
    private static String buildTopByExchange(List<FundingRate> filtered, String exchange) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("%n🔥 %s |资金费率| Top 10 (%s):%n", exchange, new Date()));
        sb.append(String.format("%-8s %-12s %-8s %-8s %s%n", "交易所", "合约", "费率(%)", "间隔", "下次结算"));
        sb.append(String.format("%s%n", "-".repeat(50)));
        filtered.forEach(r -> sb.append(r).append(System.lineSeparator()));
        return sb.toString();
    }

    // ================== 数据模型 ==================
    static class RateDiff {
        String symbol;
        String exchangeA, exchangeB;
        double priceA, priceB;
        long intervalA, intervalB;
        double fundingRateA, fundingRateB, diff;

        public RateDiff(String symbol, String exchangeA, String exchangeB,
                        double priceA, double priceB, long intervalA, long intervalB,
                        double fundingRateA, double fundingRateB, double diff) {
            this.symbol = symbol;
            this.exchangeA = exchangeA;
            this.exchangeB = exchangeB;
            this.priceA = priceA;
            this.priceB = priceB;
            this.intervalA = intervalA;
            this.intervalB = intervalB;
            this.fundingRateA = fundingRateA;
            this.fundingRateB = fundingRateB;
            this.diff = diff;
        }
    }
}