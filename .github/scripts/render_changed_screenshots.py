"""Publish comparison metadata and outlined copies of changed screenshots."""

import argparse
import json
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

from review_ui_screenshots import changed_preview_path, images, pixel_difference

# Group nearby changed pixels (e.g. letters in a word) instead of outlining every glyph.
TILE_SIZE = 8
PREVIEW_HEADER_HEIGHT = 36
PREVIEW_PADDING = 4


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


def comparison_preview(baseline, current, bounds, dimensions_changed):
    """Stack full-resolution before/after images with corresponding outlines."""
    with Image.open(baseline) as original:
        before = original.convert("RGBA")
    with Image.open(current) as original:
        after = original.convert("RGBA")

    result = Image.new("RGBA", (max(before.width, after.width),
                                before.height + after.height + 2 * PREVIEW_HEADER_HEIGHT),
                       (24, 32, 44, 255))
    draw = ImageDraw.Draw(result)
    font = ImageFont.load_default(size=20)
    y = 0
    for label, image in [("Before (main)", before), ("After (PR)", after)]:
        draw.text((12, y + PREVIEW_HEADER_HEIGHT // 2), label, font=font,
                  fill="white", anchor="lm")
        y += PREVIEW_HEADER_HEIGHT
        result.paste(image, (0, y))
        # Images with different dimensions have no corresponding pixel grid.
        regions = [(0, 0, image.width, image.height)] if dimensions_changed else bounds
        for left, top, right, bottom in regions:
            # Pad the diagnostic outline without changing the measured bounds.
            draw.rectangle((
                max(0, left - PREVIEW_PADDING),
                y + max(0, top - PREVIEW_PADDING),
                min(image.width, right + PREVIEW_PADDING) - 1,
                y + min(image.height, bottom + PREVIEW_PADDING) - 1,
            ), outline=(255, 0, 0, 255))
        y += image.height
    return result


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
        preview.parent.mkdir(exist_ok=True)
        comparison_preview(reference[path], image, bounds, status == "dimensions-changed").save(preview)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("current", type=Path, help="Directory containing current screenshots")
    parser.add_argument("baseline", type=Path, help="Directory containing baseline screenshots")
    args = parser.parse_args()
    render_changed_previews(args.current, args.baseline)
