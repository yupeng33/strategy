package com.strategy.arbitrage.job;

import com.strategy.arbitrage.service.VolumePriceService;
import com.strategy.arbitrage.util.TelegramNotifier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 每 15 分钟扫一次满足量价指标的标的（等同 Telegram 里发"做单"），
 * 有信号就发汇总，再对每个标的执行"做单BTC"这样的单币分析，把原因发到 Telegram。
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
        log.info("量价扫描：{} 个信号", signals.size());
        if (signals.isEmpty()) {
            return;
        }
        notifier.send(volumePriceService.formatSignals(signals));
        Set<String> symbols = new LinkedHashSet<>();
        for (VolumePriceService.Signal s : signals) {
            symbols.add(s.symbol());
        }
        for (String symbol : symbols) {
            try {
                notifier.send(volumePriceService.scanOne(symbol));
            } catch (Exception e) {
                log.error("做单分析失败 {}", symbol, e);
            }
        }
    }
}
