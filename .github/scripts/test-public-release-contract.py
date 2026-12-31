#!/usr/bin/env python3
"""Guard the public release contract without Android builds or credentials."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[2]

class PublicReleaseContract(unittest.TestCase):
    def test_token_free_source(self):
        for p in (ROOT / '.github/workflows').glob('*.yml'):
            source = p.read_text()
            self.assertNotIn('secrets.ANDROID_DISTRIBUTION_TOKEN', source, str(p))
            self.assertNotIn('publish-distribution.sh', source, str(p))
        self.assertFalse((ROOT / '.github/scripts/publish-distribution.sh').exists())

    def test_runtime_uses_public_release_adapter(self):
        build = (ROOT / 'app/build.gradle.kts').read_text()
        versions = re.findall(r'\bimplementation\s*\(\s*"dev\.n2k02:updater:([^"]+)"\s*\)', build)
        self.assertEqual(versions, ["0.1.0-exp-15094e780544"])
        self.assertIn("f3377ae899420df89815a68bd5febd8afcdb9c44ee3825d44e728d3f9254cbb1", build)
        self.assertIn("0.1.0-exp-306c8ac99a78", build)
        self.assertIn("5602c689cbf88cfffab153274d7d4db8236122c77d8dc05c938eb7be9691d381", build)
        self.assertIn('dependsOn(verifySharedUpdateArtifacts)', build)
        self.assertIn('isTransitive = false', build)
        self.assertIn('debugRuntimeClasspath', build)
        self.assertIn('releaseRuntimeClasspath', build)
        self.assertIn('check(actualSha == expectedSha)', build)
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
