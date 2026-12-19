use axum::{extract::State, http::{HeaderMap, StatusCode}, routing::{get, post}, Json, Router};
use cedar_policy::{Authorizer, Context, Decision, Entities, EntityUid, PolicySet, Request, Schema, Validator, ValidationMode};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::{env, fs, str::FromStr, sync::Arc};

struct AppState { policies: PolicySet, shared_key: String }

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct DecisionRequest {
    principal: String,
    action: String,
    resource: String,
    entities: Value,
    #[serde(default)] context: Value,
}
#[derive(Serialize)]
struct DecisionResponse { decision: &'static str, reason: &'static str }

async fn health() -> &'static str { "ok" }

async fn authorize(
    State(state): State<Arc<AppState>>,
    headers: HeaderMap,
    Json(input): Json<DecisionRequest>,
) -> (StatusCode, Json<DecisionResponse>) {
    // This shared key authenticates a known service, not a user.
    // Service MUST validate JWT and obtain ownership from database.
    if headers.get("x-pdp-key").and_then(|h| h.to_str().ok()) != Some(state.shared_key.as_str()) {
        return (StatusCode::UNAUTHORIZED, Json(DecisionResponse { decision: "DENY", reason: "unauthorized_service" }));
    }
    let result = (|| -> Result<Decision, String> {
        let principal = EntityUid::from_str(&input.principal).map_err(|e| e.to_string())?;
        let action = EntityUid::from_str(&input.action).map_err(|e| e.to_string())?;
        let resource = EntityUid::from_str(&input.resource).map_err(|e| e.to_string())?;
        let context = Context::from_json_value(
            if input.context.is_null() { serde_json::json!({}) } else { input.context }, None
        ).map_err(|e| e.to_string())?;
        let entities = Entities::from_json_value(input.entities, None).map_err(|e| e.to_string())?;
        let request = Request::new(principal, action, resource, context, None).map_err(|e| e.to_string())?;
        let response = Authorizer::new().is_authorized(&request, &state.policies, &entities);
        // Treat any evaluator error as DENY even if a permit otherwise exists.
        if response.diagnostics().errors().next().is_some() { return Ok(Decision::Deny); }
        Ok(response.decision())
    })();
    match result {
        Ok(Decision::Allow) => (StatusCode::OK, Json(DecisionResponse { decision: "ALLOW", reason: "policy_allow" })),
        Ok(Decision::Deny) => (StatusCode::OK, Json(DecisionResponse { decision: "DENY", reason: "policy_deny" })),
        Err(_) => (StatusCode::BAD_REQUEST, Json(DecisionResponse { decision: "DENY", reason: "invalid_request" })),
    }
}

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let shared_key = env::var("PDP_SHARED_KEY")?;
    if shared_key.len() < 32 { return Err("PDP_SHARED_KEY must contain at least 32 characters".into()); }
    let policies: PolicySet = fs::read_to_string("/policies/bank.cedar")?.parse()?;
    let schema = Schema::from_json_str(&fs::read_to_string("/policies/schema.json")?)?;
    let validator = Validator::new(schema);
    let validation = validator.validate(&policies, ValidationMode::Strict);
    if !validation.validation_passed() {
        return Err(format!("Cedar policy validation failed: {:?}", validation.validation_errors().collect::<Vec<_>>()).into());
    }
    let state = Arc::new(AppState { policies, shared_key });
    let app = Router::new()
        .route("/health", get(health))
        .route("/authorize", post(authorize))
        .with_state(state)
        .layer(axum::extract::DefaultBodyLimit::max(128 * 1024));
    let listener = tokio::net::TcpListener::bind("0.0.0.0:8088").await?;
    axum::serve(listener, app).await?;
    Ok(())
}
