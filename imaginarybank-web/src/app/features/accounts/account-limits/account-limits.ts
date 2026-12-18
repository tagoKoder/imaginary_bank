import { CommonModule } from '@angular/common';
import { Component, OnInit } from '@angular/core';
import { HttpErrorResponse } from '@angular/common/http';
import { FormControl, FormGroup, ReactiveFormsModule, Validators } from '@angular/forms';
import { ActivatedRoute, RouterLink } from '@angular/router';
import { firstValueFrom } from 'rxjs';

import { ButtonModule } from 'primeng/button';
import { CardModule } from 'primeng/card';
import { InputTextModule } from 'primeng/inputtext';

import { AccountsApi, AccountItemDto } from '../../../api/bff';
import { CsrfService } from '../../../core/security/csrf.service';

const DECIMAL_PATTERN = /^(0|[1-9][0-9]{0,13})(\.[0-9]{1,6})?$/;
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;

@Component({
  selector: 'app-account-limits',
  standalone: true,
  imports: [CommonModule, ReactiveFormsModule, RouterLink, CardModule, ButtonModule, InputTextModule],
  templateUrl: './account-limits.html',
  styleUrls: ['./account-limits.scss']
})
export class AccountLimits implements OnInit {
  accountId = '';
  account: AccountItemDto | null = null;
  loading = true;
  saving = false;
  errorMessage = '';
  successMessage = '';
  resultDailyOut: string | null = null;
  resultDailyIn: string | null = null;

  // No existe GET de límites actuales. Campos omitidos NO se modifican.
  readonly form = new FormGroup({
    dailyOut: new FormControl('', { nonNullable: true, validators: [Validators.pattern(DECIMAL_PATTERN)] }),
    dailyIn: new FormControl('', { nonNullable: true, validators: [Validators.pattern(DECIMAL_PATTERN)] })
  });

  constructor(
    private readonly route: ActivatedRoute,
    private readonly accountsApi: AccountsApi,
    private readonly csrf: CsrfService
  ) {}

  async ngOnInit(): Promise<void> {
    this.accountId = this.route.snapshot.paramMap.get('id') ?? '';
    if (!UUID_PATTERN.test(this.accountId)) {
      this.loading = false;
      this.errorMessage = 'Identificador de cuenta inválido.';
      return;
    }
    try {
      const response = await firstValueFrom(this.accountsApi.getAccountsOverview());
      this.account = (response.accounts ?? []).find(a => a.id === this.accountId) ?? null;
      if (!this.account) this.errorMessage = 'Esta cuenta no está disponible en tu sesión.';
    } catch {
      this.errorMessage = 'No se pudieron cargar tus cuentas.';
    } finally {
      this.loading = false;
    }
  }

  async saveLimits(): Promise<void> {
    if (this.saving || this.loading || !this.account) return;
    this.errorMessage = '';
    this.successMessage = '';
    this.form.markAllAsTouched();
    if (this.form.invalid) {
      this.errorMessage = 'Ingresa números decimales no negativos, con hasta 6 decimales y sin separadores de miles.';
      return;
    }

    const raw = this.form.getRawValue();
    const dailyOut = raw.dailyOut.trim();
    const dailyIn = raw.dailyIn.trim();
    if (!dailyOut && !dailyIn) {
      this.errorMessage = 'Completa al menos uno de los dos límites.';
      return;
    }
    const patch: { daily_out?: string; daily_in?: string } = {};
    if (dailyOut) patch.daily_out = dailyOut;
    if (dailyIn) patch.daily_in = dailyIn;

    this.saving = true;
    this.form.disable();
    try {
      const csrf = await this.csrf.getToken();
      const response = await firstValueFrom(this.accountsApi.patchAccountLimits({
        id: this.accountId,
        xCSRFToken: csrf,
        patchAccountLimitsHttpRequestDto: patch
      }));
      if (response.account_id !== this.accountId) {
        this.errorMessage = 'La respuesta del servidor no corresponde a la cuenta esperada.';
        return;
      }
      this.resultDailyOut = response.daily_out;
      this.resultDailyIn = response.daily_in;
      this.successMessage = 'El servidor confirmó los límites de esta cuenta.';
      this.form.reset({ dailyOut: '', dailyIn: '' });
    } catch (error) {
      this.errorMessage = this.toErrorMessage(error);
    } finally {
      this.form.enable();
      this.saving = false;
    }
  }

  maskAccountNumber(accountNumber?: string | null): string {
    return accountNumber ? `••••${accountNumber.slice(-4)}` : 'No disponible';
  }

  private toErrorMessage(error: unknown): string {
    if (error instanceof HttpErrorResponse) {
      switch (error.status) {
        case 400: case 422: return 'Los límites no cumplen la validación del servidor.';
        case 401: return 'La sesión expiró. Inicia sesión nuevamente.';
        case 403: case 404: return 'No se permite modificar los límites de esta cuenta.';
        case 429: return 'Demasiadas solicitudes. Inténtalo más tarde.';
        case 0: case 503: case 504: return 'No se confirmó la respuesta. Verifica los límites antes de volver a enviarlos.';
      }
    }
    return 'No se pudo completar la modificación.';
  }
}
