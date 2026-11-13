
import { Injectable } from '@angular/core';
import { firstValueFrom } from 'rxjs';
import { SessionApi } from '../../api/bff';

@Injectable({ providedIn: 'root' })
export class CsrfService {
  constructor(private readonly sessionApi: SessionApi) {}

  async getToken(): Promise<string> {
    const response = await firstValueFrom(
      this.sessionApi.getWebCsrfToken()
    );

    if (!response.csrf_token) {
      throw new Error('El BFF no devolvió un token CSRF.');
    }

    return response.csrf_token;
  }

  clear(): void {
    // No existe un token persistente que invalidar.
  }
}
