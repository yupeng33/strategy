package com.strategy.arbitrage.job;

import com.strategy.arbitrage.service.VolumePriceService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

/**
 * 记录"短线中线都适合做单"的信号，假设按当时价格开单，每 5 分钟查一次价格，看这个建议能不能赚钱。
 * <p>
 * 两个 CSV 文件（带 BOM，Excel 直接打开不乱码），放在 signal.dir 下：
 * signals.csv  每个信号一行：开单价、原因、跟踪状态、结束时的盈亏。
 * tracking.csv 每 5 分钟每个信号一行：当时价格和盈亏。
 * 信号记录跟着文件走，程序重启后还会接着跟踪。
 * 另外每次更新后生成 signals.xlsx：第一个页签"汇总"，每个信号一个单独的页签。
 */
@Slf4j
@Component
public class SignalTracker {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String SIGNALS_HEADER = "信号ID,信号时间,币种,方向,开单价,短线形态,中线形态,原因,状态,结束时间,结束价,结束盈亏%,结束扣费后盈亏%,最大盈利%,最大浮亏%";
    private static final String TRACKING_HEADER = "信号ID,时间,币种,方向,开单价,当前价,盈亏%,扣费后盈亏%,最大盈利%,最大浮亏%,已过分钟,结果";
    private static final String TRACKING = "跟踪中";
    private static final String ENDED = "已结束";

    @Value("${signal.dir:data/signals}")
    private String dir;
    /** 每个信号跟踪多少小时 */
    @Value("${signal.track-hours:24}")
    private int trackHours;
    /** 开平两次吃单的手续费估算（%），用来看扣费后还赚不赚 */
    @Value("${signal.round-trip-fee-pct:0.1}")
    private double feePct;

    @Resource
    private VolumePriceService volumePriceService;

    private static class Sig {
        String id, time, symbol, shortPattern, midPattern, reason, status, endTime;
        int dir;
        double entry, endPrice, endPnl, endNet, maxPnl, minPnl;
        long startMs;

        String dirText() {
            return dir == 1 ? "做多" : "做空";
        }

        double pnl(double price) {
            return dir * (price - entry) / entry * 100;
        }
    }

    private final List<Sig> rows = new ArrayList<>();

    private Path signalsFile() {
        return Path.of(dir, "signals.csv");
    }

    private Path trackingFile() {
        return Path.of(dir, "tracking.csv");
    }

    /** 启动时读回 signals.csv，没结束的信号接着跟踪。 */
    @PostConstruct
    public synchronized void load() {
        try {
            Files.createDirectories(Path.of(dir));
            if (!Files.exists(signalsFile())) {
                return;
            }
            List<String> lines = Files.readAllLines(signalsFile(), StandardCharsets.UTF_8);
            for (int i = 1; i < lines.size(); i++) {
                List<String> f = parseCsv(lines.get(i));
                if (f.size() < 15) {
                    continue;
                }
                Sig r = new Sig();
                r.id = f.get(0);
                r.time = f.get(1);
                r.symbol = f.get(2);
                r.dir = "做多".equals(f.get(3)) ? 1 : -1;
                r.entry = Double.parseDouble(f.get(4));
                r.shortPattern = f.get(5);
                r.midPattern = f.get(6);
                r.reason = f.get(7);
                r.status = f.get(8);
                r.endTime = f.get(9);
                r.endPrice = num(f.get(10));
                r.endPnl = num(f.get(11));
                r.endNet = num(f.get(12));
                r.maxPnl = num(f.get(13));
                r.minPnl = num(f.get(14));
                r.startMs = java.time.LocalDateTime.parse(r.time, TIME)
                        .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
                rows.add(r);
            }
            Map<String, List<List<String>>> saved = readTracking();
            for (Sig r : rows) {
                List<List<String>> tr = saved.get(r.id);
                if (TRACKING.equals(r.status) && tr != null && !tr.isEmpty()) {
                    List<String> last = tr.get(tr.size() - 1);
                    r.maxPnl = num(last.get(8));
                    r.minPnl = num(last.get(9));
                }
            }
            log.info("信号跟踪：读回 {} 条记录，其中跟踪中 {} 条", rows.size(),
                    rows.stream().filter(r -> TRACKING.equals(r.status)).count());
            exportXlsx();
        } catch (Exception e) {
            log.error("读取信号记录失败", e);
        }
    }

