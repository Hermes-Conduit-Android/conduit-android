#!/usr/bin/env python3
"""Fast zero-dependency repository checks for PRs and local development.

Validates:
  1. Localization XML resources (well-formed, no duplicate keys, no ExtraTranslation,
     placeholder parity, locales_config.xml in sync with shipped values-* folders).
  2. AndroidManifest.xml security invariants (allowBackup=false, dataExtractionRules,
     internal components non-exported, permission-gated exported components).
  3. Workflow YAML under .github/workflows/ parses, and every job has a runner and
     every step has a run or uses (structure only when PyYAML is unavailable).
  4. The `CI` aggregator job in ci.yml keeps the exact job id, `name: CI` and
     `if: always()` a required branch status check depends on.
  5. No sensitive local build/signing/Firebase files tracked in git.
"""

from __future__ import annotations

import glob
import os
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
RES = os.path.join(ROOT, "app", "src", "main", "res")
MANIFEST = os.path.join(ROOT, "app", "src", "main", "AndroidManifest.xml")

ANDROID_NS = "{http://schemas.android.com/apk/res/android}"

# Must stay in sync with tools/l10n/l10n.py and res/xml/locales_config.xml.
LOCALE_FOLDERS = {
    "de": "values-de",
    "es": "values-es",
    "fr": "values-fr",
    "id": "values-in",
    "it": "values-it",
    "ja": "values-ja",
    "ko": "values-ko",
    "pl": "values-pl",
    "pt-BR": "values-pt-rBR",
    "ru": "values-ru",
    "tr": "values-tr",
    "zh-Hans": "values-b+zh+Hans",
    "zh-Hant": "values-b+zh+Hant",
}

PLURAL_SUFFIXES = ("_zero", "_one", "_two", "_few", "_many", "_other")
PLACEHOLDER_RE = re.compile(r"%(?:\d+\$)?s")

NON_EXPORTED_COMPONENTS = {
    ".launch.LauncherWidget",
    ".push.ConduitMessagingService",
    ".push.DirectNotificationService",
    ".push.ApprovalActionReceiver",
    ".calls.CallActionReceiver",
    ".location.SpotGeofenceReceiver",
    ".push.ReplyActivity",
    "androidx.core.content.FileProvider",
}

PERMISSION_GATED_COMPONENTS = {
    ".calls.ConduitConnectionService": "android.permission.BIND_TELECOM_CONNECTION_SERVICE",
    ".launch.ConduitTileService": "android.permission.BIND_QUICK_SETTINGS_TILE",
    "ViewPermissionUsageActivity": "android.permission.START_VIEW_PERMISSION_USAGE",
}

FORBIDDEN_TRACKED_PATTERNS = (
    re.compile(r"(^|/)google-services\.json$"),
    re.compile(r"(^|/)keystore\.properties$"),
    re.compile(r"(^|/)local\.properties$"),
    re.compile(r"\.(jks|keystore|p12|pem)$"),
)


def parse_l10n_xml(path: str, errors: list[str]) -> dict[str, str]:
    rel = os.path.relpath(path, ROOT)
    try:
        tree = ET.parse(path)
    except ET.ParseError as exc:
        errors.append(f"{rel}: invalid XML ({exc})")
        return {}
    root = tree.getroot()
    if root.tag != "resources":
        errors.append(f"{rel}: expected <resources> root element, got <{root.tag}>")
        return {}
    entries: dict[str, str] = {}
    for elem in root:
        if elem.tag != "string":
            continue
        name = elem.attrib.get("name")
        if not name:
            errors.append(f"{rel}: <string> missing name attribute")
            continue
        if name in entries:
            errors.append(f"{rel}: duplicate string key '{name}'")
            continue
        entries[name] = elem.text or ""
    return entries


def count_placeholders(value: str) -> int:
    # Unescape Android %% before counting %s / %1$s placeholders.
    return len(PLACEHOLDER_RE.findall(value.replace("%%", "")))


