package com.hrragassistant.backend.companies.mine;

import java.text.Normalizer;
import java.time.LocalDate;
import java.time.Month;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.hrragassistant.backend.companies.xbrl.Metric;
import com.hrragassistant.backend.companies.xbrl.YearFigures;
import com.hrragassistant.backend.reports.analysis.BalanceSheetExtraction;
import com.hrragassistant.backend.reports.analysis.BalanceSheetExtraction.FigurePair;

/**
 * Turns the figures the AI read from one uploaded report into dated years
 * for the multi-year analysis: the report's own year and the prior year it
 * shows for comparison. Units are converted to whole currency units (crore,
 * lakh, millions, ...) so years from different reports can be compared.
 */
public final class ReportYears {

    private ReportYears() {
    }

    /** Extraction key -> metric, and whether the value is stored as a positive cost. */
    private record Mapping(String key, Metric metric, boolean absolute) {
    }

    private static final List<Mapping> MAPPINGS = List.of(
            new Mapping("revenue", Metric.REVENUE, false),
            new Mapping("operatingIncome", Metric.OPERATING_INCOME, false),
            new Mapping("netIncome", Metric.NET_INCOME, false),
            new Mapping("interestExpense", Metric.FINANCE_COSTS, true),
            new Mapping("totalAssets", Metric.TOTAL_ASSETS, false),
            new Mapping("currentAssets", Metric.CURRENT_ASSETS, false),
            new Mapping("cashAndEquivalents", Metric.CASH, false),
            new Mapping("inventory", Metric.INVENTORIES, false),
            new Mapping("receivables", Metric.RECEIVABLES, false),
            new Mapping("totalLiabilities", Metric.TOTAL_LIABILITIES, false),
            new Mapping("currentLiabilities", Metric.CURRENT_LIABILITIES, false),
            // Reports give total borrowings; used where the filings use long-term borrowings.
            new Mapping("totalDebt", Metric.NONCURRENT_BORROWINGS, false),
            new Mapping("shareholdersEquity", Metric.EQUITY, false),
            new Mapping("operatingCashFlow", Metric.OPERATING_CASH_FLOW, false),
            new Mapping("capitalExpenditure", Metric.CAPEX, true));

    // ------------------------------------------------------------ company key

    private static final Set<String> NOISE = Set.of("nv", "se", "sa", "ag", "plc", "spa", "ab", "asa", "oyj", "as", "bv",
            "gmbh", "kgaa", "co", "kg", "ltd", "limited", "inc", "incorporated", "corp", "corporation", "llc", "pvt",
            "private", "public", "company", "holding", "holdings", "group", "groep", "the", "koninklijke", "royal", "and");

