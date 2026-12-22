"""The public device list is built from text anyone can type into an issue."""
import contextlib
import io
import json
import pathlib
import random
import re
import sys
import tempfile
import unittest
import urllib.error
from unittest import mock

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import device_list  # noqa: E402

ALL_BOXES = [
    'Install and launch', 'Remote / touch navigation', 'Local display card', 'BLE pairing with Muse phone app',
    'Muse cloud command with observed device response', 'Native media or speech',
    'Cast receiver playback and controls', 'Camera / OCR / barcode / microphone', 'Voice call with Muse',
    'Video call with Muse', 'Hey Muse wake phrase', 'Home Assistant or MQTT on a real local setup',
    'Service restart / device reboot']
SHORT_NAMES = ['Install', 'Navigation', 'Cards', 'Pairing', 'Cloud command', 'Media/speech', 'Cast', 'Camera/mic',
               'Voice call', 'Video call', 'Hey Muse', 'HA/MQTT', 'Restart']
OVERALL = ['Everything I tried worked', "Some things didn't work", "It didn't work"]


def body(device, kind='Phone', overall=OVERALL[0], ticked=('Install and launch',), build='0.6.0, universal'):
    boxes = '\n'.join(f'- [{"X" if b in ticked else " "}] {b}' for b in ALL_BOXES)
    fields = [('Device model and Android version', device), ('Device type', kind),
              ('App version / build / ABI / page size', build), ('Test environment', 'Physical device'),
              ('What did you actually test?', boxes), ('Overall result', overall),
              ('Results and limitations', '_No response_')]
    return '\n\n'.join(f'### {title}\n\n{value}' for title, value in fields)


def issue(number, text, labels=('device-report',), repo='hypery11/muse-gadget-everywhere', **extra):
    return {'number': number, 'body': text, 'labels': [{'name': name} for name in labels],
            'repository_url': f'https://api.github.com/repos/{repo}', **extra}


def report(number, device, **kwargs):
    return device_list.from_issue(issue(number, body(device, **kwargs)))


def rows(page):
    """Table rows as lists of cells, header and separator rows left out."""
    out = []
    for line in page.split('\n'):
        if line.startswith('|') and not line.startswith('| Device |') and not line.startswith('|---'):
            out.append([part.strip() for part in re.split(r'(?<!\\)\|', line)[1:-1]])
    return out


# Issue #3 as the form produced it, with the free text cut short.
ISSUE_3 = '''### Device model and Android version

Lenovo Tab M11 (TB330FU), Helio G88, 4 GB RAM, Android 15 / API 35

### App version / build / ABI / page size

0.3.0, universal APK (debug-signed), arm64-v8a, 4096

### Test environment

Physical device

### What did you actually test?

- [X] Install and launch
- [x] Remote / touch navigation
- [x] Local display card
- [x] BLE pairing with Muse phone app
- [x] Muse cloud command with observed device response
- [x] Native media or speech
- [x] Cast receiver playback and controls
- [x] Camera / OCR / barcode / microphone
- [ ] Home Assistant or MQTT on a real local setup
- [x] Service restart / device reboot

### Results and limitations

Tested on a wall tablet.

## What worked
- Pairing

### Redacted evidence, if available

_No response_'''


