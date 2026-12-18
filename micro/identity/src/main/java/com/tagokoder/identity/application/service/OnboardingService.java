
package com.tagokoder.identity.application.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.tagokoder.identity.application.IdentityClientsProperties;
import com.tagokoder.identity.application.OidcProperties;
import com.tagokoder.identity.domain.model.RegistrationIntent;
import com.tagokoder.identity.domain.model.kyc.FinalizedObject;
import com.tagokoder.identity.domain.port.in.ActivateRegistrationUseCase;
import com.tagokoder.identity.domain.port.in.ConfirmRegistrationKycUseCase;
import com.tagokoder.identity.domain.port.in.StartRegistrationUseCase;
import com.tagokoder.identity.domain.port.out.AccountsClientPort;
import com.tagokoder.identity.domain.port.out.IdentityLinkRepositoryPort;
import com.tagokoder.identity.domain.port.out.IdentityRepositoryPort;
import com.tagokoder.identity.domain.port.out.KycPresignedStoragePort;
import com.tagokoder.identity.domain.port.out.RegistrationIntentRepositoryPort;
import com.tagokoder.identity.infra.otp.RegistrationOtpService;
import com.tagokoder.identity.infra.security.ServiceAccessTokenProvider;
import com.tagokoder.identity.infra.security.context.AuthCtx;
import com.tagokoder.identity.domain.port.in.VerifyRegistrationEmailUseCase;
@Service
public class OnboardingService implements
        StartRegistrationUseCase,
        ConfirmRegistrationKycUseCase,
        ActivateRegistrationUseCase, 
        VerifyRegistrationEmailUseCase {

    private static final Logger log =
            LoggerFactory.getLogger(OnboardingService.class);

    private final RegistrationOtpService otp;
    private final RegistrationIntentRepositoryPort registrationRepo;
    private final KycPresignedStoragePort kycStorage;
    private final AccountsClientPort accounts;
    private final IdentityClientsProperties clientProps;
    private final IdentityLinkRepositoryPort identityLinks;
    private final IdentityRepositoryPort identityRepository;
    private final OidcProperties oidcProperties;
    private final ServiceAccessTokenProvider serviceTokens;

    public OnboardingService(
            RegistrationIntentRepositoryPort registrationRepo,
            KycPresignedStoragePort kycStorage,
            AccountsClientPort accounts,
            IdentityClientsProperties clientProps,
            IdentityLinkRepositoryPort identityLinks,
            IdentityRepositoryPort identityRepository,
            OidcProperties oidcProperties,
            ServiceAccessTokenProvider serviceTokens,
            RegistrationOtpService otp) {

        this.registrationRepo = registrationRepo;
        this.kycStorage = kycStorage;
        this.accounts = accounts;
        this.clientProps = clientProps;
        this.identityLinks = identityLinks;
        this.identityRepository = identityRepository;
        this.oidcProperties = oidcProperties;
        this.serviceTokens = serviceTokens;
        this.otp = otp;
    }

    @Override
    @Transactional
    public StartRegistrationResponse start(StartRegistrationCommand c) {

        if (c.email() == null || c.email().isBlank()) {
            throw new IllegalArgumentException(
                    "Email is required for registration OTP");
        }

        UUID regId = UUID.randomUUID();
        Instant now = Instant.now();

        log.info(
                "onboarding.start.begin registration_id={}",
                regId
        );

        var uploads = kycStorage.issuePresignedUploads(
                regId,
                c.idFrontContentType(),
                c.selfieContentType()
        );

        log.info(
                "onboarding.start.presigned_ready registration_id={} count={}",
                regId,
                uploads.size()
        );

        RegistrationIntent reg = new RegistrationIntent();
        reg.setId(regId);
        reg.setIdentityId(null);
        reg.setState(RegistrationIntent.State.STARTED);
        reg.setCreatedAt(now);
        reg.setUpdatedAt(now);

        reg.setChannel(c.channel());
        reg.setEmail(c.email());
        reg.setPhone(c.phone());

        reg.setNationalId(c.nationalId());
        reg.setNationalIdIssueDate(c.nationalIdIssueDate());
        reg.setFingerprintCode(c.fingerprintCode());

        reg.setMonthlyIncome(c.monthlyIncome());
        reg.setOccupationType(c.occupationType());

        registrationRepo.save(reg);

        log.info(
                "onboarding.start.intent_saved registration_id={}",
                regId
        );

        String registrationToken;

        try {
            log.info(
                    "onboarding.otp.issue.begin registration_id={}",
                    regId
            );

            registrationToken = otp.issue(
                    regId,
                    c.email()
            );

            log.info(
                    "onboarding.otp.issue.success registration_id={}",
                    regId
            );

        } catch (RuntimeException ex) {
            log.error(
                    "onboarding.otp.issue.failed registration_id={} exception_type={}",
                    regId,
                    ex.getClass().getSimpleName()
            );

            throw ex;
        }

        log.info(
                "onboarding.start.completed registration_id={}",
                regId
        );

        return new StartRegistrationResponse(
                regId,
                "started",
                now,
                uploads,
                registrationToken
        );
    }


  @Override
  public VerifyEmailResult verifyEmail(VerifyEmailCommand command) {

      UUID regId = command.registrationId();

      if (regId == null
              || command.registrationToken() == null
              || command.registrationToken().isBlank()) {
          throw new SecurityException(
                  "Registration credential required");
      }

      RegistrationIntent reg = registrationRepo.findById(regId)
              .orElseThrow(() ->
                      new SecurityException(
                              "Invalid registration credential"));

      if (reg.getState() != RegistrationIntent.State.STARTED
              && reg.getState() != RegistrationIntent.State.KYC_CONFIRMED) {
          throw new IllegalStateException(
                  "Registration is not verifiable");
      }

      boolean verified = otp.verify(
              regId,
              command.registrationToken(),
              command.otpCode()
      );

      if (verified) {
          log.info(
                  "onboarding.email.verify.success registration_id={}",
                  regId
          );
      } else {
          log.warn(
                  "onboarding.email.verify.rejected registration_id={}",
                  regId
          );
      }

      return new VerifyEmailResult(regId, verified);
  }


    @Override
    @Transactional
    public ConfirmRegistrationKycResult confirm(
            ConfirmRegistrationKycCommand command) {

        UUID regId = command.registrationId();

        if (regId == null) {
            throw new IllegalArgumentException(
                    "registrationId required");
        }

        log.info(
                "onboarding.kyc.confirm.begin registration_id={}",
                regId
        );

        RegistrationIntent reg = registrationRepo.findById(regId)
                .orElseThrow(() ->
                        new IllegalStateException(
                                "registration not found"));

        if (reg.getState() != RegistrationIntent.State.STARTED
                && reg.getState() != RegistrationIntent.State.KYC_CONFIRMED) {
            throw new IllegalStateException(
                    "Registration cannot confirm KYC in current state");
        }

        if (command.registrationToken() == null
                || command.registrationToken().isBlank()) {
            throw new SecurityException(
                    "Registration credential required");
        }

        otp.requireVerified(regId, command.registrationToken());

        log.info(
                "onboarding.email.already_verified registration_id={}",
                regId
        );

        List<FinalizedObject> finalized =
                kycStorage.confirmAndFinalize(
                        regId,
                        command.objects()
                );

        for (FinalizedObject f : finalized) {
            reg.getKycObjects().removeIf(
                    x -> x.kind() == f.kind()
            );
            reg.addKycObject(f);
        }

        reg.setState(RegistrationIntent.State.KYC_CONFIRMED);
        reg.setUpdatedAt(Instant.now());

        registrationRepo.save(reg);

        log.info(
                "onboarding.kyc.confirm.completed registration_id={} documents={}",
                regId,
                finalized.size()
        );

        return new ConfirmRegistrationKycResult(
                regId,
                "kyc_confirmed",
                reg.getUpdatedAt(),
                finalized
        );
    }

    @Override
    public ActivateRegistrationResult activate(
            ActivateRegistrationCommand c) {

        UUID regId = c.registrationId();

        RegistrationIntent reg = registrationRepo.findById(regId)
                .orElseThrow(() ->
                        new IllegalStateException(
                                "registration not found"));

        assertRegistrationOwner(reg);

        var principal = AuthCtx.PRINCIPAL.get();

        if (principal == null
                || principal.sub() == null
                || principal.sub().isBlank()) {
            throw new SecurityException(
                    "Authenticated principal required");
        }

        var identity = identityRepository
                .findBySubjectAndProvider(
                        principal.sub(),
                        oidcProperties.getProvider()
                )
                .orElseThrow(() ->
                        new SecurityException(
                                "Identity not found"));

        if (reg.getIdentityId() == null
                || !reg.getIdentityId().equals(identity.getId())) {
            throw new SecurityException(
                    "Registration does not belong to authenticated identity");
        }

        if (reg.getState() == RegistrationIntent.State.ACTIVATED) {
            return buildResponse(
                    reg,
                    c.correlationId()
            );
        }

        if (reg.getState() != RegistrationIntent.State.KYC_CONFIRMED
                && reg.getState() != RegistrationIntent.State.ACTIVATING) {
            throw new IllegalStateException(
                    "registration must be KYC_CONFIRMED to activate");
        }

        if (!c.acceptedTerms()) {
            throw new IllegalArgumentException(
                    "accepted_terms required");
        }

        if (reg.getActivationRef() == null
                || reg.getActivationRef().isBlank()) {
            reg.setActivationRef("act:" + regId);
        }

        reg.setState(RegistrationIntent.State.ACTIVATING);
        reg.setUpdatedAt(Instant.now());
        registrationRepo.save(reg);

        final String bearer = serviceTokens.getAccessToken();
        final String activationRef = reg.getActivationRef();

        if (reg.getCustomerId() == null
                || reg.getCustomerId().isBlank()) {

            String customerId = accounts.createCustomer(
                    bearer,
                    activationRef + ":customer",
                    regId.toString(),
                    c.fullName(),
                    c.birthDate(),
                    c.tin(),
                    c.email(),
                    c.phone()
            );

            reg.setCustomerId(customerId);
            reg.setUpdatedAt(Instant.now());
            registrationRepo.save(reg);

            identityLinks.upsert(
                    reg.getIdentityId(),
                    reg.getCustomerId()
            );
        }

        boolean needsOpen =
                isBlank(reg.getPrimaryAccountId())
                || isBlank(reg.getBonusJournalId());

        if (needsOpen) {
            String idem = activationRef + ":savings";
            String ext = activationRef + ":savings";

            AccountsClientPort.OpenedAccount opened =
                    accounts.openAccountWithOpeningBonus(
                            bearer,
                            reg.getCustomerId(),
                            "USD",
                            "SAVINGS",
                            idem,
                            ext,
                            "svc:identity"
                    );

            if (!isBlank(opened.accountId())) {
                reg.setPrimaryAccountId(
                        opened.accountId());
            }

            if (!isBlank(opened.bonusJournalId())) {
                reg.setBonusJournalId(
                        opened.bonusJournalId());
            }

            reg.setUpdatedAt(Instant.now());
            registrationRepo.save(reg);
        }

        if (isBlank(reg.getCustomerId())
                || isBlank(reg.getPrimaryAccountId())
                || isBlank(reg.getBonusJournalId())) {
            throw new IllegalStateException(
                    "Cannot activate registration: account or bonus is incomplete");
        }

        reg.setState(RegistrationIntent.State.ACTIVATED);
        reg.setActivatedAt(Instant.now());
        reg.setUpdatedAt(Instant.now());
        registrationRepo.save(reg);

        return buildResponse(
                reg,
                c.correlationId()
        );
    }

    private ActivateRegistrationResult buildResponse(
            RegistrationIntent reg,
            String correlationId) {

        List<ActivatedAccount> activatedAccounts =
                new ArrayList<>();

        if (!isBlank(reg.getPrimaryAccountId())) {
            activatedAccounts.add(
                    new ActivatedAccount(
                            reg.getPrimaryAccountId(),
                            "USD",
                            "SAVINGS"
                    )
            );
        }

        if (!isBlank(reg.getSavingsAccountId())) {
            activatedAccounts.add(
                    new ActivatedAccount(
                            reg.getSavingsAccountId(),
                            "USD",
                            "SAVINGS"
                    )
            );
        }

        return new ActivateRegistrationResult(
                reg.getId(),
                reg.getState().name(),
                reg.getCustomerId(),
                reg.getPrimaryAccountId(),
                reg.getActivationRef(),
                activatedAccounts,
                reg.getBonusJournalId(),
                correlationId == null ? "" : correlationId
        );
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private void assertRegistrationOwner(
            RegistrationIntent reg) {

        AuthCtx.AuthPrincipal principal =
                AuthCtx.PRINCIPAL.get();

        if (principal == null
                || principal.sub() == null
                || principal.sub().isBlank()) {
            throw new SecurityException(
                    "Authentication required");
        }

        if (reg.getIdentityId() == null) {
            throw new SecurityException(
                    "Registration is not linked to an authenticated identity");
        }

        var identity = identityRepository
                .findBySubjectAndProvider(
                        principal.sub(),
                        oidcProperties.getProvider()
                )
                .orElseThrow(() ->
                        new SecurityException(
                                "Authenticated identity not found"));

        if (!identity.getId().equals(
                reg.getIdentityId())) {
            throw new SecurityException(
                    "Authenticated user does not own this registration");
        }
    }
}
