package com.hrragassistant.backend.reports.prep;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Boils a report's text down to what an extraction needs, for AI providers
 * with small request limits (Groq's free tier allows ~8,000 tokens a minute):
 *
 *  - pages are ranked: financial statements and key-figure pages first
 *    (the same ranking used to pick pages for big PDFs);
 *  - on each page only the lines that carry figures are kept (a label with
 *    numbers, or a known line item), plus the page's heading lines;
 *  - one short plain-text excerpt (highlights / outlook) keeps the narrative.
 *
 * Page markers stay, so the model can still cite "p. 27". Typically a 33-page
 * investor update shrinks from ~50,000 to ~10,000 characters with every
 * statement line intact.
 */
public final class ReportDigest {

    private ReportDigest() {
    }

    private static final Pattern PAGE = Pattern.compile("(?m)^\\[Page (\\d+)]\\s*$");
    private static final Pattern NUMBER = Pattern.compile("\\(?-?\\d[\\d,.]*\\)?%?");
    private static final Pattern LINE_ITEM = Pattern.compile(
            "revenue|sales|turnover|income|profit|loss|ebit|margin|earnings|eps|assets|liabilit|equity|debt|borrowing|"
                    + "cash|capex|capital expenditure|inventor|receivable|payable|interest|finance cost|tax|dividend|"
                    + "operating|free cash|deliveries|production|guidance|outlook|total|net ",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern HEADING = Pattern.compile(
            "statement|balance sheet|financial position|cash flow|income|operations|consolidated|summary|highlights|"
                    + "in millions|in thousands|in billions|crore|lakh|unaudited|three months|nine months|year ended|quarter",
            Pattern.CASE_INSENSITIVE);
    /** The items the extraction needs: a page carrying many of them is a financial statement. */
    private static final Pattern[] CORE_ITEMS = java.util.Arrays.stream(new String[] {
            "total (net )?revenues?|revenue from operations|net sales|turnover",
            "(income|profit|loss) from operations|operating (income|profit)|ebit\\b",
            "net (income|profit|loss)|profit (after|for the) (tax|year|period)",
            "interest expense|finance costs?",
            "total assets", "total current assets", "cash and cash equivalents|cash, cash equivalents",
            "inventor(y|ies)", "(accounts|trade) receivables?",
            "total liabilities", "total current liabilities",
            "borrowings|debt and finance leases|long-term debt",
            "total (stockholders'?|shareholders'?)? ?equity|equity attributable",
            "(net )?cash (provided by|generated from|from) operating", "capital expenditures?|purchases? of property"})
            .map(r -> Pattern.compile(r, Pattern.CASE_INSENSITIVE)).toArray(Pattern[]::new);
    /** Matched against the page with all spaces removed, so "B A L A N C E  S H E E T" counts too. */
    private static final Pattern STATEMENT_TITLE = Pattern.compile(
            "balancesheets?|financialposition|statements?of(operations|income|profit|comprehensiveincome|cashflows?)|cashflows?statement|incomestatement",
            Pattern.CASE_INSENSITIVE);

    /** How much a page looks like a financial statement: distinct core items, plus a bonus for its title. */
    static int statementScore(String page) {
        int score = 0;
        for (Pattern p : CORE_ITEMS) {
            if (p.matcher(page).find()) {
                score += 3;
            }
        }
        if (STATEMENT_TITLE.matcher(page.replaceAll("\\s+", "")).find()) {
            score += 10;
        }
        return score;
    }

    private static final Pattern NARRATIVE = Pattern.compile("highlight|outlook|guidance|summary|overview|risk|we expect",
            Pattern.CASE_INSENSITIVE);

    /** Pages as (number, text); text without markers counts as one page. */
    record Page(int number, String text) {
    }

    static List<Page> pages(String text) {
        Matcher m = PAGE.matcher(text);
        List<Integer> numbers = new ArrayList<>();
        List<Integer> bodyStarts = new ArrayList<>();
        List<Integer> markerStarts = new ArrayList<>();
        while (m.find()) {
            numbers.add(Integer.parseInt(m.group(1)));
            markerStarts.add(m.start());
            bodyStarts.add(m.end());
        }
        List<Page> out = new ArrayList<>();
        if (numbers.isEmpty()) {
            out.add(new Page(0, text));
            return out;
        }
        for (int i = 0; i < numbers.size(); i++) {
            int end = i + 1 < numbers.size() ? markerStarts.get(i + 1) : text.length();
            out.add(new Page(numbers.get(i), text.substring(bodyStarts.get(i), end)));
        }
        return out;
    }

    /** The lines of one page that carry figures, plus its heading lines; empty when none. */
    static String figureLines(String page) {
        Set<String> kept = new LinkedHashSet<>();
        int headings = 0;
        for (String raw : page.split("\\R")) {
            String line = raw.replaceAll("[ \\t\\u00A0]+", " ").strip();
            if (line.isEmpty() || line.length() > 220 || line.matches("^\\(\\d+\\).*")) {
                continue; // empty, prose paragraphs, or footnotes
            }
            int numbers = 0;
            Matcher n = NUMBER.matcher(line);
            while (n.find()) {
                numbers++;
            }
            boolean figure = numbers >= 2 || (numbers >= 1 && LINE_ITEM.matcher(line).find());
            boolean heading = headings < 3 && line.length() <= 70 && line.split(" ").length <= 9 && HEADING.matcher(line).find();
            if (figure || heading) {
                kept.add(line);
                if (heading && !figure) {
                    headings++;
                }
            }
        }
        return String.join("\n", kept);
    }

    /** A few plain sentences (highlights, outlook) so the summary isn't built from numbers alone. */
    static String narrative(List<Page> pages, int max) {
        for (Page p : pages) {
            if (!NARRATIVE.matcher(p.text()).find()) {
                continue;
            }
            StringBuilder out = new StringBuilder();
            for (String raw : p.text().split("\\R")) {
                String line = raw.replaceAll("\\s+", " ").strip();
                long digits = line.chars().filter(Character::isDigit).count();
                if (line.length() >= 60 && digits * 5 < line.length()) {
                    if (out.length() + line.length() + 1 > max) {
                        break;
                    }
                    out.append(line).append('\n');
                }
            }
            if (out.length() > 200) {
                return "[Page " + p.number() + ", text excerpt]\n" + out;
            }
        }
        return "";
    }

    /**
     * The digest, at most {@code maxChars} long. Notes say how much was kept.
     */
    public static String digest(String text, int maxChars, List<String> notes) {
        List<Page> pages = pages(text);
        List<String> texts = pages.stream().map(Page::text).toList();

        // Rank pages: the order in which the selector adds them as its budget grows...
        List<Integer> selectorOrder = new ArrayList<>();
        for (int budget = 1; budget <= texts.size() && selectorOrder.size() < texts.size(); budget++) {
            for (int i : PageSelector.select(texts, budget).pages()) {
                if (!selectorOrder.contains(i)) {
                    selectorOrder.add(i);
                }
            }
        }
        // ...but pages that look like the financial statements always come first.
        int[] score = new int[texts.size()];
        for (int i = 0; i < texts.size(); i++) {
            score[i] = statementScore(texts.get(i));
        }
        List<Integer> order = new ArrayList<>(selectorOrder);
        order.sort((x, y) -> Integer.compare(score[y] >= 9 ? score[y] : 0, score[x] >= 9 ? score[x] : 0));

        String story = narrative(order.stream().map(pages::get).toList(), Math.min(1500, maxChars / 6));
        int budget = maxChars - story.length();
        TreeMap<Integer, String> chosen = new TreeMap<>();
        int used = 0;
        int pagesWithFigures = 0;
        for (int i : order) {
            String lines = figureLines(texts.get(i));
            if (lines.isEmpty()) {
                continue;
            }
            pagesWithFigures++;
            String block = (pages.get(i).number() > 0 ? "[Page " + pages.get(i).number() + "]\n" : "") + lines + "\n\n";
            if (used + block.length() > budget) {
                if (chosen.isEmpty()) {
                    chosen.put(i, block.substring(0, Math.max(0, budget)));
                    used = budget;
                }
                continue; // a smaller page further down may still fit
            }
            chosen.put(i, block);
            used += block.length();
        }

        StringBuilder out = new StringBuilder();
        chosen.values().forEach(out::append);
        if (!story.isEmpty() && out.length() + story.length() <= maxChars) {
            out.append(story);
        }
        String result = out.toString().strip();
        if (result.isEmpty()) {
            result = text.length() > maxChars ? text.substring(0, maxChars) : text;
        }
        notes.add(String.format(Locale.ROOT,
                "To fit the provider's free limits, the report was condensed to its figure lines: %d of %d pages with figures were used "
                        + "(statements first), about %d%% of the text.",
                chosen.size(), pagesWithFigures, Math.max(1, Math.round(100.0 * result.length() / Math.max(1, text.length())))));
        return result;
    }
}
