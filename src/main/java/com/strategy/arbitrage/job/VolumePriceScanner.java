package com.strategy.arbitrage.job;

import com.strategy.arbitrage.service.VolumePriceService;
import com.strategy.arbitrage.util.TelegramNotifier;
import lombok.extern.slf4j.Slf4j;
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
        int hit = 0;
        for (Map.Entry<String, Map<VolumePriceService.Mode, VolumePriceService.Result>> e : bySymbol.entrySet()) {
            VolumePriceService.Result shortR = e.getValue().get(VolumePriceService.Mode.SHORT);
            VolumePriceService.Result midR = e.getValue().get(VolumePriceService.Mode.MID);
            if (shortR == null || midR == null || shortR.dir() != midR.dir()) {
                continue;
            }
            hit++;
            String symbol = e.getKey();
            try {
                notifier.send("⭐ 短线中线都适合做单\n" + volumePriceService.scanOne(symbol));
                // 假设按当前价开单，之后每 5 分钟查价，看能不能赚钱
                signalTracker.record(symbol, shortR.dir(), shortR, midR);
            } catch (Exception ex) {
                log.error("做单分析失败 {}", symbol, ex);
            }
        }
        log.info("量价扫描：{} 个信号，短线中线都适合的 {} 个", signals.size(), hit);
    }
}
