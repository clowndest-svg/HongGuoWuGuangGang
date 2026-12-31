# SPDX-License-Identifier: GPL-3.0-only
"""Fast, zero-external-dependency cross-end release & parity contract test gate.

Verifies:
1. Cross-end version & versionCode synchronization across Android TV (:app),
   Android Mobile (:mobile), Windows Desktop (package.json / package-lock.json /
   updater.ts / App.vue / vite.config.ts), Portal (apps.json / manifest.ts),
   README.md, and 小米电视安装与使用说明.md.
2. Canonical GitHub repository (clowndest-svg/HongGuoWuGuangGang), zero stale
   upstream OTA/portal/doc references, exact RSA-2048 OTA public key PEM parity
   between Desktop and Portal, publish-desktop-ota.ps1 credential hygiene, and
   .gitignore secret/scratch guards.
3. Cross-end 180-tag canonical emoji table parity between :core
   (CommentEmojiText.kt) and Desktop (desktop/src/utils/emoji.ts), plus API 21
   compatibility defense-in-depth for :core Kotlin sources.
"""

from __future__ import annotations

import base64
import json
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

CANONICAL_GITHUB_REPO = "clowndest-svg/HongGuoWuGuangGang"
CANONICAL_MIRROR_PREFIX = (
    f"https://github.com/{CANONICAL_GITHUB_REPO}/releases/download/"
)
STALE_GITHUB_REPO = "N3urda/hongguoTV"
CANONICAL_SELF_HOSTED_HOST = "www.scientificexploration.art"
STALE_APEX_HOST = "scientificexploration.art"
STALE_APEX_ORIGIN = f"https://{STALE_APEX_HOST}"

SEMVER_RE = re.compile(r"^(0|[1-9]\d{0,4})\.(0|[1-9]\d?)\.(0|[1-9]\d?)$")
RSA_ENCRYPTION_OID_DER = bytes.fromhex("06092a864886f70d010101")
RSA_EXPONENT_65537_DER = bytes.fromhex("0203010001")
TEXT_SUFFIXES = frozenset(
    {
        ".ts",
        ".tsx",
        ".js",
        ".mjs",
        ".cjs",
        ".vue",
        ".json",
        ".html",
        ".css",
        ".kt",
        ".md",
        ".ps1",
        ".yml",
        ".yaml",
        ".xml",
        ".txt",
    }
)


def read_utf8(rel_path: str) -> str:
    path = ROOT / rel_path
    if not path.is_file():
        raise AssertionError(f"Required contract file missing: {rel_path}")
    return path.read_text(encoding="utf-8")


def parse_semver(version: str, source: str) -> tuple[int, int, int]:
    match = SEMVER_RE.fullmatch(version)
    if not match:
        raise AssertionError(
            f"Invalid semantic version {version!r} parsed from {source}"
        )
    return int(match.group(1)), int(match.group(2)), int(match.group(3))


def parse_gradle_android_config(rel_path: str) -> dict[str, object]:
    text = read_utf8(rel_path)

    app_id_match = re.search(
        r'(?m)^\s*applicationId\s*=\s*"([^"]+)"',
        text,
    )
    if not app_id_match:
        raise AssertionError(f"Failed to parse applicationId from {rel_path}")

    code_match = re.search(
        r"(?m)^\s*versionCode\s*=\s*(?:[^\n]*\?:\s*)?(\d+)\b",
        text,
    )
    if not code_match:
        raise AssertionError(f"Failed to parse versionCode from {rel_path}")

    name_match = re.search(
        r'(?m)^\s*versionName\s*=\s*(?:[^\n]*\?:\s*)?"([^"]+)"',
        text,
    )
    if not name_match:
        raise AssertionError(f"Failed to parse versionName from {rel_path}")

    version_code = int(code_match.group(1))
    version_name = name_match.group(1)
    parse_semver(version_name, rel_path)
    if version_code <= 0:
        raise AssertionError(
            f"versionCode must be positive in {rel_path}, got {version_code}"
        )

    return {
        "applicationId": app_id_match.group(1),
        "versionCode": version_code,
        "versionName": version_name,
    }


