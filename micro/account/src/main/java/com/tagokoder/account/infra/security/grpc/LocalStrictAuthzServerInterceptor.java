package com.tagokoder.account.infra.security.grpc;

import com.tagokoder.account.infra.security.authz.AuthzMode;
import com.tagokoder.account.infra.security.authz.RouteAuthzRegistry;
import io.grpc.*;

/** Temporary fail-closed local gate. NOT a Cedar adapter. */
public final class LocalStrictAuthzServerInterceptor implements ServerInterceptor {
  private final RouteAuthzRegistry registry = new RouteAuthzRegistry();
  @Override
  public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
      ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
    String route = call.getMethodDescriptor().getFullMethodName();
    if (route.startsWith("grpc.health.v1.Health/") || route.startsWith("grpc.reflection.v1alpha.ServerReflection/")) {
      return next.startCall(call, headers);
    }
    var def = registry.get(route);
    if (def != null && def.mode() == AuthzMode.PUBLIC && !def.critical()) {
      return next.startCall(call, headers);
    }
    call.close(Status.PERMISSION_DENIED.withDescription("Cedar adapter not yet configured"), new Metadata());
    return new ServerCall.Listener<>() {};
  }
}
