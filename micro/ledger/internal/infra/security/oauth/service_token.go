package oauth

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"strings"
	"sync"
	"time"
)

// Provider obtains and caches client_credentials access tokens. Never log
// access tokens, client secrets, Basic credentials or response bodies.
type Provider struct {
	endpoint   string
	clientID   string
	secret     string
	scope      string
	httpClient *http.Client
	mu         sync.Mutex
	cached     string
	expiresAt  time.Time
}

func NewProvider(endpoint, clientID, secret, scope string) (*Provider, error) {
	u, err := url.Parse(strings.TrimSpace(endpoint))
	if err != nil || u == nil || u.Host == "" || (u.Scheme != "https" && u.Scheme != "http") {
		return nil, errors.New("invalid OIDC_SERVICE_TOKEN_URL")
	}
	if u.Scheme == "http" && os.Getenv("APP_ENV") != "local" {
		return nil, errors.New("service OAuth token URL must use HTTPS outside local")
	}
	if strings.TrimSpace(clientID) == "" || strings.TrimSpace(secret) == "" {
		return nil, errors.New("OIDC_SERVICE_CLIENT_ID and OIDC_SERVICE_CLIENT_SECRET are required")
	}
	return &Provider{
		endpoint: u.String(), clientID: clientID, secret: secret,
		scope:      strings.TrimSpace(scope),
		httpClient: &http.Client{Timeout: 8 * time.Second},
	}, nil
}

func (p *Provider) AccessToken(ctx context.Context) (string, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.cached != "" && time.Now().Before(p.expiresAt) {
		return p.cached, nil
	}
	values := url.Values{"grant_type": {"client_credentials"}}
	if p.scope != "" {
		values.Set("scope", p.scope)
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, p.endpoint, strings.NewReader(values.Encode()))
	if err != nil {
		return "", err
	}
	basic := base64.StdEncoding.EncodeToString([]byte(p.clientID + ":" + p.secret))
	req.Header.Set("Authorization", "Basic "+basic)
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	req.Header.Set("Accept", "application/json")
	resp, err := p.httpClient.Do(req)
	if err != nil {
		return "", fmt.Errorf("service token request: %w", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return "", fmt.Errorf("service token endpoint HTTP %d", resp.StatusCode)
	}
	var body struct {
		AccessToken string `json:"access_token"`
		TokenType   string `json:"token_type"`
		ExpiresIn   int64  `json:"expires_in"`
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 64*1024)).Decode(&body); err != nil {
		return "", errors.New("invalid OAuth token response")
	}
	if body.AccessToken == "" || !strings.EqualFold(body.TokenType, "Bearer") || body.ExpiresIn <= 1 {
		return "", errors.New("OAuth token response lacks valid access token or expiry")
	}
	safety := body.ExpiresIn / 10
	if safety < 1 {
		safety = 1
	}
	if safety > 30 {
		safety = 30
	}
	p.cached = body.AccessToken
	p.expiresAt = time.Now().Add(time.Duration(body.ExpiresIn-safety) * time.Second)
	return p.cached, nil
}
