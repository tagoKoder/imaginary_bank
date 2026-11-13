import { Injectable } from '@angular/core';
import { HttpClient, HttpHeaders, HttpResponse } from '@angular/common/http';
import { firstValueFrom } from 'rxjs';
import { environment } from '@environment/environment';

export type ExtraHeader = { name: string; value: string };

@Injectable({ providedIn: 'root' })
export class PresignedUploadService {
  constructor(private readonly http: HttpClient) {}

  async putFile(urlText: string, file: File, extraHeaders: ExtraHeader[] = []): Promise<{ etag?: string }> {
    const url = new URL(urlText);
    const local = ['localhost', '127.0.0.1', '[::1]'].includes(url.hostname);
    if (url.protocol !== 'https:' && !(local && !environment.production)) {
      throw new Error('La URL prefirmada debe utilizar HTTPS.');
    }
    if (url.username || url.password) {
      throw new Error('URL prefirmada inválida.');
    }
    let headers = new HttpHeaders({ 'Content-Type': file.type });
    const forbidden = new Set(['authorization', 'cookie', 'x-csrf-token']);
    for (const entry of extraHeaders) {
      if (forbidden.has(entry.name.toLowerCase())) {
        throw new Error('La configuración de subida contiene un header prohibido.');
      }
      headers = headers.set(entry.name, entry.value);
    }
    // No activar withCredentials: no se envía la cookie del BFF a S3.
    const response = await firstValueFrom(
      this.http.put(url.toString(), file, {
        headers,
        withCredentials: false,
        observe: 'response',
        responseType: 'text'
      })
    ) as HttpResponse<string>;

    return { etag: response.headers.get('ETag')?.replaceAll('"', '') ?? undefined };
  }
}
