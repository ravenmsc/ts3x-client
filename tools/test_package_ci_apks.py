"""Local tests for APK staging; no SDK or network required."""
import json
from pathlib import Path
import tempfile
import unittest

from package_ci_apks import stage


class PackagingTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.output = self.root / "out"

    def metadata(self, variant, *, code=560, version="0.12.0", app_id="com.morsen.ts3xclient", unsigned=True):
        debug = variant == "debug"
        folder = self.root / variant
        folder.mkdir(exist_ok=True)
        name = "app-debug.apk" if debug else "app-release" + ("-unsigned" if unsigned else "") + ".apk"
        (folder / name).write_bytes(variant.encode())
        (folder / "output-metadata.json").write_text(json.dumps({
            "applicationId": app_id + (".beta" if debug else ""),
            "elements": [{"outputFile": name, "filters": [], "versionName": version + ("-beta" if debug else ""), "versionCode": code}]
        }))

    def test_versioned_files(self):
        self.metadata("release")
        self.metadata("debug")
        self.assertEqual(("0.12.0", 560), stage(self.root, self.output, "v0.12.0"))
        self.assertEqual(b"release", (self.output / "TS3X-Client-0.12.0-560-unsigned.apk").read_bytes())
        self.assertEqual(b"debug", (self.output / "TS3X-Client-0.12.0-560-beta.apk").read_bytes())

    def test_mismatched_tag(self):
        self.metadata("release")
        self.metadata("debug")
        with self.assertRaisesRegex(ValueError, "does not match built version"):
            stage(self.root, self.output, "v0.11.0")

    def test_mismatched_version_code(self):
        self.metadata("release")
        self.metadata("debug", code=559)
        with self.assertRaisesRegex(ValueError, "Beta version"):
            stage(self.root, self.output, "")

    def test_reject_signed_release(self):
        self.metadata("release", unsigned=False)
        self.metadata("debug")
        with self.assertRaisesRegex(ValueError, "unsigned release"):
            stage(self.root, self.output, "")

    def test_wrong_application_id(self):
        self.metadata("release")
        self.metadata("debug", app_id="other.app")
        with self.assertRaisesRegex(ValueError, "application IDs"):
            stage(self.root, self.output, "")


if __name__ == "__main__":
    unittest.main()
