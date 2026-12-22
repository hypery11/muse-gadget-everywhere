#!/usr/bin/env python3
"""Build docs/DEVICES.md from the device report issues.

The page is committed automatically and everything in it comes from text anyone can type, so
report text only reaches a table cell through cell(). The token is read from GH_TOKEN.
"""
from __future__ import annotations  # macOS still ships Python 3.9

import argparse
import collections
import dataclasses
import json
import os
import pathlib
import re
import sys
import unicodedata
import urllib.error
import urllib.request

REPO = 'hypery11/muse-gadget-everywhere'
PROJECT = f'https://github.com/{REPO}'
FORM = f'{PROJECT}/issues/new?template=device_report.yml'

# Form checkbox label -> short name, in the order the page lists them.
TESTED = {
    'Install and launch': 'Install',
    'Remote / touch navigation': 'Navigation',
    'Local display card': 'Cards',
    'BLE pairing with Muse phone app': 'Pairing',
    'Muse cloud command with observed device response': 'Cloud command',
    'Native media or speech': 'Media/speech',
    'Cast receiver playback and controls': 'Cast',
    'Camera / OCR / barcode / microphone': 'Camera/mic',
    'Voice call with Muse': 'Voice call',
    'Video call with Muse': 'Video call',
    'Hey Muse wake phrase': 'Hey Muse',
    'Home Assistant or MQTT on a real local setup': 'HA/MQTT',
    'Service restart / device reboot': 'Restart',
}
OVERALL = {'Everything I tried worked': 'worked', "Some things didn't work": 'partly', "It didn't work": 'failed'}
GROUPS = {'TV': 'TVs', 'Tablet': 'Tablets', 'Phone': 'Phones', 'Other': 'Other', '': 'Unknown type'}
# Reports written before the form asked for these, by issue number in REPO only.
LEGACY = {
    2: {'device': 'Meta Portal (1st gen)', 'android': '9', 'kind': 'Other', 'overall': 'failed',
        'tested': ['Pairing'], 'version': '0.3'},
    3: {'kind': 'Tablet', 'overall': 'worked'},
    5: {'kind': 'Tablet', 'overall': 'worked'},
}
# Name on the page -> pattern looked for in the lower-cased device field.
WANTED = {
    'Fire TV': r'\bfire tv\b|\baft[a-z0-9]',
    'Fire tablet': r'\bfire hd\b|\bfire 7\b|\bkindle\b',
    'Samsung Galaxy Tab': r'\bgalaxy tab\b|\bsm-[tx]',
    'Xiaomi or Redmi phone': r'\bxiaomi\b|\bredmi\b',
    'NVIDIA Shield': r'\bshield\b',
    'Wear OS watch': r'\bwear os\b|\bwatch\b',
    'Onyx Boox': r'\bboox\b',
    'Car head unit': r'\bhead unit\b|\bcar\b',
}
# A cell containing any of these is dropped whole: tokens, addresses, ids, accounts and local paths.
# A run of 16 or more hex characters with both digits and letters in it is a device id, such as an Android ID.
SECRET = re.compile(
    r'mg[a-z]{1,3}_[\w-]{3}|gh[pousr]_\w{16}|github_pat_|\bsk-[\w-]{16}|eyJ[\w-]{10}'
    r'|homelink-[0-9a-f]{6}|musegadget[0-9a-f]{6}'
    r'|(?:\d{1,3}\.){3}\d|(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}|(?:[0-9a-f]{1,4}:){4}|[0-9a-f]::[0-9a-f]'
    r'|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}|[\w.+-]@[\w-]+\.\w|/(?:users|volumes|home)/'
    r'|(?<![0-9a-f])(?=[0-9a-f]*[0-9])(?=[0-9a-f]*[a-f])[0-9a-f]{16,}(?![0-9a-f])', re.I)
LONG_RUN = re.compile(r'[A-Za-z0-9_+=-]{32,}')
# What GitHub would turn into a link or a mention.
LINK = re.compile(r'(?:[a-z][a-z0-9+.-]*:)?//\S*|www\.\S*|https?\S*|@[\w-]+', re.I)


