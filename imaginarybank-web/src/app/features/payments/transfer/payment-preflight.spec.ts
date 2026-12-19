import { HttpErrorResponse } from '@angular/common/http';
import { paymentPreflightCode } from './transfer';

describe('paymentPreflightCode', () => {
  it('recognizes only explicit pre-execution denials', () => {
    for (const code of ['PAYMENT_MFA_REQUIRED', 'PAYMENT_AUTHORIZATION_DENIED']) {
      expect(paymentPreflightCode(new HttpErrorResponse({status: 403, error: {code}}))).toBe(code);
    }
  });
  it('does not turn ambiguous errors into confirmed rejections', () => {
    expect(paymentPreflightCode(new HttpErrorResponse({status: 403, error: {code: 'FORBIDDEN'}}))).toBeNull();
    expect(paymentPreflightCode(new HttpErrorResponse({status: 504, error: {code: 'PAYMENT_MFA_REQUIRED'}}))).toBeNull();
    expect(paymentPreflightCode(new HttpErrorResponse({status: 0}))).toBeNull();
  });
});
