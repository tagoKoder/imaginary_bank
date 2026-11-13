import { CommonModule } from '@angular/common';
import { Component, DestroyRef, OnInit, inject } from '@angular/core';
import { ActivatedRoute, RouterLink } from '@angular/router';
import { HttpErrorResponse } from '@angular/common/http';
import { catchError, EMPTY, switchMap, takeWhile, timer } from 'rxjs';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { CardModule } from 'primeng/card';
import { ButtonModule } from 'primeng/button';
import { PaymentsApi, GetPaymentResponseDto } from '../../../api/bff';

@Component({
  standalone: true,
  selector: 'app-payment-detail',
  imports: [CommonModule, RouterLink, CardModule, ButtonModule],
  templateUrl: './payment-detail.html',
  styleUrls: ['./payment-detail.scss']
})
export class PaymentDetail implements OnInit {
  private readonly destroyRef = inject(DestroyRef);
  payment: GetPaymentResponseDto | null = null;
  paymentId = '';
  errorMessage = '';
  loading = true;
  polling = false;

  constructor(
    private readonly route: ActivatedRoute,
    private readonly paymentsApi: PaymentsApi
  ) {}

  ngOnInit(): void {
    this.paymentId = this.route.snapshot.paramMap.get('id') ?? '';
    if (!this.paymentId) {
      this.loading = false;
      this.errorMessage = 'Falta el identificador de pago.';
      return;
    }
    this.startPolling();
  }

  startPolling(): void {
    if (this.polling) return;
    this.polling = true;
    this.errorMessage = '';
    // Hasta 12 consultas, cada 5 s; evita consultas infinitas.
    timer(0, 5000).pipe(
      takeWhile((_, index) => index < 12),
      switchMap(() => this.paymentsApi.getPaymentStatus({ id: this.paymentId })),
      takeWhile(res => res.status.toLowerCase() === 'processing', true),
      catchError((error: HttpErrorResponse) => {
        this.errorMessage = error.status === 403 || error.status === 404
          ? 'El pago no existe o no tienes permiso para consultarlo.'
          : 'No fue posible consultar el pago. Su resultado sigue sin confirmarse.';
        return EMPTY;
      }),
      takeUntilDestroyed(this.destroyRef)
    ).subscribe({
      next: res => {
        this.payment = res;
        this.loading = false;
      },
      complete: () => {
        this.polling = false;
        this.loading = false;
      }
    });
  }

  get status(): string {
    return this.payment?.status?.toLowerCase() ?? 'unknown';
  }
}
