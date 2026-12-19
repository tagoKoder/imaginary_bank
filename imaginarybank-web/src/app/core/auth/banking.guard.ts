
import { inject } from '@angular/core';
import { CanActivateFn, Router } from '@angular/router';
import { map } from 'rxjs/operators';

import { AuthService } from './auth.service';

export const bankingGuard: CanActivateFn = (_route, state) => {
  const auth = inject(AuthService);
  const router = inject(Router);

  return auth.getSession().pipe(
    map(session => {
      if (!session) {
        return router.createUrlTree(['/login'], {
          queryParams: {
            redirect: state.url
          }
        });
      }

      if (!session.customer_id) {
        return router.createUrlTree(['/home']);
      }

      return true;
    })
  );
};
