#!/usr/bin/env python3
"""Unified, opt-in download benchmarks for HTTP, HLS and yt-dlp.

The benchmark never retries failed requests and never changes crawler/browser
identity. Run it against content you own or are authorized to download.
"""
from __future__ import annotations

import argparse
import concurrent.futures
import hashlib
import json
import os
import re
import time
import urllib.request
from dataclasses import asdict, dataclass
from typing import Any
from urllib.parse import urljoin


DEFAULT_CHUNK_SIZE = 256 * 1024
DEFAULT_WORKERS = 4
DEFAULT_TIMEOUT = 30.0


@dataclass(frozen=True)
class DownloadBenchmarkResult:
    kind: str
    url: str
    bytes_downloaded: int
    elapsed_seconds: float
    first_byte_seconds: float | None
    average_bytes_per_second: float
    completed: bool
    segments: int = 1
    sha256: str | None = None
    segment_sha256: tuple[str, ...] = ()

    def to_dict(self) -> dict[str, Any]:
        result = asdict(self)
        result["segment_sha256"] = list(self.segment_sha256)
        result["average_mib_per_second"] = (
            self.average_bytes_per_second / (1024 * 1024)
        )
        return result


def _validate_options(chunk_size: int, timeout: float) -> None:
    if chunk_size < 1024:
        raise ValueError("chunk_size must be at least 1024 bytes")
    if timeout <= 0:
        raise ValueError("timeout must be greater than zero")


def _download_http(
    url: str, chunk_size: int, timeout: float
) -> tuple[int, float, float | None, str]:
    started = time.monotonic()
    first_byte = None
    received = 0
    digest = hashlib.sha256()
    request = urllib.request.Request(
        url, headers={"User-Agent": "DroidPy-Download-Benchmark/1.0"}
    )
    with urllib.request.urlopen(request, timeout=timeout) as response:
        while True:
            chunk = response.read(chunk_size)
            if not chunk:
                break
            now = time.monotonic()
            if first_byte is None:
                first_byte = now - started
            received += len(chunk)
            digest.update(chunk)
    elapsed = max(time.monotonic() - started, 1e-9)
    return received, elapsed, first_byte, digest.hexdigest()


def benchmark_http(
    url: str,
    *,
    chunk_size: int = DEFAULT_CHUNK_SIZE,
    timeout: float = DEFAULT_TIMEOUT,
) -> DownloadBenchmarkResult:
    """Measure a single streamed HTTP response without buffering it in memory."""
    _validate_options(chunk_size, timeout)
    received, elapsed, first_byte, digest = _download_http(url, chunk_size, timeout)
    return DownloadBenchmarkResult(
        kind="http",
        url=url,
        bytes_downloaded=received,
        elapsed_seconds=elapsed,
        first_byte_seconds=first_byte,
        average_bytes_per_second=received / elapsed,
        completed=True,
        sha256=digest,
    )


def _read_playlist(url: str, timeout: float, depth: int = 0) -> tuple[str, list[str]]:
    if depth > 3:
        raise ValueError("HLS master playlist nesting exceeds three levels")
    request = urllib.request.Request(
        url, headers={"User-Agent": "DroidPy-Download-Benchmark/1.0"}
    )
    with urllib.request.urlopen(request, timeout=timeout) as response:
        text = response.read(2 * 1024 * 1024 + 1).decode("utf-8-sig")
        if len(text) > 2 * 1024 * 1024:
            raise ValueError("HLS playlist exceeds 2 MiB")
        final_url = response.geturl()
    lines = [line.strip() for line in text.splitlines() if line.strip()]
    if not lines or lines[0] != "#EXTM3U":
        raise ValueError("URL did not return a valid HLS playlist")

    variants: list[tuple[int, str]] = []
    for index, line in enumerate(lines):
        if line.startswith("#EXT-X-STREAM-INF:"):
            bandwidth = re.search(r"(?:^|,)BANDWIDTH=(\d+)", line.split(":", 1)[1])
            if bandwidth and index + 1 < len(lines) and not lines[index + 1].startswith("#"):
                variants.append((int(bandwidth.group(1)), urljoin(final_url, lines[index + 1])))
    if variants:
        return _read_playlist(max(variants, key=lambda item: item[0])[1], timeout, depth + 1)

    segments: list[str] = []
    for line in lines:
        if line.startswith("#EXT-X-MAP:"):
            match = re.search(r'URI="([^"]+)"', line)
            if match:
                segments.append(urljoin(final_url, match.group(1)))
        elif not line.startswith("#"):
            segments.append(urljoin(final_url, line))
    if not segments:
        raise ValueError("HLS media playlist contains no downloadable segments")
    return final_url, segments