def parse_desktop_release_metadata() -> dict[str, object]:
    pkg = json.loads(read_utf8("desktop/package.json"))
    pkg_version = pkg["version"]
    major, minor, patch = parse_semver(pkg_version, "desktop/package.json")
    expected_code = major * 10000 + minor * 100 + patch
    app_id = pkg.get("build", {}).get("appId")

    lock = json.loads(read_utf8("desktop/package-lock.json"))
    lock_version = lock.get("version")
    lock_root_pkg_version = lock.get("packages", {}).get("", {}).get("version")

    updater_text = read_utf8("desktop/electron/updater.ts")
    updater_name_match = re.search(
        r"(?m)^\s*export\s+const\s+CURRENT_VERSION_NAME\s*=\s*['\"]([^'\"]+)['\"]\s*;",
        updater_text,
    )
    if not updater_name_match:
        raise AssertionError(
            "Failed to parse CURRENT_VERSION_NAME from desktop/electron/updater.ts"
        )
    updater_code_match = re.search(
        r"(?m)^\s*export\s+const\s+CURRENT_VERSION_CODE\s*=\s*(\d+)\s*;",
        updater_text,
    )
    if not updater_code_match:
        raise AssertionError(
            "Failed to parse CURRENT_VERSION_CODE from desktop/electron/updater.ts"
        )
    updater_pkg_match = re.search(
        r"(?m)^\s*const\s+ALLOWED_PACKAGE_NAME\s*=\s*['\"]([^'\"]+)['\"]\s*;",
        updater_text,
    )
    if not updater_pkg_match:
        raise AssertionError(
            "Failed to parse ALLOWED_PACKAGE_NAME from desktop/electron/updater.ts"
        )

    app_vue_text = read_utf8("desktop/src/App.vue")
    app_vue_version_match = re.search(
        r"(?m)^\s*const\s+(?:appVersion|currentVersion)\s*=\s*[^\n]*?['\"](\d+\.\d+\.\d+)['\"]\s*;",
        app_vue_text,
    )
    if not app_vue_version_match:
        raise AssertionError(
            "Failed to parse fallback appVersion/currentVersion from desktop/src/App.vue"
        )

    vite_config_text = read_utf8("desktop/vite.config.ts")
    has_vite_define = bool(
        re.search(
            r"__APP_VERSION__\s*:\s*JSON\.stringify\(\s*pkg\.version\s*\)",
            vite_config_text,
        )
    )

    return {
        "packageVersion": pkg_version,
        "expectedVersionCode": expected_code,
        "appId": app_id,
        "lockVersion": lock_version,
        "lockRootPackageVersion": lock_root_pkg_version,
        "updaterVersionName": updater_name_match.group(1),
        "updaterVersionCode": int(updater_code_match.group(1)),
        "updaterPackageName": updater_pkg_match.group(1),
        "appVueVersion": app_vue_version_match.group(1),
        "hasViteAppVersionDefine": has_vite_define,
    }


def expected_desktop_mirror_url(version: str) -> str:
    return (
        f"{CANONICAL_MIRROR_PREFIX}desktop-v{version}/"
        f"hongguotv-desktop-{version}-win64.exe"
    )


def parse_markdown_release_row(
    rel_path: str, package_id: str
) -> dict[str, object]:
    text = read_utf8(rel_path)
    token = f"`{package_id}`"
    rows = [
        line
        for line in text.splitlines()
        if line.lstrip().startswith("|") and token in line
    ]
    if len(rows) != 1:
        raise AssertionError(
            f"Expected exactly 1 release table row for {package_id} in "
            f"{rel_path}, found {len(rows)}"
        )
    row = rows[0]

    ver_match = re.search(r"`v(\d+\.\d+\.\d+)`\s*\(`(\d+)`\)", row)
    if not ver_match:
        raise AssertionError(
            f"Failed to parse version/versionCode for {package_id} in {rel_path}: {row}"
        )

    sha_match = re.search(r"`([0-9a-f]{64})`", row)
    if not sha_match:
        raise AssertionError(
            f"Failed to parse SHA-256 digest for {package_id} in {rel_path}: {row}"
        )

    return {
        "versionName": ver_match.group(1),
        "versionCode": int(ver_match.group(2)),
        "sha256": sha_match.group(1),
        "row": row,
    }


def extract_pem_constant(rel_path: str, const_name: str) -> str:
    text = read_utf8(rel_path)
    pattern = re.compile(
        rf"export\s+const\s+{re.escape(const_name)}\s*=\s*`"
        rf"(-----BEGIN PUBLIC KEY-----[\s\S]*?-----END PUBLIC KEY-----)\s*`\s*;",
    )
    match = pattern.search(text)
    if not match:
        raise AssertionError(
            f"Failed to extract PEM constant {const_name} from {rel_path}"
        )
    normalized = match.group(1).replace("\r\n", "\n").strip()
    return normalized