    /**
     * 记录一个新信号，按当前价假设开单。同一个币、同一个方向已经在跟踪时不重复记。
     */
    public synchronized void record(String symbol, int dir, VolumePriceService.Result shortResult,
                                    VolumePriceService.Result midResult) {
        for (Sig r : rows) {
            if (TRACKING.equals(r.status) && r.symbol.equals(symbol) && r.dir == dir) {
                return;
            }
        }
        try {
            double price = volumePriceService.price(symbol);
            LocalDateTime now = LocalDateTime.now();
            Sig r = new Sig();
            r.id = now.format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss")) + "-" + symbol;
            r.time = now.format(TIME);
            r.symbol = symbol;
            r.dir = dir;
            r.entry = price;
            r.shortPattern = shortResult.pattern();
            r.midPattern = midResult.pattern();
            r.reason = "短线：" + shortResult.reason() + " 中线：" + midResult.reason();
            r.status = TRACKING;
            r.endTime = "";
            r.startMs = System.currentTimeMillis();
            rows.add(r);
            appendLine(signalsFile(), SIGNALS_HEADER, signalLine(r));
            log.info("信号跟踪：新增 {} {} 开单价 {}", symbol, r.dirText(), price);
            exportXlsx();
        } catch (Exception e) {
            log.error("记录信号失败 {}", symbol, e);
        }
    }

    /** 每 5 分钟查一次所有跟踪中的信号的价格。 */
    @Scheduled(fixedRate = 5 * 60 * 1000, initialDelay = 60 * 1000)
    public synchronized void track() {
        boolean changed = false;
        for (Sig r : rows) {
            if (!TRACKING.equals(r.status)) {
                continue;
            }
            try {
                double price = volumePriceService.price(r.symbol);
                double pnl = r.pnl(price);
                r.maxPnl = Math.max(r.maxPnl, pnl);
                r.minPnl = Math.min(r.minPnl, pnl);
                double net = pnl - feePct;
                long minutes = (System.currentTimeMillis() - r.startMs) / 60000;
                appendLine(trackingFile(), TRACKING_HEADER, String.join(",",
                        csv(r.id), csv(LocalDateTime.now().format(TIME)), csv(r.symbol), csv(r.dirText()),
                        fmt(r.entry), fmt(price), pct(pnl), pct(net), pct(r.maxPnl), pct(r.minPnl),
                        String.valueOf(minutes), net > 0 ? "盈利" : "亏损"));
                if (minutes >= trackHours * 60L) {
                    r.status = ENDED;
                    r.endTime = LocalDateTime.now().format(TIME);
                    r.endPrice = price;
                    r.endPnl = pnl;
                    r.endNet = net;
                    changed = true;
                }
            } catch (Exception e) {
                log.warn("跟踪 {} 查价失败: {}", r.symbol, e.getMessage());
            }
        }
        if (changed) {
            rewriteSignals();
        }
        exportXlsx();
    }

    // ========== Excel ==========

