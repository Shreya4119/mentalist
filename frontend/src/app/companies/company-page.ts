import { Component, OnInit, computed, inject, signal } from '@angular/core';
import { ActivatedRoute, RouterLink } from '@angular/router';
import { serverMessage } from '../core/hosting.service';
import { InfoTip } from '../reports/learn/info-tip';
import { bestMatch } from './name-match';
import { CompaniesService, HistoryYear, Metric, MyCompanyView, MyYearSource, SearchHit, money, pct, times, yearLabel } from './companies.service';
import { YearBars, YearSeries } from './year-bars';

/**
 * One company from your own reports over several years: trends, warning-sign
 * scores, and which report (or official filing) every year came from.
 */
@Component({
  selector: 'app-company-page',
  imports: [RouterLink, InfoTip, YearBars],
  templateUrl: './company-page.html',
  styleUrl: './companies.css',
})
export class CompanyPage implements OnInit {
  private readonly route = inject(ActivatedRoute);
  private readonly companies = inject(CompaniesService);
  protected readonly money = money;
  protected readonly pct = pct;
  protected readonly times = times;
  protected readonly yearLabel = yearLabel;

  readonly view = signal<MyCompanyView | null>(null);
  readonly error = signal<string | null>(null);

  // ---- opt-in official filings
  readonly matches = signal<SearchHit[] | null>(null);
  readonly finding = signal(false);
  readonly linking = signal<string | null>(null);
  readonly filingsError = signal<string | null>(null);

  readonly years = computed(() => this.view()?.history.years ?? []);
  readonly yearLabels = computed(() => this.years().map((y) => yearLabel(y.periodEnd)));
  readonly currency = computed(() => this.view()?.company.currency ?? this.years().at(-1)?.currency ?? null);
  readonly latestPiotroski = computed(() => this.view()?.history.piotroski.at(-1) ?? null);
  readonly latestAltman = computed(() => this.view()?.history.altman.at(-1) ?? null);
  readonly latestBeneish = computed(() => this.view()?.history.beneish.at(-1) ?? null);
  readonly moneyFormat = computed(() => (v: number | null) => money(v, this.currency()));
  readonly pctFormat = (v: number | null) => pct(v);

  private readonly allRows: { metric: Metric; label: string }[] = [
    { metric: 'REVENUE', label: 'Revenue' },
    { metric: 'OPERATING_INCOME', label: 'Operating income' },
    { metric: 'NET_INCOME', label: 'Net income' },
    { metric: 'OPERATING_CASH_FLOW', label: 'Operating cash flow' },
    { metric: 'CAPEX', label: 'Capital expenditure' },
    { metric: 'TOTAL_ASSETS', label: 'Total assets' },
    { metric: 'TOTAL_LIABILITIES', label: 'Total liabilities' },
    { metric: 'NONCURRENT_BORROWINGS', label: 'Borrowings' },
    { metric: 'EQUITY', label: 'Shareholders’ equity' },
    { metric: 'CASH', label: 'Cash and equivalents' },
  ];
  /** Only rows with at least one value: reports and filings don't all carry every item. */
  readonly tableRows = computed(() => this.allRows.filter((r) => this.years().some((y) => y.figures[r.metric] != null)));
  readonly fromFilings = computed(() => (this.view()?.sources ?? []).filter((s) => s.kind === 'FILING').length);

  series(metric: Metric, name: string): YearSeries {
    return { name, values: this.years().map((y) => y.figures[metric] ?? null) };
  }

  ratioSeries(key: string, name: string): YearSeries {
    return { name, values: this.years().map((y) => y.ratios[key] ?? null) };
  }

  sourceOf(year: HistoryYear): MyYearSource | undefined {
    return this.view()?.sources.find((s) => s.periodEnd === year.periodEnd);
  }

  conceptOf(year: HistoryYear, metric: Metric): string {
    return this.sourceOf(year)?.concepts[metric] ?? '';
  }

  /** True when a year's figures are the comparatives shown in a later report. */
  isComparative(s: MyYearSource): boolean {
    return !!s.documentPeriodEnd && s.documentPeriodEnd.slice(0, 7) !== s.periodEnd.slice(0, 7);
  }

  growthLine(metric: Metric, label: string): string {
    const ys = this.years();
    if (ys.length < 2) return '';
    const last = ys.at(-1)!.figures[metric];
    const prev = ys.at(-2)!.figures[metric];
    if (last == null) return '';
    const g = prev ? ` (${last >= prev ? '+' : ''}${pct((last - prev) / Math.abs(prev))} on the year before)` : '';
    return `${label} ${yearLabel(ys.at(-1)!.periodEnd)}: ${money(last, this.currency())}${g}`;
  }

  ngOnInit(): void {
    this.load();
  }

  private key(): string {
    return this.route.snapshot.paramMap.get('key') ?? '';
  }

  load(): void {
    this.companies.mineGet(this.key()).subscribe({
      next: (v) => this.view.set(v),
      error: (err) => this.error.set(serverMessage(err) ?? 'This company could not be loaded.'),
    });
  }

  /** Step 1 of the opt-in: find this company in the official filings index. */
  findFilings(): void {
    const v = this.view();
    if (!v || this.finding()) return;
    this.filingsError.set(null);
    this.finding.set(true);
    this.companies.search(v.company.name).subscribe({
      next: (hits) => {
        this.finding.set(false);
        const best = bestMatch(v.company.name, hits);
        this.matches.set(best ? [best] : hits);
      },
      error: (err) => {
        this.finding.set(false);
        this.filingsError.set(serverMessage(err) ?? 'The official filings could not be searched. Please try again.');
      },
    });
  }

  /** Step 2: the person confirms which listed company this is; its filings are read and added. */
  useFilings(hit: SearchHit): void {
    if (this.linking()) return;
    this.filingsError.set(null);
    this.linking.set(hit.lei);
    this.companies.linkFilings(this.key(), hit.lei).subscribe({
      next: (v) => {
        this.view.set(v);
        this.linking.set(null);
        this.matches.set(null);
      },
      error: (err) => {
        this.linking.set(null);
        this.filingsError.set(serverMessage(err) ?? 'The official filings could not be added. Please try again.');
      },
    });
  }

  removeFilings(): void {
    this.companies.unlinkFilings(this.key()).subscribe({
      next: (v) => this.view.set(v),
      error: (err) => this.filingsError.set(serverMessage(err) ?? 'Could not remove the official filings.'),
    });
  }

  cancelFilings(): void {
    this.matches.set(null);
    this.filingsError.set(null);
  }
}
