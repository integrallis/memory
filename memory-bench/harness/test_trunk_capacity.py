import math
import unittest
from trunk_capacity import project, require_capacity


class CapacityTest(unittest.TestCase):
    def pilot(self):
        return {'status': 'pilot-complete', 'commandsPerArm': 20,
                'armSeconds': {'baseline': 2, 'contended': 10}, 'setupSeconds': 100,
                'sourceCommit': 'a' * 40, 'hardware': {'cpu': 'fixture'}}

    def test_projects_all_commands_and_three_pairs_with_fixed_contingency(self):
        self.assertEqual(project(self.pilot()), 2904)
        self.assertEqual(require_capacity(self.pilot(), source='a' * 40,
                                         hardware={'cpu': 'fixture'}, budget_seconds=7000), 2904)

    def test_refuses_partial_changed_source_host_and_over_budget(self):
        for change in [{'status': 'failed'}, {'commandsPerArm': 19},
                       {'armSeconds': {'baseline': 2}}, {'setupSeconds': math.nan}]:
            with self.subTest(change=change), self.assertRaises(ValueError):
                project(self.pilot() | change)
        for change in [{'source': 'b' * 40}, {'hardware': {'cpu': 'other'}},
                       {'budget_seconds': 6000}]:
            args = {'source': 'a' * 40, 'hardware': {'cpu': 'fixture'}, 'budget_seconds': 7000} | change
            with self.subTest(change=change), self.assertRaises(ValueError):
                require_capacity(self.pilot(), **args)


if __name__ == '__main__':
    unittest.main()
