import math
import unittest
from trunk_capacity import PLANS, project, require_capacity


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

    def test_short_plan_projects_its_own_trace_and_refuses_a_pilot_from_another_plan(self):
        self.assertEqual((PLANS['original']['warmup'], PLANS['original']['measured'],
                          PLANS['original']['minimumOverlap']), (20, 1000, 100))
        self.assertEqual((PLANS['short']['warmup'], PLANS['short']['measured'],
                          PLANS['short']['minimumOverlap']), (10, 200, 20))
        short = self.pilot() | {'plan': 'short'}
        # 1.5 * (100 + 3 * (210 / 20) * 12)
        self.assertEqual(project(short), 717)
        self.assertEqual(project(self.pilot()), project(self.pilot() | {'plan': 'original'}))
        with self.assertRaises(ValueError):
            require_capacity(short, source='a' * 40, hardware={'cpu': 'fixture'},
                             budget_seconds=7000, plan='original')
        with self.assertRaises(ValueError):
            project(self.pilot() | {'plan': 'unknown'})
        self.assertEqual(require_capacity(short, source='a' * 40, hardware={'cpu': 'fixture'},
                                          budget_seconds=7000, plan='short'), 717)


if __name__ == '__main__':
    unittest.main()
