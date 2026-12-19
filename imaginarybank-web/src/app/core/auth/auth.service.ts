
import { Injectable } from '@angular/core';
import { HttpErrorResponse } from '@angular/common/http';
import { Router } from '@angular/router';

import {
  firstValueFrom,
  Observable,
  of,
  throwError
} from 'rxjs';

import {
  catchError,
  map,
  shareReplay
} from 'rxjs/operators';

import {
  SessionApi,
  WhoamiResponseDto
} from '../../api/bff';

import { CsrfService } from '../security/csrf.service';
import { environment } from '@environment/environment';

export type BankingAccessState =
  | 'UNAUTHENTICATED'
  | 'PENDING_ACTIVATION'
  | 'BANKING_CUSTOMER';

@Injectable({
  providedIn: 'root'
})
export class AuthService {

  private sessionOnce$?: Observable<WhoamiResponseDto | null>;

  constructor(
    private readonly router: Router,
    private readonly sessionApi: SessionApi,
    private readonly csrf: CsrfService
  ) {}

  /**
   * Inicia OIDC para login normal.
   *
   * El registro OIDC ya utiliza la operación
   * prepareOidcRegistration del contrato OpenAPI.
   */
  startLogin(redirectPath = '/home'): void {
    const safeRedirect =
      redirectPath.startsWith('/') &&
      !redirectPath.startsWith('//') &&
      !redirectPath.includes('\\')
        ? redirectPath
        : '/home';

    const base = environment.bffBasePath || '';

    const url =
      `${base}/api/v1/auth/oidc/start` +
      `?redirect=${encodeURIComponent(safeRedirect)}`;

    window.location.assign(url);
  }

  /**
   * Fuente compartida de sesión.
   * 401 significa que no hay sesión autenticada.
   * Otros errores se propagan.
   */
  getSession(): Observable<WhoamiResponseDto | null> {
    if (!this.sessionOnce$) {
      this.sessionOnce$ =
        this.sessionApi.getCurrentSession().pipe(
          catchError((err: HttpErrorResponse) => {
            if (err.status === 401) {
              return of(null);
            }

            return throwError(() => err);
          }),

          shareReplay({
            bufferSize: 1,
            refCount: false
          })
        );
    }

    return this.sessionOnce$;
  }

  /**
   * Estado de acceso derivado de los datos del BFF.
   * No constituye una autorización del backend.
   */
  getBankingAccessState(): Observable<BankingAccessState> {
    return this.getSession().pipe(
      map(session => {
        if (!session) {
          return 'UNAUTHENTICATED';
        }

        if (!session.customer_id) {
          return 'PENDING_ACTIVATION';
        }

        return 'BANKING_CUSTOMER';
      })
    );
  }

  hasBankingCustomer(): Observable<boolean> {
    return this.getSession().pipe(
      map(session => Boolean(session?.customer_id))
    );
  }

  invalidateSessionCache(): void {
    this.sessionOnce$ = undefined;
  }

  /**
   * Reconsultar Identity a través del BFF.
   *
   * Usar después de vincular/activar el cliente.
   */
  reloadSession(): Observable<WhoamiResponseDto | null> {
    this.invalidateSessionCache();
    return this.getSession();
  }

  async refresh(): Promise<void> {
    const token = await this.csrf.getToken();

    await firstValueFrom(
      this.sessionApi.refreshWebSession({
        xCSRFToken: token
      })
    );

    this.csrf.clear();
    this.invalidateSessionCache();
  }

  /**
   * Finish banking authentication after enrollment or a preflight MFA denial.
   * Revoke the old application session before starting a new OIDC flow.
   * No activation or payment is repeated automatically.
   */
  async reauthenticate(redirectPath = '/home'): Promise<void> {
    try {
      // A previous automatic refresh may have rotated the session and CSRF.
      this.csrf.clear();
      const token = await this.csrf.getToken();
      await firstValueFrom(
        this.sessionApi.logoutWebSession({ xCSRFToken: token })
      );
    } catch (error) {
      // An absent/expired session is already unusable. Other failures
      // are not treated as a confirmed logout.
      if (!(error instanceof HttpErrorResponse) || error.status !== 401) {
        throw error;
      }
    } finally {
      this.csrf.clear();
      this.invalidateSessionCache();
    }
    this.startLogin(redirectPath);
  }

  async logout(): Promise<void> {
    const token = await this.csrf.getToken();

    await firstValueFrom(
      this.sessionApi.logoutWebSession({
        xCSRFToken: token
      })
    );

    this.csrf.clear();
    this.invalidateSessionCache();

    await this.router.navigateByUrl('/login');
  }
}
