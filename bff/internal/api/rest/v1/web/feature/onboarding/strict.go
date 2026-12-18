// bff/internal/api/rest/v1/web/feature/onboarding/strict.go
package onboarding

import (
	"context"
	"fmt"
	"net/http"
	"strings"
	"time"

	"github.com/google/uuid"

	"github.com/tagoKoder/bff/internal/api/rest/middleware"

	"github.com/tagoKoder/bff/internal/util"

	openapi "github.com/tagoKoder/bff/internal/api/rest/gen/openapi"
	"github.com/tagoKoder/bff/internal/client/ports"
	"github.com/tagoKoder/bff/internal/security"
)

func (h *Handler) StartOnboardingStrict(
	ctx context.Context,
	body openapi.OnboardingIntentRequest,
) (openapi.StartOnboardingResponseObject, error) {
	cid := security.CorrelationID(ctx)
	if err := util.ValidateMoney(body.MonthlyIncome); err != nil {
		return openapi.StartOnboarding400JSONResponse(openapi.ErrorResponse{Code: "BAD_REQUEST", Message: "invalid monthly_income"}), nil
	}

	channel := "web"
	if body.Channel != nil && *body.Channel != "" {
		channel = *body.Channel
	}

	idCT := ""
	if body.IdFrontContentType != nil {
		idCT = *body.IdFrontContentType
	}
	selfieCT := ""
	if body.SelfieContentType != nil {
		selfieCT = *body.SelfieContentType
	}

	out, err := h.clients.Identity.StartRegistration(ctx, ports.StartRegistrationInput{
		//IdempotencyKey:     idemKey,
		Channel:             channel,
		Email:               string(body.Email),
		Phone:               body.Phone,
		NationalID:          body.NationalId,
		NationalIDIssueDate: body.NationalIdIssueDate,
		FingerprintCode:     body.FingerprintCode,
		MonthlyIncome:       body.MonthlyIncome,
		OccupationType:      string(body.OccupationType),
		IdFrontContentType:  idCT,
		SelfieContentType:   selfieCT,
	})
	if err != nil {
		return nil, err
	}
	if out.RegistrationToken == "" {
		return nil, fmt.Errorf("Identity did not issue registration capability")
	}
	w, ok := middleware.GetHTTPResponseWriter(ctx)
	if !ok {
		return nil, fmt.Errorf("Missing HTTP response context")
	}
	http.SetCookie(w, &http.Cookie{
		Name: "ib_registration", Value: out.RegistrationID + "." + out.RegistrationToken,
		Path: "/api/v1/onboarding", MaxAge: 2700,
		HttpOnly: true, Secure: h.cfg.CookieSecure, SameSite: http.SameSiteStrictMode,
	})

	uploads := make([]openapi.PresignedUpload, 0, len(out.Uploads))
	for _, u := range out.Uploads {
		hh := make([]openapi.PresignedHeader, 0, len(u.Headers))
		for _, hhh := range u.Headers {
			hh = append(hh, openapi.PresignedHeader{Name: hhh.Name, Value: hhh.Value})
		}

		docType := openapi.KycDocType("unspecified")
		if u.DocType == "id_front" {
			docType = openapi.KycDocType("id_front")
		} else if u.DocType == "selfie" {
			docType = openapi.KycDocType("selfie")
		}

		uploads = append(uploads, openapi.PresignedUpload{
			DocType:          docType,
			Bucket:           u.Bucket,
			Key:              u.Key,
			UploadUrl:        u.UploadURL,
			Headers:          hh,
			MaxBytes:         u.MaxBytes,
			ContentType:      u.ContentType,
			ExpiresInSeconds: u.ExpiresInSeconds,
		})
	}

	state := openapi.RegistrationState("unspecified")
	switch out.State {
	case "started":
		state = openapi.RegistrationState("started")
	case "contact_verified":
		state = openapi.RegistrationState("contact_verified")
	case "consented":
		state = openapi.RegistrationState("consented")
	case "activated":
		state = openapi.RegistrationState("activated")
	case "rejected":
		state = openapi.RegistrationState("rejected")
	case "kyc_confirmed":
		state = openapi.RegistrationState("kyc_confirmed")
	}

	var createdAtPtr *time.Time
	if out.CreatedAtRFC3339 != "" {
		if t, e := time.Parse(time.RFC3339, out.CreatedAtRFC3339); e == nil {
			createdAtPtr = &t
		}
	}

	resp := openapi.OnboardingIntentResponse{
		RegistrationId: out.RegistrationID,
		State:          state,
		Uploads:        uploads,
		CreatedAt:      createdAtPtr,
		// otp_channel_hint queda opcional/legacy
	}

	// opcional: si también quieres exponerlo en el body (legacy)
	if cid != "" {
		resp.CorrelationId = &cid
	}

	return openapi.StartOnboarding201JSONResponse{
		Body: resp,
		Headers: openapi.StartOnboarding201ResponseHeaders{
			XCorrelationId: cid,
		},
	}, nil
}

