import { Component } from '@angular/core';
import { FormBuilder, FormGroup, ReactiveFormsModule, Validators } from '@angular/forms';
import { firstValueFrom } from 'rxjs';
import { CommonModule } from '@angular/common';

import { CardModule } from 'primeng/card';
import { StepsModule } from 'primeng/steps';
import { ButtonModule } from 'primeng/button';
import { InputTextModule } from 'primeng/inputtext';
import { CheckboxModule } from 'primeng/checkbox';
import { DividerModule } from 'primeng/divider';
import { SelectModule } from 'primeng/select';
import { DatePickerModule } from 'primeng/datepicker';

import { FileUploadModule } from 'primeng/fileupload';
import { InputNumberModule } from 'primeng/inputnumber';

import { MenuItem } from 'primeng/api';
import { Router } from '@angular/router';

import { OnboardingApi, AuthApi  } from '../../api/bff';
import { PresignedUploadService } from '../../core/security/presigned-upload.service';
import { environment } from '@environment/environment';

type OccupationOption = { label: string; value: string };

@Component({
  standalone: true,
  selector: 'app-register-page',
  imports: [
    CommonModule,
    ReactiveFormsModule,
    CardModule,
    StepsModule,
    ButtonModule,
    InputTextModule,
    CheckboxModule,
    DividerModule,
    SelectModule,
    DatePickerModule,
    FileUploadModule,
    InputNumberModule
  ],
  templateUrl: './register.html',
  styleUrls: ['./register.scss']
})
export class Register {
  steps: MenuItem[] = [
      { label: 'Contacto + documentos' },
      { label: 'Verificar correo' },
      { label: 'Confirmar KYC' },
      { label: 'Confirmado' }
  ];
  activeIndex = 0;
  busy = false;

  registrationId: string | null = null;

  idFile: File | null = null;
  selfieFile: File | null = null;

  // Presigned uploads retornados por /intents
  private idFrontUpload: any | null = null;
  private selfieUpload: any | null = null;
  errorMessage = '';
  private readonly permittedMimes = new Set(['image/jpeg', 'image/png']);

  occupationOptions: OccupationOption[] = [
    { label: 'Estudiante', value: 'student' },
    { label: 'Empleado', value: 'employee'},
    { label: 'Independiente', value: 'self_employed' },
    { label: 'Desempleado', value: 'unemployed' },
    { label: 'Jubilado', value: 'retired' }
  ];

  contactForm!: FormGroup;
  otpForm!: FormGroup;
  private uploadedObjects: Array<{ doc_type: 'id_front' | 'selfie'; bucket: string; key: string; etag: string; size_bytes: number; content_type: string }> = [];
  verified = false;

  constructor(
    private fb: FormBuilder,
    private router: Router,
    private onboardingApi: OnboardingApi,
    private presigned: PresignedUploadService,
    private authApi: AuthApi,
  ) {
    this.contactForm = this.fb.group({
      email: ['', [Validators.required, Validators.email]],
      phone: ['', [Validators.required, Validators.minLength(7)]],

      national_id: ['', [Validators.required, Validators.minLength(5)]],
      national_id_issue_date: ['', [Validators.required]],

      fingerprint_code: ['', [Validators.required, Validators.minLength(4)]],
      monthly_income: ['', [Validators.required, Validators.pattern(/^(0|[1-9][0-9]{0,13})(\.[0-9]{1,6})?$/)]],
      occupation_type: ['employee', [Validators.required]]
    });

    this.otpForm = this.fb.group({
      code: ['', [Validators.required, Validators.pattern(/^[0-9]{6}$/)]]
    });
  }

  goLogin(): void {
    this.router.navigateByUrl('/login');
  }

  back(): void {
    this.activeIndex = Math.max(0, this.activeIndex - 1);
  }

  onIdSelected(ev: any): void {
    const file = ev?.files?.[0] || null;
    this.idFile = file;
    this.errorMessage = '';
  }

  onSelfieSelected(ev: any): void {
    const file = ev?.files?.[0] || null;
    this.selfieFile = file;
    this.errorMessage = '';
  }

