// bff\internal\api\rest\server\auth_strict.go
package server

import (
	"context"
	"fmt"
	"net/url"
	"strings"

	openapi "github.com/tagoKoder/bff/internal/api/rest/gen/openapi"
	"github.com/tagoKoder/bff/internal/api/rest/middleware"
	"github.com/tagoKoder/bff/internal/client/ports"
	"github.com/tagoKoder/bff/internal/security"
	"github.com/tagoKoder/bff/internal/util"
)

// GET /bff/login/start?redirect=/home
func (s *Server) StartWebLogin(
	ctx context.Context,
	req openapi.StartWebLoginRequestObject,
) (openapi.StartWebLoginResponseObject, error) {

	redir := ""
	if req.Params.Redirect != nil {
		redir = *req.Params.Redirect
	}
	redir = s.deps.Redirect.Safe(redir)

	out, err := s.deps.Clients.Identity.StartOidcLogin(ctx, ports.StartOidcLoginInput{
		Channel:            "web",
		RedirectAfterLogin: redir,
	})
	if err != nil {
		return openapi.StartWebLogin502JSONResponse(openapi.ErrorResponse{
			Code:    "UPSTREAM_ERROR",
			Message: "identity service unavailable",
		}), nil
	}

	// Normal local Keycloak login must actually execute the browser MFA flow.
	// Registration uses PrepareOidcRegistration separately with prompt=create.
	loginURL, err := interactiveLocalLoginURL(s.deps.Config.Env, s.deps.Config.OIDCIssuer, out.AuthorizationURL)
	if err != nil {
		return openapi.StartWebLogin502JSONResponse(openapi.ErrorResponse{
			Code: "OIDC_CONFIGURATION_ERROR", Message: "Invalid authorization server URL",
		}), nil
	}

	// 302 Location: loginURL
	return openapi.StartWebLogin302Response{
		Headers: openapi.StartWebLogin302ResponseHeaders{
			Location: loginURL,
		},
	}, nil
}

// interactiveLocalLoginURL leaves other providers/environments unchanged.
func interactiveLocalLoginURL(env, issuer, raw string) (string, error) {
	if env != "local" || strings.TrimRight(issuer, "/") != "http://auth.imaginarybank.test:8180/realms/imaginary-bank" {
		return raw, nil
	}
	u, err := url.Parse(raw)
	if err != nil || u.Scheme != "http" || u.Host != "auth.imaginarybank.test:8180" ||
		u.Path != "/realms/imaginary-bank/protocol/openid-connect/auth" || u.User != nil || u.Fragment != "" {
		return "", fmt.Errorf("unexpected local authorization endpoint")
	}
	q := u.Query()
	if q.Get("state") == "" || q.Get("nonce") == "" || q.Get("code_challenge") == "" || q.Get("code_challenge_method") != "S256" {
		return "", fmt.Errorf("missing authorization parameters")
	}
	q.Set("prompt", "login")
	u.RawQuery = q.Encode()
	return u.String(), nil
}