def benchmark_hls(
    url: str,
    *,
    chunk_size: int = DEFAULT_CHUNK_SIZE,
    workers: int = DEFAULT_WORKERS,
    timeout: float = DEFAULT_TIMEOUT,
) -> DownloadBenchmarkResult:
    """Measure HLS playlist plus media-segment transfer with bounded concurrency."""
    _validate_options(chunk_size, timeout)
    if workers < 1 or workers > 32:
        raise ValueError("workers must be between 1 and 32")
    started = time.monotonic()
    _playlist_url, segments = _read_playlist(url, timeout)

    def fetch(segment_url: str):
        segment_started = time.monotonic()
        received, segment_elapsed, segment_first_byte, digest = _download_http(
            segment_url, chunk_size, timeout
        )
        first_byte_from_start = (
            None if segment_first_byte is None
            else segment_started - started + segment_first_byte
        )
        return received, segment_elapsed, first_byte_from_start, digest

    total_bytes = 0
    first_byte = None
    segment_hashes: list[str] = [""] * len(segments)
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
        futures = {
            pool.submit(fetch, segment_url): index
            for index, segment_url in enumerate(segments)
        }
        for future in concurrent.futures.as_completed(futures):
            index = futures[future]
            received, _elapsed, segment_first_byte, digest = future.result()
            total_bytes += received
            segment_hashes[index] = digest
            if segment_first_byte is not None:
                # This is the first completed segment's observed first-byte
                # latency, not a packet-level measurement.
                first_byte = (
                    segment_first_byte if first_byte is None
                    else min(first_byte, segment_first_byte)
                )
    elapsed = max(time.monotonic() - started, 1e-9)
    return DownloadBenchmarkResult(
        kind="hls",
        url=url,
        bytes_downloaded=total_bytes,
        elapsed_seconds=elapsed,
        first_byte_seconds=first_byte,
        average_bytes_per_second=total_bytes / elapsed,
        completed=True,
        segments=len(segments),
        segment_sha256=tuple(segment_hashes),
    )


def benchmark_ytdlp(
    url: str,
    *,
    output_dir: str,
    timeout: float = DEFAULT_TIMEOUT,
    options: dict[str, Any] | None = None,
) -> DownloadBenchmarkResult:
    """Measure yt-dlp through its public progress-hook API.

    yt-dlp owns format selection, fragment scheduling and ffmpeg integration.
    This adapter observes progress only; it does not alter extractor identity,
    proxy rotation, retries, or challenge handling.
    """
    if timeout <= 0:
        raise ValueError("timeout must be greater than zero")
    try:
        from yt_dlp import YoutubeDL
    except ImportError as exc:
        raise RuntimeError("yt-dlp is not installed in this Python environment") from exc

    os.makedirs(output_dir, exist_ok=True)
    started = time.monotonic()
    first_byte = None
    downloaded = 0

    def progress_hook(data: dict[str, Any]) -> None:
        nonlocal first_byte, downloaded
        amount = data.get("downloaded_bytes")
        if isinstance(amount, (int, float)):
            downloaded = max(downloaded, int(amount))
            if downloaded > 0 and first_byte is None:
                first_byte = time.monotonic() - started

    ydl_options = {
        "quiet": True,
        "no_warnings": True,
        "noprogress": True,
        "outtmpl": os.path.join(output_dir, "%(title).180B [%(id)s].%(ext)s"),
        "socket_timeout": timeout,
        "progress_hooks": [progress_hook],
    }
    if options:
        ydl_options.update(options)
        hooks = list(ydl_options.get("progress_hooks") or [])
        hooks.append(progress_hook)
        ydl_options["progress_hooks"] = hooks

    with YoutubeDL(ydl_options) as ydl:
        error_code = ydl.download([url])
    elapsed = max(time.monotonic() - started, 1e-9)
    return DownloadBenchmarkResult(
        kind="yt-dlp",
        url=url,
        bytes_downloaded=downloaded,
        elapsed_seconds=elapsed,
        first_byte_seconds=first_byte,
        average_bytes_per_second=downloaded / elapsed,
        completed=(error_code == 0),
    )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("kind", choices=("http", "hls", "yt-dlp"))
    parser.add_argument("url")
    parser.add_argument("--chunk-size", type=int, default=DEFAULT_CHUNK_SIZE)
    parser.add_argument("--workers", type=int, default=DEFAULT_WORKERS)
    parser.add_argument("--timeout", type=float, default=DEFAULT_TIMEOUT)
    parser.add_argument("--output-dir", default=".")
    args = parser.parse_args(argv)

    if args.kind == "http":
        result = benchmark_http(
            args.url, chunk_size=args.chunk_size, timeout=args.timeout
        )
    elif args.kind == "hls":
        result = benchmark_hls(
            args.url, chunk_size=args.chunk_size,
            workers=args.workers, timeout=args.timeout,
        )
    else:
        result = benchmark_ytdlp(
            args.url, output_dir=args.output_dir, timeout=args.timeout
        )
    print(json.dumps(result.to_dict(), ensure_ascii=False, indent=2))
    return 0 if result.completed else 1


if __name__ == "__main__":
    raise SystemExit(main())
