package com.tagokoder.account.domain.port.in;

import java.util.UUID;

/** Read-only internal use case. Authentication/authorization is enforced at the transport boundary. */
public interface ResolveAccountOwnershipUseCase {
    Result resolve(Command command);

    record Command(UUID accountId) { }
    record Result(UUID accountId, UUID ownerCustomerId, String accountStatus) { }
}
