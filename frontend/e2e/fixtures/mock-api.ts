import { Page, Route, test as base } from '@playwright/test';
import { ANALYSIS_FY25, ANALYSIS_FY26, COMPARISON } from './report-fixtures';
import { PLAN_DE, PLAN_NL } from './plan-fixtures';
import { NORTHWIND_LEI, RIVERSIDE_LEI, myNorthwind, myPolder, northwindView } from './company-fixtures';

export type Role = 'ADMIN' | 'USER';
export type Username = 'admin' | 'demo';

export interface MockReport {
  id: string;
  filename: string;
  uploadedAt: string;
  uploadedBy: string;
  analysisStatus: 'PENDING' | 'PROCESSING' | 'COMPLETED' | 'FAILED';
  provider: string;
  analysis: any | null;
  errorMessage: string | null;
  /** Full report text embedded for retrieval (can lag well behind the analysis for long reports). */
  fullTextIndexed: boolean;
  /** Text extraction failed (scan/photos): chat falls back to the analysis. */
  textFailed?: boolean;
}

export interface ChatCall {
  question: string;
  conversationId: string | null;
  documentId: string | null;
}

const USERS: Record<Username, { password: string; role: Role }> = {
  admin: { password: 'admin-pass', role: 'ADMIN' },
  demo: { password: 'demo-pass', role: 'USER' },
};

let seq = 0;
const uuid = () => `00000000-0000-4000-8000-${String(++seq).padStart(12, '0')}`;

/**
 * In-memory stand-in for the Spring Boot API. Tests mutate `reports`, set
 * `failNext` to inject an error status, and read `chatCalls` /
 * `feedbackCalls` / `reportUploads` to assert what the UI sent.
 */
export class MockApi {
  chatCalls: ChatCall[] = [];
  feedbackCalls: { messageId: string; rating: string }[] = [];
  /** Next response for the matching endpoint key returns this status. */
  failNext: Partial<Record<'login' | 'chat' | 'feedback' | 'plan', number>> = {};

  // ---- family health check (My plan)
  snapshots: { id: string; username: Username; createdAt: string; input: any; result: any }[] = [];
  planRuns: any[] = [];
  planDeletes: string[] = [];

  /** Seeds a saved health check (nl = Dutch family, score 55; de = German single, score 100). */
  addSnapshot(which: 'nl' | 'de' = 'nl', username: Username = 'demo', createdAt = '2026-10-01T09:00:00Z', input: any = null) {
    const result = which === 'nl' ? PLAN_NL : PLAN_DE;
    const snap = { id: uuid(), username, createdAt, input: input ?? { country: result.country, adults: which === 'nl' ? 2 : 1, dependants: which === 'nl' ? 1 : 0, goals: [], insurance: null }, result };
    this.snapshots.push(snap);
    return snap;
  }

  private async handlePlanning(route: Route, username: Username, path: string, method: string) {
    const id = path.split('/')[4];
    const mine = this.snapshots.filter((s) => s.username === username).sort((a, b) => b.createdAt.localeCompare(a.createdAt));
    if (!id && method === 'GET') {
      return this.json(route, 200, mine.map((s) => ({ id: s.id, createdAt: s.createdAt, country: s.result.country, score: s.result.health.score, rating: s.result.health.rating })));
    }
    if (!id && method === 'POST') {
      const f = this.take('plan');
      if (f) return this.json(route, f, { message: 'error' });
      const input = route.request().postDataJSON();
      this.planRuns.push(input);
      const errors: string[] = [];
      if (!input.country) errors.push('Choose your country.');
      if (!(input.netMonthlyIncome > 0)) errors.push('Net monthly income must be more than 0.');
      if (input.totalMonthlySpending != null && input.essentialMonthlySpending != null && input.totalMonthlySpending < input.essentialMonthlySpending) {
        errors.push("Total spending can't be lower than essential spending.");
      }
      if (errors.length) return this.json(route, 400, { message: 'Please check the form.', errors });
      const snap = { id: uuid(), username, createdAt: new Date().toISOString(), input, result: input.country === 'NL' ? PLAN_NL : PLAN_DE };
      this.snapshots.push(snap);
      return this.json(route, 201, { id: snap.id, createdAt: snap.createdAt, input: snap.input, result: snap.result });
    }
    const snap = mine.find((s) => s.id === id);
    if (!snap) return this.json(route, 404, { message: 'Health check not found' });
    if (method === 'GET') return this.json(route, 200, { id: snap.id, createdAt: snap.createdAt, input: snap.input, result: snap.result });
    if (method === 'DELETE') {
      this.snapshots = this.snapshots.filter((s) => s.id !== id);
      this.planDeletes.push(id);
      return route.fulfill({ status: 204 });
    }
    return this.json(route, 404, { message: `No mock for ${method} ${path}` });
  }
  /** Public server settings (GET /api/auth/config). */
  publicMode = false;
  signupEnabled = false;
  /** Accounts created through sign-up: username → password. */
  signedUp = new Map<string, string>();
  /** Accounts deleted via DELETE /api/account. */
  deletedAccounts: string[] = [];
  /** Today's allowance (GET /api/limits); -1 = unlimited. analysesLeft 0 makes uploads answer 429. */
  limits = { analysesLeft: -1, analysesPerDay: -1, questionsLeft: -1, questionsPerDay: -1 };
  /** When set, the next chat question is answered with this status and message (e.g. a 429 daily limit). */
  nextChatError: { status: number; message: string } | null = null;
  /** Optional artificial latency for /api/chat (ms). */
  chatDelayMs = 0;

