import { CommonModule } from '@angular/common';
import { Component, OnInit } from '@angular/core';
import { HttpErrorResponse } from '@angular/common/http';
import { FormControl, FormGroup, ReactiveFormsModule, Validators } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { firstValueFrom } from 'rxjs';

import { ButtonModule } from 'primeng/button';
import { CardModule } from 'primeng/card';
import { InputTextModule } from 'primeng/inputtext';

import { ProfileApi } from '../../../api/bff';
import { AuthService } from '../../../core/auth/auth.service';
import { CsrfService } from '../../../core/security/csrf.service';

type PreferenceChannel = 'email' | 'sms' | 'push';
type PreferenceChoice = '' | 'true' | 'false';

@Component({
  selector: 'app-profile',
  standalone: true,
  imports: [CommonModule, ReactiveFormsModule, RouterLink, CardModule, ButtonModule, InputTextModule],
  templateUrl: './profile.html',
  styleUrls: ['./profile.scss']
})
export class Profile implements OnInit {
  customerId: string | null = null;
  loadingSession = true;
  savingDetails = false;
  savingPreference = false;
  detailsMessage = '';
  detailsError = '';
  preferenceMessage = '';
  preferenceError = '';

  // No existe GET /profile: estos campos empiezan vacíos y solo se envían si se rellenan.
  readonly detailsForm = new FormGroup({
    fullName: new FormControl('', { nonNullable: true, validators: [Validators.maxLength(200)] }),
    email: new FormControl('', { nonNullable: true, validators: [Validators.email, Validators.maxLength(254)] }),
    phone: new FormControl('', { nonNullable: true, validators: [Validators.maxLength(40)] })
  });

  // El contrato permite una única preferencia por PATCH (maxItems: 1).
  readonly preferenceForm = new FormGroup({
    channel: new FormControl<PreferenceChannel>('email', { nonNullable: true }),
    choice: new FormControl<PreferenceChoice>('', { nonNullable: true, validators: [Validators.required] })
  });

  constructor(
    private readonly profileApi: ProfileApi,
    private readonly auth: AuthService,
    private readonly csrf: CsrfService
  ) {}

  async ngOnInit(): Promise<void> {
    try {
      const session = await firstValueFrom(this.auth.getSession());
      this.customerId = session?.customer_id ?? null;
      if (!session) this.detailsError = 'Debes iniciar sesión para continuar.';
    } catch {
      this.detailsError = 'No se pudo verificar la sesión.';
    } finally {
      this.loadingSession = false;
    }
  }

  async saveDetails(): Promise<void> {
    if (this.savingDetails || this.loadingSession) return;
    this.detailsMessage = '';
    this.detailsError = '';
    this.detailsForm.markAllAsTouched();
    if (this.detailsForm.invalid) {
      this.detailsError = 'Corrige los campos antes de guardar.';
      return;
    }

    const raw = this.detailsForm.getRawValue();
    const fullName = raw.fullName.trim();
    const email = raw.email.trim();
    const phone = raw.phone.trim();
    const patch: { full_name?: string; email?: string; phone?: string } = {};
    if (fullName) patch.full_name = fullName;
    if (email) patch.email = email;
    if (phone) patch.phone = phone;

    if (!Object.keys(patch).length) {
      this.detailsError = 'Completa al menos un campo para actualizarlo.';
      return;
    }

    this.savingDetails = true;
    this.detailsForm.disable();
    try {
      const csrf = await this.csrf.getToken();
      const result = await firstValueFrom(this.profileApi.updateProfile({
        xCSRFToken: csrf,
        patchProfileRequestDto: patch
      }));
      if (!result.updated) {
        this.detailsError = 'El servidor no confirmó la actualización.';
        return;
      }
      this.detailsMessage = 'Actualización confirmada. Los campos se limpiaron por privacidad.';
      this.detailsForm.reset({ fullName: '', email: '', phone: '' });
    } catch (error) {
      this.detailsError = this.toErrorMessage(error);
    } finally {
      this.detailsForm.enable();
      this.savingDetails = false;
    }
  }

  async savePreference(): Promise<void> {
    if (this.savingPreference || this.loadingSession) return;
    this.preferenceMessage = '';
    this.preferenceError = '';
    this.preferenceForm.markAllAsTouched();
    const { channel, choice } = this.preferenceForm.getRawValue();
    if (this.preferenceForm.invalid || choice === '') {
      this.preferenceError = 'Selecciona una preferencia y su valor.';
      return;
    }

    this.savingPreference = true;
    this.preferenceForm.disable();
    try {
      const csrf = await this.csrf.getToken();
      const result = await firstValueFrom(this.profileApi.updateProfile({
        xCSRFToken: csrf,
        patchProfileRequestDto: {
          preferences: [{ channel, opt_in: choice === 'true' }]
        }
      }));
      if (!result.updated) {
        this.preferenceError = 'El servidor no confirmó la actualización.';
        return;
      }
      this.preferenceMessage = 'Preferencia actualizada correctamente.';
      this.preferenceForm.controls.choice.setValue('');
    } catch (error) {
      this.preferenceError = this.toErrorMessage(error);
    } finally {
      this.preferenceForm.enable();
      this.savingPreference = false;
    }
  }

  private toErrorMessage(error: unknown): string {
    if (error instanceof HttpErrorResponse) {
      switch (error.status) {
        case 400: case 422: return 'Los datos no cumplen las validaciones del servidor.';
        case 401: return 'Tu sesión expiró. Inicia sesión de nuevo.';
        case 403: return 'No tienes permiso para modificar estos datos o el CSRF no es válido.';
        case 429: return 'Demasiadas solicitudes. Inténtalo más tarde.';
        case 503: case 504: case 0: return 'No se pudo confirmar el cambio. Consulta el estado antes de repetirlo.';
      }
    }
    return 'No se pudo completar la actualización. Inténtalo más tarde.';
  }
}
