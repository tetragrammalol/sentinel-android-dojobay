#!/usr/bin/env python3
"""Test the version resolution in app/build.gradle using temporary Git repositories.

--print-expected prints the expected version code and name for the current
untagged staging checkout, without running Gradle.
"""
import json
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RELEASE = re.compile(
    r"[vV](0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]?)\.(0|[1-9][0-9]?)"
    r"(?:-dojobay\.([1-9][0-9]{0,2}))?"
)


def clean_env():
    env = os.environ.copy()
    for key in (
        "SENTINEL_VERSION_NAME", "SENTINEL_ALLOW_UNTAGGED_PRODUCTION",
        "CI_RELEASE_KEYSTORE", "GITHUB_REF", "GIT_DIR", "GIT_WORK_TREE",
    ):
        env.pop(key, None)
    return env


def git(repo, *args):
    return subprocess.check_output(
        ["git", "-c", "user.name=tetragram",
         "-c", "user.email=309865404+tetragrammalol@users.noreply.github.com",
         "-c", "commit.gpgsign=false", "-c", "tag.gpgsign=false",
         "-c", "core.hooksPath=/dev/null", *args],
        cwd=repo, env=clean_env(), text=True, stderr=subprocess.PIPE,
    ).strip()


def packed(tag):
    m = RELEASE.fullmatch(tag)
    if not m or int(m.group(1)) > 200:
        return None
    code = (int(m.group(1)) * 10000000 + int(m.group(2)) * 100000
            + int(m.group(3)) * 1000 + int(m.group(4) or 0))
    return code


def expected(repo):
    tags = git(repo, "tag", "-l", "--merged", "HEAD").splitlines()
    codes = {t: packed(t) for t in tags if packed(t) is not None and packed(t) >= 57}
    if not codes:
        raise SystemExit("No reachable release tag. Fetch the full history and tags.")
    ordered = sorted(codes, key=lambda t: (-codes[t], t))
    desc = git(repo, "describe", "--tags", "--long", "--abbrev=7",
               *["--match=" + t for t in ordered], "HEAD")
    m = re.fullmatch(r"[vV](.+)-([0-9]+)-g([0-9a-f]+)", desc)
    if not m:
        raise SystemExit("Unexpected git description: " + desc)
    return max(57, *codes.values()), f"{m.group(1)}-{m.group(2)}-g{m.group(3)[:7]}"


def commit(repo):
    git(repo, "commit", "--allow-empty", "-q", "-m", "test commit")


def sha(repo):
    return git(repo, "rev-parse", "HEAD")[:7]


CASES = [
    "current", "exact", "uppercase", "plain", "next", "ignored",
    "unreachable", "lower_tag", "no_tags", "no_git", "tagged",
    "tagged_plain", "invalid",
]


def setup(repo, case):
    repo.mkdir()
    if case == "no_git":
        return
    git(repo, "init", "-q", "-b", "master")
    commit(repo)
    if case == "no_tags":
        return
    if case == "uppercase":
        git(repo, "tag", "V6.0.0")
        commit(repo)
    elif case == "plain":
        git(repo, "tag", "v6.2.0")
        commit(repo)
    else:
        git(repo, "tag", "-a", "v6.1.0-dojobay.3", "-m", "release")
        if case != "exact":
            commit(repo)
            commit(repo)
    if case == "next":
        git(repo, "tag", "v6.1.0-dojobay.4")
        commit(repo)
    elif case == "ignored":
        git(repo, "tag", "v-nightly")
        git(repo, "tag", "v99-preview")
        git(repo, "tag", "v6.1.0-beta.2")
        git(repo, "tag", "nightly")
        git(repo, "tag", "v999.0.0")
        commit(repo)
    elif case == "unreachable":
        git(repo, "checkout", "-q", "-b", "other")
        commit(repo)
        git(repo, "tag", "v9.0.0")
        git(repo, "checkout", "-q", "master")
    elif case == "lower_tag":
        git(repo, "tag", "v6.1.0")
        commit(repo)