  // ---- financial reports
  reports: MockReport[] = [];
  reportUploads: { filename: string; provider: string | null }[] = [];
  /** File names of every part in each upload request (several page photos → one report). */
  reportUploadParts: string[][] = [];
  /** When set, the next upload is answered with this status and message (e.g. 413 from a proxy). */
  nextUploadError: { status: number; message: string } | null = null;
  private uploadHashes = new Map<string, string>();
  reportReanalyses: { id: string; provider: string | null }[] = [];
  reportDeletes: string[] = [];
  /** Report polls a fresh upload stays in flight for before completing. */
  reportPollsUntilDone = 2;
  /** When set, the next analysis to finish fails with this message. */
  nextAnalysisError: string | null = null;
  providerList = [
    { id: 'gemini', label: 'Google Gemini', model: 'gemini-3.8-flash', configured: true, isDefault: true },
    { id: 'claude', label: 'Anthropic Claude', model: 'claude-sonnet-5-5', configured: true, isDefault: false },
  ];
  private reportPolls = new Map<string, number>();

  /** Seeds an analysed report (fy26 = strong FY 2025-26 analysis, fy25 = prior year). */
  addReport(filename: string, which: 'fy26' | 'fy25' = 'fy26', uploadedBy: string = 'admin'): MockReport {
    const r: MockReport = {
      id: uuid(), filename, uploadedAt: which === 'fy26' ? '2026-09-30T09:00:00Z' : '2025-09-30T09:00:00Z',
      uploadedBy, analysisStatus: 'COMPLETED', provider: 'gemini',
      analysis: which === 'fy26' ? ANALYSIS_FY26 : ANALYSIS_FY25, errorMessage: null, fullTextIndexed: true,
    };
    this.reports.push(r);
    return r;
  }

  private reportSummary(r: MockReport) {
    const a = r.analysis;
    return {
      id: r.id, filename: r.filename, uploadedAt: r.uploadedAt, uploadedBy: r.uploadedBy, shared: r.uploadedBy === 'admin',
      documentStatus: r.textFailed ? 'FAILED' : r.fullTextIndexed ? 'INDEXED' : 'PROCESSING',
      chatReady: r.fullTextIndexed || r.analysisStatus === 'COMPLETED',
      analysisStatus: r.analysisStatus, provider: r.provider, model: r.provider === 'claude' ? 'claude-sonnet-5-5' : 'gemini-3.8-flash',
      companyName: a?.extraction.companyName ?? null, reportingPeriod: a?.extraction.reportingPeriod ?? null,
      healthScore: a?.health.score ?? null, healthRating: a?.health.rating ?? null,
      errorMessage: r.errorMessage, analysisRequestedAt: new Date(Date.now() - 5000).toISOString(),
      analysisCompletedAt: r.analysisStatus === 'COMPLETED' ? new Date().toISOString() : null,
    };
  }

