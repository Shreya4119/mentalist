import AxeBuilder from '@axe-core/playwright';
import { expect, login, test } from './fixtures/mock-api';
import { NORTHWIND_LEI } from './fixtures/company-fixtures';

test.describe('Companies (from your own reports)', () => {
  test('COMP-01 with no analysed reports, the page explains how companies appear', async ({ page, api }) => {
    await login(page, 'demo');
    await page.locator('nav.topbar').getByRole('link', { name: 'Companies' }).click();
    await expect(page.getByRole('heading', { name: 'Companies', level: 1 })).toBeVisible();
    await expect(page.getByRole('heading', { name: 'No companies yet' })).toBeVisible();
    await page.getByRole('link', { name: 'Financial reports' }).last().click();
    await page.waitForURL('**/reports');
    // No search of outside data any more: only your own companies.
    await page.goto('/companies');
    await expect(page.getByLabel('Company name')).toHaveCount(0);
    await expect(page.getByLabel('Country', { exact: true })).toHaveCount(0);
  });

  test('COMP-02 only your own companies are listed, with years and number of reports', async ({ page, api }) => {
    api.addMyCompany('northwind', 'demo');
    api.addMyCompany('polder', 'admin'); // someone else's
    await login(page, 'demo');
    await page.goto('/companies');
    const list = page.getByRole('list', { name: 'Your companies' });
    await expect(list.getByRole('listitem')).toHaveCount(1);
    await expect(list).toContainText('Northwind Industries NV');
    await expect(list).toContainText('2021 – 2024 · 4 years · 3 reports');
    await expect(page.getByText('Polder Bank NV')).toHaveCount(0);
  });

  test('COMP-03 a company page shows trends, scores and which report every year came from', async ({ page, api }) => {
    api.addMyCompany();
    await login(page, 'demo');
    await page.goto('/companies');
    await page.getByRole('link', { name: /Northwind Industries NV/ }).click();
    await page.waitForURL('**/companies/northwind-industries');
    await expect(page.getByText('4 years of figures from 3 reports you analysed')).toBeVisible();
    await expect(page.getByTestId('revenue-cagr')).toHaveText('14.5%');
    await expect(page.getByTestId('piotroski-score')).toHaveText('8');
    await expect(page.getByTestId('altman-z')).toHaveText('3.96');
    await expect(page.getByTestId('beneish-m')).toHaveText('-2.49');
    await expect(page.getByText('Customers are paying more slowly')).toBeVisible();
    await expect(page.getByRole('link', { name: 'northwind-fy2024.pdf' })).toHaveAttribute('href', '/reports/report-2024');
    await expect(page.getByText('(prior-year figures shown in that report)')).toHaveCount(1); // 2021 from the 2022 report
    await expect(page.getByText(/not investment advice/)).toBeVisible();
  });

  test('COMP-04 official filings are opt-in: find, confirm, add earlier years, and remove again', async ({ page, api }) => {
    api.addMyCompany();
    await login(page, 'demo');
    await page.goto('/companies/northwind-industries');
    await expect(page.getByText('This is optional and counts as one company import.', { exact: false })).toBeVisible();
    expect(api.filingLinks).toEqual([]);
    await page.getByRole('button', { name: 'Fetch more years from official filings' }).click();
    await expect(page.getByText('Is this the company?')).toBeVisible(); // one clear match by name
    await page.getByRole('button', { name: 'Use the filings of Northwind Industries NV' }).click();
    await expect(page.getByText('5 years of figures from 3 reports you analysed and the official filings')).toBeVisible();
    expect(api.filingLinks).toEqual([{ key: 'northwind-industries', lei: NORTHWIND_LEI }]);
    await expect(page.getByRole('link', { name: 'official annual filing 2021' })).toHaveAttribute('href', /filings\.xbrl\.org/);
    await page.getByRole('button', { name: 'Remove official filings' }).click();
    await expect(page.getByText('4 years of figures from 3 reports you analysed')).toBeVisible();
    await expect(page.getByRole('button', { name: 'Fetch more years from official filings' })).toBeVisible();
  });

  test('COMP-05 problems with the official filings are explained', async ({ page, api }) => {
    api.addMyCompany();
    api.addMyCompany('polder');
    await login(page, 'demo');
    await page.goto('/companies/polder-bank');
    await expect(page.getByText('Trends need at least two years.', { exact: false })).toBeVisible();
    await page.getByRole('button', { name: 'Fetch more years from official filings' }).click();
    await expect(page.getByText('No listed company with this name was found', { exact: false })).toBeVisible();
    await page.getByRole('button', { name: 'Close' }).click();

    await page.goto('/companies/northwind-industries');
    api.nextLinkError = { status: 429, message: "You've used your 5 company imports for today." };
    await page.getByRole('button', { name: 'Fetch more years from official filings' }).click();
    await page.getByRole('button', { name: 'Use the filings of Northwind Industries NV' }).click();
    await expect(page.getByRole('alert')).toHaveText("You've used your 5 company imports for today.");
    await page.goto('/companies/unknown-company');
    await expect(page.getByRole('alert')).toHaveText('No analysed reports of this company in your library.');
  });

  test('COMP-06 with many companies, a filter finds one by name', async ({ page, api }) => {
    api.addMyCompany();
    const base = api.myCompanies.get('demo')!.get('northwind-industries');
    for (let i = 1; i <= 7; i++) {
      const v = JSON.parse(JSON.stringify(base));
      v.company = { ...v.company, key: `company-${i}`, name: `Company ${i} AG` };
      api.myCompanies.get('demo')!.set(v.company.key, v);
    }
    await login(page, 'demo');
    await page.goto('/companies');
    const list = page.getByRole('list', { name: 'Your companies' });
    await expect(list.getByRole('listitem')).toHaveCount(8);
    await page.getByLabel('Find a company').fill('northwind');
    await expect(list.getByRole('listitem')).toHaveCount(1);
    await page.getByLabel('Find a company').fill('zzz');
    await expect(page.getByText('No company matches “zzz”.')).toBeVisible();
  });

  test('COMP-07 company pages pass an automated accessibility check', async ({ page, api }) => {
    api.addMyCompany();
    await login(page, 'demo');
    await page.goto('/companies/northwind-industries');
    await expect(page.getByTestId('piotroski-score')).toBeVisible();
    const detail = await new AxeBuilder({ page }).withTags(['wcag2a', 'wcag2aa']).analyze();
    expect(detail.violations.flatMap((v) => v.nodes.map((n) => v.id + ' ' + n.target.join(' ')))).toEqual([]);
    await page.goto('/companies');
    await expect(page.getByRole('link', { name: /Northwind/ })).toBeVisible();
    const list = await new AxeBuilder({ page }).withTags(['wcag2a', 'wcag2aa']).analyze();
    expect(list.violations.flatMap((v) => v.nodes.map((n) => v.id + ' ' + n.target.join(' ')))).toEqual([]);
  });
});
