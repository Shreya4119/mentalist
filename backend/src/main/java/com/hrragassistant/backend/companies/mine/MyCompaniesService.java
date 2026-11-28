package com.hrragassistant.backend.companies.mine;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.hrragassistant.backend.companies.Company;
import com.hrragassistant.backend.companies.CompanyRepository;
import com.hrragassistant.backend.companies.CompanyService;
import com.hrragassistant.backend.companies.CompanyYear;
import com.hrragassistant.backend.companies.CompanyYearRepository;
import com.hrragassistant.backend.companies.analysis.CompanyAnalyzer;
import com.hrragassistant.backend.companies.analysis.CompanyHistory;
import com.hrragassistant.backend.companies.xbrl.FilingMerger;
import com.hrragassistant.backend.companies.xbrl.YearFigures;
import com.hrragassistant.backend.ingestion.StoredDocument;
import com.hrragassistant.backend.ingestion.StoredDocumentRepository;
import com.hrragassistant.backend.reports.FinancialReportAnalysis;
import com.hrragassistant.backend.reports.FinancialReportAnalysisRepository;
import com.hrragassistant.backend.reports.ReportAnalysisStatus;
import com.hrragassistant.backend.reports.analysis.BalanceSheetExtraction;
import com.hrragassistant.backend.reports.analysis.ReportAnalysisView;

/**
 * "My companies": the companies a person has uploaded reports for. Their
 * reports are grouped by company name, each report adds its own year and
 * the prior year it compares with, and the same trend and warning-sign
 * analysis as for official filings runs on those years. For a company listed
 * in the EU, the person can opt in to add more years from its official filings.
 *
 * Only the person's own uploads count (not the shared samples).
 */
@Service
public class MyCompaniesService {

    private static final Logger log = LoggerFactory.getLogger(MyCompaniesService.class);
    private static final ObjectMapper JSON = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private static final Pattern KEY = Pattern.compile("^[a-z0-9][a-z0-9-]{0,79}$");
    private static final Pattern LEI = Pattern.compile("^[A-Z0-9]{20}$");
    /** An upload's year and a filing's year closer than this are the same financial year. */
    private static final long SAME_YEAR_DAYS = 45;

    private final FinancialReportAnalysisRepository analyses;
    private final StoredDocumentRepository documents;
    private final CompanyLinkRepository links;
    private final CompanyService filings;
    private final CompanyRepository listedCompanies;
    private final CompanyYearRepository filingYears;

    public MyCompaniesService(FinancialReportAnalysisRepository analyses, StoredDocumentRepository documents,
                              CompanyLinkRepository links, CompanyService filings, CompanyRepository listedCompanies,
                              CompanyYearRepository filingYears) {
        this.analyses = analyses;
        this.documents = documents;
        this.links = links;
        this.filings = filings;
        this.listedCompanies = listedCompanies;
        this.filingYears = filingYears;
    }

    public record MyCompanySummary(String key, String name, int reports, LocalDate firstYear, LocalDate lastYear,
                                   int yearsOfData, String currency, String linkedLei) {
    }

    /** Where one year's figures came from: an uploaded report, or an official filing. */
    public record YearSource(LocalDate periodEnd, String kind, String reportId, String filename,
                             LocalDate documentPeriodEnd, String viewerUrl, Map<String, String> concepts) {
    }

    public record LinkedFilings(String lei, String name, Instant importedAt) {
    }

    public record MyCompanyView(MyCompanySummary company, CompanyHistory history, List<YearSource> sources,
                                List<String> notes, LinkedFilings filings) {
    }

    /** One analysed report of the person, with what the AI read from it. */
    record OwnReport(UUID documentId, String filename, BalanceSheetExtraction extraction) {
    }

    // ------------------------------------------------------------------ reads