  /** Advances an in-flight report one poll towards COMPLETED (or FAILED). */
  private tick(r: MockReport) {
    if (r.analysisStatus !== 'PENDING' && r.analysisStatus !== 'PROCESSING') return;
    const n = (this.reportPolls.get(r.id) ?? 0) + 1;
    this.reportPolls.set(r.id, n);
    if (n < this.reportPollsUntilDone) {
      r.analysisStatus = 'PROCESSING';
      return;
    }
    this.reportPolls.delete(r.id);
    if (this.nextAnalysisError) {
      r.analysisStatus = 'FAILED';
      r.errorMessage = this.nextAnalysisError;
      this.nextAnalysisError = null;
      return;
    }
    r.analysisStatus = 'COMPLETED';
    r.analysis = ANALYSIS_FY26;
    r.fullTextIndexed = true;
  }

  /** Own reports plus the admin's shared samples; admins see all. */
  private visible(r: MockReport, admin: boolean, username: string): boolean {
    return admin || r.uploadedBy === username || r.uploadedBy === 'admin';
  }

  private async handleReports(route: Route, role: Role, username: string, path: string, method: string, url: URL) {
    const admin = role === 'ADMIN';
    const parts = path.split('/'); // ['', 'api', 'reports', id?, 'analysis'?]
    const id = parts[3];
    if (path === '/api/reports/providers') return this.json(route, 200, this.providerList);
    if (path === '/api/reports' && method === 'GET') {
      this.reports.forEach((r) => this.tick(r));
      return this.json(route, 200, [...this.reports].filter((r) => this.visible(r, admin, username))
        // Like the backend: someone else's unfinished report (e.g. a failed sample) isn't listed.
        .filter((r) => r.uploadedBy === username || r.analysisStatus === 'COMPLETED')
        .sort((a, b) => b.uploadedAt.localeCompare(a.uploadedAt)).map((r) => this.reportSummary(r)));
    }
    if (path === '/api/reports' && method === 'POST' && this.limits.analysesLeft === 0) {
      return this.json(route, 429, { message: `You've used your ${this.limits.analysesPerDay} report analyses for today. Your allowance resets at midnight (Amsterdam time).` });
    }
    if (path === '/api/reports' && method === 'POST') {
      const body = route.request().postDataBuffer()?.toString('latin1') ?? '';
      const parts = [...body.matchAll(/name="file"; filename="([^"]+)"/g)].map((m) => m[1]);
      const filename = parts[0] ?? 'report.pdf';
      const provider = /name="provider"\r\n\r\n([^\r]+)/.exec(body)?.[1] ?? null;
      this.reportUploads.push({ filename, provider });
      this.reportUploadParts.push(parts);
      if (this.nextUploadError) {
        const e = this.nextUploadError;
        this.nextUploadError = null;
        return this.json(route, e.status, { message: e.message });
      }
      if (!parts.every((f) => /\.(pdf|png|jpe?g|webp|tiff?|gif|bmp|xlsx|xls|csv|docx|txt)$/i.test(f))) {
        return this.json(route, 415, { message: 'Unsupported file type. Upload a PDF, image (PNG/JPG), spreadsheet (XLSX/XLS/CSV), Word file or text file.' });
      }
      // Same bytes as an earlier upload → 409 pointing at the existing report (server uses SHA-256).
      const fileBodies = body.split(/name="file"; filename="[^"]+"/).slice(1).map((b) => b.slice(b.indexOf('\r\n\r\n') + 4).split('\r\n--')[0]);
      const key = fileBodies.join('|');
      const existing = this.uploadHashes.get(key);
      if (existing && this.reports.some((x) => x.id === existing)) {
        return this.json(route, 409, { message: 'This exact file was already uploaded.', existingId: existing });
      }
      const name = parts.length > 1 ? filename.replace(/\.[^.]+$/, '') + ` (+${parts.length - 1} pages).pdf` : filename;
      const r: MockReport = { id: uuid(), filename: name, uploadedAt: new Date().toISOString(), uploadedBy: username,
        analysisStatus: 'PENDING', provider: provider ?? 'gemini', analysis: null, errorMessage: null, fullTextIndexed: false };
      this.reports.push(r);
      this.uploadHashes.set(key, r.id);
      return this.json(route, 202, this.reportSummary(r));
    }
    if (id === 'compare') {
      const a = this.reports.find((r) => r.id === url.searchParams.get('a'));
      const b = this.reports.find((r) => r.id === url.searchParams.get('b'));
      if (!a || !b || !this.visible(a, admin, username) || !this.visible(b, admin, username)) return this.json(route, 404, { message: 'Report not found' });
      if (a.analysisStatus !== 'COMPLETED' || b.analysisStatus !== 'COMPLETED') return this.json(route, 409, { message: 'not finished analysis yet' });
      const c = JSON.parse(JSON.stringify(COMPARISON));
      c.a.reportId = a.id; c.a.filename = a.filename; c.b.reportId = b.id; c.b.filename = b.filename;
      return this.json(route, 200, c);
    }
    const r = this.reports.find((x) => x.id === id && this.visible(x, admin, username));
    if (!r) return this.json(route, 404, { message: 'Report not found' });
    const canManage = admin || r.uploadedBy === username;
    if (parts.length === 4 && method === 'GET') {
      this.tick(r);
      return this.json(route, 200, { report: this.reportSummary(r), analysis: r.analysisStatus === 'COMPLETED' ? r.analysis : null, canManage });
    }
    if (parts[4] === 'analysis' && method === 'POST') {
      if (!canManage) return this.json(route, 403, { message: 'Only the uploader or an admin can change this report' });
      this.reportReanalyses.push({ id: r.id, provider: url.searchParams.get('provider') });
      r.analysisStatus = 'PENDING';
      r.errorMessage = null;
      if (url.searchParams.get('provider')) r.provider = url.searchParams.get('provider')!;
      return this.json(route, 202, this.reportSummary(r));
    }
    if (parts.length === 4 && method === 'DELETE') {
      if (!canManage) return this.json(route, 403, { message: 'Only the uploader or an admin can change this report' });
      this.reports = this.reports.filter((x) => x.id !== r.id);
      this.reportDeletes.push(r.id);
      return route.fulfill({ status: 204 });
    }
    return this.json(route, 404, { message: `No mock for ${method} ${path}` });
  }
  answer: (q: ChatCall) => { answer: string; citations: any[] } = (q) => ({
    answer: `Mock answer to: ${q.question}`,
    citations: [
      { documentId: 'cite-doc', filename: 'northwind-fy26.pdf', chunkIndex: 0, chunkText: 'Current assets exceed current liabilities 1.6 times.' },
    ],
  });

