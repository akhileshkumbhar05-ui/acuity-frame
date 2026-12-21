"""Compare attention policies on prerecorded video using a shared inspection budget."""

import argparse
import json
import shutil
import subprocess
from collections.abc import Callable, Iterable, Iterator
from dataclasses import asdict, dataclass
from pathlib import Path
from statistics import mean
from typing import Literal

GRID_SIZE = 4
SAMPLES_PER_SIDE = 8
REVISION_THRESHOLD = 18
DEFAULT_FPS = 8
DEFAULT_BUDGET = 16

Bounds = tuple[int, int, int, int]


@dataclass(frozen=True)
class Region:
    index: int
    revision: int
    bounds: Bounds
    relevance: float
    confidence: float


@dataclass(frozen=True)
class Inspection:
    region: Region
    selected_frame: int
    detail: float


@dataclass(frozen=True)
class Result:
    region: int
    revision: int
    selected_frame: int
    resolved_frame: int | None
    status: Literal["accepted", "stale", "unresolved"]
    detail: float | None = None


Policy = Callable[[list[Region]], Region | None]


def color_difference(first: int, second: int, luma_shift: int = 0) -> int:
    y = abs((first & 255) - (second & 255) - luma_shift)
    u = abs((first >> 8 & 255) - (second >> 8 & 255))
    v = abs((first >> 16 & 255) - (second >> 16 & 255))
    return y + max(u, v) // 2