def decode_and_validate_rsa2048_spki_pem(pem: str) -> bytes:
    lines = pem.splitlines()
    if (
        len(lines) < 3
        or lines[0] != "-----BEGIN PUBLIC KEY-----"
        or lines[-1] != "-----END PUBLIC KEY-----"
    ):
        raise AssertionError("Malformed PEM header/footer")
    b64_body = "".join(lines[1:-1])
    der = base64.b64decode(b64_body, validate=True)
    if not der.startswith(b"\x30\x82"):
        raise AssertionError("SPKI DER does not begin with ASN.1 SEQUENCE")
    if RSA_ENCRYPTION_OID_DER not in der:
        raise AssertionError("SPKI DER missing rsaEncryption OID")
    if not der.endswith(RSA_EXPONENT_65537_DER):
        raise AssertionError("SPKI DER missing standard RSA exponent 65537")
    # Standard X.509 SubjectPublicKeyInfo for RSA-2048 (e=65537) is 294 bytes.
    if len(der) != 294:
        raise AssertionError(
            f"Expected 294-byte RSA-2048 SPKI DER, got {len(der)} bytes"
        )
    return der


def unescape_source_string(raw: str) -> str:
    def replace_braced(match: re.Match[str]) -> str:
        return chr(int(match.group(1), 16))

    def replace_fixed(match: re.Match[str]) -> str:
        return chr(int(match.group(1), 16))

    out = re.sub(r"\\u\{([0-9A-Fa-f]+)\}", replace_braced, raw)
    out = re.sub(r"\\u([0-9A-Fa-f]{4})", replace_fixed, out)
    return out


def _strip_full_line_comments(block: str) -> list[str]:
    cleaned: list[str] = []
    for raw_line in block.splitlines():
        stripped = raw_line.strip()
        if not stripped or stripped.startswith("//"):
            continue
        cleaned.append(stripped)
    return cleaned


def parse_kotlin_emoji_map_text(text: str, source: str = "<kotlin>") -> dict[str, str]:
    block_match = re.search(
        r"val\s+tagToEmoji\s*:\s*Map<String,\s*String>\s*=\s*mapOf\(([\s\S]*?)\n\s*\)",
        text,
    )
    if not block_match:
        raise AssertionError(f"Failed to locate tagToEmoji mapOf(...) in {source}")

    entry_re = re.compile(r'^"([^"]+)"\s+to\s+"([^"]+)"\s*,?$')
    mapping: dict[str, str] = {}
    duplicates: list[str] = []

    for line in _strip_full_line_comments(block_match.group(1)):
        match = entry_re.fullmatch(line)
        if not match:
            raise AssertionError(
                f"Unrecognized Kotlin tagToEmoji entry in {source}: {line!r}"
            )
        key = unescape_source_string(match.group(1))
        val = unescape_source_string(match.group(2))
        if key in mapping:
            duplicates.append(key)
        mapping[key] = val

    if duplicates:
        raise AssertionError(
            f"Duplicate emoji tags in {source}: {sorted(set(duplicates))}"
        )
    return mapping


def parse_kotlin_emoji_map(rel_path: str) -> dict[str, str]:
    return parse_kotlin_emoji_map_text(read_utf8(rel_path), rel_path)


def parse_ts_emoji_map_text(text: str, source: str = "<ts>") -> dict[str, str]:
    block_match = re.search(
        r"export\s+const\s+TAG_TO_EMOJI\b[^=]*=\s*\{([\s\S]*?)\n\}\s*;",
        text,
    )
    if not block_match:
        raise AssertionError(
            f"Failed to locate export const TAG_TO_EMOJI = {{...}} in {source}"
        )

    entry_re = re.compile(
        r"""^(?:'([^']+)'|"([^"]+)")\s*:\s*(?:'([^']+)'|"([^"]+)")\s*,?$"""
    )
    mapping: dict[str, str] = {}
    duplicates: list[str] = []

    for line in _strip_full_line_comments(block_match.group(1)):
        match = entry_re.fullmatch(line)
        if not match:
            raise AssertionError(
                f"Unrecognized TypeScript TAG_TO_EMOJI entry in {source}: {line!r}"
            )
        key = unescape_source_string(match.group(1) or match.group(2))
        val = unescape_source_string(match.group(3) or match.group(4))
        if key in mapping:
            duplicates.append(key)
        mapping[key] = val

    if duplicates:
        raise AssertionError(
            f"Duplicate emoji tags in {source}: {sorted(set(duplicates))}"
        )
    return mapping