class ParseTest(unittest.TestCase):
    def test_parses_a_form_body(self):
        fields = device_list.parse_form(ISSUE_3.replace('\n', '\r\n'))
        self.assertEqual(fields['Device model and Android version'],
                         'Lenovo Tab M11 (TB330FU), Helio G88, 4 GB RAM, Android 15 / API 35')
        self.assertEqual(fields['Redacted evidence, if available'], '')
        parsed = device_list.from_issue(issue(30, ISSUE_3))
        self.assertEqual(parsed.tested, ['Install', 'Navigation', 'Cards', 'Pairing', 'Cloud command',
                                         'Media/speech', 'Cast', 'Camera/mic', 'Restart'])
        self.assertEqual((parsed.android, parsed.version, parsed.kind, parsed.overall), ('15', '0.3.0', '', ''))

    def test_every_form_checkbox_has_a_short_name(self):
        self.assertEqual(report(9, 'Pixel 8', ticked=ALL_BOXES).tested, SHORT_NAMES)

    def test_form_labels_match_the_script(self):
        form = (pathlib.Path(__file__).resolve().parents[1] / '.github/ISSUE_TEMPLATE/device_report.yml').read_text()
        for text in [*ALL_BOXES, *OVERALL, 'Device model and Android version', 'Device type',
                     'App version / build / ABI / page size', 'What did you actually test?', 'Overall result']:
            self.assertIn(text, form)

    def test_the_app_report_may_span_lines(self):
        form = (pathlib.Path(__file__).resolve().parents[1] / '.github/ISSUE_TEMPLATE/device_report.yml').read_text()
        self.assertIn('- type: textarea\n    id: app_report\n', form)
        text = body('Pixel 8, Android 14') + '\n\n### Filled in by the app\n\nApp 9.9.9\nAndroid 3\n- [x] Cast'
        self.assertEqual(device_list.parse_form(text)['Filled in by the app'], 'App 9.9.9\nAndroid 3\n- [x] Cast')
        parsed = device_list.from_issue(issue(9, text))
        self.assertEqual((parsed.android, parsed.version, parsed.tested), ('14', '0.6.0', ['Install']))

    def test_overall_and_kind_map_to_words(self):
        for option, word in zip(OVERALL, ['worked', 'partly', 'failed']):
            self.assertEqual(report(9, 'Pixel 8', overall=option).overall, word)
        for kind in ['TV', 'Phone', 'Tablet', 'Other']:
            self.assertEqual(report(9, 'Pixel 8', kind=kind).kind, kind)
        unknown = report(9, 'Pixel 8', kind='_No response_', overall='_No response_')
        self.assertEqual((unknown.kind, unknown.overall), ('', ''))

    def test_legacy_reports_get_kind_and_result(self):
        portal = device_list.from_issue(issue(2, '### App version and build\n\n0.3 Build', labels=('bug',)))
        self.assertEqual((portal.kind, portal.overall, portal.device, portal.android, portal.tested, portal.version),
                         ('Other', 'failed', 'Meta Portal (1st gen)', '9', ['Pairing'], '0.3'))
        for number in (3, 5):
            old = device_list.from_issue(issue(number, ISSUE_3))
            self.assertEqual((old.kind, old.overall), ('Tablet', 'worked'))

    def test_legacy_rows_are_only_for_this_repository(self):
        fork = device_list.from_issue(issue(3, ISSUE_3, repo='someone/muse-gadget-everywhere'))
        self.assertEqual((fork.kind, fork.overall, fork.android), ('', '', '15'))
        anonymous = {'number': 3, 'body': ISSUE_3, 'labels': []}
        self.assertEqual(device_list.from_issue(anonymous).kind, '')
        by_page = dict(anonymous, html_url='https://github.com/hypery11/muse-gadget-everywhere/issues/3')
        self.assertEqual(device_list.from_issue(by_page).kind, 'Tablet')
        other = dict(anonymous, html_url='https://github.com/someone/muse-gadget-everywhere/issues/3')
        self.assertEqual(device_list.from_issue(other).kind, '')

    def test_excluded_labels_and_pull_requests_are_skipped(self):
        text = body('Pixel 8, Android 14')
        self.assertIsNotNone(device_list.from_issue(issue(9, text)))
        self.assertIsNone(device_list.from_issue(issue(9, text, labels=('device-report', 'invalid'))))
        self.assertIsNone(device_list.from_issue(issue(9, text, labels=('duplicate',))))
        self.assertIsNone(device_list.from_issue(issue(9, text, pull_request={'url': 'x'})))


