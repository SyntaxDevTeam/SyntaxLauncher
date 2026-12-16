import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))

from publish_build_explorer import INSTALLERS, INSTALLER_SIGNATURES, prepare
from publish_preview import preview_tag


class ReleaseChannelTest(unittest.TestCase):
    def test_build_explorer_and_preview_tags(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            for names in INSTALLERS.values():
                for name in names:
                    path = root / name
                    with path.open("wb") as stream:
                        stream.write(bytes(1024))
                        for offset, signature in INSTALLER_SIGNATURES[path.suffix.lower()]:
                            stream.seek(offset, 2 if offset < 0 else 0)
                            stream.write(signature)
            props = root / "gradle.properties"
            for version, channel in [
                ("0.15.1", "release"),
                ("0.15.1-SNAPSHOT", "snapshot"),
                ("0.15.1-R0.1-SNAPSHOT", "snapshot"),
                ("0.15.1-DEV", "dev"),
                ("0.15.1-WIP", "wip"),
                ("0.15.1+build-DEV", "release"),
                ("0.15.1-WIP+build-DEV", "wip"),
                ("0.15.1-rc.1", "snapshot"),
            ]:
                props.write_text(f"launcherVersion={version}")
                for ref in ("refs/heads/main", f"refs/tags/v{version}"):
                    with self.subTest(version=version, ref=ref):
                        env = dict(GITHUB_REF=ref, GITHUB_RUN_ID="42", GITHUB_RUN_NUMBER="2",
                                   GITHUB_SHA="a" * 40)
                        assets = prepare(root, env, props)
                        self.assertEqual({data["channel"] for _, data in assets}, {channel})
                if channel != "release":
                    self.assertEqual(preview_tag(channel, version, "42", "1"), f"{channel}-42.1-v{version}")
                with self.assertRaises(ValueError):
                    preview_tag("dev" if channel != "dev" else "snapshot", version, "42", "1")