  private conversation = 0;

  // ---- companies (official filings)
  companies = new Map<string, any>();
  companyImports: { lei: string; refresh: boolean }[] = [];
  /** Sign-up bodies as sent, and how many form tokens were handed out. */
  signupBodies: any[] = [];
  /** Upload limit the server reports (unset: an older server that doesn't send it). */
  maxUploadMb: number | undefined;
  formTokens = 0;
  directoryCalls: string[] = [];
  /** Next company import fails with this status and message. */
  nextImportError: { status: number; message: string } | null = null;
  importDelayMs = 0;

  // ---- companies of each user's own reports
  myCompanies = new Map<string, Map<string, any>>();
  filingLinks: { key: string; lei: string | null }[] = [];
  /** Next "add official filings" fails with this status and message. */
  nextLinkError: { status: number; message: string } | null = null;

  addMyCompany(which: 'northwind' | 'polder' = 'northwind', username = 'demo') {
    const v = which === 'northwind' ? myNorthwind() : myPolder();
    if (!this.myCompanies.has(username)) this.myCompanies.set(username, new Map());
    this.myCompanies.get(username)!.set(v.company.key, v);
    return v;
  }

  private async handleMine(route: Route, username: string, path: string, method: string) {
    const mine = this.myCompanies.get(username) ?? new Map<string, any>();
    if (path === '/api/companies/mine' && method === 'GET') {
      return this.json(route, 200, [...mine.values()].map((v) => v.company).sort((a, b) => a.name.localeCompare(b.name)));
    }
    const m = /^\/api\/companies\/mine\/([^/]+)(\/filings)?$/.exec(path);
    const v = m ? mine.get(decodeURIComponent(m[1])) : undefined;
    if (!m || !v) return this.json(route, 404, { message: 'No analysed reports of this company in your library.' });
    if (!m[2] && method === 'GET') return this.json(route, 200, v);
    if (m[2] && method === 'POST') {
      const lei = route.request().postDataJSON().lei;
      this.filingLinks.push({ key: v.company.key, lei });
      if (this.nextLinkError) {
        const e = this.nextLinkError;
        this.nextLinkError = null;
        return this.json(route, e.status, { message: e.message });
      }
      const year = { periodEnd: '2020-12-31', currency: 'EUR', figures: { REVENUE: 700e6, NET_INCOME: 50e6 }, ratios: { netMargin: 0.071 } };
      v.history = { ...v.history, years: [year, ...v.history.years], trends: { ...v.history.trends, yearsOfData: v.history.years.length + 1, firstYear: '2020-12-31' } };
      v.sources = [{ periodEnd: '2020-12-31', kind: 'FILING', reportId: null, filename: null, documentPeriodEnd: '2021-12-31',
        viewerUrl: 'https://filings.xbrl.org/viewer/northwind-2021.html', concepts: { REVENUE: 'ifrs-full:Revenue' } }, ...v.sources];
      v.filings = { lei, name: 'Northwind Industries NV', importedAt: '2026-11-27T10:00:00Z' };
      v.company = { ...v.company, linkedLei: lei, yearsOfData: v.company.yearsOfData + 1, firstYear: '2020-12-31' };
      return this.json(route, 200, v);
    }
    if (m[2] && method === 'DELETE') {
      this.filingLinks.push({ key: v.company.key, lei: null });
      Object.assign(v, myNorthwind());
      return this.json(route, 200, v);
    }
    return this.json(route, 404, { message: `No mock for ${method} ${path}` });
  }