@dataclasses.dataclass
class Report:
    number: int
    device: str
    android: str
    kind: str
    overall: str
    tested: list[str]
    version: str


def parse_form(body: str) -> dict[str, str]:
    """Split an issue form body into heading -> text. The first of a repeated heading wins."""
    parts = re.split(r'(?m)^### +(.+)$', (body or '').replace('\r\n', '\n'))
    fields = {}
    for title, text in zip(parts[1::2], parts[2::2]):
        text = text.strip()
        fields.setdefault(title.strip(), '' if text == '_No response_' else text)
    return fields


def _find(pattern: str, text: str) -> str:
    match = re.search(pattern, text, re.I)
    return match[1] if match else ''


def _is_ours(issue: dict) -> bool:
    url = (issue.get('repository_url') or '').lower()
    if url:
        return url == f'https://api.github.com/repos/{REPO}'
    return (issue.get('html_url') or '').lower().startswith(f'{PROJECT}/issues/')


def from_issue(issue: dict) -> Report | None:
    labels = {label['name'].lower() for label in issue.get('labels', [])}
    if 'pull_request' in issue or labels & {'invalid', 'duplicate'}:
        return None
    fields = parse_form(issue.get('body'))
    device = fields.get('Device model and Android version', '')
    ticked = set(re.findall(r'(?m)^- \[[xX]\] (.+?)\s*$', fields.get('What did you actually test?', '')))
    kind = fields.get('Device type', '')
    values = {
        'device': device,
        'android': _find(r'Android (\d{1,2}(?:\.\d{1,2})?)(?!\d)', device),
        'kind': kind if kind in GROUPS else '',
        'overall': OVERALL.get(fields.get('Overall result', ''), ''),
        'tested': [short for label, short in TESTED.items() if label in ticked],
        'version': _find(r'(?<![\d.])(\d{1,3}\.\d{1,3}(?:\.\d{1,3})?(?:-(?:alpha|beta|rc)(?:\.\d{1,3})?)?)(?!\.?\d)',
                         fields.get('App version / build / ABI / page size', '')),
    }
    if _is_ours(issue):
        values.update(LEGACY.get(issue['number'], {}))
    return Report(number=issue['number'], **values)


def cell(text: str, limit: int = 80) -> str:
    """Make report text safe for one table cell, at most `limit` characters of Markdown."""
    # Control characters become spaces; invisible ones are removed so they cannot hide a token.
    text = ''.join(' ' if char.isspace() else char for char in text
                   if char.isspace() or not unicodedata.category(char).startswith('C'))
    if SECRET.search(text) or any(re.search(r'\d', run) and re.search(r'[A-Za-z]', run)
                                  for run in LONG_RUN.findall(text)):
        return '—'
    text = ' '.join(LINK.sub(' ', text).split())
    # Without square brackets there is no Markdown link or image.
    text = text.translate(str.maketrans('[]', '()'))
    entities = {'&': '&amp;', '<': '&lt;', '>': '&gt;'}
    pieces = [entities.get(char, '\\' + char if char in '\\|*_~`$' else char) for char in text]
    if len(''.join(pieces)) > limit:
        # Drop whole pieces so an escape is never cut in half.
        while len(''.join(pieces)) > limit - 1:
            pieces.pop()
        pieces.append('…')
    return ''.join(pieces) or '—'


def _join(items: list[str], limit: int = 80) -> str:
    """A list cell; when it is too long, leave out whole items and say how many."""
    for kept in range(len(items), 0, -1):
        text = ', '.join(items[:kept]) + (f', +{len(items) - kept} more' if kept < len(items) else '')
        if len(text) <= limit:
            return text
    return '—'


def _model(device: str) -> str:
    return re.split(r'[,，]|\sAndroid\s*\d', device, maxsplit=1, flags=re.I)[0].strip()


def _number_order(version: str) -> tuple:
    return [int(n) for n in re.findall(r'\d+', version)], version


