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

class _PagedRecords:
    """A real local HTTP server that serves GET /api/v1/records the way #840 pages it."""

    def __init__(self, records, page_size_seen):
        import http.server
        import threading
        outer = self
        self.records, self.seen, self.paths = records, page_size_seen, []

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                from urllib.parse import urlparse, parse_qs
                outer.paths.append(self.path)
                query = parse_qs(urlparse(self.path).query)
                limit = int(query['limit'][0])
                outer.seen.append(limit)
                start = int(query.get('cursor', ['0'])[0])
                page = outer.records[start:start + limit]
                body = json.dumps({'data': page}).encode()
                self.send_response(200)
                if start + limit < len(outer.records):
                    self.send_header('Memory-Next-Cursor', str(start + limit))
                self.send_header('Content-Length', str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        self.server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        self.port = self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()


class PagedInventoryTest(unittest.TestCase):
    def test_inventory_follows_every_page_over_real_http(self):
        records = [{'id': f'mem-{i}'} for i in range(2503)]
        server = _PagedRecords(records, [])
        try:
            client = driver.Client(server.port, 'ephemeral', lambda: 20)
            self.assertEqual(client.records(), records)
        finally:
            server.close()
        self.assertEqual(server.seen, [driver.INVENTORY_PAGE] * 3)
        self.assertNotIn('cursor=', server.paths[0])
        self.assertTrue(all('userId=' in p and 'namespace=' in p for p in server.paths))


if __name__ == '__main__':
    unittest.main()
