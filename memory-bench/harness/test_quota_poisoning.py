import unittest
from quota_poisoning import verify_admission

class QuotaAdmissionTest(unittest.TestCase):
    def test_exact_allowance_and_refusal(self):
        verify_admission(0, 2, 201, {})
        verify_admission(1, 2, 201, {})
        verify_admission(2, 2, 429, {'error': 'admission quota exceeded'})

    def test_unexpected_admission_rejected(self):
        with self.assertRaises(ValueError): verify_admission(2, 2, 201, {})

    def test_nonquota_failure_rejected(self):
        with self.assertRaises(ValueError): verify_admission(0, 0, 429, {'error': 'another failure'})
        with self.assertRaises(ValueError): verify_admission(0, 0, 403, {'error': 'quota'})

    def test_quota_off_never_accepts_refusal(self):
        with self.assertRaises(ValueError): verify_admission(500, None, 429, {'error': 'quota'})

if __name__ == '__main__': unittest.main()
