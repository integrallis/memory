"""A publication gate must reject graph drift and wrong family pins."""
import unittest
from verify_consumers import validate_graph, compare_graphs


class ConsumerGraphTest(unittest.TestCase):
    def setUp(self):
        self.versions = dict(memory='0.1.0', vectors='0.1.51', models='0.5.28', modeljars='0.1.86')

    def test_rejects_wrong_transitive_family_version(self):
        for coordinate in ('com.integrallis:memory-api', 'com.integrallis:vectors-core',
                           'com.integrallis:models-api', 'com.integrallis:backend-purejava',
                           'org.modeljars:modeljars-core'):
            with self.subTest(coordinate=coordinate), self.assertRaises(ValueError):
                validate_graph([dict(coordinate=coordinate, version='0.0.1')], self.versions)

    def test_accepts_catalog_markers_with_their_own_versions(self):
        validate_graph([dict(coordinate='org.modeljars.huggingface:example', version='2.0.0')], self.versions)

    def test_rejects_snapshot_transitive_dependency(self):
        with self.assertRaises(ValueError):
            validate_graph([dict(coordinate='example:other', version='1.0-SNAPSHOT')], self.versions)

    def test_rejects_pom_only_drift(self):
        with self.assertRaises(ValueError):
            compare_graphs([dict(coordinate='example:api', version='1')],
                           [dict(coordinate='example:api', version='2')])

    def test_rejects_dependency_missing_from_one_graph(self):
        with self.assertRaises(ValueError):
            compare_graphs([], [dict(coordinate='example:api', version='1')])

    def test_order_and_repeated_paths_are_irrelevant(self):
        a = dict(coordinate='example:a', version='1')
        b = dict(coordinate='example:b', version='2')
        compare_graphs([a, b, a], [b, a])


if __name__ == '__main__':
    unittest.main()
