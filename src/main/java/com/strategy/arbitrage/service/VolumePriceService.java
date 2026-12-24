package com.strategy.arbitrage.service;

import com.strategy.arbitrage.HttpUtil;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Request;
import okhttp3.Response;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 量价形态判断（币安 U 本位永续合约，公开行情接口）。
 * 短线：1 小时线定方向 + 15 分钟线找入场；中线：1 天线定方向 + 4 小时线找入场。
 * 只看最近一根已收盘的入场K线。
 */
@Slf4j
@Service
public class VolumePriceService {

    @Value("${binance.base-url:https://fapi.binance.com}")
    private String baseUrl;

    /** 成交量排名取前几名 */
    private static final int TOP_N = 50;

    private volatile Set<String> coinSymbols = new HashSet<>();
    private volatile long coinSymbolsTime = 0;

    public enum Mode {
        SHORT("短线", "1h", "15m"),
        MID("中线", "1d", "4h");

        final String label, bigTf, smallTf;

        Mode(String label, String bigTf, String smallTf) {
            this.label = label;
            this.bigTf = bigTf;
            this.smallTf = smallTf;
        }
    }

    private record Bar(double high, double low, double close, double vol, long closeTime) {}

    /**
     * dir: 1 做多，-1 做空，0 没有信号。
     * price：现价；signalPrice：出信号那根K线的收盘价；atr：近14根平均波幅。
     */
    public record Result(Mode mode, String symbol, int trend, double volRatio, double price, double signalPrice,
                         double atr, int dir, String pattern, String reason) {
        public boolean hasSignal() {
            return dir != 0;
        }

        public String dirText() {
            return dir == 1 ? "做多" : dir == -1 ? "做空" : "不做";
        }

        public String trendText() {
            return trend == 1 ? "多头" : trend == -1 ? "空头" : "震荡";
        }
    }

    // ========== 对外方法 ==========

    /** 一个有信号的标的 */
    public record Signal(String symbol, Result result) {}

    /** 成交量前 20 的虚拟货币合约里，现在有信号的（短线、中线各算一条）。查排名失败会抛异常。 */
    public List<Signal> scanSignals() throws Exception {
        List<String> symbols = topSymbols(TOP_N);
        List<Signal> list = new ArrayList<>();
        for (String symbol : symbols) {
            for (Mode mode : Mode.values()) {
                try {
                    Result r = analyze(symbol, mode);
                    if (r.hasSignal()) {
                        list.add(new Signal(symbol, r));
                    }
                } catch (Exception e) {
                    log.warn("分析 {} {} 失败: {}", symbol, mode, e.getMessage());
                }
            }
        }
        return list;
    }

    /** 把信号列表写成一条消息。 */
    public String formatSignals(List<Signal> signals) {
        if (signals.isEmpty()) {
            return "现在没有适合做单的代币（成交量前" + TOP_N + "，已看短线和中线）。";
        }
        StringBuilder sb = new StringBuilder();
        for (Signal sg : signals) {
            Result r = sg.result();
            sb.append(String.format(Locale.ROOT, "%s %s %s（%s，量比%.1f）现价%s%n",
                    sg.symbol(), r.mode().label, r.dirText(), r.pattern(), r.volRatio(), fmt(r.price())));
        }
        return "适合做单的代币（成交量前" + TOP_N + "）：\n" + sb + "输入 做单BTC 可看单个代币的原因。";
    }

    /** 做单：成交量前 20 的虚拟货币合约里，哪些现在有信号。 */
    public String scanAll() {
        try {
            return formatSignals(scanSignals());
        } catch (Exception e) {
            log.error("查询成交量排名失败", e);
            return "查询成交量排名失败：" + e.getMessage();
        }
    }

