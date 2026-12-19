
package com.tagokoder.account.infra.security.authz;

import java.util.Map;

public class RouteAuthzRegistry {

    // Recursos de usuarios
    public static final String T_ACCOUNTS_OF_SELF = "ACCOUNTS_OF_SELF";
    public static final String T_ACCOUNT_BY_ID = "ACCOUNT_BY_ID";
    public static final String T_ACCOUNT_CREATE = "ACCOUNT_CREATE";
    public static final String T_CUSTOMER_CREATE = "CUSTOMER_CREATE";
    public static final String T_CUSTOMER_PATCH = "CUSTOMER_PATCH";

    // Recursos de operaciones internas
    public static final String T_HOLD_ACCOUNT_BY_ID = "HOLD_ACCOUNT_BY_ID";
    public static final String T_ACCOUNT_OPEN_BONUS = "ACCOUNT_OPEN_BONUS";

    // Recurso exclusivo para consulta interna de titularidad.
    // No debe utilizarse como prueba de propiedad por sí mismo.
    public static final String T_ACCOUNT_OWNERSHIP_LOOKUP =
            "ACCOUNT_OWNERSHIP_LOOKUP";

    public static final String RESOLVE_ACCOUNT_OWNERSHIP_ROUTE =
            "bank.accounts.v1.InternalAccountsService/ResolveAccountOwnership";

    public static final String T_RECIPIENT_LOOKUP = "RECIPIENT_LOOKUP";
    public static final String RECIPIENT_LOOKUP_ROUTE =
            "bank.accounts.v1.AccountsService/GetAccountByNumber";

    private final Map<String, RouteDef> routes = Map.ofEntries(

        // ---------------------------------------------------------
        // Accounts - operaciones de usuarios
        // ---------------------------------------------------------

        Map.entry(
            RECIPIENT_LOOKUP_ROUTE,
            new RouteDef("accounts:lookup", false, AuthzMode.AUTHZ, true,
                T_RECIPIENT_LOOKUP)
        ),

        Map.entry(
            "bank.accounts.v1.AccountsService/ListAccounts",
            new RouteDef(
                "accounts:read",
                false,
                AuthzMode.AUTHZ,
                true,
                T_ACCOUNTS_OF_SELF
            )
        ),

        Map.entry(
            "bank.accounts.v1.AccountsService/GetAccountBalances",
            new RouteDef(
                "accounts:balances_read",
                false,
                AuthzMode.AUTHZ,
                true,
                T_ACCOUNT_BY_ID
            )
        ),

        Map.entry(
            "bank.accounts.v1.AccountsService/PatchAccountLimits",
            new RouteDef(
                "accounts:limits_patch",
                true,
                AuthzMode.AUTHZ,
                true,
                T_ACCOUNT_BY_ID
            )
        ),

        Map.entry(
            "bank.accounts.v1.AccountsService/CreateAccount",
            new RouteDef(
                "accounts:create",
                true,
                AuthzMode.AUTHZ,
                true,
                T_ACCOUNT_CREATE
            )
        ),

        // ---------------------------------------------------------
        // Customers
        // ---------------------------------------------------------

        Map.entry(
            "bank.accounts.v1.CustomersService/CreateCustomer",
            new RouteDef(
                "customers:create",
                true,
                AuthzMode.AUTHZ,
                false,
                T_CUSTOMER_CREATE
            )
        ),

        Map.entry(
            "bank.accounts.v1.CustomersService/PatchCustomer",
            new RouteDef(
                "customers:patch",
                true,
                AuthzMode.AUTHZ,
                true,
                T_CUSTOMER_PATCH
            )
        ),

        // ---------------------------------------------------------
        // Internal Accounts
        // ---------------------------------------------------------

        Map.entry(
            "bank.accounts.v1.InternalAccountsService/ValidateAccountsAndLimits",
            new RouteDef(
                "accounts:validate",
                false,
                AuthzMode.AUTHZ,
                true,
                T_ACCOUNT_BY_ID
            )
        ),

        Map.entry(
            "bank.accounts.v1.InternalAccountsService/ReserveHold",
            new RouteDef(
                "accounts:hold_reserve",
                true,
                AuthzMode.AUTHZ,
                true,
                T_HOLD_ACCOUNT_BY_ID
            )
        ),

        Map.entry(
            "bank.accounts.v1.InternalAccountsService/ReleaseHold",
            new RouteDef(
                "accounts:hold_release",
                true,
                AuthzMode.AUTHZ,
                true,
                T_HOLD_ACCOUNT_BY_ID
            )
        ),

        Map.entry(
            "bank.accounts.v1.InternalAccountsService/OpenAccountWithOpeningBonus",
            new RouteDef(
                "accounts:open_with_bonus",
                true,
                AuthzMode.AUTHZ,
                false,
                T_ACCOUNT_OPEN_BONUS
            )
        ),

        // ---------------------------------------------------------
        // Internal M2M - Ledger -> Account
        // ---------------------------------------------------------

        Map.entry(
            RESOLVE_ACCOUNT_OWNERSHIP_ROUTE,
            new RouteDef(
                "accounts:ownership_resolve",
                false,
                AuthzMode.AUTHZ,
                false,
                T_ACCOUNT_OWNERSHIP_LOOKUP
            )
        )
    );

    public RouteDef get(String fullMethodName) {
        if (fullMethodName == null || fullMethodName.isBlank()) {
            return null;
        }

        // Account usa nombres sin "/" inicial.
        // gRPC suele entregar "/package.Service/Method".
        String normalized = fullMethodName.startsWith("/")
                ? fullMethodName.substring(1)
                : fullMethodName;

        // Ruta desconocida => fail-closed.
        return routes.get(normalized);
    }
}