  private pickUpload(intent: any, docType: 'id_front' | 'selfie'): any | null {
    const uploads = intent?.uploads || [];
    return uploads.find((u: any) => u.doc_type === docType) ?? null;
  }

  private async validateFileAgainstPresigned(file: File, upload: any): Promise<void> {
    if (!this.permittedMimes.has(file.type)) {
      throw new Error('Solo se permiten archivos JPEG o PNG.');
    }
    if (file.size <= 0) {
      throw new Error('El archivo está vacío.');
    }
    const maxBytes = upload?.max_bytes;
    if (!Number.isSafeInteger(maxBytes) || maxBytes <= 0 || file.size > maxBytes) {
      throw new Error('Archivo excede el máximo permitido o respuesta de tamaño inválida.');
    }
    if (upload?.content_type !== file.type) {
      throw new Error(`Content-Type diferente al autorizado: ${upload?.content_type ?? 'no definido'}.`);
    }
    const url = new URL(upload?.upload_url);
    const isLocal = ['localhost', '127.0.0.1', '[::1]'].includes(url.hostname);
    if (url.protocol !== 'https:' && !(isLocal && !environment.production)) {
      throw new Error('La URL de subida debe utilizar HTTPS.');
    }
    if (url.username || url.password) {
      throw new Error('La URL de subida contiene credenciales no permitidas.');
    }
    const content = new Uint8Array(await file.slice(0, 8).arrayBuffer());
    const jpeg = content.length >= 3 && content[0] === 0xff && content[1] === 0xd8 && content[2] === 0xff;
    const png = content.length >= 8 && [137,80,78,71,13,10,26,10].every((b,i) => content[i] === b);
    if ((file.type === 'image/jpeg' && !jpeg) || (file.type === 'image/png' && !png)) {
      throw new Error('El contenido del archivo no coincide con su formato declarado.');
    }
  }

