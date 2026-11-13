
import { Injectable } from '@angular/core';
import { Router } from '@angular/router';
import {
  HttpErrorResponse
} from '@angular/common/http';
import {
  firstValueFrom,
  Observable,
  of,
  throwError
} from 'rxjs';
import {
  catchError,
  shareReplay
} from 'rxjs/operators';

import {
  SessionApi,
  WhoamiResponseDto
} from '../../api/bff';

import { CsrfService } from '../security/csrf.service';
import { environment } from '@environment/environment';

@Injectable({ providedIn: 'root' })
export class AuthService {
  private sessionOnce$?: Observable<
    WhoamiResponseDto | null
  >;

  constructor(
    private readonly router: Router,
    private readonly sessionApi: SessionApi,
    private readonly csrf: CsrfService
  ) {}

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

  invalidateSessionCache(): void {
    this.sessionOnce$ = undefined;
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