func (h *Handler) VerifyOnboardingEmailStrict(
	ctx context.Context,
	body openapi.VerifyEmailRequest,
) (openapi.VerifyOnboardingEmailResponseObject, error) {

	req, ok := middleware.GetHTTPRequest(ctx)
	if !ok {
		return nil, fmt.Errorf("missing HTTP request context")
	}

	ck, err := req.Cookie("ib_registration")
	if err != nil {
		return openapi.VerifyOnboardingEmail403JSONResponse(
			openapi.ErrorResponse{
				Code:    "REGISTRATION_CREDENTIAL_REQUIRED",
				Message: "Registration cookie required",
			},
		), nil
	}

	registrationID, token, ok := strings.Cut(ck.Value, ".")

	if !ok || registrationID != body.RegistrationId.String() || len(token) < 32 {
		return openapi.VerifyOnboardingEmail403JSONResponse(
			openapi.ErrorResponse{
				Code:    "REGISTRATION_CREDENTIAL_INVALID",
				Message: "Invalid registration credential",
			},
		), nil
	}

	code := strings.TrimSpace(body.OtpCode)

	if len(code) != 6 || strings.IndexFunc(
		code,
		func(r rune) bool { return r < '0' || r > '9' },
	) != -1 {
		return openapi.VerifyOnboardingEmail400JSONResponse(
			openapi.ErrorResponse{
				Code:    "INVALID_OTP_FORMAT",
				Message: "Six-digit code required",
			},
		), nil
	}

	out, err := h.clients.Identity.VerifyRegistrationEmail(
		ctx,
		ports.VerifyRegistrationEmailInput{
			RegistrationID:    registrationID,
			RegistrationToken: token,
			OTPCode:           code,
		},
	)

	if err != nil {
		return nil, err
	}

	if !out.Verified {
		return openapi.VerifyOnboardingEmail400JSONResponse(
			openapi.ErrorResponse{
				Code:    "INVALID_OTP",
				Message: "Invalid or expired verification code",
			},
		), nil
	}

	registrationUUID, err := uuid.Parse(out.RegistrationID)
	if err != nil {
		return nil, fmt.Errorf(
			"Identity returned invalid registration UUID: %w",
			err,
		)
	}

	return openapi.VerifyOnboardingEmail200JSONResponse(
		openapi.VerifyEmailResponse{
			RegistrationId: registrationUUID,
			Verified:       out.Verified,
		},
	), nil
}

