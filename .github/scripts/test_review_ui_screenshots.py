"""Selection and comment lifecycle tests; GitHub writes use an in-memory API."""
import copy
import json
from pathlib import Path
import tempfile
import unittest

# Generic release-test discovery has no image dependency. The dedicated screenshot
# CI job installs Pillow and always runs this complete module.
try:
    from PIL import Image, PngImagePlugin
except ImportError as error:
    raise unittest.SkipTest("Pillow is installed by the dedicated screenshot-tool CI job") from error
from review_ui_screenshots import GitHub, MARKER, changed_preview_path, render, select, upsert, volatile_preview_path
from render_volatile_screenshots import render_volatile_previews
from render_changed_screenshots import PREVIEW_HEADER_HEIGHT, render_changed_previews


class SelectionTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.current = Path(self.temp.name) / 'pr'
        self.baseline = Path(self.temp.name) / 'main'

    def image(self, directory, scenario='scenario', size='1024x720.png', color='red', dimensions=(3, 2), metadata=False):
        path = directory / scenario / size
        path.parent.mkdir(parents=True, exist_ok=True)
        info = PngImagePlugin.PngInfo()
        if metadata:
            info.add_text('ignored', 'different encoding')
        Image.new('RGBA', dimensions, color).save(path, pnginfo=info)
        return path

    def test_decoded_content_ignores_png_metadata_and_encoding(self):
        self.image(self.current, metadata=True)
        self.image(self.baseline)
        self.assertEqual(select(self.current, self.baseline, set()), ({}, []))

    def test_new_changed_dimensions_pixels_and_removed(self):
        self.image(self.current, 'new')
        self.image(self.current, 'pixels', color='blue')
        self.image(self.baseline, 'pixels')
        self.image(self.current, 'dimensions', dimensions=(4, 2))
        self.image(self.baseline, 'dimensions')
        self.image(self.baseline, 'removed')
        selected, removed = select(self.current, self.baseline, set())
        self.assertEqual(selected['new']['reasons'], {'new'})
        self.assertEqual(selected['pixels']['reasons'], {'changed'})
        self.assertEqual(selected['dimensions']['reasons'], {'changed'})
        self.assertEqual(removed, ['removed/1024x720.png'])

    def mask(self, image, bounds):
        image.with_suffix('.comparison.json').write_text(json.dumps({'volatileBounds': bounds}))

    def changed_pixel(self, image, pos):
        with Image.open(image) as original:
            updated = original.convert('RGBA')
        updated.putpixel(pos, (0, 0, 255, 255))
        updated.save(image)

    def test_current_masks_ignore_only_volatile_pixels_at_each_size_without_baseline_metadata(self):
        for size, dimensions, bounds in [
            ('1024x720.png', (1024, 720), [5, 6, 8, 9]),
            ('1680x1050.png', (1680, 1050), [15, 16, 19, 20]),
        ]:
            current = self.image(self.current, size=size, dimensions=dimensions)
            baseline = self.image(self.baseline, size=size, dimensions=dimensions)
            self.mask(current, [bounds])
            self.changed_pixel(current, tuple(bounds[:2]))
        self.assertEqual(select(self.current, self.baseline, set()), ({}, []))
        self.changed_pixel(current, (bounds[2], bounds[1]))
        self.assertEqual(select(self.current, self.baseline, set())[0]['scenario']['reasons'], {'changed'})

    def test_missing_invalid_and_opt_out_current_metadata_ignore_baseline_masks(self):
        bounds = [0, 0, 1, 1]
        baseline = self.image(self.baseline)
        self.mask(baseline, [bounds])
        current = self.image(self.current)
        self.changed_pixel(current, (0, 0))
        for new_bounds in [None, [], [[1, 0, 2, 1]], [[0, 0, 20, 20]]]:
            with self.subTest(bounds=new_bounds):
                if new_bounds is None:
                    current.with_suffix('.comparison.json').unlink(missing_ok=True)
                else:
                    self.mask(current, new_bounds)
                self.assertEqual(select(self.current, self.baseline, set())[0]['scenario']['reasons'], {'changed'})
        # A current mask can also differ from the baseline mask.
        self.mask(current, [[0, 0, 2, 1]])
        self.assertEqual(select(self.current, self.baseline, set()), ({}, []))
        baseline.with_suffix('.comparison.json').write_text('invalid metadata')
        self.assertEqual(select(self.current, self.baseline, set()), ({}, []))
        baseline.with_suffix('.comparison.json').unlink()
        self.assertEqual(select(self.current, self.baseline, set()), ({}, []))

    def test_masking_is_per_checkpoint_and_preserves_ownership_and_original_images(self):
        for scenario in ['default', 'opt-out']:
            baseline = self.image(self.baseline, scenario)
            current = self.image(self.current, scenario)
            self.mask(baseline, [[0, 0, 1, 1]])
            self.mask(current, [[0, 0, 1, 1]] if scenario == 'default' else [])
            self.changed_pixel(current, (0, 0))
        source = 'app-desktop/src/test/kotlin/VolatileTest.kt'
        (self.current / 'default/capture-source.txt').write_text(source + '\n')
        default = self.current / 'default/1024x720.png'
        original = default.read_bytes()
        selected, _ = select(self.current, self.baseline, {source})
        self.assertEqual(selected['default']['reasons'], {'test-modified'})
        self.assertEqual(selected['opt-out']['reasons'], {'changed'})
        self.assertEqual(default.read_bytes(), original)

    def test_volatile_previews_preserve_originals_and_highlight_exact_bounds(self):
        paths = []
        for size, dimensions, bounds in [
            ('1024x720.png', (1024, 720), [5, 6, 15, 16]),
            ('1680x1050.png', (1680, 1050), [20, 30, 42, 49]),
        ]:
            current = self.image(self.current, size=size, dimensions=dimensions, color='white')
            self.image(self.baseline, size=size, dimensions=dimensions, color='white')
            self.mask(current, [bounds])
            paths.append((current, current.read_bytes(), bounds))
        render_volatile_previews(self.current)
        for original, content, (left, top, right, bottom) in paths:
            with self.subTest(image=original.name):
                self.assertEqual(original.read_bytes(), content)
                with Image.open(volatile_preview_path(original)) as preview, Image.open(original) as source:
                    self.assertEqual(preview.size, source.size)
                    for point in [(left, top), (right - 1, bottom - 1)]:
                        self.assertEqual(preview.getpixel(point), (255, 0, 0, 255))
                    self.assertEqual(preview.getpixel((left + 1, top + 1)), (255, 191, 191, 255))
                    for point in [(left - 1, top), (right, top), (left, top - 1), (left, bottom)]:
                        self.assertEqual(preview.getpixel(point), (255, 255, 255, 255))
        self.assertEqual(select(self.current, self.baseline, set()), ({}, []))
        self.assertIn('Browse all captures and region previews',
                      render(self.current, self.baseline, set(), 'o/r', 'sha', 36, (1, 1)))
        # Newly recorded bounds are visible even when no baseline masks exist.
        body = render(self.current, self.baseline, set(), 'o/r', 'sha', 36, (1, 1))
        self.assertNotIn('![', body)

    def test_volatile_preview_links_follow_each_resolution_without_embedding(self):
        small = self.image(self.current, size='1024x720.png')
        large = self.image(self.current, size='1680x1050.png')
        plain = self.image(self.current, 'plain')
        self.mask(small, [[0, 0, 1, 1]])
        self.mask(large, [[1, 1, 3, 2]])
        self.mask(plain, [])
        render_volatile_previews(self.current)
        body = render(self.current, self.baseline, set(), 'o/r', 'asset-sha', 36, (1, 1))
        self.assertEqual(body.count('[View volatile regions]('), 2)
        self.assertEqual(body.count('!['), 3)
        for size in ['1024x720.png', '1680x1050.png']:
            original = f'https://raw.githubusercontent.com/o/r/asset-sha/36/scenario/{size}'
            preview = f'https://raw.githubusercontent.com/o/r/asset-sha/36/scenario/volatile/{size}'
            self.assertIn(f']({original})\n\n[View volatile regions]({preview})', body)
        self.assertNotIn('/plain/volatile/', body)

    def test_changed_previews_group_nearby_pixels_and_ignore_current_volatile_masks(self):
        for size, dimensions in [
            ('1024x720.png', (1024, 720)), ('1680x1050.png', (1680, 1050)),
        ]:
            current = self.image(self.current, size=size, dimensions=dimensions, color='white')
            baseline = self.image(self.baseline, size=size, dimensions=dimensions, color='white')
            self.mask(current, [[10, 10, 20, 20]])
            for point in [(12, 13), (100, 100), (109, 105), (500, 300)]:
                self.changed_pixel(current, point)
            content = current.read_bytes()
            baseline_content = baseline.read_bytes()
            render_changed_previews(self.current, self.baseline)
            self.assertEqual(current.read_bytes(), content)
            self.assertEqual(baseline.read_bytes(), baseline_content)
            self.assertEqual(json.loads(current.with_suffix('.changes.json').read_text()), {
                'status': 'changed', 'changedBounds': [[100, 100, 110, 106], [500, 300, 501, 301]],
            })
            with Image.open(changed_preview_path(current)) as preview:
                width, height = dimensions
                before_y = PREVIEW_HEADER_HEIGHT
                after_y = height + 2 * PREVIEW_HEADER_HEIGHT
                self.assertEqual(preview.size, (width, 2 * height + 2 * PREVIEW_HEADER_HEIGHT))
                for offset in (before_y, after_y):
                    for x, y in [(96, 96), (113, 109), (496, 296), (504, 304)]:
                        self.assertEqual(preview.getpixel((x, y + offset)), (255, 0, 0, 255))
                    self.assertEqual(preview.getpixel((114, 100 + offset)), (255, 255, 255, 255))
                    self.assertEqual(preview.getpixel((101, 101 + offset)), (255, 255, 255, 255))
                # Padding leaves the differing pixels visible in both panels.
                self.assertEqual(preview.getpixel((100, 100 + before_y)), (255, 255, 255, 255))
                self.assertEqual(preview.getpixel((100, 100 + after_y)), (0, 0, 255, 255))
                # The unframed, masked pixel reveals the actual before and after
                # content and verifies which screenshot occupies each panel.
                self.assertEqual(preview.getpixel((12, 13 + before_y)), (255, 255, 255, 255))
                self.assertEqual(preview.getpixel((12, 13 + after_y)), (0, 0, 255, 255))
        self.assertEqual(select(self.current, self.baseline, set())[0]['scenario']['reasons'], {'changed'})

    def test_changed_preview_clips_padding_to_each_image(self):
        current = self.image(self.current, dimensions=(32, 32), color='white')
        self.image(self.baseline, dimensions=(32, 32), color='white')
        self.changed_pixel(current, (0, 0))
        self.changed_pixel(current, (31, 31))
        render_changed_previews(self.current, self.baseline)
        self.assertEqual(json.loads(current.with_suffix('.changes.json').read_text()), {
            'status': 'changed', 'changedBounds': [[0, 0, 1, 1], [31, 31, 32, 32]],
        })
        with Image.open(changed_preview_path(current)) as preview:
            for offset in (PREVIEW_HEADER_HEIGHT, 32 + 2 * PREVIEW_HEADER_HEIGHT):
                for x, y in [(0, 0), (4, 4), (27, 27), (31, 31)]:
                    self.assertEqual(preview.getpixel((x, y + offset)), (255, 0, 0, 255))
                self.assertEqual(preview.getpixel((5, offset)), (255, 255, 255, 255))
                self.assertEqual(preview.getpixel((0, offset - 1)), (24, 32, 44, 255))

    def test_changed_metadata_handles_new_unchanged_dimensions_and_alpha_only(self):
        new = self.image(self.current, 'new')
        unchanged = self.image(self.current, 'unchanged', metadata=True)
        self.image(self.baseline, 'unchanged')
        dimensions = self.image(self.current, 'dimensions', dimensions=(4, 3))
        self.image(self.baseline, 'dimensions')
        alpha = self.image(self.current, 'alpha')
        self.image(self.baseline, 'alpha')
        with Image.open(alpha) as original:
            updated = original.convert('RGBA')
        red, green, blue, _ = updated.getpixel((1, 0))
        updated.putpixel((1, 0), (red, green, blue, 127))
        updated.save(alpha)
        render_changed_previews(self.current, self.baseline)
        for image, status, bounds in [
            (new, 'new', []), (unchanged, 'unchanged', []),
            (dimensions, 'dimensions-changed', [[0, 0, 4, 3]]),
            (alpha, 'changed', [[1, 0, 2, 1]]),
        ]:
            with self.subTest(status=status):
                self.assertEqual(json.loads(image.with_suffix('.changes.json').read_text()),
                                 {'status': status, 'changedBounds': bounds})
                self.assertEqual(changed_preview_path(image).is_file(), bool(bounds))

    def test_size_change_outlines_each_image_at_its_own_resolution(self):
        self.image(self.baseline, dimensions=(64, 48), color='white')
        after = self.image(self.current, dimensions=(48, 64), color='blue')
        render_changed_previews(self.current, self.baseline)
        self.assertEqual(json.loads(after.with_suffix('.changes.json').read_text()), {
            'status': 'dimensions-changed', 'changedBounds': [[0, 0, 48, 64]],
        })
        with Image.open(changed_preview_path(after)) as preview:
            before_y = PREVIEW_HEADER_HEIGHT
            after_y = 48 + 2 * PREVIEW_HEADER_HEIGHT
            self.assertEqual(preview.size, (64, 48 + 64 + 2 * PREVIEW_HEADER_HEIGHT))
            for x, y in [(0, before_y), (63, before_y + 47), (0, after_y), (47, after_y + 63)]:
                self.assertEqual(preview.getpixel((x, y)), (255, 0, 0, 255))
            self.assertEqual(preview.getpixel((30, before_y + 30)), (255, 255, 255, 255))
            self.assertEqual(preview.getpixel((30, after_y + 30)), (0, 0, 255, 255))

    def test_changed_preview_respects_opt_out_missing_and_moved_mask_metadata(self):
        current = self.image(self.current, color='white')
        baseline = self.image(self.baseline, color='white')
        self.mask(baseline, [[0, 0, 1, 1]])
        self.changed_pixel(current, (0, 0))
        for bounds in [None, [], [[1, 0, 2, 1]], [[0, 0, 1, 1]], [[0, 0, 2, 1]], [[0, 0, 20, 20]]]:
            with self.subTest(bounds=bounds):
                if bounds is None:
                    current.with_suffix('.comparison.json').unlink(missing_ok=True)
                else:
                    self.mask(current, bounds)
                render_changed_previews(self.current, self.baseline)
                expected = [] if bounds in ([[0, 0, 1, 1]], [[0, 0, 2, 1]]) else [[0, 0, 1, 1]]
                metadata = json.loads(current.with_suffix('.changes.json').read_text())
                self.assertEqual(metadata['changedBounds'], expected)
                self.assertEqual(changed_preview_path(current).exists(), bool(expected))
                self.assertEqual(bool(select(self.current, self.baseline, set())[0]), bool(expected))

    def test_moved_mask_ignores_new_region_but_reports_old_region(self):
        current = self.image(self.current, dimensions=(32, 32), color='white')
        baseline = self.image(self.baseline, dimensions=(32, 32), color='white')
        self.mask(baseline, [[0, 0, 2, 2]])
        self.mask(current, [[20, 20, 23, 23]])
        self.changed_pixel(current, (0, 0))
        self.changed_pixel(current, (21, 21))
        render_changed_previews(self.current, self.baseline)
        self.assertEqual(json.loads(current.with_suffix('.changes.json').read_text()),
                         {'status': 'changed', 'changedBounds': [[0, 0, 1, 1]]})
        self.assertEqual(select(self.current, self.baseline, set())[0]['scenario']['reasons'], {'changed'})

    def test_changed_preview_links_only_for_resolutions_with_pixel_differences(self):
        for size in ['1024x720.png', '1680x1050.png']:
            current = self.image(self.current, size=size, color='white')
            baseline = self.image(self.baseline, size=size, color='white')
            self.mask(current, [[0, 0, 1, 1]])
            self.mask(baseline, [[0, 0, 1, 1]])
            self.changed_pixel(current, (0, 0))
            if size == '1680x1050.png':
                self.changed_pixel(current, (2, 1))
        self.image(self.current, 'new')
        source = 'app-desktop/src/test/kotlin/ModifiedTest.kt'
        (self.current / 'scenario/capture-source.txt').write_text(source + '\n')
        render_volatile_previews(self.current)
        render_changed_previews(self.current, self.baseline)
        body = render(self.current, self.baseline, {source}, 'o/r', 'asset-sha', 36, (1, 1))
        expanded, collapsed = body.split('<details><summary>Other resolutions</summary>')
        self.assertIn('scenario — changed, test-modified', expanded)
        self.assertNotIn('View changed regions', expanded)
        self.assertIn('[View volatile regions](https://raw.githubusercontent.com/o/r/asset-sha/36/scenario/volatile/1680x1050.png) · '
                      '[View changed regions](https://raw.githubusercontent.com/o/r/asset-sha/36/scenario/changed/1680x1050.png)', collapsed)
        self.assertEqual(body.count('View changed regions'), 1)
        self.assertEqual(body.count('!['), 3)

    def test_missing_invalid_and_opt_out_metadata_do_not_create_previews(self):
        current = self.image(self.current)
        for metadata in [None, [], [[0, 0, 4, 3]], 'invalid']:
            with self.subTest(metadata=metadata):
                self.mask(current, [[0, 0, 1, 1]])
                render_volatile_previews(self.current)
                self.assertTrue(volatile_preview_path(current).exists())
                if metadata is None:
                    current.with_suffix('.comparison.json').unlink()
                else:
                    self.mask(current, metadata)
                render_volatile_previews(self.current)
                self.assertFalse(volatile_preview_path(current).exists())

    def test_test_modified_only_includes_volatile_preview_links(self):
        source = 'app-desktop/src/test/kotlin/ModifiedTest.kt'
        for size in ['1024x720.png', '1680x1050.png']:
            current = self.image(self.current, size=size)
            self.image(self.baseline, size=size)
            self.mask(current, [[0, 0, 1, 1]])
            self.changed_pixel(current, (0, 0))
        (self.current / 'scenario/capture-source.txt').write_text(source + '\n')
        render_volatile_previews(self.current)
        render_changed_previews(self.current, self.baseline)
        body = render(self.current, self.baseline, {source}, 'o/r', 'asset-sha', 36, (1, 1))
        self.assertIn('scenario — test-modified', body)
        self.assertNotIn('View changed regions', body)
        for size in ['1024x720.png', '1680x1050.png']:
            self.assertIn(f'[View volatile regions](https://raw.githubusercontent.com/o/r/asset-sha/36/scenario/volatile/{size})', body)

    def test_changed_test_ownership_includes_unchanged_pixels(self):
        self.image(self.current)
        self.image(self.baseline)
        source = 'app-desktop/src/test/kotlin/UnpredictableTest.kt'
        (self.current / 'scenario/capture-source.txt').write_text(source + '\n')
        selected, _ = select(self.current, self.baseline, {source})
        self.assertEqual(selected['scenario']['reasons'], {'test-modified'})
        self.assertFalse(select(self.current, self.baseline, {'SomethingElse.kt'})[0])

    def test_changed_nondefault_size_selects_entire_scenario(self):
        for directory in [self.current, self.baseline]:
            self.image(directory)
            self.image(directory, size='2560x1440.png')
        self.image(self.current, size='2560x1440.png', color='blue')
        body = render(self.current, self.baseline, set(), 'owner/repo', 'abc123', 36, (10, 2))
        expanded, collapsed = body.split('<details><summary>Other resolutions</summary>')
        self.assertEqual(expanded.count('!['), 1)
        self.assertIn('/abc123/36/scenario/1024x720.png', expanded)
        self.assertIn('/2560x1440.png', collapsed)
        self.assertIn('changed', expanded)

    def test_all_six_sizes_only_one_expanded_image_per_scenario(self):
        for scenario in ['arbitrary-checkpoint', 'another']:
            for size in ['1024x720', '1024x768', '1280x720', '1680x1050', '1920x1080', '2560x1440']:
                self.image(self.current, scenario, size + '.png')
        body = render(self.current, self.baseline, set(), 'o/r', 'sha', 36, (1, 1))
        self.assertEqual(body.count('!['), 12)
        self.assertEqual(body.count('<details><summary>Other resolutions</summary>'), 2)
        self.assertIn('Main baseline unavailable', body)
        for section in body.split('### ')[1:]:
            self.assertEqual(section.split('<details>')[0].count('!['), 1)

    def test_fallback_resolution_clean_and_removed_only(self):
        self.image(self.current, size='custom.png')
        body = render(self.current, self.baseline, set(), 'o/r', 'sha', 36, (1, 1))
        self.assertIn('/custom.png', body)
        self.image(self.baseline, size='custom.png')
        self.image(self.baseline, 'removed')
        body = render(self.current, self.baseline, set(), 'o/r', 'sha', 36, (1, 1))
        self.assertIn('No visual differences', body)
        self.assertIn('Removed captures', body)
        self.assertNotIn('![', body)


