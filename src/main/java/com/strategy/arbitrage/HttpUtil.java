package com.strategy.arbitrage;

import okhttp3.*;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

public class HttpUtil {

    private static final ConnectionPool POOL = new ConnectionPool(5, 60, TimeUnit.SECONDS);

    /**
     * Mac 合盖断网后，连接池里的旧连接在本机已经死了，但系统不知道，第一次请求会卡到超时。
     * 1. pingInterval：HTTP/2 连接每 15 秒探活一次，死连接会很快被发现并关掉。
     * 2. GET 请求失败时，清空连接池，用新连接重试一次。只重试 GET，下单这类 POST 不重试，避免重复下单。
     */
    public static final OkHttpClient client = new OkHttpClient.Builder()
            .connectionPool(POOL)
            .pingInterval(15, TimeUnit.SECONDS)
            .addInterceptor(chain -> {
                Request req = chain.request();
                try {
                    return chain.proceed(req);
                } catch (IOException e) {
                    if (!"GET".equals(req.method()) || chain.call().isCanceled()) {
                        throw e;
                    }
                    POOL.evictAll();
                    return chain.proceed(req);
                }
            })
            .build();

    public static Response send(String method, String url, RequestBody body, Headers headers) throws Exception {
        body = body == null ? RequestBody.create("", MediaType.parse("application/json")) : body;
        Request request = new Request.Builder()
                .url(url)
                .headers(headers)
                .method(method, body)
                .build();
        return client.newCall(request).execute();
    }
}
