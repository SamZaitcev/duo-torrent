"""Check the release tag and Android upgrade path before starting Gradle."""
import os
import re
import subprocess
from pathlib import Path


def git(*args: str) -> str:
    return subprocess.check_output(["git", *args], text=True).strip()


def version(value: str) -> tuple[int, int, int]:
    if not re.fullmatch(r"v(?:0|[1-9]\d*)(?:\.(?:0|[1-9]\d*)){2}", value, re.ASCII):
        raise ValueError(f"Expected a stable vMAJOR.MINOR.PATCH tag, got {value!r}")
    return tuple(map(int, value[1:].split(".")))


def metadata(build: str) -> tuple[str, int]:
    name, = re.findall(r"""^\s*versionName\s+['"]([^'"]+)['"]\s*$""", build, re.MULTILINE)
    code, = re.findall(r"^\s*versionCode\s+([1-9]\d*)\s*$", build, re.MULTILINE)
    tag = "v" + name
    version(tag)
    return tag, int(code)


def plan(ref: str, event: str) -> dict[str, str]:
    tag, code = metadata(Path("build.gradle").read_text())
    if ref != "refs/heads/main" and ref != f"refs/tags/{tag}":
        raise ValueError(f"Ref {ref!r} does not match {tag}")
    head = git("rev-parse", "HEAD")
    git("merge-base", "--is-ancestor", head, "origin/main")
    tags = git("tag", "--list", "v*").splitlines()
    if tag in tags and git("rev-list", "-1", tag) != head:
        if ref == "refs/heads/main" and event == "push":
            # A build-script-only change does not constitute a new version.
            return {"publish": "false"}
        if ref != "refs/heads/main" or event != "workflow_dispatch":
            raise ValueError(f"{tag} already refers to another commit")
        # A manual repair uses the latest workflow but always builds the original tag.
        head = git("rev-parse", f"refs/tags/{tag}^{{commit}}")
        git("merge-base", "--is-ancestor", head, "origin/main")
        if metadata(git("show", f"{head}:build.gradle")) != (tag, code):
            raise ValueError("Tagged Android version does not match main")
    older = [t for t in tags if t != tag and re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", t)]
    if older:
        last = max(older, key=version)
        _, previous_code = metadata(git("show", f"{last}:build.gradle"))
        if version(tag) <= version(last) or code <= previous_code:
            raise ValueError(f"Increase both versionName and versionCode beyond {last} ({previous_code})")
    return {"publish": "true", "tag": tag, "name": tag[1:], "code": str(code), "commit": head}


if __name__ == "__main__":
    result = plan(os.environ["GITHUB_REF"], os.environ["GITHUB_EVENT_NAME"])
    print(result)
    with open(os.environ["GITHUB_OUTPUT"], "a") as out:
        for key, value in result.items():
            print(f"{key}={value}", file=out)
