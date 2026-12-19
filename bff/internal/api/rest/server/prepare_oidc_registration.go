// bff/internal/api/rest/server/prepare_oidc_registration.go
package server

import (
	"context"
	"net/url"
	"strings"

	"log"

	openapi "github.com/tagoKoder/bff/internal/api/rest/gen/openapi"
	"github.com/tagoKoder/bff/internal/api/rest/middleware"
	"github.com/tagoKoder/bff/internal/client/ports"
)

func (s *Server) PrepareOidcRegistration(
	ctx context.Context,
	req openapi.PrepareOidcRegistrationRequestObject,
) (openapi.PrepareOidcRegistrationResponseObject, error) {
	redirect := "/app"
	if req.Params.Redirect != nil && *req.Params.Redirect != "" {
		redirect = *req.Params.Redirect
	}
	redirect = s.deps.Redirect.Safe(redirect)

	out, err := s.deps.Clients.Identity.StartOidcLogin(ctx, ports.StartOidcLoginInput{
		Channel:            "web",
		RedirectAfterLogin: redirect,
	})
	if err != nil {
		return openapi.PrepareOidcRegistration502JSONResponse(openapi.ErrorResponse{
			Code: "UPSTREAM_ERROR", Message: "Identity could not prepare OIDC registration",
		}), nil
	}

	// Compare against the server-configured issuer; never accept a caller-provided URL.
	expectedIssuer := strings.TrimRight(s.deps.Config.OIDCIssuer, "/")
	issuerURL, issuerErr := url.Parse(expectedIssuer)
	authorizationURL, authErr := url.Parse(out.AuthorizationURL)
	if expectedIssuer == "" {
		log.Printf("oidc.prepare.failed reason=missing_issuer_config")
	}

	if issuerErr != nil || authErr != nil {
		log.Printf("oidc.prepare.failed reason=url_parse_error")
	}
	if expectedIssuer == "" || issuerErr != nil || authErr != nil ||
		issuerURL.Host == "" || authorizationURL.Host == "" ||
		authorizationURL.User != nil || authorizationURL.Fragment != "" ||
		authorizationURL.Scheme != issuerURL.Scheme ||
		authorizationURL.Host != issuerURL.Host ||
		authorizationURL.Path != issuerURL.Path+"/protocol/openid-connect/auth" ||
		(issuerURL.Scheme != "https" &&
			!(issuerURL.Scheme == "http" && issuerURL.Hostname() == "auth.imaginarybank.test")) {
		log.Printf(
			"oidc.prepare.failed reason=authorization_url_mismatch "+
				"issuer_configured=%t scheme_match=%t host_match=%t path_match=%t",
			expectedIssuer != "",
			issuerErr == nil && authErr == nil &&
				authorizationURL.Scheme == issuerURL.Scheme,
			issuerErr == nil && authErr == nil &&
				authorizationURL.Host == issuerURL.Host,
			issuerErr == nil && authErr == nil &&
				authorizationURL.Path ==
					issuerURL.Path+"/protocol/openid-connect/auth",
		)
		return openapi.PrepareOidcRegistration502JSONResponse(openapi.ErrorResponse{
			Code: "OIDC_CONFIGURATION_ERROR", Message: "Invalid authorization server URL",
		}), nil
	}

	params := authorizationURL.Query()
	if params.Get("state") == "" || params.Get("nonce") == "" ||
		params.Get("code_challenge") == "" ||
		params.Get("code_challenge_method") != "S256" ||
		params.Get("redirect_uri") == "" {
		log.Printf(
			"oidc.prepare.failed reason=missing_oidc_parameters "+
				"state=%t nonce=%t challenge=%t s256=%t redirect_uri=%t",
			params.Get("state") != "",
			params.Get("nonce") != "",
			params.Get("code_challenge") != "",
			params.Get("code_challenge_method") == "S256",
			params.Get("redirect_uri") != "",
		)
		return openapi.PrepareOidcRegistration502JSONResponse(openapi.ErrorResponse{
			Code: "OIDC_CONFIGURATION_ERROR", Message: "Invalid OIDC authorization parameters",
		}), nil
	}
	params.Set("prompt", "create")
	authorizationURL.RawQuery = params.Encode()

	responseWriter, ok := middleware.GetHTTPResponseWriter(ctx)
	if !ok {
		return openapi.PrepareOidcRegistration502JSONResponse(openapi.ErrorResponse{
			Code: "INTERNAL", Message: "Missing response context",
		}), nil
	}
	responseWriter.Header().Set("Cache-Control", "no-store")

	return openapi.PrepareOidcRegistration200JSONResponse{
		Body: openapi.OidcAuthorizationResponse{
			AuthorizationUrl: authorizationURL.String(),
		},
		Headers: openapi.PrepareOidcRegistration200ResponseHeaders{
			CacheControl: "no-store",
		},
	}, nil
}
