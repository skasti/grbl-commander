"""Exercise the production publisher against isolated bare Git repositories."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
import unittest

# Like the comparison tests, the dedicated screenshot job supplies Pillow.
try:
    from PIL import Image
except ImportError as error:
    raise unittest.SkipTest("Pillow is installed by the dedicated screenshot-tool CI job") from error

SCRIPT = Path(__file__).with_name('publish-ui-screenshots.sh').resolve()


class PublisherTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.remote = self.root / 'remote.git'
        subprocess.run(['git', 'init', '--bare', '--quiet', str(self.remote)], check=True)
        self.source = self.root / 'captures'
        (self.source / 'scenario').mkdir(parents=True)
        Image.new('RGBA', (32, 32), 'white').save(self.source / 'scenario/test.png')

    def command(self, target, run, attempt=1, source=None, **extra):
        return subprocess.Popen(['bash', str(SCRIPT), str(self.remote), target, str(source or self.source)],
                                env={**os.environ, 'GITHUB_RUN_NUMBER': str(run),
                                     'GITHUB_RUN_ATTEMPT': str(attempt), **extra},
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)

    def finish(self, process):
        out, err = process.communicate(timeout=60)
        self.assertEqual(process.returncode, 0, out + err)

    def read_bytes(self, path):
        return subprocess.check_output(['git', '--git-dir', str(self.remote), 'show', f'pr-assets:{path}'])

    def read(self, path):
        return self.read_bytes(path).decode()

    def test_main_pr_preservation_stale_runs_attempts_and_idempotency(self):
        self.finish(self.command('main', 10, 2))
        self.finish(self.command('36', 11))
        self.finish(self.command('main', 9, 5))
        self.finish(self.command('main', 10, 1))
        self.assertEqual(self.read('main/.workflow-run'), '10 2\n')
        self.assertEqual(self.read('36/.workflow-run'), '11 1\n')
        before = self.read_bytes('36/scenario/test.png')
        (self.source / 'scenario/test.png').unlink()
        Image.new('RGBA', (32, 32), 'red').save(self.source / 'scenario/new.png')
        self.finish(self.command('36', 12))
        self.assertEqual(self.read_bytes('main/scenario/test.png'), before)
        files = subprocess.check_output(['git', '--git-dir', str(self.remote), 'ls-tree', '-r', '--name-only', 'pr-assets'], text=True)
        self.assertNotIn('36/scenario/test.png', files)
        output = self.root / 'outputs'
        self.finish(self.command('36', 12, GITHUB_OUTPUT=str(output)))
        self.assertIn('published=true\ncommit=', output.read_text())
        self.finish(self.command('36', 11, GITHUB_OUTPUT=str(output)))
        self.assertTrue(output.read_text().endswith('published=false\n'))

    def test_comparison_metadata_is_published_with_original_png(self):
        sidecar = self.source / 'scenario/test.comparison.json'
        masks = '{"volatileBounds":[[0,0,1,1]]}\n'
        sidecar.write_text(masks)
        preview = self.source / 'scenario/volatile/test.png'
        preview.parent.mkdir()
        preview.write_bytes((self.source / 'scenario/test.png').read_bytes())
        self.finish(self.command('main', 10))
        self.assertEqual(self.read('main/scenario/test.comparison.json'), masks)
        self.assertEqual(self.read_bytes('main/scenario/test.png'), (self.source / 'scenario/test.png').read_bytes())
        self.assertEqual(self.read_bytes('main/scenario/volatile/test.png'), preview.read_bytes())
        sidecar.unlink()
        self.finish(self.command('36', 11))
        files = subprocess.check_output(
            ['git', '--git-dir', str(self.remote), 'ls-tree', '-r', '--name-only', 'pr-assets'], text=True,
        )
        self.assertNotIn('36/scenario/test.comparison.json', files)
        self.assertIn('main/scenario/test.comparison.json', files)

    def test_changed_metadata_and_preview_use_published_main_baseline(self):
        self.finish(self.command('main', 10))
        image = self.source / 'scenario/test.png'
        with Image.open(image) as original:
            update = original.convert('RGBA')
        update.putpixel((2, 3), (0, 0, 255, 255))
        update.save(image)
        self.finish(self.command('36', 11))
        self.assertEqual(json.loads(self.read('36/scenario/test.changes.json')),
                         {'status': 'changed', 'changedBounds': [[2, 3, 3, 4]]})
        self.assertEqual(self.read_bytes('36/scenario/test.png'), image.read_bytes())
        self.assertNotEqual(self.read_bytes('36/scenario/changed/test.png'), image.read_bytes())
        self.finish(self.command('main', 12))
        self.finish(self.command('36', 13))
        self.assertEqual(json.loads(self.read('36/scenario/test.changes.json')),
                         {'status': 'unchanged', 'changedBounds': []})
        files = subprocess.check_output(
            ['git', '--git-dir', str(self.remote), 'ls-tree', '-r', '--name-only', 'pr-assets'], text=True,
        )
        self.assertNotIn('36/scenario/changed/test.png', files)
        self.assertNotIn('main/scenario/test.changes.json', files)

    def test_pr_retry_recomputes_changes_if_main_baseline_advances(self):
        self.finish(self.command('main', 10))
        image = self.source / 'scenario/test.png'
        with Image.open(image) as original:
            update = original.convert('RGBA')
        update.putpixel((2, 3), (0, 0, 255, 255))
        update.save(image)
        next_main = self.root / 'next-main'
        shutil.copytree(self.source, next_main)
        update.putpixel((28, 29), (0, 0, 255, 255))
        update.save(next_main / 'scenario/test.png')

        # Let the PR compute its first comparison, then publish a different main
        # baseline before that PR can push. A retry must use the newer baseline.
        bin_dir = self.root / 'bin'
        bin_dir.mkdir()
        real_git = shutil.which('git')
        wrapper = bin_dir / 'git'
        wrapper.write_text('''#!/usr/bin/env bash
if [[ $1 == push && ! -f "$BARRIER/ready" ]]; then
    touch "$BARRIER/ready"
    for i in {1..200}; do
        [[ -f "$BARRIER/release" ]] && break
        sleep .05
    done
fi
exec "''' + real_git + '''" "$@"
''')
        wrapper.chmod(0o755)
        pr = self.command('36', 11, PATH=f'{bin_dir}:{os.environ["PATH"]}', BARRIER=str(self.root))
        try:
            deadline = time.monotonic() + 10
            while not (self.root / 'ready').exists() and time.monotonic() < deadline:
                time.sleep(.05)
            self.assertTrue((self.root / 'ready').exists())
            self.finish(self.command('main', 12, source=next_main))
        finally:
            (self.root / 'release').touch()
            self.finish(pr)
        self.assertEqual(json.loads(self.read('36/scenario/test.changes.json')),
                         {'status': 'changed', 'changedBounds': [[28, 29, 29, 30]]})

    def test_concurrent_push_retries_and_preserves_both_targets(self):
        # Pause each process's first push until both have read the same branch tip.
        self.finish(self.command('main', 1))
        bin_dir = self.root / 'bin'
        bin_dir.mkdir()
        real_git = shutil.which('git')
        wrapper = bin_dir / 'git'
        wrapper.write_text('''#!/usr/bin/env bash
if [[ $1 == push && ! -f "$BARRIER/$TARGET.ready" ]]; then
    touch "$BARRIER/$TARGET.ready"
    for i in {1..200}; do
        [[ -f "$BARRIER/a.ready" && -f "$BARRIER/b.ready" ]] && break
        sleep .05
    done
fi
exec "''' + real_git + '''" "$@"
''')
        wrapper.chmod(0o755)
        env = {'PATH': str(bin_dir) + os.pathsep + os.environ['PATH'], 'BARRIER': str(self.root)}
        a = self.command('36', 10, TARGET='a', **env)
        b = self.command('37', 11, TARGET='b', **env)
        self.finish(a)
        self.finish(b)
        self.assertEqual(self.read('36/.workflow-run'), '10 1\n')
        self.assertEqual(self.read('37/.workflow-run'), '11 1\n')
        self.assertEqual(self.read('main/.workflow-run'), '1 1\n')

    def test_concurrent_same_target_cannot_end_with_older_capture(self):
        self.finish(self.command('36', 20))
        a = self.command('36', 21)
        b = self.command('36', 22)
        self.finish(a)
        self.finish(b)
        self.assertEqual(self.read('36/.workflow-run'), '22 1\n')

    def test_invalid_target_cannot_escape_directory(self):
        process = self.command('../main', 1)
        process.communicate(timeout=10)
        self.assertNotEqual(process.returncode, 0)


if __name__ == '__main__':
    unittest.main()
