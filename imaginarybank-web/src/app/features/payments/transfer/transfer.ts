import { CommonModule } from '@angular/common';
import { Component, DestroyRef, OnInit, inject } from '@angular/core';
import { FormControl, FormGroup, ReactiveFormsModule, Validators } from '@angular/forms';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { HttpErrorResponse } from '@angular/common/http';
import { firstValueFrom } from 'rxjs';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { CardModule } from 'primeng/card';
import { ButtonModule } from 'primeng/button';
import { InputTextModule } from 'primeng/inputtext';
import { AccountsApi, PaymentsApi, AccountItemDto, AccountLookupItemDto } from '../../../api/bff';
import { CsrfService } from '../../../core/security/csrf.service';
import { IdempotencyKeyService } from '../../../core/security/idempotency.service';

type TransferPayload = {
  source_account: string;
  destination_account: string;
  currency: string;
  amount: string;
  memo: string | null;
};

@Component({
  standalone: true,
  selector: 'app-transfer',
  imports: [CommonModule, ReactiveFormsModule, RouterLink, CardModule, ButtonModule, InputTextModule],
  templateUrl: './transfer.html',
  styleUrls: ['./transfer.scss']
})
export class Transfer implements OnInit {
  private readonly destroyRef = inject(DestroyRef);
  accounts: AccountItemDto[] = [];
  recipient: AccountLookupItemDto | null = null;
  private validatedNumber: string | null = null;
  private lookupRevision = 0;
  private pendingPayload: TransferPayload | null = null;
  private pendingKey: string | null = null;

  loadingAccounts = false;
  lookingUp = false;
  sending = false;
  review = false;
  uncertain = false;
  errorMessage = '';
  successMessage = '';

  readonly form = new FormGroup({
    source: new FormControl('', { nonNullable: true, validators: [Validators.required] }),
    destination: new FormControl('', { nonNullable: true, validators: [Validators.required, Validators.pattern(/^\d{1,12}$/)] }),
    amount: new FormControl('', { nonNullable: true, validators: [Validators.required, Validators.pattern(/^(0|[1-9][0-9]{0,13})(\.[0-9]{1,6})?$/)] }),
    memo: new FormControl('', { nonNullable: true, validators: [Validators.maxLength(200)] })
  });

  constructor(
    private readonly accountsApi: AccountsApi,
    private readonly paymentsApi: PaymentsApi,
    private readonly csrf: CsrfService,
    private readonly idempotency: IdempotencyKeyService,
    private readonly route: ActivatedRoute,
    private readonly router: Router
  ) {}

  ngOnInit(): void {
    this.form.controls.destination.valueChanges.pipe(takeUntilDestroyed(this.destroyRef)).subscribe(() => {
      this.lookupRevision++;
      this.recipient = null;
      this.validatedNumber = null;
      this.review = false;
    });
    this.form.controls.source.valueChanges.pipe(takeUntilDestroyed(this.destroyRef)).subscribe(() => {
      this.review = false;
    });
    this.form.controls.amount.valueChanges.pipe(takeUntilDestroyed(this.destroyRef)).subscribe(() => {
      this.review = false;
    });
    this.form.controls.memo.valueChanges.pipe(takeUntilDestroyed(this.destroyRef)).subscribe(() => {
      this.review = false;
    });
    void this.loadAccounts();
  }

  async loadAccounts(): Promise<void> {
    this.loadingAccounts = true;
    this.errorMessage = '';
    try {
      const res = await firstValueFrom(this.accountsApi.getAccountsOverview());
      this.accounts = res.accounts ?? [];
      const preferred = this.route.snapshot.queryParamMap.get('from');
      const account = this.accounts.find(a => a.id === preferred) ?? this.accounts[0];
      if (account) this.form.controls.source.setValue(account.id);
    } catch {
      this.errorMessage = 'No se pudieron cargar las cuentas.';
    } finally {
      this.loadingAccounts = false;
    }
  }

  get sourceAccount(): AccountItemDto | null {
    return this.accounts.find(a => a.id === this.form.controls.source.value) ?? null;
  }

