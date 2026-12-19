import { Routes } from '@angular/router';
import { authGuard } from './core/auth/auth.guard';
import { guestGuard } from './core/auth/guest.guard';
import { bankingGuard } from './core/auth/banking.guard';


export const routes: Routes = [
  {
    path: '',
    pathMatch: 'full',
    redirectTo: 'login'
  },
  {
    path: 'login',
    canActivate: [guestGuard],
    loadComponent: () =>
      import('./features/auth/login').then(m => m.Login)
  },
  {
    path: 'register',
    canActivate: [guestGuard],
    loadComponent: () =>
      import('./features/auth/register').then(m => m.Register)
  },
  {
    path: 'home',
    canActivate: [authGuard],
    loadComponent: () =>
      import('./features/home/home').then(m => m.Home)
  },
  {
    path: 'transfer',
    canActivate: [bankingGuard],
    loadComponent: () =>
      import('./features/payments/transfer/transfer')
        .then(m => m.Transfer)
  },
  {
    path: 'payments/:id',
    canActivate: [bankingGuard],
    loadComponent: () =>
      import('./features/payments/payment-detail/payment-detail')
        .then(m => m.PaymentDetail)
  },
  {
    path: 'accounts/:id/statement',
    canActivate: [bankingGuard],
    loadComponent: () =>
      import('./features/accounts/statement/statement')
        .then(m => m.Statement)
  },
  {
    path: 'profile',
    canActivate: [authGuard],
    loadComponent: () =>
      import('./features/profile/profile/profile')
        .then(m => m.Profile)
  },
  {
    path: 'accounts/:id/limits',
    canActivate: [bankingGuard],
    loadComponent: () =>
      import('./features/accounts/account-limits/account-limits')
        .then(m => m.AccountLimits)
  },
  {
    path: 'activate',
    canActivate: [authGuard],
    loadComponent: () =>
      import('./features/auth/activate/activate')
        .then(m => m.Activate)
  },
  {
    path: '**',
    redirectTo: 'home'
  }
];

