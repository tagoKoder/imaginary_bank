package com.tagokoder.account.domain.port.in;

import java.util.UUID;

public interface GetAccountByNumberUseCase {

    record Command(String accountNumber, boolean includeInactive) {}

    record AccountLookupView(
            UUID accountId,
            String accountNumber,   // "000000012345"
            String displayName,
            String currency,
            String status,
            String productType
    ) {}

    record Result(AccountLookupView account) {}

    final class RecipientUnavailableException extends RuntimeException {
        public RecipientUnavailableException() { super("Recipient unavailable"); }
    }

    Result getByNumber(Command c);
}