class FakeAPI:
    def __init__(self, comments=(), heads=('head', 'head'), state='open'):
        self.state = state
        self.comments = copy.deepcopy(list(comments))
        self.heads = iter(heads)
        self.writes = []

    def pages(self, path):
        return self.comments

    def request(self, path, method='GET', data=None):
        if method == 'GET':
            return {'state': self.state, 'head': {'sha': next(self.heads)}}
        self.writes.append((path, method, data))
        if method == 'POST':
            self.comments.append({'id': 5, 'user': {'type': 'Bot'}, **data})
        else:
            self.comments[0].update(data)


class CommentTests(unittest.TestCase):
    def body(self, run):
        return f'{MARKER}\n<!-- capture-run: {run[0]} {run[1]} -->\nimages'

    def test_create_then_update_same_comment_and_idempotent_retry(self):
        api = FakeAPI(heads=['head'] * 6)
        first = self.body((10, 1))
        self.assertEqual(upsert(api, 36, first, (10, 1), 'head'), 'created')
        self.assertEqual(upsert(api, 36, first, (10, 1), 'head'), 'unchanged')
        self.assertEqual(upsert(api, 36, self.body((10, 2)), (10, 2), 'head'), 'updated')
        self.assertEqual(len(api.comments), 1)
        self.assertEqual(api.writes[-1][0], '/issues/comments/5')

    def test_stale_run_or_attempt_cannot_replace_newer_comment(self):
        for run in [(9, 20), (10, 1)]:
            api = FakeAPI([{'id': 1, 'user': {'type': 'Bot'}, 'body': self.body((10, 2))}])
            self.assertEqual(upsert(api, 36, self.body(run), run, 'head'), 'stale')
            self.assertFalse(api.writes)

    def test_old_head_and_push_during_selection_skip_comment(self):
        for heads in [('new-head',), ('head', 'new-head')]:
            api = FakeAPI(heads=heads)
            self.assertEqual(upsert(api, 36, self.body((1, 1)), (1, 1), 'head'), 'obsolete-head')
            self.assertFalse(api.writes)

    def test_closed_pr_is_not_updated(self):
        api = FakeAPI(state='closed')
        self.assertEqual(upsert(api, 36, self.body((1, 1)), (1, 1), 'head'), 'obsolete-head')
        self.assertFalse(api.writes)

    def test_changed_paths_and_comments_are_paginated(self):
        class PaginatedAPI(GitHub):
            def __init__(self):
                self.paths = []

            def request(self, path):
                self.paths.append(path)
                return [{'id': i} for i in range(100)] if path.endswith('&page=1') else [{'id': 100}]
        for path in ['/pulls/36/files', '/issues/36/comments']:
            api = PaginatedAPI()
            self.assertEqual(len(api.pages(path)), 101)
            self.assertEqual(api.paths[-1], path + '?per_page=100&page=2')

    def test_human_comment_with_marker_is_not_overwritten(self):
        api = FakeAPI([{'id': 1, 'user': {'type': 'User'}, 'body': self.body((100, 1))}])
        self.assertEqual(upsert(api, 36, self.body((1, 1)), (1, 1), 'head'), 'created')
        self.assertEqual(api.writes[0][1], 'POST')


if __name__ == '__main__':
    unittest.main()
