import { Injectable, inject } from '@angular/core';
import { firstValueFrom } from 'rxjs';

import { OnboardingApi } from '../../api/bff';
import { AuthService } from './auth.service';

/**
 * Vincula la identidad OIDC con el expediente KYC demostrado por
 * ib_registration (cookie HttpOnly). Nunca lee tokens del navegador.
 */
@Injectable({ providedIn: 'root' })
export class RegistrationLinkService {
  private readonly onboardingApi = inject(OnboardingApi);
  private readonly auth = inject(AuthService);
  private readonly registrationKey = 'ib.pending_registration_id';

  async linkCurrentRegistration(): Promise<string> {
    const session = await firstValueFrom(this.auth.getSession());

    if (!session?.subject_id_oidc) {
      throw new Error('Debes iniciar sesión para vincular el registro.');
    }

    if (session.customer_id) {
      throw new Error('La identidad ya tiene un cliente bancario.');
    }

    // El BFF comprueba sesión, CSRF y cookie ib_registration.
    // Identity comprueba JWT, OTP, KYC y titularidad del expediente.
    const response = await firstValueFrom(
      this.onboardingApi.linkRegistrationIdentity()
    );

    if (!response.linked) {
      throw new Error('Identity no confirmó la vinculación del registro.');
    }

    const registrationId = String(response.registration_id ?? '').toLowerCase();
    const uuidPattern = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

    if (!uuidPattern.test(registrationId)) {
      throw new Error('Identity devolvió un identificador de registro inválido.');
    }

    // El dato local es solo caché de navegación, no prueba de propiedad.
    // La respuesta validada por Identity prevalece sobre una caché ausente
    // o antigua. Las claves de idempotencia son por UUID de expediente.
    sessionStorage.setItem(this.registrationKey, registrationId);

    return registrationId;
  }
}