class RenderTest(unittest.TestCase):
    def test_same_model_is_one_row_with_counts(self):
        page = device_list.render([
            report(11, 'Pixel 8, Android 14', build='0.5.0'),
            report(12, 'pixel  8, Android 15', build='v0.6.0 universal', ticked=('Local display card',)),
            report(13, 'Pixel 8 Android 14', overall=OVERALL[1], build='0.6.0')])
        link = 'https://github.com/hypery11/muse-gadget-everywhere/issues/'
        self.assertEqual(rows(page), [[
            'Pixel 8', '14, 15', '2 worked · 1 partly', 'Install, Cards', '0.5.0, 0.6.0',
            f'[#11]({link}11), [#12]({link}12), [#13]({link}13)']])

    def test_groups_are_ordered_and_models_sorted(self):
        page = device_list.render([
            report(11, 'Zed', kind='_No response_'), report(12, 'Watch X', kind='Other'),
            report(13, 'Pixel 8', kind='Phone'), report(14, 'b tablet', kind='Tablet'),
            report(15, 'A tablet', kind='Tablet'), report(16, 'Shield', kind='TV')])
        self.assertEqual([line for line in page.split('\n') if line.startswith('## ')][:5],
                         ['## TVs', '## Tablets', '## Phones', '## Other', '## Unknown type'])
        self.assertEqual([row[0] for row in rows(page)], ['Shield', 'A tablet', 'b tablet', 'Pixel 8', 'Watch X', 'Zed'])

    def test_page_opening(self):
        page = device_list.render([])
        self.assertTrue(page.startswith(
            '# Devices people have tried\n\n[Project](../README.md) · [Compatibility](COMPATIBILITY.md)\n\n'
            'These are the results people reported. [Add your device](https://github.com/hypery11/'
            'muse-gadget-everywhere/issues/new?template=device_report.yml), or use **Report this device** '
            'in the app.\n'))

    def test_hostile_text_cannot_break_the_table(self):
        hostile = ['a | b', '<script>alert(1)</script>', '[x](http://a)', 'see www.a.b now', 'HTTPS://evil.example/p',
                   'line one\nline two\r\nthree\u2028four', 'Phone 📱 電話 でんわ', 'x' * 300, '|' * 300,
                   'tail \\', '![i](//a/b.png)', 'back`tick **bold** &#124; #3', 'ask @someone', '\ud800 lone']
        for number, text in enumerate(hostile, 100):
            raw = body('Pixel 8, Android 14')
            raw = raw.replace('Pixel 8, Android 14', text).replace('0.6.0, universal', text)
            parsed = device_list.from_issue(issue(number, raw))
            page = device_list.render([parsed])
            page.encode('utf-8')
            table = [line for line in page.split('\n') if line.startswith('|')]
            self.assertEqual(len(table), 3, text)
            row = rows(page)[0]
            self.assertEqual(len(row), 6, text)
            for cell in (row[0], row[1], row[4]):
                self.assertNotRegex(cell, r'(?<!\\)\|', text)
                self.assertNotIn('<', cell, text)
                self.assertNotIn('](', cell, text)
                self.assertNotIn('http', cell.lower(), text)
                self.assertNotIn('www.', cell.lower(), text)
                self.assertNotIn('@someone', cell, text)
                self.assertLessEqual(len(cell), 80, text)

    def test_secrets_and_identifiers_blank_the_cell(self):
        for text in ['Pixel mgst_abc123', 'box 192.168.1.20', 'MuseGadgetab12cd', 'homelink-0a1b2c',
                     'me@example.com', 'aa:bb:cc:dd:ee:ff', 'ghp_' + 'a1' * 18, '0123456789abcdef' * 2,
                     '123e4567-e89b-12d3-a456-426614174000', '/Users/someone/x', 'mg\u200bst_abc123']:
            self.assertEqual(device_list.cell(text), '—', text)
        self.assertEqual(rows(device_list.render([report(9, 'Pixel mgst_abc123')]))[0][0], '—')

    def test_a_device_id_blanks_the_cell(self):
        # An Android ID is 16 hex characters; typed into a field, it must not reach the page, in any case or place.
        for text in ['Pixel 8 id 9774d56d682e549c', 'SSAID: 9774D56D682E549C', 'x_9774d56d682e549c_y', 'serial 0123456789abcdef0',
                     'id:9774d56d682e549c,', '9774d56d682e549c']:
            self.assertEqual(device_list.cell(text), '—', text)
        self.assertEqual(rows(device_list.render([report(9, 'Pixel 8 (9774d56d682e549c)')]))[0][0], '—')

    def test_words_numbers_and_versions_are_not_ids(self):
        for text in ['Chromecast with Google TV', 'Android 14 / API 34', '0.6.0-beta.1, universal, arm64-v8a, 16384',
                     'Build AP2A.240905.003', 'Galaxy Tab S9 FE+ 5G', '1234567890123456', 'deadbeefcafebabe',
                     '9774d56d682e549', 'Fire TV Stick 4K Max (AFTKRT)']:
            self.assertEqual(device_list.cell(text), text, text)

    def test_dollar_signs_are_escaped(self):
        # GitHub reads $...$ as math.
        self.assertEqual(device_list.cell('Box $5 to $6'), 'Box \\$5 to \\$6')
        row = rows(device_list.render([report(9, 'TV $x^2$', build='0.6.0, universal')]))[0]
        self.assertEqual(row[0], 'TV \\$x^2\\$')

    def test_ordinary_names_are_kept(self):
        for text in ['Lenovo Tab M11 (TB330FU)', 'Meta Portal (1st gen)', 'Galaxy Tab S9 FE+ 5G']:
            self.assertEqual(device_list.cell(text), text)
        self.assertEqual(device_list.cell('Alldocube iPlay_40'), 'Alldocube iPlay\\_40')
        self.assertEqual(device_list.cell(''), '—')

    def test_every_tested_item_is_listed(self):
        tested = rows(device_list.render([report(9, 'Pixel 8', ticked=ALL_BOXES)]))[0][3]
        self.assertEqual(tested.split(', '), SHORT_NAMES)

    def test_wanted_entry_disappears_when_reported(self):
        def wanted(*reports):
            page = device_list.render(list(reports))
            return page.split('## Still looking for reports\n')[1]
        self.assertIn('- Fire TV\n', wanted())
        after = wanted(report(9, 'Fire TV Stick 4K, Android 11', kind='TV'))
        self.assertNotIn('Fire TV', after)
        self.assertIn('Fire tablet', after)
        self.assertIn('Android 16 phone', wanted(report(9, 'Pixel 9, Android 16', kind='Tablet')))
        self.assertNotIn('Android 16 phone', wanted(report(9, 'Pixel 9, Android 16', kind='Phone')))
        self.assertIn('Car head unit', wanted(report(9, 'Oscar card reader')))

    def test_output_is_deterministic(self):
        reports = [report(n, device, kind=kind, ticked=ALL_BOXES[n % 3:n % 3 + 2], build=f'0.{n % 4}.0')
                   for n, (device, kind) in enumerate(
                       [('Pixel 8', 'Phone'), ('pixel 8', 'Tablet'), ('PIXEL 8', 'Tablet'), ('Pixel 8', 'Phone'),
                        ('Shield', 'TV'), ('Box', 'TV'), ('box', '_No response_')], 20)]
        first = device_list.render(reports)
        for seed in range(5):
            random.Random(seed).shuffle(reports)
            self.assertEqual(device_list.render(reports), first)
        self.assertNotRegex(first, r'\b20\d\d-\d\d-\d\d\b')

    def test_unknown_result_says_see_report(self):
        silent = '_No response_'
        self.assertEqual(rows(device_list.render([report(9, 'Box', overall=silent)]))[0][2], 'see report')
        both = [report(9, 'Box'), report(10, 'Box', overall=silent)]
        self.assertEqual(rows(device_list.render(both))[0][2], '1 worked · see report')


