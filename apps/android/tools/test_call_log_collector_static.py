#!/usr/bin/env python3
"""验证只读通话记录与应用、设备原语、后台任务之间的边界。"""

import json
import re
import sys
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

# 仓库根目录的 unittest 模块入口与直接运行脚本共享同一套检查。
TOOLS_DIR = Path(__file__).resolve().parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

from call_log_source_checks import (
    _on_stop_job_uses_fresh_runtime_factory,
    assert_production_dependencies_allowed,
    dependency_declarations,
    mask_kotlin_non_code,
    without_comments,
)
from call_log_stop_samples import accepted_overrides, rejected_overrides, retry_decoys

ROOT = TOOLS_DIR.parent
CALL_LOG_ROOT = ROOT / "call-log-collector"
SETTINGS_GRADLE = ROOT / "settings.gradle.kts"
APP_BUILD_GRADLE = ROOT / "app" / "build.gradle.kts"
APP_MANIFEST = ROOT / "app" / "src" / "main" / "AndroidManifest.xml"
ASSISTANT_HOLDER_BUILD_GRADLE = ROOT / "assistant-holder" / "build.gradle.kts"
ASSISTANT_HOLDER_MANIFEST = ROOT / "assistant-holder" / "src" / "main" / "AndroidManifest.xml"
FORBIDDEN_SURFACES = ROOT / "gradle" / "mvp-forbidden-surfaces.gradle.kts"
CALL_LOG_SOURCES = CALL_LOG_ROOT / "src/main/kotlin/com/openandroidintelligence/calls"
CALL_LOG_READER = CALL_LOG_SOURCES / "AndroidCallLogReader.kt"
CALL_LOG_CAPABILITY_PROVIDER = CALL_LOG_SOURCES / "AndroidCallLogCapabilityProvider.kt"
CALL_LOG_SCHEDULER = CALL_LOG_SOURCES / "CallLogSyncScheduler.kt"
CALL_LOG_JOB_SERVICE = CALL_LOG_SOURCES / "CallLogSyncJobService.kt"
ANDROID_NS = "{http://schemas.android.com/apk/res/android}"
DEVICE_ROOT = ROOT / "device-primitives"
DEVICE_MANIFEST = DEVICE_ROOT / "src/main/AndroidManifest.xml"


VALID_BUILD = """
    dependencies {
        implementation(project(":capability-ports"))
        implementation(project(":capability-sync-runtime"))
        implementation(project(":core-model"))
        implementation(project(":encrypted-store"))
        implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
        testImplementation("junit:junit:4.13.2")
    }
"""


def manifest_permissions(root: ET.Element) -> list[str | None]:
    return [
        element.get(f"{ANDROID_NS}name")
        for element in root
        if isinstance(element.tag, str)
        and (element.tag == "uses-permission" or element.tag.startswith("uses-permission-"))
    ]


