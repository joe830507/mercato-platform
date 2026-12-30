package io.github.joe830507.mercato.iam.internal.account;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.iam.api.MercatoRole;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Finds the caller's account with one query. A buyer without an account gets one on the first request, after
 * which the query runs a second time. Staff accounts are never created here.
 */
@Component
public class AccountAuthorizationResolver {

    public static final String LOOKUP_METRIC = "mercato_iam_authz_lookup_seconds";
    static final String BUYER_ACCOUNT_CREATE = "BUYER_ACCOUNT_CREATE";

    private final AccountRepository accounts;
    private final AccountCreator accountCreator;
    private final TransactionTemplate transactions;
    private final Timer lookupTimer;

    AccountAuthorizationResolver(
            AccountRepository accounts,
            AccountCreator accountCreator,
            PlatformTransactionManager transactionManager,
            MeterRegistry meterRegistry
    ) {
        this.accounts = accounts;
        this.accountCreator = accountCreator;
        this.transactions = new TransactionTemplate(transactionManager);
        this.lookupTimer = Timer.builder(LOOKUP_METRIC)
                .description("Time to read an account's status and permissions")
                .publishPercentileHistogram()
                .register(meterRegistry);
    }

    /**
     * Throws a runtime exception if the database cannot answer.
     *
     * @param email       snapshot stored when a buyer account is created; may be {@code null}
     * @param displayName snapshot stored when a buyer account is created; may be {@code null}
     */
    public Optional<AccountAuthorization> resolve(AuthenticatedActor actor, String email, String displayName) {
        Optional<AccountAuthorization> found = lookup(actor);
        if (found.isPresent() || actor.realm() != ActorRealm.BUYER) {
            return found;
        }
        // A concurrent first request waits for the other transaction here, then finds its account below.
        transactions.executeWithoutResult(transaction -> {
            accounts.limitNetworkWaitInTransaction();
            accountCreator.createIfAbsent(
                    new AccountCreator.NewAccount(
                            actor.accountId(),
                            ActorRealm.BUYER,
                            AccountRepository.STATUS_ACTIVE,
                            displayName,
                            email,
                            List.of(MercatoRole.BUYER.roleCode())
                    ),
                    BUYER_ACCOUNT_CREATE,
                    actor.correlationId(),
                    actor.traceId()
            );
        });
        return lookup(actor);
    }

    private Optional<AccountAuthorization> lookup(AuthenticatedActor actor) {
        return lookupTimer.record(() -> accounts.findAuthorization(actor.accountId(), actor.realm()));
    }
}
