import unittest

from prepare import commands, diff_paths, paths, prior_tasks


class PreparationTest(unittest.TestCase):
    def test_commands_do_not_read_reasoning_or_tool_outputs(self):
        trace = {"messages": [
            {"role": "assistant", "reasoning": "secret.py", "extra": {
                "actions": [{"command": "cat src/main.py"}]}},
            {"role": "tool", "content": "future.py"}]}
        self.assertEqual(commands(trace), ["cat src/main.py"])

    def test_bad_action_refuses(self):
        with self.assertRaises(ValueError):
            commands({"messages": [{"role": "assistant", "extra": {
                "actions": [{"command": None}]}}]})

    def test_paths_normalized_without_gold_or_directory_listing(self):
        self.assertEqual(paths("cat ./src/A.java /testbed/src/B.java /tmp/a.py "
                               "../escape.py https://example/a.py src/*.py src/A.java"),
                         ["src/A.java", "src/B.java"])

    def test_submitted_diff_rename_and_deletion(self):
        patch = 'diff --git a/a.py b/b.py\n--- a/a.py\n+++ b/b.py\n'
        self.assertEqual(diff_paths(patch), ["a.py", "b.py"])
        self.assertEqual(diff_paths(""), [])
        with self.assertRaises(ValueError):
            diff_paths("this is not a patch")

    def test_prior_only_same_repo_and_population(self):
        rows = [dict(id=str(i), repo="r", population="p", position=i) for i in range(7)]
        rows += [dict(id="foreign", repo="other", population="p", position=0)]
        rows += [dict(id="other-pop", repo="r", population="j", position=0)]
        self.assertEqual([x["id"] for x in prior_tasks(rows, rows[5])],
                         ["0", "1", "2", "3", "4"])


if __name__ == "__main__":
    unittest.main()
