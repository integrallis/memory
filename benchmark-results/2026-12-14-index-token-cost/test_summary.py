"""Reject incomplete or mismatched evidence before publishing a table."""
import copy
import unittest

from summarize import derive


def fixture():
    tokens, runs = [], [[], []]
    for n in (100, 1000, 10000):
        tokens.append(dict(entries=n, lines=n + 6, bytes=n * 180,
                           sha256="a" * 64, tokenizer="pinned-reader",
                           tokens=n * 50, tokensFirst200Lines=min(n, 195) * 50,
                           oracleTokens=n * 50,
                           oracleTokensFirst200Lines=min(n, 195) * 50))
        for run in runs:
            run.append(dict(size=n, records=n, files=n + 5,
                            memoryMdLines=n + 6, memoryMdBytes=n * 180,
                            memoryMdSha256="a" * 64, inputSha256="b" * 64,
                            treeSha256="c" * 64, warmups=2,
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

    def test_does_not_mutate_raw_results(self):
        tokens, runs = fixture()
        before = copy.deepcopy((tokens, runs))
        derive(tokens, runs)
        self.assertEqual(before, (tokens, runs))


if __name__ == "__main__":
    unittest.main()
