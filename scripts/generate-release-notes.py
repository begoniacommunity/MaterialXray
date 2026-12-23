#!/usr/bin/env python3
"""Generates grouped Markdown release notes from git history between release tags."""

import argparse
import json
import os
import re
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request

RELEASE_TAG_RE = re.compile(r"^v([0-9]+(?:\.[0-9]+)+)$")
BUMP_SUBJECT_PATTERNS = [
    re.compile(r"^(?:Material\s*Xray\s+)?v?([0-9]+(?:\.[0-9]+)+)$", re.IGNORECASE),
    re.compile(
        r"^chore(?:\([^)]+\))?:\s*bump\s+(?:app\s+)?version(?:\s+to\s+v?([0-9]+(?:\.[0-9]+)+))?$",
        re.IGNORECASE,
    ),
    re.compile(r"^release(?:\([^)]+\))?:\s*v?([0-9]+(?:\.[0-9]+)+)$", re.IGNORECASE),
]
CONVENTIONAL_RE = re.compile(r"^([A-Za-z]+)(?:\(([^)]+)\))?(!)?:\s*(.+)$")
TRAILING_PR_RE = re.compile(r"\s*\(#([0-9]+)\)\s*$")
NOREPLY_EMAIL_RE = re.compile(r"^(?:[0-9]+\+)?([A-Za-z0-9-]+)@users\.noreply\.github\.com$", re.IGNORECASE)
BREAKING_BODY_RE = re.compile(r"^BREAKING[ -]CHANGE:\s+", re.MULTILINE)

SECTIONS = [
    ("breaking", "Breaking Changes"),
    ("feat", "Features"),
    ("fix", "Bug Fixes"),
    ("improve", "Improvements"),
    ("docs", "Documentation"),
    ("maint", "Build & Maintenance"),
    ("other", "Other Changes"),
]

TYPE_TO_SECTION = {
    "feat": "feat",
    "fix": "fix",
    "perf": "improve",
    "refactor": "improve",
    "docs": "docs",
    "build": "maint",
    "chore": "maint",
    "ci": "maint",
    "test": "maint",
    "style": "maint",
    "revert": "maint",
}


def git(*args: str, check: bool = True) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        ["git", *args],
        check=check,
        text=True,
        encoding="utf-8",
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )


def version_tuple(tag: str) -> tuple[int, ...]:
    match = RELEASE_TAG_RE.match(tag.strip())
    if not match:
        return ()
    return tuple(int(part) for part in match.group(1).split("."))


def extract_bump_version(subject: str) -> str | None:
    cleaned = subject.strip()
    for pattern in BUMP_SUBJECT_PATTERNS:
        match = pattern.match(cleaned)
        if match:
            return match.group(1) or ""
    return None


def is_version_bump_commit(subject: str) -> bool:
    return extract_bump_version(subject) is not None


def find_previous_tag(target: str, version_tag: str) -> str | None:
    parent_check = git("rev-parse", "--verify", "--quiet", f"{target}^", check=False)
    if parent_check.returncode == 0:
        described = git("describe", "--tags", "--abbrev=0", "--match", "v[0-9]*", f"{target}^", check=False)
        if described.returncode == 0:
            candidate = described.stdout.strip()
            if RELEASE_TAG_RE.match(candidate) and candidate != version_tag:
                return candidate

    all_tags = [
        line.strip()
        for line in git("tag", "-l", "v[0-9]*").stdout.splitlines()
        if RELEASE_TAG_RE.match(line.strip()) and line.strip() != version_tag
    ]
    ancestors = [
        tag for tag in all_tags if git("merge-base", "--is-ancestor", tag, target, check=False).returncode == 0
    ]
    if not ancestors:
        return None
    return max(ancestors, key=version_tuple)


def read_commits(prev_tag: str | None, target: str) -> list[dict[str, str]]:
    rev_range = f"{prev_tag}..{target}" if prev_tag else target
    raw = git("log", "--no-merges", "--reverse", "--format=%H%x1f%an%x1f%ae%x1f%s%x1f%b%x1e", rev_range).stdout
    commits: list[dict[str, str]] = []
    for record in raw.split("\x1e"):
        record = record.strip("\r\n")
        if not record:
            continue
        parts = record.split("\x1f")
        if len(parts) != 5:
            continue
        sha, author_name, author_email, subject, body = (part.strip(" \t\r\n") for part in parts)
        commits.append(
            {
                "sha": sha,
                "author_name": author_name,
                "author_email": author_email,
                "subject": subject,
                "body": body,
            }
        )
    return commits


def github_api_get(url: str, token: str | None) -> object | None:
    headers = {
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": "MaterialXray-release-notes",
    }
    if token:
        headers["Authorization"] = f"Bearer {token}"
    request = urllib.request.Request(url, headers=headers)
    try:
        with urllib.request.urlopen(request, timeout=15) as response:
            return json.loads(response.read().decode("utf-8"))
    except (urllib.error.URLError, TimeoutError, json.JSONDecodeError):
        return None