class ScenePixels:
    """Expose planar YUV 4:2:0, or a luminance-only replay frame."""

    def __init__(self, data: bytes, width: int, height: int) -> None:
        self.width = width
        self.chroma_width = (width + 1) // 2
        luma_size = width * height
        chroma_size = self.chroma_width * ((height + 1) // 2)
        if len(data) not in (luma_size, luma_size + 2 * chroma_size):
            raise ValueError("Decoded frame size does not match video dimensions.")
        pixels = memoryview(data)
        self.y = pixels[:luma_size]
        self.u = pixels[luma_size:luma_size + chroma_size]
        self.v = pixels[luma_size + chroma_size:]

    def sample(self, x: int, y: int) -> int:
        luma = self.y[y * self.width + x]
        if not self.u:
            return luma
        index = y // 2 * self.chroma_width + x // 2
        return luma | (self.u[index] << 8) | (self.v[index] << 16)

    def detail(self, bounds: Bounds) -> float:
        luma = plane_contrast(self.y, self.width, bounds)
        if not self.u:
            return luma
        left, top, right, bottom = bounds
        subsampled = (left // 2, top // 2, (right + 1) // 2, (bottom + 1) // 2)
        chroma = max(plane_contrast(plane, self.chroma_width, subsampled) for plane in (self.u, self.v))
        return min(1.0, luma + chroma / 2)


class SceneTracker:
    """Mirror the Android grid, coarse color sampling, and revision rules."""

    def __init__(self, width: int, height: int) -> None:
        columns, rows = min(GRID_SIZE, width), min(GRID_SIZE, height)
        self.grid = [
            (column * width // columns, row * height // rows,
             (column + 1) * width // columns, (row + 1) * height // rows)
            for row in range(rows) for column in range(columns)
        ]
        self.anchors: dict[int, tuple[tuple[int, ...], int, int]] = {}
        self.next_revision = 0

    def regions(self, frame: ScenePixels) -> list[Region]:
        signatures = [self._samples(frame, bounds) for bounds in self.grid]
        levels = sorted(sum(color & 255 for color in samples) // len(samples) for samples in signatures)
        frame_luma = levels[len(levels) // 2]
        regions = []
        for index, (bounds, samples) in enumerate(zip(self.grid, signatures)):
            anchor, anchor_luma, revision = self.anchors.get(index, (samples, frame_luma, -1))
            luma_shift = frame_luma - anchor_luma
            change = mean(color_difference(current, old, luma_shift) for current, old in zip(samples, anchor))
            if revision == -1 or change >= REVISION_THRESHOLD:
                revision = self.next_revision
                self.next_revision += 1
                self.anchors[index] = (samples, frame_luma, revision)

            contrast = min(1.0, self._contrast(samples) / 48)
            relevance = 0.1 + 0.45 * contrast + 0.45 * min(1.0, change / 32)
            regions.append(Region(index, revision, bounds, relevance, 0.3 * contrast))
        return regions

    @staticmethod
    def _samples(frame: ScenePixels, bounds: Bounds) -> tuple[int, ...]:
        left, top, right, bottom = bounds
        xs = [left + (2 * i + 1) * (right - left) // (2 * SAMPLES_PER_SIDE)
              for i in range(SAMPLES_PER_SIDE)]
        ys = [top + (2 * i + 1) * (bottom - top) // (2 * SAMPLES_PER_SIDE)
              for i in range(SAMPLES_PER_SIDE)]
        return tuple(frame.sample(x, y) for y in ys for x in xs)

    @staticmethod
    def _contrast(samples: tuple[int, ...]) -> float:
        side = SAMPLES_PER_SIDE
        horizontal = sum(color_difference(samples[i], samples[i - 1]) for i in range(len(samples)) if i % side)
        vertical = sum(color_difference(samples[i], samples[i - side]) for i in range(side, len(samples)))
        return (horizontal + vertical) / (2 * side * (side - 1))


def contrast_and_change(candidates: list[Region]) -> Region:
    return max(candidates, key=lambda region: region.relevance * (1 - region.confidence))


class ScanOrder:
    def __init__(self) -> None:
        self.last_index = -1

    def __call__(self, candidates: list[Region]) -> Region:
        region = min(candidates, key=lambda region: (region.index <= self.last_index, region.index))
        self.last_index = region.index
        return region


def plane_contrast(frame: memoryview, width: int, bounds: Bounds) -> float:
    """Return normalized adjacent-pixel contrast at the plane’s native resolution."""
    left, top, right, bottom = bounds
    contrast = 0
    edge_count = 0
    for y in range(top, bottom):
        start = y * width + left
        end = y * width + right
        contrast += sum(abs(frame[i] - frame[i + 1]) for i in range(start, end - 1))
        edge_count += end - start - 1
        if y < bottom - 1:
            contrast += sum(abs(frame[i] - frame[i + width]) for i in range(start, end))
            edge_count += end - start
    return contrast / (255 * edge_count) if edge_count else 0.0


class Replay:
    """Allow one inspection at a time, with feedback after the next observation."""

    def __init__(self, policy: Policy, budget: int) -> None:
        self.policy = policy
        self.budget = budget
        self.spent = 0
        self.inspected: dict[int, int] = {}
        self.pending: Inspection | None = None
        self.results: list[Result] = []

    def step(self, index: int, regions: list[Region], measure: Callable[[Bounds], float]) -> None:
        if self.pending is not None:
            previous = self.pending
            region = previous.region
            accepted = regions[region.index].revision == region.revision
            self.pending = None
            self.results.append(Result(
                region.index, region.revision, previous.selected_frame, index,
                "accepted" if accepted else "stale",
                previous.detail if accepted else None,
            ))
            if accepted:
                self.inspected[region.index] = region.revision
                # Android still has an active request when this frame is observed.
                return

        if self.spent >= self.budget:
            return
        candidates = [region for region in regions if self.inspected.get(region.index) != region.revision]
        selected = self.policy(candidates) if candidates else None
        if selected is not None:
            self.pending = Inspection(selected, index, measure(selected.bounds))
            self.spent += 1

    def report(self, fps: int, trace: bool) -> dict:
        results = self.results.copy()
        if self.pending is not None:
            region = self.pending.region
            results.append(Result(region.index, region.revision, self.pending.selected_frame, None, "unresolved"))

        accepted = [(result.detail, result.resolved_frame * 1000 / fps)
                    for result in results if result.detail is not None and result.resolved_frame is not None]
        detail = sum(score for score, _ in accepted)
        first_detail_ms = next((time for score, time in accepted if score > 0), None)
        report = {
            "attempted": self.spent,
            "accepted": len(accepted),
            "stale": sum(result.status == "stale" for result in results),
            "unresolved": sum(result.status == "unresolved" for result in results),
            "total_detail": round(detail, 6),
            "detail_per_attempt": round(detail / self.spent, 6) if self.spent else None,
            "first_detail_ms": first_detail_ms,
            "detail_weighted_arrival_ms": (
                round(sum(score * time for score, time in accepted) / detail, 3) if detail else None
            ),
        }
        if trace:
            report["inspections"] = [asdict(result) for result in results]
        return report


def benchmark(frames: Iterable[bytes], width: int, height: int, fps: int, budget: int, trace: bool = False) -> dict:
    if min(width, height, fps, budget) < 1:
        raise ValueError("Frame dimensions, replay rate, and budget must be positive.")
    tracker = SceneTracker(width, height)
    policies = {
        "contrast_and_change": Replay(contrast_and_change, budget),
        "scan_order": Replay(ScanOrder(), budget),
    }
    frame_count = 0
    for frame_count, decoded in enumerate(frames, start=1):
        frame = ScenePixels(decoded, width, height)
        regions = tracker.regions(frame)
        scores: dict[Bounds, float] = {}

        def measure(bounds: Bounds) -> float:
            if bounds not in scores:
                scores[bounds] = frame.detail(bounds)
            return scores[bounds]

        for replay in policies.values():
            replay.step(frame_count - 1, regions, measure)

    if not frame_count:
        raise ValueError("The video did not yield any replay frames.")
    return {
        "frame_width": width,
        "frame_height": height,
        "analysis_fps": fps,
        "frames": frame_count,
        "look_budget": budget,
        "policies": {name: replay.report(fps, trace) for name, replay in policies.items()},
    }


def video_dimensions(path: Path) -> tuple[int, int]:
    result = subprocess.run(
        ["ffprobe", "-v", "error", "-select_streams", "V:0", "-show_entries", "stream=width,height",
         "-of", "json", str(path)],
        check=True,
        capture_output=True,
        text=True,
    )
    streams = json.loads(result.stdout).get("streams", [])
    if not streams or not streams[0].get("width") or not streams[0].get("height"):
        raise ValueError(f"No video stream with valid dimensions in {path}")
    return streams[0]["width"], streams[0]["height"]


def video_frames(path: Path, width: int, height: int, fps: int) -> Iterator[bytes]:
    command = [
        "ffmpeg", "-v", "error", "-nostdin", "-noautorotate", "-i", str(path),
        "-map", "0:V:0", "-vf", f"fps={fps}", "-pix_fmt", "yuv420p", "-threads:v", "1",
        "-f", "rawvideo", "pipe:1",
    ]
    with subprocess.Popen(command, stdout=subprocess.PIPE) as process:
        assert process.stdout is not None
        frame_size = width * height + 2 * ((width + 1) // 2) * ((height + 1) // 2)
        try:
            while frame := process.stdout.read(frame_size):
                if len(frame) != frame_size:
                    raise ValueError(f"Incomplete decoded frame in {path}")
                yield frame
            if process.wait():
                raise ValueError(f"FFmpeg could not decode {path}")
        finally:
            if process.poll() is None:
                process.kill()


def positive_int(value: str) -> int:
    number = int(value)
    if number < 1:
        raise argparse.ArgumentTypeError("expected a positive integer")
    return number


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("videos", nargs="+", type=Path, help="local video files")
    parser.add_argument("--budget", type=positive_int, default=DEFAULT_BUDGET, help="maximum looks per policy per clip")
    parser.add_argument("--fps", type=positive_int, default=DEFAULT_FPS, help="analysis frames per second")
    parser.add_argument("--trace", action="store_true", help="include individual inspection outcomes")
    args = parser.parse_args()

    for executable in ("ffmpeg", "ffprobe"):
        if not shutil.which(executable):
            parser.exit(1, f"Install {executable} and add it to PATH.\n")

    reports = []
    for source in args.videos:
        path = source.resolve()
        if not path.is_file():
            parser.exit(1, f"Not a local video file: {source}\n")
        try:
            width, height = video_dimensions(path)
            frames = video_frames(path, width, height, args.fps)
            try:
                report = benchmark(frames, width, height, args.fps, args.budget, args.trace)
            finally:
                frames.close()
        except (OSError, ValueError, subprocess.CalledProcessError) as error:
            detail = getattr(error, "stderr", None) or str(error)
            parser.exit(1, f"Could not benchmark {source}: {detail.strip()}\n")
        reports.append({"video": str(source), **report})

    print(json.dumps({"clips": reports}, indent=2))


if __name__ == "__main__":
    main()
