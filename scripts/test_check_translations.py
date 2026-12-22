"""The translation checker: missing, unknown and mismatched strings, on small resource folders."""
import contextlib
import io
import pathlib
import shutil
import sys
import tempfile
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import check_translations  # noqa: E402

ENGLISH = '''
    <string name="app_name">Muse Gadget Everywhere</string>
    <string name="hello">Hello</string>
    <string name="step">Step %1$d of %2$d: 100%%</string>
    <string name="wake_name">Hey Muse</string>
    <string name="id_only" translatable="false">abc</string>
    <plurals name="found">
        <item quantity="one">Found one receiver.</item>
        <item quantity="other">Found %1$d receivers.</item>
    </plurals>
'''
TRANSLATED = '''
    <string name="app_name">Muse Gadget Everywhere</string>
    <string name="hello">你好</string>
    <string name="step">第 %1$d 步，共 %2$d 步：100%%</string>
    <string name="wake_name">Hey Muse</string>
    <plurals name="found"><item quantity="other">找到 %1$d 個接收器。</item></plurals>
'''


class CheckTranslationsTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.res = pathlib.Path(folder.name)
        self.write('values', ENGLISH)
        for locale in check_translations.COMPLETE:   # they must exist; each test changes the one it is about
            self.write(f'values-{locale}', TRANSLATED)

    def write(self, folder, body, name='strings.xml'):
        target = self.res / folder
        target.mkdir(exist_ok=True)
        (target / name).write_text(
            f'<?xml version="1.0" encoding="utf-8"?>\n<resources>{body}</resources>\n', encoding='utf-8')

    def run_check(self):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = check_translations.main(['--res', str(self.res)])
        return code, out.getvalue(), err.getvalue()

    def assert_fails(self, *words):
        code, _, err = self.run_check()
        self.assertEqual(code, 1, err)
        for word in words:
            self.assertIn(word, err)

    def assert_passes(self):
        code, out, err = self.run_check()
        self.assertEqual((code, err), (0, ''))
        return out

    def test_complete_translation_passes_without_warnings(self):
        self.write('values-zh-rTW', TRANSLATED)
        self.assertNotIn('warning:', self.assert_passes())

    def test_missing_in_complete_locale_fails(self):
        for locale in ('zh-rTW', 'ja'):
            with self.subTest(locale):
                self.write(f'values-{locale}', TRANSLATED.replace('<string name="hello">你好</string>', ''))
                self.assert_fails(locale, 'hello')
        self.write('values-ja', TRANSLATED.split('<plurals')[0])
        self.assert_fails('ja', 'found')

    def test_missing_complete_folder_fails(self):
        for locale in sorted(check_translations.COMPLETE):
            with self.subTest(locale):
                shutil.rmtree(self.res / f'values-{locale}')
                self.assert_fails(f'{locale}: no values-{locale} folder')
                self.write(f'values-{locale}', TRANSLATED)

    def test_empty_complete_file_lists_every_key_as_missing(self):
        for empty in ('<resources/>', '<resources></resources>', '<resources><color name="c">#fff</color></resources>'):
            with self.subTest(empty):
                (self.res / 'values-ja' / 'strings.xml').write_text(
                    f'<?xml version="1.0" encoding="utf-8"?>\n{empty}\n', encoding='utf-8')
                self.assert_fails('ja: app_name: missing', 'ja: hello: missing', 'ja: found: missing')

    def test_empty_other_locale_folder_is_no_translation(self):
        self.write('values-fr', '')
        self.write('values-de', '<color name="c">#fff</color>', name='colors.xml')
        out = self.assert_passes()
        self.assertNotIn('fr:', out)
        self.assertNotIn('de:', out)

    def test_missing_in_other_locale_warns(self):
        self.write('values-fr', '<string name="hello">Bonjour</string>')
        out = self.assert_passes()
        self.assertIn('warning: fr: step: missing', out)
        self.assertIn('warning: fr: found: missing', out)
        self.assertNotIn('id_only', out)

    def test_placeholder_mismatch_fails(self):
        for wrong in ('第 %1$d 步：100%%', '第 %1$s 步，共 %2$d 步：100%%', '第 %1$d 步，共 %2$d 步：100%',
                      '第 %d 步，共 %d 步：100%%', '第 %1$d 步，共 %2$d 步，%2$d：100%%'):
            with self.subTest(wrong):
                self.write('values-ja', TRANSLATED.replace('第 %1$d 步，共 %2$d 步：100%%', wrong))
                self.assert_fails('ja', 'step', 'placeholders')

    def test_placeholders_may_move_and_hide_in_markup(self):
        self.write('values-ja', TRANSLATED.replace(
            '第 %1$d 步，共 %2$d 步：100%%',
            r'\'全\' <![CDATA[<b>%2$d</b>]]> &lt;\n&gt; \"<g id="n">%1$d</g>\" 100%%'))
        self.assert_passes()

    def check_pair(self, english, translated):
        self.write('values', f'<string name="s">{english}</string>')
        for locale in check_translations.COMPLETE:
            self.write(f'values-{locale}', f'<string name="s">{english}</string>')
        self.write('values-fr', f'<string name="s">{translated}</string>')
        return self.run_check()

    def test_any_added_stray_or_dropped_specifier_fails(self):
        for english, translated in (
                ('At %1$d', '在 %1$d（50%）'), ('At %1$d', '在 %1$d %'), ('At %1$d', '在 %1$d % d'),
                ('At %1$d', '在 %1$d %.1f'), ('At %1$d', '在 %1$d %x'), ('At %1$d', '在 %1$d %S'),
                ('At %1$d', '在 %1$d %1s'), ('At %1$d', '在 %1$d %,d'), ('At %1$d', '在 %1$d %&lt;d'),
                ('At %1$d', '在 %1$d %tY'), ('At %1$d', '在 %1$d %n'), ('V %.1f', '版'), ('V %.1f', '版 %.2f'),
                ('V %x', '版 %X'), ('100%%', '100%'), ('At %1$d', '在 ％1$d'),
                ('Half', '一半 %s'), ('50%', '50%%'), ('50%', '50%.1f')):
            with self.subTest(translated, english=english):
                code, _, err = self.check_pair(english, translated)
                self.assertEqual(code, 1)
                self.assertIn('fr: s: placeholders', err)

    def test_matching_specifiers_and_literal_percents_pass(self):
        for english, translated in (
                ('V %.1f', '版 %.1f'), ('%1$,d and %2$-5s%n', '%2$-5s 和 %1$,d%n'), ('%1$tY, %1$s %&lt;S', '%1$s %&lt;S %1$tY'),
                ('50%', '50%'), ('50% off', '減 50%'), ('50% off', '50% de rabais'), ('Half', '50%')):
            with self.subTest(translated, english=english):
                code, _, err = self.check_pair(english, translated)
                self.assertEqual((code, err), (0, ''))

    def test_stray_percent_in_a_plural_item_fails(self):
        self.write('values-ja', TRANSLATED.replace('個接收器', '個接收器 100%'))
        self.assert_fails('ja', 'found', 'placeholders')

    def test_plural_items_are_checked_for_placeholders(self):
        self.write('values-ja', TRANSLATED.replace('找到 %1$d 個', '找到 %1$s 個'))
        self.assert_fails('ja', 'found', 'placeholders')

    def test_unknown_key_fails(self):
        self.write('values-fr', '<string name="gone">Parti</string>')
        self.assert_fails('fr', 'gone')

    def test_untranslatable_key_must_not_be_translated(self):
        self.write('values-ja', TRANSLATED + '<string name="id_only">abc</string>')
        self.assert_fails('ja', 'id_only', 'translatable="false"')

    def test_plurals_need_other(self):
        self.write('values-ja', TRANSLATED.replace('quantity="other">找到', 'quantity="one">找到'))
        self.assert_fails('ja', 'found', 'other')

    def test_same_as_english_in_complete_locale_warns_except_names(self):
        self.write('values-ja', TRANSLATED.replace('你好', 'Hello'))
        out = self.assert_passes()
        self.assertIn('warning: ja: hello: same as English', out)
        self.assertNotIn('app_name', out)
        self.assertNotIn('wake_name', out)

    def test_other_values_folders_are_not_locales(self):
        for folder in ('values-night', 'values-v31', 'values-sw600dp', 'values-car'):
            self.write(folder, '<string name="hello">Hello</string>', name='other.xml')
        self.assertNotIn('warning:', self.assert_passes())

    def test_files_of_one_locale_count_together(self):
        self.write('values-ja', TRANSLATED.replace('<string name="hello">你好</string>', ''))
        self.write('values-ja-v31', '<string name="hello">こんにちは</string>', name='more.xml')
        self.assert_passes()

    def test_no_english_strings_fails(self):
        (self.res / 'values' / 'strings.xml').unlink()
        self.assert_fails('no English strings')

    def test_broken_xml_fails(self):
        self.write('values-ja', '<string name="hello">')
        self.assert_fails('strings.xml')

    def test_real_resources_pass(self):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            self.assertEqual(check_translations.main([]), 0)


if __name__ == '__main__':
    unittest.main()