func (h *Handler) ConfirmOnboardingKycStrict(
	ctx context.Context,
	body openapi.ConfirmKycRequest,
) (openapi.ConfirmOnboardingKycResponseObject, error) {

	cid := security.CorrelationID(ctx)

	channel := "web"
	if body.Channel != nil && *body.Channel != "" {
		channel = *body.Channel
	}

	req, ok := middleware.GetHTTPRequest(ctx)
	if !ok {
		return nil, fmt.Errorf("Missing HTTP request context")
	}
	ck, err := req.Cookie("ib_registration")
	if err != nil {
		return openapi.ConfirmOnboardingKyc400JSONResponse(openapi.ErrorResponse{Code: "REGISTRATION_CREDENTIAL_REQUIRED", Message: "Registration cookie required"}), nil
	}
	registrationID, registrationToken, ok := strings.Cut(ck.Value, ".")
	if !ok || registrationID != body.RegistrationId || len(registrationToken) < 32 {
		return openapi.ConfirmOnboardingKyc400JSONResponse(openapi.ErrorResponse{Code: "REGISTRATION_CREDENTIAL_INVALID", Message: "Registration cookie invalid"}), nil
	}

	objects := make([]ports.UploadedObject, 0, len(body.Objects))
	for _, o := range body.Objects {
		etag := ""
		if o.Etag != nil {
			etag = *o.Etag
		}
		ct := ""
		if o.ContentType != nil {
			ct = *o.ContentType
		}
		size := int64(0)
		if o.SizeBytes != nil {
			size = *o.SizeBytes
		}

		objects = append(objects, ports.UploadedObject{
			DocType:     string(o.DocType),
			Bucket:      o.Bucket,
			Key:         o.Key,
			ETag:        etag,
			SizeBytes:   size,
			ContentType: ct,
		})
	}

	out, err := h.clients.Identity.ConfirmRegistrationKyc(ctx, ports.ConfirmRegistrationKycInput{
		//IdempotencyKey: idemKey,
		RegistrationID:    body.RegistrationId,
		RegistrationToken: registrationToken,
		Objects:           objects,
		Channel:           channel,
	})
	if err != nil {
		return nil, err
	}

	state := openapi.RegistrationState("unspecified")
	switch out.State {
	case "started":
		state = openapi.RegistrationState("started")
	case "contact_verified":
		state = openapi.RegistrationState("contact_verified")
	case "consented":
		state = openapi.RegistrationState("consented")
	case "activated":
		state = openapi.RegistrationState("activated")
	case "rejected":
		state = openapi.RegistrationState("rejected")
	case "kyc_confirmed":
		state = openapi.RegistrationState("kyc_confirmed")
	}

	statuses := make([]openapi.KycObjectStatus, 0, len(out.Statuses))
	for _, st := range out.Statuses {
		docType := openapi.KycDocType("unspecified")
		if st.DocType == "id_front" {
			docType = openapi.KycDocType("id_front")
		} else if st.DocType == "selfie" {
			docType = openapi.KycDocType("selfie")
		}

		status := openapi.KycUploadStatus("unspecified")
		if st.Status == "pending" {
			status = openapi.KycUploadStatus("pending")
		} else if st.Status == "confirmed" {
			status = openapi.KycUploadStatus("confirmed")
		}

		var etagPtr *string
		if st.ETag != "" {
			etag := st.ETag
			etagPtr = &etag
		}

		statuses = append(statuses, openapi.KycObjectStatus{
			DocType: docType,
			Status:  status,
			Bucket:  st.Bucket,
			Key:     st.Key,
			Etag:    etagPtr,
		})
	}

	var confirmedAtPtr *time.Time
	if out.ConfirmedAtRFC3339 != "" {
		if t, e := time.Parse(time.RFC3339, out.ConfirmedAtRFC3339); e == nil {
			confirmedAtPtr = &t
		}
	}

	return openapi.ConfirmOnboardingKyc200JSONResponse{
		Body: openapi.ConfirmKycResponse{
			RegistrationId: out.RegistrationID,
			State:          state,
			Statuses:       statuses,
			ConfirmedAt:    confirmedAtPtr,
		},
		Headers: openapi.ConfirmOnboardingKyc200ResponseHeaders{
			XCorrelationId: cid},
	}, nil
}

// Activación deshabilitada hasta contar con aprovisionamiento OIDC y autorizacion M2M.
// No convertir esta operación en PUBLIC para acelerar las pruebas de OTP.