    /**
     * 把 CSV 里的记录整理成 signals.xlsx：第一个页签"汇总"，之后每个信号一个页签。
     * CSV 是原始记录，xlsx 每次整个重写，先写临时文件再替换，避免读到写了一半的文件。
     */
    private synchronized void exportXlsx() {
        Path tmp = Path.of(dir, "signals.xlsx.tmp");
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Map<String, List<List<String>>> byId = readTracking();
            CellStyle head = style(wb, true, IndexedColors.GREY_25_PERCENT, null);
            CellStyle normal = style(wb, false, null, null);
            CellStyle wrap = style(wb, false, null, null);
            wrap.setWrapText(true);
            CellStyle green = style(wb, false, null, IndexedColors.GREEN);
            CellStyle red = style(wb, false, null, IndexedColors.RED);
            CellStyle bold = style(wb, true, null, null);

            // 汇总页
            Sheet sum = wb.createSheet("汇总");
            String[] sumHead = {"信号时间", "币种", "方向", "开单价", "短线形态", "中线形态", "状态", "最新价",
                    "盈亏%", "扣费后盈亏%", "最大盈利%", "最大浮亏%", "已跟踪分钟", "结果", "页签"};
            writeRow(sum, 0, head, (Object[]) sumHead);
            Set<String> used = new HashSet<>();
            int n = 1;
            for (Sig r : rows) {
                String sheetName = uniqueName(r, used);
                List<List<String>> tr = byId.getOrDefault(r.id, List.of());
                List<String> last = tr.isEmpty() ? null : tr.get(tr.size() - 1);
                double net = last == null ? 0 : num(last.get(7));
                Row row = sum.createRow(n++);
                Object[] vals = {r.time, r.symbol, r.dirText(), r.entry, r.shortPattern, r.midPattern, r.status,
                        last == null ? null : num(last.get(5)), last == null ? null : num(last.get(6)),
                        last == null ? null : net, r.maxPnl, r.minPnl,
                        last == null ? null : num(last.get(10)),
                        last == null ? "" : (net > 0 ? "盈利" : "亏损"), sheetName};
                fill(row, normal, vals);
                if (last != null) {
                    row.getCell(8).setCellStyle(num(last.get(6)) >= 0 ? green : red);
                    row.getCell(9).setCellStyle(net >= 0 ? green : red);
                    row.getCell(13).setCellStyle(net > 0 ? green : red);
                }
            }
            int[] sumWidth = {20, 14, 8, 12, 12, 12, 10, 12, 10, 14, 12, 12, 12, 8, 26};
            for (int i = 0; i < sumWidth.length; i++) {
                sum.setColumnWidth(i, sumWidth[i] * 256);
            }
            sum.createFreezePane(0, 1);

            // 每个信号一个页签
            used.clear();
            for (Sig r : rows) {
                Sheet sh = wb.createSheet(uniqueName(r, used));
                String[][] info = {{"信号ID", r.id}, {"币种", r.symbol}, {"方向", r.dirText()},
                        {"信号时间", r.time}, {"开单价", fmt(r.entry)}, {"短线形态", r.shortPattern},
                        {"中线形态", r.midPattern}, {"状态", r.status}, {"原因", r.reason}};
                for (int i = 0; i < info.length; i++) {
                    Row row = sh.createRow(i);
                    Cell k = row.createCell(0);
                    k.setCellValue(info[i][0]);
                    k.setCellStyle(bold);
                    Cell v = row.createCell(1);
                    v.setCellValue(info[i][1]);
                    v.setCellStyle("原因".equals(info[i][0]) ? wrap : normal);
                }
                if (!r.endTime.isEmpty()) {
                    Row row = sh.createRow(info.length);
                    Cell k = row.createCell(0);
                    k.setCellValue("结束");
                    k.setCellStyle(bold);
                    row.createCell(1).setCellValue(r.endTime + "，结束价 " + fmt(r.endPrice) + "，盈亏 " + pct(r.endPnl)
                            + "%，扣费后 " + pct(r.endNet) + "%");
                }
                int top = info.length + 2;
                writeRow(sh, top, head, "时间", "当前价", "盈亏%", "扣费后盈亏%", "最大盈利%", "最大浮亏%", "已过分钟", "结果");
                int line = top + 1;
                for (List<String> t : byId.getOrDefault(r.id, List.of())) {
                    Row row = sh.createRow(line++);
                    double net = num(t.get(7));
                    fill(row, normal, t.get(1), num(t.get(5)), num(t.get(6)), net, num(t.get(8)), num(t.get(9)),
                            num(t.get(10)), t.get(11));
                    row.getCell(2).setCellStyle(num(t.get(6)) >= 0 ? green : red);
                    row.getCell(3).setCellStyle(net >= 0 ? green : red);
                    row.getCell(7).setCellStyle(net > 0 ? green : red);
                }
                int[] w = {22, 14, 10, 14, 12, 12, 10, 8};
                for (int i = 0; i < w.length; i++) {
                    sh.setColumnWidth(i, w[i] * 256);
                }
                sh.setColumnWidth(1, 22 * 256);
                sh.createFreezePane(0, top + 1);
            }
            try (OutputStream os = Files.newOutputStream(tmp)) {
                wb.write(os);
            }
            Files.move(tmp, Path.of(dir, "signals.xlsx"), StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            // 文件被占用等情况下，下一轮（5 分钟后）再写
            log.warn("导出 signals.xlsx 失败: {}", e.getMessage());
        }
    }