  async startIntent(): Promise<void> {
    if (!this.idFile || !this.selfieFile) return;

    this.busy = true;
    this.errorMessage = '';
    try {
      const v = this.contactForm.value;
      // 1) Intent (JSON)
      const intent = await firstValueFrom(
        this.onboardingApi.startOnboarding({
          onboardingIntentRequestDto: {
            email: v.email,
            phone: v.phone,
            channel: 'web',
            locale: 'es-EC',

            national_id: v.national_id,
            national_id_issue_date: this.toDateString(v.national_id_issue_date),
            fingerprint_code: v.fingerprint_code,

            monthly_income: v.monthly_income,
            occupation_type: v.occupation_type,

            id_front_content_type: this.idFile.type || 'application/octet-stream',
            selfie_content_type: this.selfieFile.type || 'application/octet-stream'
          }
        })
      );

      this.registrationId = (intent as any).registration_id;

      this.idFrontUpload = this.pickUpload(intent, 'id_front');
      this.selfieUpload = this.pickUpload(intent, 'selfie');

      if (!this.registrationId || !this.idFrontUpload?.upload_url || !this.selfieUpload?.upload_url) {
        throw new Error('Respuesta inválida: faltan presigned uploads (id_front/selfie).');
      }

      // 2) Validar archivos contra presigned (size/content-type)
      await this.validateFileAgainstPresigned(this.idFile, this.idFrontUpload);
      await this.validateFileAgainstPresigned(this.selfieFile, this.selfieUpload);

      // 3) Subir a S3 directo con headers presigned
      const [idRes, selfieRes] = await Promise.all([
        this.presigned.putFile(this.idFrontUpload.upload_url, this.idFile, this.idFrontUpload.headers || []),
        this.presigned.putFile(this.selfieUpload.upload_url, this.selfieFile, this.selfieUpload.headers || [])
      ]);
      // Guardar solo metadatos KYC, nunca el secreto del registro.
      // El BFF conserva la credencial en una cookie HttpOnly.
      this.uploadedObjects = [
        {
          doc_type: 'id_front',
          bucket: this.idFrontUpload.bucket,
          key: this.idFrontUpload.key,
          etag: idRes.etag || '',
          size_bytes: this.idFile.size,
          content_type: this.idFile.type
        },
        {
          doc_type: 'selfie',
          bucket: this.selfieUpload.bucket,
          key: this.selfieUpload.key,
          etag: selfieRes.etag || '',
          size_bytes: this.selfieFile.size,
          content_type: this.selfieFile.type
        }
      ];

      // No confirmar KYC sin haber recibido el código por correo.
      this.activeIndex = 1;
    } catch (error) {
      this.errorMessage = error instanceof Error ? error.message : 'No se pudo completar la operación.';
    } finally {
      this.busy = false;
    }
  }


async verifyEmail(): Promise<void> {
  if (this.otpForm.invalid || !this.registrationId) {
    this.otpForm.markAllAsTouched();
    return;
  }

  this.busy = true;
  this.errorMessage = '';

  try {
    const code = String(this.otpForm.value.code ?? '').trim();

    const result = await firstValueFrom(
      this.onboardingApi.verifyOnboardingEmail({
        verifyEmailRequestDto: {
          registration_id: this.registrationId,
          otp_code: code
        }
      })
    );

    if (!result.verified ||
        result.registration_id !== this.registrationId) {
      throw new Error('No se verificó el correo.');
    }

    this.verified = true;
    this.activeIndex = 2;

  } catch (error: any) {
    this.errorMessage =
      error?.error?.message ??
      'No se pudo verificar el código.';

  } finally {
    this.busy = false;
  }
}


async confirmUploadedKyc(): Promise<void> {
  if (
    this.busy ||
    !this.verified ||
    !this.registrationId ||
    this.uploadedObjects.length !== 2
  ) {
    this.errorMessage =
      'Debes verificar tu correo y subir los dos documentos.';
    return;
  }

  this.busy = true;
  this.errorMessage = '';

  try {
    const result = await firstValueFrom(
      this.onboardingApi.confirmOnboardingKyc({
        confirmKycRequestDto: {
          registration_id: this.registrationId,
          channel: 'web',
          objects: this.uploadedObjects
        }
      })
    );

    if (result.registration_id !== this.registrationId) {
      throw new Error(
        'La respuesta KYC no corresponde al registro.'
      );
    }

    if (result.state !== 'kyc_confirmed') {
      throw new Error(
        'Identity no confirmó correctamente el estado KYC.'
      );
    }

    // KYC confirmado: iniciar automáticamente OIDC.
    this.activeIndex = 3;

    sessionStorage.setItem(
      'ib.pending_registration_id',
      this.registrationId
    );

    this.redirectToIdentityProvider();

  } catch (error: any) {
    this.errorMessage =
      error?.error?.message ??
      error?.message ??
      'No se pudieron confirmar los documentos.';

    this.busy = false;
  }
}

/**
 * Inicia el flujo OIDC mediante el BFF.
 * Nunca navega directamente al endpoint interno de Identity.
 */

private async redirectToIdentityProvider(): Promise<void> {
  const response = await firstValueFrom(
    this.authApi.prepareOidcRegistration({
      redirect: '/home'
    })
  );

  const authorizationUrl = response.authorization_url;

  if (!authorizationUrl) {
    throw new Error(
      'El BFF no devolvió una URL de autorización OIDC.'
    );
  }

  const target = new URL(authorizationUrl);

  if (target.protocol !== 'https:' &&
      !(target.protocol === 'http:' &&
        !environment.production &&
        target.hostname === 'auth.imaginarybank.test')) {
    throw new Error('URL OIDC no permitida.');
  }

  if (environment.production &&
      target.protocol !== 'https:') {
    throw new Error('OIDC requiere HTTPS.');
  }

  window.location.assign(target.href);
}




  private toDateString(v: any): string {
    // p-calendar puede entregar Date
    if (v instanceof Date) {
      const y = v.getFullYear();
      const m = String(v.getMonth() + 1).padStart(2, '0');
      const d = String(v.getDate()).padStart(2, '0');
      return `${y}-${m}-${d}`;
    }
    return String(v);
  }
}
