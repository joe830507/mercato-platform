"""Stage 26.1 local users under the new policies, outside the checkout."""

import json
import sys
from pathlib import Path


def prepare(source, target):
    templates = Path(__file__).resolve().parent / "keycloak"
    if target.is_relative_to(templates.parent.parent.parent):
        raise SystemExit("Use a private directory outside the checkout")

    staged = {}
    for template in templates.glob("*-realm.json"):
        new = json.loads(template.read_text(encoding="utf-8"))
        old = json.loads((source / template.name).read_text(encoding="utf-8"))
        realm = new["realm"]
        if old["realm"] != realm or not old.get("users"):
            raise SystemExit(f"{realm}: expected a full export with --users=realm_file")

        # A customized installation needs a reviewed merge, including all role mappings.
        roles = {role["name"] for role in new["roles"]["realm"]}
        roles.update({"offline_access", "uma_authorization", f"default-roles-{realm}"})
        clients = {"account", "account-console", "admin-cli", "broker",
                   "realm-management", "security-admin-console", new["clients"][0]["clientId"]}
        if (old.get("groups") or old.get("identityProviders")
                or any(c["clientId"] not in clients for c in old["clients"])
                or any(r["name"] not in roles for r in old["roles"]["realm"])):
            raise SystemExit(f"{realm}: customized realm, merge manually")
        for user in old["users"]:
            if realm == "mercato-buyer" and not user.get("email"):
                raise SystemExit("Buyer without email, resolve before migration")
            if (user.get("serviceAccountClientId") or user.get("federationLink")
                    or user.get("groups") or user.get("clientRoles")
                    or user.get("federatedIdentities") or user.get("clientConsents")
                    or not set(user.get("realmRoles", [])) <= roles):
                raise SystemExit(f"{realm}: customized user mappings, merge manually")

        new["id"] = old["id"]
        # Preserve even disabled users and their credential records. Never re-seed
        # deleted demo users or replace an existing user's password with a default.
        new["users"] = old["users"] + [
            user for user in new["users"] if user.get("serviceAccountClientId")
        ]
        staged[template.name] = new

    target.mkdir(mode=0o700)
    for name, realm in staged.items():
        with (target / name).open("x", encoding="utf-8") as output:
            json.dump(realm, output)
        print(realm["realm"], len(realm["users"]) - 2, "local users staged")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        raise SystemExit("Usage: python prepare-keycloak-import.py EXPORT_DIR NEW_DIR")
    prepare(Path(sys.argv[1]).resolve(), Path(sys.argv[2]).resolve())