// GET /bff/login/callback?code=...&state=...
func (s *Server) CompleteWebLogin(
	ctx context.Context,
	req openapi.CompleteWebLoginRequestObject,
) (openapi.CompleteWebLoginResponseObject, error) {

	// Tomamos request/response del contexto (inyectado por strict middleware)
	r, ok := middleware.GetHTTPRequest(ctx)
	if !ok || r == nil {
		return openapi.CompleteWebLogin502JSONResponse(openapi.ErrorResponse{
			Code:    "INTERNAL",
			Message: "missing http request context",
		}), nil
	}
	w, ok := middleware.GetHTTPResponseWriter(ctx)
	if !ok || w == nil {
		return openapi.CompleteWebLogin502JSONResponse(openapi.ErrorResponse{
			Code:    "INTERNAL",
			Message: "missing http response context",
		}), nil
	}

	code := req.Params.Code
	state := req.Params.State
	if code == "" || state == "" {
		return openapi.CompleteWebLogin400JSONResponse(openapi.ErrorResponse{
			Code:    "BAD_REQUEST",
			Message: "missing code/state",
		}), nil
	}

	out, err := s.deps.Clients.Identity.CompleteOidcLogin(ctx, ports.CompleteOidcLoginInput{
		Code:      code,
		State:     state,
		IP:        util.GetClientIP(r),
		UserAgent: r.UserAgent(),
		Channel:   "web",
	})
	if err != nil {
		return openapi.CompleteWebLogin401JSONResponse(openapi.ErrorResponse{
			Code:    "UNAUTHORIZED",
			Message: "login rejected",
		}), nil
	}

	// Destino validado dentro de Angular.
	safePath := s.deps.Redirect.Safe(
		out.RedirectAfterLogin,
	)

	frontendURL, err := util.FrontendRedirect(
		s.deps.Config.FrontendOrigin,
		safePath,
		s.deps.Config.Env,
	)

	if err != nil {
		return openapi.CompleteWebLogin502JSONResponse(
			openapi.ErrorResponse{
				Code:    "FRONTEND_REDIRECT_ERROR",
				Message: "Frontend redirect is not configured correctly",
			},
		), nil
	}

	// Cookie de sesión + CSRF token
	if _, csrfErr := s.deps.CSRF.IssueForSession(w, out.SessionID); csrfErr != nil {
		return openapi.CompleteWebLogin502JSONResponse(openapi.ErrorResponse{Code: "INTERNAL", Message: "cannot issue csrf token"}), nil
	}
	s.deps.Cookies.Set(w, out.SessionID, out.SessionExpiresIn)

	// Evita cache
	w.Header().Set("Cache-Control", "no-store")

	return openapi.CompleteWebLogin302Response{
		Headers: openapi.CompleteWebLogin302ResponseHeaders{
			Location: frontendURL,
		},
	}, nil
}

// POST /bff/session/logout
func (s *Server) LogoutWebSession(
	ctx context.Context,
	_ openapi.LogoutWebSessionRequestObject,
) (openapi.LogoutWebSessionResponseObject, error) {
	corrId := security.CorrelationID(ctx)

	r, ok := middleware.GetHTTPRequest(ctx)
	if !ok || r == nil {
		return openapi.LogoutWebSession502JSONResponse(openapi.ErrorResponse{
			Code:    "INTERNAL",
			Message: "missing http request context",
			Details: &map[string]interface{}{"correlation_id": corrId},
		}), nil
	}
	w, ok := middleware.GetHTTPResponseWriter(ctx)
	if !ok || w == nil {
		return openapi.LogoutWebSession502JSONResponse(openapi.ErrorResponse{
			Code:    "INTERNAL",
			Message: "missing http response context",
			Details: &map[string]interface{}{"correlation_id": corrId},
		}), nil
	}

	sid, ok := ctx.Value(middleware.CtxSession).(string)
	if ok && sid != "" {
		out, err := s.deps.Clients.Identity.LogoutSession(ctx, ports.LogoutSessionInput{SessionID: sid})
		if err != nil || !out.Success {
			s.deps.Cookies.Clear(w)
			s.deps.CSRF.Clear(w)
			return openapi.LogoutWebSession502JSONResponse(openapi.ErrorResponse{Code: "UPSTREAM_ERROR", Message: "session revocation not confirmed"}), nil
		}
	}

	s.deps.Cookies.Clear(w)
	s.deps.CSRF.Clear(w)

	return openapi.LogoutWebSession204Response{
		Headers: openapi.LogoutWebSession204ResponseHeaders{
			XCorrelationId: corrId,
		},
	}, nil
}

