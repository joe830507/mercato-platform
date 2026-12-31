# Local IAM

Use Docker Compose and Python 3.9+ from this directory. This stack uses
[Keycloak 26.8.4](https://github.com/keycloak/keycloak/releases/tag/26.8.4)
in development mode. Keep the host private. Anyone with local access to
Mailpit can follow action links. Use synthetic addresses only.

## Start the local IAM backend for frontend development

Use only a trusted workstation with disposable local data. For a 26.1 installation,
read the upgrade section first. For existing 26.8.4 realms check PKCE below,
service accounts, event settings and the staff profile before starting.
Start with Docker running, Compose v2 with `--wait`, Python 3.9+ and JAVA_HOME
set to an absolute JDK 25 path. Use the default database name. The Maven wrapper
needs network access for its first download. These steps work independently of
the frontend.

1. From the repository root start the three required services and check that
   each reports healthy. A fresh Keycloak imports both realm templates.

   ```sh
   cd mercato-infra/local
   docker compose up -d --wait postgres redis keycloak
   docker compose ps
   ```

   To receive mail, such as setup links, also start Mailpit: `docker compose up -d --wait mailpit`.

2. Build the executable application once and after backend changes. In PowerShell
   use `.\mvnw.cmd -DskipTests package` for the second command.

   ```sh
   cd ../../mercato-core
   ./mvnw -DskipTests package
   ```

3. Start the import and backend in the same terminal. Use `python3` if that
   is the name of your Python 3 interpreter.

   ```sh
   cd ../mercato-infra/local
   python -I start_iam.py
   ```

4. Wait for the staff import summary and application startup. Open
   http://127.0.0.1:8080/actuator/health in a browser and check for HTTP 200
   with `"status":"UP"`. Keep the terminal open. Stop with Ctrl+C.

The launcher takes no arguments. It uses the local Compose defaults. If changed,
provide KEYCLOAK_PORT, POSTGRES_PORT, REDIS_PORT, SERVER_PORT (default 8080),
KEYCLOAK_ADMIN, KEYCLOAK_ADMIN_PASSWORD and MERCATO_DB_USERNAME / MERCATO_DB_PASSWORD
as needed in the launcher's process environment. Compose .env is not read.
Use private process settings for credentials. Never put them in shell history or files.
Use a clean shell without endpoint overrides. Only decimal ports 1 through 65535
are accepted. Keep localhost mapped exclusively to loopback.
If you change the Keycloak port, also set VITE_OIDC_AUTHORITY for the admin frontend to the staff
issuer on that port.

The local master administrator authenticates to Admin REST to read the four existing
generated secrets in memory. The launcher connects to 127.0.0.1 directly and rejects
redirects. It starts Java with a fresh environment and packaged configuration.
Only the staff sync secret goes to the non-web import with outbox relay off.
Existing accounts are left alone. A failed lookup or import stops the launch.
On success the foreground backend receives all four secrets via its environment,
uses database authorization and enables the admin API, sync and event pull.
Both Java processes inherit terminal stdout and stderr. Review any import
difference warnings before reconciling accounts (see manual import below).
Keep terminal logs private. Standard local OTLP destinations
remain on localhost. Protect process environments from other users and debuggers.
This command does not manage containers or volumes. Run launcher tests with
`python -B -m unittest test_start_iam`.

### First admin sign-in

The admin frontend lives in [mercato-web](../../mercato-web/README.md), which
lists its Node.js and pnpm requirements. It covers sign-in, account management,
role permissions and the audit log.

1. With the backend healthy, start the admin frontend in another terminal and
   open http://localhost:5173 (not 127.0.0.1). It takes you to the Keycloak
   staff login.

   ```sh
   cd mercato-web
   corepack enable
   pnpm install
   pnpm dev
   ```

2. On a fresh local realm use `admin-local-dev` (SUPER_ADMIN) or
   `operator-local-dev` (OPS_ADMIN). Find the matching user's password under
   `credentials` in [the staff template](keycloak/mercato-staff-realm.json).
   Existing realms retain their current credentials.
3. On first sign-in, scan the setup QR code with an authenticator and submit
   the current TOTP to finish enrollment. Keep the QR code and setup key private.
   Subsequent fresh logins require the current code after the password.
4. Expect a return to the signed-in admin home. The menu only shows pages your
   permissions allow. The local OIDC check below can verify the code exchange
   without the frontend or displaying tokens.

## Require S256 on both public clients

Fresh imports and exports staged by prepare-keycloak-import.py use the templates
with `pkce.code.challenge.method=S256`. **Restarting Keycloak skips existing
realms and will not apply this change.** For each existing realm sign into the
local Admin Console, open Clients, and select the indicated client:

| Realm | Client | Local callback |
| --- | --- | --- |
| mercato-staff | mercato-admin | http://localhost:5173/ |
| mercato-buyer | mercato-storefront | http://localhost:3000/ |

Under Advanced → Advanced settings set Proof Key for Code Exchange Code Challenge
Method to S256, save and reopen to verify. Keep Client authentication off,
Standard flow on and Direct access grants off. Leave service clients untouched.
Do not replace realms, reset credentials or delete volumes.

For each client use a local OIDC tool with its registered callback, scope openid,
response type code and fresh state. Omitting PKCE must return invalid_request
without a code. Retry with a fresh verifier and S256 challenge, complete login
(including staff TOTP) and redeem the code with that verifier. Disable tracing
and token logging. Never send callbacks to third-party tools.

## Upgrade from the original 26.1 Compose stack

Do this **before** recreating the old container. The original H2 database
lives in its writable layer. The new stack persists /opt/keycloak/data in a
named volume. Startup with --import-realm skips every existing realm, including
its clients, users, policies and secrets. Editing JSON and restarting will
never update it. Never use down -v to apply realm changes.

The [upgrade guide](https://www.keycloak.org/docs/26.8.4/upgrading/) describes
the H2 credential change. Direct H2 migration is unsupported. Use an offline
export from a copy of the stopped 26.1 database. Keep both the backup and
export in access-controlled storage outside Git. They contain private keys
and credential records. Check free space and verify the backup before proceeding.

The following PowerShell example targets the original two local realms only.
Stop on any failure. Record the old container image ID, project and settings
first. Replace the backup location with a new private directory.

```powershell
$backup = Join-Path $HOME 'mercato-26-1-backup'
New-Item -ItemType Directory -Path $backup -ErrorAction Stop
$old = docker inspect --format '{{.Image}}' mercato-keycloak
docker stop mercato-keycloak
docker cp mercato-keycloak:/opt/keycloak/data/h2 "$backup/h2"
Get-FileHash "$backup/h2/keycloakdb.mv.db"
docker run --rm -v "${backup}:/backup" --entrypoint /bin/bash $old -ec 'cd /opt/keycloak/data && mkdir h2 && cp /backup/h2/keycloakdb.mv.db h2/ && /opt/keycloak/bin/kc.sh export --db=dev-file --dir=/backup/export --users=realm_file'
python prepare-keycloak-import.py "$backup/export" "$backup/staged"
```

The helper stages the exported local users, including IDs, credentials and
role assignments, under the new realm policies. Buyer usernames become their
email addresses. Review counts, unique email addresses and role mappings.
It replaces realm configuration with the templates and generates new keys.
Master, sessions, events and custom settings are outside this transfer.
Keep the original snapshot. For customized installations review and merge
the export separately, including custom clients, flows, groups and federation.
The helper rejects some incompatible mappings and refuses an existing target.

Use a **new project** for an isolated rehearsal, with a Compose override for
the container name and port variables for unused ports. Confirm the destination
volume is new before import. A previously initialized volume will skip realms.

```powershell
Set-Content -Encoding ascii "$backup/rehearse.yaml" "services:`n  keycloak:`n    container_name: mercato-keycloak-rehearsal"
$env:KEYCLOAK_PORT = '18184'
$env:KEYCLOAK_MANAGEMENT_PORT = '19184'
docker compose -p mercato-rehearsal -f compose.yaml -f "$backup/rehearse.yaml" run --rm --no-deps -v "${backup}/staged:/staged:ro" keycloak import --db=dev-file --dir=/staged --override=false
docker compose -p mercato-rehearsal -f compose.yaml -f "$backup/rehearse.yaml" up -d keycloak mailpit
```

Validate IDs, roles, login and mail below. On failure stop the rehearsal,
restart the original container and investigate using the copy. On success,
stop the rehearsal with the same project and files, restore normal port
variables and repeat the import into the original project's **empty** Keycloak
volume before starting the stack. Leave PostgreSQL and Redis volumes intact.

```powershell
docker compose -p mercato-rehearsal -f compose.yaml -f "$backup/rehearse.yaml" down
Remove-Item Env:KEYCLOAK_PORT, Env:KEYCLOAK_MANAGEMENT_PORT
docker compose run --rm --no-deps -v "${backup}/staged:/staged:ro" keycloak import --db=dev-file --dir=/staged --override=false
docker compose up -d
```

After cutover keep the old image and backup for rollback. Restore the stopped
snapshot into a separate 26.1 container with the original settings, reconcile
post-cutover changes and verify identities before switching back. Never attach
26.1 to upgraded data. Protect or securely retire all export copies.

## Service accounts and checks

Use http://localhost:8180 for discovery, tokens and Admin REST. The fixed
hostname follows KEYCLOAK_PORT. If changed, also update MERCATO_BUYER_ISSUER_URI
and MERCATO_STAFF_ISSUER_URI to that base plus /realms/mercato-buyer and
/realms/mercato-staff respectively. Use the same host even inside the calling
process. An internal Docker DNS name changes the admin audience.

On first import Keycloak generates four separate confidential client secrets.
Use each realm's Clients → Credentials in the local Admin Console to provision
the consumer's private environment. Rotate there and update the matching
consumer together. Never pass secrets on the command line or log the response.
The local check reads these process environment variables (a Compose .env
alone does not export them to Python).

| Client | Buyer variable | Staff variable | Only realm-management role |
| --- | --- | --- | --- |
| mercato-iam-sync | MERCATO_BUYER_IAM_SYNC_SECRET | MERCATO_STAFF_IAM_SYNC_SECRET | manage-users |
| mercato-audit-reader | MERCATO_BUYER_AUDIT_READER_SECRET | MERCATO_STAFF_AUDIT_READER_SECRET | view-events |

Run `python check-iam-clients.py`. It checks both issuers, the 270-second
lifetime, kc-admin-api scope, admin audience, role and HTTP 200 for the
permitted resource, 403 for the opposite resource and the other realm.
The master bootstrap administrator is for local setup only.

## Import existing staff (transition step 3)

Copies every staff user from Keycloak into mercato_iam: ADMIN becomes SUPER_ADMIN, OPERATOR
becomes OPS_ADMIN, and disabled users become DISABLED. Set MERCATO_STAFF_IAM_SYNC_SECRET, the
database variables and MERCATO_STAFF_ISSUER_URI in the environment, then run from mercato-core
after building:

```sh
MERCATO_STAFF_IMPORT_ENABLED=true MERCATO_OUTBOX_RELAY_ENABLED=false \
  java -jar app/target/mercato-app-0.1.0-SNAPSHOT-exec.jar --spring.main.web-application-type=none
```

The process exits when done, with a non-zero code on failure. It is safe to repeat. Accounts that
already exist are never changed. The log lists those that differ from Keycloak and need a decision.

To correct a listed account, first fix the user in Keycloak if Keycloak is wrong. Then delete the
account in one transaction and run the import again. **Do this only before switching to database.**
After that the database decides who has access, and importing again could restore withdrawn access.

```sql
BEGIN;
DELETE FROM mercato_iam.account_roles WHERE account_id = '<account id from the log>' AND realm_type = 'STAFF';
DELETE FROM mercato_iam.accounts WHERE account_id = '<account id from the log>' AND realm_type = 'STAFF';
COMMIT;
```

Set MERCATO_AUTHORIZATION_SOURCE to shadow only after this succeeds. Then watch
mercato_iam_authz_shadow_mismatch_total and mercato_iam_authz_shadow_failed_total. Both must stay
at zero while mercato_iam_authz_lookup_seconds keeps counting. Run the import once more before
switching to database: it must report different=0. The other conditions are in step 4 of
docs/design/iam.md, section 8.

## Create the first administrator (bootstrap)

For an environment without any SUPER_ADMIN; existing staff are imported instead (above). Set
MERCATO_BOOTSTRAP_EMAIL, MERCATO_STAFF_IAM_SYNC_SECRET, the database variables and
MERCATO_STAFF_ISSUER_URI in the environment, then run from mercato-core after building:

```sh
MERCATO_BOOTSTRAP_ENABLED=true MERCATO_IAM_SYNC_ENABLED=false MERCATO_IAM_ADMIN_API_ENABLED=false \
  MERCATO_OUTBOX_RELAY_ENABLED=false \
  java -jar app/target/mercato-app-0.1.0-SNAPSHOT-exec.jar --spring.main.web-application-type=none
```

The process exits when done, with a non-zero code on failure. It never handles a password: the regular
application, once it runs with the Keycloak sync on, enables the user and sends the setup email.

It is safe to repeat. It does nothing once anyone holds SUPER_ADMIN, even a disabled account. It refuses
an email that already belongs to a staff user, except for the disabled user an interrupted attempt left
in Keycloak.

## Admin API (transition step 5)

MERCATO_IAM_ADMIN_API_ENABLED=true opens the account, staff and role API under /api/v1/admin/iam. It is
off by default, and the application refuses to start with it unless MERCATO_AUTHORIZATION_SOURCE is database.

Disabling or suspending an account blocks its API requests at once. Keycloak follows only while the
sync worker runs (next section); until then the account's keycloakSync stays PENDING, then DELAYED.
Setup emails and unlocking wait for the worker in the same way.

Creating staff also needs MERCATO_STAFF_IAM_SYNC_SECRET, even with the sync off, because the user is
added to Keycloak first. Without the secret, or while Keycloak is down, it answers 503.

New staff have no first or last name in Keycloak; mercato keeps the display name. The staff realm template
makes both optional. A realm imported before that change rejects their login with "Account is not fully set
up": in its Realm settings → User profile, turn off "Required field" for firstName and lastName and leave
only the admin permissions.

**Never go back to shadow or token while accounts are disabled or suspended: they would regain
access.** First turn the admin API off, then wait until all Keycloak syncs are done.

## Keycloak sync (transition step 5)

Applies account status to Keycloak and enables both "sign out on all devices" endpoints. It is off by
default. Set MERCATO_IAM_SYNC_ENABLED=true, MERCATO_BUYER_IAM_SYNC_SECRET and
MERCATO_STAFF_IAM_SYNC_SECRET. The application refuses to start unless MERCATO_AUTHORIZATION_SOURCE
is database. Turn it off before switching the source back, and only once nothing is pending:

```sql
SELECT account_id, pending_since, attempt_count, next_attempt_at, last_error
FROM mercato_iam.keycloak_sync_tasks WHERE requested_version > synced_version ORDER BY pending_since;
```

The last page of a staff setup link leads back to MERCATO_STAFF_SETUP_REDIRECT_URI, by default
http://localhost:5173/. Set it to the admin frontend's address elsewhere, and add that address to Valid redirect
URIs of the client mercato-admin in realm mercato-staff; otherwise no setup email is sent and last_error shows
HTTP_400 setup-email. The realm template already allows the default, so an imported realm needs no change for it.
If an existing realm lacks it: Admin Console → mercato-staff → Clients → mercato-admin → Settings → Valid redirect
URIs, add http://localhost:5173/* and save. Restarting with --import-realm does not update existing realms.
Links sent before the change keep ending without a link; resend the setup email if needed.

Setup links last 1 hour. **Older setup links keep working.** Keycloak invalidates only the link that was used. Any other unexpired one,
such as the first after a resend, can still replace the password and add an authenticator, without knowing the old
ones (seen with 26.8.4). Signing the user out, disabling and enabling, and notBefore do not revoke it. If a setup
mail may have reached someone else, disable the account and leave it disabled for the hour the link lasts
(12 hours for mail sent before the lifetime was shortened). This will be dealt with before going live. To
revoke all outstanding links at once, delete the hmac-generated provider under mercato-staff → Realm settings →
Keys → Add providers; Keycloak creates a new key. Expect this to sign all staff out, and resend the setup emails
of those who had not finished.

Failed tasks are retried forever, at most 30 seconds apart. HTTP_401 or HTTP_403 in last_error points
to the client's secret, scope or role, HTTP_404 to a user missing in Keycloak. Watch
mercato_iam_keycloak_sync_oldest_pending_seconds and mercato_iam_keycloak_sync_failed_total.

## Login event audit

Every 30 seconds, copies what Keycloak recorded about logins, password and MFA changes, and admin changes
into mercato_iam.audit_logs (docs/adr/ADR-0010-login-event-auditing.md). It is off by default.

**Upgrade every running instance first.** This is the first feature that stores audit logs with outcome
FAILED. Older versions cannot read them, so audit queries fail there, and the rows can never be deleted.
Going back to such a version is not possible afterwards.

Then set MERCATO_IAM_EVENT_PULL_ENABLED=true with all four secrets of the table above:
MERCATO_BUYER_AUDIT_READER_SECRET, MERCATO_STAFF_AUDIT_READER_SECRET, MERCATO_BUYER_IAM_SYNC_SECRET and
MERCATO_STAFF_IAM_SYNC_SECRET. The sync secrets only tell our own changes from those of a person; the sync itself
may stay off. The application refuses to start without them. Any authorization source works, but import staff first:
the role is stored as of the moment of the pull, and staff without an account are recorded as NONE for good.

The first pull goes back seven days. Its old login failures and lockouts count at once in the metrics below.

The realm templates already contain the settings this needs. **A realm imported before they did must be changed
by hand**, because a restart never updates it. In the Admin Console, for each of the two realms:

1. Realm settings → Events → User events settings: turn on Save events, set Expiration to 7 days and add the
   types Register, Login, Login error, User disabled by temporary lockout, Logout, Update credential,
   Remove credential and Send reset password.
2. Realm settings → Events → Admin events settings: turn on Save events, set Expiration to 7 days and leave
   Include representation off.
3. If the client mercato-audit-reader is missing, create it like in the template: confidential, service account
   only, Full scope allowed off, default scopes roles and kc-admin-api, and in both its service account roles and
   its dedicated scope only view-events of realm-management. Do the same for mercato-iam-sync with manage-users.
4. Run check-iam-clients.py.

The settings are checked before every pull, except the expiration of admin events, which the event settings API
does not return. Check that one by hand. Progress and problems:

```sql
SELECT realm_type, stream, pulled_until, last_success_at, lease_until FROM mercato_iam.keycloak_event_cursors;
```

| Metric or log | Meaning |
| --- | --- |
| mercato_iam_event_pull_lag_seconds | Time since the last complete pull. Alert above 600. The log has KEYCLOAK_EVENT_PULL_FAILURE; HTTP_401 or HTTP_403 points to a secret, scope or role |
| mercato_iam_event_pull_gap_total | Any increase is critical. AUDIT_EVENT_GAP: pulls stopped for over seven days and events are lost, also recorded in the audit logs. AUDIT_EVENT_MISSED: the daily check found and added events |
| mercato_iam_event_settings_mismatch_total | Any increase: KEYCLOAK_EVENT_SETTINGS_MISMATCH names the settings to fix |
| mercato_iam_login_failed_total, mercato_iam_account_locked_total | Per realm, about 30 seconds late |
| LOGIN_FAILED | One log line per failed login with its IP address. Failures without an existing account appear only here |

To turn off the event pull, set its switch to false. Turned on again within seven days it catches up without a gap.

## Local Grafana alerts

The host application pushes cumulative OTLP metrics every 15 seconds to
`http://localhost:4318/v1/metrics` (override `MERCATO_OTLP_METRICS_ENDPOINT` when changing the port).
The LGTM collector forwards these to **its own** Prometheus. In Grafana on port 3000 select
Explore → Prometheus (UID `prometheus`) or Alerting → Alert rules → Mercato IAM.
The separate host port 9090 belongs to `iam-prometheus`. It scrapes Keycloak only and owns the
existing lockout and scrape alerts. Do not add the application lockout counter to that total.

Check `mercato_iam_started_seconds{job="mercato-core"}` for one series per live process.
The resource `service.instance.id` becomes `instance`, a new UUID on every JVM launch.
Keep clocks synchronized and the default service name. Run one environment per local stack.
The gauge value is the IAM monitor start time in Unix seconds. Its `sync` and `pull` tags
reflect the independent Spring switches above (both default false). No Compose profile is required.
After two minutes without any heartbeat expect a Warning, including when running only infrastructure.
With a heartbeat, each enabled instance must export its sync age and/or four realm × stream
series for **each** of pull lag, gaps and settings within the last two minutes. Missing series
raise a Warning. Disabled workers need no samples. A missing replica cannot be inferred from
the remaining heartbeats alone. Check deployment replica counts separately.

[Provisioned rules](grafana/iam.yaml) run every minute. Sync age above 120 seconds warns and
above 300 is Critical. Pull lag above 600 seconds warns and above 86400 is Critical
(Henry's proposed escalation, pending validation). Only the highest applicable level fires.
Gap, settings mismatch, sensitive-field removal and audit-write failure each fire Critical on
any increase in five minutes. Ten successful suspensions/disables in ten minutes are Critical.
See [window and crash semantics](../../docs/iam/operations-baseline.md#iam-otlp).

Only local SMTP `mailpit:1025` is configured. Open Mailpit on port 8025 and look for FIRING
and RESOLVED messages to `iam@example.invalid`. No production recipient is configured.
The owner must approve and test the production route before deployment.

From `mercato-infra/local`, with Python 3 and Docker Compose v2:

```sh
docker compose config --quiet
python3 grafana/test_rules.py
python3 grafana/rehearse.py
```

The first script runs promtool against the provisioned PromQL. The second uses a unique
Compose project, random loopback ports and only fresh LGTM and Mailpit containers. It sends
representative OTLP JSON every 15 seconds for about six minutes. A 301-second backlog and
a first sample of one blocked field must each produce exactly one FIRING and one RESOLVED
message, including after a second idle instance joins. The script removes its own project on exit.
This tests metrics transport and local delivery, not real IAM transactions or on-call paging.

## Browser and monitoring checks

1. Check /health/ready on port 9000 and both realms' /.well-known/openid-configuration.
   Start an openid code flow with S256 PKCE using mercato-storefront and redirect
   http://localhost:3000/ or mercato-admin and http://localhost:5173/.
   Grafana uses 3000 by default, so move GRAFANA_PORT when running the storefront.
2. Buyer registration should ask only for email. Confirm the Mailpit link
   before setting a password. Try Forgot password from a new session. Each
   flow has an independent 60-second per-account cooldown. Check message
   counts on immediate retry and after 60 seconds. Inspect the action token
   locally without sharing it. exp minus iat is 86400 for verify-email and
   300 for reset-credentials. A suppressed resend need not return 429.
3. Staff must have no registration link. A password alone leads to TOTP
   setup or challenge. Verify cancellation yields no authorization code.
   Both realms disable password grants, including the realm admin-cli.
   Check 5 failures, 901-second wait increment and maximum, 900-second
   reset window and zero quick-login check in Realm settings. Confirm
   seven-day events including REGISTER and admin events without representations.
4. At http://localhost:9090/targets check Keycloak is UP. Inspect /alerts.
   The rules evaluate scrape loss and the two realms' combined temporary
   lockout counter. Prometheus increase extrapolates and needs prior samples,
   so a first event before baseline may be missed. No IP labels or external
   notifications are configured. Edge limits, event polling lag, revocation
   backlog, business, JWKS and audit signals require their producers.

```sh
docker compose exec -T iam-prometheus promtool check config /etc/prometheus/prometheus.yml
docker compose exec -T iam-prometheus promtool test rules /etc/prometheus/iam.test.yml
```
