import gzip
import os
from pathlib import Path
import tarfile
import tempfile
import unittest

from ci_package import package_sources, sha256


class SourceArchiveTest(unittest.TestCase):
    def test_repeatable_across_paths_times_and_permissions(self):
        with tempfile.TemporaryDirectory() as temporary:
            folder = Path(temporary)
            outputs = []
            epoch = 1750000000
            for i, mask in enumerate([0o022, 0o077]):
                tree = folder / str(i) / "ChessPilot"
                tree.mkdir(parents=True)
                for name, mode in [("gradlew", 0o777), ("network.nnue", 0o666)]:
                    path = tree / name
                    path.write_bytes(name.encode())
                    path.chmod(mode & ~mask)
                    os.utime(path, (epoch + i, epoch + i))
                output = folder / f"archive-{i}.tar.gz"
                package_sources(tree, output, epoch)
                outputs.append(output)
            self.assertEqual(sha256(outputs[0]), sha256(outputs[1]))
            with gzip.open(outputs[0]) as stream:
                stream.read(1)
                self.assertEqual(epoch, stream.mtime)
            with tarfile.open(outputs[1]) as archive:
                self.assertEqual(["ChessPilot", "ChessPilot/gradlew", "ChessPilot/network.nnue"],
                                 archive.getnames())
                self.assertEqual(0o755, archive.getmember("ChessPilot/gradlew").mode)
                self.assertEqual(0o644, archive.getmember("ChessPilot/network.nnue").mode)
                self.assertEqual(b"network.nnue", archive.extractfile("ChessPilot/network.nnue").read())
                for entry in archive:
                    self.assertEqual((epoch, 0, 0), (entry.mtime, entry.uid, entry.gid))


if __name__ == "__main__":
    unittest.main()