    /** 做单BTC：单个代币现在适不适合做单。 */
    public String scanOne(String input) {
        String symbol = input.trim().toUpperCase(Locale.ROOT);
        if (symbol.isEmpty()) {
            return scanAll();
        }
        if (!symbol.endsWith("USDT")) {
            symbol = symbol + "USDT";
        }
        StringBuilder sb = new StringBuilder(symbol).append("\n");
        boolean any = false;
        for (Mode mode : Mode.values()) {
            try {
                Result r = analyze(symbol, mode);
                sb.append("\n【").append(mode.label).append("】（")
                        .append(mode.smallTf).append("入场，").append(mode.bigTf).append("定向）\n")
                        .append("大势：").append(r.trendText()).append("，量比：")
                        .append(String.format(Locale.ROOT, "%.1f", r.volRatio)).append("\n");
                if (r.hasSignal()) {
                    any = true;
                    sb.append("适合做单：").append(r.dirText()).append("，形态：").append(r.pattern).append("\n")
                            .append("原因：").append(r.reason).append("\n")
                            .append("信号价：").append(fmt(r.signalPrice())).append("（出信号那根线的收盘价）\n")
                            .append(String.format(Locale.ROOT, "现价：%s，比信号价%s%.2f%%%n", fmt(r.price()),
                                    r.price() >= r.signalPrice() ? "高" : "低",
                                    Math.abs(r.price() - r.signalPrice()) / r.signalPrice() * 100));
                } else {
                    sb.append("现在不适合做单。").append(r.reason).append("\n");
                }
            } catch (Exception e) {
                log.warn("分析 {} {} 失败: {}", symbol, mode, e.getMessage());
                return "查不到 " + symbol + " 的行情，请确认是币安 USDT 永续合约。";
            }
        }
        if (any) {
            sb.append("\n提示：信号只是参考，下单前请自己定好止损。");
        }
        return sb.toString();
    }

    // ========== 分析 ==========

    /** 只做顺势单：信号方向必须和大周期趋势一致，大势震荡不做。 */
    public Result analyze(String symbol, Mode mode) throws Exception {
        Result r = rawAnalyze(symbol, mode);
        if (!r.hasSignal()) {
            return r;
        }
        if (r.dir() != r.trend()) {
            String why = r.trend() == 0
                    ? mode.bigTf + "线大势震荡，不做。"
                    : mode.bigTf + "线大势是" + r.trendText() + "，与" + r.dirText() + "方向相反，不逆势做单。";
            return noSignal(r, "出现" + r.pattern() + "，但" + why);
        }
        // 用现价做开单价；现价离信号价太远（超过半个 ATR）就不做
        double now = currentPrice(symbol);
        double moved = r.dir() * (now - r.signalPrice());
        if (moved > 0.5 * r.atr()) {
            return noSignal(r, String.format(Locale.ROOT, "出现%s，但现价%s已朝%s方向走了%.2f%%，再进场盈亏比变差，不追。",
                    r.pattern(), fmt(now), r.dirText(), moved / r.signalPrice() * 100));
        }
        if (moved < -0.5 * r.atr()) {
            return noSignal(r, String.format(Locale.ROOT, "出现%s，但现价%s已反向走了%.2f%%，信号可能失效，不做。",
                    r.pattern(), fmt(now), -moved / r.signalPrice() * 100));
        }
        return new Result(mode, symbol, r.trend(), r.volRatio(), now, r.signalPrice(), r.atr(), r.dir(),
                r.pattern(), r.reason());
    }

    private Result noSignal(Result r, String reason) {
        return new Result(r.mode(), r.symbol(), r.trend(), r.volRatio(), r.price(), r.signalPrice(), r.atr(),
                0, "-", reason);
    }

    /** 币安合约最新价。 */
    public double price(String symbol) throws Exception {
        return currentPrice(symbol);
    }

    /**
     * 横盘程度：最近 20 根已收盘 4 小时线的最高最低价差 ÷ 14 根平均波幅（ATR）。
     * 数越小越像横盘。回测里小于 5 的信号，24 小时后平均亏损明显更多。
     */
    public double rangeToAtr4h(String symbol) throws Exception {
        List<Bar> bars = klines(symbol, "4h", 40);
        int i = bars.size() - 1;
        if (i < 20) {
            throw new IllegalStateException("4小时K线数量不够");
        }
        double hi = Double.NEGATIVE_INFINITY, lo = Double.POSITIVE_INFINITY;
        for (int k = i - 19; k <= i; k++) {
            hi = Math.max(hi, bars.get(k).high());
            lo = Math.min(lo, bars.get(k).low());
        }
        double trSum = 0;
        for (int k = i - 13; k <= i; k++) {
            Bar x = bars.get(k);
            double pc = bars.get(k - 1).close();
            trSum += Math.max(x.high() - x.low(), Math.max(Math.abs(x.high() - pc), Math.abs(x.low() - pc)));
        }
        double atr = trSum / 14;
        return atr <= 0 ? Double.POSITIVE_INFINITY : (hi - lo) / atr;
    }

