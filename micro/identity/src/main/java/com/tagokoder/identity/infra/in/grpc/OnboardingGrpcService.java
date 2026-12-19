
package com.tagokoder.identity.infra.in.grpc;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import com.google.protobuf.Timestamp;

import com.tagokoder.identity.domain.model.kyc.KycDocumentKind;
import com.tagokoder.identity.domain.model.kyc.UploadHeader;

import com.tagokoder.identity.domain.port.in.ActivateRegistrationUseCase;
import com.tagokoder.identity.domain.port.in.ConfirmRegistrationKycUseCase;
import com.tagokoder.identity.domain.port.in.StartRegistrationUseCase;

import com.tagokoder.identity.infra.security.grpc.CorrelationServerInterceptor;

import bank.identity.v1.ActivateRegistrationRequest;
import bank.identity.v1.ActivateRegistrationResponse;
import bank.identity.v1.ActivatedAccount;
import bank.identity.v1.ConfirmRegistrationKycRequest;
import bank.identity.v1.ConfirmRegistrationKycResponse;
import bank.identity.v1.Header;
import bank.identity.v1.OnboardingServiceGrpc;
import bank.identity.v1.PresignedUpload;
import bank.identity.v1.RegistrationState;
import bank.identity.v1.StartRegistrationRequest;
import bank.identity.v1.StartRegistrationResponse;

import io.grpc.stub.StreamObserver;
import net.devh.boot.grpc.server.service.GrpcService;

import static com.tagokoder.identity.infra.in.grpc.validation.OnboardingGrpcValidators.*;
import com.tagokoder.identity.domain.port.in.VerifyRegistrationEmailUseCase;
import bank.identity.v1.VerifyRegistrationEmailRequest;
import bank.identity.v1.VerifyRegistrationEmailResponse;
import bank.identity.v1.LinkRegistrationIdentityRequest;
import bank.identity.v1.LinkRegistrationIdentityResponse;
import java.util.UUID;
import com.tagokoder.identity.domain.port.in.LinkRegistrationIdentityUseCase;