  async lookupDestination(): Promise<void> {
    if (this.form.disabled || this.uncertain || this.sending) return;
    const accountNumber = this.form.controls.destination.value.trim();
    this.recipient = null;
    this.validatedNumber = null;
    this.review = false;
    this.errorMessage = '';
    if (!/^\d{1,12}$/.test(accountNumber)) {
      this.errorMessage = 'Ingresa entre 1 y 12 dígitos; no elimines ceros iniciales.';
      return;
    }
    const revision = ++this.lookupRevision;
    this.lookingUp = true;
    try {
      const res = await firstValueFrom(this.accountsApi.lookupAccountByNumber({accountNumber}));
      if (revision !== this.lookupRevision || this.form.controls.destination.value.trim() !== accountNumber) return;
      if (res.account.status.toLowerCase() !== 'active') {
        this.errorMessage = 'La cuenta destinataria no está activa.';
        return;
      }
      this.recipient = res.account;
      this.validatedNumber = accountNumber;
    } catch (err) {
      if (revision === this.lookupRevision) {
        this.errorMessage = err instanceof HttpErrorResponse && err.status === 429
          ? 'Demasiadas búsquedas. Intenta más tarde.'
          : 'No fue posible validar esa cuenta.';
      }
    } finally {
      if (revision === this.lookupRevision) this.lookingUp = false;
    }
  }

  private positiveAmount(amount: string): boolean {
    return /^(0|[1-9][0-9]{0,13})(\.[0-9]{1,6})?$/.test(amount) && !/^0(?:\.0+)?$/.test(amount);
  }

  canReview(): boolean {
    const a = this.sourceAccount;
    const b = this.recipient;
    const v = this.form.getRawValue();
    return !this.form.invalid && !this.lookingUp && !this.sending && !this.uncertain &&
      !!a && a.status.toLowerCase() === 'active' && !!b &&
      this.validatedNumber === v.destination.trim() &&
      a.id !== b.account_id &&
      a.currency.toUpperCase() === b.currency.toUpperCase() &&
      this.positiveAmount(v.amount.trim());
  }

  openReview(): void {
    if (!this.canReview()) return;
    this.review = true;
    this.errorMessage = '';
  }

  cancelReview(): void { if (!this.sending) this.review = false; }

  private snapshot(): TransferPayload | null {
    const a = this.sourceAccount;
    const b = this.recipient;
    if (!a || !b || !this.canReview()) return null;
    const v = this.form.getRawValue();
    return {
      source_account: a.id,
      destination_account: b.account_id,
      currency: a.currency.toUpperCase(),
      amount: v.amount.trim(),
      memo: v.memo.trim() || null
    };
  }

  async confirmAndSend(): Promise<void> {
    if (!this.review || this.sending || this.uncertain) return;
    const payload = this.snapshot();
    if (!payload) return;
    this.errorMessage = '';
    this.sending = true;
    this.form.disable({emitEvent: false});
    let submitted = false;
    try {
      // Si falla obtener CSRF, todavía no hemos intentado enviar el pago.
      const csrf = await this.csrf.getToken();
      this.pendingKey = this.pendingKey ?? this.idempotency.newKey();
      this.pendingPayload = this.pendingPayload ?? payload;
      submitted = true;
      const res = await firstValueFrom(this.paymentsApi.executePayment({
        idempotencyKey: this.pendingKey,
        xCSRFToken: csrf,
        createPaymentRequestDto: this.pendingPayload
      }));
      this.pendingKey = null;
      this.pendingPayload = null;
      await this.router.navigate(['/payments', res.payment_id]);
    } catch (err) {
      if (submitted) {
        // Un timeout o error de red puede haber ocurrido después del commit del pago.
        this.uncertain = true;
        this.errorMessage = 'El resultado es incierto. NO crees otra transferencia. Conserva la referencia y verifica el movimiento antes de reintentar.';
      } else {
        this.errorMessage = 'No se pudo preparar la solicitud CSRF; no se envió el pago.';
        this.form.enable({emitEvent: false});
        this.review = false;
      }
    } finally {
      this.sending = false;
    }
  }

  maskAccount(value: string | undefined | null): string {
    return value ? `••••${value.slice(-4)}` : '—';
  }
}
