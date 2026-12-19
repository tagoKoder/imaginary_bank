// ledger/internal/infra/security/cedar/client.go
package cedar

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/url"
	"strings"
	"time"
)

// Request is a transport DTO. Populate it exclusively from validated JWT and trusted resource lookups.
type Request struct {
	Principal string `json:"principal"`
	Action    string `json:"action"`
	Resource  string `json:"resource"`
	Entities  any    `json:"entities"`
	Context   any    `json:"context"`
}

type Response struct {
	Decision string `json:"decision"`
	Reason   string `json:"reason"`
}

type Client struct {
	endpoint string
	key      string
	http     *http.Client
}

func New(baseURL, key string) (*Client, error) {
	if len(key) < 32 {
		return nil, errors.New("PDP_SHARED_KEY is missing or too short")
	}
	u, e := url.Parse(baseURL)
	if e != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
		return nil, errors.New("invalid PDP URL")
	}
	return &Client{endpoint: strings.TrimRight(baseURL, "/") + "/authorize", key: key, http: &http.Client{Timeout: 3 * time.Second}}, nil
}

// Allow fails closed on all transport, parsing and PDP errors.
func (c *Client) Allow(ctx context.Context, input Request) bool {
	if c == nil || input.Principal == "" || input.Action == "" || input.Resource == "" || input.Entities == nil {
		return false
	}
	body, err := json.Marshal(input)
	if err != nil {
		return false
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.endpoint, bytes.NewReader(body))
	if err != nil {
		return false
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("x-pdp-key", c.key)
	resp, err := c.http.Do(req)
	if err != nil {
		return false
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return false
	}
	var result Response
	if err := json.NewDecoder(resp.Body).Decode(&result); err != nil {
		return false
	}
	return result.Decision == "ALLOW"
}