// GET /api/v1/session/csrf
func (s *Server) GetWebCsrfToken(
	ctx context.Context,
	_ openapi.GetWebCsrfTokenRequestObject,
) (openapi.GetWebCsrfTokenResponseObject, error) {
	corrId := security.CorrelationID(ctx)

	r, ok := middleware.GetHTTPRequest(ctx)
	if !ok || r == nil {
		return openapi.GetWebCsrfToken403JSONResponse(openapi.ErrorResponse{
			Code:    "INTERNAL",
			Message: "missing http request context",
			Details: &map[string]interface{}{"correlation_id": corrId},
		}), nil
	}
	w, ok := middleware.GetHTTPResponseWriter(ctx)
	if !ok || w == nil {
		return openapi.GetWebCsrfToken403JSONResponse(openapi.ErrorResponse{
			Code:    "INTERNAL",
			Message: "missing http response context",
			Details: &map[string]interface{}{"correlation_id": corrId},
		}), nil
	}

	w.Header().Set("Cache-Control", "no-store")
	// 1) generar o recuperar el token CSRF de la respuesta
	sessionID, _ := ctx.Value(middleware.CtxSession).(string)
	tok, err := s.deps.CSRF.GetOrCreateTokenForSession(w, r, sessionID)
	if err != nil {
		return openapi.GetWebCsrfToken502JSONResponse(openapi.ErrorResponse{
			Code:    "INTERNAL",
			Message: "cannot issue csrf token",
			Details: &map[string]interface{}{"correlation_id": corrId},
		}), nil
	}

	if tok == "" {
		return openapi.GetWebCsrfToken502JSONResponse(openapi.ErrorResponse{
			Code:    "INTERNAL",
			Message: "csrf token missing after issuance",
			Details: &map[string]interface{}{"correlation_id": corrId},
		}), nil
	}

	return openapi.GetWebCsrfToken200JSONResponse{
		Body: openapi.CsrfTokenResponse{
			CsrfToken: tok,
		},
		Headers: openapi.GetWebCsrfToken200ResponseHeaders{
			XCorrelationId: corrId,
		},
	}, nil
}

// POST /bff/session/refresh
func (s *Server) RefreshWebSession(
	ctx context.Context,
	req openapi.RefreshWebSessionRequestObject,
) (openapi.RefreshWebSessionResponseObject, error) {
	_ = req.Params.XCSRFToken // validado por middleware CSRF/OpenAPI
	corrId := security.CorrelationID(ctx)
	r, ok := middleware.GetHTTPRequest(ctx)
	if !ok || r == nil {
		return openapi.RefreshWebSession502JSONResponse(openapi.ErrorResponse{
			Code:    "INTERNAL",
			Message: "missing http request context",
			Details: &map[string]interface{}{"correlation_id": corrId},
		}), nil
	}
	w, ok := middleware.GetHTTPResponseWriter(ctx)
	if !ok || w == nil {
		return openapi.RefreshWebSession502JSONResponse(openapi.ErrorResponse{
			Code:    "INTERNAL",
			Message: "missing http response context",
			Details: &map[string]interface{}{"correlation_id": corrId},
		}), nil
	}

	sid, ok := ctx.Value(middleware.CtxSession).(string)
	if !ok || sid == "" {
		return openapi.RefreshWebSession401JSONResponse(openapi.ErrorResponse{
			Code:    "UNAUTHORIZED",
			Message: "missing session",
			Details: &map[string]interface{}{"correlation_id": corrId},
		}), nil
	}

	out, err := s.deps.Clients.Identity.RefreshSession(ctx, ports.RefreshSessionInput{
		SessionID: sid,
		IP:        util.GetClientIP(r),
		UserAgent: r.UserAgent(),
	})
	if err != nil {
		// higiene: si refresh falla, limpia para forzar login
		s.deps.Cookies.Clear(w)
		s.deps.CSRF.Clear(w)

		return openapi.RefreshWebSession401JSONResponse(openapi.ErrorResponse{
			Code:    "UNAUTHORIZED",
			Message: "session refresh rejected",
			Details: &map[string]interface{}{"correlation_id": corrId},
		}), nil
	}

	// rota cookie y CSRF vinculado a la nueva session
	if _, csrfErr := s.deps.CSRF.IssueForSession(w, out.SessionID); csrfErr != nil {
		return openapi.RefreshWebSession502JSONResponse(openapi.ErrorResponse{Code: "INTERNAL", Message: "cannot issue csrf token"}), nil
	}
	s.deps.Cookies.Set(w, out.SessionID, out.SessionExpiresIn)
	w.Header().Set("Cache-Control", "no-store")

	return openapi.RefreshWebSession200JSONResponse{
		Body: openapi.RefreshSessionResponse{
			SessionExpiresIn: out.SessionExpiresIn,
		},
		Headers: openapi.RefreshWebSession200ResponseHeaders{
			XCorrelationId: corrId,
		},
	}, nil
}
