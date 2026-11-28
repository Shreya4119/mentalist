import { Component, OnInit, computed, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { serverMessage } from '../core/hosting.service';
import { CompaniesService, MyCompanySummary, yearLabel } from './companies.service';

/** The companies of the reports you've analysed, with their multi-year trends. */
@Component({
  selector: 'app-companies-page',
  imports: [FormsModule, RouterLink],
  templateUrl: './companies-page.html',
  styleUrl: './companies.css',
})
export class CompaniesPage implements OnInit {
  private readonly companies = inject(CompaniesService);

  readonly list = signal<MyCompanySummary[]>([]);
  readonly loading = signal(true);
  readonly error = signal<string | null>(null);
  readonly filter = signal('');
  readonly filtered = computed(() => {
    const words = this.filter().toLowerCase().split(/\s+/).filter(Boolean);
    return words.length ? this.list().filter((c) => words.every((w) => c.name.toLowerCase().includes(w))) : this.list();
  });

  ngOnInit(): void {
    this.companies.mine().subscribe({
      next: (list) => {
        this.list.set(list);
        this.loading.set(false);
      },
      error: (err) => {
        this.loading.set(false);
        this.error.set(serverMessage(err) ?? 'Your companies could not be loaded.');
      },
    });
  }

  years(c: MyCompanySummary): string {
    if (!c.firstYear || !c.lastYear) return 'No years read yet';
    const a = yearLabel(c.firstYear);
    const b = yearLabel(c.lastYear);
    return a === b ? a : `${a} – ${b}`;
  }
}
