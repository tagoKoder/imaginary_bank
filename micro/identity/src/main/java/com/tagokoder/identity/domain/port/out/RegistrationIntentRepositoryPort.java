
package com.tagokoder.identity.domain.port.out;

import java.util.Optional;
import java.util.UUID;

import com.tagokoder.identity.domain.model.RegistrationIntent;

public interface RegistrationIntentRepositoryPort {

    RegistrationIntent save(
            RegistrationIntent registrationIntent
    );

    Optional<RegistrationIntent> findById(
            UUID registrationId
    );

    Optional<RegistrationIntent> findLatestByEmail(
            String email
    );

    /**
     * Vinculación atómica.
     *
     * Solo permite asociar un expediente KYC confirmado
     * que todavía no tenga una identidad asignada.
     *
     * @return true si se realizó la vinculación.
     */
    boolean linkIdentityIfUnassigned(
            UUID registrationId,
            UUID identityId
    );
}
