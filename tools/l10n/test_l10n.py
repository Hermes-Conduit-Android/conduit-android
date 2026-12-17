#!/usr/bin/env python3
"""Unit tests for the localization tooling in tools/l10n/."""

import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import catalog  # noqa: E402
import ktlex  # noqa: E402
import l10n  # noqa: E402


class KtLexTest(unittest.TestCase):
    def test_lexes_plain_strings_and_escapes(self):
        src = r'val a = "Hello\n\"world\" \$10 \u0041"'
        lits = ktlex.lex(src)
        self.assertEqual(len(lits), 1)
        self.assertFalse(lits[0].has_tpl)
        self.assertEqual(lits[0].parts, [("t", 'Hello\n"world" $10 A')])

    def test_lexes_string_templates_including_nested_braces_and_strings(self):
        src = 'val s = "Hi $name, ${if (ok) "yes" else "no"}!"'
        lits = ktlex.lex(src)
        self.assertEqual(len(lits), 1)
        self.assertTrue(lits[0].has_tpl)
        self.assertEqual(
            lits[0].parts,
            [("t", "Hi "), ("e", "name"), ("t", ", "), ("e", 'if (ok) "yes" else "no"'), ("t", "!")],
        )

    def test_skips_comments_char_literals_and_triple_quoted_strings(self):
        src = '\n'.join([
            '// "ignored line comment"',
            '/* outer /* nested "ignored" */ still ignored */',
            'val q = \'"\'',
            'val raw = """ignored raw"""',
            'val real = "Kept"',
        ])
        lits = ktlex.lex(src)
        self.assertEqual(len(lits), 1)
        self.assertEqual(lits[0].parts, [("t", "Kept")])


class CatalogTest(unittest.TestCase):
    def test_normalizes_ios_placeholders(self):
        self.assertEqual(catalog.norm("Next run %@"), "Next run %s")
        self.assertEqual(catalog.norm("%lld of %1$@ done (%2$d)"), "%s of %s done (%s)")
        self.assertEqual(catalog.norm("100%% ready"), "100%% ready")


class L10nHelpersTest(unittest.TestCase):
    def test_res_name_matches_android_runtime(self):
        # Must stay byte-identical with AppStrings.resourceName("Pinned").
        self.assertEqual(l10n.res_name("Pinned"), "l_f9312169efb2")

    def test_pattern_of_filters_identifiers_and_keeps_display_text(self):
        keep = ktlex.lex('val x = "Next run $time"')[0]
        self.assertEqual(l10n.pattern_of(keep), "Next run %s")

        ident = ktlex.lex('val k = "chat_session_id"')[0]
        self.assertIsNone(l10n.pattern_of(ident))

        blank_tpl = ktlex.lex('val v = "$onlyVar"')[0]
        self.assertIsNone(l10n.pattern_of(blank_tpl))

    def test_tr_patterns_trust_explicit_tr_literals(self):
        src = 'tr(" · board default")\nText(tr("First part. " + "Second part."))\ntrf("Pulse: %s\\n\\nGo now.", x)\ntr("today")\nother("not a key")'
        pats = l10n.tr_patterns(src)
        self.assertIn(" · board default", pats)
        self.assertIn("First part. Second part.", pats)
        self.assertIn("Pulse: %s\n\nGo now.", pats)
        self.assertIn("today", pats)
        self.assertNotIn("not a key", pats)

    def test_kstr_escapes_special_kotlin_chars(self):
        self.assertEqual(l10n.kstr('A "quote" $1\n'), r'"A \"quote\" \$1\n"')

    def test_stale_scope_distinguishes_top_level_vals_from_functions_and_getters(self):
        src = '\n'.join([
            'val TOP_LABEL = "Static"',
            'val dynamicLabel: String get() = "Dynamic"',
            'fun render() { val s = "InFun" }',
        ])
        self.assertTrue(l10n.stale_scope(src, src.index('"Static"')))
        self.assertFalse(l10n.stale_scope(src, src.index('"Dynamic"')))
        self.assertFalse(l10n.stale_scope(src, src.index('"InFun"')))

    def test_preserved_entries_keeps_android_used_key_dropped_by_catalog(self):
        pattern = "Hermes installs plugins for the host's default profile."
        name = l10n.res_name(pattern)
        default = {name: pattern}
        locales = {'values-b+zh+Hant': {name: 'Hermes 會安裝外掛。'}, 'values-de': {}}
        entries, kept = l10n.preserved_entries({pattern}, default, locales, {})
        self.assertEqual(entries['values'], {name: pattern})
        self.assertEqual(entries['values-b+zh+Hant'], {name: 'Hermes 會安裝外掛。'})
        self.assertNotIn('values-de', entries)
        self.assertEqual(kept, [(name, pattern)])

    def test_preserved_entries_drops_name_no_longer_used_by_android(self):
        pattern = 'Old wording'
        name = l10n.res_name(pattern)
        entries, kept = l10n.preserved_entries(set(), {name: pattern}, {'values-de': {name: 'Alter Text'}}, {})
        self.assertEqual(entries, {'values': {}})
        self.assertEqual(kept, [])

    def test_preserved_entries_run_twice_is_noop(self):
        pattern = 'Still shown'
        name = l10n.res_name(pattern)
        default = {name: pattern}
        locales = {'values-de': {name: 'Noch sichtbar'}}
        entries, kept = l10n.preserved_entries({pattern}, default, locales, {})
        merged_default = dict(entries['values'])
        merged_locales = {'values-de': dict(entries.get('values-de', {}))}
        entries2, kept2 = l10n.preserved_entries({pattern}, merged_default, merged_locales, {})
        self.assertEqual(entries2, entries)
        self.assertEqual(kept2, kept)
        render = lambda e: '\n'.join('%s: %s=%s' % (folder, n, e[folder][n])
                                     for folder in sorted(e) for n in sorted(e[folder]))
        self.assertEqual(render(entries2), render(entries))


if __name__ == "__main__":
    unittest.main()
