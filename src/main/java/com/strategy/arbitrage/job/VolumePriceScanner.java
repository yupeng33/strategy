package com.strategy.arbitrage.job;

import com.strategy.arbitrage.service.VolumePriceService;
import com.strategy.arbitrage.util.TelegramNotifier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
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
        Map<String, Map<VolumePriceService.Mode, Integer>> bySymbol = new LinkedHashMap<>();
        for (VolumePriceService.Signal s : signals) {
            VolumePriceService.Result r = s.result();
            bySymbol.computeIfAbsent(s.symbol(), k -> new EnumMap<>(VolumePriceService.Mode.class))
                    .put(r.mode(), r.dir());
        }
        List<String> symbols = new ArrayList<>();
        for (Map.Entry<String, Map<VolumePriceService.Mode, Integer>> e : bySymbol.entrySet()) {
            Map<VolumePriceService.Mode, Integer> m = e.getValue();
            if (m.size() == VolumePriceService.Mode.values().length && new HashSet<>(m.values()).size() == 1) {
                symbols.add(e.getKey());
            }
        }
        log.info("量价扫描：{} 个信号，短线中线都适合的 {} 个", signals.size(), symbols.size());
        for (String symbol : symbols) {
            try {
                notifier.send("⭐ 短线中线都适合做单\n" + volumePriceService.scanOne(symbol));
            } catch (Exception e) {
                log.error("做单分析失败 {}", symbol, e);
            }
        }
    }
}
