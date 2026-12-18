
package com.tagokoder.identity.infra.otp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

@Component
public final class SmtpRegistrationOtpSender
        implements RegistrationOtpSender {

    private static final Logger log =
            LoggerFactory.getLogger(SmtpRegistrationOtpSender.class);

    private final JavaMailSender mail;
    private final String from;

    public SmtpRegistrationOtpSender(
            JavaMailSender mail,
            @Value("${registration.otp.mail-from:}") String from) {

        if (from == null || from.isBlank()) {
            throw new IllegalStateException(
                    "REGISTRATION_OTP_FROM is required");
        }

        this.mail = mail;
        this.from = from;
    }

    @Override
    public void sendCode(String email, String code) {

        if (email == null || email.isBlank()) {
            throw new IllegalArgumentException(
                    "Recipient email required");
        }

        if (code == null || !code.matches("[0-9]{6}")) {
            throw new IllegalArgumentException(
                    "Invalid OTP format");
        }

        log.info("registration.otp.smtp.send.begin");

        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(from);
        message.setTo(email);
        message.setSubject(
                "Imaginary Bank - email verification");
        message.setText(
                "Your verification code is: "
                        + code
                        + "\nExpires in 10 minutes. Never share it."
        );

        try {
            mail.send(message);

            log.info("registration.otp.smtp.send.accepted");

        } catch (MailException ex) {

            log.error(
                    "registration.otp.smtp.send.failed exception_type={}",
                    ex.getClass().getSimpleName()
            );

            throw ex;
        }
    }
}
