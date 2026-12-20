package com.tagokoder.identity.infra.security.authz;

public enum AuthzMode {
  PUBLIC,       // reserved; local interceptor denies
  SERVICE_ONLY, // verified service + method-specific scope
  AUTHN_ONLY,   // verified end-user token
  AUTHZ         // token + policy evaluation
}