def parse_ts_emoji_map(rel_path: str) -> dict[str, str]:
    return parse_ts_emoji_map_text(read_utf8(rel_path), rel_path)


class CrossEndVersionSyncTest(unittest.TestCase):
    """Contract 1: TV, Mobile, Desktop, Portal, and Docs version sync."""

    @classmethod
    def setUpClass(cls) -> None:
        cls.tv = parse_gradle_android_config("app/build.gradle.kts")
        cls.mobile = parse_gradle_android_config("mobile/build.gradle.kts")
        cls.desktop = parse_desktop_release_metadata()

    def test_android_tv_and_mobile_gradle_build_configs(self) -> None:
        self.assertEqual("com.hongguotv.xiaomi", self.tv["applicationId"])
        self.assertEqual("com.hongguotv.mobile", self.mobile["applicationId"])

        app_gradle = read_utf8("app/build.gradle.kts")
        self.assertRegex(app_gradle, r"(?m)^\s*minSdk\s*=\s*21\b")
        self.assertRegex(
            app_gradle, r"(?m)^\s*if\s*\(\s*!legacyAudio\s*\)\s*minSdk\s*=\s*23\b"
        )

        mobile_gradle = read_utf8("mobile/build.gradle.kts")
        self.assertRegex(mobile_gradle, r"(?m)^\s*minSdk\s*=\s*23\b")

    def test_desktop_version_and_code_synced_across_all_desktop_sources(self) -> None:
        ver = self.desktop["packageVersion"]
        expected_code = self.desktop["expectedVersionCode"]

        self.assertEqual("com.hongguotv.desktop", self.desktop["appId"])
        self.assertEqual("com.hongguotv.desktop", self.desktop["updaterPackageName"])
        self.assertEqual(
            ver,
            self.desktop["lockVersion"],
            "desktop/package-lock.json root version drifted from package.json",
        )
        self.assertEqual(
            ver,
            self.desktop["lockRootPackageVersion"],
            'desktop/package-lock.json packages[""].version drifted from package.json',
        )
        self.assertEqual(
            ver,
            self.desktop["updaterVersionName"],
            "desktop/electron/updater.ts CURRENT_VERSION_NAME drifted from package.json",
        )
        self.assertEqual(
            expected_code,
            self.desktop["updaterVersionCode"],
            "desktop/electron/updater.ts CURRENT_VERSION_CODE does not match "
            "major*10000 + minor*100 + patch",
        )
        self.assertEqual(
            ver,
            self.desktop["appVueVersion"],
            "desktop/src/App.vue fallback appVersion/currentVersion drifted from package.json",
        )
        self.assertTrue(
            self.desktop["hasViteAppVersionDefine"],
            "desktop/vite.config.ts must define __APP_VERSION__ from package.json",
        )

    def test_portal_apps_json_and_manifest_packages_match_all_platforms(self) -> None:
        catalog = json.loads(read_utf8("portal/public/data/apps.json"))
        apps = catalog.get("apps", [])
        hongguo = next((a for a in apps if a.get("id") == "hongguo"), None)
        self.assertIsNotNone(hongguo, "portal/public/data/apps.json missing app 'hongguo'")
        assert hongguo is not None

        platforms = {p["key"]: p for p in hongguo.get("platforms", [])}
        self.assertEqual({"tv", "desktop", "mobile"}, set(platforms.keys()))

        self.assertEqual(
            self.tv["versionName"],
            platforms["tv"]["fallbackVersion"],
            "portal apps.json tv.fallbackVersion drifted from app/build.gradle.kts",
        )
        self.assertEqual(
            self.mobile["versionName"],
            platforms["mobile"]["fallbackVersion"],
            "portal apps.json mobile.fallbackVersion drifted from mobile/build.gradle.kts",
        )
        self.assertEqual(
            self.desktop["packageVersion"],
            platforms["desktop"]["fallbackVersion"],
            "portal apps.json desktop.fallbackVersion drifted from desktop/package.json",
        )
        self.assertEqual(
            expected_desktop_mirror_url(str(self.desktop["packageVersion"])),
            platforms["desktop"].get("mirrorUrl"),
            "portal apps.json desktop.mirrorUrl tag/filename drifted from desktop version",
        )

        manifest_ts = read_utf8("portal/src/api/manifest.ts")
        expected_packages = {
            "tv": str(self.tv["applicationId"]),
            "mobile": str(self.mobile["applicationId"]),
            "desktop": str(self.desktop["appId"]),
        }
        for key, pkg_name in expected_packages.items():
            with self.subTest(platform=key):
                self.assertRegex(
                    manifest_ts,
                    rf"\b{key}\s*:\s*['\"]{re.escape(pkg_name)}['\"]",
                    f"portal/src/api/manifest.ts EXPECTED_PACKAGE_NAMES.{key} mismatch",
                )

    def test_readme_versions_codes_and_desktop_mirror_tag_match_sources(self) -> None:
        tv_row = parse_markdown_release_row("README.md", str(self.tv["applicationId"]))
        mobile_row = parse_markdown_release_row(
            "README.md", str(self.mobile["applicationId"])
        )
        desktop_row = parse_markdown_release_row(
            "README.md", str(self.desktop["appId"])
        )

        self.assertEqual(
            (self.tv["versionName"], self.tv["versionCode"]),
            (tv_row["versionName"], tv_row["versionCode"]),
            "README.md TV version/versionCode drifted from app/build.gradle.kts",
        )
        self.assertEqual(
            (self.mobile["versionName"], self.mobile["versionCode"]),
            (mobile_row["versionName"], mobile_row["versionCode"]),
            "README.md Mobile version/versionCode drifted from mobile/build.gradle.kts",
        )
        self.assertEqual(
            (self.desktop["packageVersion"], self.desktop["updaterVersionCode"]),
            (desktop_row["versionName"], desktop_row["versionCode"]),
            "README.md Desktop version/versionCode drifted from desktop sources",
        )
        self.assertIn(
            expected_desktop_mirror_url(str(self.desktop["packageVersion"])),
            str(desktop_row["row"]),
            "README.md Desktop GitHub release download URL drifted",
        )

    def test_user_guide_versions_highlights_and_digests_match_sources_and_readme(
        self,
    ) -> None:
        guide_path = "小米电视安装与使用说明.md"
        guide_text = read_utf8(guide_path)

        specs = [
            ("tv", str(self.tv["applicationId"]), self.tv["versionName"], self.tv["versionCode"]),
            (
                "mobile",
                str(self.mobile["applicationId"]),
                self.mobile["versionName"],
                self.mobile["versionCode"],
            ),
            (
                "desktop",
                str(self.desktop["appId"]),
                self.desktop["packageVersion"],
                self.desktop["updaterVersionCode"],
            ),
        ]

        for label, pkg_id, expected_ver, expected_code in specs:
            with self.subTest(platform=label):
                guide_row = parse_markdown_release_row(guide_path, pkg_id)
                readme_row = parse_markdown_release_row("README.md", pkg_id)
                self.assertEqual(
                    (expected_ver, expected_code),
                    (guide_row["versionName"], guide_row["versionCode"]),
                    f"{guide_path} {label} version/versionCode drifted from build source",
                )
                self.assertEqual(
                    readme_row["sha256"],
                    guide_row["sha256"],
                    f"{guide_path} {label} SHA-256 drifted from README.md",
                )
                if label == "desktop":
                    self.assertIn(
                        expected_desktop_mirror_url(str(expected_ver)),
                        str(guide_row["row"]),
                        f"{guide_path} Desktop GitHub mirror URL drifted",
                    )

        # Section 3 release highlight headers must also stay in sync.
        self.assertIn(f"全品牌电视 TV 版 `v{self.tv['versionName']}`", guide_text)
        self.assertIn(
            f"安卓手机 / 平板端 `v{self.mobile['versionName']}`", guide_text
        )
        self.assertIn(
            f"Windows 电脑端 `v{self.desktop['packageVersion']}`", guide_text
        )


