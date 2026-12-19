// bff/internal/util/frontend_redirect.go
package util

import (
	"fmt"
	"net/url"
	"strings"
)

// frontendRedirect construye una URL hacia la SPA usando
// exclusivamente el origen configurado en el servidor.
//
// El destino interno debe haber pasado previamente
// por RedirectPolicy.Safe().
func FrontendRedirect(
	frontendOrigin string,
	target string,
	env string,
) (string, error) {

	if frontendOrigin == "" {
		return "", fmt.Errorf(
			"FRONTEND_ORIGIN is required",
		)
	}

	origin, err := url.Parse(frontendOrigin)
	if err != nil {
		return "", fmt.Errorf(
			"invalid FRONTEND_ORIGIN: %w",
			err,
		)
	}

	if origin.Host == "" ||
		origin.User != nil ||
		origin.RawQuery != "" ||
		origin.Fragment != "" ||
		(origin.Path != "" && origin.Path != "/") {

		return "", fmt.Errorf(
			"FRONTEND_ORIGIN must contain only scheme and host",
		)
	}

	if env == "local" {
		hostname := origin.Hostname()

		if origin.Scheme != "http" &&
			origin.Scheme != "https" {
			return "", fmt.Errorf(
				"invalid local frontend scheme",
			)
		}

		if origin.Scheme == "http" &&
			hostname != "localhost" &&
			hostname != "127.0.0.1" {
			return "", fmt.Errorf(
				"local HTTP frontend must use loopback",
			)
		}

	} else if origin.Scheme != "https" {
		return "", fmt.Errorf(
			"HTTPS frontend origin required outside local",
		)
	}

	if !strings.HasPrefix(target, "/") ||
		strings.HasPrefix(target, "//") {
		return "", fmt.Errorf(
			"invalid frontend redirect target",
		)
	}

	destination, err := url.Parse(target)
	if err != nil ||
		destination.IsAbs() ||
		destination.Host != "" ||
		destination.User != nil {

		return "", fmt.Errorf(
			"frontend redirect must be relative to its origin",
		)
	}

	result := url.URL{
		Scheme:   origin.Scheme,
		Host:     origin.Host,
		Path:     destination.Path,
		RawQuery: destination.RawQuery,
	}

	return result.String(), nil
}
