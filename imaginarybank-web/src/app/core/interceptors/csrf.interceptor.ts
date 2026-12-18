
import { inject } from '@angular/core';
import { HttpInterceptorFn } from '@angular/common/http';
import { from, switchMap } from 'rxjs';

import { CsrfService } from '../security/csrf.service';

const ANONYMOUS_ONBOARDING_PATHS = new Set([
  '/api/v1/onboarding/intents',
  '/api/v1/onboarding/email/verify',
  '/api/v1/onboarding/kyc/confirm'
]);

const ALWAYS_REFRESH_CSRF_PATHS = new Set([
  '/api/v1/onboarding/identity/link',
  '/api/v1/onboarding/activate'
]);

export const csrfInterceptor: HttpInterceptorFn = (req, next) => {
  const csrf = inject(CsrfService);

  let url: URL;

  try {
    url = new URL(req.url, window.location.origin);
  } catch {
    return next(req);
  }

  // No enviar tokens CSRF a S3 ni a orígenes externos.
  if (url.origin !== window.location.origin) {
    return next(req);
  }

  if (!url.pathname.startsWith('/api/v1/')) {
    return next(req);
  }

  const method = req.method.toUpperCase();

  const isMutation =
    method === 'POST' ||
    method === 'PUT' ||
    method === 'PATCH' ||
    method === 'DELETE';

  if (!isMutation) {
    return next(req);
  }

  if (ANONYMOUS_ONBOARDING_PATHS.has(url.pathname)) {
    return next(req);
  }

  const alwaysRefresh =
    ALWAYS_REFRESH_CSRF_PATHS.has(url.pathname);

  // Para las demás operaciones, respetar un token que
  // ya haya sido obtenido explícitamente por el servicio.
  if (
    !alwaysRefresh &&
    req.headers.has('X-CSRF-Token') &&
    !!req.headers.get('X-CSRF-Token')
  ) {
    return next(req);
  }

  // GET /session/csrf no es una mutación, por lo que
  // no genera recursión dentro de este interceptor.
  return from(csrf.getToken()).pipe(
    switchMap(token => {
      const authorizedRequest = req.clone({
        setHeaders: {
          'X-CSRF-Token': token
        }
      });

      return next(authorizedRequest);
    })
  );
};