class CanonicalRepoAndOtaSecurityContractTest(unittest.TestCase):
    """Contract 2: Canonical GitHub repo, RSA-2048 key parity, and publish hygiene."""

    def test_canonical_github_repo_across_core_desktop_portal_and_docs(self) -> None:
        app_updates = read_utf8("core/src/main/kotlin/com/hongguotv/core/AppUpdates.kt")
        self.assertRegex(
            app_updates,
            rf'(?m)^\s*const\s+val\s+REPOSITORY\s*=\s*"{re.escape(CANONICAL_GITHUB_REPO)}"\s*$',
            "AppUpdates.kt REPOSITORY must point to canonical GitHub repository",
        )

        updater_ts = read_utf8("desktop/electron/updater.ts")
        self.assertIn(
            f"'{CANONICAL_MIRROR_PREFIX}'",
            updater_ts,
            "desktop/electron/updater.ts must allow canonical GitHub release mirror prefix",
        )

        manifest_ts = read_utf8("portal/src/api/manifest.ts")
        self.assertIn(
            f"'{CANONICAL_MIRROR_PREFIX}'",
            manifest_ts,
            "portal/src/api/manifest.ts must allow canonical GitHub release mirror prefix",
        )

        apps_json = read_utf8("portal/public/data/apps.json")
        self.assertIn(
            CANONICAL_MIRROR_PREFIX,
            apps_json,
            "portal/public/data/apps.json must reference canonical GitHub release mirror",
        )

        readme = read_utf8("README.md")
        self.assertIn(
            CANONICAL_MIRROR_PREFIX,
            readme,
            "README.md must reference canonical GitHub release mirror",
        )

        guide = read_utf8("小米电视安装与使用说明.md")
        self.assertIn(
            CANONICAL_MIRROR_PREFIX,
            guide,
            "小米电视安装与使用说明.md must reference canonical GitHub release mirror",
        )

    def test_zero_stale_upstream_repo_in_active_ota_portal_and_doc_configs(
        self,
    ) -> None:
        active_files: list[Path] = [
            ROOT / "core/src/main/kotlin/com/hongguotv/core/AppUpdates.kt",
            ROOT / "app/src/main/kotlin/com/hongguotv/nativeapp/AppUpdater.kt",
            ROOT / "mobile/src/main/kotlin/com/hongguotv/mobile/MobileAppUpdater.kt",
            ROOT / "README.md",
            ROOT / "小米电视安装与使用说明.md",
        ]
        for folder in (
            "desktop/electron",
            "desktop/src",
            "portal/src",
            "portal/public/data",
        ):
            base = ROOT / folder
            if base.is_dir():
                active_files.extend(
                    sorted(
                        p
                        for p in base.rglob("*")
                        if p.is_file() and p.suffix.lower() in TEXT_SUFFIXES
                    )
                )

        tools_dir = ROOT / "tools"
        if tools_dir.is_dir():
            active_files.extend(sorted(tools_dir.glob("publish-*.ps1")))

        stale_lower = STALE_GITHUB_REPO.lower()
        violations: list[str] = []
        for path in active_files:
            self.assertTrue(path.is_file(), f"Missing expected active file: {path}")
            content = path.read_text(encoding="utf-8")
            if stale_lower in content.lower():
                violations.append(path.relative_to(ROOT).as_posix())

        self.assertEqual(
            [],
            violations,
            f"Stale repository {STALE_GITHUB_REPO!r} still referenced in active configs: {violations}",
        )

    def test_canonical_www_self_hosted_domain_across_all_ends_scripts_and_docs(
        self,
    ) -> None:
        app_updates = read_utf8("core/src/main/kotlin/com/hongguotv/core/AppUpdates.kt")
        self.assertRegex(
            app_updates,
            rf'(?m)^\s*const\s+val\s+DEFAULT_PRIMARY_HOST\s*=\s*"{re.escape(CANONICAL_SELF_HOSTED_HOST)}"\s*$',
            "AppUpdates.kt DEFAULT_PRIMARY_HOST must use www.scientificexploration.art",
        )

        updater_ts = read_utf8("desktop/electron/updater.ts")
        self.assertIn(
            f"'https://{CANONICAL_SELF_HOSTED_HOST}/hongguotv/desktop/manifest.json'",
            updater_ts,
        )
        self.assertIn(
            f"'https://{CANONICAL_SELF_HOSTED_HOST}/hongguotv/desktop/'",
            updater_ts,
        )
        self.assertNotIn(
            f"'{STALE_APEX_HOST}'",
            updater_ts,
            "desktop/electron/updater.ts must not trust bare apex host",
        )
        self.assertNotIn(
            STALE_APEX_ORIGIN,
            updater_ts,
            "desktop/electron/updater.ts must not reference bare apex origin",
        )

        portal_html = read_utf8("portal/index.html")
        self.assertIn(f"https://{CANONICAL_SELF_HOSTED_HOST}/apps/", portal_html)
        self.assertNotIn(
            STALE_APEX_ORIGIN,
            portal_html,
            "portal/index.html CSP/OG metadata must not reference bare apex origin",
        )

        manifest_ts = read_utf8("portal/src/api/manifest.ts")
        self.assertIn(f"'{CANONICAL_SELF_HOSTED_HOST}'", manifest_ts)
        self.assertNotIn(
            f"'{STALE_APEX_HOST}'",
            manifest_ts,
            "portal/src/api/manifest.ts OFFICIAL_HOSTS must not include bare apex host",
        )

        for doc_path in ("README.md", "小米电视安装与使用说明.md"):
            text = read_utf8(doc_path)
            self.assertIn(f"https://{CANONICAL_SELF_HOSTED_HOST}/apps/", text)
            self.assertNotIn(
                STALE_APEX_ORIGIN,
                text,
                f"{doc_path} must not reference bare apex origin {STALE_APEX_ORIGIN}",
            )

        for script_rel in ("tools/publish-portal.ps1", "tools/upload-reward-qr.ps1"):
            script_path = ROOT / script_rel
            if script_path.is_file():
                script_text = script_path.read_text(encoding="utf-8")
                self.assertIn(f"'{CANONICAL_SELF_HOSTED_HOST}'", script_text)
                self.assertNotIn(
                    f"'{STALE_APEX_HOST}'",
                    script_text,
                    f"{script_rel} default $Domain must use {CANONICAL_SELF_HOSTED_HOST}",
                )

    def test_rsa2048_public_key_pem_exact_equality_between_desktop_and_portal(
        self,
    ) -> None:
        desktop_pem = extract_pem_constant(
            "desktop/electron/updater.ts", "DESKTOP_UPDATE_PUBLIC_KEY_PEM"
        )
        portal_pem = extract_pem_constant(
            "portal/src/api/manifest.ts", "OTA_PUBLIC_KEY_PEM"
        )

        self.assertEqual(
            desktop_pem,
            portal_pem,
            "RSA-2048 OTA public key PEM mismatch between desktop/electron/updater.ts "
            "and portal/src/api/manifest.ts",
        )
        der = decode_and_validate_rsa2048_spki_pem(desktop_pem)
        self.assertEqual(294, len(der))

    def test_publish_desktop_ota_script_has_no_gh_auth_cfg_disk_writes(self) -> None:
        script_path = ROOT / "tools/publish-desktop-ota.ps1"
        if not script_path.is_file():
            self.skipTest(
                "tools/publish-desktop-ota.ps1 is gitignored and absent in this checkout"
            )

        text = script_path.read_text(encoding="utf-8")
        self.assertNotIn(
            "gh-auth.cfg",
            text.lower(),
            "tools/publish-desktop-ota.ps1 must never write or reference gh-auth.cfg on disk",
        )
        self.assertIn(
            CANONICAL_GITHUB_REPO,
            text,
            "tools/publish-desktop-ota.ps1 must default to canonical GitHub repository",
        )
        self.assertRegex(
            text,
            r"curl\.exe[^\r\n]*\s-K\s+-(?:\s|$)",
            "tools/publish-desktop-ota.ps1 must stream curl auth headers via stdin (-K -)",
        )

    def test_gitignore_blocks_publish_scratch_and_gh_auth_cfg(self) -> None:
        gitignore_lines = {
            line.strip()
            for line in read_utf8(".gitignore").splitlines()
            if line.strip() and not line.lstrip().startswith("#")
        }
        required_rules = (
            "output/.publish-desktop-*/",
            "**/gh-auth.cfg",
            "keystore/",
            "keystore.properties",
            "*.jks",
            "*.pem",
            "*.key",
            "tools/publish-*.ps1",
        )
        for rule in required_rules:
            with self.subTest(rule=rule):
                self.assertIn(
                    rule,
                    gitignore_lines,
                    f".gitignore is missing required security/hygiene rule: {rule}",
                )