    @Transactional(readOnly = true)
    public List<MyCompanySummary> list(String username) {
        Map<String, List<OwnReport>> groups = groups(username);
        Map<String, String> linked = links.findByUsername(username).stream()
                .collect(Collectors.toMap(CompanyLink::getCompanyKey, CompanyLink::getLei, (a, b) -> a));
        List<MyCompanySummary> out = new ArrayList<>();
        groups.forEach((key, reports) -> out.add(build(key, reports, linked.get(key)).company()));
        out.sort(Comparator.comparing(s -> s.name().toLowerCase()));
        return out;
    }

    @Transactional(readOnly = true)
    public MyCompanyView get(String username, String key) {
        String k = checkKey(key);
        List<OwnReport> reports = groups(username).get(k);
        if (reports == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No analysed reports of this company in your library.");
        }
        String lei = links.findByUsernameAndCompanyKey(username, k).map(CompanyLink::getLei).orElse(null);
        return build(k, reports, lei);
    }

    // --------------------------------------------------------------- commands

    /** Opt in: read the company's official filings (counts as an import) and add their years. */
    public MyCompanyView linkFilings(String username, boolean admin, String key, String lei) {
        String k = checkKey(key);
        if (lei == null || !LEI.matcher(lei.trim().toUpperCase()).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "That isn't a valid company identifier (LEI).");
        }
        String id = lei.trim().toUpperCase();
        if (!groups(username).containsKey(k)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No analysed reports of this company in your library.");
        }
        filings.importCompany(id, username, admin, false); // downloads, or reuses a recent import
        CompanyLink link = links.findByUsernameAndCompanyKey(username, k).orElse(null);
        if (link == null) {
            links.save(new CompanyLink(username, k, id));
        } else {
            link.setLei(id);
            links.save(link);
        }
        log.info("Linked official filings {} to a company in {}'s library", id, username);
        return get(username, k);
    }

    @Transactional
    public MyCompanyView unlinkFilings(String username, String key) {
        String k = checkKey(key);
        links.findByUsernameAndCompanyKey(username, k).ifPresent(links::delete);
        return get(username, k);
    }

    // --------------------------------------------------------------- building

    private Map<String, List<OwnReport>> groups(String username) {
        List<FinancialReportAnalysis> done = analyses.findByUploadedBy(username).stream()
                .filter(a -> a.getStatus() == ReportAnalysisStatus.COMPLETED && a.getResultJson() != null)
                .toList();
        Map<UUID, String> names = new HashMap<>();
        for (StoredDocument d : documents.findAllById(done.stream().map(FinancialReportAnalysis::getDocumentId).toList())) {
            names.put(d.getId(), d.getFilename());
        }
        Map<String, List<OwnReport>> groups = new LinkedHashMap<>();
        for (FinancialReportAnalysis a : done) {
            BalanceSheetExtraction x;
            try {
                x = JSON.readValue(a.getResultJson(), ReportAnalysisView.class).extraction();
            } catch (Exception e) {
                continue;
            }
            String key = x == null ? null : ReportYears.companyKey(x.companyName());
            if (key == null) {
                continue;
            }
            groups.computeIfAbsent(key, kk -> new ArrayList<>())
                    .add(new OwnReport(a.getDocumentId(), names.getOrDefault(a.getDocumentId(), "report"), x));
        }
        return groups;
    }

    MyCompanyView build(String key, List<OwnReport> reports, String lei) {
        List<String> notes = new ArrayList<>();
        // Newest report's spelling of the name.
        List<FilingMerger.FilingYears> perReport = new ArrayList<>();
        Map<String, OwnReport> byRef = new HashMap<>();
        String name = null;
        LocalDate newest = null;
        for (OwnReport r : reports) {
            List<YearFigures> ys = ReportYears.years(r.extraction());
            if (ys.isEmpty()) {
                notes.add(r.filename() + ": its reporting period couldn't be read, so it isn't in the trend.");
                continue;
            }
            LocalDate own = ys.get(ys.size() - 1).periodEnd();
            String ref = "report:" + r.documentId();
            byRef.put(ref, r);
            perReport.add(new FilingMerger.FilingYears(own, ref, ys));
            if (newest == null || own.isAfter(newest)) {
                newest = own;
                name = r.extraction().companyName();
            }
        }
        if (name == null) {
            name = reports.get(0).extraction().companyName();
        }
        List<FilingMerger.MergedYear> merged = new ArrayList<>(FilingMerger.merge(perReport));

        // One currency per company: keep the most common one.
        String currency = merged.stream().map(m -> m.figures().currency()).filter(c -> c != null)
                .collect(Collectors.groupingBy(c -> c, Collectors.counting())).entrySet().stream()
                .max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
        if (currency != null) {
            List<FilingMerger.MergedYear> other = merged.stream()
                    .filter(m -> m.figures().currency() != null && !m.figures().currency().equals(currency)).toList();
            for (FilingMerger.MergedYear m : other) {
                notes.add(m.figures().periodEnd().getYear() + " is in " + m.figures().currency() + ", not " + currency
                        + ", so it was left out of the trend.");
            }
            merged.removeAll(other);
        }

        List<YearFigures> years = new ArrayList<>();
        List<YearSource> sources = new ArrayList<>();
        for (FilingMerger.MergedYear m : merged) {
            OwnReport r = byRef.get(m.viewerUrl());
            years.add(m.figures());
            sources.add(new YearSource(m.figures().periodEnd(), "REPORT", r == null ? null : r.documentId().toString(),
                    r == null ? null : r.filename(), m.filingPeriodEnd(), null, concepts(m.figures())));
        }

        LinkedFilings linked = null;
        if (lei != null) {
            Optional<Company> listed = listedCompanies.findById(lei);
            linked = new LinkedFilings(lei, listed.map(Company::getName).orElse(lei), listed.map(Company::getImportedAt).orElse(null));
            int added = 0;
            for (CompanyYear row : filingYears.findByLeiOrderByPeriodEndAsc(lei)) {
                boolean covered = years.stream().anyMatch(y -> Math.abs(y.periodEnd().toEpochDay() - row.getPeriodEnd().toEpochDay()) <= SAME_YEAR_DAYS);
                if (covered) {
                    continue;
                }
                if (currency != null && row.getCurrency() != null && !currency.equals(row.getCurrency())) {
                    notes.add("The official filing for " + row.getPeriodEnd().getYear() + " is in " + row.getCurrency()
                            + ", not " + currency + ", so it was left out.");
                    continue;
                }
                YearFigures y = new YearFigures(row.getPeriodEnd(), row.getCurrency(), CompanyService.fromJson(row.getValuesJson()));
                years.add(y);
                sources.add(new YearSource(row.getPeriodEnd(), "FILING", null, null, row.getFilingPeriodEnd(), row.getViewerUrl(), concepts(y)));
                added++;
            }
            if (added == 0) {
                notes.add("The official filings didn't add any years your reports don't already cover.");
            }
        }
        years.sort(Comparator.comparing(YearFigures::periodEnd));
        sources.sort(Comparator.comparing(YearSource::periodEnd));

        CompanyHistory history = CompanyAnalyzer.analyze(years);
        if (years.size() < 2) {
            notes.add("Trends need at least two years. Upload another year's report of this company (each report also brings its prior year).");
        }
        LocalDate first = years.isEmpty() ? null : years.get(0).periodEnd();
        LocalDate last = years.isEmpty() ? null : years.get(years.size() - 1).periodEnd();
        String cur = currency != null ? currency : years.stream().map(YearFigures::currency).filter(c -> c != null).findFirst().orElse(null);
        MyCompanySummary summary = new MyCompanySummary(key, name, reports.size(), first, last, years.size(), cur, lei);
        return new MyCompanyView(summary, history, sources, notes, linked);
    }

    private static Map<String, String> concepts(YearFigures y) {
        Map<String, String> c = new LinkedHashMap<>();
        y.values().forEach((m, v) -> c.put(m.name(), v.concept()));
        return c;
    }

    private static String checkKey(String key) {
        String k = key == null ? "" : key.trim().toLowerCase();
        if (!KEY.matcher(k).matches()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Company not found.");
        }
        return k;
    }
}
