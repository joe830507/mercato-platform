package io.github.joe830507.mercato.iam.internal.web;

import io.github.joe830507.mercato.iam.api.ActorContext;
import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.api.Permissions;
import io.github.joe830507.mercato.iam.api.ResourceNotFoundException;
import io.github.joe830507.mercato.iam.internal.account.AccountAdminService;
import io.github.joe830507.mercato.iam.internal.account.AccountDetail;
import io.github.joe830507.mercato.iam.internal.account.AccountListQuery;
import io.github.joe830507.mercato.iam.internal.account.AccountStatus;
import io.github.joe830507.mercato.iam.internal.account.AccountSummary;
import io.github.joe830507.mercato.iam.internal.account.StatusChange;
import io.github.joe830507.mercato.iam.internal.account.SyncOperation;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Lets administrators look up accounts, disable and enable staff, suspend and unsuspend buyers, resend the setup
 * email and lift lockouts.
 */
@RestController
@RequestMapping("/api/v1/admin/iam/accounts")
@ConditionalOnAdminApi
class AdminAccountController {

    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_EMAIL_LENGTH = 256;
    private static final int MAX_ACCOUNT_ID_LENGTH = 128;
    private static final String CURSOR_PREFIX = "acc:";
    private static final char CURSOR_SEPARATOR = '|';
    /** Instants outside these years overflow PostgreSQL's timestamp range. */
    private static final Instant MIN_TIME = Instant.parse("0001-01-01T00:00:00Z");
    private static final Instant MAX_TIME = Instant.parse("9999-12-31T23:59:59Z");

    private final AccountAdminService accounts;
    private final ActorContext actorContext;

    AdminAccountController(AccountAdminService accounts, ActorContext actorContext) {
        this.accounts = accounts;
        this.actorContext = actorContext;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('" + Permissions.IAM_ACCOUNT_READ + "')")
    AccountPageResponse list(
            @RequestParam ActorRealm realmType,
            @RequestParam(required = false) AccountStatus status,
            @RequestParam(required = false) String email,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String cursor
    ) {
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("size must be between 1 and " + MAX_PAGE_SIZE);
        }
        // One extra row tells whether there is a next page.
        List<AccountSummary> rows = accounts.find(
                new AccountListQuery(realmType, status, emailFilter(email), decodeCursor(cursor)), size + 1);
        boolean hasMore = rows.size() > size;
        List<AccountSummary> items = hasMore ? rows.subList(0, size) : rows;
        return new AccountPageResponse(items, hasMore ? encodeCursor(items.getLast()) : null, hasMore);
    }

    @GetMapping("/{accountId}")
    @PreAuthorize("hasAuthority('" + Permissions.IAM_ACCOUNT_READ + "')")
    AccountDetail get(@PathVariable String accountId) {
        return accounts.findDetail(accountId).orElseThrow(() -> new ResourceNotFoundException("Account not found"));
    }

    @PostMapping("/{accountId}/disable")
    @PreAuthorize("hasAuthority('" + Permissions.IAM_ACCOUNT_DISABLE + "')")
    AccountDetail disable(@PathVariable String accountId, @RequestBody ReasonRequest request) {
        return change(StatusChange.DISABLE, accountId, request);
    }

    @PostMapping("/{accountId}/enable")
    @PreAuthorize("hasAuthority('" + Permissions.IAM_ACCOUNT_DISABLE + "')")
    AccountDetail enable(@PathVariable String accountId, @RequestBody ReasonRequest request) {
        return change(StatusChange.ENABLE, accountId, request);
    }

    @PostMapping("/{accountId}/suspend")
    @PreAuthorize("hasAuthority('" + Permissions.IAM_ACCOUNT_SUSPEND + "')")
    AccountDetail suspend(@PathVariable String accountId, @RequestBody ReasonRequest request) {
        return change(StatusChange.SUSPEND, accountId, request);
    }

    @PostMapping("/{accountId}/unsuspend")
    @PreAuthorize("hasAuthority('" + Permissions.IAM_ACCOUNT_SUSPEND + "')")
    AccountDetail unsuspend(@PathVariable String accountId, @RequestBody ReasonRequest request) {
        return change(StatusChange.UNSUSPEND, accountId, request);
    }

    @PostMapping("/{accountId}/setup-email")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @PreAuthorize("hasAuthority('" + Permissions.IAM_ACCOUNT_CREATE + "')")
    void resendSetupEmail(@PathVariable String accountId, @RequestBody ReasonRequest request) {
        requestSync(SyncOperation.RESEND_SETUP_EMAIL, accountId, request);
    }

    @PostMapping("/{accountId}/unlock")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @PreAuthorize("hasAuthority('" + Permissions.IAM_ACCOUNT_UNLOCK + "')")
    void unlock(@PathVariable String accountId, @RequestBody ReasonRequest request) {
        requestSync(SyncOperation.UNLOCK, accountId, request);
    }

    private void requestSync(SyncOperation operation, String accountId, ReasonRequest request) {
        accounts.requestSync(operation, accountId, actorContext.requireStaff(), request.validReason());
    }

    private AccountDetail change(StatusChange change, String accountId, ReasonRequest request) {
        return accounts.changeStatus(change, accountId, actorContext.requireStaff(), request.validReason());
    }

    /** The messages never contain the address, which is personal data. */
    private static String emailFilter(String email) {
        if (email == null || email.isBlank()) {
            return null;
        }
        if (email.length() > MAX_EMAIL_LENGTH) {
            throw new IllegalArgumentException("email must not exceed " + MAX_EMAIL_LENGTH + " characters");
        }
        if (email.indexOf('\u0000') >= 0) {
            throw new IllegalArgumentException("email must not contain NUL characters");
        }
        return email;
    }

    /** Instant's text form keeps the microseconds; without them, rows would be skipped between pages. */
    private static String encodeCursor(AccountSummary last) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
                (CURSOR_PREFIX + last.createdAt() + CURSOR_SEPARATOR + last.accountId())
                        .getBytes(StandardCharsets.UTF_8));
    }

    private static AccountListQuery.Position decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            int separator = decoded.indexOf(CURSOR_SEPARATOR);
            if (!decoded.startsWith(CURSOR_PREFIX) || separator < 0) {
                throw new IllegalArgumentException("Invalid cursor format");
            }
            Instant createdAt = Instant.parse(decoded.substring(CURSOR_PREFIX.length(), separator));
            String accountId = decoded.substring(separator + 1);
            if (createdAt.isBefore(MIN_TIME) || createdAt.isAfter(MAX_TIME)
                    || accountId.isEmpty() || accountId.length() > MAX_ACCOUNT_ID_LENGTH
                    || accountId.indexOf('\u0000') >= 0) {
                throw new IllegalArgumentException("Invalid cursor content");
            }
            return new AccountListQuery.Position(createdAt, accountId);
        } catch (IllegalArgumentException | DateTimeException ex) {
            throw new IllegalArgumentException("Invalid cursor", ex);
        }
    }

    record AccountPageResponse(List<AccountSummary> items, String nextCursor, boolean hasMore) {
    }
}
