
package com.tagokoder.account.infra.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.tagokoder.account.domain.port.out.AccountRepositoryPort;
import com.tagokoder.account.infra.security.authz.AccountResourceTemplates;
import com.tagokoder.account.infra.security.authz.RouteAuthzRegistry;

@Configuration
public class GrpcSecurityConfig {

    @Bean
    public RouteAuthzRegistry routeAuthzRegistry() {
        return new RouteAuthzRegistry();
    }

    @Bean
    public AccountResourceTemplates accountResourceTemplates(
            AccountRepositoryPort accountRepo) {

        return new AccountResourceTemplates(accountRepo);
    }
}
