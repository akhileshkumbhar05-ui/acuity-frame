"""Train a small attention policy and compare it on separate replay clips."""

import argparse
import hashlib
import json
import random
import shutil
import subprocess
from collections import defaultdict
from dataclasses import dataclass
from itertools import islice
from pathlib import Path

from tools.replay_benchmark import (
    DEFAULT_BUDGET,
    DEFAULT_FPS,
    Policy,
    Region,
    Replay,
    ScanOrder,
    SceneTracker,
    contrast_and_change,
    positive_int,
    reference_detail,
    video_dimensions,
    video_frames,
)

ACTIONS = ("priority", "texture", "wait")
LOOK_COST = 0.01
WAIT_COST = 0.002
DISCOUNT = 0.95
EXPLORATION = 0.25
SCHEMA_VERSION = 1


@dataclass(frozen=True)
class Frame:
    regions: list[Region]
    detail: dict[tuple[int, int, int, int], float]


def proposals(candidates: list[Region]) -> tuple[str, dict[str, Region | None]]:
    priority = contrast_and_change(candidates)
    texture = max(candidates, key=lambda region: region.confidence)
    # The Android importer uses the same three thresholds and tie ordering.
    state = f"{int(priority.relevance >= 0.35)}{int(priority.confidence >= 0.15)}{int(texture.confidence >= 0.15)}"
    return state, {"priority": priority, "texture": texture, "wait": None}


def policy_from(table: dict[str, str]) -> Policy:
    def select(candidates: list[Region]) -> Region | None:
        state, options = proposals(candidates)
        return options[table.get(state, "priority")]

    return select


def load_clip(path: Path, limit: int) -> list[Frame]:
    width, height = video_dimensions(path)
    tracker = SceneTracker(width, height)
    source = video_frames(path, width, height, DEFAULT_FPS)
    frames = []
    try:
        for pixels in islice(source, limit):
            if len(pixels) != width * height:
                raise ValueError(f"Incomplete decoded frame in {path}")
            regions = tracker.regions(pixels)
            detail = {region.bounds: reference_detail(pixels, width, region.bounds) for region in regions}
            frames.append(Frame(regions, detail))
    finally:
        source.close()
    if len(frames) < 2:
        raise ValueError(f"Expected at least two replay frames in {path}")
    return frames


def replay_clip(frames: list[Frame], policy: Policy, budget: int) -> Replay:
    replay = Replay(policy, budget)
    for index, frame in enumerate(frames):
        replay.step(index, frame.regions, frame.detail.__getitem__)
    return replay


def train(clips: list[list[Frame]], episodes: int, budget: int, seed: int) -> dict[str, str]:
    rng = random.Random(seed)
    episodes_by_clip = list(range(len(clips)))
    values: dict[tuple[str, str], float] = defaultdict(float)
    visits: dict[tuple[str, str], int] = defaultdict(int)

    for episode in range(episodes):
        if episode % len(clips) == 0:
            rng.shuffle(episodes_by_clip)
        frames = clips[episodes_by_clip[episode % len(clips)]]
        choices: list[tuple[int, str, str]] = []
        frame_index = 0

        def select(candidates: list[Region]) -> Region | None:
            state, options = proposals(candidates)
            if rng.random() < EXPLORATION:
                action = rng.choice(ACTIONS)
            else:
                action = max(ACTIONS, key=lambda item: values[state, item])
            choices.append((frame_index, state, action))
            return options[action]

        replay = Replay(select, budget)
        for frame_index, frame in enumerate(frames):
            replay.step(frame_index, frame.regions, frame.detail.__getitem__)
        accepted = {result.selected_frame: result.detail for result in replay.results if result.detail is not None}
        future_return = 0.0
        next_frame = len(frames)
        for index, state, action in reversed(choices):
            reward = -WAIT_COST if action == "wait" else accepted.get(index, 0.0) - LOOK_COST
            future_return = reward + DISCOUNT ** (next_frame - index) * future_return
            key = (state, action)
            visits[key] += 1
            values[key] += (future_return - values[key]) / visits[key]
            next_frame = index

    table = {}
    for state in sorted({state for state, _ in visits}):
        tried = [action for action in ACTIONS if (state, action) in visits]
        table[state] = max(tried, key=lambda action: values[state, action])
    return table


def distinct_inputs(train_paths: list[Path], eval_paths: list[Path]) -> None:
    digests = set()
    for path in [*train_paths, *eval_paths]:
        if not path.is_file():
            raise ValueError(f"Not a local video file: {path}")
        with path.open("rb") as stream:
            hasher = hashlib.sha256()
            for chunk in iter(lambda: stream.read(1024 * 1024), b""):
                hasher.update(chunk)
            digest = hasher.digest()
        if digest in digests:
            raise ValueError(f"Duplicate clip: {path}. Use independent training and evaluation clips.")
        digests.add(digest)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--train", type=Path, nargs="+", required=True)
    parser.add_argument("--eval", type=Path, nargs="+", required=True)
    parser.add_argument("--model", type=Path, required=True, help="new JSON policy file for Android")
    parser.add_argument("--budget", type=positive_int, default=DEFAULT_BUDGET)
    parser.add_argument("--episodes", type=positive_int, default=1000)
    parser.add_argument("--max-frames", type=positive_int, default=96, help="maximum analyzed frames per clip at 8 FPS")
    parser.add_argument("--seed", type=int, default=7)
    args = parser.parse_args()

    for executable in ("ffmpeg", "ffprobe"):
        if not shutil.which(executable):
            parser.exit(1, f"Install {executable} and add it to PATH.\n")

    try:
        distinct_inputs(args.train, args.eval)
        training = [load_clip(path.resolve(), args.max_frames) for path in args.train]
        table = train(training, args.episodes, args.budget, args.seed)
        reports = []
        for path in args.eval:
            frames = load_clip(path.resolve(), args.max_frames)
            policies = {
                "contrast_and_change": contrast_and_change,
                "scan_order": ScanOrder(),
                "learned": policy_from(table),
            }
            reports.append({
                "clip": str(path),
                "frames": len(frames),
                "policies": {
                    name: replay_clip(frames, policy, args.budget).report(DEFAULT_FPS, False)
                    for name, policy in policies.items()
                },
            })
        with args.model.open("x", encoding="utf-8") as stream:
            json.dump({"version": SCHEMA_VERSION, "actions": table}, stream, indent=2)
            stream.write("\n")
        print(json.dumps({
            "model": str(args.model),
            "analysis_fps": DEFAULT_FPS,
            "look_budget": args.budget,
            "training_clips": len(training),
            "episodes": args.episodes,
            "evaluation": reports,
        }, indent=2))
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        detail = getattr(error, "stderr", None) or str(error)
        parser.exit(1, f"Training failed: {detail.strip()}\n")


if __name__ == "__main__":
    main()