func (h *Handler) ActivateOnboardingStrict(
	ctx context.Context,
	idemKey string,
	body openapi.ActivateRequest,
) (openapi.ActivateOnboardingResponseObject, error) {

	correlationID := security.CorrelationID(ctx)

	// 1. La sesión debe haber sido autenticada por AuthSession.
	// El JWT solamente existe en el contexto del servidor.
	if strings.TrimSpace(security.AccessToken(ctx)) == "" {
		return nil, fmt.Errorf(
			"authenticated access token required for activation",
		)
	}

	// 2. Recuperar la solicitud HTTP.
	req, ok := middleware.GetHTTPRequest(ctx)
	if !ok || req == nil {
		return nil, fmt.Errorf("missing HTTP request context")
	}

	// 3. Recuperar el expediente desde la cookie HttpOnly.
	cookie, err := req.Cookie("ib_registration")
	if err != nil {
		return openapi.ActivateOnboarding400JSONResponse(
			openapi.ErrorResponse{
				Code:    "REGISTRATION_CREDENTIAL_REQUIRED",
				Message: "Registration cookie required",
			},
		), nil
	}

	registrationID, registrationToken, found :=
		strings.Cut(cookie.Value, ".")

	if !found ||
		registrationID == "" ||
		len(registrationToken) < 32 ||
		strings.Contains(registrationToken, ".") {

		return openapi.ActivateOnboarding400JSONResponse(
			openapi.ErrorResponse{
				Code:    "REGISTRATION_CREDENTIAL_INVALID",
				Message: "Invalid registration credential",
			},
		), nil
	}

	// 4. Comparar el expediente solicitado con la cookie.
	cookieUUID, err := uuid.Parse(registrationID)
	if err != nil {
		return openapi.ActivateOnboarding400JSONResponse(
			openapi.ErrorResponse{
				Code:    "REGISTRATION_CREDENTIAL_INVALID",
				Message: "Invalid registration credential",
			},
		), nil
	}

	requestUUID, err := uuid.Parse(body.RegistrationId)
	if err != nil || requestUUID != cookieUUID {
		return openapi.ActivateOnboarding400JSONResponse(
			openapi.ErrorResponse{
				Code:    "REGISTRATION_MISMATCH",
				Message: "Registration does not match the credential",
			},
		), nil
	}

	// 5. Validar la clave HTTP de idempotencia.
	idemKey = strings.TrimSpace(idemKey)

	if len(idemKey) < 8 || len(idemKey) > 128 {
		return openapi.ActivateOnboarding400JSONResponse(
			openapi.ErrorResponse{
				Code:    "INVALID_IDEMPOTENCY_KEY",
				Message: "Invalid idempotency key",
			},
		), nil
	}

	// 6. El consentimiento debe ser expreso.
	if !bool(body.AcceptedTerms) {
		return openapi.ActivateOnboarding400JSONResponse(
			openapi.ErrorResponse{
				Code:    "TERMS_NOT_ACCEPTED",
				Message: "You must accept the terms and conditions",
			},
		), nil
	}

	// 7. Validar datos mínimos antes de orquestar operaciones.
	if strings.TrimSpace(body.FullName) == "" ||
		strings.TrimSpace(body.Tin) == "" ||
		strings.TrimSpace(body.BirthDate) == "" ||
		strings.TrimSpace(body.Country) == "" ||
		strings.TrimSpace(string(body.Email)) == "" ||
		strings.TrimSpace(body.Phone) == "" {

		return openapi.ActivateOnboarding400JSONResponse(
			openapi.ErrorResponse{
				Code:    "INVALID_ACTIVATION_DATA",
				Message: "Required activation data is missing",
			},
		), nil
	}

	// 8. Identity vuelve a comprobar que el usuario autenticado
	// es el propietario del expediente vinculado.
	//
	// No confiar únicamente en la comparación de la cookie.
	// El adaptador gRPC debe propagar el JWT del contexto.
	out, err := h.clients.Identity.ActivateRegistration(
		ctx,
		ports.ActivateRegistrationInput{
			RegistrationID: cookieUUID.String(),
			Channel:        "web",
			FullName:       strings.TrimSpace(body.FullName),
			Tin:            strings.TrimSpace(body.Tin),
			BirthDate:      strings.TrimSpace(body.BirthDate),
			Country:        strings.ToUpper(strings.TrimSpace(body.Country)),
			Email:          strings.TrimSpace(string(body.Email)),
			Phone:          strings.TrimSpace(body.Phone),
			AcceptedTerms:  true,
		},
	)
	if err != nil {
		// No borrar ib_registration si Identity, Account
		// o Ledger fallan. El usuario podrá reintentar.
		return nil, err
	}

	// 9. Comprobar la respuesta de aprovisionamiento.
	if out.RegistrationId != cookieUUID.String() ||
		strings.TrimSpace(out.CustomerId) == "" ||
		strings.TrimSpace(out.PrimaryAccountId) == "" ||
		strings.TrimSpace(out.BonusJournalId) == "" {

		return nil, fmt.Errorf(
			"Identity returned incomplete activation result",
		)
	}

	// 10. Obtener ResponseWriter antes de establecer cookies.
	w, ok := middleware.GetHTTPResponseWriter(ctx)
	if !ok || w == nil {
		return nil, fmt.Errorf("missing HTTP response context")
	}

	// 11. La activación terminó correctamente.
	// Eliminar la credencial temporal usando el mismo Path.
	http.SetCookie(w, &http.Cookie{
		Name:     "ib_registration",
		Value:    "",
		Path:     "/api/v1/onboarding",
		MaxAge:   -1,
		HttpOnly: true,
		Secure:   h.cfg.CookieSecure,
		SameSite: http.SameSiteStrictMode,
	})

	w.Header().Set("Cache-Control", "no-store")

	// 12. Devolver la respuesta definida en OpenAPI.
	response := openapi.ActivateResponse{
		CustomerId:    out.CustomerId,
		AccountId:     out.PrimaryAccountId,
		ActivationRef: out.ActivationRef,
	}

	if correlationID != "" {
		response.CorrelationId = &correlationID
	}

	return openapi.ActivateOnboarding201JSONResponse{
		Body: response,
		Headers: openapi.ActivateOnboarding201ResponseHeaders{
			XCorrelationId: correlationID,
		},
	}, nil
}
