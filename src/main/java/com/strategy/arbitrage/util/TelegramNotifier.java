package com.strategy.arbitrage.util;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.strategy.arbitrage.HttpUtil;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.Response;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
public class TelegramNotifier {

    @Value("${telegram.botToken:7960913304:AAFiw3cDQBQdxgrNAYqaF80TCXoWEPwJV7Y}")
    private String botToken;
    @Value("${telegram.chatId:-4945032554}")
    private String chatId;

    /** 和行情接口共用连接池和探活设置；发图要上传文件，读写超时放宽到 30 秒 */
    private final OkHttpClient client = HttpUtil.client.newBuilder()
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build();
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * 请求失败（比如合盖断网后撞上死连接）时，清空连接池，用新连接重试一次。
     */
    private Response execute(Request request) throws IOException {
        try {
            return client.newCall(request).execute();
        } catch (IOException e) {
            log.warn("Telegram 请求失败，清空连接池后重试一次: {}", e.toString());
            client.connectionPool().evictAll();
            return client.newCall(request).execute();
        }
    }


    public void send(String message) {
        try {
            String url = "https://api.telegram.org/bot" + botToken + "/sendMessage";

            Map<String, Object> json = Map.of(
                    "chat_id", chatId,
                    "text", message,
                    "parse_mode", "HTML"
            );

            RequestBody body = RequestBody.create(
                    mapper.writeValueAsString(json),
                    MediaType.get("application/json")
            );

            Request request = new Request.Builder()
                    .url(url)
                    .post(body)
                    .build();

            execute(request).close();
        } catch (Exception e) {
            log.error("Failed to send Telegram message", e);
        }
    }

    /**
     * 发送图片到指定会话。
     *
     * @return 是否发送成功
     */
    public boolean sendPhoto(String targetChatId, File photo, String caption) {
        try {
            String url = "https://api.telegram.org/bot" + botToken + "/sendPhoto";

            RequestBody body = new MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("chat_id", targetChatId)
                    .addFormDataPart("caption", caption)
                    .addFormDataPart("photo", photo.getName(),
                            RequestBody.create(photo, MediaType.get("image/png")))
                    .build();

            Request request = new Request.Builder().url(url).post(body).build();
            try (Response response = execute(request)) {
                if (!response.isSuccessful()) {
                    log.error("Failed to send Telegram photo: {} {}", response.code(), response.body() == null ? "" : response.body().string());
                    return false;
                }
                return true;
            }
        } catch (Exception e) {
            log.error("Failed to send Telegram photo", e);
            return false;
        }
    }
}
