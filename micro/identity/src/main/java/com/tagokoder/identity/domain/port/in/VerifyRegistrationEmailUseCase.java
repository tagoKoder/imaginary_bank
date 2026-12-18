
package com.tagokoder.identity.domain.port.in;

import java.util.UUID;

public interface VerifyRegistrationEmailUseCase {

    record VerifyEmailCommand(
            UUID registrationId,
            String registrationToken,
            String otpCode
    ) {}

    record VerifyEmailResult(
            UUID registrationId,
            boolean verified
    ) {}

    VerifyEmailResult verifyEmail(VerifyEmailCommand command);
}
