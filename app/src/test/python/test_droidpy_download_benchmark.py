import hashlib
import importlib.util
import os
import sys
import tempfile
import threading
import types
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from unittest import mock

MODULE_PATH = os.path.join(
    os.path.dirname(__file__), "..", "..", "main", "assets", "python",
    "droidpy_download_benchmark.py",
)
SPEC = importlib.util.spec_from_file_location("droidpy_download_benchmark", MODULE_PATH)
benchmark = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = benchmark
SPEC.loader.exec_module(benchmark)


class DownloadFixtureHandler(BaseHTTPRequestHandler):
    payloads = {
        "/file": b"DroidPy HTTP benchmark payload" * 4096,
        "/segment/1.ts": b"segment-one" * 1024,
        "/segment/2.ts": b"segment-two" * 2048,
    }

    def do_GET(self):
        if self.path == "/playlist.m3u8":
            body = (
                "#EXTM3U\n#EXT-X-VERSION:3\n#EXTINF:1.0,\n"
                "segment/1.ts\n#EXTINF:1.0,\nsegment/2.ts\n#EXT-X-ENDLIST\n"
            ).encode()
            content_type = "application/vnd.apple.mpegurl"
        else:
            body = self.payloads.get(self.path)
            content_type = "application/octet-stream"
        if body is None:
            self.send_error(404)
            return
        self.send_response(200)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Content-Type", content_type)
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *_args):
        pass


class DownloadBenchmarkTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), DownloadFixtureHandler)
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()
        cls.base_url = "http://127.0.0.1:%d" % cls.server.server_port

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        cls.thread.join(timeout=2)

    def test_http_stream_reports_exact_bytes_and_sha256(self):
        payload = DownloadFixtureHandler.payloads["/file"]
        result = benchmark.benchmark_http(
            self.base_url + "/file", chunk_size=4096
        )
        self.assertTrue(result.completed)
        self.assertEqual(result.bytes_downloaded, len(payload))
        self.assertEqual(result.sha256, hashlib.sha256(payload).hexdigest())
        self.assertGreater(result.average_bytes_per_second, 0)
        self.assertIsNotNone(result.first_byte_seconds)
        self.assertEqual(result.to_dict()["kind"], "http")

    def test_hls_benchmark_downloads_every_segment_and_preserves_ordered_hashes(self):
        first = DownloadFixtureHandler.payloads["/segment/1.ts"]
        second = DownloadFixtureHandler.payloads["/segment/2.ts"]
        result = benchmark.benchmark_hls(
            self.base_url + "/playlist.m3u8", workers=2, chunk_size=2048
        )
        self.assertTrue(result.completed)
        self.assertEqual(result.segments, 2)
        self.assertEqual(result.bytes_downloaded, len(first) + len(second))
        self.assertEqual(
            result.segment_sha256,
            (
                hashlib.sha256(first).hexdigest(),
                hashlib.sha256(second).hexdigest(),
            ),
        )
        self.assertGreater(result.average_bytes_per_second, 0)

    def test_hls_rejects_invalid_worker_count(self):
        with self.assertRaises(ValueError):
            benchmark.benchmark_hls(self.base_url + "/playlist.m3u8", workers=0)

    def test_http_rejects_too_small_chunk_size(self):
        with self.assertRaises(ValueError):
            benchmark.benchmark_http(self.base_url + "/file", chunk_size=10)

    def test_ytdlp_adapter_uses_progress_hook_and_reports_downloaded_bytes(self):
        class FakeYoutubeDL:
            def __init__(self, options):
                self.options = options

            def __enter__(self):
                return self

            def __exit__(self, *_args):
                return False

            def download(self, urls):
                self.asserted_url = urls[0]
                for hook in self.options["progress_hooks"]:
                    hook({"status": "downloading", "downloaded_bytes": 12345})
                return 0

        fake_module = types.ModuleType("yt_dlp")
        fake_module.YoutubeDL = FakeYoutubeDL
        with tempfile.TemporaryDirectory() as output_dir, mock.patch.dict(
            sys.modules, {"yt_dlp": fake_module}
        ):
            result = benchmark.benchmark_ytdlp(
                "https://media.example.test/video", output_dir=output_dir
            )
        self.assertTrue(result.completed)
        self.assertEqual(result.bytes_downloaded, 12345)
        self.assertIsNotNone(result.first_byte_seconds)
        self.assertGreater(result.average_bytes_per_second, 0)


if __name__ == "__main__":
    unittest.main()
