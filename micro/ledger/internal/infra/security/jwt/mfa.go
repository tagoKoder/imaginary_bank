package jwtvalidator

// The trusted issuer must emit AMR from successful authentication executions.
// Require an array of strings; never infer MFA from ACR or a user attribute.
func verifiedMFA(raw any) bool {
	var methods []string
	switch v := raw.(type) {
	case []any:
		for _, item := range v {
			method, ok := item.(string)
			if !ok {
				return false
			}
			methods = append(methods, method)
		}
	case []string:
		methods = v
	default:
		return false
	}
	var pwd, otp, mfa bool
	for _, method := range methods {
		switch method {
		case "pwd":
			pwd = true
		case "otp":
			otp = true
		case "mfa":
			mfa = true
		}
	}
	return mfa || (pwd && otp)
}
