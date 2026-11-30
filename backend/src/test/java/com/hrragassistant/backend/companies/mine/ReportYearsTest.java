package com.hrragassistant.backend.companies.mine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.hrragassistant.backend.companies.xbrl.Metric;
import com.hrragassistant.backend.companies.xbrl.YearFigures;
import com.hrragassistant.backend.reports.analysis.BalanceSheetExtraction;
import com.hrragassistant.backend.reports.analysis.BalanceSheetExtraction.FigurePair;

class ReportYearsTest {

    @Test
    void reportsOfOneCompanyGetTheSameKeyWhateverTheLegalForm() {
        assertThat(ReportYears.companyKey("Infosys Limited")).isEqualTo("infosys");
        assertThat(ReportYears.companyKey("INFOSYS LTD.")).isEqualTo("infosys");
        assertThat(ReportYears.companyKey("Koninklijke Philips N.V.")).isEqualTo("philips");
        assertThat(ReportYears.companyKey("ASML Holding N.V.")).isEqualTo("asml");
        assertThat(ReportYears.companyKey("Tata Consultancy Services Ltd")).isEqualTo("tata-consultancy-services");
        assertThat(ReportYears.companyKey("Société Générale S.A.")).isEqualTo("societe-generale");
        assertThat(ReportYears.companyKey("Procter & Gamble Co")).isEqualTo("procter-gamble");
        assertThat(ReportYears.companyKey("  ")).isNull();
        assertThat(ReportYears.companyKey(null)).isNull();
    }

    @Test
    void periodTextsBecomeYearEnds() {
        assertThat(ReportYears.periodEnd("Year ended 31 December 2025", "EUR")).isEqualTo(LocalDate.of(2025, 12, 31));
        assertThat(ReportYears.periodEnd("Year ended March 31, 2025", "INR")).isEqualTo(LocalDate.of(2025, 3, 31));
        assertThat(ReportYears.periodEnd("FY 2025-26", "INR")).isEqualTo(LocalDate.of(2026, 3, 31));
        assertThat(ReportYears.periodEnd("FY2024/25", "GBP")).isEqualTo(LocalDate.of(2025, 3, 31));
        assertThat(ReportYears.periodEnd("1 Jan 2024 - 31 Dec 2024", "EUR")).isEqualTo(LocalDate.of(2024, 12, 31));
        assertThat(ReportYears.periodEnd("January 2024 to December 2024", "EUR")).isEqualTo(LocalDate.of(2024, 12, 31));
        assertThat(ReportYears.periodEnd("31.12.2023", "EUR")).isEqualTo(LocalDate.of(2023, 12, 31));
        assertThat(ReportYears.periodEnd("2024-06-30", "USD")).isEqualTo(LocalDate.of(2024, 6, 30));
        assertThat(ReportYears.periodEnd("2024", "INR")).isEqualTo(LocalDate.of(2024, 3, 31));
        assertThat(ReportYears.periodEnd("2024", "EUR")).isEqualTo(LocalDate.of(2024, 12, 31));
        assertThat(ReportYears.periodEnd("", "EUR")).isNull();
        assertThat(ReportYears.periodEnd("not stated", "EUR")).isNull();
    }

    @Test
    void unitsBecomeWholeCurrencyUnits() {
        assertThat(ReportYears.unitFactor("INR crore")).isEqualTo(1e7);
        assertThat(ReportYears.unitFactor("₹ in lakhs")).isEqualTo(1e5);
        assertThat(ReportYears.unitFactor("EUR millions")).isEqualTo(1e6);
        assertThat(ReportYears.unitFactor("USD m")).isEqualTo(1e6);
        assertThat(ReportYears.unitFactor("EUR thousands")).isEqualTo(1e3);
        assertThat(ReportYears.unitFactor("USD '000")).isEqualTo(1e3);
        assertThat(ReportYears.unitFactor("EUR bn")).isEqualTo(1e9);
        assertThat(ReportYears.unitFactor("EUR")).isEqualTo(1);
        assertThat(ReportYears.unitFactor(null)).isEqualTo(1);
    }

    @Test
    void asianUnitsAndDatesFromReportsWorldwide() {
        assertThat(ReportYears.unitFactor("JPY millions (百万円)")).isEqualTo(1e6);
        assertThat(ReportYears.unitFactor("百万円")).isEqualTo(1e6);
        assertThat(ReportYears.unitFactor("CNY ten-thousands (万元)")).isEqualTo(1e4);
        assertThat(ReportYears.unitFactor("CNY hundred-millions (亿元)")).isEqualTo(1e8);
        assertThat(ReportYears.unitFactor("億円")).isEqualTo(1e8);
        assertThat(ReportYears.unitFactor("千元")).isEqualTo(1e3);
        assertThat(ReportYears.unitFactor("KRW 백만원")).isEqualTo(1e6);
        assertThat(ReportYears.unitFactor("JPY trillion")).isEqualTo(1e12);
        assertThat(ReportYears.periodEnd("2025年3月31日", "JPY")).isEqualTo(LocalDate.of(2025, 3, 31));
        assertThat(ReportYears.periodEnd("截至2024年12月31日止年度", "CNY")).isEqualTo(LocalDate.of(2024, 12, 31));
        assertThat(ReportYears.periodEnd("2024年12月", "CNY")).isEqualTo(LocalDate.of(2024, 12, 31));
        assertThat(ReportYears.periodEnd("Fiscal year ended March 31, 2026", "JPY")).isEqualTo(LocalDate.of(2026, 3, 31));
        assertThat(ReportYears.periodEnd("2025", "JPY")).isEqualTo(LocalDate.of(2025, 3, 31)); // Japanese years usually end in March
        assertThat(ReportYears.periodEnd("2025", "USD")).isEqualTo(LocalDate.of(2025, 12, 31));
    }

