"""Check localhost client credentials and authorization without printing tokens."""

import base64
import json
import os
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import Request, urlopen


BASE = f"http://localhost:{int(os.getenv('KEYCLOAK_PORT', '8180'))}"


def check(realm, other, client, role, resource, denied, variable):
    issuer = f"{BASE}/realms/mercato-{realm}"
    admin = f"{BASE}/admin/realms/mercato-{realm}"
    with urlopen(issuer + "/.well-known/openid-configuration", timeout=10) as response:
        if json.load(response)["issuer"] != issuer:
            raise SystemExit("Unexpected issuer")
    form = urlencode(dict(grant_type="client_credentials", client_id=client,
                          client_secret=os.environ[variable])).encode()
    with urlopen(issuer + "/protocol/openid-connect/token", form, timeout=10) as response:
        token = json.load(response)["access_token"]
    # Inspect claims for diagnostics. Keycloak validates the token on each API call.
    claims = json.loads(base64.urlsafe_b64decode(token.split(".")[1] + "=="))
    if (claims["iss"] != issuer or claims["exp"] - claims["iat"] != 270
            or admin not in claims["aud"] or "kc-admin-api" not in claims["scope"].split()
            or claims["resource_access"] != {"realm-management": {"roles": [role]}}):
        raise SystemExit(f"{realm} {client} unexpected token claims")
    for path, expected in [(admin + resource, 200), (admin + denied, 403),
                           (f"{BASE}/admin/realms/mercato-{other}" + resource, 403)]:
        request = Request(path + "?max=1", headers={"Authorization": "Bearer " + token})
        try:
            with urlopen(request, timeout=10) as response:
                status = response.status
        except HTTPError as error:
            status = error.code
            error.close()
        if status != expected:
            raise SystemExit(f"{path} expected {expected}, got {status}")
    print(realm, client, "OK")


if __name__ == "__main__":
    for realm, other in [("buyer", "staff"), ("staff", "buyer")]:
        check(realm, other, "mercato-iam-sync", "manage-users", "/users", "/events",
              f"MERCATO_{realm.upper()}_IAM_SYNC_SECRET")
        check(realm, other, "mercato-audit-reader", "view-events", "/events", "/users",
              f"MERCATO_{realm.upper()}_AUDIT_READER_SECRET")
