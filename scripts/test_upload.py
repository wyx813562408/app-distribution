"""模拟网络中断和过期密钥，不访问任何分发实例。"""
import contextlib
import io
import unittest
from unittest.mock import patch

import upload


class UploadTest(unittest.TestCase):
    def setUp(self):
        self.stdout = io.StringIO()
        self.stderr = io.StringIO()
        self.args = upload.parser.parse_args(["--publish", "test.apk"])

    def call(self):
        with contextlib.redirect_stdout(self.stdout), contextlib.redirect_stderr(self.stderr):
            return upload.main(self.args)

    def test_timeout_queries_without_republishing(self):
        receipt = dict(duplicated=False, published=True, current=False, link="hidden-link")
        with patch.object(upload, "upload", side_effect=TimeoutError) as send, \
                patch.object(upload, "status", return_value=receipt) as lookup:
            self.assertEqual(self.call(), 0)
            send.assert_called_once()
            lookup.assert_called_once_with(self.args.request_id)
        self.assertNotIn("hidden-link", self.stdout.getvalue())
        self.assertIn("已切版", self.stderr.getvalue())

    def test_uncertain_result(self):
        with patch.object(upload, "upload", side_effect=TimeoutError) as send, \
                patch.object(upload, "status", side_effect=upload.Failure("unknown")):
            self.assertEqual(self.call(), 3)
            send.assert_called_once()

    def test_revoked_key_is_not_retried(self):
        with patch.object(upload, "upload", side_effect=upload.Failure("expired")), \
                patch.object(upload, "status") as lookup:
            self.assertRaises(upload.Failure, self.call)
            lookup.assert_not_called()

    def test_duplicate_does_not_report_publish_success(self):
        with patch.object(upload, "upload", return_value=dict(duplicated=True, published=False)):
            self.assertEqual(self.call(), 4)


if __name__ == "__main__":
    unittest.main()
