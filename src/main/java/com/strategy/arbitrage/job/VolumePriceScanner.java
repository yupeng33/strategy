package com.strategy.arbitrage.job;

import com.strategy.arbitrage.service.VolumePriceService;
import com.strategy.arbitrage.util.TelegramNotifier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 每 15 分钟扫一次满足量价指标的标的（等同 Telegram 里发"做单"）。
 * 只有短线、中线都适合做单（方向一致）的币，才对它执行"做单BTC"那样的单币分析，把原因发到 Telegram。
 * 再过两道过滤（回测里效果最好的两条）：
 * 1. 横盘不做：最近 20 根 4 小时线的振幅 ÷ 波幅 小于 scan.chop-k（默认 5）。
 * 2. BTC 同向不做：BTC 近 4 小时涨超 scan.btc-pct（默认 0.5%）不做空，跌超同样幅度不做多。
 */
@Slf4j
@Component
public class VolumePriceScanner {

    @Resource
    private VolumePriceService volumePriceService;
    @Resource
    private TelegramNotifier notifier;
    @Resource
    private SignalTracker signalTracker;

    /** 20 根 4 小时线的振幅 ÷ 平均波幅，小于这个数算横盘，不做 */
    @Value("${scan.chop-k:5}")
    private double chopK;
    /** BTC 近 4 小时涨跌超过这个幅度（%），不逆着它的方向开单 */
    @Value("${scan.btc-pct:0.5}")
    private double btcPct;

    @Scheduled(fixedRate = 15 * 60 * 1000, initialDelay = 60 * 1000)
    public void scan() {
        try {
            doScan();
        } catch (Exception e) {
            log.error("量价扫描失败", e);
        }
    }

    void doScan() throws Exception {
        List<VolumePriceService.Signal> signals = volumePriceService.scanSignals();
        // 同一个币短线、中线都有信号，而且方向一致，才通知
        Map<String, Map<VolumePriceService.Mode, VolumePriceService.Result>> bySymbol = new LinkedHashMap<>();
        for (VolumePriceService.Signal s : signals) {
            VolumePriceService.Result r = s.result();
            bySymbol.computeIfAbsent(s.symbol(), k -> new EnumMap<>(VolumePriceService.Mode.class)).put(r.mode(), r);
        }
        int hit = 0, filtered = 0;
        Double btc4h = null;
        for (Map.Entry<String, Map<VolumePriceService.Mode, VolumePriceService.Result>> e : bySymbol.entrySet()) {
            VolumePriceService.Result shortR = e.getValue().get(VolumePriceService.Mode.SHORT);
            VolumePriceService.Result midR = e.getValue().get(VolumePriceService.Mode.MID);
            if (shortR == null || midR == null || shortR.dir() != midR.dir()) {
                continue;
            }
            hit++;
            String symbol = e.getKey();
            int dir = shortR.dir();
            // 过滤 1：横盘不做
            try {
                double ratio = volumePriceService.rangeToAtr4h(symbol);
                if (ratio < chopK) {
                    filtered++;
                    log.info("量价扫描：{} 4小时线振幅/波幅 {}，低于 {}，横盘，不做", symbol, String.format("%.1f", ratio), chopK);
                    continue;
                }
            } catch (Exception ex) {
                log.warn("横盘过滤查询失败 {}，放行: {}", symbol, ex.getMessage());
            }
            // 过滤 2：BTC 近 4 小时同向涨(跌)，不做空(多)
            try {
                if (btc4h == null) {
                    btc4h = volumePriceService.changePct("BTCUSDT", 240);
                }
                if ((dir == -1 && btc4h > btcPct) || (dir == 1 && btc4h < -btcPct)) {
                    filtered++;
                    log.info("量价扫描：{} {}，但 BTC 近4小时 {}%，不逆势，不做", symbol, dir == 1 ? "做多" : "做空",
                            String.format("%.2f", btc4h));
                    continue;
                }
            } catch (Exception ex) {
                log.warn("BTC 过滤查询失败，放行: {}", ex.getMessage());
            }
            try {
                notifier.send("⭐ 短线中线都适合做单\n" + volumePriceService.scanOne(symbol));
                // 假设按当前价开单，之后每 5 分钟查价，看能不能赚钱
                signalTracker.record(symbol, shortR.dir(), shortR, midR);
            } catch (Exception ex) {
                log.error("做单分析失败 {}", symbol, ex);
            }
        }
        log.info("量价扫描：{} 个信号，短线中线都适合的 {} 个，被过滤 {} 个", signals.size(), hit, filtered);
    }
}
