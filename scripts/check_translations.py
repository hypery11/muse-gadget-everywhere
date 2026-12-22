#!/usr/bin/env python3
"""Check the translated strings against the English ones in values/; exit 1 on errors, warnings do not count."""
import argparse
import collections
import pathlib
import re
import sys
import xml.etree.ElementTree as ET

COMPLETE = {'zh-rTW', 'ja'}   # every translatable string must be there
NAMES = ('Muse Gadget Everywhere', 'Hey Muse', 'SDK token', 'Home Assistant', 'MQTT', 'Muse')
# Java's format syntax, as String.format reads it, but without the space flag: "50% off" is not a specifier.
PLACEHOLDER = re.compile(r'%%|%(?:\d+\$|<)?[-#+0,(]*\d*(?:\.\d+)?(?:[tT][a-zA-Z]|[a-zA-Z])', re.ASCII)
# values-ja, values-zh-rTW, values-b+sr+Latn, each maybe with more qualifiers; "car" is a UI mode, not a language.
LOCALE_FOLDER = re.compile(r'values-((?!car(?:-|$))[a-z]{2,3}(?:-r(?:[A-Z]{2}|\d{3}))?|b\+[A-Za-z0-9+]+)(?:-.*)?$')
DEFAULT_RES = pathlib.Path(__file__).resolve().parent.parent / 'app' / 'src' / 'main' / 'res'


def read(folder, strings, errors):
    """Adds the folder's strings and plurals to [strings]: name -> (element name, {quantity or '': text}, translatable)."""
    for file in sorted(folder.glob('*.xml')):
        try:
            root = ET.parse(file).getroot()
        except ET.ParseError as error:
            errors.append(f'{folder.name}/{file.name}: {error}')
            continue
        for element in root:
            if element.tag == 'string':
                texts = {'': ''.join(element.itertext())}
            elif element.tag == 'plurals':
                texts = {item.get('quantity'): ''.join(item.itertext()) for item in element.findall('item')}
            else:
                continue
            strings[element.get('name')] = (element.tag, texts, element.get('translatable') != 'false')


def placeholders(text):
    return collections.Counter(PLACEHOLDER.findall(text))


def only_names(texts):
    """Nothing to translate once names and placeholders are taken out."""
    for text in texts.values():
        text = PLACEHOLDER.sub(' ', text)
        for name in NAMES:
            text = text.replace(name, ' ')
        if any(character.isalpha() for character in text):
            return False
    return True


def check_locale(locale, english, translated, errors, warnings):
    for name, (tag, texts, _) in translated.items():
        where = f'{locale}: {name}'
        if name not in english or english[name][0] != tag:
            errors.append(f'{where}: no such {tag} in English')
            continue
        source, translatable = english[name][1:]
        if not translatable:
            errors.append(f'{where}: translatable="false" in English, remove it')
            continue
        if tag == 'plurals' and 'other' not in texts:
            errors.append(f'{where}: plurals need quantity="other"')
        formatted = any(PLACEHOLDER.search(text) for text in source.values())
        for quantity, text in texts.items():
            # A plural item matches the English item of its quantity, or else "other": "one" may leave the number out.
            allowed = [source[key] for key in (quantity, 'other') if key in source]
            # In a formatted string, a "%" that is no specifier throws too.
            stray = formatted and '%' in PLACEHOLDER.sub('', text)
            if stray or placeholders(text) not in [placeholders(each) for each in allowed]:
                errors.append(f'{where}: placeholders differ from English: {text!r}')
        if locale in COMPLETE and texts == source and not only_names(texts):
            warnings.append(f'{where}: same as English')
    for name, (_, _, translatable) in english.items():
        if translatable and name not in translated:
            (errors if locale in COMPLETE else warnings).append(f'{locale}: {name}: missing')


def check(res):
    """(errors, warnings) for the resource folder [res]."""
    errors, warnings = [], []
    english = {}
    read(res / 'values', english, errors)
    if not english:
        errors.append(f'{res}: no English strings in values/')
        return errors, warnings
    locales = collections.defaultdict(dict)
    for folder in sorted(res.glob('values-*')):
        match = LOCALE_FOLDER.match(folder.name)
        if match:
            read(folder, locales[match.group(1)], errors)
    for locale in sorted(COMPLETE - locales.keys()):
        errors.append(f'{locale}: no values-{locale} folder; every string must be translated')
    for locale, translated in sorted(locales.items()):
        # A complete language with no strings misses every one; for any other, a folder of colors or sizes is not a translation.
        if translated or locale in COMPLETE:
            check_locale(locale, english, translated, errors, warnings)
    return errors, warnings


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--res', type=pathlib.Path, default=DEFAULT_RES, help='resource folder (default: the app\'s)')
    res = parser.parse_args(argv).res
    errors, warnings = check(res)
    for warning in warnings:
        print(f'warning: {warning}')
    for error in errors:
        print(f'error: {error}', file=sys.stderr)
    print(f'Translation check: {len(errors)} errors, {len(warnings)} warnings')
    return 1 if errors else 0


if __name__ == '__main__':
    sys.exit(main())