class CrossEndEmojiAndApi21ParityTest(unittest.TestCase):
    """Contract 3: 180-tag emoji parity and :core API 21 compatibility guards."""

    def test_core_and_desktop_180_tag_canonical_emoji_parity(self) -> None:
        core_map = parse_kotlin_emoji_map(
            "core/src/main/kotlin/com/hongguotv/core/CommentEmojiText.kt"
        )
        desktop_map = parse_ts_emoji_map("desktop/src/utils/emoji.ts")

        self.assertGreaterEqual(
            len(core_map),
            180,
            f"Expected >= 180 canonical emoji tags in CommentEmojiText.kt, got {len(core_map)}",
        )
        self.assertGreaterEqual(
            len(desktop_map),
            180,
            f"Expected >= 180 canonical emoji tags in desktop/src/utils/emoji.ts, got {len(desktop_map)}",
        )

        missing_in_desktop = sorted(set(core_map) - set(desktop_map))
        extra_in_desktop = sorted(set(desktop_map) - set(core_map))
        self.assertEqual(
            [],
            missing_in_desktop,
            f"Emoji tags present in :core but missing in desktop/src/utils/emoji.ts: {missing_in_desktop}",
        )
        self.assertEqual(
            [],
            extra_in_desktop,
            f"Emoji tags present in desktop/src/utils/emoji.ts but missing in :core: {extra_in_desktop}",
        )

        glyph_mismatches = [
            (
                tag,
                core_map[tag],
                [hex(ord(c)) for c in core_map[tag]],
                desktop_map[tag],
                [hex(ord(c)) for c in desktop_map[tag]],
            )
            for tag in sorted(core_map)
            if core_map[tag] != desktop_map[tag]
        ]
        self.assertEqual(
            [],
            glyph_mismatches,
            f"Unicode glyph mismatch between :core and desktop emoji tables: {glyph_mismatches}",
        )

        tag_re = re.compile(r"^\[[^\[\]［］【】\r\n]{1,20}\]$")
        for tag, glyph in core_map.items():
            self.assertRegex(tag, tag_re, f"Malformed canonical emoji tag: {tag!r}")
            self.assertTrue(glyph.strip(), f"Empty emoji glyph for tag: {tag!r}")

    def test_core_signer_resilient_dns_and_main_sources_are_api21_safe(self) -> None:
        explicit_targets = (
            "core/src/main/kotlin/com/hongguotv/core/Signer.kt",
            "core/src/main/kotlin/com/hongguotv/core/ResilientDns.kt",
        )
        for rel_path in explicit_targets:
            with self.subTest(file=rel_path):
                text = read_utf8(rel_path)
                self.assertNotIn(
                    "java.util.Base64",
                    text,
                    f"{rel_path} must not use java.util.Base64 (breaks Android API 21-25)",
                )
                self.assertNotIn(
                    ".removeIf",
                    text,
                    f"{rel_path} must not use Collection.removeIf (breaks Android API 21-23)",
                )

        core_main_root = ROOT / "core/src/main/kotlin"
        kt_files = sorted(core_main_root.rglob("*.kt"))
        self.assertGreater(len(kt_files), 0, "Expected Kotlin sources in core/src/main/kotlin")

        base64_violations: list[str] = []
        remove_if_violations: list[str] = []
        for kt_file in kt_files:
            text = kt_file.read_text(encoding="utf-8")
            rel = kt_file.relative_to(ROOT).as_posix()
            if "java.util.Base64" in text:
                base64_violations.append(rel)
            if ".removeIf" in text:
                remove_if_violations.append(rel)

        self.assertEqual(
            [],
            base64_violations,
            f"java.util.Base64 forbidden in core/src/main/kotlin: {base64_violations}",
        )
        self.assertEqual(
            [],
            remove_if_violations,
            f".removeIf forbidden in core/src/main/kotlin: {remove_if_violations}",
        )


