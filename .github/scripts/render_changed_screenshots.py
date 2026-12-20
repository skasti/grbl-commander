"""Publish comparison metadata and outlined copies of changed screenshots."""

import argparse
import json
from pathlib import Path

from PIL import Image, ImageDraw

from review_ui_screenshots import changed_preview_path, images, pixel_difference

# Group nearby changed pixels (e.g. letters in a word) instead of outlining every glyph.
TILE_SIZE = 8


def changed_regions(difference):
    """Return tight, half-open bounding boxes of connected changed tiles."""
    extent = difference.getbbox()
    if extent is None:
        return []
    left, top, right, bottom = extent
    tiles = {}
    for y in range(top // TILE_SIZE, (bottom - 1) // TILE_SIZE + 1):
        for x in range(left // TILE_SIZE, (right - 1) // TILE_SIZE + 1):
            px, py = x * TILE_SIZE, y * TILE_SIZE
            bounds = difference.crop((px, py, min(px + TILE_SIZE, difference.width),
                                      min(py + TILE_SIZE, difference.height))).getbbox()
            if bounds:
                l, t, r, b = bounds
                tiles[x, y] = (px + l, py + t, px + r, py + b)

    regions = []
    while tiles:
        position, (left, top, right, bottom) = tiles.popitem()
        pending = [position]
        while pending:
            x, y = pending.pop()
            for dx in (-1, 0, 1):
                for dy in (-1, 0, 1):
                    neighbor = (x + dx, y + dy)
                    bounds = tiles.pop(neighbor, None)
                    if bounds:
                        l, t, r, b = bounds
                        left, top = min(left, l), min(top, t)
                        right, bottom = max(right, r), max(bottom, b)
                        pending.append(neighbor)
        regions.append((left, top, right, bottom))
    return sorted(regions)


def render_changed_previews(current, baseline):
    reference = images(baseline)
    for path, image in images(current).items():
        preview = changed_preview_path(image)
        bounds = []
        if path not in reference:
            status = "new"
        else:
            difference = pixel_difference(image, reference[path])
            if difference is None:
                status = "dimensions-changed"
                with Image.open(image) as original:
                    bounds = [(0, 0, original.width, original.height)]
            else:
                bounds = changed_regions(difference)
                status = "changed" if bounds else "unchanged"
        image.with_suffix(".changes.json").write_text(
            json.dumps({"status": status, "changedBounds": bounds}) + "\n")
        if not bounds:
            preview.unlink(missing_ok=True)
            continue
        with Image.open(image) as original:
            annotated = original.convert("RGBA")
        draw = ImageDraw.Draw(annotated)
        for left, top, right, bottom in bounds:
            draw.rectangle((left, top, right - 1, bottom - 1), outline=(255, 0, 0, 255))
        preview.parent.mkdir(exist_ok=True)
        annotated.save(preview)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("current", type=Path, help="Directory containing current screenshots")
    parser.add_argument("baseline", type=Path, help="Directory containing baseline screenshots")
    args = parser.parse_args()
    render_changed_previews(args.current, args.baseline)