    @Test
    void aReportGivesItsYearAndThePriorYear() {
        List<YearFigures> ys = ReportYears.years(report("Infosys Limited", "FY 2024-25", "FY 2023-24", 100, 80.0, 20, 15.0));
        assertThat(ys).hasSize(2);
        assertThat(ys.get(0).periodEnd()).isEqualTo(LocalDate.of(2024, 3, 31));
        assertThat(ys.get(1).periodEnd()).isEqualTo(LocalDate.of(2025, 3, 31));
        assertThat(ys.get(1).get(Metric.REVENUE)).isCloseTo(100 * 1e7, within(1.0));
        assertThat(ys.get(0).get(Metric.NET_INCOME)).isCloseTo(15 * 1e7, within(1.0));
        assertThat(ys.get(1).get(Metric.CAPEX)).isCloseTo(5 * 1e7, within(1.0)); // stored as a positive cost
        assertThat(ys.get(1).currency()).isEqualTo("INR");
    }

    @Test
    void threeReportsMakeAFourYearTrendInOneCompany() {
        MyCompaniesService service = new MyCompaniesService(null, null, null, null, null, null);
        List<MyCompaniesService.OwnReport> reports = List.of(
                own("infosys-fy25.pdf", report("Infosys Limited", "FY 2024-25", "FY 2023-24", 160, 140.0, 26, 24.0)),
                own("infosys-fy23.pdf", report("INFOSYS LTD", "FY 2022-23", "FY 2021-22", 125, 110.0, 22, 20.0)),
                own("infosys-fy24.pdf", report("Infosys Ltd.", "FY 2023-24", "FY 2022-23", 140, 125.0, 24, 22.0)));
        MyCompaniesService.MyCompanyView view = service.build("infosys", reports, null);
        assertThat(view.company().yearsOfData()).isEqualTo(4);
        assertThat(view.company().firstYear()).isEqualTo(LocalDate.of(2022, 3, 31));
        assertThat(view.company().lastYear()).isEqualTo(LocalDate.of(2025, 3, 31));
        assertThat(view.company().name()).isEqualTo("Infosys Limited"); // newest report's spelling
        assertThat(view.company().reports()).isEqualTo(3);
        // Each year comes from that year's own report where there is one.
        assertThat(view.sources()).extracting(MyCompaniesService.YearSource::filename)
                .containsExactly("infosys-fy23.pdf", "infosys-fy23.pdf", "infosys-fy24.pdf", "infosys-fy25.pdf");
        assertThat(view.sources()).allMatch(s -> s.kind().equals("REPORT"));
        assertThat(view.history().trends().revenueCagr()).isCloseTo(Math.pow(160.0 / 110.0, 1.0 / 3) - 1, within(1e-3));
        assertThat(view.filings()).isNull();
    }

    @Test
    void aSingleReportExplainsThatMoreYearsAreNeededWhenItHasNoComparatives() {
        MyCompaniesService service = new MyCompaniesService(null, null, null, null, null, null);
        BalanceSheetExtraction x = report("Adyen N.V.", "Year ended 31 December 2025", "", 100, null, 20, null);
        MyCompaniesService.MyCompanyView view = service.build("adyen", List.of(own("adyen.pdf", x)), null);
        assertThat(view.company().yearsOfData()).isEqualTo(1);
        assertThat(view.notes()).anyMatch(n -> n.contains("at least two years"));
    }

    private static MyCompaniesService.OwnReport own(String filename, BalanceSheetExtraction x) {
        return new MyCompaniesService.OwnReport(UUID.randomUUID(), filename, x);
    }

    private static BalanceSheetExtraction report(String name, String period, String prior,
                                                 double revenue, Double priorRevenue, double profit, Double priorProfit) {
        FigurePair rev = new FigurePair(revenue, priorRevenue, "P&L");
        FigurePair net = new FigurePair(profit, priorProfit, "P&L");
        FigurePair capex = new FigurePair(-5.0, priorRevenue == null ? null : -4.0, "Cash flow");
        FigurePair ocf = new FigurePair(profit * 1.2, priorProfit == null ? null : priorProfit * 1.1, "Cash flow");
        FigurePair assets = new FigurePair(revenue * 1.5, priorRevenue == null ? null : priorRevenue * 1.5, "Balance sheet");
        FigurePair equity = new FigurePair(revenue * 0.8, priorRevenue == null ? null : priorRevenue * 0.8, "Balance sheet");
        BalanceSheetExtraction.Figures f = new BalanceSheetExtraction.Figures(rev, null, net, null, assets, null, null, null,
                null, null, null, null, equity, ocf, capex);
        String currency = name.startsWith("Adyen") ? "EUR" : "INR";
        String unit = name.startsWith("Adyen") ? "EUR millions" : "INR crore";
        return new BalanceSheetExtraction(name, period, prior, currency, unit, "IT services", false, "Consolidated", f,
                "", List.of(), List.of(), List.of(), List.of(), "", List.of());
    }
}