    /** 最近 minutes 分钟的涨跌幅（%），用 1 分钟线的收盘价算。 */
    public double changePct(String symbol, int minutes) throws Exception {
        List<Bar> bars = klines(symbol, "1m", minutes + 10);
        int i = bars.size() - 1;
        if (i < minutes) {
            throw new IllegalStateException("1分钟K线数量不够");
        }
        return (bars.get(i).close() / bars.get(i - minutes).close() - 1) * 100;
    }

    private double currentPrice(String symbol) throws Exception {
        return new JSONObject(httpGet("/fapi/v1/ticker/price?symbol=" + symbol)).getDouble("price");
    }

    private Result rawAnalyze(String symbol, Mode mode) throws Exception {
        List<Bar> bars = klines(symbol, mode.smallTf, 200);
        List<Bar> big = klines(symbol, mode.bigTf, 120);
        if (bars.size() < 61 || big.size() < 51) {
            throw new IllegalStateException("K线数量不够");
        }
        double[] e20 = ema(bars, 20);
        double[] b20 = ema(big, 20);
        double[] b50 = ema(big, 50);
        int j = big.size() - 1;
        double bc = big.get(j).close();
        int trend = bc > b20[j] && b20[j] > b50[j] ? 1 : bc < b20[j] && b20[j] < b50[j] ? -1 : 0;

        int i = bars.size() - 1;
        Bar b = bars.get(i);
        double hi = Double.NEGATIVE_INFINITY, lo = Double.POSITIVE_INFINITY, vsum = 0, v5 = 0;
        for (int k = i - 20; k < i; k++) {
            hi = Math.max(hi, bars.get(k).high());
            lo = Math.min(lo, bars.get(k).low());
            vsum += bars.get(k).vol();
            if (k >= i - 5) {
                v5 += bars.get(k).vol();
            }
        }
        // 近14根平均波幅 ATR
        double trSum = 0;
        for (int k = i - 13; k <= i; k++) {
            Bar x = bars.get(k);
            double pc = bars.get(k - 1).close();
            trSum += Math.max(x.high() - x.low(), Math.max(Math.abs(x.high() - pc), Math.abs(x.low() - pc)));
        }
        double atr = trSum / 14;
        double vr = b.vol() / (vsum / 20);
        boolean near = Math.abs(b.close() - e20[i]) / e20[i] < 0.005;
        boolean shrink = b.vol() < v5 / 5;
        String tf = mode.smallTf;
        String vrText = String.format(Locale.ROOT, "%.1f", vr);

        if (b.close() > hi && vr >= 1.5) {
            return new Result(mode, symbol, trend, vr, b.close(), b.close(), atr, 1, "放量突破",
                    tf + "线收盘价" + fmt(b.close()) + "突破前20根最高价" + fmt(hi) + "，成交量是平均的" + vrText
                            + "倍，买盘放量，价格站上压力位。");
        }
        if (b.close() < lo && vr >= 1.5) {
            return new Result(mode, symbol, trend, vr, b.close(), b.close(), atr, -1, "放量跌破",
                    tf + "线收盘价" + fmt(b.close()) + "跌破前20根最低价" + fmt(lo) + "，成交量是平均的" + vrText
                            + "倍，卖盘放量，价格跌穿支撑位。");
        }
        if (b.high() > hi && b.close() < hi && vr >= 1.5) {
            return new Result(mode, symbol, trend, vr, b.close(), b.close(), atr, -1, "假突破",
                    "价格冲到" + fmt(b.high()) + "超过前高" + fmt(hi) + "，但收盘" + fmt(b.close())
                            + "又回到前高下，成交量是平均的" + vrText + "倍，追多的人被套，容易回落。");
        }
        if (b.low() < lo && b.close() > lo && vr >= 1.5) {
            return new Result(mode, symbol, trend, vr, b.close(), b.close(), atr, 1, "假跌破",
                    "价格跌到" + fmt(b.low()) + "低于前低" + fmt(lo) + "，但收盘" + fmt(b.close())
                            + "又回到前低上，成交量是平均的" + vrText + "倍，杀跌的人被套，容易反弹。");
        }
        if (trend == 1 && near && shrink) {
            return new Result(mode, symbol, trend, vr, b.close(), b.close(), atr, 1, "缩量回踩",
                    mode.bigTf + "线是多头，价格回落到" + tf + "线20均线" + fmt(e20[i]) + "附近，成交量比前5根小，卖压不大，可顺势做多。");
        }
        if (trend == -1 && near && shrink) {
            return new Result(mode, symbol, trend, vr, b.close(), b.close(), atr, -1, "缩量反弹",
                    mode.bigTf + "线是空头，价格反弹到" + tf + "线20均线" + fmt(e20[i]) + "附近，成交量比前5根小，买盘无力，可顺势做空。");
        }
        return new Result(mode, symbol, trend, vr, b.close(), b.close(), atr, 0, "-", "没有出现放量突破、假突破或缩量回踩等形态。");
    }

