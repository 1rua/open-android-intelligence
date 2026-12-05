#!/usr/bin/env python3
"""Host checks for the narrowly scoped Android SMS collector boundary.

These checks validate registration and prohibited source surfaces only. Kotlin
and TypeScript suites remain the behavioral evidence; device and AAR evidence
must be collected separately.
"""

import json
import re
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
REPO_ROOT = ROOT.parents[1]
SMS_ROOT = ROOT / "sms-collector"
SMS_SOURCE_ROOT = SMS_ROOT / "src" / "main" / "kotlin" / "com" / "openandroidintelligence" / "sms"
INBOX_READER_SOURCE = SMS_SOURCE_ROOT / "AndroidSmsInboxReader.kt"
CAPABILITY_PROVIDER_SOURCE = SMS_SOURCE_ROOT / "AndroidSmsCapabilityProvider.kt"
PRIMITIVE_ROOT = ROOT / "device-primitives" / "src" / "main"
PLUGIN_ROOT = REPO_ROOT / "plugins"
MANIFEST = ROOT / "app" / "src" / "main" / "AndroidManifest.xml"
SETTINGS_GRADLE = ROOT / "settings.gradle.kts"
APP_BUILD_GRADLE = ROOT / "app" / "build.gradle.kts"
CAPABILITY_SPEC = REPO_ROOT / "docs" / "specs" / "2026-12-04-device-capability-authorization-ui-and-sms-send.md"
ANDROID_NS = "{http://schemas.android.com/apk/res/android}"


class SmsCollectorStaticTest(unittest.TestCase):
    def sms_sources(self, source_root: Path = SMS_SOURCE_ROOT) -> dict[Path, str]:
        sources = {path: path.read_text(encoding="utf-8") for path in source_root.rglob("*.kt")}
        self.assertNotEqual({}, sources)
        return sources

    def test_sms_source_walk_includes_nested_kotlin_files(self):
        with tempfile.TemporaryDirectory() as directory:
            nested = Path(directory) / "nested" / "NestedSmsBoundary.kt"
            nested.parent.mkdir()
            nested.write_text("package com.openandroidintelligence.sms\n", encoding="utf-8")

            self.assertIn(nested, self.sms_sources(Path(directory)))

    def test_sms_collector_is_registered_as_an_android_module(self):
        self.assertIn('":sms-collector"', SETTINGS_GRADLE.read_text(encoding="utf-8"))
        self.assertIn('runtimeOnly(project(":device-primitives"))', APP_BUILD_GRADLE.read_text(encoding="utf-8"))
        self.assertIn('implementation(project(":sms-collector"))', (ROOT / "device-primitives" / "build.gradle.kts").read_text(encoding="utf-8"))
        build = (SMS_ROOT / "build.gradle.kts").read_text(encoding="utf-8")
        self.assertIn('namespace = "com.openandroidintelligence.sms"', build)

    def test_reader_uses_the_inbox_uri_and_no_other_sms_or_mms_surface(self):
        source = INBOX_READER_SOURCE.read_text(encoding="utf-8")
        self.assertIn("Telephony.Sms.Inbox.CONTENT_URI", source)
        for forbidden_uri in (
            "Telephony.Sms.Sent.CONTENT_URI",
            "Telephony.Sms.Draft.CONTENT_URI",
            "Telephony.Sms.Outbox.CONTENT_URI",
            "Telephony.Mms",
        ):
            self.assertNotIn(forbidden_uri, source)

    def test_manifest_declares_sms_read_and_send_without_exporting_a_receiver(self):
        root = ET.parse(PRIMITIVE_ROOT / "AndroidManifest.xml").getroot()
        declared_permissions = [
            permission.get(f"{ANDROID_NS}name")
            for permission in root.findall("uses-permission")
        ]
        self.assertIn("android.permission.READ_SMS", declared_permissions)
        self.assertIn("android.permission.SEND_SMS", declared_permissions)
        self.assertIn("android.permission.READ_PHONE_STATE", declared_permissions)
        application = root.find("application")
        self.assertIsNotNone(application)
        self.assertEqual([], application.findall("receiver"))
        self.assertEqual([], application.findall("service"))
        app = ET.parse(MANIFEST).getroot().find("application")
        services = {service.get(f"{ANDROID_NS}name"): service for service in app.findall("service")}
        self.assertFalse(any(name.endswith("SmsSyncJobService") for name in services))
        self.assertEqual("false", services[".DevicePushJobService"].get(f"{ANDROID_NS}exported"))
        self.assertEqual("android.permission.BIND_JOB_SERVICE", services[".DevicePushJobService"].get(f"{ANDROID_NS}permission"))

    def test_sms_plugin_registers_only_query_and_send(self):
        manifest = json.loads((PLUGIN_ROOT / "sms" / "manifest.json").read_text(encoding="utf-8"))
        capabilities = manifest["capabilities"]
        self.assertEqual(
            {("org.openandroidintelligence.sms.query", "1.0.0"), ("org.openandroidintelligence.sms.send", "1.0.0")},
            {(capability["id"], capability["version"]) for capability in capabilities["provides"]},
        )
        self.assertEqual({"kernel.sms.read", "kernel.sms.send"}, {item["id"] for item in capabilities["kernelPrimitives"]})
        self.assertEqual({"requested": False, "minimumIntervalSeconds": None}, manifest["security"]["background"])
        schemas = PLUGIN_ROOT / "schemas"
        self.assertEqual({"sms.json", "sms-send.json"}, {path.name for path in schemas.glob("sms*.json")})
        schema = json.loads((schemas / "sms-send.json").read_text(encoding="utf-8"))
        self.assertEqual({"recipient", "text"}, set(schema["required"]))
        self.assertEqual({"type": "integer", "minimum": 0, "maximum": 2_147_483_646}, schema["properties"]["subscriptionId"])

    def test_sms_source_has_no_forbidden_platform_or_network_escape_surface(self):
        forbidden = re.compile(
            r"VpnService|\b(?:ServerSocket|DatagramSocket|Socket)\b|"
            r"BroadcastReceiver|ContentObserver|NotificationListenerService|"
            r"AccessibilityService|\b(?:URL|HttpUrl|OkHttpClient)\b|"
            r"https?://|ProcessBuilder|Runtime\.getRuntime|/system/bin/|\bexec\s*\(",
            re.IGNORECASE,
        )
        violations = [
            f"{path.relative_to(ROOT)}:{line}"
            for path, source in self.sms_sources().items()
            for line in source.splitlines()
            if forbidden.search(line) and not (
                path.name == "AndroidSmsSendProvider.kt" and "BroadcastReceiver" in line
                or line.lstrip().startswith(("//", "*", "/**")) and "ContentObserver" in line
            )
        ]
        self.assertEqual([], violations)

    def test_provider_preserves_the_full_body_through_the_authorized_content_normalizer(self):
        source = CAPABILITY_PROVIDER_SOURCE.read_text(encoding="utf-8")
        self.assertEqual(2, source.count('content = normalizeContent(body ?: "", scope)'))

    def test_current_spec_records_subscription_and_device_evidence_boundaries(self):
        spec = CAPABILITY_SPEC.read_text(encoding="utf-8")
        for required_statement in ("默认短信", "`subscriptionId`", "`READ_PHONE_STATE`"):
            self.assertIn(required_statement, spec)
        self.assertRegex(spec, r"真实(?:双卡)?设备.*(?:短信|默认卡)")


if __name__ == "__main__":
    unittest.main()