def _row(reports: list[Report]) -> str:
    counts = collections.Counter(r.overall for r in reports)
    results = [f'{counts[word]} {word}' for word in OVERALL.values() if counts[word]]
    if counts['']:
        results.append('see report')
    tested = {name for r in reports for name in r.tested}
    cells = [
        cell(_model(reports[0].device)),
        _join([cell(v) for v in sorted({r.android for r in reports if r.android}, key=_number_order)]),
        ' · '.join(results),
        ', '.join(name for name in TESTED.values() if name in tested) or '—',  # our own words, so no limit
        _join([cell(v) for v in sorted({r.version for r in reports if r.version}, key=_number_order)]),
        ', '.join(f'[#{r.number}]({PROJECT}/issues/{r.number})' for r in reports),
    ]
    return f'| {" | ".join(cells)} |'


def render(reports: list[Report]) -> str:
    reports = sorted({r.number: r for r in reports}.values(), key=lambda r: r.number)
    models = collections.defaultdict(list)
    for report in reports:
        key = ' '.join(_model(report.device).lower().split()) or f'#{report.number}'
        models[key].append(report)
    lines = ['# Devices people have tried', '',
             '[Project](../README.md) · [Compatibility](COMPATIBILITY.md)', '',
             f'These are the results people reported. [Add your device]({FORM}), '
             'or use **Report this device** in the app.', '']
    groups = collections.defaultdict(list)
    for _, same in sorted(models.items()):
        # The type most reports give; on a tie, the earliest report's.
        kinds = collections.Counter(r.kind for r in same if r.kind)
        groups[kinds.most_common(1)[0][0] if kinds else ''].append(_row(same))
    for kind, title in GROUPS.items():
        if groups[kind]:
            lines += [f'## {title}', '', '| Device | Android | Results | Tested | App | Reports |',
                      '|---|---|---|---|---|---|', *groups[kind], '']
    devices = [r.device.lower() for r in reports]
    wanted = [name for name, pattern in WANTED.items() if not any(re.search(pattern, d) for d in devices)]
    if not any(r.kind == 'Phone' and r.android.split('.')[0] == '16' for r in reports):
        wanted.append('Android 16 phone')
    if wanted:
        lines += ['## Still looking for reports', '', *(f'- {name}' for name in wanted), '']
    return '\n'.join(lines)


def fetch(repo: str, token: str) -> list[dict]:
    """All issues labelled device-report, plus the older reports that never got the label."""
    def get(path):
        headers = {'Accept': 'application/vnd.github+json', 'User-Agent': 'device-list'}
        if token:
            headers['Authorization'] = f'Bearer {token}'
        request = urllib.request.Request(f'https://api.github.com/repos/{repo}/{path}', headers=headers)
        with urllib.request.urlopen(request, timeout=30) as response:
            return json.load(response)

    issues, page = [], 1
    while True:
        batch = get(f'issues?labels=device-report&state=all&per_page=100&page={page}')
        issues += batch
        if len(batch) < 100:
            break
        page += 1
    legacy = LEGACY.keys() if repo.lower() == REPO else set()
    for number in sorted(legacy - {issue['number'] for issue in issues}):
        try:
            issues.append(get(f'issues/{number}'))
        except urllib.error.HTTPError as error:
            if error.code not in (404, 410):  # deleted; anything else must not produce a partial page
                raise
    return issues


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument('--repo', metavar='OWNER/NAME', help='read the issues from GitHub')
    source.add_argument('--from-json', metavar='FILE', help='read a saved list of issues instead')
    parser.add_argument('--out', default='docs/DEVICES.md')
    args = parser.parse_args(argv)
    if args.from_json:
        issues = json.loads(pathlib.Path(args.from_json).read_text(encoding='utf-8'))
    else:
        issues = fetch(args.repo, os.environ.get('GH_TOKEN', ''))
    reports = [report for issue in issues if (report := from_issue(issue))]
    with open(args.out, 'w', encoding='utf-8', newline='\n') as out:
        out.write(render(reports))
    print(f'{args.out}: {len(reports)} reports', file=sys.stderr)


if __name__ == '__main__':
    main()