class FetchTest(unittest.TestCase):
    def test_pages_through_labelled_issues_and_adds_unlabelled_legacy_ones(self):
        gone = urllib.error.HTTPError('u', 404, 'gone', {}, io.BytesIO())
        self.addCleanup(gone.close)
        pages = {1: [issue(n, '') for n in range(100, 200)], 2: [issue(3, ISSUE_3), issue(200, '')]}
        seen = []

        def fake(request, timeout=None):
            seen.append(request)
            url = request.full_url
            found = re.search(r'/issues/(\d+)$', url)
            if found:
                if found[1] == '5':
                    raise gone
                return io.BytesIO(json.dumps(issue(int(found[1]), '', labels=('bug',))).encode())
            self.assertIn('labels=device-report&state=all', url)
            return io.BytesIO(json.dumps(pages[int(re.search(r'[?&]page=(\d+)', url)[1])]).encode())

        with mock.patch('urllib.request.urlopen', fake):
            numbers = [item['number'] for item in device_list.fetch('hypery11/muse-gadget-everywhere', 'TOKEN')]
        self.assertEqual(numbers, [*range(100, 200), 3, 200, 2])
        self.assertTrue(all(r.get_header('Authorization') == 'Bearer TOKEN' for r in seen))

    def test_a_fork_gets_no_legacy_issues(self):
        seen = []

        def fake(request, timeout=None):
            seen.append(request.full_url)
            return io.BytesIO(b'[]')

        with mock.patch('urllib.request.urlopen', fake):
            self.assertEqual(device_list.fetch('someone/muse-gadget-everywhere', ''), [])
        self.assertEqual(len(seen), 1)

    def test_server_errors_are_not_swallowed(self):
        error = urllib.error.HTTPError('u', 500, 'boom', {}, io.BytesIO())
        self.addCleanup(error.close)
        with mock.patch('urllib.request.urlopen', side_effect=error):
            self.assertRaises(urllib.error.HTTPError, device_list.fetch, 'o/r', '')

    def test_command_line_writes_the_page_from_a_file(self):
        with tempfile.TemporaryDirectory() as folder:
            source, out = pathlib.Path(folder, 'issues.json'), pathlib.Path(folder, 'DEVICES.md')
            source.write_text(json.dumps([issue(9, body('Pixel 8')), issue(9, body('Pixel 8'))]))
            with contextlib.redirect_stderr(io.StringIO()):
                device_list.main(['--from-json', str(source), '--out', str(out)])
            self.assertEqual(out.read_text(encoding='utf-8'), device_list.render([report(9, 'Pixel 8')]))


