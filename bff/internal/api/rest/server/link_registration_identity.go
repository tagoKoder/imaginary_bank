package server

import (
	"context"
	"fmt"
	"net/http"
	"strings"

	"github.com/google/uuid"

	openapi "github.com/tagoKoder/bff/internal/api/rest/gen/openapi"
	"github.com/tagoKoder/bff/internal/api/rest/middleware"
	"github.com/tagoKoder/bff/internal/client/ports"
	"github.com/tagoKoder/bff/internal/security"
)

func (s *Server) LinkRegistrationIdentity(
	ctx context.Context,
	_ openapi.LinkRegistrationIdentityRequestObject,
) (openapi.LinkRegistrationIdentityResponseObject, error) {

	// 1. Recuperar la solicitud HTTP original.
	req, ok := middleware.GetHTTPRequest(ctx)
	if !ok || req == nil {
		return nil, fmt.Errorf(
			"missing HTTP request context",
		)
	}

	// 2. Exigir un access token obtenido de la sesión BFF.
	//
	// AuthSession lo incorpora al contexto después de validar
	// la cookie de sesión y consultar Identity.
	//
	// No aceptar JWT enviados por Angular en el body.
	if strings.TrimSpace(security.AccessToken(ctx)) == "" {
		return nil, fmt.Errorf(
			"authenticated session context required",
		)
	}

	// 3. Verificar CSRF en la propia operación.
	//
	// Es defensa adicional al middleware OpenAPI.
	// La ruta también debe declarar cookieAuth + csrfAuth.
	if !s.deps.CSRF.Validate(req) {
		return openapi.LinkRegistrationIdentity403JSONResponse(
			openapi.ErrorResponse{
				Code:    "CSRF_VALIDATION_FAILED",
				Message: "Invalid or missing CSRF token",
			},
		), nil
	}

	// 4. Recuperar la credencial temporal del expediente.
	//
	// Cookie HttpOnly creada durante StartRegistration:
	// ib_registration = registrationId.registrationToken
	cookie, err := req.Cookie("ib_registration")
	if err != nil {
		return openapi.LinkRegistrationIdentity403JSONResponse(
			openapi.ErrorResponse{
				Code:    "REGISTRATION_CREDENTIAL_REQUIRED",
				Message: "Registration credential required",
			},
		), nil
	}

	// 5. Separar registration_id y capability token.
	registrationID, registrationToken, found :=
		strings.Cut(cookie.Value, ".")

	if !found ||
		registrationID == "" ||
		registrationToken == "" ||
		strings.Contains(registrationToken, ".") ||
		len(registrationToken) < 32 {

		return openapi.LinkRegistrationIdentity403JSONResponse(
			openapi.ErrorResponse{
				Code:    "REGISTRATION_CREDENTIAL_INVALID",
				Message: "Invalid registration credential",
			},
		), nil
	}

	// 6. Comprobar formato UUID.
	parsedID, err := uuid.Parse(registrationID)
	if err != nil {
		return openapi.LinkRegistrationIdentity403JSONResponse(
			openapi.ErrorResponse{
				Code:    "REGISTRATION_CREDENTIAL_INVALID",
				Message: "Invalid registration credential",
			},
		), nil
	}

	// 7. Vinculación autenticada mediante Identity.
	//
	// El adaptador gRPC debe obtener el JWT del contexto
	// y transmitirlo en metadata.authorization.
	//
	// Identity comprobará:
	// - JWT válido y principal autenticado
	// - registration_token válido
	// - OTP verificado
	// - KYC_CONFIRMED
	// - ausencia de propietario diferente
	// - vinculación atómica
	result, err := s.deps.Clients.Identity.LinkRegistrationIdentity(
		ctx,
		ports.LinkRegistrationIdentityInput{
			RegistrationID:    parsedID.String(),
			RegistrationToken: registrationToken,
		},
	)
	if err != nil {
		// El manejador central de errores del BFF
		// transforma los códigos gRPC en respuestas HTTP.
		//
		// No incluir el token en el error ni en los logs.
		return nil, err
	}

	// 8. Validar que Identity responda sobre el mismo registro.
	responseID, err := uuid.Parse(result.RegistrationID)
	if err != nil {
		return nil, fmt.Errorf(
			"Identity returned invalid registration ID",
		)
	}

	if responseID != parsedID {
		return nil, fmt.Errorf(
			"Identity returned a different registration ID",
		)
	}

	if !result.Linked {
		return nil, fmt.Errorf(
			"Identity did not confirm registration linkage",
		)
	}

	// 9. Evitar que esta respuesta quede almacenada en caché.
	w, ok := middleware.GetHTTPResponseWriter(ctx)
	if !ok || w == nil {
		return nil, fmt.Errorf(
			"missing HTTP response context",
		)
	}

	w.Header().Set("Cache-Control", "no-store")

	// 10. NO eliminar ib_registration aquí.
	//
	// La activación bancaria todavía necesita conservar
	// la referencia del expediente hasta que se complete
	// el aprovisionamiento de Customer, Account y bono.
	//
	// Esta cookie:
	// - es HttpOnly
	// - tiene Path=/api/v1/onboarding
	// - tiene expiración propia
	//
	// Al finalizar ActivateRegistration correctamente,
	// deberá eliminarse usando el mismo Path y atributos.
	//
	// La vinculación NO crea todavía customer_id.

	// 11. Respuesta tipada del contrato OpenAPI.
	return openapi.LinkRegistrationIdentity200JSONResponse(
		openapi.LinkRegistrationIdentityResponse{
			RegistrationId: responseID,
			Linked:         true,
		},
	), nil
}

// Verificación de compilación: http se utiliza deliberadamente
// para asegurar que este archivo depende del paquete estándar
// empleado por el flujo de cookies HTTP.
var _ = http.MethodPost
