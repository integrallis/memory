import importlib.util
from pathlib import Path
import unittest

source = Path(__file__).resolve().parents[2] / "memory-bench/harness/prepare_citation_corpus.py"
spec = importlib.util.spec_from_file_location("prepare_citations", source)
prepare = importlib.util.module_from_spec(spec)
spec.loader.exec_module(prepare)


class PreparationTest(unittest.TestCase):
    def test_uses_unique_complete_hunk_context_after_a_line_shift(self):
        self.assertEqual(prepare.source_location(
            ["unrelated", "more", "before", "old value", "after"],
            ["before", "old value", "after"], 1), 4)

    def test_refuses_ambiguous_or_missing_preimage(self):
        for source in (["old", "old"], ["different"]):
            with self.assertRaisesRegex(ValueError, "unique"):
                prepare.source_location(source, ["old"], 0)

    def test_labels_survival_change_and_out_of_range_separately(self):
        self.assertEqual(prepare.patched_label(["old"], 1, "old"), "CONFIRMED")
        self.assertEqual(prepare.patched_label(["new"], 1, "old"), "REFUTED")
        self.assertEqual(prepare.patched_label([], 1, "old"), "UNRESOLVABLE")

    def test_rejects_paths_that_could_escape_or_modify_git_configuration(self):
        for value in ("../outside", "/outside", ".git/config", "a/../../b", "a\\b"):
            with self.assertRaises(ValueError):
                prepare.safe_path(value)


if __name__ == "__main__":
    unittest.main()