def check_l10n_resources(errors: list[str]) -> None:
    default_path = os.path.join(RES, "values", "l10n_strings.xml")
    if not os.path.isfile(default_path):
        errors.append("app/src/main/res/values/l10n_strings.xml is missing")
        return
    default_strings = parse_l10n_xml(default_path, errors)
    if not default_strings:
        errors.append("values/l10n_strings.xml contains no string entries")
        return

    found_folders = {
        os.path.basename(os.path.dirname(p))
        for p in glob.glob(os.path.join(RES, "values-*", "l10n_strings.xml"))
    }
    expected_folders = set(LOCALE_FOLDERS.values())
    if found_folders != expected_folders:
        missing = sorted(expected_folders - found_folders)
        extra = sorted(found_folders - expected_folders)
        if missing:
            errors.append(f"Missing l10n_strings.xml folders: {', '.join(missing)}")
        if extra:
            errors.append(f"Unexpected l10n_strings.xml folders not in LOCALE_FOLDERS: {', '.join(extra)}")

    for folder in sorted(found_folders):
        path = os.path.join(RES, folder, "l10n_strings.xml")
        rel = os.path.relpath(path, ROOT)
        localized = parse_l10n_xml(path, errors)
        extra_keys = sorted(set(localized) - set(default_strings))
        if extra_keys:
            sample = ", ".join(extra_keys[:5])
            errors.append(
                f"{rel}: {len(extra_keys)} ExtraTranslation key(s) absent from values/l10n_strings.xml ({sample})"
            )
        for key, value in localized.items():
            base = default_strings.get(key)
            if base is None:
                continue
            expected_ph = count_placeholders(base)
            actual_ph = count_placeholders(value)
            is_plural = key.endswith(PLURAL_SUFFIXES)
            ok = actual_ph <= expected_ph if is_plural else actual_ph == expected_ph
            if not ok:
                errors.append(
                    f"{rel}: placeholder mismatch for '{key}' (expected {expected_ph}, got {actual_ph})"
                )

    locales_cfg = os.path.join(RES, "xml", "locales_config.xml")
    if not os.path.isfile(locales_cfg):
        errors.append("app/src/main/res/xml/locales_config.xml is missing")
        return
    try:
        cfg_root = ET.parse(locales_cfg).getroot()
    except ET.ParseError as exc:
        errors.append(f"locales_config.xml: invalid XML ({exc})")
        return
    declared = {
        elem.attrib.get(f"{ANDROID_NS}name")
        for elem in cfg_root.findall("locale")
        if elem.attrib.get(f"{ANDROID_NS}name")
    }
    expected_tags = {"en", *LOCALE_FOLDERS.keys()}
    if declared != expected_tags:
        errors.append(
            f"locales_config.xml mismatch: declared={sorted(declared)} expected={sorted(expected_tags)}"
        )


def check_manifest_invariants(errors: list[str]) -> None:
    try:
        root = ET.parse(MANIFEST).getroot()
    except ET.ParseError as exc:
        errors.append(f"AndroidManifest.xml: invalid XML ({exc})")
        return
    app = root.find("application")
    if app is None:
        errors.append("AndroidManifest.xml: missing <application> element")
        return

    if app.attrib.get(f"{ANDROID_NS}allowBackup") != "false":
        errors.append('AndroidManifest.xml: <application> must set android:allowBackup="false"')
    if not app.attrib.get(f"{ANDROID_NS}dataExtractionRules"):
        errors.append("AndroidManifest.xml: <application> must set android:dataExtractionRules")

    components: dict[str, ET.Element] = {}
    for tag in ("activity", "activity-alias", "service", "receiver", "provider"):
        for elem in app.findall(tag):
            name = elem.attrib.get(f"{ANDROID_NS}name")
            if name:
                components[name] = elem

    for comp in sorted(NON_EXPORTED_COMPONENTS):
        elem = components.get(comp)
        if elem is None:
            errors.append(f"AndroidManifest.xml: expected component '{comp}' not found")
            continue
        if elem.attrib.get(f"{ANDROID_NS}exported") != "false":
            errors.append(f'AndroidManifest.xml: component "{comp}" must keep android:exported="false"')

    for comp, perm in sorted(PERMISSION_GATED_COMPONENTS.items()):
        elem = components.get(comp)
        if elem is None:
            errors.append(f"AndroidManifest.xml: expected component '{comp}' not found")
            continue
        actual = elem.attrib.get(f"{ANDROID_NS}permission")
        if actual != perm:
            errors.append(
                f'AndroidManifest.xml: component "{comp}" must require permission "{perm}" (got {actual!r})'
            )


WORKFLOWS = os.path.join(ROOT, ".github", "workflows")


def yaml_parser_available() -> bool:
    """Whether workflow files can be parsed for real (PyYAML is optional)."""
    try:
        import yaml  # noqa: F401
    except ImportError:
        return False
    return True


def _workflow_failures(name: str, document: object) -> list[str]:
    """Shape rules every workflow in this repo has to satisfy once it parses."""
    errors: list[str] = []
    if not isinstance(document, dict):
        return [f"{name}: top level must be a mapping"]
    # PyYAML reads a bare `on:` key as the boolean True (YAML 1.1), so accept both.
    if "on" not in document and True not in document:
        errors.append(f"{name}: missing a top level `on:` trigger")
    jobs = document.get("jobs")
    if not isinstance(jobs, dict) or not jobs:
        errors.append(f"{name}: missing a non-empty `jobs:` mapping")
        return errors
    for job_name, job in jobs.items():
        if not isinstance(job, dict):
            errors.append(f"{name}: job {job_name!r} must be a mapping")
            continue
        if "runs-on" not in job and "uses" not in job:
            errors.append(f"{name}: job {job_name!r} needs `runs-on` or `uses`")
        steps = job.get("steps")
        if steps is None:
            continue
        if not isinstance(steps, list) or not steps:
            errors.append(f"{name}: job {job_name!r} has an empty or non-list `steps:`")
            continue
        for index, step in enumerate(steps):
            if not isinstance(step, dict):
                errors.append(f"{name}: job {job_name!r} step {index} must be a mapping")
            elif "run" not in step and "uses" not in step:
                errors.append(f"{name}: job {job_name!r} step {index} needs `run` or `uses`")
    return errors


