
import { CommonModule } from '@angular/common';
import {
  Component,
  OnInit,
  inject
} from '@angular/core';
import {
  FormBuilder,
  ReactiveFormsModule,
  Validators
} from '@angular/forms';
import { Router } from '@angular/router';
import { firstValueFrom } from 'rxjs';

import { ButtonModule } from 'primeng/button';
import { CardModule } from 'primeng/card';
import { InputTextModule } from 'primeng/inputtext';
import { CheckboxModule } from 'primeng/checkbox';

import { AuthService } from '../../../core/auth/auth.service';
import { OnboardingApi } from '../../../api/bff';
import { RegistrationLinkService } from '../../../core/auth/registration-link.service';

@Component({
  standalone: true,
  selector: 'app-banking-activation',
  imports: [
    CommonModule,
    ReactiveFormsModule,
    ButtonModule,
    CardModule,
    InputTextModule,
    CheckboxModule
  ],
  templateUrl: './activate.html'
})
export class Activate implements OnInit {

  private readonly fb = inject(FormBuilder);
  private readonly auth = inject(AuthService);
  private readonly onboardingApi = inject(OnboardingApi);
  private readonly registrationLink = inject(RegistrationLinkService);
  private readonly router = inject(Router);

  private readonly registrationKey =
    'ib.pending_registration_id';

  private readonly idempotencyKeyName =
    'ib.pending_activation_idempotency_key';

  busy = false;
  activationConfirmed = false;
  reauthenticating = false;
  loadingSession = true;

  errorMessage = '';
  successMessage = '';

  readonly form = this.fb.nonNullable.group({
    fullName: ['', [
      Validators.required,
      Validators.maxLength(120)
    ]],

    tin: ['', [
      Validators.required,
      Validators.maxLength(32),
      Validators.pattern(/^[A-Za-z0-9-]+$/)
    ]],

    birthDate: ['', [
      Validators.required,
      Validators.pattern(/^\d{4}-\d{2}-\d{2}$/)
    ]],

    country: ['EC', [
      Validators.required,
      Validators.pattern(/^[A-Za-z]{2}$/)
    ]],

    email: ['', [
      Validators.required,
      Validators.email
    ]],

    phone: ['', [
      Validators.required,
      Validators.maxLength(32)
    ]],

    acceptedTerms: [false, [
      Validators.requiredTrue
    ]]
  });

  /**
   * Comprueba que existe una sesión autenticada.
   *
   * WhoamiResponseDto contiene:
   * - subject_id_oidc
   * - customer_id
   * - roles
   * - user_status
   *
   * No contiene user.email.
   */
  async ngOnInit(): Promise<void> {
    this.loadingSession = true;
    this.errorMessage = '';

    try {
      const session = await firstValueFrom(
        this.auth.getSession()
      );

      if (!session) {
        await this.router.navigateByUrl('/login');
        return;
      }

      if (session.customer_id) {
        await this.router.navigateByUrl('/home');
        return;
      }

      if (session.user_status !== 'ACTIVE') {
        this.errorMessage =
          'Tu identidad no está habilitada para continuar.';
        return;
      }

      if (!session.subject_id_oidc) {
        this.errorMessage =
          'No se encontró una identidad OIDC válida.';
        return;
      }

      // El UUID puede no estar en sessionStorage después de Keycloak.
      // Se recuperará desde Identity al pulsar Activar.
      // No hacemos fallar la pantalla por la ausencia de caché local.

    } catch {
      this.errorMessage =
        'No fue posible verificar tu sesión. ' +
        'Comprueba la conexión con el servidor.';

    } finally {
      this.loadingSession = false;
    }
  }

  /**
   * Mantiene la misma clave para todos los reintentos
   * de un mismo registro.
   *
   * Nunca generar una clave nueva en cada clic.
   */
  private getOrCreateIdempotencyKey(
    registrationId: string
  ): string {

    const storageKey =
      `${this.idempotencyKeyName}.${registrationId}`;

    const existing = sessionStorage.getItem(storageKey);

    if (existing) {
      return existing;
    }

    const generated = crypto.randomUUID();

    sessionStorage.setItem(
      storageKey,
      generated
    );

    return generated;
  }

  /**
   * Elimina datos temporales únicamente después
   * de una activación confirmada.
   */
  private clearPendingRegistration(
    registrationId: string
  ): void {

    sessionStorage.removeItem(
      this.registrationKey
    );

    sessionStorage.removeItem(
      `${this.idempotencyKeyName}.${registrationId}`
    );

    // Compatibilidad con una clave utilizada
    // por versiones anteriores del componente.
    sessionStorage.removeItem(
      this.idempotencyKeyName
    );
  }

  /**
   * Recupera un mensaje adecuado para mostrar
   * en pantalla sin revelar información interna.
   */
  private getErrorMessage(
    error: unknown
  ): string {

    if (
      error !== null &&
      typeof error === 'object'
    ) {

      const err = error as {
        status?: number;
        error?: {
          message?: string;
        };
      };

      if (err.status === 401) {
        return 'Tu sesión ha expirado. ' +
          'Vuelve a iniciar sesión.';
      }

      if (err.status === 403) {
        return 'La operación fue rechazada. ' +
          'Comprueba tu sesión y el estado del registro.';
      }

      if (err.status === 409) {
        return 'El registro está vinculado, ' +
          'activado o siendo procesado. ' +
          'Comprueba su estado antes de reintentar.';
      }

      if (err.status === 502 ||
          err.status === 503 ||
          err.status === 504) {

        return 'El servicio bancario no pudo confirmar ' +
          'la operación. Comprueba el estado del registro ' +
          'antes de volver a intentarlo.';
      }
    }

    if (error instanceof Error) {
      return error.message;
    }

    return 'No se pudo completar la activación bancaria.';
  }

