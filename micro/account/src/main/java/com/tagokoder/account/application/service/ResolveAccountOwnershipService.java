package com.tagokoder.account.application.service;

import java.util.NoSuchElementException;
import java.util.Objects;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.tagokoder.account.domain.port.in.ResolveAccountOwnershipUseCase;
import com.tagokoder.account.domain.port.out.AccountRepositoryPort;

/** Application use case: repository access never occurs in the gRPC transport adapter. */
@Service
public class ResolveAccountOwnershipService implements ResolveAccountOwnershipUseCase {
    private final AccountRepositoryPort accounts;

    public ResolveAccountOwnershipService(AccountRepositoryPort accounts) {
        this.accounts = accounts;
    }

    @Override
    @Transactional(readOnly = true)
    public Result resolve(Command command) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(command.accountId(), "accountId");

        var account = accounts.findById(command.accountId())
                .orElseThrow(() -> new NoSuchElementException("ACCOUNT_NOT_FOUND"));
        if (account.getCustomerId() == null) {
            throw new IllegalStateException("ACCOUNT_OWNER_MISSING");
        }
        return new Result(account.getId(), account.getCustomerId(),
                account.getStatus() == null ? "" : account.getStatus());
    }
}