  addCompany() {
    const v = northwindView();
    this.companies.set(v.company.lei, v);
    return v;
  }

  private async handleCompanies(route: Route, role: Role, path: string, method: string, url: URL) {
    if (path === '/api/companies' && method === 'GET') {
      return this.json(route, 200, [...this.companies.values()].map((v) => v.company));
    }
    if (path === '/api/companies/countries' && method === 'GET') {
      return this.json(route, 200, [{ code: 'DE', name: 'Germany' }, { code: 'NL', name: 'Netherlands' }]);
    }
    if (path === '/api/companies/directory' && method === 'GET') {
      this.directoryCalls.push(url.searchParams.get('country') ?? '');
      if (url.searchParams.get('country') === 'DE') return this.json(route, 503, { message: "The filings service (filings.xbrl.org) couldn't be reached. Please try again in a few minutes." });
      const named = [{ lei: NORTHWIND_LEI, name: 'Northwind Industries NV', lastPeriodEnd: '2024-12-31' }];
      for (let i = 1; i <= 69; i++) named.push({ lei: `724500DUTCHCO${String(i).padStart(7, '0')}`, name: `Dutch Company ${String(i).padStart(2, '0')} NV`, lastPeriodEnd: i % 10 === 0 ? null as any : '2024-12-31' });
      named.push({ lei: '724500POLDERBANK00004', name: 'Polder Bank NV', lastPeriodEnd: '2025-12-31' });
      return this.json(route, 200, named.sort((a, b) => a.name.localeCompare(b.name)).map((c) => ({ ...c, country: 'NL', imported: this.companies.has(c.lei) })));
    }
    if (path === '/api/companies/search' && method === 'GET') {
      const q = (url.searchParams.get('q') ?? '').toLowerCase();
      const all = [{ lei: NORTHWIND_LEI, name: 'Northwind Industries NV' }, { lei: RIVERSIDE_LEI, name: 'Riverside Holding SE' }, { lei: '724500NORTHWINDLOG003', name: 'Northwind Logistics AB' }];
      return this.json(route, 200, all.filter((h) => h.name.toLowerCase().includes(q)).map((h) => ({ ...h, imported: this.companies.has(h.lei) })));
    }
    const m = /^\/api\/companies\/([^/]+)(\/import)?$/.exec(path);
    if (!m) return this.json(route, 404, { message: `No mock for ${method} ${path}` });
    const lei = decodeURIComponent(m[1]);
    if (m[2] && method === 'POST') {
      const refresh = url.searchParams.get('refresh') === 'true';
      this.companyImports.push({ lei, refresh });
      if (this.importDelayMs) await new Promise((r) => setTimeout(r, this.importDelayMs));
      if (this.nextImportError) {
        const e = this.nextImportError;
        this.nextImportError = null;
        return this.json(route, e.status, { message: e.message });
      }
      if (lei === RIVERSIDE_LEI) return this.json(route, 404, { message: 'No annual filings were found for this company.' });
      const v = this.companies.get(lei) ?? this.addCompany();
      return this.json(route, 200, v);
    }
    const v = this.companies.get(lei);
    return v ? this.json(route, 200, v) : this.json(route, 404, { message: 'Company not imported yet' });
  }

