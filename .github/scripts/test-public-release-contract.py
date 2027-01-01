#!/usr/bin/env python3
"""Guard the public release contract without Android builds or credentials."""
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET
from neutral_palette import self_test as neutral_self_test
from system_palette import self_test as system_palette_self_test
from release_notes import validate as validate_release_notes, self_test as release_notes_self_test

ROOT = Path(__file__).resolve().parents[2]

class PublicReleaseContract(unittest.TestCase):
    def test_emulator_validation_is_manual_only(self):
        validation = (ROOT / '.github/workflows/validate-pr.yml').read_text()
        self.assertIn('  workflow_dispatch:', validation)
        self.assertIn("  emulator:\n    # Real-device verification is preferred; opt in to emulator runtime testing manually.\n    if: github.event_name == 'workflow_dispatch'", validation)
        self.assertIn('testDebugUnitTest', validation)
        self.assertIn('android-emulator-runner', validation)

    def test_curated_release_notes_all_channels(self):
        release_notes_self_test()
        text = (ROOT / "RELEASE_NOTES.md").read_text()
        experimental = validate_release_notes(text, "experimental")
        stable = validate_release_notes(text, "stable")
        self.assertGreaterEqual(len(experimental.splitlines()), 3)
        self.assertGreaterEqual(len(stable.splitlines()), 3)
        self.assertNotEqual(experimental, stable)
        workflow = (ROOT / ".github/workflows/build.yml").read_text()
        self.assertIn("python3 .github/scripts/release_notes.py RELEASE_NOTES.md", workflow)
        self.assertIn("### What's new", workflow)
        self.assertNotIn("changes=$(git log", workflow)
        self.assertIn("release-notes.md", workflow)

    def test_neutral_frame_rejects_navy_and_light(self):
        neutral_self_test()

    def test_system_palette_frame_requires_real_control_color(self):
        system_palette_self_test()

    def test_framework_window_respects_night_mode(self):
        res = ROOT / "app/src/main/res"
        day = ET.parse(res / "values/themes.xml").getroot().find("style")
        night = ET.parse(res / "values-night/themes.xml").getroot().find("style")
        self.assertEqual(day.get("name"), "Theme.PCL")
        self.assertEqual(night.get("name"), day.get("name"))
        self.assertIn("Light.NoActionBar", day.get("parent"))
        self.assertNotIn("Light.", night.get("parent"))
        roles = {item.get("name"): item.text for item in night.findall("item")}
        self.assertEqual(roles["android:windowBackground"], "@color/n2k02_window_background")
        light_roles = {item.get("name"): item.text for item in day.findall("item")}
        self.assertEqual(light_roles["android:windowBackground"], "@color/n2k02_window_background")
        self.assertEqual(light_roles["android:colorAccent"], "@color/n2k02_control_accent")
        self.assertEqual(roles["android:statusBarColor"], "@color/n2k02_surface")
        self.assertEqual(roles["android:navigationBarColor"], "@color/n2k02_surface_container")
        self.assertEqual(roles["android:colorAccent"], "@color/n2k02_control_accent")
        self.assertEqual(light_roles["android:statusBarColor"], "@color/n2k02_surface")
        self.assertEqual(light_roles["android:navigationBarColor"], "@color/n2k02_surface_container")
        self.assertEqual(roles["android:windowLightStatusBar"], "false")
        # The dark parent defaults to light navigation icons. API 26 must not
        # reference the API 27-only windowLightNavigationBar attribute.
        self.assertNotIn("android:windowLightNavigationBar", roles)

    def test_pcl_remains_manual_without_reservable_telecom_admission(self):
        build = (ROOT / "app/build.gradle.kts").read_text()
        self.assertIn('exclude(group = "dev.rikka.shizuku", module = "provider")', build)
        for source in (ROOT / "app/src/main").rglob("*.kt"):
            self.assertNotIn("configureAutoInstall(", source.read_text(), str(source))
        updater = (ROOT / "app/src/main/java/com/pcl/app/LiveUpdater.kt").read_text()
        self.assertIn("val installGuard = UpdateInstallGuard {", updater)
        self.assertIn("CallSafetyPolicy.mayInstall(Hub.service != null", updater)
        self.assertIn("GatewayInCallService.local.value.isNotEmpty()", updater)
        self.assertIn("CallSafetyPolicy.telecomBusy(app)", updater)
        policy = (ROOT / "app/src/main/java/com/pcl/app/CallSafetyPolicy.kt").read_text()
        self.assertIn("!linkActive && !localCalls && telecomBusy == false", policy)
        self.assertIn(".getOrDefault(true)", policy)

    def test_unused_compose_preview_dependencies_removed(self):
        build = (ROOT / "app/build.gradle.kts").read_text()
        self.assertNotIn("androidx.compose.ui:ui-tooling", build)
        for path in (ROOT / "app/src").rglob("*.kt"):
            self.assertNotIn("androidx.compose.ui.tooling.preview", path.read_text())

    def test_token_free_source(self):
        for p in (ROOT / '.github/workflows').glob('*.yml'):
            source = p.read_text()
            self.assertNotIn('secrets.ANDROID_DISTRIBUTION_TOKEN', source, str(p))
            self.assertNotIn('publish-distribution.sh', source, str(p))
        self.assertFalse((ROOT / '.github/scripts/publish-distribution.sh').exists())

    def test_system_theme_pin_is_immutable(self):
        build = (ROOT / "app/build.gradle.kts").read_text()
        self.assertIn('val themeVersion = "0.1.0-exp-bbf520932885"', build)
        self.assertIn('val themeAarSha256 = "dcb9757972cdc9c35683446157456371b9269a3ceb307e1c4f830e2b3878b812"', build)
        self.assertIn('strictly(themeVersion)', build)
        self.assertIn('themeAarSha256', build)

    def test_runtime_uses_public_release_adapter(self):
        build = (ROOT / 'app/build.gradle.kts').read_text()
        versions = re.findall(r'\bimplementation\s*\(\s*"dev\.n2k02:updater:([^"]+)"\s*\)', build)
        self.assertEqual(versions, ["0.1.0-exp-118da9bb39a9"])
        self.assertIn("e43e422e92539bf870eb2dd0bd4e2c20a121e082e5e4bb79f49e06c5e6b4451f", build)
        self.assertIn("0.1.0-exp-1052b244eaee", build)
        self.assertIn("298842d3409e41eabb88a9b21e39bf59fed641d81588f48f4f8a75f93d39d8ed", build)
        self.assertIn('dependsOn(verifySharedUpdateArtifacts)', build)
        self.assertIn('isTransitive = false', build)
        self.assertIn('debugRuntimeClasspath', build)
        self.assertIn('releaseRuntimeClasspath', build)
        self.assertIn('check(actualSha == expectedSha)', build)
        self.assertIn('dependencySubstitution', build)
        self.assertIn('selected.none { it.name == "networkcore" }', build)
        self.assertIn('edges.isNotEmpty()', build)
        self.assertIn('networkcore-updater', build)
        for p in (ROOT / 'app/src').rglob('*.kt'):
            if '/test/' not in str(p):
                self.assertNotIn('publishedSource = PublishedUpdateSource(', p.read_text(), str(p))

    def test_stable_has_one_automatic_trigger(self):
        build = (ROOT / '.github/workflows/build.yml').read_text()
        events = re.search(r'(?m)^on:\n((?:[ \t].*\n)+)', build).group(1)
        self.assertEqual(
            set(re.findall(r'(?m)^  (\w+):', events)),
            {'push', 'pull_request', 'workflow_dispatch'},
        )
        self.assertRegex(events, r'(?m)^  push:\n    branches: \[\s*main\s*\]$')
        self.assertRegex(
            events, r'(?m)^    types: \[opened, synchronize, reopened\]$'
        )
        self.assertNotIn('pull_request_target', build)
        self.assertIn(
            "github.actor != 'dependabot[bot]' && "
            "(github.event_name != 'pull_request' || "
            "(github.event.pull_request.head.repo.full_name == github.repository && "
            "github.event.pull_request.user.login != 'dependabot[bot]'))",
            ' '.join(build.split()),
        )
        self.assertRegex(build, r'(?m)^    permissions:\n      contents: write$')

    def test_dependency_validation_does_not_publish_or_sign(self):
        validation = (ROOT / '.github/workflows/validate-pr.yml').read_text()
        self.assertRegex(validation, r'(?m)^permissions:\n  contents: read\n  packages: read$')
        self.assertIn("persist-credentials: false", validation)
        self.assertIn("testDebugUnitTest", validation)
        self.assertRegex(validation, r'assemble(?:Debug|Release)')
        self.assertNotIn("SIGNING_", validation)
        self.assertNotIn("gh release", validation)

    def test_maintenance_candidate_does_not_publish_experimental_release(self):
        build = (ROOT / '.github/workflows/build.yml').read_text()
        self.assertIn(
            "- name: Publish signed experimental APK to source PR release\n"
            "        if: github.event_name == 'pull_request'",
            build,
        )

    def test_both_channels_keep_real_version_metadata(self):
        workflows = [p.read_text() for p in (ROOT / '.github/workflows').glob('*.yml')]
        publishers = [t for t in workflows if '--notes-file release-notes.md' in t or 'body_path: release-notes.md' in t]
        self.assertTrue(publishers)
        for t in publishers:
            self.assertIn('Version code:', t)
            self.assertIn('--prerelease', t)
            self.assertIn('--latest=false', t)
            self.assertRegex(t, r'(make_latest: true|--latest[)\s])')

if __name__ == '__main__':
    unittest.main()