def _structural_failures(name: str, text: str) -> list[str]:
    """Fallback checks when PyYAML is missing: the mistakes that actually break a workflow."""
    errors: list[str] = []
    top_level: set[str] = set()
    has_runs_on = False
    for lineno, line in enumerate(text.splitlines(), 1):
        if "\t" in line:
            errors.append(f"{name}:{lineno}: tab character (YAML indents with spaces)")
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        indent = len(line) - len(line.lstrip(" "))
        if indent % 2 != 0:
            errors.append(f"{name}:{lineno}: indentation is not a multiple of two spaces")
        if indent == 0 and ":" in stripped:
            key = stripped.split(":", 1)[0].strip()
            if key in top_level:
                errors.append(f"{name}:{lineno}: duplicate top level key {key!r}")
            top_level.add(key)
        if stripped.startswith("runs-on:"):
            has_runs_on = True
    for required in ("on", "jobs"):
        if required not in top_level:
            errors.append(f"{name}: missing a top level `{required}:` key")
    if not has_runs_on:
        errors.append(f"{name}: no job declares `runs-on:`")
    return errors


def check_workflows(errors: list[str], directory: str = WORKFLOWS) -> None:
    """Every .github/workflows/*.yml must parse, and must look like a workflow."""
    paths = sorted(
        glob.glob(os.path.join(directory, "*.yml")) + glob.glob(os.path.join(directory, "*.yaml"))
    )
    if not paths:
        return
    try:
        import yaml
    except ImportError:
        yaml = None
    for path in paths:
        name = os.path.relpath(path, ROOT) if os.path.abspath(path).startswith(ROOT) else path
        try:
            with open(path, encoding="utf-8") as fh:
                text = fh.read()
        except OSError as exc:
            errors.append(f"{name}: cannot read ({exc})")
            continue
        if yaml is None:
            errors.extend(_structural_failures(name, text))
            continue
        try:
            document = yaml.safe_load(text)
        except yaml.YAMLError as exc:
            first_line = str(exc).strip().splitlines()[0] if str(exc).strip() else exc.__class__.__name__
            errors.append(f"{name}: not valid YAML ({first_line})")
            continue
        errors.extend(_workflow_failures(name, document))


def check_ci_aggregator(errors: list[str], directory: str = WORKFLOWS) -> None:
    """The `CI` aggregator job must keep the exact shape a required check depends on.

    A branch ruleset can require the status check named `CI`. GitHub matches that
    string literally: rename the job, or drop `if: always()` (which is what makes the
    job run when everything it needs was skipped), and the check stops appearing - so
    every pull request waits forever without an error anywhere. This is a textual
    check on purpose: it has to work without PyYAML as well.
    """
    path = os.path.join(directory, "ci.yml")
    try:
        with open(path, encoding="utf-8") as fh:
            lines = fh.read().splitlines()
    except OSError:
        errors.append(f"{os.path.join(directory, 'ci.yml')}: missing (the `CI` aggregator job lives there)")
        return
    wanted = {
        "job id `ci`": re.compile(r"^  ci:\s*$"),
        "`name: CI`": re.compile(r"^    name: CI\s*$"),
        "`if: always()`": re.compile(r"^    if: always\(\)\s*$"),
    }
    for label, pattern in wanted.items():
        if not any(pattern.match(line) for line in lines):
            errors.append(
                f"ci.yml: the aggregator must keep {label}; a required status check "
                "named `CI` silently stops matching otherwise"
            )


def check_tracked_secrets(errors: list[str]) -> None:
    proc = subprocess.run(
        ["git", "ls-files"],
        cwd=ROOT,
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode != 0:
        return
    for path in proc.stdout.splitlines():
        for pat in FORBIDDEN_TRACKED_PATTERNS:
            if pat.search(path):
                errors.append(f"Sensitive/local file must not be tracked in git: {path}")
                break


def main() -> int:
    errors: list[str] = []
    check_l10n_resources(errors)
    check_manifest_invariants(errors)
    check_workflows(errors)
    check_ci_aggregator(errors)
    check_tracked_secrets(errors)

    if errors:
        print(f"Repo checks failed ({len(errors)} issue(s)):", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    parser = "parsed" if yaml_parser_available() else "structure only (PyYAML unavailable)"
    print(
        "Repo checks passed: l10n XML resources, AndroidManifest invariants, "
        f"workflow YAML ({parser}), CI aggregator job, tracked-secret guard."
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())