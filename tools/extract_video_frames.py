#!/usr/bin/env python3
"""Extract SensorLab MP4 frames and a CSV of their exact video presentation timestamps."""

import argparse
import csv
from decimal import Decimal, InvalidOperation
from pathlib import Path
import re
import subprocess
import tempfile


def interval_seconds(value):
    try:
        seconds = Decimal(value)
        if not seconds.is_finite() or not Decimal("0.000001") <= seconds <= Decimal("86400"):
            raise ValueError
    except (InvalidOperation, ValueError):
        raise argparse.ArgumentTypeError("interval must be between 0.000001 and 86400 seconds")
    return format(seconds, "f")


def positive_integer(value):
    result = int(value)
    if result < 1:
        raise argparse.ArgumentTypeError("expected a positive integer")
    return result


def extract(video, output, selection):
    video = video.resolve(strict=True)
    if output.exists():
        raise ValueError(f"output directory already exists: {output}")
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".extract-", dir=output.parent) as temporary:
        directory = Path(temporary)
        frames = directory / "frames"
        frames.mkdir()
        log = directory / "ffmpeg.log"
        filters = f"select='{selection}',showinfo"
        command = [
            "ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "info",
            "-copyts", "-noautorotate", "-i", str(video), "-map", "0:v:0",
            "-vf", filters, "-fps_mode", "passthrough", "-threads:v", "1",
            "-start_number", "0", str(frames / "frame_%08d.png"),
        ]
        with log.open("w", encoding="utf-8") as diagnostic:
            result = subprocess.run(command, stdout=subprocess.DEVNULL, stderr=diagnostic)
        if result.returncode:
            tail = log.read_text(encoding="utf-8", errors="replace").splitlines()[-8:]
            raise ValueError("FFmpeg failed:\n" + "\n".join(tail))

        rate = None
        count = 0
        with log.open(encoding="utf-8", errors="replace") as diagnostic, (
            frames / "frames.csv"
        ).open("w", encoding="utf-8", newline="") as index:
            writer = csv.writer(index)
            writer.writerow(("file", "video_pts", "time_base_num", "time_base_den"))
            for line in diagnostic:
                if "Parsed_showinfo" not in line:
                    continue
                time_base = re.search(r"config in time_base:\s*(\d+)/(\d+)", line)
                if time_base:
                    new_rate = tuple(map(int, time_base.groups()))
                    if rate is not None and rate != new_rate:
                        raise ValueError("video time base changed during extraction")
                    if not all(new_rate):
                        raise ValueError("invalid video time base")
                    rate = new_rate
                row = re.search(r"\bn:\s*(\d+)\s+pts:\s*(\S+)\s+pts_time:", line)
                if row:
                    number, pts = row.groups()
                    if int(number) != count or rate is None or not re.fullmatch(r"-?\d+", pts):
                        raise ValueError("selected frame has missing or inconsistent video timestamps")
                    name = f"frame_{count:08d}.png"
                    if not (frames / name).is_file():
                        raise ValueError("selected frame is missing on disk")
                    writer.writerow((name, pts, *rate))
                    count += 1
        if not count or sum(1 for _ in frames.glob("frame_*.png")) != count:
            raise ValueError("extracted frame count does not match the timestamp index")
        frames.rename(output)
        return count


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("video", type=Path)
    parser.add_argument("output", type=Path, help="new directory for PNG frames and frames.csv")
    sample = parser.add_mutually_exclusive_group()
    sample.add_argument("--interval", type=interval_seconds, help="minimum separation in video seconds")
    sample.add_argument("--every-nth", type=positive_integer, help="keep every Nth decoded frame (default: all)")
    args = parser.parse_args()
    selection = (
        f"isnan(prev_selected_t)+gte(t-prev_selected_t,{args.interval})"
        if args.interval is not None else f"not(mod(n,{args.every_nth or 1}))"
    )
    try:
        frame_count = extract(args.video, args.output, selection)
    except (OSError, ValueError) as error:
        parser.exit(1, f"{error}\n")
    print(f"Extracted {frame_count} frames to {args.output}")


if __name__ == "__main__":
    main()