@GrpcService
public class OnboardingGrpcService
        extends OnboardingServiceGrpc.OnboardingServiceImplBase {

    private final StartRegistrationUseCase startRegistration;
    private final ConfirmRegistrationKycUseCase confirmKyc;
    private final ActivateRegistrationUseCase activateRegistrationUseCase;
    private final VerifyRegistrationEmailUseCase verifyRegistrationEmail;
    private final LinkRegistrationIdentityUseCase linkRegistrationIdentityUseCase;

    public OnboardingGrpcService(
            StartRegistrationUseCase startRegistration,
            ConfirmRegistrationKycUseCase confirmKyc,
            ActivateRegistrationUseCase activateRegistrationUseCase,
            VerifyRegistrationEmailUseCase verifyRegistrationEmail,
            LinkRegistrationIdentityUseCase linkRegistrationIdentityUseCase) {

        this.startRegistration = startRegistration;
        this.confirmKyc = confirmKyc;
        this.activateRegistrationUseCase = activateRegistrationUseCase;
        this.verifyRegistrationEmail = verifyRegistrationEmail;
        this.linkRegistrationIdentityUseCase = linkRegistrationIdentityUseCase;
    }

    @Override
    public void startRegistration(
            StartRegistrationRequest request,
            StreamObserver<StartRegistrationResponse> responseObserver) {

        var cmd = toStartRegistrationCommand(request);

        var res = startRegistration.start(cmd);

        StartRegistrationResponse.Builder builder =
                StartRegistrationResponse.newBuilder()
                        .setRegistrationId(
                                res.registrationId().toString())
                        .setState(toProtoState(res.state()))
                        .setCreatedAt(toTs(res.createdAt()))
                        .setRegistrationToken(
                                res.registrationToken());

        for (var u : res.uploads()) {

            PresignedUpload upload =
                    PresignedUpload.newBuilder()
                            .setDocType(toProtoKind(u.kind()))
                            .setBucket(u.bucket())
                            .setKey(u.key())
                            .setUploadUrl(u.putUrl())
                            .addAllHeaders(
                                    toProtoHeaders(u.requiredHeaders()))
                            .setExpiresInSeconds(
                                    propsKycExpiresSeconds(res, u))
                            .setMaxBytes(u.maxBytes())
                            .setContentType(
                                    u.requiredContentType() == null
                                            ? ""
                                            : u.requiredContentType())
                            .build();

            builder.addUploads(upload);
        }

        responseObserver.onNext(builder.build());
        responseObserver.onCompleted();
    }


    @Override
    public void verifyRegistrationEmail(
            VerifyRegistrationEmailRequest request,
            StreamObserver<VerifyRegistrationEmailResponse> responseObserver) {

        var result = verifyRegistrationEmail.verifyEmail(
                new VerifyRegistrationEmailUseCase.VerifyEmailCommand(
                        java.util.UUID.fromString(request.getRegistrationId()),
                        request.getRegistrationToken(),
                        request.getOtpCode()
                )
        );

        VerifyRegistrationEmailResponse response =
                VerifyRegistrationEmailResponse.newBuilder()
                        .setRegistrationId(
                                result.registrationId().toString())
                        .setVerified(result.verified())
                        .build();

        responseObserver.onNext(response);
        responseObserver.onCompleted();
    }


    @Override
    public void linkRegistrationIdentity(
            LinkRegistrationIdentityRequest request,
            StreamObserver<LinkRegistrationIdentityResponse> responseObserver) {

        if (request.getRegistrationId().isBlank()) {
            throw new IllegalArgumentException(
                    "registration_id is required"
            );
        }

        if (request.getRegistrationToken().isBlank()) {
            throw new SecurityException(
                    "Registration credential is required"
            );
        }

        UUID registrationId;

        try {
            registrationId = UUID.fromString(
                    request.getRegistrationId()
            );
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(
                    "Invalid registration_id"
            );
        }

        var command =
                new LinkRegistrationIdentityUseCase
                        .LinkRegistrationIdentityCommand(
                                registrationId,
                                request.getRegistrationToken()
                        );

        var result = linkRegistrationIdentityUseCase.link(command);

        LinkRegistrationIdentityResponse response =
                LinkRegistrationIdentityResponse.newBuilder()
                        .setRegistrationId(
                                result.registrationId().toString()
                        )
                        .setLinked(result.linked())
                        .build();

        responseObserver.onNext(response);
        responseObserver.onCompleted();
    }



    @Override
    public void confirmRegistrationKyc(
            ConfirmRegistrationKycRequest request,
            StreamObserver<ConfirmRegistrationKycResponse> responseObserver) {

        var input = toConfirmKycInput(request);

        var command =
                new ConfirmRegistrationKycUseCase.ConfirmRegistrationKycCommand(
                        input.registrationId(),
                        input.objects(),
                        request.getRegistrationToken()
                );

        var result = confirmKyc.confirm(command);

        ConfirmRegistrationKycResponse response =
                ConfirmRegistrationKycResponse.newBuilder()
                        .setRegistrationId(
                                result.registrationId().toString())
                        .setState(toProtoState(result.state()))
                        .setConfirmedAt(toTs(result.updatedAt()))
                        .build();

        responseObserver.onNext(response);
        responseObserver.onCompleted();
    }

    @Override
    public void activateRegistration(
            ActivateRegistrationRequest request,
            StreamObserver<ActivateRegistrationResponse> responseObserver) {

        String correlationId =
                CorrelationServerInterceptor.getCorrelationId();

        var command = toActivateCommand(request, correlationId);

        var result =
                activateRegistrationUseCase.activate(command);

        var builder =
                ActivateRegistrationResponse.newBuilder()
                        .setRegistrationId(
                                result.registrationId().toString())
                        .setState(
                                RegistrationState.REGISTRATION_STATE_ACTIVATED)
                        .setCustomerId(
                                result.customerId() == null
                                        ? ""
                                        : result.customerId())
                        .setPrimaryAccountId(
                                result.primaryAccountId() == null
                                        ? ""
                                        : result.primaryAccountId())
                        .setActivationRef(
                                result.activationRef() == null
                                        ? ""
                                        : result.activationRef())
                        .setBonusJournalId(
                                result.bonusJournalId() == null
                                        ? ""
                                        : result.bonusJournalId())
                        .setCorrelationId(
                                result.correlationId() == null
                                        ? ""
                                        : result.correlationId());

        for (var account : result.accounts()) {

            builder.addAccounts(
                    ActivatedAccount.newBuilder()
                            .setAccountId(account.accountId())
                            .setCurrency(account.currency())
                            .setProductType(account.productType())
                            .build()
            );
        }

        responseObserver.onNext(builder.build());
        responseObserver.onCompleted();
    }

    private RegistrationState toProtoState(Object domainState) {

        if (domainState == null) {
            return RegistrationState.REGISTRATION_STATE_UNSPECIFIED;
        }

        if (domainState instanceof RegistrationState state) {
            return state;
        }

        String state =
                String.valueOf(domainState).toUpperCase();

        return switch (state) {
            case "STARTED", "REGISTRATION_STATE_STARTED" ->
                    RegistrationState.REGISTRATION_STATE_STARTED;

            case "CONTACT_VERIFIED",
                 "REGISTRATION_STATE_CONTACT_VERIFIED" ->
                    RegistrationState.REGISTRATION_STATE_CONTACT_VERIFIED;

            case "CONSENTED", "REGISTRATION_STATE_CONSENTED" ->
                    RegistrationState.REGISTRATION_STATE_CONSENTED;

            case "ACTIVATED", "REGISTRATION_STATE_ACTIVATED" ->
                    RegistrationState.REGISTRATION_STATE_ACTIVATED;

            case "REJECTED", "REGISTRATION_STATE_REJECTED" ->
                    RegistrationState.REGISTRATION_STATE_REJECTED;
            case "KYC_CONFIRMED", "REGISTRATION_STATE_KYC_CONFIRMED" ->
                    RegistrationState.REGISTRATION_STATE_KYC_CONFIRMED;

            default ->
                    RegistrationState.REGISTRATION_STATE_UNSPECIFIED;
        };
    }

    private bank.identity.v1.KycDocType toProtoKind(
            KycDocumentKind kind) {

        return switch (kind) {
            case ID_FRONT ->
                    bank.identity.v1.KycDocType.KYC_DOC_TYPE_ID_FRONT;

            case SELFIE ->
                    bank.identity.v1.KycDocType.KYC_DOC_TYPE_SELFIE;
        };
    }

    private Timestamp toTs(Instant instant) {

        if (instant == null) {
            instant = Instant.now();
        }

        return Timestamp.newBuilder()
                .setSeconds(instant.getEpochSecond())
                .setNanos(instant.getNano())
                .build();
    }

    private static List<Header> toProtoHeaders(
            List<UploadHeader> headers) {

        if (headers == null || headers.isEmpty()) {
            return List.of();
        }

        return headers.stream()
                .filter(header ->
                        header != null
                                && header.name() != null
                                && !header.name().isBlank())
                .map(header ->
                        Header.newBuilder()
                                .setName(header.name())
                                .setValue(
                                        header.value() == null
                                                ? ""
                                                : header.value())
                                .build())
                .toList();
    }

    private static long propsKycExpiresSeconds(
            StartRegistrationUseCase.StartRegistrationResponse result,
            com.tagokoder.identity.domain.model.kyc.PresignedUpload upload) {

        if (upload == null || upload.expiresAt() == null) {
            return 0L;
        }

        long ttl = Duration.between(
                Instant.now(),
                upload.expiresAt()
        ).getSeconds();

        return Math.max(0L, ttl);
    }
}
