import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch
from uploader import upload, main

MB = 1024 ** 2


class UploadTest(unittest.TestCase):
    def setUp(self):
        root = tempfile.TemporaryDirectory()
        self.addCleanup(root.cleanup)
        self.folder = Path(root.name)
        self.client = Mock()

    def send(self):
        upload(self.client, "test", "sandbox/owner/run/", self.folder)

    def add(self, name, size=0):
        with (self.folder / name).open("wb") as out:
            out.truncate(size)

    def test_limits(self):
        self.send()
        self.client.upload_fileobj.assert_not_called()
        for n in range(10):
            self.add(str(n), 10 * MB if n < 2 else 0)
        self.send()
        self.assertEqual(10, self.client.upload_fileobj.call_count)
        self.client.reset_mock()
        self.add("10")
        with self.assertRaisesRegex(ValueError, "COUNT"):
            self.send()
        (self.folder / "10").unlink()
        self.add("2", 1)
        with self.assertRaisesRegex(ValueError, "TOTAL"):
            self.send()
        self.add("0", 10 * MB + 1)
        with self.assertRaisesRegex(ValueError, "SIZE"):
            self.send()
        self.client.upload_fileobj.assert_not_called()

    def test_rejects_non_files_before_upload(self):
        self.add("a")
        bad = self.folder / "z"
        for make in [bad.mkdir, lambda: bad.symlink_to("a"), lambda: os.mkfifo(bad)]:
            make()
            with self.assertRaises(ValueError):
                self.send()
            bad.rmdir() if bad.is_dir() else bad.unlink()
        self.client.upload_fileobj.assert_not_called()

    def test_uses_checked_file(self):
        self.add("a")
        item = self.folder / "文本.txt"
        item.write_text("original")
        def collect(stream, bucket, key):
            if key.endswith("/a"):
                item.unlink()
                item.write_text("new")
            else:
                self.assertEqual("sandbox/owner/run/文本.txt", key)
                self.assertEqual(b"original", stream.read())
        self.client.upload_fileobj.side_effect = collect
        self.send()

    def test_transport_error(self):
        with patch("uploader.storage", side_effect=OSError("secret")):
            with patch("builtins.print") as output:
                self.assertNotEqual(0, main())
                output.assert_called_once_with("UPLOAD_FAILED")

    def test_storage_passes_session_token_and_uploads_work_output(self):
        import uploader
        fake_boto3 = Mock()
        fake_config_cls = Mock()
        env = {
            "S3_PATH_STYLE": "true",
            "S3_ENDPOINT": "http://minio:9000",
            "S3_REGION": "us-east-1",
            "S3_ACCESS_KEY": "ak",
            "S3_SECRET_KEY": "sk",
            "S3_SESSION_TOKEN": "tok-123",
            "S3_BUCKET": "data-agent-exports",
            "S3_OUTPUT_PREFIX": "sandbox/u/r/",
        }
        with patch.dict(os.environ, env, clear=True):
            with patch.dict("sys.modules", {"boto3": fake_boto3, "botocore.config": Mock(Config=fake_config_cls)}):
                uploader.storage()
                _, kwargs = fake_boto3.client.call_args
                self.assertEqual("tok-123", kwargs["aws_session_token"])
            with patch("uploader.storage", return_value=self.client):
                with patch("uploader.upload") as mock_upload:
                    self.assertEqual(0, main())
                    mock_upload.assert_called_once_with(self.client, "data-agent-exports", "sandbox/u/r/", Path("/work/output"))
