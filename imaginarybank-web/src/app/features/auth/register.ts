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

import { OnboardingApi } from '../../api/bff';
import { PresignedUploadService } from '../../core/security/presigned-upload.service';
import { IdempotencyKeyService } from '../../core/security/idempotency.service';
import { AuthService } from '../../core/auth/auth.service';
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
    { label: 'Contacto + KYC' },
    { label: 'Activación' }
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
  activateForm!: FormGroup;

  private activateKey: string | null = null;

  constructor(
    private fb: FormBuilder,
    private router: Router,
    private onboardingApi: OnboardingApi,
    private presigned: PresignedUploadService,
    private idempotency: IdempotencyKeyService,
    private auth: AuthService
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

    this.activateForm = this.fb.group({
      full_name: ['', [Validators.required, Validators.minLength(3)]],
      tin: ['', [Validators.required, Validators.minLength(5)]],
      birth_date: ['', [Validators.required]],
      country: ['EC', [Validators.required, Validators.minLength(2), Validators.maxLength(2)]],
      accepted: [false, [Validators.requiredTrue]]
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
      // 4) Confirmar KYC en backend
      await firstValueFrom(
        this.onboardingApi.confirmOnboardingKyc({
          confirmKycRequestDto: {
            registration_id: this.registrationId,
            channel: 'web',
            objects: [
              {
                doc_type: 'id_front',
                bucket: this.idFrontUpload.bucket,
                key: this.idFrontUpload.key,
                etag: idRes.etag,
                size_bytes: this.idFile.size,
                content_type: this.idFile.type
              },
              {
                doc_type: 'selfie',
                bucket: this.selfieUpload.bucket,
                key: this.selfieUpload.key,
                etag: selfieRes.etag,
                size_bytes: this.selfieFile.size,
                content_type: this.selfieFile.type
              }
            ]
          }
        })
      );

      // 5) Ir a activación
      this.activeIndex = 1;

    } catch (error) {
      this.errorMessage = error instanceof Error ? error.message : 'No se pudo completar la operación.';
    } finally {
      this.busy = false;
    }
  }

  async activate(): Promise<void> {
    if (!this.registrationId) return;

    this.busy = true;
    this.errorMessage = '';
    try {
      const v1 = this.contactForm.value;
      const v2 = this.activateForm.value;

      this.activateKey = this.activateKey ?? this.idempotency.newKey();
      await firstValueFrom(
        this.onboardingApi.activateOnboarding({
          idempotencyKey: this.activateKey,
          activateRequestDto: {
            registration_id: this.registrationId,
            full_name: v2.full_name,
            tin: v2.tin,
            birth_date: this.toDateString(v2.birth_date),
            country: v2.country,
            email: v1.email,
            phone: v1.phone,
            accepted_terms: v2.accepted
          }
        })
      );

      // Activado -> ir a login (Cognito)
      this.auth.startLogin('/home');
    } catch (error) {
      this.errorMessage = error instanceof Error ? error.message : 'No se pudo completar la operación.';
    } finally {
      this.busy = false;
    }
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
