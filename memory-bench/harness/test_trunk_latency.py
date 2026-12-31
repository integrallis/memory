import json
import unittest
from unittest.mock import patch

import trunk_latency as driver


class TrunkLatencyTest(unittest.TestCase):
    def test_requests_use_real_routes_and_keep_claim_fields_out_of_put(self):
        calls = []
        def send(method, port, path, token, **kwargs):
            calls.append((method, path, json.loads(kwargs['body']) if kwargs['body'] else None))
            return 200, json.dumps({'data': {'id': 'replacement'} if method == 'PUT' else None}).encode()
        client = driver.Client(1234, 'ephemeral', lambda: 20)
        command = {'id': 'native', 'ordinal': 0, 'phase': 'measured', 'method': 'PUT',
                   'subject': 'A', 'predicate': 'P1', 'object': 'B', 'updatedText': 'A is B'}
        with patch.object(driver.server_auth, 'principal_request', side_effect=send):
            row = client.write(command, 'original')
            deleted = client.write(dict(command, method='DELETE'), 'second')
        self.assertEqual(calls[0][0:2], ('PUT', '/api/v1/memories/semantic/original'))
        self.assertEqual(calls[0][2]['text'], 'A is B')
        for key in ['subject', 'predicate', 'object']: self.assertNotIn(key, calls[0][2])
        self.assertTrue(calls[1][1].startswith('/api/v1/memories/semantic/second?'))
        self.assertEqual(row['returnedId'], 'replacement')
        self.assertIsNone(deleted['returnedId'])
        self.assertGreater(row['endNs'], row['startNs'])

    def test_failed_http_response_is_retained_before_aborting(self):
        client = driver.Client(1234, 'ephemeral', lambda: 20)
        with patch.object(driver.server_auth, 'principal_request', return_value=(409, b'{"error":"conflict"}')):
            row, value = client.request('POST', '/api/v1/memories/trunks', {})
        self.assertEqual(row['status'], 409)
        self.assertEqual(value['error'], 'conflict')
        self.assertEqual(len(row['responseSha256']), 64)

    def test_state_validation_distinguishes_history_from_deleted_sources(self):
        seed = [{'id': 'native-a'}, {'id': 'native-b'}]
        mapping = {'native-a': 'a', 'native-b': 'b'}
        writes = [{'id': 'native-a', 'method': 'PUT', 'returnedId': 'new-a'},
                  {'id': 'native-b', 'method': 'DELETE', 'returnedId': None}]
        records = [{'id': 'a', 'memoryType': 'semantic', 'validTo': 'closed'},
                   {'id': 'b', 'memoryType': 'semantic', 'validTo': 'closed'},
                   {'id': 'new-a', 'memoryType': 'semantic', 'validTo': None},
                   {'id': 'trunk', 'memoryType': 'trunk', 'validTo': None,
                    'metadata': {'derivedFrom': 'a,new-a'}}]
        driver.verify_state(seed, mapping, writes, records)
        records[-1]['metadata']['derivedFrom'] += ',b'
        with self.assertRaisesRegex(ValueError, 'deleted'):
            driver.verify_state(seed, mapping, writes, records)

    def test_content_check_compares_the_servers_canonical_claim_keys(self):
        claim = {'id': 'native', 'subject': 'Subject A', 'predicate': 'P1', 'object': 'North',
                 'text': 'Subject A lives in North', 'updatedText': 'Where is Subject A? North'}
        metadata = {'subject': 'subject-a', 'predicate': 'p1', 'object': 'North'}
        records = [{'id': 'old', 'text': claim['text'], 'metadata': dict(metadata)},
                   {'id': 'new', 'text': claim['updatedText'], 'metadata': dict(metadata)}]
        writes = [{'id': 'native', 'method': 'PUT', 'returnedId': 'new'}]
        driver.verify_content([claim], {'native': 'old'}, writes, records)
        records[1]['metadata']['object'] = 'Wrong'
        with self.assertRaises(ValueError):
            driver.verify_content([claim], {'native': 'old'}, writes, records)