class CallLogCollectorStaticTest(unittest.TestCase):
    def test_call_log_collector_is_registered_with_only_approved_dependencies(self):
        self.assertIn('":call-log-collector"', without_comments(SETTINGS_GRADLE.read_text(encoding="utf-8")))
        app = dependency_declarations(APP_BUILD_GRADLE.read_text(encoding="utf-8"))
        primitives = dependency_declarations((DEVICE_ROOT / "build.gradle.kts").read_text(encoding="utf-8"))
        self.assertIn(("runtimeOnly", 'project(":device-primitives")'), app)
        self.assertFalse(any(":call-log-collector" in target for _, target in app))
        self.assertIn(("implementation", 'project(":call-log-collector")'), primitives)

        build = (CALL_LOG_ROOT / "build.gradle.kts").read_text(encoding="utf-8")
        self.assertIn('namespace = "com.openandroidintelligence.calls"', build)
        assert_production_dependencies_allowed(build)

    def test_production_dependency_allowlist_rejects_other_scopes_and_targets(self):
        valid_build = VALID_BUILD
        for invalid_declaration in (
            'implementation(project(":transport"))',
            'implementation("com.squareup.okhttp3:okhttp:4.12.0")',
            'api(project(":capability-ports"))',
            'compileOnly("com.example:compile-only:1.0")',
            'runtimeOnly("com.example:runtime-only:1.0")',
            'implementation(\n'
            '                    "com.squareup.okhttp3:okhttp:4.12.0"\n'
            '                )',
            'debugImplementation("com.example:debug-only:1.0")',
        ):
            with self.subTest(invalid_declaration=invalid_declaration):
                self.assertRaises(
                    AssertionError,
                    assert_production_dependencies_allowed,
                    valid_build.replace(
                        'testImplementation("junit:junit:4.13.2")',
                        f"{invalid_declaration}\n"
                        '                testImplementation("junit:junit:4.13.2")',
                    ),
                )

    def test_only_the_closed_call_log_runtime_dependencies_are_allowed(self):
        valid_build = VALID_BUILD
        assert_production_dependencies_allowed(valid_build)
        for extra in (
            'implementation(project(":contacts"))',
            'implementation(project(":calendar"))',
            'implementation(project(":sensors"))',
            'implementation("com.example:unapproved:1.0")',
        ):
            with self.subTest(extra=extra):
                self.assertRaises(
                    AssertionError,
                    assert_production_dependencies_allowed,
                    valid_build.replace(
                        'testImplementation("junit:junit:4.13.2")',
                        f"{extra}\n                testImplementation(\"junit:junit:4.13.2\")",
                    ),
                )

    def test_production_dependency_allowlist_scans_a_second_dependencies_block(self):
        first_block = VALID_BUILD
        for invalid_declaration in (
            'implementation(project(":transport"))',
            'implementation("com.squareup.okhttp3:okhttp:4.12.0")',
            'debugImplementation("com.example:debug-only:1.0")',
        ):
            with self.subTest(invalid_declaration=invalid_declaration):
                self.assertRaises(
                    AssertionError,
                    assert_production_dependencies_allowed,
                    f"{first_block}\n            dependencies {{\n                {invalid_declaration}\n            }}\n",
                )

    def test_nested_dependencies_block_inside_other_block_is_not_module_block(self):
        build = """
            configure("nested") {
                dependencies {
                    implementation(project(":transport"))
                }
            }
        """
        assert_production_dependencies_allowed(build + VALID_BUILD)

    def test_dependency_keyword_inside_a_raw_string_is_not_a_module_block(self):
        sample = 'val marker = """dependencies { implementation(project(":transport")) }"""'
        assert_production_dependencies_allowed(sample + "\n" + VALID_BUILD)

    def test_main_and_device_manifests_keep_call_log_read_only(self):
        root = ET.parse(APP_MANIFEST).getroot()
        # 按功能限定到具体来源。录音属于语音输入，电话状态仅供短信订阅判断。
        app_permissions = {
            "INTERNET", "ACCESS_NETWORK_STATE", "RECORD_AUDIO", "SEND_SMS", "RECEIVE_BOOT_COMPLETED",
            "FOREGROUND_SERVICE", "FOREGROUND_SERVICE_DATA_SYNC", "FOREGROUND_SERVICE_SPECIAL_USE",
            "FOREGROUND_SERVICE_MEDIA_PROJECTION", "POST_NOTIFICATIONS", "POST_PROMOTED_NOTIFICATIONS",
        }
        self.assertCountEqual([f"android.permission.{name}" for name in app_permissions], manifest_permissions(root))
        device = ET.parse(DEVICE_MANIFEST).getroot()
        self.assertCountEqual([
            "android.permission.READ_CALL_LOG", "android.permission.READ_SMS", "android.permission.SEND_SMS",
            "android.permission.READ_PHONE_STATE", "${applicationId}.permission.SMS_SENT",
        ], manifest_permissions(device))
        telephony_feature = next(
            (
                feature
                for feature in root.findall("uses-feature")
                if feature.get(f"{ANDROID_NS}name") == "android.hardware.telephony"
            ),
            None,
        )
        self.assertIsNotNone(telephony_feature)
        self.assertEqual("false", telephony_feature.get(f"{ANDROID_NS}required"))

    def test_call_log_job_service_is_private_and_platform_bound(self):
        # 现行调度只允许统一设备推送服务，旧采集器不能单独注册后台任务。
        app = ET.parse(APP_MANIFEST).getroot()
        jobs = [node for node in app.findall(".//service") if node.get(f"{ANDROID_NS}name") == ".DevicePushJobService"]
        self.assertEqual(1, len(jobs))
        self.assertEqual("false", jobs[0].get(f"{ANDROID_NS}exported"))
        self.assertEqual("android.permission.BIND_JOB_SERVICE", jobs[0].get(f"{ANDROID_NS}permission"))
        for path in ROOT.glob("*/src/*/AndroidManifest.xml"):
            root = ET.parse(path).getroot()
            self.assertFalse(any(
                service.get(f"{ANDROID_NS}name", "").endswith("CallLogSyncJobService")
                for service in root.findall(".//service")
            ), path)
        device = ET.parse(DEVICE_MANIFEST).getroot()
        self.assertEqual([], device.findall(".//service"))
        self.assertEqual([], device.findall(".//receiver"))
        providers = device.findall(".//provider")
        self.assertEqual(1, len(providers))
        self.assertEqual("false", providers[0].get(f"{ANDROID_NS}exported"))
        self.assertEqual("com.openandroidintelligence.device.primitives.PrimitiveBootstrapProvider",
                         providers[0].get(f"{ANDROID_NS}name"))

    def test_plugin_is_query_only_and_has_no_background_or_network_request(self):
        source = ROOT.parents[1] / "plugins/call-log/manifest.json"
        manifest = json.loads(source.read_text(encoding="utf-8"))
        capability = manifest["capabilities"]
        self.assertEqual(["kernel.call-log.read"], [item["id"] for item in capability["kernelPrimitives"]])
        self.assertEqual(["org.openandroidintelligence.call-log.query"], [item["id"] for item in capability["provides"]])
        self.assertEqual([], manifest["security"]["network"])
        self.assertEqual("protected-wasm", manifest["runtime"]["type"])
        self.assertEqual({"requested": False, "minimumIntervalSeconds": None}, manifest["security"]["background"])

    def test_call_log_scheduling_has_no_reboot_persistence_surface(self):
        root = ET.parse(APP_MANIFEST).getroot()
        # 只允许私有的 Remote Host 解锁引导，通话记录与短信都不能注册开机任务。
        boot_receivers = [receiver for receiver in root.findall(".//receiver") if any(
            action.get(f"{ANDROID_NS}name") in {"android.intent.action.BOOT_COMPLETED", "android.intent.action.LOCKED_BOOT_COMPLETED"}
            for action in receiver.findall("intent-filter/action")
        )]
        self.assertEqual([(".RemoteHostBootReceiver", "false")], [
            (receiver.get(f"{ANDROID_NS}name"), receiver.get(f"{ANDROID_NS}exported")) for receiver in boot_receivers
        ])

        # 覆盖安装由同一私有 Host 恢复入口处理，避免把其他设备能力升级成后台服务。
        self.assertEqual({"android.intent.action.BOOT_COMPLETED", "android.intent.action.MY_PACKAGE_REPLACED"}, {
            action.get(f"{ANDROID_NS}name") for action in boot_receivers[0].findall("intent-filter/action")
        })

        scheduler = CALL_LOG_SCHEDULER.read_text(encoding="utf-8")
        self.assertIn(".setPersisted(false)", scheduler)
        self.assertNotIn(".setPersisted(true)", scheduler)

        service = CALL_LOG_JOB_SERVICE.read_text(encoding="utf-8")
        self.assertIn("START_NOT_STICKY", service)
        self.assertTrue(_on_stop_job_uses_fresh_runtime_factory(service))

    def test_stop_retry_factory_lookup_must_be_inside_on_stop_job_lambda(self):
        start_only_lookup = """
            class CallLogSyncJobService {
                override fun onStartJob(params: JobParameters): Boolean {
                    return retryCallLogJobAfterStop {
                        CallLogRuntimeFactoryRegistry.create(applicationContext)
                    }
                }

                override fun onStopJob(params: JobParameters): Boolean {
                    return retryCallLogJobAfterStop { CallLogRuntime.denyFirst() }
                }
            }
        """
        direct_stop_lookup = """
            class CallLogSyncJobService {
                override fun onStopJob(params: JobParameters): Boolean {
                    return retryCallLogJobAfterStop {
                        CallLogRuntimeFactoryRegistry.create( applicationContext )
                    }
                }
            }
        """

        # 只在启动时读取授权不可用于停止任务的裁决。
        self.assertIn("return retryCallLogJobAfterStop {", start_only_lookup)
        self.assertIn("CallLogRuntimeFactoryRegistry.create(applicationContext)", start_only_lookup)
        self.assertFalse(_on_stop_job_uses_fresh_runtime_factory(start_only_lookup))
        self.assertTrue(_on_stop_job_uses_fresh_runtime_factory(direct_stop_lookup))

    def test_stop_retry_factory_lookup_ignores_kotlin_decoys_and_accepts_expression_body(self):
        for name, source in retry_decoys().items():
            with self.subTest(name=name):
                self.assertFalse(_on_stop_job_uses_fresh_runtime_factory(source))
        self.assertTrue(_on_stop_job_uses_fresh_runtime_factory(accepted_overrides()["expression"]))

    def test_stop_retry_factory_lookup_rejects_suffix_returns_ctor_braces_and_wrong_overload(self):
        for name, source in rejected_overrides().items():
            with self.subTest(name=name):
                self.assertFalse(_on_stop_job_uses_fresh_runtime_factory(source))
        for name, source in accepted_overrides().items():
            with self.subTest(name=name):
                self.assertTrue(_on_stop_job_uses_fresh_runtime_factory(source))

    def test_no_manifest_declares_forbidden_phone_permissions(self):
        forbidden_permissions = {
            "android.permission.WRITE_CALL_LOG",
            "android.permission.CALL_PHONE",
            "android.permission.ANSWER_PHONE_CALLS",
            "android.permission.READ_PHONE_STATE",
            "android.permission.READ_PRECISE_PHONE_STATE",
            "android.permission.READ_VOICEMAIL",
            "android.permission.WRITE_VOICEMAIL",
            "android.permission.RECORD_AUDIO",
            "android.permission.PROCESS_OUTGOING_CALLS",
        }
        for manifest in ROOT.glob("*/src/*/AndroidManifest.xml"):
            declared = set(manifest_permissions(ET.parse(manifest).getroot()))
            if manifest == APP_MANIFEST:
                declared.discard("android.permission.RECORD_AUDIO")
            if manifest == DEVICE_MANIFEST:
                declared.discard("android.permission.READ_PHONE_STATE")
            self.assertFalse(forbidden_permissions & declared, manifest)
            if manifest != DEVICE_MANIFEST:
                self.assertNotIn("android.permission.READ_CALL_LOG", declared, manifest)

    def test_assistant_holder_has_no_call_log_dependency_or_permission(self):
        self.assertNotIn(
            "call-log-collector",
            ASSISTANT_HOLDER_BUILD_GRADLE.read_text(encoding="utf-8"),
        )
        declared_permissions = manifest_permissions(ET.parse(ASSISTANT_HOLDER_MANIFEST).getroot())
        self.assertEqual([], declared_permissions)

    def test_permission_walk_includes_sdk_specific_permission_elements(self):
        root = ET.fromstring(
            '<manifest xmlns:android="http://schemas.android.com/apk/res/android">'
            '<uses-permission-sdk-23 android:name="android.permission.CALL_PHONE" />'
            '</manifest>'
        )
        self.assertEqual(["android.permission.CALL_PHONE"], manifest_permissions(root))

    def test_call_log_module_is_in_the_root_forbidden_surface_scan(self):
        guard = without_comments(FORBIDDEN_SURFACES.read_text(encoding="utf-8"))
        self.assertRegex(guard, r"moduleRoots\s*=\s*rootProject\.subprojects\.map\s*\{")
        self.assertRegex(guard, r"moduleRoots\.forEach\s*\{")
        self.assertNotIn("call-log-collector", guard)
        self.assertIn('":call-log-collector"', without_comments(SETTINGS_GRADLE.read_text(encoding="utf-8")))
        source = "\n".join(mask_kotlin_non_code(path.read_text(encoding="utf-8"))
                           for path in (CALL_LOG_ROOT / "src/main").rglob("*.kt"))
        self.assertNotRegex(source, r"\b(?:URL|Socket|OkHttpClient|ServerSocket|DatagramSocket|VpnService)\b")
        self.assertNotRegex(source, r"\b(?:READ_PHONE_STATE|RECORD_AUDIO|WRITE_CALL_LOG|CALL_PHONE|SEND_SMS)\b")

    def test_call_log_reader_has_the_single_bounded_read_only_provider_surface(self):
        source = without_comments(CALL_LOG_READER.read_text(encoding="utf-8"))
        all_code = "\n".join(mask_kotlin_non_code(path.read_text(encoding="utf-8"))
                             for path in (CALL_LOG_ROOT / "src/main").rglob("*.kt"))
        self.assertEqual(1, all_code.count("CallLog.Calls.CONTENT_URI"))
        self.assertEqual(1, source.count("CallLog.Calls.CONTENT_URI"))
        self.assertIn("CallLog.Calls.LIMIT_PARAM_KEY", source)
        self.assertNotRegex(all_code, r"\b(?:resolver|contentResolver)\s*\.\s*(?:insert|update|delete|bulkInsert)\s*\(")
        projection = re.search(r"\bPROJECTION\s*=\s*arrayOf\s*\(([^)]+)\)", without_comments(source))
        self.assertIsNotNone(projection)
        fields = [field.strip() for field in projection[1].split(",") if field.strip()]
        self.assertEqual(['"_id"', '"type"', '"date"', '"duration"', '"number"', "CallLog.Calls.NUMBER_PRESENTATION"], fields)
        self.assertRegex(source, r"getColumnIndexOrThrow\s*\(\s*CallLog\.Calls\.NUMBER_PRESENTATION\s*\)")
        self.assertNotRegex(source, r"(?i)\bLIMIT\s+[0-9?$]")
        self.assertNotRegex(source, r"catch\s*\([^)]*:\s*Throwable\b")
        self.assertEqual(
            ["CallLog.Calls.CONTENT_URI"],
            re.findall(r"CallLog\.[A-Za-z0-9_]+\.CONTENT_URI", source),
        )
        for forbidden_operation in ("insert", "update", "delete", "bulkInsert"):
            with self.subTest(forbidden_operation=forbidden_operation):
                self.assertNotRegex(source, rf"\.{forbidden_operation}\s*\(")
        for forbidden_surface in (
            "Telephony",
            "Telecom",
            "PhoneStateListener",
            "TelephonyManager",
            "TelecomManager",
            "Accessibility",
            "MediaProjection",
            "Socket",
            "URL",
            "ProcessBuilder",
            "Runtime.getRuntime",
            "java.net",
        ):
            with self.subTest(forbidden_surface=forbidden_surface):
                self.assertNotIn(forbidden_surface, source)

    def test_capability_provider_uses_only_the_cursor_helper_for_call_record_id_parsing(self):
        source = without_comments(CALL_LOG_CAPABILITY_PROVIDER.read_text(encoding="utf-8"))
        self.assertEqual(1, source.count('recordId.removePrefix("call:").toLong()'))
        self.assertIn("fun CallsMetadata.toCallLogCursor()", source)
        # 保留封闭的失败类型和审计字段，禁止吸收任意异常或记录原始异常消息。
        self.assertNotRegex(source, r"catch\s*\([^)]*:\s*(?:Throwable|Exception|RuntimeException)\b")
        self.assertNotRegex(source, r"(?:failure|cancelled)\.(?:message|stackTrace)\b")
        self.assertIn("CallLogAuditEvent(", source)


if __name__ == "__main__":
    unittest.main()
