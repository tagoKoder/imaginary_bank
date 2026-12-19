
package com.tagokoder.identity.application.service;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.tagokoder.identity.application.OidcProperties;
import com.tagokoder.identity.domain.model.RegistrationIntent;
import com.tagokoder.identity.domain.port.in.LinkRegistrationIdentityUseCase;
import com.tagokoder.identity.domain.port.out.IdentityRepositoryPort;
import com.tagokoder.identity.domain.port.out.RegistrationIntentRepositoryPort;
import com.tagokoder.identity.infra.otp.RegistrationOtpService;
import com.tagokoder.identity.infra.security.context.AuthCtx;

@Service
public class LinkRegistrationIdentityService
        implements LinkRegistrationIdentityUseCase {

    private static final Logger log =
            LoggerFactory.getLogger(
                    LinkRegistrationIdentityService.class
            );

    private final RegistrationIntentRepositoryPort registrationRepo;
    private final IdentityRepositoryPort identityRepo;
    private final OidcProperties oidcProperties;
    private final RegistrationOtpService otp;

    public LinkRegistrationIdentityService(
            RegistrationIntentRepositoryPort registrationRepo,
            IdentityRepositoryPort identityRepo,
            OidcProperties oidcProperties,
            RegistrationOtpService otp) {

        this.registrationRepo = registrationRepo;
        this.identityRepo = identityRepo;
        this.oidcProperties = oidcProperties;
        this.otp = otp;
    }

    @Override
    @Transactional
    public LinkRegistrationIdentityResult link(
            LinkRegistrationIdentityCommand command) {

        if (command == null ||
                command.registrationId() == null ||
                command.registrationToken() == null ||
                command.registrationToken().isBlank()) {

            throw new SecurityException(
                    "Registration credential required"
            );
        }

        UUID registrationId = command.registrationId();

        // El usuario debe proceder de un JWT validado
        // por el interceptor gRPC de Identity.
        AuthCtx.AuthPrincipal principal =
                AuthCtx.PRINCIPAL.get();

        if (principal == null ||
                principal.sub() == null ||
                principal.sub().isBlank()) {

            throw new SecurityException(
                    "Authenticated identity required"
            );
        }

        var identity = identityRepo
                .findBySubjectAndProvider(
                        principal.sub(),
                        oidcProperties.getProvider()
                )
                .orElseThrow(() ->
                        new SecurityException(
                                "Authenticated identity not found"
                        )
                );

        if (!identity.isActive()) {
            throw new SecurityException(
                    "Identity is not active"
            );
        }

        // Comprobar que el usuario posee la credencial
        // emitida para este expediente.
        // También exige que el OTP esté verificado.
        otp.requireVerified(
                registrationId,
                command.registrationToken()
        );

        RegistrationIntent registration = registrationRepo
                .findById(registrationId)
                .orElseThrow(() ->
                        new SecurityException(
                                "Registration not found"
                        )
                );

        if (registration.getState() !=
                RegistrationIntent.State.KYC_CONFIRMED) {

            throw new IllegalStateException(
                    "KYC must be confirmed before linking"
            );
        }

        // Reintento legítimo del mismo usuario.
        if (identity.getId().equals(
                registration.getIdentityId())) {

            return new LinkRegistrationIdentityResult(
                    registrationId,
                    true
            );
        }

        // Nunca reemplazar al propietario anterior.
        if (registration.getIdentityId() != null) {
            throw new SecurityException(
                    "Registration already belongs to another identity"
            );
        }

        // Operación atómica en la base de datos.
        boolean linked =
                registrationRepo.linkIdentityIfUnassigned(
                        registrationId,
                        identity.getId()
                );

        if (!linked) {
            // Otro proceso pudo vincularlo al mismo tiempo.
            // No hacer un save() que sobrescriba al ganador.
            RegistrationIntent current = registrationRepo
                    .findById(registrationId)
                    .orElseThrow(() ->
                            new SecurityException(
                                    "Registration no longer available"
                            )
                    );

            if (!identity.getId().equals(
                    current.getIdentityId())) {

                throw new SecurityException(
                        "Registration already linked or unavailable"
                );
            }
        }

        log.info(
                "onboarding.identity.link.completed registration_id={}",
                registrationId
        );

        return new LinkRegistrationIdentityResult(
                registrationId,
                true
        );
    }
}