    // ========== 行情 ==========

    private List<String> topSymbols(int top) throws Exception {
        Set<String> coins = coinSymbols();
        JSONArray arr = new JSONArray(httpGet("/fapi/v1/ticker/24hr"));
        List<JSONObject> list = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject t = arr.getJSONObject(i);
            if (coins.contains(t.getString("symbol"))) {
                list.add(t);
            }
        }
        list.sort(Comparator.comparingDouble((JSONObject t) -> t.getDouble("quoteVolume")).reversed());
        List<String> res = new ArrayList<>();
        for (int i = 0; i < Math.min(top, list.size()); i++) {
            res.add(list.get(i).getString("symbol"));
        }
        return res;
    }

    /** 只留虚拟货币永续合约（去掉股票、黄金等），缓存 1 小时。 */
    private Set<String> coinSymbols() throws Exception {
        if (System.currentTimeMillis() - coinSymbolsTime < 3_600_000L && !coinSymbols.isEmpty()) {
            return coinSymbols;
        }
        Set<String> set = new HashSet<>();
        JSONArray arr = new JSONObject(httpGet("/fapi/v1/exchangeInfo")).getJSONArray("symbols");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject s = arr.getJSONObject(i);
            if ("TRADING".equals(s.optString("status")) && "PERPETUAL".equals(s.optString("contractType"))
                    && "USDT".equals(s.optString("quoteAsset")) && "COIN".equals(s.optString("underlyingType"))) {
                set.add(s.getString("symbol"));
            }
        }
        coinSymbols = set;
        coinSymbolsTime = System.currentTimeMillis();
        return set;
    }

    /** 取最近 limit 根已收盘K线。 */
    private List<Bar> klines(String symbol, String tf, int limit) throws Exception {
        JSONArray rows = new JSONArray(httpGet("/fapi/v1/klines?symbol=" + symbol + "&interval=" + tf + "&limit=" + limit));
        List<Bar> list = new ArrayList<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONArray r = rows.getJSONArray(i);
            list.add(new Bar(r.getDouble(2), r.getDouble(3), r.getDouble(4), r.getDouble(5), r.getLong(6)));
        }
        if (!list.isEmpty() && list.get(list.size() - 1).closeTime() > System.currentTimeMillis()) {
            list.remove(list.size() - 1); // 去掉未收盘的一根
        }
        return list;
    }

    private String httpGet(String path) throws Exception {
        Request request = new Request.Builder().url(baseUrl + path).get().build();
        try (Response response = HttpUtil.client.newCall(request).execute()) {
            String body = response.body() == null ? "" : response.body().string();
            if (!response.isSuccessful()) {
                throw new IllegalStateException("HTTP " + response.code() + " " + path);
            }
            return body;
        }
    }

    private static double[] ema(List<Bar> bars, int n) {
        double k = 2.0 / (n + 1);
        double[] res = new double[bars.size()];
        double e = bars.get(0).close();
        for (int i = 0; i < res.length; i++) {
            e = bars.get(i).close() * k + e * (1 - k);
            res[i] = e;
        }
        return res;
    }

    private static String fmt(double v) {
        return new BigDecimal(v).round(new MathContext(6)).stripTrailingZeros().toPlainString();
    }
}