    private Map<String, List<List<String>>> readTracking() throws IOException {
        Map<String, List<List<String>>> map = new LinkedHashMap<>();
        if (!Files.exists(trackingFile())) {
            return map;
        }
        List<String> lines = Files.readAllLines(trackingFile(), StandardCharsets.UTF_8);
        for (int i = 1; i < lines.size(); i++) {
            List<String> f = parseCsv(lines.get(i));
            if (f.size() >= 12) {
                map.computeIfAbsent(f.get(0), k -> new ArrayList<>()).add(f);
            }
        }
        return map;
    }

    /** 页签名：币种 方向 月-日 时-分，最长 31 个字符，重名加序号。 */
    private String uniqueName(Sig r, Set<String> used) {
        String t = r.time.substring(5, 16).replace(':', '-');
        String base = (r.symbol + " " + (r.dir == 1 ? "多" : "空") + " " + t);
        if (base.length() > 31) {
            base = base.substring(0, 31);
        }
        String name = base;
        for (int i = 2; !used.add(name); i++) {
            name = base.substring(0, Math.min(base.length(), 28)) + "_" + i;
        }
        return name;
    }

    private static CellStyle style(XSSFWorkbook wb, boolean bold, IndexedColors fill, IndexedColors fontColor) {
        CellStyle s = wb.createCellStyle();
        Font f = wb.createFont();
        f.setBold(bold);
        if (fontColor != null) {
            f.setColor(fontColor.getIndex());
        }
        s.setFont(f);
        if (fill != null) {
            s.setFillForegroundColor(fill.getIndex());
            s.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        }
        s.setBorderBottom(BorderStyle.NONE);
        return s;
    }

    private static void writeRow(Sheet sh, int rowNum, CellStyle st, Object... vals) {
        fill(sh.createRow(rowNum), st, vals);
    }

    private static void fill(Row row, CellStyle st, Object... vals) {
        for (int i = 0; i < vals.length; i++) {
            Cell c = row.createCell(i);
            Object v = vals[i];
            if (v instanceof Number) {
                c.setCellValue(((Number) v).doubleValue());
            } else if (v != null) {
                c.setCellValue(v.toString());
            }
            c.setCellStyle(st);
        }
    }

    // ========== CSV ==========

    private String signalLine(Sig r) {
        return String.join(",", csv(r.id), csv(r.time), csv(r.symbol), csv(r.dirText()), fmt(r.entry),
                csv(r.shortPattern), csv(r.midPattern), csv(r.reason), csv(r.status), csv(r.endTime),
                r.endTime.isEmpty() ? "" : fmt(r.endPrice), r.endTime.isEmpty() ? "" : pct(r.endPnl),
                r.endTime.isEmpty() ? "" : pct(r.endNet), pct(r.maxPnl), pct(r.minPnl));
    }

    private void rewriteSignals() {
        try {
            List<String> lines = new ArrayList<>();
            lines.add("\uFEFF" + SIGNALS_HEADER);
            for (Sig r : rows) {
                lines.add(signalLine(r));
            }
            Files.write(signalsFile(), lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.error("写 signals.csv 失败", e);
        }
    }

    private void appendLine(Path file, String header, String line) throws IOException {
        Files.createDirectories(file.getParent());
        boolean isNew = !Files.exists(file);
        String text = (isNew ? "\uFEFF" + header + "\n" : "") + line + "\n";
        Files.writeString(file, text, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static String csv(String s) {
        String v = s == null ? "" : s.replace("\r", " ").replace("\n", " ");
        return "\"" + v.replace("\"", "\"\"") + "\"";
    }

    private static String fmt(double v) {
        return new java.math.BigDecimal(v).round(new java.math.MathContext(8)).stripTrailingZeros().toPlainString();
    }

    private static String pct(double v) {
        return String.format(Locale.ROOT, "%.3f", v);
    }

    private static double num(String s) {
        return s == null || s.isEmpty() ? 0 : Double.parseDouble(s);
    }

    static List<String> parseCsv(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        sb.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    sb.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                out.add(sb.toString());
                sb.setLength(0);
            } else {
                sb.append(c);
            }
        }
        out.add(sb.toString());
        if (!out.isEmpty() && out.get(0).startsWith("\uFEFF")) {
            out.set(0, out.get(0).substring(1));
        }
        return out;
    }
}