  async install(page: Page) {
    // Keep tests offline-safe: the web font is cosmetic.
    await page.route(/fonts\.(googleapis|gstatic)\.com/, (r) => r.fulfill({ status: 200, body: '' }));
    await page.route('**/api/**', (route) => this.handle(route));
  }

  private take(key: keyof MockApi['failNext']): number | undefined {
    const s = this.failNext[key];
    delete this.failNext[key];
    return s;
  }

  private json(route: Route, status: number, body?: unknown) {
    return route.fulfill({
      status,
      contentType: 'application/json',
      body: body === undefined ? '' : JSON.stringify(body),
    });
  }

  private role(route: Route): Role | null {
    const auth = route.request().headers()['authorization'] ?? '';
    const m = /^Bearer mock-(ADMIN|USER)(-[a-z0-9._-]+)?$/.exec(auth);
    return (m?.[1] as Role) ?? null;
  }

  /** Signed-up users carry their name in the mock token; the seeded ones are admin and demo. */
  private userOf(route: Route, role: Role): string {
    const m = /^Bearer mock-(?:ADMIN|USER)-([a-z0-9._-]+)$/.exec(route.request().headers()['authorization'] ?? '');
    return m ? m[1] : role === 'ADMIN' ? 'admin' : 'demo';
  }

