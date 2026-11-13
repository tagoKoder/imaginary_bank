
import { HttpInterceptorFn } from '@angular/common/http';

export const credentialsInterceptor: HttpInterceptorFn =
  (req, next) => {
    const url = new URL(req.url, window.location.origin);

    const sameOrigin =
      url.origin === window.location.origin;

    const isBff =
      sameOrigin &&
      url.pathname.startsWith('/api/v1/');

    return next(
      isBff
        ? req.clone({ withCredentials: true })
        : req
    );
  };
