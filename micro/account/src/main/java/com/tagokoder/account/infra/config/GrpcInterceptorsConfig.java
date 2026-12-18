
package com.tagokoder.account.infra.config;

import java.util.List;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Configuration;

import com.tagokoder.account.infra.security.grpc.CorrelationServerInterceptor;

import io.grpc.ServerInterceptor;
import net.devh.boot.grpc.server.interceptor.GlobalServerInterceptorConfigurer;

@Configuration
public class GrpcInterceptorsConfig
        implements GlobalServerInterceptorConfigurer {

    private final CorrelationServerInterceptor correlation;
    private final ServerInterceptor authz;

    public GrpcInterceptorsConfig(
            CorrelationServerInterceptor correlation,
            @Qualifier("authzInterceptor") ServerInterceptor authz) {

        this.correlation = correlation;
        this.authz = authz;
    }

    @Override
    public void configureServerInterceptors(
            List<ServerInterceptor> interceptors) {

        interceptors.add(correlation);
        interceptors.add(authz);
    }
}