  /**
   * Flujo completo:
   *
   * 1. Comprobar sesión autenticada.
   * 2. Vincular expediente KYC con identidad OIDC.
   * 3. Validar respuesta de vinculación.
   * 4. Activar cliente bancario.
   * 5. Actualizar sesión.
   * 6. Ir al dashboard.
   *
   * Angular no recibe el registration_token ni el JWT.
   */
  async finishAuthentication(): Promise<void> {
    if (!this.activationConfirmed || this.reauthenticating) return;
    this.reauthenticating = true;
    try {
      this.errorMessage = '';
      await this.auth.reauthenticate('/home');
    } catch {
      this.errorMessage = 'La cuenta ya está activada. No se pudo cerrar la sesión anterior. Intenta completar el acceso nuevamente.';
    } finally {
      this.reauthenticating = false;
    }
  }

  async activate(): Promise<void> {

    if (this.busy || this.loadingSession || this.activationConfirmed) {
      return;
    }

    this.errorMessage = '';
    this.successMessage = '';

    if (this.form.invalid) {
      this.form.markAllAsTouched();

      this.errorMessage =
        'Completa todos los campos correctamente ' +
        'y acepta los términos y condiciones.';

      return;
    }

    this.busy = true;

    try {

      // ----------------------------------------
      // PASO 1: validar sesión OIDC
      // ----------------------------------------

      const session = await firstValueFrom(
        this.auth.getSession()
      );

      if (!session || !session.subject_id_oidc) {
        throw new Error(
          'Debes iniciar sesión antes de activar tu cuenta.'
        );
      }

      if (session.user_status !== 'ACTIVE') {
        throw new Error(
          'Tu identidad no está habilitada.'
        );
      }

      if (session.customer_id) {
        await this.router.navigateByUrl('/home');
        return;
      }

      // ----------------------------------------
      // PASO 2: vincular expediente con Keycloak
      // ----------------------------------------
      //
      // BFF utiliza:
      // - cookie HttpOnly ib_registration
      // - cookie de sesión bff_sid
      // - validación CSRF
      //
      // Identity valida la titularidad del expediente.

      // El registro se obtiene desde la respuesta del BFF;
      // NO se toma sessionStorage como autoridad.
      // El servicio valida y conserva el UUID para la activación.
      const registrationId = await this.registrationLink.linkCurrentRegistration();

      // ----------------------------------------
      // PASO 3: recopilar datos finales
      // ----------------------------------------

      const values = this.form.getRawValue();

      if (!values.acceptedTerms) {
        throw new Error(
          'Debes aceptar los términos y condiciones.'
        );
      }

      // Mantener la clave a través de reintentos.
      const idempotencyKey =
        this.getOrCreateIdempotencyKey(registrationId);

      // ----------------------------------------
      // PASO 4: activar cliente y cuenta
      // ----------------------------------------
      //
      // Identity orquesta:
      // - creación del cliente
      // - cuenta inicial
      // - bono de apertura
      //
      // No crear cuenta desde Angular directamente.

      const response = await firstValueFrom(
        this.onboardingApi.activateOnboarding({
          idempotencyKey,
          activateRequestDto: {
            registration_id: registrationId,
            full_name: values.fullName.trim(),
            tin: values.tin.trim(),
            birth_date: values.birthDate.trim(),
            country: values.country.trim().toUpperCase(),
            email: values.email.trim(),
            phone: values.phone.trim(),
            accepted_terms: true
          }
        })
      );

      // ----------------------------------------
      // PASO 5: validar resultado
      // ----------------------------------------

      if (
        !response.customer_id ||
        !response.account_id ||
        !response.activation_ref
      ) {
        throw new Error(
          'El servidor no confirmó todos los datos ' +
          'de la activación. Comprueba el estado del registro.'
        );
      }

      this.activationConfirmed = true;
      this.successMessage =
        'La activación fue aceptada. ' +
        'Verificando tu sesión bancaria...';

      // ----------------------------------------
      // PASO 6: actualizar sesión
      // ----------------------------------------

      const updatedSession = await firstValueFrom(
        this.auth.reloadSession()
      );

      if (!updatedSession?.customer_id) {
        throw new Error(
          'La operación fue aceptada, pero la sesión ' +
          'aún no muestra el cliente bancario. ' +
          'No repitas la activación hasta comprobar su estado.'
        );
      }

      if (
        updatedSession.customer_id !==
        response.customer_id
      ) {
        throw new Error(
          'El cliente de la sesión no coincide ' +
          'con el cliente activado.'
        );
      }

      // ----------------------------------------
      // PASO 7: limpieza y navegación
      // ----------------------------------------

      this.clearPendingRegistration(registrationId);

      this.successMessage =
        'Tu cuenta bancaria fue activada correctamente.';

      // Enrolling TOTP in the registration flow does not guarantee AMR.
      // Force one fresh login after confirmed activation, never repeat activation.
      await this.finishAuthentication();

    } catch (error: unknown) {

      this.errorMessage = this.activationConfirmed
        ? 'La cuenta fue activada. No repitas la activación. Completa el inicio de sesión.'
        : this.getErrorMessage(error);

    } finally {

      this.busy = false;

    }
  }
}
