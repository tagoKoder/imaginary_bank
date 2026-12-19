import { AsyncPipe, CommonModule } from '@angular/common';
import { Component, OnDestroy, OnInit } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Router } from '@angular/router';
import { BehaviorSubject, catchError, firstValueFrom, Observable, of, shareReplay, switchMap, tap } from 'rxjs';

import { CardModule } from 'primeng/card';
import { ButtonModule } from 'primeng/button';
import { TableModule } from 'primeng/table';
import { CarouselModule } from 'primeng/carousel';
import { TagModule } from 'primeng/tag';
import { ToastModule } from 'primeng/toast';
import { SkeletonModule } from 'primeng/skeleton';
import { MessageService } from 'primeng/api';

import { AuthService } from '../../core/auth/auth.service';
import { AccountsApi, AccountsOverviewResponseDto, AccountItemDto, StatementItemDto } from '../../api/bff';
import { RegistrationLinkService } from '../../core/auth/registration-link.service';
import { RouterLink } from '@angular/router';

type RecentTx = {
  journalId: string;
  bookedAt: string;
  direction: 'credit' | 'debit';
  kind: string;
  amount: string;
  currency: string;
  memo: string | null;
  counterparty: string | null;
};

@Component({
  standalone: true,
  selector: 'app-home-page',
  imports: [
    CommonModule, AsyncPipe, FormsModule, CardModule, ButtonModule,
    TableModule, CarouselModule, TagModule, ToastModule, SkeletonModule, RouterLink
  ],
  templateUrl: './home.html',
  styleUrls: ['./home.scss']
})
export class Home implements OnInit, OnDestroy {
  readonly session$: ReturnType<AuthService['getSession']>;
  readonly accounts$: Observable<AccountsOverviewResponseDto>;

  private readonly refreshAccountsSubject = new BehaviorSubject<void>(undefined);
  private statementRequestId = 0;
  private destroyed = false;

  accountsCache: AccountItemDto[] = [];
  selectedAccountId: string | null = null;
  carouselIndex = 0;
  loadingStatement = false;
  statementError = '';
  recentTx: RecentTx[] = [];

  constructor(
    private readonly auth: AuthService,
    private readonly accountsApi: AccountsApi,
    private readonly router: Router,
    private readonly messages: MessageService,
    private readonly registrationLink: RegistrationLinkService,
  ) {

  this.session$ = this.auth.getSession();

  this.accounts$ = this.session$.pipe(
    switchMap(session => {
      // Una identidad OIDC puede existir sin tener cliente bancario.
      // No consultar Accounts mientras no exista customer_id.
      if (!session?.customer_id) {
        this.accountsCache = [];
        this.selectedAccountId = null;
        this.recentTx = [];
        this.carouselIndex = 0;

        return of({
          accounts: []
        } as AccountsOverviewResponseDto);
      }

      return this.refreshAccountsSubject.pipe(
        switchMap(() =>
          this.accountsApi.getAccountsOverview().pipe(
            catchError(() => {
              this.messages.add({
                severity: 'error',
                summary: 'Cuentas',
                detail: 'No se pudieron cargar las cuentas.'
              });

              return of({
                accounts: []
              } as AccountsOverviewResponseDto);
            })
          )
        )
      );
    }),

    tap(response => {
      const previousSelected = this.selectedAccountId;

      this.accountsCache = response.accounts ?? [];

      const selectedStillExists = this.accountsCache.some(
        account => account.id === previousSelected
      );

      const selected = selectedStillExists
        ? previousSelected
        : (this.accountsCache[0]?.id ?? null);

      this.selectedAccountId = selected;

      this.carouselIndex = Math.max(
        0,
        this.accountsCache.findIndex(
          account => account.id === selected
        )
      );

      if (selected && selected !== previousSelected) {
        void this.loadRecentStatement(selected);
      } else if (!selected) {
        ++this.statementRequestId;
        this.recentTx = [];
      }
    }),

    shareReplay({
      bufferSize: 1,
      refCount: true
    })
  );

  }


async ngOnInit(): Promise<void> {
  const session = await firstValueFrom(
    this.auth.getSession()
  );

  if (!session || session.customer_id) {
    return;
  }

  try {
    await this.registrationLink.linkCurrentRegistration();

    // La vinculación no crea customer_id todavía.
    // Ahora corresponde completar la activación bancaria.
    this.messages.add({
      severity: 'success',
      summary: 'Identidad vinculada',
      detail:
        'Tu registro fue asociado con tu identidad. ' +
        'Ya puedes continuar con la activación bancaria.'
    });

  } catch {
    this.messages.add({
      severity: 'warn',
      summary: 'Activación pendiente',
      detail:
        'No se pudo vincular automáticamente el registro. ' +
        'Comprueba que el registro siga vigente.'
    });
  }
}


