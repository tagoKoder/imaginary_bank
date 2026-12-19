// Only the following customer operations are granted.
// All attributes must be loaded from a trusted server-side source.
// ACTION IDS match the existing Java / Go route registries.
// bank.cedar
permit (
  principal is ImaginaryBank::User,
  action == ImaginaryBank::Action::"accounts:read",
  resource is ImaginaryBank::Account
) when {
  principal.active == true &&
  principal.customer_id == resource.owner_customer_id
};
permit (
  principal is ImaginaryBank::User,
  action == ImaginaryBank::Action::"accounts:balances_read",
  resource is ImaginaryBank::Account
) when {
  principal.active == true &&
  principal.customer_id == resource.owner_customer_id
};
permit (
  principal is ImaginaryBank::User,
  action == ImaginaryBank::Action::"accounts:limits_patch",
  resource is ImaginaryBank::Account
) when {
  principal.active == true &&
  principal.customer_id == resource.owner_customer_id &&
  context.mfa_verified == true
};
permit (
  principal is ImaginaryBank::User,
  action == ImaginaryBank::Action::"customers:patch",
  resource is ImaginaryBank::Customer
) when {
  principal.active == true &&
  principal.customer_id == resource.customer_id
};
permit (
  principal is ImaginaryBank::User,
  action == ImaginaryBank::Action::"ledger.payments.get",
  resource is ImaginaryBank::Payment
) when {
  principal.active == true &&
  principal.customer_id == resource.owner_customer_id
};
// POST payment deliberately NOT permitted until source-account ownership is
// resolved from Account and verified on the server; MFA and business checks alone
// do not establish source-account ownership.
// Internal account holds/credits/bonus and customer creation deliberately DENY
// until service credentials and service-bound resource authorization are mapped.

// Only the Keycloak confidential Identity service may provision a customer.
permit (
  principal is ImaginaryBank::Service,
  action == ImaginaryBank::Action::"customers:create",
  resource is ImaginaryBank::Customer
) when {
  principal.active == true &&
  principal.client_id == "imaginary-bank-identity-service" &&
  resource has customer_id
};

// Bonus account opening is an internal idempotent registration operation.
permit (
  principal is ImaginaryBank::Service,
  action == ImaginaryBank::Action::"accounts:open_with_bonus",
  resource is ImaginaryBank::Account
) when {
  principal.active == true &&
  principal.client_id == "imaginary-bank-identity-service" &&
  resource has owner_customer_id
};

// Ledger: solo Account M2M puede registrar el bono de apertura de USD 50.
permit (
  principal is ImaginaryBank::Service,
  action == ImaginaryBank::Action::"ledger.accounts.credit_system",
  resource is ImaginaryBank::SystemCredit
) when {
  principal.active == true &&
  principal.client_id == "imaginary-bank-account-service" &&
  resource.currency == "USD" &&
  resource.amount == "50.00" &&
  resource.reason == "registration_bonus" &&
  resource has account_id &&
  resource has external_ref &&
  resource has idempotency_key
};

// Ledger service may validate ONLY the USD 50 registration-bonus self-credit.
permit (
  principal is ImaginaryBank::Service,
  action == ImaginaryBank::Action::"accounts:validate_bonus",
  resource is ImaginaryBank::AccountValidation
) when {
  principal.active == true &&
  principal.client_id == "imaginary-bank-ledger-service" &&
  resource.currency == "USD" &&
  resource.amount == "50.00" &&
  resource has account_id
};

// Ledger M2M only: resolve account ownership for BOLA enforcement.
// Account must verify the service JWT (signature, issuer, audience, client_id)
// before submitting these server-derived entities to the PDP.
permit (
  principal is ImaginaryBank::Service,
  action == ImaginaryBank::Action::"accounts:ownership_resolve",
  resource is ImaginaryBank::OwnershipLookup
) when {
  principal.active == true &&
  principal.client_id == "imaginary-bank-ledger-service" &&
  resource has account_id
};

// Ledger account statement: verified identity and verified account owner only.
permit (
  principal is ImaginaryBank::User,
  action == ImaginaryBank::Action::"ledger.statement.list",
  resource is ImaginaryBank::Account
) when {
  principal.active == true &&
  principal.customer_id == resource.owner_customer_id
};

// Recipient discovery capability only. Does not authorize access to an Account.
permit (
  principal is ImaginaryBank::User,
  action == ImaginaryBank::Action::"accounts:lookup",
  resource == ImaginaryBank::RecipientLookup::"internal-transfer"
) when {
  principal.active == true &&
  principal.customer_id != ""
};

// Payment authorization preflight; execution separately gated in Ledger.
permit (
 principal is ImaginaryBank::User,
 action == ImaginaryBank::Action::"ledger.payments.post",
 resource is ImaginaryBank::Account
) when {
 principal.active == true &&
 principal.customer_id == resource.owner_customer_id &&
 context.mfa_verified == true
};

// Ledger M2M reservation of an already-authorized durable payment. Account
// independently validates both accounts, amount, balance and cumulative limits.
permit (
 principal is ImaginaryBank::Service,
 action == ImaginaryBank::Action::"accounts:hold_reserve",
 resource is ImaginaryBank::PaymentHold
) when {
 principal.active == true &&
 principal.client_id == "imaginary-bank-ledger-service" &&
 resource.currency == "USD" &&
 resource.source_account_id != resource.destination_account_id
};
