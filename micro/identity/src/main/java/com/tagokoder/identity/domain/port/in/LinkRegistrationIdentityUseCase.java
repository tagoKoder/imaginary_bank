
package com.tagokoder.identity.domain.port.in;

import java.util.UUID;

public interface LinkRegistrationIdentityUseCase {

    LinkRegistrationIdentityResult link(
            LinkRegistrationIdentityCommand command
    );

    record LinkRegistrationIdentityCommand(
            UUID registrationId,
            String registrationToken
    ) {}

    record LinkRegistrationIdentityResult(
            UUID registrationId,
            boolean linked
    ) {}
}