  ngOnDestroy(): void {
    this.destroyed = true;
    ++this.statementRequestId;
  }

  async logout(): Promise<void> {
    try {
      await this.auth.logout();
    } catch {
      this.messages.add({ severity: 'error', summary: 'Sesión', detail: 'No se pudo cerrar la sesión de forma segura.' });
    }
  }

  refreshDashboard(): void {
    this.refreshAccountsSubject.next();
    if (this.selectedAccountId) void this.loadRecentStatement(this.selectedAccountId);
  }

  onCarouselPage(event: { page?: number }): void {
    const index = event?.page ?? 0;
    const account = this.accountsCache[index];
    if (!account || account.id === this.selectedAccountId) return;
    this.carouselIndex = index;
    this.selectAccount(account.id);
  }

  onSelectAccountChange(): void {
    const selected = this.selectedAccountId;
    const index = this.accountsCache.findIndex(a => a.id === selected);
    if (index === -1 || !selected) return;
    this.carouselIndex = index;
    void this.loadRecentStatement(selected);
  }

  prevAccount(): void {
    this.changeAccountBy(-1);
  }

  nextAccount(): void {
    this.changeAccountBy(1);
  }

  private changeAccountBy(delta: number): void {
    if (!this.accountsCache.length) return;
    this.carouselIndex = (this.carouselIndex + delta + this.accountsCache.length) % this.accountsCache.length;
    this.selectAccount(this.accountsCache[this.carouselIndex].id);
  }

  private selectAccount(id: string): void {
    this.selectedAccountId = id;
    void this.loadRecentStatement(id);
  }

  openTransfer(): void {
    void this.router.navigate(['/transfer'], {
      queryParams: this.selectedAccountId ? { from: this.selectedAccountId } : {}
    });
  }

  openProfile(): void {
    void this.router.navigate(['/profile']);
  }

  openAccountLimits(): void {
    if (!this.selectedAccountId) return;
    void this.router.navigate(['/accounts', this.selectedAccountId, 'limits']);
  }

  openStatement(): void {
    if (!this.selectedAccountId) return;
    void this.router.navigate(['/accounts', this.selectedAccountId, 'statement']);
  }

  private async loadRecentStatement(accountId: string): Promise<void> {
    const requestId = ++this.statementRequestId;
    this.loadingStatement = true;
    this.statementError = '';
    try {
      const to = new Date();
      const from = new Date(to);
      from.setDate(from.getDate() - 30);
      const response = await firstValueFrom(this.accountsApi.getAccountStatement({
        id: accountId,
        from: from.toISOString(),
        to: to.toISOString(),
        page: 1,
        size: 8,
        includeCounterparty: true
      }));
      if (this.destroyed || requestId !== this.statementRequestId || this.selectedAccountId !== accountId) return;
      this.recentTx = (response.items ?? []).map(item => this.toRecentTransaction(item));
    } catch {
      if (this.destroyed || requestId !== this.statementRequestId) return;
      this.recentTx = [];
      this.statementError = 'No se pudieron cargar los movimientos recientes.';
    } finally {
      if (!this.destroyed && requestId === this.statementRequestId) this.loadingStatement = false;
    }
  }

  private toRecentTransaction(item: StatementItemDto): RecentTx {
    return {
      journalId: item.journal_id,
      bookedAt: item.booked_at,
      direction: item.direction === 'credit' ? 'credit' : 'debit',
      kind: item.kind,
      amount: item.amount,
      currency: item.currency,
      memo: item.memo ?? null,
      counterparty: item.counterparty?.display_name ?? null
    };
  }

  maskAccountNumber(accountNumber?: string | null): string {
    if (!accountNumber) return 'No disponible';
    return `••••${accountNumber.slice(-4)}`;
  }

  maskId(value?: string | null): string {
    if (!value) return '-';
    return value.length <= 10 ? value : `${value.slice(0, 6)}…${value.slice(-4)}`;
  }

  // Solo para presentación: los valores siguen siendo strings exactos en los DTO y peticiones.
  formatMoney(value: string | null | undefined, currency: string): string {
    if (value === null || value === undefined) return '—';
    const parsed = Number(value);
    if (!Number.isFinite(parsed)) return `${value} ${currency}`;
    try {
      return new Intl.NumberFormat('es-EC', { style: 'currency', currency: currency || 'USD' }).format(parsed);
    } catch {
      return `${value} ${currency}`;
    }
  }
}
