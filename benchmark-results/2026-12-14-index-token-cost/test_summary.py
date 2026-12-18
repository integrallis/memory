"""Reject incomplete or mismatched evidence before publishing a table."""
import copy
import importlib.util
import pathlib
import tempfile
import unittest

from summarize import MODEL_SHA256, derive

ROOT = pathlib.Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location(
    "campaign_guard", ROOT / "benchmark-results/2026-09-sota-campaign/regenerate_table.py")
guard = importlib.util.module_from_spec(spec)
spec.loader.exec_module(guard)


def fixture():
    tokens, runs = [], [[], []]
    for n in (100, 1000, 10000):
        tokens.append(dict(entries=n, lines=n + 6, bytes=n * 180,
                           sha256="a" * 64, tokenizer="pinned-reader",
                           tokenizerRoute="pinned-route", artifactSha256=MODEL_SHA256,
                           maxHeapBytes=4 * 1024**3,
                           tokens=n * 50, tokensFirst200Lines=min(n, 195) * 50,
                           oracleTokens=n * 50,
                           oracleTokensFirst200Lines=min(n, 195) * 50))
        for run in runs:
            run.append(dict(size=n, records=n, files=n + 6,
                            memoryMdLines=n + 6, memoryMdBytes=n * 180,
                            memoryMdSha256="a" * 64, inputSha256="b" * 64,
                            treeSha256="c" * 64, warmups=2, maxHeapBytes=4 * 1024**3,
                            coldNanos=[1, 2, 3, 4, 1000000],
                            warmNanos=[1, 2, 3, 4, 5], treeNanos=[1, 2, 3, 4, 5]))
    return tokens, runs


class EvidenceTest(unittest.TestCase):
    def test_uses_each_forks_median_not_mean_or_fastest(self):
        tokens, runs = fixture()
        runs[1][0]["coldNanos"] = [10, 20, 30, 40, 50]
        result = derive(tokens, runs)
        self.assertEqual([3, 30], result["rows"][0]["coldMedianNanos"])

    def test_refuses_missing_or_duplicate_sizes_and_forks(self):
        tokens, runs = fixture()
        for bad_tokens, bad_runs in [(tokens[:-1], runs), (tokens + tokens[:1], runs),
                                     (tokens, runs[:1]), (tokens, [runs[0], runs[1][:-1]])]:
            with self.subTest(tokens=len(bad_tokens), runs=len(bad_runs)):
                with self.assertRaises(ValueError):
                    derive(bad_tokens, bad_runs)

    def test_refuses_wrong_index_bytes_corpus_tree_or_counts(self):
        for key in ("memoryMdSha256", "inputSha256", "treeSha256", "memoryMdBytes",
                    "memoryMdLines", "records", "files", "warmups"):
            tokens, runs = fixture()
            runs[1][0][key] = "d" * 64 if key.endswith("Sha256") else 0
            with self.subTest(key=key), self.assertRaises(ValueError):
                derive(tokens, runs)

    def test_refuses_oracle_disagreement_even_when_full_count_matches(self):
        for key in ("oracleTokens", "oracleTokensFirst200Lines"):
            tokens, runs = fixture()
            tokens[0][key] += 1
            with self.subTest(key=key), self.assertRaises(ValueError):
                derive(tokens, runs)

    def test_refuses_partial_nonpositive_or_noninteger_trials(self):
        for trials in ([1, 2], [1, 2, 3, 4, 0], [1, 2, 3, 4, float("nan")],
                       [1, 2, 3, 4, True]):
            tokens, runs = fixture()
            runs[0][0]["coldNanos"] = trials
            with self.subTest(trials=trials), self.assertRaises(ValueError):
                derive(tokens, runs)

    def test_refuses_mixed_tokenizers(self):
        tokens, runs = fixture()
        tokens[1]["tokenizer"] = "another-reader"
        with self.assertRaises(ValueError):
            derive(tokens, runs)

    def test_refuses_a_run_with_the_wrong_heap(self):
        tokens, runs = fixture()
        runs[0][0]["maxHeapBytes"] = 8 * 1024**3
        with self.assertRaises(ValueError):
            derive(tokens, runs)

    def test_refuses_wrong_tokenizer_artifact_heap_or_route(self):
        for key, value in (("artifactSha256", "0" * 64), ("maxHeapBytes", 8 * 1024**3),
                           ("tokenizerRoute", "another-route")):
            tokens, runs = fixture()
            tokens[1][key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                derive(tokens, runs)

    def test_does_not_mutate_raw_results(self):
        tokens, runs = fixture()
        before = copy.deepcopy((tokens, runs))
        derive(tokens, runs)
        self.assertEqual(before, (tokens, runs))


class DocumentationGuardTest(unittest.TestCase):
    def test_tampered_missing_reversed_and_duplicate_blocks_fail(self):
        table = "| 100 | 99.99 ms |\n"
        valid = guard.PROJECTION_BEGIN + "\n\n" + table + "\n" + guard.PROJECTION_END
        self.assertTrue(guard.projection_block_matches(valid, table))
        for invalid in (valid.replace("99.99", "98.99"), "", valid + valid,
                        guard.PROJECTION_END + valid + guard.PROJECTION_BEGIN):
            with self.subTest(invalid=invalid):
                self.assertFalse(guard.projection_block_matches(invalid, table))

    def test_only_registered_block_is_exempt_from_measurement_scan(self):
        with tempfile.TemporaryDirectory() as folder:
            doc = pathlib.Path(folder) / "projection.md"
            doc.write_text(guard.PROJECTION_BEGIN + "\n| 100 | 99.99 ms |\n" +
                           guard.PROJECTION_END + "\nUnregistered claim: 99.99 ms\n")
            saved = guard.PROJECTION_DOC
            try:
                guard.PROJECTION_DOC = str(doc)
                self.assertEqual([4], [n for n, _ in guard.measurement_lines(str(doc))])
                guard.PROJECTION_DOC = str(doc) + ".different"
                self.assertEqual([2, 4], [n for n, _ in guard.measurement_lines(str(doc))])
            finally:
                guard.PROJECTION_DOC = saved


if __name__ == "__main__":
    unittest.main()
