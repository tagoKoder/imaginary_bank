import { CommonModule } from '@angular/common';
import { Component, OnDestroy, OnInit } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, Router } from '@angular/router';
import { firstValueFrom } from 'rxjs';
import { AccountsApi, AccountItemDto, StatementItemDto } from '../../../api/bff';
import { CardModule } from 'primeng/card';
import { ButtonModule } from 'primeng/button';
import { TableModule } from 'primeng/table';
import { TagModule } from 'primeng/tag';

@Component({
  standalone: true,
  selector: 'app-account-statement',
  imports: [CommonModule, FormsModule, CardModule, ButtonModule, TableModule, TagModule],
  templateUrl: './statement.html',
  styleUrls: ['./statement.scss']
})
export class Statement implements OnInit, OnDestroy {
  private requestId = 0;
  private destroyed = false;

  accountId = '';
  account: AccountItemDto | null = null;
  loading = true;
  errorMessage = '';
  items: StatementItemDto[] = [];
  page = 1;
  readonly pageSize = 20;
  total: number | null = null;
  hasNextPage = false;
  includeCounterparty = true;
  fromDate = '';
  toDate = '';

  constructor(
    private readonly accountsApi: AccountsApi,
    private readonly route: ActivatedRoute,
    private readonly router: Router
  ) {
    const now = new Date();
    const start = new Date(now);
    start.setDate(start.getDate() - 30);
    this.fromDate = this.localDateString(start);
    this.toDate = this.localDateString(now);
  }

  async ngOnInit(): Promise<void> {
    const id = this.route.snapshot.paramMap.get('id') ?? '';
    if (!/^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(id)) {
      this.loading = false;
      this.errorMessage = 'Identificador de cuenta inválido.';
      return;
    }
    this.accountId = id;
    try {
      // La lista proviene de la sesión; no confundirla con la autorización del backend.
      const overview = await firstValueFrom(this.accountsApi.getAccountsOverview());
      if (this.destroyed) return;
      this.account = overview.accounts.find(a => a.id === id) ?? null;
      if (!this.account) {
        this.errorMessage = 'Esta cuenta no está disponible en tu sesión.';
        this.loading = false;
        return;
      }
      await this.loadStatement();
    } catch {
      if (this.destroyed) return;
      this.loading = false;
      this.errorMessage = 'No se pudieron consultar tus cuentas.';
    }
  }

  ngOnDestroy(): void {
    this.destroyed = true;
    ++this.requestId;
  }

  private localDateString(value: Date): string {
    const y = value.getFullYear();
    const m = String(value.getMonth() + 1).padStart(2, '0');
    const d = String(value.getDate()).padStart(2, '0');
    return `${y}-${m}-${d}`;
  }

  private getRange(): { from: string; to: string } | null {
    if (!/^\d{4}-\d{2}-\d{2}$/.test(this.fromDate) || !/^\d{4}-\d{2}-\d{2}$/.test(this.toDate)) return null;
    const start = new Date(`${this.fromDate}T00:00:00`);
    const endExclusive = new Date(`${this.toDate}T00:00:00`);
    if (!Number.isFinite(start.getTime()) || !Number.isFinite(endExclusive.getTime()) || start > endExclusive) return null;
    endExclusive.setDate(endExclusive.getDate() + 1);
    return { from: start.toISOString(), to: endExclusive.toISOString() };
  }

  async applyFilters(): Promise<void> {
    this.page = 1;
    await this.loadStatement();
  }

  async loadStatement(): Promise<void> {
    if (!this.accountId || !this.account) return;
    const range = this.getRange();
    if (!range) {
      this.errorMessage = 'El rango de fechas no es válido.';
      return;
    }

    const id = ++this.requestId;
    this.loading = true;
    this.errorMessage = '';
    try {
      const response = await firstValueFrom(this.accountsApi.getAccountStatement({
        id: this.accountId,
        from: range.from,
        to: range.to,
        page: this.page,
        size: this.pageSize,
        includeCounterparty: this.includeCounterparty
      }));
      if (this.destroyed || id !== this.requestId) return;
      this.items = response.items ?? [];
      this.total = response.total ?? null;
      this.hasNextPage = this.total !== null
        ? this.page * this.pageSize < this.total
        : this.items.length === this.pageSize;
      // Sin total, solo podemos inferir que *podría* existir otra página.
      if (this.page > 1 && this.items.length === 0) {
        this.page--;
        this.hasNextPage = false;
        this.errorMessage = 'No hay más movimientos en ese rango. Vuelve a pulsar Consultar para recuperar la página anterior.';
      }
    } catch {
      if (this.destroyed || id !== this.requestId) return;
      this.errorMessage = 'No se pudieron cargar los movimientos.';
      this.hasNextPage = false;
    } finally {
      if (!this.destroyed && id === this.requestId) this.loading = false;
    }
  }

  async nextPage(): Promise<void> {
    if (this.loading || !this.hasNextPage) return;
    this.page++;
    await this.loadStatement();
  }

  async previousPage(): Promise<void> {
    if (this.loading || this.page <= 1) return;
    this.page--;
    await this.loadStatement();
  }

  goBack(): void {
    void this.router.navigate(['/home']);
  }

  maskAccountNumber(value?: string | null): string {
    return value ? `••••${value.slice(-4)}` : 'No disponible';
  }

  formatMoney(value: string, currency: string): string {
    const parsed = Number(value);
    if (!Number.isFinite(parsed)) return `${value} ${currency}`;
    try { return new Intl.NumberFormat('es-EC', { style: 'currency', currency }).format(parsed); }
    catch { return `${value} ${currency}`; }
  }
}
