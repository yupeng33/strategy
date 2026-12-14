package com.strategy.arbitrage.job;

import com.strategy.arbitrage.model.FundingRate;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 把资金费率 Top10 和利差 Top10 画成一张 PNG。
 */
final class FundingImageRenderer {

    private static final int WIDTH = 1300;
    private static final int MARGIN = 20;
    private static final int PANEL_W = (WIDTH - 2 * MARGIN - 30) / 3;
    private static final int ROW_H = 34;

    private static final Color BG = Color.WHITE;
    private static final Color TEXT = new Color(0x22, 0x26, 0x2e);
    private static final Color MUTED = new Color(0x6b, 0x72, 0x80);
    private static final Color HEADER_BG = new Color(0xf1, 0xf3, 0xf6);
    private static final Color LINE = new Color(0xe5, 0xe7, 0xeb);
    private static final Color UP = new Color(0x0e, 0x9f, 0x6e);
    private static final Color DOWN = new Color(0xe0, 0x2f, 0x44);

    private FundingImageRenderer() {
    }

    static void render(String time, Map<String, List<FundingRate>> top, List<TriExchangeFundingMonitor.RateDiff> diffs, Path out)
            throws IOException {
        System.setProperty("java.awt.headless", "true");

        int topRows = top.values().stream().mapToInt(List::size).max().orElse(0);
        int diffRows = diffs.size();
        int height = MARGIN + 50
                + (top.isEmpty() ? 0 : 50 + ROW_H * (topRows + 1) + 30)
                + (diffs.isEmpty() ? 0 : 50 + ROW_H * (diffRows + 1))
                + MARGIN;

        BufferedImage img = new BufferedImage(WIDTH, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(BG);
            g.fillRect(0, 0, WIDTH, height);

            Font title = new Font("SansSerif", Font.BOLD, 26);
            Font head = new Font("SansSerif", Font.BOLD, 20);
            Font body = new Font("SansSerif", Font.PLAIN, 20);

            int y = MARGIN;
            g.setFont(title);
            g.setColor(TEXT);
            g.drawString("资金费率  " + time, MARGIN, y + 28);
            y += 50;

            if (!top.isEmpty()) {
                g.setFont(head);
                g.setColor(TEXT);
                g.drawString("各交易所 |费率| Top10", MARGIN, y + 24);
                y += 50;
                int x = MARGIN;
                for (Map.Entry<String, List<FundingRate>> e : top.entrySet()) {
                    drawTopPanel(g, head, body, x, y, e.getKey(), e.getValue());
                    x += PANEL_W + 15;
                }
                y += ROW_H * (topRows + 1) + 30;
            }

            if (!diffs.isEmpty()) {
                g.setFont(head);
                g.setColor(TEXT);
                g.drawString("利差 Top10", MARGIN, y + 24);
                y += 50;
                drawDiffTable(g, head, body, y, diffs);
            }
        } finally {
            g.dispose();
        }

        try (OutputStream os = Files.newOutputStream(out)) {
            ImageIO.write(img, "png", os);
        }
    }

    private static void drawTopPanel(Graphics2D g, Font head, Font body, int x, int y, String exchange, List<FundingRate> rows) {
        int w = PANEL_W;
        g.setColor(HEADER_BG);
        g.fillRect(x, y, w, ROW_H);
        g.setFont(head);
        g.setColor(TEXT);
        g.drawString(exchange, x + 10, y + 24);
        drawRight(g, "费率", x + w - 80, y + 24);
        drawRight(g, "间隔", x + w - 10, y + 24);

        g.setFont(body);
        int ry = y + ROW_H;
        for (FundingRate r : rows) {
            g.setColor(LINE);
            g.drawLine(x, ry + ROW_H, x + w, ry + ROW_H);
            g.setColor(TEXT);
            g.drawString(r.getSymbol(), x + 10, ry + 24);
            g.setColor(r.getRate() >= 0 ? UP : DOWN);
            drawRight(g, String.format("% .4f%%", r.getRate() * 100), x + w - 80, ry + 24);
            g.setColor(MUTED);
            drawRight(g, r.getInterval() + "h", x + w - 10, ry + 24);
            ry += ROW_H;
        }
    }

    private static void drawDiffTable(Graphics2D g, Font head, Font body, int y, List<TriExchangeFundingMonitor.RateDiff> diffs) {
        int w = WIDTH - 2 * MARGIN;
        int x0 = MARGIN;
        g.setColor(HEADER_BG);
        g.fillRect(x0, y, w, ROW_H);
        g.setFont(head);
        g.setColor(TEXT);
        g.drawString("代币", x0 + 10, y + 24);
        g.drawString("交易所A", x0 + 200, y + 24);
        g.drawString("交易所B", x0 + 310, y + 24);
        drawRight(g, "A价格", x0 + 540, y + 24);
        drawRight(g, "B价格", x0 + 670, y + 24);
        drawRight(g, "价差", x0 + 770, y + 24);
        drawRight(g, "A费率", x0 + 890, y + 24);
        drawRight(g, "B费率", x0 + 1010, y + 24);
        drawRight(g, "利差", x0 + 1110, y + 24);
        g.drawString("间隔 A/B", x0 + 1135, y + 24);

        g.setFont(body);
        int ry = y + ROW_H;
        for (TriExchangeFundingMonitor.RateDiff d : diffs) {
            g.setColor(LINE);
            g.drawLine(x0, ry + ROW_H, x0 + w, ry + ROW_H);
            g.setColor(TEXT);
            g.drawString(d.symbol, x0 + 10, ry + 24);
            g.drawString(d.exchangeA, x0 + 200, ry + 24);
            g.drawString(d.exchangeB, x0 + 310, ry + 24);
            drawRight(g, formatPrice(d.priceA), x0 + 540, ry + 24);
            drawRight(g, formatPrice(d.priceB), x0 + 670, ry + 24);
            drawRight(g, String.format("%.3f%%", Math.abs(d.priceA - d.priceB) / d.priceA * 100), x0 + 770, ry + 24);
            g.setColor(d.fundingRateA >= 0 ? UP : DOWN);
            drawRight(g, String.format("% .4f%%", d.fundingRateA * 100), x0 + 890, ry + 24);
            g.setColor(d.fundingRateB >= 0 ? UP : DOWN);
            drawRight(g, String.format("% .4f%%", d.fundingRateB * 100), x0 + 1010, ry + 24);
            g.setColor(TEXT);
            drawRight(g, String.format("%.4f%%", d.diff * 100), x0 + 1110, ry + 24);
            g.setColor(MUTED);
            g.drawString(d.intervalA + "h / " + d.intervalB + "h", x0 + 1135, ry + 24);
            ry += ROW_H;
        }
    }

    /** 价格按大小取小数位，小币价不至于显示成 0 */
    private static String formatPrice(double p) {
        if (p >= 1000) return String.format("%.2f", p);
        if (p >= 1) return String.format("%.4f", p);
        if (p >= 0.01) return String.format("%.5f", p);
        return String.format("%.7f", p);
    }

    private static void drawRight(Graphics2D g, String s, int xRight, int y) {
        g.drawString(s, xRight - g.getFontMetrics().stringWidth(s), y);
    }
}
