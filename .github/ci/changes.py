"""Skip backend checks only for a nonempty, fully classified PR merge diff."""

import os
import subprocess
import sys


def needs_backend(event, base, head):
    if event != "pull_request" or not base or not head:
        return True
    try:
        parents = subprocess.check_output(["git", "show", "-s", "--format=%P", "HEAD"])
        if parents.split() != [base.encode(), head.encode()]:
            return True
        diff = subprocess.check_output([
            "git", "diff", "--name-only", "-z", "--no-renames",
            "--ignore-submodules=none", "HEAD^1", "HEAD", "--",
        ])
    except (OSError, subprocess.CalledProcessError) as error:
        print(f"Cannot determine changes, running backend: {error}", file=sys.stderr)
        return True

    # Keep raw bytes so tabs, newlines and non-UTF-8 filenames stay intact.
    if not diff.endswith(b"\0"):
        return True
    return not all(
        path.startswith((b"docs/", b"mercato-web/"))
        or (b"/" not in path and path.endswith(b".md"))
        for path in diff[:-1].split(b"\0")
    )


if __name__ == "__main__":
    required = needs_backend(
        os.getenv("GITHUB_EVENT_NAME"), os.getenv("BASE_SHA"), os.getenv("HEAD_SHA")
    )
    print("backend=run" if required else "backend=skip")