  private async handle(route: Route) {
    const req = route.request();
    const url = new URL(req.url());
    const path = url.pathname;
    const method = req.method();

    if (path === '/api/auth/login' && method === 'POST') {
      const forced = this.take('login');
      if (forced) return this.json(route, forced, { message: 'error' });
      const { username, password } = req.postDataJSON() ?? {};
      const signedUpPassword = this.signedUp.get(String(username).toLowerCase());
      if (signedUpPassword !== undefined) {
        if (signedUpPassword !== password) return this.json(route, 401, { message: 'Invalid username or password' });
        const name = String(username).toLowerCase();
        return this.json(route, 200, { token: `mock-USER-${name}`, role: 'USER', username: name });
      }
      const user = USERS[username as Username];
      if (!user || user.password !== password) return this.json(route, 401, { message: 'Invalid username or password' });
      return this.json(route, 200, { token: `mock-${user.role}`, role: user.role });
    }

    if (path === '/api/auth/config' && method === 'GET') {
      return this.json(route, 200, { publicMode: this.publicMode, signupEnabled: this.signupEnabled, minPasswordLength: 10, ...(this.maxUploadMb ? { maxUploadMb: this.maxUploadMb } : {}) });
    }
    if (path === '/api/auth/signup-form' && method === 'GET') {
      if (!this.signupEnabled) return this.json(route, 404, { message: 'Sign-up is not enabled on this server' });
      return this.json(route, 200, { token: `form-${++this.formTokens}` });
    }
    if (path === '/api/auth/signup' && method === 'POST') {
      if (!this.signupEnabled) return this.json(route, 404, { message: 'Sign-up is not enabled on this server' });
      const sent = route.request().postDataJSON();
      this.signupBodies.push(sent);
      if (sent.website) return this.json(route, 400, { message: "Sign-up couldn't be completed. Please reload the page and try again." });
      if (!/^form-\d+$/.test(String(sent.formToken ?? ''))) return this.json(route, 400, { message: "Sign-up couldn't be completed. Please reload the page and try again." });
      const { username, password, acceptedTerms } = req.postDataJSON() ?? {};
      const name = String(username ?? '').trim().toLowerCase();
      if (!acceptedTerms) return this.json(route, 400, { message: 'Please confirm that you have read how RedFlag Radar works.' });
      if (!/^[a-z0-9][a-z0-9._-]{2,29}$/.test(name)) return this.json(route, 400, { message: 'Choose a username of 3–30 characters.' });
      if (name === 'admin' || name === 'demo' || this.signedUp.has(name)) return this.json(route, 409, { message: 'That username is taken. Please choose another.' });
      if (String(password ?? '').length < 10) return this.json(route, 400, { message: 'Use a password of at least 10 characters.' });
      if (String(password).toLowerCase().includes(name)) return this.json(route, 400, { message: 'That password is too easy to guess. Try a short sentence or a mix of words and numbers.' });
      this.signedUp.set(name, password);
      return this.json(route, 201, { token: `mock-USER-${name}`, role: 'USER', username: name });
    }

    const role = this.role(route);
    if (!role) return this.json(route, 401);
    const username = this.userOf(route, role);
    if (path === '/api/limits' && method === 'GET') {
      return this.json(route, 200, role === 'ADMIN' ? { analysesLeft: -1, analysesPerDay: -1, questionsLeft: -1, questionsPerDay: -1 } : this.limits);
    }
    if (path === '/api/account' && method === 'DELETE') {
      if (role === 'ADMIN') return this.json(route, 403, { message: "The admin account can't be deleted from the app." });
      this.reports = this.reports.filter((r) => r.uploadedBy !== username);
      this.signedUp.delete(username);
      this.deletedAccounts.push(username);
      return route.fulfill({ status: 204 });
    }
    if (path.startsWith('/api/planning/health-check')) {
      return this.handlePlanning(route, username as Username, path, method);
    }
    if (path.startsWith('/api/companies/mine')) {
      return this.handleMine(route, username, path, method);
    }
    if (path.startsWith('/api/companies')) {
      return this.handleCompanies(route, role, path, method, url);
    }
    if (path.startsWith('/api/reports')) {
      return this.handleReports(route, role, username, path, method, url);
    }

    if (path === '/api/chat' && method === 'POST') {
      const body = req.postDataJSON();
      const call: ChatCall = {
        question: body.question,
        conversationId: body.conversationId ?? null,
        documentId: body.documentId ?? null,
      };
      this.chatCalls.push(call);
      if (!call.documentId) return this.json(route, 400, { message: 'documentId is required' });
      const target = this.reports.find((x) => x.id === call.documentId);
      if (!target) return this.json(route, 404, { message: 'Report not found' });
      if (!target.fullTextIndexed && target.analysisStatus !== 'COMPLETED') return this.json(route, 409, { message: 'Report is not ready for questions yet' });
      if (this.nextChatError) {
        const e = this.nextChatError;
        this.nextChatError = null;
        return this.json(route, e.status, { message: e.message });
      }
      if (this.chatDelayMs) await new Promise((r) => setTimeout(r, this.chatDelayMs));
      const f = this.take('chat');
      if (f) return this.json(route, f, { message: 'error' });
      const conversationId = call.conversationId ?? `conv-${++this.conversation}`;
      const { answer, citations } = this.answer(call);
      return this.json(route, 200, { conversationId, messageId: uuid(), answer, citations });
    }

    const fb = /^\/api\/chat\/([^/]+)\/feedback$/.exec(path);
    if (fb && method === 'POST') {
      const f = this.take('feedback');
      if (f) return this.json(route, f);
      this.feedbackCalls.push({ messageId: fb[1], rating: req.postDataJSON().rating });
      return route.fulfill({ status: 200 });
    }

    return this.json(route, 404, { message: `No mock for ${method} ${path}` });
  }
}

export async function login(page: Page, username: Username) {
  await page.goto('/login');
  await page.getByLabel('Username').fill(username);
  await page.getByLabel('Password').fill(USERS[username].password);
  await page.getByRole('button', { name: 'Sign in' }).click();
  await page.waitForURL('**/reports');
}

/** Seeds one analysed report, logs in, and opens its full-screen chat from the analysis page. */
export async function openChat(page: Page, api: MockApi, username: Username = 'demo', filename = 'northwind-fy26.pdf') {
  const r = api.addReport(filename);
  await login(page, username);
  await page.goto(`/reports/${r.id}`);
  await page.getByRole('link', { name: 'Open full screen' }).click();
  await page.waitForURL(`**/reports/${r.id}/chat`);
  await page.getByText(`Asking about ${filename}`).waitFor();
  return r;
}

export const test = base.extend<{ api: MockApi }>({
  api: async ({ page }, use) => {
    const api = new MockApi();
    await api.install(page);
    await use(api);
  },
});

export { expect } from '@playwright/test';
