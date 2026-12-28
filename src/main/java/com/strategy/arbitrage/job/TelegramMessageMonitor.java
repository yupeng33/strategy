package com.strategy.arbitrage.job;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.strategy.arbitrage.common.enums.TelegramOperateEnum;
import com.strategy.arbitrage.model.telegram.Update;
import com.strategy.arbitrage.model.telegram.UpdateResponse;
import com.strategy.arbitrage.service.TradeService;
import com.strategy.arbitrage.service.VolumePriceService;
import com.strategy.arbitrage.util.TelegramNotifier;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import java.io.File;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
public class TelegramMessageMonitor {

    @Value("${telegram.botToken:7960913304:AAFiw3cDQBQdxgrNAYqaF80TCXoWEPwJV7Y}")
    private String botToken;
    @Value("${telegram.chatId:-4945032554}")
    private String chatId;

    private String baseUrl;
    private final ObjectMapper objectMapper = new ObjectMapper();
    /**
     * 必须设置超时：Mac 合盖断网后，旧连接在本机已经死了，但系统不知道。
     * 没有超时，轮询会一直卡在这条死连接上，fixedDelay 的任务也就不会再跑。
     * 连接最多用 30 秒，空闲 10 秒就清理，避免复用死连接。
     */
    private final CloseableHttpClient httpClient = HttpClients.custom()
            .setDefaultRequestConfig(RequestConfig.custom()
                    .setConnectTimeout(5000)
                    .setConnectionRequestTimeout(5000)
                    .setSocketTimeout(15000)
                    .build())
            .setConnectionTimeToLive(30, TimeUnit.SECONDS)
            .evictExpiredConnections()
            .evictIdleConnections(10, TimeUnit.SECONDS)
            .build();
    private long lastUpdateId = 0;

    @Resource
    private TradeService tradeService;
    @Resource
    private TelegramNotifier telegramNotifier;
    @Resource
    private VolumePriceService volumePriceService;

    private final ExecutorService analyzeExecutor = Executors.newSingleThreadExecutor();

    /** 资金费率图片，由 TriExchangeFundingMonitor 每轮覆盖生成 */
    private static final Path FUNDING_IMAGE = Paths.get("data", "funding", "latest.png");

    @PostConstruct
    public void init() {
        baseUrl = "https://api.telegram.org/bot" + botToken;
    }

    @Scheduled(fixedDelay = 2000) // 每 2 秒轮询一次
    public void poll() {
        fetchUpdates();
    }

    public void fetchUpdates() {
        String url = baseUrl + "/getUpdates?offset=" + (lastUpdateId + 1) + "&timeout=0";

        try {
            HttpGet request = new HttpGet(url);
            try (CloseableHttpResponse response = httpClient.execute(request)) {
                if (response.getStatusLine().getStatusCode() == 200) {
                    UpdateResponse updateResponse = objectMapper.readValue(
                            response.getEntity().getContent(), UpdateResponse.class);

                    if (updateResponse.isOk()) {
                        for (Update update : updateResponse.getResult()) {
                            processUpdate(update);
                            lastUpdateId = Math.max(lastUpdateId, update.getUpdate_id());
                        }
                    }
                }
            }
        } catch (IOException e) {
            log.error("Failed to fetch Telegram updates", e);
        }
    }

    private void processUpdate(Update update) {
        if (update.getMessage() != null && update.getMessage().getText() != null) {
            String text = update.getMessage().getText();
            Long chatId = update.getMessage().getFrom().getId();
            // 群聊里回复到群，私聊时 chat.id 等于用户 id
            Long replyChatId = update.getMessage().getChat() != null ? update.getMessage().getChat().getId() : chatId;

            log.info("收到消息: {} from {} ", text, chatId);
            String[] commands = text.split(" ");

            try {
                // 这里可以调用你原来的命令处理逻辑
                if (text.contains("费率")) {
                    sendFundingImage(replyChatId);
                } else if (text.trim().startsWith("做单")) {
                    String symbol = text.trim().substring(2).trim();
                    // 行情查询较慢，放到单独线程，不堵住消息轮询
                    analyzeExecutor.submit(() -> {
                        try {
                            sendMessage(replyChatId, symbol.isEmpty()
                                    ? volumePriceService.scanAll() : volumePriceService.scanOne(symbol));
                        } catch (Exception e) {
                            log.error("做单分析失败", e);
                            sendMessage(replyChatId, "做单分析失败：" + e.getMessage());
                        }
                    });
                } else if (text.startsWith("/open") || text.startsWith("open")) {
                    // /open okx bn COAIUSDT 2000 5
                    tradeService.trade(TelegramOperateEnum.OPEN, commands[1], commands[2], commands[3], commands[4], commands[5]);
                } else if (text.startsWith("/close")) {
                    // /close okx bn COAIUSDT 2000 5
                    tradeService.trade(TelegramOperateEnum.CLOSE, commands[1], commands[2], commands[3], commands[4], null);
                } else if (text.startsWith("/testTrade")) {
                    // /testTrade open long bg COAIUSDT 10 5
                    tradeService.order(TelegramOperateEnum.getByAbbr(commands[1]), commands[2], commands[3], commands[4], commands[5], commands[6]);
                } else {
                    sendMessage(chatId, "支持命令：/open /close 参数 {exchange1} {exchange2} {symbol} {margin} {lever}");
                    sendMessage(chatId, "ex：支持命令：/open okx bn COAIUSDT 2000 5");
                }
            } catch (Exception e) {
                sendMessage(chatId, "text 操作失败" + e.getMessage());
            }
        }
    }

    private void sendFundingImage(Long chatId) {
        File image = FUNDING_IMAGE.toFile();
        if (!image.exists()) {
            sendMessage(chatId, "还没有生成资金费率图片");
            return;
        }
        if (!telegramNotifier.sendPhoto(String.valueOf(chatId), image, "资金费率")) {
            sendMessage(chatId, "资金费率图片发送失败");
        }
    }

    private void sendMessage(Long chatId, String text) {
        try {
            String encodedText = URLEncoder.encode(text, StandardCharsets.UTF_8);
            String url = baseUrl + "/sendMessage?chat_id=" + chatId + "&text=" + encodedText;

            HttpGet request = new HttpGet(url);
            try (CloseableHttpResponse response = httpClient.execute(request)) {
                if (response.getStatusLine().getStatusCode() != 200) {
                    log.error("发送失败: {}", response.getStatusLine());
                }
            }
        } catch (IOException e) {
            log.error("Failed to send Telegram message to chatId={}", chatId, e);
        }
    }
}