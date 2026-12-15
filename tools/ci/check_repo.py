#!/usr/bin/env python3
"""Fast zero-dependency repository checks for PRs and local development.

Validates:
  1. Localization XML resources (well-formed, no duplicate keys, no ExtraTranslation,
     placeholder parity, locales_config.xml in sync with shipped values-* folders).
  2. AndroidManifest.xml security invariants (allowBackup=false, dataExtractionRules,
     internal components non-exported, permission-gated exported components).
  3. No sensitive local build/signing/Firebase files tracked in git.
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
    check_tracked_secrets(errors)

    if errors:
        print(f"Repo checks failed ({len(errors)} issue(s)):", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    print("Repo checks passed: l10n XML resources, AndroidManifest invariants, tracked-secret guard.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