class WorkflowTest(unittest.TestCase):
    def test_workflow_is_safe(self):
        workflows = pathlib.Path(__file__).resolve().parents[1] / '.github/workflows'
        text = (workflows / 'devices.yml').read_text()
        self.assertIn('\npermissions:\n  contents: write\n  issues: read\n\n', text)
        self.assertEqual(text.count('permissions:'), 1)
        self.assertIn('\nconcurrency:\n  group: devices\n  cancel-in-progress: false\n', text)
        self.assertIn('\n  issues:\n    types: [opened, edited, closed, reopened, labeled, unlabeled, deleted]\n', text)
        self.assertIn("\n  schedule:\n    - cron: '17 3 * * 1'\n", text)
        self.assertIn('\n  workflow_dispatch:\n', text)
        self.assertIn('\n  list:\n    runs-on: ubuntu-latest\n    timeout-minutes: 10\n    steps:\n', text)
        # Anyone can open an issue, so nothing from the event may reach a step.
        self.assertNotIn('github.event', text)
        # The same pinned, checksummed scan as CI.
        ci = (workflows / 'ci.yml').read_text()
        scan = ci[ci.index('          GITLEAKS_VERSION:'):ci.index('--max-archive-depth 2')]
        self.assertIn(scan, text)
        # Pushes by this token do not start ci.yml, so everything is checked here before the push.
        author = 'git -c user.name=johndoe -c user.email=email@example.com'
        steps = [
            'ref: main',
            'device_list.py --repo "$GITHUB_REPOSITORY" --out docs/DEVICES.md',
            '[ "$changes" != " M docs/DEVICES.md" ]',
            'python3 scripts/check_public.py',
            'python3 scripts/check_docs.py',
            f'{author} commit -m "Update the device list" docs/DEVICES.md',
            '"$RUNNER_TEMP/gitleaks" dir',
            f'git push || {{ {author} pull --rebase origin main && git push; }}',
        ]
        positions = [text.index(step) for step in steps]
        self.assertEqual(positions, sorted(positions))


if __name__ == '__main__':
    unittest.main()
