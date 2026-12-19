package com.tagokoder.identity.infra.otp;

public interface RegistrationOtpSender {
    void sendCode(String recipientEmail, String code);
}
