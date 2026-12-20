"""Render diagnostic copies of captures with their recorded volatile regions highlighted."""

import argparse
from pathlib import Path

from PIL import Image, ImageDraw

from review_ui_screenshots import images, volatile_bounds, volatile_preview_path


def render_volatile_previews(directory):
    for image in images(directory).values():
        preview = volatile_preview_path(image)
        with Image.open(image) as original:
            bounds = volatile_bounds(image, original.size)
            if not bounds:
                preview.unlink(missing_ok=True)
                continue
            overlay = Image.new("RGBA", original.size)
            draw = ImageDraw.Draw(overlay)
            for left, top, right, bottom in sorted(bounds):
                # Metadata uses half-open pixel bounds; Pillow rectangles are inclusive.
                draw.rectangle((left, top, right - 1, bottom - 1),
                               fill=(255, 0, 0, 64), outline=(255, 0, 0, 255))
            preview.parent.mkdir(exist_ok=True)
            Image.alpha_composite(original.convert("RGBA"), overlay).save(preview)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, help="Directory containing screenshot scenarios")
    render_volatile_previews(parser.parse_args().directory)