class ContractParserSelfTest(unittest.TestCase):
    """Ensure contract parsers fail closed on malformed or drifted inputs."""

    def test_semver_parser_rejects_non_canonical_versions(self) -> None:
        self.assertEqual((1, 0, 16), parse_semver("1.0.16", "test"))
        for invalid in ("01.0.0", "1.0", "1.0.16-beta.1", "v1.0.16", ""):
            with self.subTest(version=invalid), self.assertRaises(AssertionError):
                parse_semver(invalid, "test")

    def test_rsa2048_spki_validator_rejects_tampered_pem(self) -> None:
        bad_pem = (
            "-----BEGIN PUBLIC KEY-----\n"
            + base64.b64encode(b"\x30\x82\x00\x10" + b"\x00" * 16).decode("ascii")
            + "\n-----END PUBLIC KEY-----"
        )
        with self.assertRaises(AssertionError):
            decode_and_validate_rsa2048_spki_pem(bad_pem)

    def test_emoji_parsers_reject_duplicates_and_unrecognized_entries(self) -> None:
        dup_kt = (
            'val tagToEmoji: Map<String, String> = mapOf(\n'
            '    "[笑哭]" to "😂",\n'
            '    "[笑哭]" to "🤣",\n'
            ')\n'
        )
        with self.assertRaisesRegex(AssertionError, "Duplicate emoji tags"):
            parse_kotlin_emoji_map_text(dup_kt, "dup.kt")

        bad_ts = (
            "export const TAG_TO_EMOJI: Readonly<Record<string, string>> = {\n"
            "  '[笑哭]': '😂',\n"
            "  ...otherMap,\n"
            "};\n"
        )
        with self.assertRaisesRegex(AssertionError, "Unrecognized TypeScript"):
            parse_ts_emoji_map_text(bad_ts, "bad.ts")


if __name__ == "__main__":
    unittest.main()
