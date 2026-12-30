"""Create metadata for the packaged Windows executable."""

import argparse
import json
from pathlib import Path

from pc.app.build_info import https_base, version_tuple


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("version")
    parser.add_argument("api_base")
    parser.add_argument("update_base")
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    version_tuple(args.version)
    data = {"version": args.version, "api_base": https_base(args.api_base),
            "update_base": https_base(args.update_base)}
    args.output.write_text(json.dumps(data) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