def want(repo, case):
    h = sha(repo) if case != "no_git" else "dev"
    production = (55, "5.1.2-" + h)
    tags = {
        "current": (60100003, "6.1.0-dojobay.3", 2),
        "exact": (60100003, "6.1.0-dojobay.3", 0),
        "uppercase": (60000000, "6.0.0", 1),
        "plain": (60200000, "6.2.0", 1),
        "next": (60100004, "6.1.0-dojobay.4", 1),
        "ignored": (60100003, "6.1.0-dojobay.3", 3),
        "unreachable": (60100003, "6.1.0-dojobay.3", 2),
        "lower_tag": (60100003, "6.1.0", 1),
    }
    if case in tags:
        code, name, count = tags[case]
        return (code, f"{name}-{count}-g{h}"), production
    if case in ("no_tags", "no_git"):
        return (57, "5.1.3-dojobay.4-" + h), production
    if case == "tagged":
        v = (60100003, "6.1.0-dojobay.3")
        return v, v
    if case == "tagged_plain":
        v = (60000000, "6.0.0")
        return v, v
    raise ValueError(case)


def main():
    if sys.argv[1:] == ["--print-expected"]:
        code, name = expected(ROOT)
        print(code, name)
        return
    if sys.argv[1:]:
        raise SystemExit("usage: test-staging-version.py [--print-expected]")

    source = (ROOT / "app/build.gradle").read_text()
    start = source.index("def stagingVersionFloor")
    end = source.index("// #608: refuse a production release build")
    section = source[start:end]
    # Each test subproject is its own repository.
    section = section.replace("workingDir rootDir", "workingDir projectDir")

    with tempfile.TemporaryDirectory(prefix="sentinel-version-") as tmp:
        base = Path(tmp)
        (base / "settings.gradle").write_text(
            "rootProject.name = 'version-tests'\n"
            + "".join(f"include '{c}'\n" for c in CASES if c != "invalid")
        )
        for case in CASES:
            repo = base / case
            setup(repo, case)
            props = ""
            if case == "tagged":
                props = "ext.'sentinel.versionName' = '6.1.0-dojobay.3'\n"
            elif case == "tagged_plain":
                props = "ext.'sentinel.versionName' = '6.0.0'\n"
            elif case == "invalid":
                props = "ext.'sentinel.versionName' = '6.0.0-rc.1'\n"
            body = (
                props + section
                + "\ndef result = groovy.json.JsonOutput.toJson(["
                + "stagingCode: stagingVersionCode, stagingName: stagingVersionName, "
                + "productionCode: resolvedProductionVersionCode, "
                + "productionName: resolvedProductionVersionName])\n"
                + "file('result.json').text = result\n"
            )
            (repo / "build.gradle").write_text(body)

        wrapper = str(ROOT / "gradlew")
        common = ["--offline", "--console=plain", "--no-configuration-cache", "-q"]
        env = clean_env()
        # Prevent a repository lookup from escaping the no-git fixture.
        env["GIT_CEILING_DIRECTORIES"] = str(base)
        run = subprocess.run(
            [wrapper, "-p", str(base), *common, "help"],
            cwd=ROOT, env=env, text=True, stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
        )
        if run.returncode:
            raise SystemExit(run.stdout)

        for case in CASES:
            if case == "invalid":
                continue
            repo = base / case
            data = json.loads((repo / "result.json").read_text())
            actual = (
                (data["stagingCode"], data["stagingName"]),
                (data["productionCode"], data["productionName"]),
            )
            wanted = want(repo, case)
            if actual != wanted:
                raise SystemExit(f"{case}: expected {wanted}, got {actual}")
            if case not in ("no_tags", "no_git", "tagged", "tagged_plain"):
                if expected(repo) != wanted[0]:
                    raise SystemExit(f"{case}: checker disagrees: {expected(repo)}")

        invalid = base / "invalid"
        (invalid / "settings.gradle").write_text("rootProject.name = 'invalid'\n")
        run = subprocess.run(
            [wrapper, "-p", str(invalid), *common, "help"],
            cwd=ROOT, env=env, text=True, stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
        )
        if run.returncode == 0 or "must be MAJOR.MINOR.PATCH" not in run.stdout:
            raise SystemExit("Invalid tagged version was not rejected.\n" + run.stdout)

    print(f"Staging version tests passed ({len(CASES)} cases).")


if __name__ == "__main__":
    main()