def resolve_github_logins(
    repo: str,
    prev_tag: str | None,
    target: str,
    commits: list[dict[str, str]],
) -> dict[str, str]:
    logins: dict[str, str] = {}
    for commit in commits:
        noreply = NOREPLY_EMAIL_RE.match(commit["author_email"])
        if noreply:
            logins[commit["sha"]] = noreply.group(1)

    if not repo or not commits:
        return logins

    token = os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN")
    if prev_tag:
        base_enc = urllib.parse.quote(prev_tag, safe="")
        head_enc = urllib.parse.quote(target, safe="")
        compare_url = f"https://api.github.com/repos/{repo}/compare/{base_enc}...{head_enc}"
        payload = github_api_get(compare_url, token)
        if isinstance(payload, dict) and isinstance(payload.get("commits"), list):
            for item in payload["commits"]:
                if not isinstance(item, dict):
                    continue
                sha = item.get("sha")
                author = item.get("author")
                login = author.get("login") if isinstance(author, dict) else None
                if isinstance(sha, str) and isinstance(login, str) and login:
                    logins[sha] = login

    missing = [commit["sha"] for commit in commits if commit["sha"] not in logins]
    if token and len(missing) <= 30:
        for sha in missing:
            payload = github_api_get(f"https://api.github.com/repos/{repo}/commits/{sha}", token)
            if isinstance(payload, dict):
                author = payload.get("author")
                login = author.get("login") if isinstance(author, dict) else None
                if isinstance(login, str) and login:
                    logins[sha] = login

    return logins


def format_author(commit: dict[str, str], logins: dict[str, str]) -> str:
    login = logins.get(commit["sha"])
    if login:
        if login.endswith("[bot]"):
            return f"by {login}"
        return f"by @{login}"
    if commit["author_name"]:
        return f"by {commit['author_name']}"
    return ""


def classify_and_format_commit(
    commit: dict[str, str],
    repo: str,
    logins: dict[str, str],
) -> tuple[str, str]:
    subject = commit["subject"]
    pr_number: str | None = None
    pr_match = TRAILING_PR_RE.search(subject)
    if pr_match:
        pr_number = pr_match.group(1)
        subject = subject[: pr_match.start()].strip()

    conv = CONVENTIONAL_RE.match(subject)
    if conv:
        commit_type = conv.group(1).lower()
        scope = (conv.group(2) or "").strip()
        is_breaking = bool(conv.group(3)) or bool(BREAKING_BODY_RE.search(commit["body"]))
        description = conv.group(4).strip()
        section = "breaking" if is_breaking else TYPE_TO_SECTION.get(commit_type, "other")
    else:
        scope = ""
        is_breaking = bool(BREAKING_BODY_RE.search(commit["body"]))
        description = subject.strip()
        section = "breaking" if is_breaking else "other"

    prefix = f"**{scope}**: " if scope else ""
    author_part = format_author(commit, logins)
    if repo:
        if pr_number:
            ref_part = f"in https://github.com/{repo}/pull/{pr_number}"
        else:
            ref_part = f"in https://github.com/{repo}/commit/{commit['sha']}"
    else:
        ref_part = f"in `{commit['sha'][:7]}`"

    tail = " ".join(part for part in (author_part, ref_part) if part)
    bullet = f"* {prefix}{description}" + (f" {tail}" if tail else "")
    return section, bullet


def build_release_notes(
    repo: str,
    version_tag: str,
    target: str,
    prev_tag: str | None = None,
) -> str:
    resolved_prev = prev_tag if prev_tag is not None else find_previous_tag(target, version_tag)
    all_commits = read_commits(resolved_prev, target)
    meaningful_commits = [c for c in all_commits if not is_version_bump_commit(c["subject"])]
    logins = resolve_github_logins(repo, resolved_prev, target, meaningful_commits)

    grouped: dict[str, list[str]] = {key: [] for key, _ in SECTIONS}
    for commit in meaningful_commits:
        section, bullet = classify_and_format_commit(commit, repo, logins)
        grouped[section].append(bullet)

    lines: list[str] = []
    has_bullets = any(grouped[key] for key, _ in SECTIONS)
    if has_bullets:
        lines.append("## What's Changed")
        for key, heading in SECTIONS:
            items = grouped[key]
            if not items:
                continue
            lines.append("")
            lines.append(f"### {heading}")
            lines.extend(items)
        lines.append("")

    if repo:
        if resolved_prev:
            lines.append(f"**Full Changelog**: https://github.com/{repo}/compare/{resolved_prev}...{version_tag}")
        else:
            lines.append(f"**Full Changelog**: https://github.com/{repo}/commits/{version_tag}")

    return "\n".join(lines).strip() + "\n"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--extract-bump-version", help="Print the version named by a bump commit subject and exit.")
    parser.add_argument("--version-tag", help="Release tag being published (e.g. v0.11.4).")
    parser.add_argument("--target", default="HEAD", help="Target commit SHA or ref (default: HEAD).")
    parser.add_argument("--prev-tag", help="Optional previous release tag override.")
    parser.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY", ""), help="GitHub owner/repo.")
    parser.add_argument("--output", help="Write Markdown notes to this file instead of stdout.")
    args = parser.parse_args()

    if args.extract_bump_version is not None:
        extracted = extract_bump_version(args.extract_bump_version)
        if extracted:
            print(extracted)
        return 0

    if not args.version_tag:
        parser.error("--version-tag is required unless --extract-bump-version is used")
    if not RELEASE_TAG_RE.match(args.version_tag):
        parser.error(f"--version-tag must look like vX.Y.Z, got: {args.version_tag}")

    notes = build_release_notes(
        repo=args.repo,
        version_tag=args.version_tag,
        target=args.target,
        prev_tag=args.prev_tag,
    )
    if args.output:
        with open(args.output, "w", encoding="utf-8", newline="\n") as handle:
            handle.write(notes)
    else:
        sys.stdout.write(notes)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