    /**
     * A stable key for grouping reports of one company, e.g. "Infosys Limited"
     * and "INFOSYS LTD." both become "infosys". Null when there is no name.
     */
    public static String companyKey(String name) {
        if (name == null) {
            return null;
        }
        String ascii = Normalizer.normalize(name, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        String spaced = ascii.toLowerCase(Locale.ROOT).replace("&", " and ").replaceAll("\\b([a-z])\\.(?=[a-z]\\.)", "$1")
                .replaceAll("[^a-z0-9]+", " ").trim();
        List<String> words = new ArrayList<>();
        for (String w : spaced.split(" ")) {
            if (!w.isEmpty() && !NOISE.contains(w)) {
                words.add(w);
            }
        }
        if (words.isEmpty()) {
            words = List.of(spaced.split(" "));
        }
        String key = String.join("-", words).replaceAll("^-+|-+$", "");
        if (key.length() > 80) {
            key = key.substring(0, 80);
        }
        return key.isEmpty() ? null : key;
    }

    // ------------------------------------------------------------------ units

    /** Multiplier from the report's unit to whole currency units; 1 when no scale word is found. */
    public static double unitFactor(String unit) {
        if (unit == null) {
            return 1;
        }
        // Chinese, Japanese and Korean scale words: 千 thousand, 万/萬 ten thousand, 百万 million, 亿/億 hundred million.
        if (unit.contains("百万") || unit.contains("백만")) {
            return 1e6;
        }
        if (unit.contains("亿") || unit.contains("億") || unit.contains("억")) {
            return 1e8;
        }
        if (unit.contains("万") || unit.contains("萬") || unit.contains("만")) {
            return 1e4;
        }
        if (unit.contains("千") || unit.contains("천")) {
            return 1e3;
        }
        String u = unit.toLowerCase(Locale.ROOT);
        if (u.contains("hundred-million") || u.contains("hundred million") || u.contains("100 million") || u.contains("100m")) {
            return 1e8;
        }
        if (u.contains("ten-thousand") || u.contains("ten thousand") || u.contains("10,000") || u.contains("10 thousand")) {
            return 1e4;
        }
        if (u.contains("trillion") || u.matches(".*\\b(tn|trn)\\b.*")) {
            return 1e12;
        }
        if (u.contains("crore") || u.contains(" cr") || u.endsWith("cr")) {
            return 1e7;
        }
        if (u.contains("lakh") || u.contains("lac")) {
            return 1e5;
        }
        if (u.contains("billion") || u.matches(".*\\b(bn|b)\\b.*")) {
            return 1e9;
        }
        if (u.contains("million") || u.matches(".*\\b(mn|mln|m|mio)\\b.*")) {
            return 1e6;
        }
        if (u.contains("thousand") || u.contains("'000") || u.contains("000s") || u.matches(".*\\b(k|tsd)\\b.*")) {
            return 1e3;
        }
        return 1;
    }

    // ---------------------------------------------------------------- periods

    /** 2025年3月31日 or 2025年3月 (Chinese and Japanese). */
    private static final Pattern CJK_DATE = Pattern.compile("(\\d{4})\\s*年\\s*(\\d{1,2})\\s*月(?:\\s*(\\d{1,2})\\s*日)?");
    private static final Pattern ISO = Pattern.compile("\\b(\\d{4})-(\\d{1,2})-(\\d{1,2})\\b");
    private static final Pattern NUMERIC = Pattern.compile("\\b(\\d{1,2})[./](\\d{1,2})[./](\\d{4})\\b");
    private static final Pattern DAY_MONTH_YEAR = Pattern.compile("\\b(\\d{1,2})(?:st|nd|rd|th)?\\s+([a-z]{3,9})\\.?,?\\s+(\\d{4})\\b");
    private static final Pattern MONTH_DAY_YEAR = Pattern.compile("\\b([a-z]{3,9})\\.?\\s+(\\d{1,2})(?:st|nd|rd|th)?,?\\s+(\\d{4})\\b");
    private static final Pattern MONTH_YEAR = Pattern.compile("\\b([a-z]{3,9})\\.?\\s+(\\d{4})\\b");
    private static final Pattern FY_RANGE = Pattern.compile("\\b(?:fy\\s*)?(\\d{4})\\s*[-/–]\\s*(\\d{2}|\\d{4})\\b");
    private static final Pattern FY_SHORT = Pattern.compile("\\bfy\\s*'?(\\d{2})\\b");
    private static final Pattern YEAR = Pattern.compile("\\b(19\\d{2}|20\\d{2})\\b");

    /**
     * The year-end date a period text describes: "Year ended 31 Dec 2025",
     * "March 31, 2025", "FY 2025-26" (an Indian year: ends 31 March 2026),
     * "2024". Null when no year can be found. A bare year ends in March for
     * INR reports (the Indian financial year) and in December otherwise.
     */
    public static LocalDate periodEnd(String text, String currency) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String t = text.toLowerCase(Locale.ROOT).replace('–', '-');
        // Most Indian and Japanese companies close their year on 31 March.
        String cur = currency == null ? "" : currency.trim().toUpperCase(Locale.ROOT);
        boolean indian = cur.equals("INR") || cur.equals("JPY");
        // Explicit dates first; when a text names several (e.g. "Jan 2024 - Dec 2024"), the period ends at the latest.
        LocalDate best = null;
        Matcher m = CJK_DATE.matcher(t);
        while (m.find()) {
            best = later(best, m.group(3) != null ? date(m.group(1), m.group(2), m.group(3))
                    : YearMonth.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))).atEndOfMonth());
        }
        m = ISO.matcher(t);
        while (m.find()) {
            best = later(best, date(m.group(1), m.group(2), m.group(3)));
        }
        m = DAY_MONTH_YEAR.matcher(t);
        while (m.find()) {
            Integer mo = month(m.group(2));
            if (mo != null) {
                best = later(best, date(m.group(3), mo, m.group(1)));
            }
        }
        m = MONTH_DAY_YEAR.matcher(t);
        while (m.find()) {
            Integer mo = month(m.group(1));
            if (mo != null) {
                best = later(best, date(m.group(3), mo, m.group(2)));
            }
        }
        m = NUMERIC.matcher(t);
        while (m.find()) {
            best = later(best, date(m.group(3), m.group(2), m.group(1))); // day first, as in most reports outside the US
        }
        if (best == null) {
            m = MONTH_YEAR.matcher(t);
            while (m.find()) {
                Integer mo = month(m.group(1));
                if (mo != null) {
                    best = later(best, YearMonth.of(Integer.parseInt(m.group(2)), mo).atEndOfMonth());
                }
            }
        }
        if (best != null) {
            return best;
        }
        if ((m = FY_RANGE.matcher(t)).find()) {
            int start = Integer.parseInt(m.group(1));
            String endText = m.group(2);
            int end = endText.length() == 2 ? (start / 100) * 100 + Integer.parseInt(endText) : Integer.parseInt(endText);
            if (end == start + 1) {
                // A split year (e.g. 2025-26): Indian and UK style years end in March.
                return LocalDate.of(end, Month.MARCH, 31);
            }
        }
        Integer year = null;
        if ((m = FY_SHORT.matcher(t)).find()) {
            year = 2000 + Integer.parseInt(m.group(1));
        } else {
            m = YEAR.matcher(t);
            while (m.find()) {
                int y = Integer.parseInt(m.group(1));
                year = year == null ? y : Math.max(year, y);
            }
        }
        if (year == null) {
            return null;
        }
        return indian ? LocalDate.of(year, Month.MARCH, 31) : LocalDate.of(year, Month.DECEMBER, 31);
    }

    private static LocalDate later(LocalDate a, LocalDate b) {
        if (b == null) {
            return a;
        }
        return a == null || b.isAfter(a) ? b : a;
    }

    private static Integer month(String name) {
        if (name.length() < 3) {
            return null;
        }
        String p = name.substring(0, 3);
        String[] months = {"jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec"};
        for (int i = 0; i < 12; i++) {
            if (months[i].equals(p)) {
                return i + 1;
            }
        }
        return null;
    }

    private static LocalDate date(String y, Object mo, String d) {
        try {
            int year = Integer.parseInt(y);
            int month = mo instanceof Integer i ? i : Integer.parseInt((String) mo);
            int day = Integer.parseInt(d);
            YearMonth ym = YearMonth.of(year, month);
            return ym.atDay(Math.min(Math.max(day, 1), ym.lengthOfMonth()));
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ years

    /**
     * The report's own year and its prior year as dated figures (prior only
     * when the report shows comparatives). Empty when no period end can be read.
     */
    public static List<YearFigures> years(BalanceSheetExtraction x) {
        if (x == null || x.figures() == null) {
            return List.of();
        }
        String currency = x.currency() == null || x.currency().isBlank() ? null : x.currency().trim().toUpperCase(Locale.ROOT);
        LocalDate current = periodEnd(x.reportingPeriod(), currency);
        if (current == null) {
            return List.of();
        }
        LocalDate prior = periodEnd(x.priorPeriod(), currency);
        if (prior == null || !prior.isBefore(current)) {
            prior = current.minusYears(1);
        }
        double factor = unitFactor(x.unit());
        Map<Metric, YearFigures.Value> now = new EnumMap<>(Metric.class);
        Map<Metric, YearFigures.Value> before = new EnumMap<>(Metric.class);
        for (Mapping m : MAPPINGS) {
            FigurePair p = BalanceSheetExtraction.figure(x.figures(), m.key());
            String label = "Report: " + m.metric().label() + (p.source() == null || p.source().isBlank() ? "" : " (" + p.source() + ")");
            if (p.current() != null && Double.isFinite(p.current())) {
                double v = p.current() * factor;
                now.put(m.metric(), new YearFigures.Value(m.absolute() ? Math.abs(v) : v, label));
            }
            if (p.prior() != null && Double.isFinite(p.prior())) {
                double v = p.prior() * factor;
                before.put(m.metric(), new YearFigures.Value(m.absolute() ? Math.abs(v) : v, label));
            }
        }
        List<YearFigures> out = new ArrayList<>();
        if (!before.isEmpty()) {
            out.add(new YearFigures(prior, currency, before));
        }
        if (!now.isEmpty()) {
            out.add(new YearFigures(current, currency, now));
        }
        return out;
    }
}
